# GitHub 环境配置入口规范

个人项目与美联公司开发环境分别维护。代码只用 main（正式主干）和短功能分支，不再建 test、preprod 长期分支（见 `BRANCHING_SPEC.md`）；Git 阶段不自动切换 Spring profile 或 Nacos namespace，也不代表环境已部署。

| profile | Nacos 地址 | 命名空间（环境名） |
|---|---|---|
| dev、test、prod | `${GITHUB_NACOS_SERVER_ADDR}` | `${GITHUB_NACOS_NAMESPACE}` |

三个 profile 的连接写法相同，都不带默认值；连哪个 Nacos、哪个环境只看部署时给的变量，仓库里不写地址和环境名（现有的开发环境是 `github-dev`）。`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 不再读，更早的 `NACOS_NAMESPACE` 同样不读。profile 只决定加载哪个 `application-<profile>.yml`，`test`、`prod` profile 名称不代表已经建立或部署对应环境；不得指向公司 dev 临时替代。公共约定以 utils 的 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md` 为准。

application.yml 仅保留端口、服务名、默认 APP_ENV=dev 与 GITHUB_NACOS_GROUP。application-*.yml 同时声明连接地址、namespace、config/discovery 绑定和本 profile 的 spring.config.import。真实中间件、业务开关和密钥仍在对应 Nacos；不将业务配置搬回本地 profile。

config 与 discovery 共用 custom.nacos-ip/custom.namespace。Dubbo 等独立 SDK 也必须显式引用它们（2.1.0 起 ai 不再连 Nacos AI Registry）；独立 SDK 的 username/password 不能假设继承 Spring Cloud 配置。Gateway 不承担业务认证。

个人环境的可提交模板、私有渲染、CAS 发布、数据库与统一 X File Storage 入口统一见同级 utils/ops/README.md。私有配置保存在 ~/.config/kellen-github/，本机 dev 引导文件首选各服务根目录的 config/application-dev.yml（也可用 .yaml，旧的 config/application-dev.properties 仍兼容），三种文件名都已加入 .gitignore，权限必须为 0600；两者都不进 Git。前端不连接 Nacos，后端 base URL 沿用 http://localhost:7100。

本机直接启动时，Spring Boot 自动读取私有引导文件中的 GITHUB_NACOS_SERVER_ADDR、GITHUB_NACOS_NAMESPACE、GITHUB_NACOS_GROUP、GITHUB_NACOS_USERNAME、GITHUB_NACOS_PASSWORD；同目录 yml 与 properties 并存时，同名属性以 properties 为准。IDE working directory 必须为当前服务仓库根；bootRun 默认使用该目录，java -jar 也从该目录执行。无需修改 application.yml 或预先 export；OS 环境变量仍可覆盖私有文件。这个私有文件只是开发机提供这五个变量的一种方式：服务器、容器与 Kubernetes 上由进程环境变量给（Kubernetes 经 values 与 Secret），显式启用 test/prod 时也不读取 dev 文件、同样由进程环境给。服务器、容器与 Kubernetes 上必须显式给 `APP_ENV=test` 或 `prod`；不给时缺省是 `dev`，那是开发机形态：网关不注册、主端口只监听 `127.0.0.1`，别的机器连不上；其余 Java 服务改用灰度服务名 `<服务名>-canary-<标签>`，按原服务名找不到，没带灰度授权的业务请求一律拒绝，Nacos 的 `local-canary.yaml` 没标就绪时也不注册；`test`、`prod` 没有这些设置，网关在 `prod` 下另外缺省关闭 Swagger UI 与 OpenAPI 文档。地址与命名空间都不带默认值：没提供时服务起不来，不会连到 localhost、任何写在仓库里的地址或别的环境。变量设成空串不算没提供：不报错，Nacos 客户端把空地址回落到 127.0.0.1:8848、把空命名空间当成 public，所以私有文件与环境里不要留空的键。

当前个人 Nacos 的控制台使用 18080，Spring Cloud/SDK server-addr 使用 8848，客户端 gRPC 使用 9848；控制台 URL 不能直接作为 server-addr。命名空间 ID 与环境名相同（开发环境是 github-dev），与显示名一致。真实地址及账号密码只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret），不进仓库。

只读校验：在 utils 运行 python3 ops/scripts/verify_configuration.py。发布前读回旧配置，已有内容更新必须 CAS；发布后逐项读回，不能以命令成功代替运行验收。

## 服务间熔断与超时（2.1.6 起）

本服务这一轮新增、删除或改过的键如下。全队公用的键（`fleet.resilience.*`、`fleet.http.internal.*`）的完整说明见 utils 的 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`“服务间熔断与超时”。只有 `fleet.resilience.*` 改了不用重启（Nacos 推送后整组重读，校验通过才换上）；其余的在启动、建客户端或建连接池时读一次，改了要重启 ai。“没配时”指 Nacos 与本地都没写这个键时代码或库的取值，模板值是 utils `ops/nacos` 里提交的值。

| 键 | 在哪 | 没配时 | 模板值 | 改后 |
|---|---|---|---|---|
| `ai.dialogue.media-validation-timeout`（一次对话请求校验全部附件的合计时限，带单位；不是正数时启动失败） | `DEFAULT_GROUP/ai-spring.yaml`（模板未写） | 45s | — | 重启 |
| `ai.agent-client.timeout` | 2.1.6 删除，写了也不读 | — | — | — |
| `fleet.http.internal.response-header-timeout`（调 ai-agent 等响应头；对话与查模型都按它，超时计入熔断） | `DEFAULT_GROUP/ai-spring.yaml`（模板未写） | 8s | — | 重启 |
| `fleet.http.internal.body-gap-timeout`（对话正文两段数据之间；ai-agent 每 15 秒一行心跳，超时以失败结束对话，不计入熔断） | 同上 | 45s | — | 重启 |
| `fleet.http.internal.connect-timeout`、`max-connections`、`acquire-timeout` | 同上 | 2s、50、1s | — | 重启 |
| `fleet.resilience.*`（熔断与并发上限；ai 调 ai-agent，经 Dubbo 调 rag、user 都受它管） | `DEFAULT_GROUP/traffic-governance.yaml` | off | enforce（2026-12-23 起；上线时先 observe） | 不用重启 |
| `spring.datasource.dynamic.druid.max-wait`（借数据库连接最多等，毫秒） | 本仓库 `application.yml` | Druid 不限时 | 仓库值 1000（原 3000） | 重启 |

- 对话接口做完准备工作（校验附件、取知识库）先发一行 SSE 注释 `:keep-alive`，之后每 15 秒一行（utils `SseHeartbeat`），不是配置项。按设计稿，网关等对话响应头 60 秒，附件合计 45 秒加取知识库 5 秒在它之内。
- 改 Nacos 时照本文件上面的规则发布前读回、CAS、发布后逐项读回。
