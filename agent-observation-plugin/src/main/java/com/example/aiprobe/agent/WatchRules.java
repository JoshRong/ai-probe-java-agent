package com.example.aiprobe.agent;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.HashMap;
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
    private static final Pattern EXPRESSION = Pattern.compile(
            "[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*"
                    + "(\\.[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*){0,2}");
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final ILog LOG = LogManager.getLogger(WatchRules.class);

    // SkyWalking 在启动时注册类匹配器，热更新仅发布当前启用的候选点。
    final Map<String, Candidate> startup;
    private volatile Map<String, Candidate> active = Map.of();
    private String lastError;
    private String lastContent;

    WatchRules() {
        String file = System.getProperty("ai.probe.watch.file");
        boolean remote = Boolean.parseBoolean(System.getProperty("ai.probe.watch.remote", "true"));
        Rule initial;
        Path path = null;
        try {
            // 使用 SkyWalking 自己定位的安装目录，避免依赖业务 JVM 的工作目录。
            path = file == null
                    ? AgentPackagePath.getPath().toPath().resolve("config").resolve("watch-rules.json")
                    : Path.of(file);
            require(path.isAbsolute(), "rule file path must be absolute");
            lastContent = Files.readString(path);
            initial = parse(lastContent);
        } catch (NoSuchFileException ex) {
            // 只有默认文件缺失时才回退到旧参数，显式配置的文件缺失视为配置错误。
            if (file == null) {
                var point = new Candidate("legacy", System.getProperty("ai.probe.watch.class", ""),
                        System.getProperty("ai.probe.watch.method", ""),
                        Integer.getInteger("ai.probe.watch.line", -1),
                        System.getProperty("ai.probe.watch.variable", ""), -1);
                startup = point.valid() ? Map.of(point.id(), point) : Map.of();
                active = startup;
                if (remote) {

                    startReload(path, true);
                }
            } else {
                startup = Map.of();
                LOG.warn("Line watch startup rejected; rule file is missing: " + ex.getFile());
                if (remote) {
                    startReload(path, true);
                }
            }
            return;
        } catch (IOException | AgentPackageNotFoundException | RuntimeException ex) {
            startup = Map.of();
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
            LOG.info("Line watch updates will be pushed by the SkyWalking gRPC backend");
        }
        Thread reload = new Thread(() -> poll(path, remote), "ai-probe-watch-reload");
        reload.setDaemon(true);
        reload.start();
    }

    Map<String, Candidate> activeSnapshot() {
        return active;
    }

    boolean isActive(Candidate candidate) {
        return candidate.equals(active.get(candidate.id()));
    }

    private void poll(Path path, boolean remote) {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                // 远端模式平时等待推送，只有断线后才重新连接。
                Thread.sleep(1000);
                if (remote) {
                    RemoteWatchRules.subscribe(content -> applySafely(content, path));
                } else {
                    applySafely(Files.readString(path), null);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException | RuntimeException ex) {
                logRejected(ex);
            }
        }
    }

    private void applySafely(String content, Path remoteFile) {
        try {
            if (content.equals(lastContent) && lastError == null && remoteFile == null) {
                return;
            }
            Rule rule = parse(content);
            if (remoteFile != null) {
                // 必须先校验 JSON，再保存完整配置。新增候选点由下次启动安装。
                persistRemote(remoteFile, content);
                if (content.equals(lastContent) && lastError == null) {
                    return;
                }
            }
            if (RuntimeLineWatch.available()) {
                RuntimeLineWatch.apply(rule.active());
                active = rule.active();
                lastContent = content;
                lastError = null;
                logActive();
                return;
            }
            var changed = new TreeSet<>(startup.keySet());
            changed.addAll(rule.candidates().keySet());
            changed.removeIf(id -> Objects.equals(startup.get(id), rule.candidates().get(id)));
            if (!changed.isEmpty() && !content.equals(lastContent)) {
                LOG.warn("Line watch candidate changes require restart: " + changed);
            }
            Map<String, Candidate> next = rule.active();
            for (Candidate candidate : next.values()) {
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
                    && content.equals(Files.readString(file))) {
                return;
            }
            Path directory = file.getParent();
            Files.createDirectories(directory);
            temporary = Files.createTempFile(directory, ".watch-rules-", ".tmp");
            Files.writeString(temporary, content);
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

    private void logRejected(Exception ex) {
        String reason = ex.toString();
        if (!reason.equals(lastError)) {
            LOG.warn("Line watch reload rejected; keeping previous rule: " + reason);
            lastError = reason;
        }
    }

    private void logActive() {
        Map<String, Candidate> current = active;
        LOG.info(current.isEmpty() ? "Line watch disabled" : "Line watch active: "
                + String.join(", ", current.keySet()));
    }

    private static Rule parse(String content) {
        JsonObject root = JSON.fromJson(content, JsonObject.class);
        require(root != null && root.keySet().equals(Set.of("candidates", "active")),
                "expected candidates and active");
        Map<String, Candidate> points = new HashMap<>();
        for (JsonElement element : root.getAsJsonArray("candidates")) {
            JsonObject item = element.getAsJsonObject();
            boolean argument = item.has("argument");
            require(argument
                            ? item.keySet().equals(Set.of("id", "class", "method", "argument"))
                                || item.keySet().equals(Set.of("id", "class", "method", "argument", "field"))
                            : item.keySet().equals(Set.of("id", "class", "method", "line", "variable")),
                    "candidate requires id, class, method and either line/variable or argument/optional field");
            int argumentIndex = argument ? integer(item.get("argument"), "argument") : -1;
            require(!argument || argumentIndex >= 0, "argument must be a non-negative index");
            var candidate = new Candidate(string(item.get("id")), string(item.get("class")),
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
        return new Rule(Map.copyOf(points), Collections.unmodifiableMap(selected));
    }

    private static void select(JsonElement entry, Map<String, Candidate> points, Map<String, Candidate> selected) {
        String id = string(entry);
        Candidate candidate = points.get(id);
        require(candidate != null, "unknown active candidate: " + id);
        selected.put(id, candidate);
    }

    private static String string(JsonElement element) {
        require(element.isJsonPrimitive() && element.getAsJsonPrimitive().isString(), "expected a JSON string");
        return element.getAsString();
    }

    private static int integer(JsonElement element, String key) {
        require(element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber(), key + " must be an integer");
        return Integer.parseInt(element.getAsString());
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new IllegalArgumentException(reason);
        }
    }

    record Candidate(String id, String className, String method, int line, String expression, int argumentIndex) {
        boolean atEntry() {
            return argumentIndex >= 0;
        }

        boolean valid() {
            return !id.isBlank() && !className.isBlank() && !method.isBlank() && !method.startsWith("<")
                    && (atEntry() ? expression.isEmpty() || EXPRESSION.matcher(expression).matches()
                                  : line > 0 && EXPRESSION.matcher(expression).matches());
        }

        String valueLabel() {
            return atEntry() ? "arg[" + argumentIndex + "]" + (expression.isEmpty() ? "" : "." + expression)
                             : expression;
        }
    }

    private record Rule(Map<String, Candidate> candidates, Map<String, Candidate> active) {
    }
}
