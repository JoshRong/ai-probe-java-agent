# Java 探针

- [ ] TODO：将规则同步迁移到独立的 WebSocket，业务 Trace 继续通过 SkyWalking gRPC 上报。连接建立和重连时下发带版本号的完整规则，支持心跳和自动重连。Agent 完成解析与插桩后回传实例 ID、规则版本和应用结果，供工作台区分规则已保存、已应用和应用失败。迁移期间保留 `GetRules` 校准，验证 WebSocket 同步稳定后再移除。

本项目提供 SkyWalking Java Agent 的行间变量采集插件。使用 JDK 17 构建，探针 JAR 的字节码目标为 Java 8，业务 JVM 最低要求为 Java 8。

在 IntelliJ IDEA 中以 Maven 项目导入 `agent-observation-plugin/pom.xml`，并选择 JDK 17。POM 默认读取 `I:/skywalking-agent/skywalking-agent.jar`，可按本机安装位置调整 Maven 属性 `skywalking.agent.jar`。

```powershell
mvn -f agent-observation-plugin/pom.xml '-Dskywalking.agent.jar=I:/skywalking-agent/skywalking-agent.jar' clean package
```

将 `agent-observation-plugin/target/ai-probe-agent-observation-0.0.1.jar` 安装到实际运行的 Agent 的 `plugins/` 目录，再启动业务 JVM。业务应用需保留行号和局部变量表（例如使用 `javac -g`）。

将 `examples/watch-rules.json` 复制到实际运行的 SkyWalking Agent 的 `config/` 目录，与 `agent.config` 放在一起。例如 `I:/skywalking-agent/config/watch-rules.json`。插件启动时默认读取这个 UTF-8 JSON 文件，可以用 JVM 参数 `-Dai.probe.watch.file=<绝对路径>` 覆盖路径。日志中的 `Line watch rules loaded from` 会显示实际读取的文件。

Agent 启动时读取 `candidates`，在匹配的类加载时为候选点插桩。运行期间默认通过 gRPC 长连接接收规则，修改接收端规则的 `active` 即可切换候选点。用 `"active": ["save-id", "validate-title"]` 同时启用两个候选点，用 `"active": "save-id"` 启用单个候选点，设为 `null` 或 `[]` 可关闭采集。在同一行采集多个变量时，为每个变量配置不同的候选 ID，并将这些 ID 加入 `active`。以 Agent 日志中的 `Line watch active` 或 `Line watch disabled` 确认生效。

新增、删除或修改候选点会记录需要重启的候选 ID。切换到新增或修改的候选点会被拒绝，格式错误或未知 ID 同样保留上次有效规则。启动文件不可读或无效时，需修正文件后重启以安装候选点。若匹配的类缺少行号或可见的局部变量，Agent 会记录该候选点未能插桩的原因。

未指定 `ai.probe.watch.file` 且默认 JSON 不存在时，可继续使用 `ai.probe.watch.class`、`ai.probe.watch.method`、`ai.probe.watch.line` 和 `ai.probe.watch.variable` 指定单个观察点。快照以 `probe.snapshot` 日志随当前 Span 上报，每个候选点在同一条请求链路中最多记录一次。

## 监听方法入参

为方法入口配置 `argument`，参数下标从 0 开始。对象入参可用 `field` 指定要读取的实例字段。以下候选点在 `save(Task task, Model model)` 入口采集 `task.title`。

```json
{
  "candidates": [
    {
      "id": "save-task-title",
      "class": "com.example.toagentspringbootproject.controller.TaskController",
      "method": "save",
      "argument": 0,
      "field": "title"
    }
  ],
  "active": ["save-task-title"]
}
```

也可把该候选点追加到已有的 `candidates`，并在 `active` 里和行间候选点一起启用。启用下文的运行时重转换后，新增或修改候选点可在线应用。普通模式下，新增或修改候选点需重启业务 JVM。方法入参按 JVM 方法签名定位，无需局部变量表。同名重载中包含该参数下标的实现都会匹配，每条链路只记录该候选点首次成功采集的值。

要采集整个入参对象，保留 `"argument": 0` 并省略 `field`。基本类型和字符串直接记录值，业务对象会展开可读的实例字段，数组会展开元素。快照最多展开 3 层、处理 64 个字段或元素，输出最多 4096 个字符。未展开的 JDK 对象会显示类名。整个对象可能包含敏感字段，需要限定采集范围时使用 `field`。

行间观察点也使用相同的对象快照格式。例如，`"line": 63, "variable": "task"` 会采集第 63 行的 `task` 实例字段，`"variable": "task.title"` 会采集标题值。结果随 `probe.snapshot` 上报。

## SkyWalking 内置 Netty 的版本隔离

SkyWalking 9.8.0 自带 Netty 4.1.124.Final，但其版本资源缺少 netty-buffer 项。业务的 Netty 4.1.92.Final 版本文件会让内置 gRPC 1.74.0 误选旧的缓冲区合并策略，分片时可能发生 HTTP/2 COMPRESSION_ERROR。插件在 SkyWalking 加载插件时，临时只让内置 gRPC 从 Agent JAR 读取版本资源，初始化完成后立即恢复线程上下文类加载器。业务 Netty 依赖和系统类路径不变。

更新 plugins 目录中的插件并重启业务 JVM。检查启动日志中的 `Initialized SkyWalking gRPC with isolated Netty metadata, netty-buffer=4.1.124.Final`。版本隔离不依赖规则独立通道。若有其他插件提前初始化同一个 gRPC 类，静态分支已固定，需要检查插件加载顺序。

## 接收规则推送

插件自动读取 SkyWalking 的 `collector.backend_service`，无需另外配置规则端口。单个 `127.0.0.1:端口` 或 `localhost:端口` 在未启用认证、TLS 或客户端证书时，规则订阅和 GetRules 共用一条独立的 IPv4 回环连接，指标、心跳和 Trace 继续使用原通道，Engine 会看到两条连接。其他地址、多后端、认证或 TLS 场景继续复用 SkyWalking 原生通道。

Agent 默认开启远端订阅。候选探针由本地 `watch-rules.json` 安装，缺少默认文件时也支持旧的四个 JVM 观察点参数。支持 `aiprobe.v1.WatchRulesService/Subscribe` 的接收端会按 Agent 的有效服务名生成规则文件，例如 `config/demo-app.json`。首次订阅会创建空规则 `{"candidates":[],"active":null}`。远端模式下由接收端决定启用项，Agent 会把收到的有效 JSON 自动保存到本地启动配置。普通模式在下次启动时安装新点，运行时重转换模式可以在线安装。

插件通过选定的 gRPC 通道建立双向流。接收端推送当前文件，之后只推送有效的内容变更。断线后插件自动重连，重新接收接收端当前规则。只需编辑接收端的 JSON。已安装的候选点可以热切换；候选点的类名、方法和行号取自对应服务配置。空规则会保存到本地并关闭快照。断线、RPC 不可用、无效 JSON 或启用尚未安装的候选点时，插件保留上一次有效规则。设置 `-Dai.probe.watch.remote=false` 可改用本地文件轮询。独立的官方 OAP 需实现相同 RPC 才能使用远端模式。

远端模式也通过 `GetRules` 定期校准。正常情况下每轮结束后等待 2 秒再拉取当前完整规则，单次请求的超时为 3 秒。长连接漏掉新增、删除或清空等变更时，校准会补上当前版本。拉取失败时保留上一次有效规则，重试间隔逐次翻倍，最长 30 秒，成功后恢复 2 秒。订阅收到推送后若断开，1 秒后重连，连续收不到首包时逐步退避至最多 30 秒。订阅断线单独记录，不会将已生效的规则标记为失败。

## 空配置启动后在线新增测点

安装新版插件后，在业务 JVM 的 VM options 中增加第一条参数，使插件 JAR 的 `premain` 能获取 JVM 重转换句柄。两处使用同一份插件 JAR。

```text
-javaagent:I:/skywalking-agent/plugins/ai-probe-agent-observation-0.0.1.jar
-javaagent:I:/skywalking-agent/skywalking-agent.jar
-Dskywalking.agent.service_name=demo-app
-Dskywalking.collector.backend_service=127.0.0.1:11800
```

首次增加启动参数时重启业务应用一次。Agent 日志出现 `Runtime line watch retransformation enabled` 后，可在 OAP 文件中新增候选点并放入 `active`。规则到达时，插件重转换已经加载的匹配类。尚未加载的类会在首次加载时插桩。修改位置或关闭规则时，相应方法体重新转换。业务源码无需改动。

运行时模式只修改方法体。指定行需要保留调试信息，目标类须允许重转换，且其类加载器须能访问系统加载器中的探针入口。类无法转换或目标位置无法定位时查看 Agent 日志。省略第一条参数时仍使用原来的启动插桩方式。

## 按方法调用关联业务日志

使用上文的两个 `-javaagent` 参数启用运行时重转换。以下示例注册两个函数并同时启用两条规则。将规则写入 OAP 对应服务的规则文件，由现有 gRPC 订阅下发。使用本地文件轮询时，可将相同 JSON 写到本地 `watch-rules.json`。旧的行间和入参候选点可继续放在同一个 `candidates` 数组中。

```json
{
  "functions": {
    "security:tenantId": {
      "class": "com.example.security.SecurityUtils",
      "method": "getTenantId"
    },
    "security:userId": {
      "class": "com.example.security.SecurityUtils",
      "method": "getUserId"
    }
  },
  "candidates": [
    {
      "id": "watch-create-order",
      "kind": "methodLogs",
      "class": "com.example.order.OrderService",
      "method": "createOrder",
      "descriptor": "(Lcom/example/order/CreateOrderRequest;)V",
      "condition": "args[0] != null && security:tenantId() == args[0].tenantId"
    },
    {
      "id": "watch-cancel-order",
      "kind": "methodLogs",
      "class": "com.example.order.OrderService",
      "method": "cancelOrder",
      "condition": "security:tenantId() == 'tenant-42' && security:userId() == 'user-1001'"
    }
  ],
  "active": [
    "watch-create-order",
    "watch-cancel-order"
  ]
}
```

- `descriptor` 可选，使用 JVM 方法描述符精确选择重载。省略后匹配同名方法的可插桩实现。
- `condition` 可选，省略时每次调用均命中。表达式支持从 0 开始的 `args[n]`、实例字段、单引号字符串、数字、布尔值、`null`、比较符、`!`、`&&`、`||` 和括号。条件在业务线程进入方法时求值。布尔运算支持短路，字段读取直接访问实例字段。
- `functions` 可选。GUI/OAP 注册别名和目标方法，Agent 仅接受 JVM 启动参数已授权的方法。例如加上 `-Dai.probe.watch.allowedFunctions=com.example.security.SecurityUtils#getTenantId,com.example.security.SecurityUtils#getUserId`，多个方法用逗号分隔。函数目前支持公开业务类上的公开无参静态方法，返回字符串、布尔值或整数。Agent 从目标方法的类加载器解析函数，可读取该业务线程上的登录上下文。
- 无效的表达式或未授权的函数映射会拒绝整次更新。运行时求值失败会跳过该规则，并在 Agent 日志中记录一次诊断。如果同一个方法有多条有效规则，按候选 ID 排序，使用第一条命中的规则。

Agent 默认捕获命中调用期间的 Logback 和 JDK JUL 日志，通过 SkyWalking 自带的异步日志队列转发给引擎。应用沿用原有日志依赖和输出配置，无需添加 gRPC Appender。Logback 会捕获 root 及安装时关闭日志继承的 Logger，JUL 会捕获传到 root 的事件。应用用 SLF4J 时仍可在本地日志格式中加入 `%X{watchId}` 和 `%X{watchRuleId}`。如果已经配置了独立的日志上报，可以用 `-Dai.probe.watch.forwardLogs=false` 关闭 Agent 转发。命中时，每次调用获得独立的 `watchId`，同步下游日志共享该 ID。正常返回和抛异常都会恢复进入前的 MDC。条件为假时本次调用不会创建观测 ID，业务日志继续按原配置输出。嵌套调用退出后会恢复外层调用的 ID。

目标方法内直接调用 JDK `Executor.execute(Runnable)`、`ExecutorService.submit(Runnable/Callable)`、`CompletableFuture.runAsync` 和 `supplyAsync` 时，插桩会在提交处捕获观测上下文。任务启动时恢复 MDC，结束时恢复执行线程的原值。通过下游方法提交的任务、自定义执行器和其他回调入口，可在实际提交处显式使用 `ProbeRuntime.wrapRunnable`、`wrapCallable` 或 `wrapSupplier`。Agent 在业务线程捕获日志；应用自己使用异步 Appender 时仍按原有方式输出。

在引擎首页打开「方法调用日志」，可用两次并发命中调用和一次条件不命中调用验证。测试方法或其下游需要实际产生日志。让命中调用分别提交异步任务并在入口返回后执行，确认每个异步任务沿用各自的 `watchId`。再让一次命中调用抛异常，确认线程上的后续日志没有残留该次调用的 ID。
