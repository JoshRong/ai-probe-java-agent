# Java 探针

本项目提供 SkyWalking Java Agent 的行间变量采集插件。使用 JDK 17 构建。

在 IntelliJ IDEA 中以 Maven 项目导入 `agent-observation-plugin/pom.xml`，并选择 JDK 17。POM 默认读取 `I:/skywalking-agent/skywalking-agent.jar`，可按本机安装位置调整 Maven 属性 `skywalking.agent.jar`。

```powershell
mvn -f agent-observation-plugin/pom.xml '-Dskywalking.agent.jar=I:/skywalking-agent/skywalking-agent.jar' clean package
```

将 `agent-observation-plugin/target/ai-probe-agent-observation-0.0.1-SNAPSHOT.jar` 安装到实际运行的 Agent 的 `plugins/` 目录，再启动业务 JVM。业务应用需保留行号和局部变量表（例如使用 `javac -g`）。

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

也可把该候选点追加到已有的 `candidates`，并在 `active` 里和行间候选点一起启用。新增或修改候选点后需重启业务 JVM，已安装的候选点仍可通过 `active` 热切换。方法入参按 JVM 方法签名定位，无需局部变量表。同名重载中包含该参数下标的实现都会匹配，每条链路只记录该候选点首次成功采集的值。

要采集整个入参对象，保留 `"argument": 0` 并省略 `field`。基本类型和字符串直接记录值，业务对象会展开可读的实例字段，数组会展开元素。快照最多展开 3 层、处理 64 个字段或元素，输出最多 4096 个字符。未展开的 JDK 对象会显示类名。整个对象可能包含敏感字段，需要限定采集范围时使用 `field`。

## 接收规则推送

Agent 默认开启远端订阅。候选探针由本地 `watch-rules.json` 安装，缺少默认文件时也支持旧的四个 JVM 观察点参数。支持 `aiprobe.v1.WatchRulesService/Subscribe` 的接收端会按 Agent 的有效服务名生成规则文件，例如 `config/demo-app.json`。首次订阅会创建空规则 `{"candidates":[],"active":null}`。远端模式下由接收端决定启用项，要安装新的候选点仍需将其放入 Agent 的启动配置。

插件复用 SkyWalking Agent 的 gRPC 通道建立双向流。接收端推送当前文件，之后只推送有效的内容变更。断线后插件自动重连，重新接收接收端当前规则。编辑接收端上的 JSON 可以热切换已安装的候选点。断线、RPC 不可用、无效 JSON 或启用尚未安装的候选点时，插件保留上一次有效规则。设置 `-Dai.probe.watch.remote=false` 可改用本地文件轮询。独立的官方 OAP 需实现相同 RPC 才能使用远端模式。
