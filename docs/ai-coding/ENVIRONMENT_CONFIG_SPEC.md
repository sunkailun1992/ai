# GitHub 环境配置入口规范

个人项目与美联公司开发环境分别维护。代码只用 main（正式主干）和短功能分支，不再建 test、preprod 长期分支（见 `BRANCHING_SPEC.md`）；Git 分支不切换 Spring profile 或 Nacos namespace，也不代表环境已部署。公共约定以 utils 的 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md` 为准，这里只写本仓库用得到的。

引导配置只有两个文件。原来的 dev、test、prod 三份并成了一份（维护者 2026-12-26 定），不要再加别的 profile：

| 文件 | 内容 |
|---|---|
| `application.yml` | 端口、服务名、缺省分组、`spring.profiles.active: ${APP_ENV:prod}`；另有连接池、Seata 与 Flyway 的固定参数（库地址与账号在 Nacos 的 `ai-spring.yaml`） |
| `application-prod.yml` 第一段 | 连 Nacos 的四项、config 与 discovery 的绑定、`spring.config.import` 清单 |
| `application-prod.yml` 第二段 | 带 `spring.config.activate.on-profile: canary`，只写灰度实例与正常实例不同的几项 |

`APP_ENV` 不给或给 `prod` 是正常实例，本机、服务器、容器、Kubernetes 都一样；给 `prod,canary` 是灰度实例。灰度怎么选人、怎么开关、写代码要守什么，见 utils 的 `docs/ai-coding/CANARY_SPEC.md`。

连 Nacos 的四项写在 `application-prod.yml` 里当缺省值（维护者 2026-12-25 定，不要再去掉），拉下代码就能连上，都能用同名变量覆盖：

| 配置键 | 取值 |
|---|---|
| `custom.nacos-ip` | `${GITHUB_NACOS_SERVER_ADDR:<现在这台 Nacos 的 host:port>}` |
| `custom.namespace` | `${GITHUB_NACOS_NAMESPACE:github-dev}` |
| `custom.nacos-username` | `${GITHUB_NACOS_USERNAME:github-dev-app}` |
| `custom.nacos-password` | `${GITHUB_NACOS_PASSWORD:<应用账号的口令>}` |

- 命名空间 ID 就是环境名。现在只有一套环境，名字沿用最早的 `github-dev`，它就是正式在用的那一套。账号是应用账号，不是管理员。
- 本仓库公开，写在这里的地址与口令随之公开，靠的是这台 Nacos 只在内网可达。换地址或口令时 9 个服务一起改，utils 的配置校验会点名漏改的服务。
- 覆盖时进程环境变量优先，其次是工作目录下私有的 `config/application-prod.yml`（也可用 `.yaml` 或 `.properties`；并存时以 `.properties` 为准；权限 0600，已加入 `.gitignore`），都没有才用缺省值。服务器、容器与 Kubernetes 用进程环境变量（Kubernetes 经 values 与 Secret）。IDE 的 working directory 必须是本仓库根目录，`bootRun` 默认就是。
- 变量设成空串不算没提供：不报错、也不用缺省值，Nacos 客户端把空地址回落到 127.0.0.1:8848、把空命名空间当成 public。不要留空的键。
- `GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 与更早的 `NACOS_NAMESPACE` 都不再读。不得指向公司 dev 临时替代。

真实中间件、业务开关和密钥都在 Nacos，不将业务配置搬回引导配置。

config 与 discovery 共用 custom.nacos-ip/custom.namespace。Dubbo 等独立 SDK 也必须显式引用它们（2.1.0 起 ai 不再连 Nacos AI Registry）；独立 SDK 的 username/password 不能假设继承 Spring Cloud 配置。Gateway 不承担业务认证。

个人环境的可提交模板、私有渲染、CAS 发布、数据库与统一 X File Storage 入口统一见同级 utils/ops/README.md。渲染用的私有输入保存在 ~/.config/kellen-github/，不进 Git。前端不连接 Nacos，后端 base URL 沿用 http://localhost:7100。

当前个人 Nacos 的控制台使用 18080，Spring Cloud/SDK server-addr 使用 8848，客户端 gRPC 使用 9848；控制台 URL 不能直接作为 server-addr。管理员账号与别的凭据只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret），不进仓库。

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
