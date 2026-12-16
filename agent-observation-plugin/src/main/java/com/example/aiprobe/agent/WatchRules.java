package com.example.aiprobe.agent;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.apache.skywalking.apm.agent.core.boot.AgentPackageNotFoundException;
import org.apache.skywalking.apm.agent.core.boot.AgentPackagePath;
import org.apache.skywalking.apm.agent.core.logging.api.ILog;
import org.apache.skywalking.apm.agent.core.logging.api.LogManager;
import org.apache.skywalking.apm.dependencies.com.google.gson.Gson;
import org.apache.skywalking.apm.dependencies.com.google.gson.GsonBuilder;
import org.apache.skywalking.apm.dependencies.com.google.gson.JsonElement;
import org.apache.skywalking.apm.dependencies.com.google.gson.JsonObject;
import org.apache.skywalking.apm.dependencies.com.google.gson.Strictness;

final class WatchRules {
    private static final long REMOTE_RECONCILE_INTERVAL_MS = 2000;
    private static final Pattern EXPRESSION = Pattern.compile(
            "[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*"
                    + "(\\.[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*){0,2}");
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final ILog LOG = LogManager.getLogger(WatchRules.class);

    // SkyWalking 在启动时注册类匹配器，热更新仅发布当前启用的候选点。
    final Map<String, Candidate> startup;
    private volatile Map<String, Candidate> active = Collections.emptyMap();
    private String lastError;
    private String lastContent;
    private boolean runtimeInstalled;
    private long pushSequence;

    WatchRules() {
        String file = System.getProperty("ai.probe.watch.file");
        boolean remote = Boolean.parseBoolean(System.getProperty("ai.probe.watch.remote", "true"));
        Rule initial;
        Path path = null;
        try {
            // 使用 SkyWalking 自己定位的安装目录，避免依赖业务 JVM 的工作目录。
            path = file == null
                    ? AgentPackagePath.getPath().toPath().resolve("config").resolve("watch-rules.json")
                    : Paths.get(file);
            require(path.isAbsolute(), "rule file path must be absolute");
            lastContent = readUtf8(path);
            initial = parse(lastContent);
        } catch (NoSuchFileException ex) {
            // 只有默认文件缺失时才回退到旧参数，显式配置的文件缺失视为配置错误。
            if (file == null) {
                Candidate point = new Candidate("legacy", System.getProperty("ai.probe.watch.class", ""),
                        System.getProperty("ai.probe.watch.method", ""),
                        Integer.getInteger("ai.probe.watch.line", -1),
                        System.getProperty("ai.probe.watch.variable", ""), -1);
                startup = point.valid() ? Collections.singletonMap(point.id(), point) : Collections.emptyMap();
                active = startup;
                if (remote) {

                    startReload(path, true);
                }
            } else {
                startup = Collections.emptyMap();
                LOG.warn("Line watch startup rejected; rule file is missing: " + ex.getFile());
                if (remote) {
                    startReload(path, true);
                }
            }
            return;
        } catch (IOException | AgentPackageNotFoundException | RuntimeException ex) {
            startup = Collections.emptyMap();
            LOG.warn("Line watch startup rejected; no candidates installed until restart: " + ex.getMessage());
            if (remote && path != null && path.isAbsolute()) {
                startReload(path, true);
            }
            return;
        }
        startup = initial.candidates();
        active = initial.active();
        LOG.info("Line watch rules loaded from " + path);
        logActive();
        startReload(path, remote);
    }

    private void startReload(Path path, boolean remote) {
        if (remote) {
            LOG.info("Line watch updates will be pushed by the SkyWalking gRPC backend and reconciled with GetRules");
        }
        Thread reload = new Thread(() -> poll(path, remote), "ai-probe-watch-reload");
        reload.setDaemon(true);
        reload.start();
        if (remote) {
            Thread reconcile = new Thread(() -> reconcileRemote(path), "ai-probe-watch-reconcile");
            reconcile.setDaemon(true);
            reconcile.start();
        }
    }

    synchronized void installRuntime() {
        RuntimeLineWatch.apply(active);
        runtimeInstalled = true;
    }

    Map<String, Candidate> activeSnapshot() {
        return active;
    }

    boolean isActive(Candidate candidate) {
        return candidate.equals(active.get(candidate.id()));
    }

    private void poll(Path path, boolean remote) {
        if (remote) {
            subscribeRemote(path);
            return;
        }
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(1000);
                applySafely(readUtf8(path), null);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException ex) {
                logRejected(ex);
            }
        }
    }

    private void subscribeRemote(Path path) {
        long delay = 1000;
        String previousFailure = null;
        while (!Thread.currentThread().isInterrupted()) {
            long before = currentPushSequence();
            String failure;
            try {
                Thread.sleep(delay);
                RemoteWatchRules.subscribe(content -> applyPush(content, path));
                failure = "stream completed";
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                failure = transportFailure(ex);
            }
            // 收到过推送说明订阅已经恢复。仅连续未收到首包时延长重试间隔。
            boolean received = currentPushSequence() != before;
            delay = received || previousFailure == null ? 1000 : Math.min(delay * 2, 30000);
            // 传输错误不能写入 lastError，否则同一版规则会触发重复插桩。
            if (received || !failure.equals(previousFailure)) {
                LOG.warn("Line watch subscription ended; keeping previous rule and retrying: " + failure);
            }
            previousFailure = failure;
        }
    }

    private synchronized long currentPushSequence() {
        return pushSequence;
    }

    private static String transportFailure(RuntimeException error) {
        // 保留底层 HTTP/2 解码异常，避免日志只剩 INTERNAL 状态码。
        Throwable cause = error;
        for (int i = 0; i < 12 && cause.getCause() != null; i++) {
            cause = cause.getCause();
        }
        return cause == error ? error.toString() : error + " (cause: " + cause + ")";
    }

    private synchronized void applyPush(String content, Path path) {
        pushSequence++;
        applySafely(content, path);
    }

    private void reconcileRemote(Path path) {
        String lastFetchError = null;
        long delay = REMOTE_RECONCILE_INTERVAL_MS;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(delay);
                long sequence;
                synchronized (this) {
                    sequence = pushSequence;
                }
                // 一元调用独立于长连接，等待网络响应时不阻塞推送或插桩。
                String content = RemoteWatchRules.fetch();
                lastFetchError = null;
                delay = REMOTE_RECONCILE_INTERVAL_MS;
                synchronized (this) {
                    // 拉取期间若有推送到达，丢弃这一轮结果，由下一轮重新校准。
                    if (sequence == pushSequence && (!content.equals(lastContent) || lastError != null)) {
                        LOG.info("Line watch rules reconciled via GetRules, revision="
                                + Integer.toHexString(content.hashCode()));
                        applySafely(content, path);
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                delay = Math.min(delay * 2, 30000);
                String reason = transportFailure(ex);
                if (!reason.equals(lastFetchError)) {
                    LOG.warn("Line watch GetRules reconciliation failed; keeping previous rule: " + reason);
                    lastFetchError = reason;
                }
            }
        }
    }

    private synchronized void applySafely(String content, Path remoteFile) {
        try {
            if (content.equals(lastContent) && lastError == null && remoteFile == null) {
                return;
            }
            Rule rule = parse(content);
            if (remoteFile != null) {
                logReceivedRules(rule);
                if (runtimeInstalled && content.equals(lastContent) && lastError == null) {
                    return;
                }
            }
            if (RuntimeLineWatch.available()) {
                RuntimeLineWatch.apply(rule.active());
                runtimeInstalled = true;
                if (remoteFile != null) {
                    persistRemote(remoteFile, content);
                }
                active = rule.active();
                lastContent = content;
                lastError = null;
                logActive();
                return;
            }
            if (remoteFile != null) {
                // 普通模式保存定义，供下一次启动安装新测点。
                persistRemote(remoteFile, content);
                if (content.equals(lastContent) && lastError == null) {
                    return;
                }
            }
            Set<String> changed = new TreeSet<>(startup.keySet());
            changed.addAll(rule.candidates().keySet());
            changed.removeIf(id -> Objects.equals(startup.get(id), rule.candidates().get(id)));
            if (!changed.isEmpty() && !content.equals(lastContent)) {
                LOG.warn("Line watch candidate changes require restart: " + changed);
            }
            Map<String, Candidate> next = rule.active();
            for (Candidate candidate : next.values()) {
                require(candidate.logWatch() == null, "method log watch requires runtime retransformation");
                require(candidate.equals(startup.get(candidate.id())),
                        "candidate is not installed; restart required: " + candidate.id());
            }
            lastContent = content;
            lastError = null;
            // 所有启用项均通过校验后，再一次性发布整个集合。
            active = next;
            logActive();
        } catch (RuntimeException ex) {
            logRejected(ex);
        }
    }

    private static void persistRemote(Path file, String content) {
        Path temporary = null;
        try {
            if (Files.exists(file) && Files.size(file) <= 256 * 1024
                    && content.equals(readUtf8(file))) {
                return;
            }
            Path directory = file.getParent();
            Files.createDirectories(directory);
            temporary = Files.createTempFile(directory, ".watch-rules-", ".tmp");
            Files.write(temporary, content.getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            LOG.info("Saved OAP watch rules to " + file);
        } catch (IOException | RuntimeException ex) {
            // 写盘失败不影响当前已插桩候选点切换。
            LOG.warn("Could not save OAP watch rules to " + file + ": " + ex.getMessage());
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ex) {
                    LOG.warn("Could not clean up temporary watch rules file: " + ex.getMessage());
                }
            }
        }
    }

    private synchronized void logRejected(Exception ex) {
        String reason = ex.toString();
        if (!reason.equals(lastError)) {
            LOG.warn("Line watch reload rejected; keeping previous rule: " + reason);
            lastError = reason;
        }
    }

    private void logReceivedRules(Rule rule) {
        // 记录收到的规则定义和下发状态，便于和后续生效日志对照。
        LOG.info("Line watch rules received: candidates=" + rule.candidates().size()
                + ", requestedActive=" + rule.active().size());
        for (Candidate candidate : rule.candidates().values()) {
            String location = candidate.className() + "." + candidate.method();
            String capture;
            if (candidate.logWatch() != null) {
                capture = "methodLogs";
            } else {
                location += candidate.atEntry() ? ":entry" : ":" + candidate.line();
                capture = candidate.valueLabel();
            }
            LOG.info("Line watch rule received: id=" + candidate.id() + ", location=" + location
                    + ", capture=" + capture + ", requestedActive=" + rule.active().containsKey(candidate.id()));
        }
    }


    private void logActive() {
        Map<String, Candidate> current = active;
        LOG.info(current.isEmpty() ? "Line watch disabled" : "Line watch active: "
                + String.join(", ", current.keySet()));
    }

    private static Rule parse(String content) {
        JsonObject root = JSON.fromJson(content, JsonObject.class);
        require(root != null && (root.keySet().equals(new HashSet<>(Arrays.asList("candidates", "active")))
                || root.keySet().equals(new HashSet<>(Arrays.asList("candidates", "active", "functions")))),
                "expected candidates and active");
        Map<String, LogFunction> functions = parseFunctions(root);
        Map<String, Candidate> points = new LinkedHashMap<>();
        for (JsonElement element : root.getAsJsonArray("candidates")) {
            JsonObject item = element.getAsJsonObject();
            if (item.has("kind")) {
                Set<String> keys = new HashSet<>(item.keySet());
                keys.remove("condition");
                keys.remove("descriptor");
                require(keys.equals(new HashSet<>(Arrays.asList("id", "class", "method", "kind")))
                        && "methodLogs".equals(string(item.get("kind"))), "invalid method log candidate");
                MethodLogWatch watch = new MethodLogWatch(
                        item.has("condition") ? string(item.get("condition")) : null,
                        item.has("descriptor") ? string(item.get("descriptor")) : null, functions);
                Candidate candidate = new Candidate(string(item.get("id")), string(item.get("class")),
                        string(item.get("method")), -1, "", -1, watch);
                require(candidate.valid(), "invalid candidate: " + candidate.id());
                require(points.putIfAbsent(candidate.id(), candidate) == null, "duplicate candidate: " + candidate.id());
                continue;
            }
            boolean argument = item.has("argument");
            require(argument
                            ? item.keySet().equals(new HashSet<>(Arrays.asList("id", "class", "method", "argument")))
                                || item.keySet().equals(new HashSet<>(Arrays.asList("id", "class", "method", "argument", "field")))
                            : item.keySet().equals(new HashSet<>(Arrays.asList("id", "class", "method", "line", "variable"))),
                    "candidate requires id, class, method and either line/variable or argument/optional field");
            int argumentIndex = argument ? integer(item.get("argument"), "argument") : -1;
            require(!argument || argumentIndex >= 0, "argument must be a non-negative index");
            Candidate candidate = new Candidate(string(item.get("id")), string(item.get("class")),
                    string(item.get("method")), argument ? -1 : integer(item.get("line"), "line"),
                    argument ? (item.has("field") ? string(item.get("field")) : "") : string(item.get("variable")),
                    argumentIndex);
            require(candidate.valid(), "invalid candidate: " + candidate.id());
            require(points.putIfAbsent(candidate.id(), candidate) == null, "duplicate candidate: " + candidate.id());
        }
        JsonElement selection = root.get("active");
        Map<String, Candidate> selected = new LinkedHashMap<>();
        if (selection.isJsonArray()) {
            for (JsonElement entry : selection.getAsJsonArray()) {
                select(entry, points, selected);
            }
        } else if (!selection.isJsonNull()) {
            select(selection, points, selected);
        }
        return new Rule(Collections.unmodifiableMap(points), Collections.unmodifiableMap(selected));
    }

    private static Map<String, LogFunction> parseFunctions(JsonObject root) {
        Map<String, LogFunction> functions = new HashMap<>();
        if (root.has("functions")) {
            for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("functions").entrySet()) {
                JsonObject function = entry.getValue().getAsJsonObject();
                require(LogFunction.ALIAS.matcher(entry.getKey()).matches()
                        && function.keySet().equals(new HashSet<>(Arrays.asList("class", "method"))),
                        "invalid condition function: " + entry.getKey());
                functions.put(entry.getKey(), new LogFunction(string(function.get("class")), string(function.get("method"))));
            }
        }
        return Collections.unmodifiableMap(functions);
    }

    private static void select(JsonElement entry, Map<String, Candidate> points, Map<String, Candidate> selected) {
        String id = string(entry);
        Candidate candidate = points.get(id);
        require(candidate != null, "unknown active candidate: " + id);
        selected.put(id, candidate);
    }

    private static String string(JsonElement element) {
        require(element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString(), "expected a JSON string");
        return element.getAsString();
    }

    private static int integer(JsonElement element, String key) {
        require(element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber(), key + " must be an integer");
        return Integer.parseInt(element.getAsString());
    }

    private static String readUtf8(Path path) throws IOException {
        // 保持规则文件对非法 UTF-8 的校验。
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString();
    }

    private static boolean hasText(String value) {
        return value.codePoints().anyMatch(codePoint -> !Character.isWhitespace(codePoint));
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new IllegalArgumentException(reason);
        }
    }

    static final class Candidate {
        private final String id;
        private final String className;
        private final String method;
        private final int line;
        private final String expression;
        private final int argumentIndex;
        private final MethodLogWatch logWatch;

        Candidate(String id, String className, String method, int line, String expression, int argumentIndex) {
            this(id, className, method, line, expression, argumentIndex, null);
        }

        Candidate(String id, String className, String method, int line, String expression,
                  int argumentIndex, MethodLogWatch logWatch) {
            this.id = id;
            this.logWatch = logWatch;
            this.className = className;
            this.method = method;
            this.line = line;
            this.expression = expression;
            this.argumentIndex = argumentIndex;
        }

        String id() {
            return id;
        }

        String className() {
            return className;
        }

        String method() {
            return method;
        }

        int line() {
            return line;
        }

        String expression() {
            return expression;
        }

        int argumentIndex() {
            return argumentIndex;
        }

        MethodLogWatch logWatch() {
            return logWatch;
        }

        // 热更新会重新解析候选点，按配置内容判断候选点是否变化。
        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof Candidate)) {
                return false;
            }
            Candidate candidate = (Candidate) other;
            return line == candidate.line && argumentIndex == candidate.argumentIndex
                    && id.equals(candidate.id) && className.equals(candidate.className)
                    && method.equals(candidate.method) && expression.equals(candidate.expression)
                    && Objects.equals(logWatch, candidate.logWatch);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, className, method, line, expression, argumentIndex, logWatch);
        }
        boolean atEntry() {
            return argumentIndex >= 0;
        }

        boolean valid() {
            return hasText(id) && hasText(className) && hasText(method) && !method.startsWith("<")
                    && (logWatch != null || (atEntry() ? expression.isEmpty() || EXPRESSION.matcher(expression).matches()
                                  : line > 0 && EXPRESSION.matcher(expression).matches()));
        }

        String valueLabel() {
            return atEntry() ? "arg[" + argumentIndex + "]" + (expression.isEmpty() ? "" : "." + expression)
                             : expression;
        }
    }

    private static final class Rule {
        private final Map<String, Candidate> candidates;
        private final Map<String, Candidate> active;

        Rule(Map<String, Candidate> candidates, Map<String, Candidate> active) {
            this.candidates = candidates;
            this.active = active;
        }

        Map<String, Candidate> candidates() {
            return candidates;
        }

        Map<String, Candidate> active() {
            return active;
        }
    }
}
