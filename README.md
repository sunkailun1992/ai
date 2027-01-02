# ai

`ai` 是 AI 患者分析助手的主业务服务，基于 Java 21、Spring Boot、Spring Cloud Alibaba、Nacos 3.x、MyBatis-Plus 和 Gradle Wrapper 构建。

个人公共包是 `com:utils`（版本以 `build.gradle` 为准），跨服务契约固定为 `com:rpc-api:2.0.0`。个人与公司共用私有 Maven 地址，utils 分别使用 `com` 与 `com.kellen` group 隔离；Java 包名保持 `com.kellen.*`。

本服务只负责登录身份编排、文件 token、聊天记忆和调用审计。真实模型执行已经拆到 `ai-agent`，主服务经 Nacos 服务发现直连 Agent 接口，不再保留 Spring AI 模型客户端、本地 Qdrant RAG 执行链、本地 Provider 切换或本地模型兜底；知识检索经 `rag` 服务的 RPC 完成。

代码分支只保留 `main`（正式主干）与短功能分支。分支不自动改变运行 profile；完整功能进入远端 main 并核对后，按本任务授权清理本地与远程功能分支，保护未合、其他 worktree 占用及长期分支。细则见 [分支管理规范](docs/ai-coding/BRANCHING_SPEC.md)。

## 本地启动

缺省 profile 是 `prod`，直接启动就行：`application-prod.yml` 里写着连 Nacos 的地址、命名空间、账号与口令缺省值，连的是现在唯一的一套环境 `github-dev`。IDE 的 working directory、`./gradlew bootRun` 和 `java -jar build/libs/ai.jar` 的当前目录都用本仓库根目录。

要连别处时用进程环境变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_GROUP`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` 覆盖缺省值，本机、服务器、容器与 Kubernetes 都一样，不再建私有的 `config/application-*.yml`。变量设成空串不算没提供，不报错、也不用缺省值，Nacos 客户端把空地址回落到 `127.0.0.1:8848`、把空命名空间当成 public，所以不要留空的键。控制台使用 `18080`，客户端/SDK 使用 `8848`，SDK gRPC 连接使用 `9848`，不能把控制台端口当客户端地址。

灰度实例用 `APP_ENV=prod,canary` 启动：注册名变成 `ai-canary-<标签>`，不灌演示内容，没带有效灰度凭据的请求一律拒绝。谁走灰度由 Nacos `canary.yaml` 的名单与比例决定，怎么开关、代码要守什么见 utils 的 `docs/ai-coding/CANARY_SPEC.md`。

除了引导配置里这一组 Nacos 连接（本仓库公开，靠这台 Nacos 只在内网可达），别的凭据只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret）。完整约定见 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`。

## 核心能力

- 统一 AI 入口：`POST /api/ai/chat` 要求已验证 User 身份的 SSE 对话入口。
- Agent 委托：经 utils 的内部 HTTP 客户端在 Nacos 服务发现里选 `ai-agent` 的实例，调用患者分析接口。
- 患者分析助手：角色 Prompt 存在 `ai_role_prompt`，主服务解析后传给 `ai-agent` 执行。
- 数据库记忆：`ai_chat_memory` 只保存普通对话 user / assistant 文本上下文。
- 调用审计：`ai_chat_message` 保存请求、响应、Agent、媒体摘要和错误摘要。
- 私有文件：通过 DB 控制面与 X File Storage 统一接入阿里云 OSS / 腾讯 COS / S3 兼容存储（RustFS 等），保留既有文件的 token 展示模式；存储管理不等于新 User 直传 API。

## 技术栈

- Java 21
- Spring Boot 4
- Spring Web / WebFlux
- Spring Cloud Alibaba Nacos
- Nacos 3.x 客户端（服务发现与配置中心）
- MyBatis-Plus
- PostgreSQL 18
- Gradle Wrapper
- H2 Test Runtime

项目使用 Gradle Wrapper，不使用 Maven。

## 调用链

```text
AiDialogueController
  -> AiDialogueService
    -> AiAgentClient
    -> AiRolePromptService
    -> DbChatMemoryService
    -> MediaInputValidator
    -> ChatAuditService
```

职责边界：

- `AiDialogueController`：HTTP 入参、路径映射和 SSE 返回。
- `AiDialogueService`：角色 Prompt、记忆裁剪、Agent 调用和审计。
- `AiAgentClient`：经 utils 的 `FleetInternalHttp` 按服务发现调用 `ai-agent`（熔断、超时与对端身份核对都在里面），不保存本地 baseUrl 兜底。
- `DbChatMemoryService`：保存主服务可控的普通对话记忆，不实现 Spring AI ChatMemory。
- `MediaInputValidator`：校验附件 URL 数量、协议、Content-Type 和 MIME。

## Nacos 配置

`application.yml` 只负责选 profile；`application-prod.yml` 连接 Nacos 并导入本服务需要的 Data ID，清单见 [AI 编码指南](docs/ai-coding/AI_CODING_GUIDE.md)“必要配置”。基础设施地址统一由 `reuse-configuration.yaml` 维护，业务配置不写裸 IP；模板、私有渲染与发布见 utils 的 `ops/README.md`。

`ai-spring.yaml`（位于全局 Nacos 配置 group `DEFAULT_GROUP`）放本服务的框架与环境配置。`ai.dialogue.*` 等业务键都有代码缺省值，要改时才写进去，改后重启生效。2.1.0 起 ai 经服务发现直连 ai-agent（utils 的内部 HTTP 客户端 `FleetInternalHttp`），不读 Nacos AI Registry 的 AgentCard，也不配 `ai.agent-registry.*`；Agent 不可用时对话按失败返回，不会绕回本地模型执行。

不再配置这些主服务本地能力：

- `spring.ai.*`
- `ai.provider`
- `ai.deepseek.*`
- `ai.google.*`
- `ai.qwen.*`
- `ai.agent-client.base-url`
- `ai.agent-registry.*`（2.1.0 删除）
- `ai.agent-client.timeout`（2.1.6 删除：等 ai-agent 的时限统一由 utils 的 `fleet.http.internal.*` 给，见下文 2.1.6 一节）

主服务不直连 Qdrant，`qdrant.yaml` 已退役删除；知识检索通过 `rag` 服务的 RPC 完成，新增向量库操作必须有明确业务入口和开关。

检查 Nacos 配置：

```bash
NACOS_ADDR=http://<NACOS_HOST>:8848 NACOS_NAMESPACE=<环境名> NACOS_USERNAME=<只读账号> NACOS_PASSWORD=<口令> bash scripts/check-nacos-ai-config.sh
```

脚本会先探测 Nacos 版本，再按版本读取 `ai-spring.yaml`、`ai-agent-spring.yaml` 与 `reuse-configuration.yaml`：口令类字段按单行“键: 值”遮掉（多行值和 URL 里内嵌的口令遮不到；3.x 接口返回单行 JSON，从第一个口令类键起整行遮掉），输出只在本机终端看、不外传；`reuse-configuration.yaml` 以外出现私网地址时提示。`NACOS_ADDR` 必填、不带默认值，namespace 缺省 `github-dev`；2.1.0 起 ai 不读 AgentCard，脚本也不再读。

不要把主服务入口 `/api/ai/chat` 配成 Agent 执行接口。

## 数据库表

- `ai_chat_message`：聊天审计记录。
- `ai_chat_memory`：模型上下文记忆。
- `ai_role_prompt`：患者分析等角色 Prompt。
- `ai_file_object`：私有文件元数据、持久化存储平台和展示 token。

表结构只由本服务 `src/main/resources/db/migration` 的 Flyway 迁移管理；已提交的迁移文件不修改，改结构只新增 `V<下一个>__<说明>.sql`；新库保持空库，由服务首次启动时的 Flyway 建表，不手工执行任何公共脚本。迁移为 V1 现有结构快照（含存储设置初始行，只在空库执行）、V2 删除 `ddl_history`、V3 审计列改名、V4 删除没人读写的列、V5 删除 8 张没人读写的空表并把存储三表的审计时间统一为 `timestamp(0)`；已有的库由 `baseline-on-migrate` 把版本 1 登记为基线。Seata AT 的 `undo_log` 在 `V1__baseline.sql` 里；数据源块固定 `spring.datasource.dynamic.seata: true`，不设总开关；建池时 Seata AT 代理就检查该表，utils 在创建任何 Bean 之前先执行 Flyway 迁移，新空库首次启动即建出该表。个人空库不自动导入业务角色种子；Java 演示种子须显式设置 `ai.bootstrap.seed-demo-content=true`。快速业务回归使用 H2；PostgreSQL 差异另由真实 PG 测试验证。

排序列改名（第6阶段第三部分，1.9.6）：`V8__rename_sorting_to_sort.sql` 把 10 张表的 `sorting` 改名 `sort`，对应 utils 2.0.9 的 `EntityBase.sort`。Flyway 社区版没有撤销迁移，这次也没有改名前的备份（迁移在服务启动时先执行了），所以回退不靠还原备份，而是反向改名：停掉依赖 utils 2.0.9 的服务；确认 `undo_log` 为空（Seata AT 的回滚镜像记的是列名）；在一个事务里把这 10 张表的 `sort` 改回 `sorting`，并删掉 `flyway_schema_history` 里 V8 这一条（不删的话旧服务照样能启动，但以后重新升级时 V8 不会再跑，新代码就找不到 `sort` 列）；本服务换回 1.9.5、utils 换回 2.0.8，admin-web 同时退回 1.2.3。逐库回退脚本与手册由维护者保存在本机备份目录，不进本仓库。


PostgreSQL 数据源用 dynamic-datasource 原生配置：`application.yml` 的 `spring.datasource.dynamic` 块放连接池与 Seata 参数，Nacos 的 `spring.datasource.dynamic.datasource.master/gray` 放地址与账号，驱动为 `org.postgresql.Driver`；JDBC URL 不带 `connectTimeout`、`socketTimeout`。字符字段使用 ICU `fleet_general_ci` 保留常用大小写、重音不敏感的等值、唯一键和 `LIKE` 查询；这不等于完整复刻 MySQL Unicode 权重或尾空格规则，迁移前必须检查唯一键碰撞和尾空格。PG 18 的 nondeterministic collation 支持 `LIKE`，不要将现有查询改成不支持该排序规则的 `ILIKE` 或正则匹配。

真实 PG 结构回归（`PostgresqlSchemaIT`、`StorageMinioRetirementMigrationIT`）在 `src/integrationTest`：utils 的 fleet-test-support 在 CI 里起临时 PostgreSQL 18 容器，每个测试独占随机 schema，结束只删自己的 schema；本机没有 Docker 时整类跳过，CI 的汇总检查（`scripts/check-integration-tests.py`）不许有跳过。不连 NAS，也不需要测试库凭据。H2 回归不能代替 PostgreSQL 验收。
AI 表使用 `bigint GENERATED BY DEFAULT AS IDENTITY` 保留迁入主键，并由应用填充公共 `update_time`；保留现有和运行时 `created_at` / `updated_at` 字段，同时补齐公共治理字段；数据库列 `version` 固定表示乐观锁，业务版本使用 `prompt_version`、`template_version` 等明确列名。

## 开发规则

- 主服务不得重新引入 Spring AI 模型执行依赖。
- 主服务不得重新引入 `system_parameter.ai_provider` 这类本地 Provider 切换。
- 新增 RAG、MQ、Seata、Qdrant 等能力时，先确认是否属于主业务服务；纯 Agent 能力优先放到 `ai-agent` 或独立 Agent 服务。

## 验证

```bash
./gradlew test --no-daemon
bash -n scripts/check-nacos-ai-config.sh
NACOS_ADDR=http://<NACOS_HOST>:8848 NACOS_NAMESPACE=<环境名> NACOS_USERNAME=<只读账号> NACOS_PASSWORD=<口令> bash scripts/check-nacos-ai-config.sh
```

2026-11-11 前那一批的通用安全、隔离与验证边界见 [安全与架构说明](docs/security-architecture-sync.md)（历史批次记录，不再维护）；现行的身份与隔离见本文“AI 可信身份与会话隔离”一节与 utils 的 `docs/ai-coding/AUTH_SPEC.md`。

## 服务镜像

`ci.yml` 的 `Service Image` 任务调用 utils 的可复用工作流 `service-image.yml`，把这个仓库构建成镜像，并核对镜像配置、证书能不能并入信任库、应用取不到 Nacos 配置时会不会明确失败。推送到 `main` 才发布到 GHCR（`linux/amd64` 与 `linux/arm64`，带物料清单与签名的来源证明），拉取请求和手动触发不发布。标签、按摘要引用和核对签名的办法见 utils 的 `ops/image/README.md`。

同一个镜像可以部署到任意环境，也能当灰度实例跑（部署时给 `APP_ENV=prod,canary`）。引导配置随 jar 进了镜像，所以镜像里带着连 Nacos 的缺省值，其中有应用账号的口令。部署不靠这些缺省值，`APP_ENV`、`GITHUB_NACOS_*` 等变量都在部署时给：服务器上用 utils 的 `ops/compose/services`，Kubernetes 用 utils 的 `ops/k8s/fleet`。

## 本批可观测性接入

公共能力精确消费 `com:utils:1.6.2`（公共制品和消费者须先完成 Maven Local 验证，再发布匹配 main 制品）。九服务共享 `actuator.yaml` 暴露 health/info/prometheus；除 health 外仍要求 `actuatorReq` 运维令牌，空值或错误值失败关闭。`logging.yml` 使用 ECS 固定字段白名单，未知 MDC、原始消息、正文和异常不进入采集结果；OTel agent 标准 `trace_id/span_id` 与业务会话 ID 分开。应用指标带固定 application/environment 标签，禁止动态业务 ID。

Admin/Zipkin 模板与三 profile 的 imports 已退役。服务 JVM 的可选 OTel agent 由统一启动入口负责，不通过全局 JAVA_TOOL_OPTIONS 注入 Gradle 或测试。部署时 Java 指标只由 Micrometer Prometheus 提供，OTEL_METRICS_EXPORTER 与 OTEL_LOGS_EXPORTER 均为 none；监控组件、配置发布和实际采集仍须独立验证。回滚须恢复匹配的制品与配置，先恢复旧 dataId 再回退旧消费者，不能用已删除的配置项假装完成回滚。

个人业务 PostgreSQL 迁移基线服务版本为 `1.6.0`，首版公共库为 `com:utils:1.6.0`（传递安全采集库 `com:fleet-observability:0.1.1`）。版本和本机构建通过不代表目标环境已切库，正式迁移与运行态验收另行记录。

个人 Java 服务已移除 XXL-JOB 依赖、执行器配置与演示任务，不再读取 `xxl-job.yaml`。Conductor OSS 作为 NAS 独立服务通过 REST 接入；当前未接入业务 Java 调度接口，不添加 Java 21 SDK 或虚构任务开关。其他环境仍使用的 NAS 容器不由本次个人源码退役处理。

## PostgreSQL 启动修复补丁

PostgreSQL 启动修复补丁版本为 `1.6.4`，公共依赖精确固定 `com:utils:1.6.2`，接入 PostgreSQL/Druid 超时单位修复及事务化、失败即拒绝启动的 DDL 执行。原定连接 3 秒、读取 30 秒预算保持，RPC 契约 `com:rpc-api:1.0.8` 与轻量采集库 `com:fleet-observability:0.1.2` 保持。公共制品、Jar 构建、服务器与 IDEA 原生启动须分别验证，修改依赖不代表目标环境已恢复。

本次公共观测补丁通过 `com:utils:1.6.2` 精确传递 `com:fleet-observability:0.1.2`，修复 Servlet Security 在 ERROR 分派中再次拒绝导致终态缺失的问题；认证和错误响应保持。源码与测试通过后，目标进程和追踪/日志联结仍须单独读回验收。

`1.7.4` 为第1阶段底座升级：Java 21、Gradle 9.9.1、Spring Boot 4.0.9、Spring Cloud 2025.1.4、Nacos 客户端 3.3.0，公共依赖 `com:utils:1.6.6`（传递 `com:fleet-observability:0.1.4`）与 `com:rpc-api:1.0.9`，OTel BOM 1.67.0 对齐 Java agent 2.33.1。业务接口与配置不变；运行环境须为 Java 21。

`1.7.6` 将公共依赖升到 `com:utils:1.6.7`：修复 Dubbo 上下文透传过滤器拿不到 Spring 绑定的灰度与租户配置（提供方误拒全部灰度授权、灰度实例不带授权也放行、自定义租户头名不生效），本服务代码不变。

`1.9.0` 是第5阶段（不兼容）：公共依赖升到 `com:utils:2.0.1` 与 `com:rpc-api:2.0.0`，身份改由 Keycloak 资源服务器给出；删除旧会话 RPC 客户端、HMAC 服务签名（`X-Open-*`）与 `ai.agent-client.auth.*` 配置，调 ai-agent 改为令牌交换；控制器不再读 `Authorization` 头，三处平台管理门禁统一为 `ROLE_PLATFORM_SUPER_ADMIN` 加 `user:auth:manage`；profile 不再导入 `security-jwt.yaml`。需与 ai-agent 0.4.0、网关 BFF 一起切换。

`1.9.1` 调 ai-agent 时带 `X-Tenant-Id`（本轮已验证的活动租户）：ai-agent 0.4.0 起是 utils 资源服务器，按它经 user 业务上下文核实活动租户，多租户用户选了非默认租户时正文租户才对得上；启动类说明改为资源服务器。

`1.9.2` 将公共依赖从 `com:utils:2.0.1` 升到 `2.0.5`，修复业务上下文的 Dubbo 引用：此前 utils 把引用写成资源服务器自动配置里的嵌套配置，本服务主类在 `com.kellen` 包、默认组件扫描覆盖 utils，嵌套配置被提前当作普通配置处理，早于 `@EnableDubbo` 登记引用注解处理器，引用建不出来，所有用户令牌都按“用户不存在”返回 401（2.0.4 改为单独的自动配置，只由 imports 文件加载）；引用与本服务其他 Dubbo 引用一样在启动时不初始化（2.0.5，`init = false`），第一次需要业务上下文的请求才初始化并连接。另带上 2.0.3 的受保护资源元数据（`authorization_servers` 声明为 Keycloak 签发方）；完整上下文测试不配注册中心，2.0.5 起照常启动。本服务代码不变。

`1.9.3` 去掉 dev、test、prod 三套配置里 Nacos 账号与口令的默认值（原为 `nacos`，即 Nacos 管理员账号）：`custom.nacos-username`、`custom.nacos-password` 只引用 `GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`，缺值时启动即失败，不再静默以管理员登录（CWE-1392 默认凭据）；值由私有环境提供（IDEA 的 env 文件、Jar 的 application.properties 或容器同名环境变量）。

`1.9.4` 将 `com:utils` 升到 `2.0.6`：服务没配受众时只收受众含 `github-api` 的令牌（落实“受众默认 github-api”，漏配不再变成不校验受众）；本服务的 Nacos 配置照旧显式写受众，行为不变。

`1.9.5` 将 `com:utils` 升到 `2.0.8`（第 5 阶段推迟的小问题）：令牌有效但 user 里没有该用户时由 401 改 403「账号未开通」，网关 BFF 不再反复重新登录；资源服务器核对令牌的 `user_id` 属于它的 `sub`（OIDC Core §5.7），不一致回 403；`iat` 必须有且不能晚于当前时间 60 秒以上；没有业务上下文提供方时启动失败。

`1.9.6` 为第6阶段第三部分（不兼容）：`com:utils` 升到 `2.0.9`，实体基类的排序字段 `sorting` 改名 `sort`；V8 把 10 张表的 `sorting` 列改名 `sort`（列注释、默认值与数据随列保留，无相关索引），H2 测试建表脚本、表结构测试（加 `noTableKeepsSortingColumn`）、编码规范与示例同步改名。迁移与回退见上文表结构一节的“排序列改名”。

`1.9.7` 将 `com:utils` 升到 `2.1.0`（修 C0110）：资源服务器经 Dubbo 向 user 取业务上下文时，请求还没到 user 的失败（Triple 连接断开待重连的 UNAVAILABLE、没有可用提供方）按指数退避加抖动重试，不再第一次就回 503；接口、配置与 Dubbo 引用不变。

`1.9.8` 将 `com:utils` 升到 `2.1.1`：全部同步 Dubbo 调用改由调用端统一重试——请求没发出（连接待重连、提供方暂被移出可用列表）时在这次调用的超时内退避重试；提供方声明了幂等的方法，请求发出后的连接类失败也重试，最多 3 次并受重试预算约束；超时与业务异常不重试，2.1.0 的业务上下文查询重试随之去掉。本服务经 Dubbo 调 rag 的 `RagRetrievalRpcService.retrieve`（rag 已声明幂等）因此也受第二层保护。

`1.9.9` 将 `com:utils` 升到 `2.1.2`：关掉 Dubbo 自带的 Spring Security 认证传递，调用方的认证对象与访问令牌不再随 Dubbo 调用出服务；灰度授权在认证之前写入，认证阶段取业务上下文的 Dubbo 调用按灰度路由，本机经网关的请求不再因选不到提供方返回 503；业务上下文缓存按灰度和稳定分开（Redis 键加路由段），灰度核验没通过的请求不经过缓存。本服务代码不变。按 VERSIONING_SPEC，下一次升版是 `2.0.0`。

`2.0.0` 将 `com:utils` 升到 `2.1.3`：加服务身份与 Dubbo mTLS（设计第一期），缺省 `off`、行为与 2.1.2 相同。Nacos 分组 `FLEET_SECURITY` 的策略改成 `permissive` 或 `strict` 并重启后，本服务用 OpenBao 签发的证书（`spiffe://github-dev/ai`，24 小时，到期前自动续期）与其他服务做双向 TLS，提供方按策略里的调用方名单放行；私有目录、OpenBao 地址、信任包指纹三个值走 OS 环境变量（`FLEET_SECURITY_IDENTITY_DIRECTORY`、`FLEET_SECURITY_IDENTITY_OPENBAO_URI`、`FLEET_SECURITY_IDENTITY_BUNDLE_SHA256`，见 kellen-workspace `docs/service-environment.md`）。本服务代码不变。版本按 VERSIONING_SPEC 的逢 9 进位从 `1.9.9` 升到 `2.0.0`，不是新的发布线。

`2.0.1` 将 `com:utils` 升到 `2.1.4`：修 2.1.3 在 `permissive`、`strict` 下拒掉 Dubbo 自己取提供方元数据的调用：元数据引用不带过滤器链，建流时线程上没有期望，2.1.3 按“没有期望”拒绝；2.1.4 起按这次调用自带的接口名用同一规则求期望（框架接口接受信任域内任意身份）。本服务代码不变。

`2.0.2` 将 `com:utils` 升到 `2.1.5`：收掉服务身份第一期补审的问题：启动模式不是 `off` 时，服务或引用最终的 filter 配置去掉了身份过滤器就启动失败；不经过滤器链的调用只认 Dubbo 取元数据的 `MetadataService`、`MetadataServiceV2`，其余按“没有期望”拒绝；推送的安全策略按 SPIFFE ID 校验，写错不再中断配置刷新，启动时策略不合法直接启动失败；续期遇到虚拟机错误先记 ERROR，OpenBao 客户端的 HTTP 调试日志会带出凭据时记 WARN。本服务代码不变。

`2.0.3` 将 `com:utils` 升到 `2.1.6`：修 2.1.5 的回归：2.1.5 的身份过滤器守卫把 Dubbo 自己在内部模块导出的 `MetadataService`、`MetadataServiceV2`（Dubbo 固定 `filter=-default`）也拦下了，提供方不导出元数据服务，消费方本地元数据缓存未命中时找不到服务；2.1.6 起守卫只放过内部模块里这两个接口，业务模块里的同名接口与 Dubbo 其他内部服务照常核对。本服务代码不变。

`2.0.4` 将 `com:utils` 升到 `2.1.7`：收掉服务身份第一期推迟的 7 条小问题：建流时连接未就绪（取不到连接、握手没在本次调用剩余时间内完成、握手途中断开）不再算身份拒绝，标“未发出”交给统一重试；injvm 调用按本地放行，引用不是 Triple 协议族（tri、grpc）的远程协议两种模式都拒绝，没写协议的引用限定为 tri,grpc；身份文件换证书刷盘，启动时私钥与证书不配对用 AppRole 重新取证；运行中改用 AppRole 时先核对信任包指纹；换证书刷新连接时保住并发的断线重连。本服务代码不变。

`2.1.0` 将 `com:utils` 升到 `2.2.2`（服务身份第二期：内部 HTTP mTLS；utils 2.2.2 起身份过滤器挂到每一条安全链，HTTP 启动模式不是 off 时有链缺它就启动失败；内部 HTTP 客户端在 TLS 模式下不按注册中心元数据退回明文。），ai 直连 ai-agent：
- `AiAgentClient` 经 utils 的内部 HTTP 客户端 `FleetInternalHttp` 在 Nacos 服务发现里选 `ai-agent` 的实例，内部 HTTP 打开时走 mTLS 并核对对端身份是 ai-agent；不再读 AgentCard 地址、不再绕回网关。删掉 `AiAgentCanaryRoute`、`AiAgentRegistryClient` 与 `NacosAiAgentRegistryClient`，dev 配置删 `ai.agent-client.canary`，Nacos `ai-spring.yaml` 删 `ai.agent-registry`。
- 灰度照旧由 ai 给 ai-agent 重签授权：带有效授权时流式分析与模型查询都只到 `ai-agent-canary-<标签>`，选不到就失败、不回落稳定实例；授权快照在调用线程上取下随请求带进去。
- 取消流式分析（用户关掉页面）时，到 ai-agent 的连接随之关闭（utils 2.2.1 起的 WebClient 用 Netty 连接器）。
- ai-agent 在 Nacos AI Registry 登记的 AgentCard 地址不变，仍是网关的公开地址，供外部客户端使用。

`2.1.1` 将 `com:utils` 升到 `2.2.3`，修 2.1.0 对话调不通 ai-agent（`AI Agent 令牌获取失败`）：内部 HTTP 客户端的负载均衡在 `boundedElastic` 线程上选实例（Nacos 的响应式服务发现在那条线程上取），排在后面的令牌过滤器从 Spring Security 的 Reactor 上下文取当前用户，而那里的值到第一次读取时才从当时线程取，换线程后取不到，令牌交换失败。`AiAgentClient` 改用 utils 的 `webClientConfiguration`（Spring Security 文档的 `oauth2Configuration()` 写法），建请求时就记下当前用户与 servlet 请求。测试替身的服务发现也改成在 `boundedElastic` 线程上取实例，与 Nacos 一致（`AiAgentClientTokenExchangeTest` 先红后绿）。回滚：退回 2.1.0（对话仍会失败）。

`2.1.2` 将 `com:utils` 升到 `2.2.5`（服务身份第三期：事务令牌），ai 的请求身份带上本请求的事务令牌会话：
- `AiRequestIdentityResolver` 从认证结果取会话（资源服务器开的，第一次要用时才向 user 申请）；`AiRequestIdentity.bindUser()` 在绑定用户的同一处把会话绑到线程上，`suspendUser()` 同时解除。对话编排在 Reactor 线程上经 Dubbo 调 rag 时，utils 的消费方过滤器因此取得到本请求的令牌（`RagRetrievalRpcService` 要求用户上下文）。
- `AiAgentClient` 调 ai-agent 的流式分析时照旧做 RFC 8693 令牌交换，另在 `Txn-Token` 头带事务令牌；ai-agent 核对它与访问令牌属于同一用户后，沿用它调 ai-memory。令牌由排在最前的 WebClient 过滤器在 `boundedElastic` 线程上取，不占订阅线程；也不在建请求之前取，因为令牌交换的当前用户是建请求时记下的。用户上下文模式 `off`、会话拿不到令牌时不带这个头；模型查询不带。
- 申请失败时：strict 计 `fleet.user.context.decisions{link=http,side=consumer,result=rejected,reason=acquisition_failed}`，返回「[AI Agent 令牌获取失败] 请稍后重试」，不调 ai-agent，也不换访问令牌；permissive 计 `would_reject`，不带头照调。
- 回滚：退回 2.1.1（用户上下文模式须为 `off`）。

`2.1.3` 将 `com:utils` 升到 `2.2.6`（服务身份第三期终审修复）：本服务代码不变。取不到事务令牌的公钥集合时，验证报暂不可用（strict 回 503），不再记成令牌无效；沿用入站事务令牌、请求又没带租户头时，按令牌里的租户取业务上下文。回滚：退回 2.1.2。

`2.1.4` 将 `com:utils` 升到 `2.3.0`，Spring Boot 升到 `4.1.3`、Spring Cloud 升到 `2025.1.5`（4.0.x 的免费支持 2026-12-31 结束）：本服务代码不变。回滚：退回 `2.1.3`（Boot 4.0.9、utils 2.2.6）。

### AI 可信身份与会话隔离

`/api/ai/chat` 和 `/api/ai/memory/{conversationId}` 要求 Keycloak（`github-dev` 域）签发、受众 `github-api` 的访问令牌。校验由 utils 的资源服务器完成（签发方、受众、有效期、只收 RS256），再经 Dubbo 向 user 服务取业务上下文（用户、活动租户、部门、权限码与角色，`X-Tenant-Id` 只能在用户所属租户里选）；停用用户与不可访问的租户返回 403。控制器经 `AiRequestIdentityResolver.current()` 取本轮身份，不读 `Authorization` 头。匿名、伪造用户/租户头与无效令牌不能开启 scoped RAG/Memory。`sourceTenantId` 仍是业务来源分区，不是授权身份。

内部会话键为经过验证的租户、subject 和客户端原始 `conversationId` 的固定摘要。SSE 继续返回文本数据和既有 typed error，客户端每轮传同一个原始 ID，不能把内部键当作新的公开会话 ID；直接传 `fleet_...` 也会按当前身份重新隔离。

本轮身份在入口捕获为不可变值（只含业务上下文与本请求的事务令牌会话，不含访问令牌），装配期的查询与写库、调 rag、异步审计与记忆回调都在当前执行线程绑定本轮租户与用户（连同事务令牌会话）并恢复旧状态，审计列的创建人、更新人与创建部门因此取登录用户；纯 HTTP 订阅阶段临时清空 ambient 租户与用户，防止新 worker 继承。调用 Agent 时由 utils 的出站过滤器做 RFC 8693 令牌交换（客户端注册 `github-ai-agent`：当前用户的令牌换成受众 `github-ai-agent`、`azp=github-ai` 的令牌），令牌只在 Authorization 头里，不进正文、日志或异常；令牌端点拒绝或超时（缺省读取 10 秒）时返回 `event:error` 的「[AI Agent 令牌获取失败] 请稍后重试」，不调用 Agent。流式分析另在 `Txn-Token` 头带本请求的事务令牌（2.1.2 起），strict 下取不到时同样提示、不调用 Agent。目标地址只允许无嵌入凭据的 HTTP(S) 与两个已知接口路径。源码测试、HTTP 测试与真实整链读回分别验收。

从 1.6.8 起，成功、失败和取消审计均由 `ChatAuditService` 接收本轮已验证身份，将其 `tenantId` 显式写入 `ai_chat_message.tenant_id`。身份缺失、租户为空或超出既有列的 64 字符边界时，在 SQL 前拒绝；不从来源分区、线程上下文或数据库默认租户补值。即使 `tenant.enabled=false`，审计仍保存实际调用租户。异步回调的租户绑定与上下文恢复继续保留，平台模型、Prompt、存储等全局配置的作用域不变。此次仅修复后续写入，不增加 DDL，也不推断或回填历史默认租户 `1` 的记录。真实 MyBatis/H2 PostgreSQL 模式回归保留数据库默认 `1`，覆盖 A/B 成功、失败、取消及 worker 复用；实际部署后的审计读回另行验收。

### Agent 流式响应协议

患者分析请求显式发送 `Accept: text/event-stream`。Agent 响应必须为 HTTP 2xx 并声明 `text/event-stream`（允许 charset 等参数），不能将 JSON、普通文本、缺失或非法 Content-Type 当作模型输出。协议失败仅使用固定 `AI_AGENT_STREAM_PROTOCOL_INVALID`，不把上游正文或响应头带入异常。HTTP 4xx/5xx 保留原有 `WebClientResponseException` 状态处理；其他非 2xx 均拒绝，重定向即使带合法 SSE 也不接受，不自动跟随或重试。

合法 SSE 在 EOF 前必须至少提供一个解码后长度大于零的 data 片段；空响应、空 data，以及只有心跳注释或 id/event 元数据的 EOF 以 `AI_AGENT_STREAM_EMPTY` 失败，不能触发成功指标或成功审计。仅跳过空字符串，不 trim，空格等有效文本片段保留原顺序。取消仍直接向上游传播并关闭连接，不以空流错误覆盖取消。回环 HTTP 合同覆盖合法 SSE、异常协议、HTTP 错误和实际连接关闭；本机测试通过不代替真实七服务整链验收。

接口失败事件与配套升级见 [typed SSE 合同](docs/typed-sse-contract.md)。功能退役范围和数据清理边界见 [退役说明](docs/feature-retirement.md)。


### 全局默认模型写入权限（1.6.6）

`PUT /api/ai/model-selection` 修改的是全局 `default-agent-provider` 数据库配置，只允许同时拥有 `PLATFORM_SUPER_ADMIN` 身份和 `user:auth:manage` 权限的活跃 User access JWT。每次写入先调用认证中心验证令牌生命周期，再校验同一签名 JWT 的用户、租户与 RPC 身份一致；客户端请求头、普通登录、租户管理员、角色名称或字符串形式的权限不能替代该校验。撤销令牌、RPC 不可用或身份不一致均拒绝写入；合法身份缺少平台管理条件返回 403。GET 查询与启动时加载默认值保持既有行为。

`AiModelSelectionAuthorizationHttpTest` 使用真实 HTTP、安全过滤器、全局异常处理器和 MyBatis-Plus/H2 Repository，验证拒绝请求不会改变全局值、更新时间或行数，且实际平台管理员可以保存当前供应商。User RPC 和 Agent 模型信息只在进程边界使用合成替身，不调用真实模型。该回归不能替代部署后的活跃令牌、实际权限与数据库读回验收；不需要更改 Nacos、RPC DTO 或共享安全开关。

## 1.6.7 配置控制面

模型配置以 **LiteLLM 原生管理台** 为部署、凭据、虚拟密钥和额度的唯一管理源。`GET /api/ai/model-control-plane` 只聚合本环境 `/v1/model/info` 白名单目录和有效管理台入口，不执行推理或返回模型密钥；`NOT_CONFIGURED` / `UNREACHABLE` 与真实 `AVAILABLE` 分开。当前任务映射返回空数组，平台运行版本没有可靠接口时为 null，不推定 OCR、音频等业务已完成接入。旧 `/api/ai/model-selection` 继续保留既有业务默认模型合同。

只读模型入口从私有服务环境注入 `AI_MODELCONTROLPLANE_APIBASEURL`、`AI_MODELCONTROLPLANE_APIKEY`、`AI_MODELCONTROLPLANE_CONSOLEBASEURL`；变量名称与 Spring 实际 SystemEnvironment 绑定一致，不增加额外下划线。不把 LiteLLM master key 发给浏览器。

可选的 `ai.model-control-plane.verification-file`（环境变量 `AI_MODELCONTROLPLANE_VERIFICATIONFILE`）指向服务账号持有的本机 JSON。使用规范化绝对路径和普通文件，权限为 `0600` 或 `0400`，路径中无符号链接，文件无额外硬链接。目录及各级父目录由服务账号或受信任的运维管理，其他用户无写权限。文件仅含以下格式的历史实测摘要：

`{"entries":[{"deploymentId":"example-id","modelName":"example-alias","model":"provider/example-model","capability":"CHAT","verificationStatus":"VERIFIED","verifiedAt":"2025-06-01T09:00:00Z"}]}`

服务每次读取目录时核对部署 ID、别名、物理模型、能力四项，只有完全匹配才投影历史状态和 ISO 时间。允许 `VERIFIED`、`FAILED`、`UNKNOWN`，最多 256 项、128 KiB UTF-8。文件缺失、无法读取、内容非法或有重复匹配项时，目录继续可用，未匹配的条目显示未验证。文件由运维根据真实验收更新，建议原子替换。凭据或参数变化可能保留相同部署 ID，应同步撤下或更新受影响记录。记录只代表 `verifiedAt` 时刻的实测。目录凭据权限及上游请求范围保持原样。

存储控制面使用本服务新增的 `ai_storage_configuration`、`ai_storage_setting`、`ai_storage_operation`，唯一来源是 DB。三个 profile 不再导入 `storage.yaml`。基础设施连接、DB/MQ、注册发现和观测配置仍属于 Nacos。运行须独立注入 `AI_STORAGE_KEK_B64`（32 字节随机主密钥的标准 Base64）、`AI_STORAGE_KEK_ID`（非秘密版本标识，默认 v1）及 `AI_STORAGE_ALLOWED_ORIGINS`（逗号分隔的 S3 兼容服务完整 origin 白名单）。KEK 不复用 JWT/LiteLLM，也不从 Nacos/Spring 业务属性读取；缺 key/空 DB 不阻止其它 AI 功能启动，实际文件操作明确不可用。

管理接口统一要求活跃平台超级管理员及 `user:auth:manage`，列表/配置/设置也不能由普通用户读取：

- `GET /api/ai/storage-capabilities`：原生 provider 支持及 TTL/大小边界；支持不代表已配置或健康。
- `GET/POST /api/ai/storage-configurations`，`GET/PUT/DELETE /api/ai/storage-configurations/{id}`：白名单配置管理；列表 page/size/search/provider/uploadEnabled，默认 size 20、最大 100。
- `GET/PUT /api/ai/storage-settings`：默认上传平台与策略 CAS，`expectedSettingsVersion` 对应返回 version。
- `POST /api/ai/storage-configurations/{id}/probes`：`{requestId,expectedVersion,mode:"READ_WRITE"}` 显式有界小对象探针，202 后通过 `GET /api/ai/storage-operations/{requestId}` 查回。

所有 mutator 要求 UUID requestId；config 更新/删除/probe 的 expectedVersion 对应治理 version，不是 configRevision。DELETE 的 requestId/expectedVersion 位于 query。成功使用 ApiResponse.data；失败保留标准安全错误分类，额外提供固定 failureCode，不返回 SDK 正文、密文、签名 URL 或对象 key。相同主体+requestId+请求返回已有操作，不重发外部写；异请求复用返回 `STORAGE_REQUEST_ID_REUSED`。操作 UNKNOWN 是已知结果未知的资源（200），NOT_FOUND 是无记录（404），两者都不允许自动 POST 重发。

provider/platform/endpoint/bucket/region 创建后固定；KEEP 必须省略两项凭据，REPLACE 必须完整提供两项且不接受掩码。COS region 必填并派生标准 endpoint；S3 兼容服务的私有 origin 必须命中引导白名单。TTL 为 60–3600 秒，默认上传 60/读取 1800；上传上限 50 MiB。`uploadEnabled=false` 只阻止新写，原文件按保存的 platform 读取；历史 null platform 使用初始化时绑定、后续不可变的 legacyNullPlatform，不随默认切换。已签名凭证在 TTL 内可能仍有效。引用/default/固定历史映射配置不能删，软删不触及任何物理对象。

存储控制面三表的结构与初始设置行已并入 Flyway `V1__baseline.sql`，不修改 ai_file_object 行。首次受控迁移由运维私有备份旧配置与计数，启动新版本的 typed unconfigured 状态后，以同一管理 API 创建原 legacyPlatform 并 CAS 导入真实 baseDir/TTL/大小/固定 null 映射；不由外部脚本自行加密或直库写业务 SQL。旧 Nacos dataId 仅保留供明确旧版回滚，不是新版本 fallback。

每个 DB revision 独立装载 XFS 原生客户端；首次使用/只读管理查询会按需装载，旧 lease 排空才关闭。APPLIED 只表示本实例已装载该 revision，不能当作存储健康。探针只写固定 owned 前缀的合成对象，记录真实 WRITE/EXISTS/READ/VERIFY_PRIVATE/CLEANUP，finally 一次删除并读回缺失。匿名网络错误/未知状态不能当作私有拒绝，只有明确 401/403 通过。持久 RUNNING 在进程恢复后变 UNKNOWN，不恢复写入；读取使用条件 CAS，不能用迟到 RUNNING 快照覆盖 worker 终态。未能确认清理的操作会阻止配置变更，需运维按精确 owned 对象处理，页面不能批量删除或盲目重试。

本批精确消费 `com:utils:1.6.3`（COS SDK 5.6.283），rpc-api 保持 1.0.8，其余服务不强制升级。离线验证使用真实官方 SDK/XFS 与回环 HTTP，并不证明真实云账号的 ACL/网络可用；每个已配置 provider 的真实读写与隐私拒绝仍须独立运行验收。当前没有历史文件数据时，只能报告原 platform/null 映射 fixture 回归，不能声称恢复已有用户文件。

## 1.6.9 小程序服务端退役

移除微信认证 `/api/auth` 与 `/api/v1/auth` 下的 `wx-login`、`me`、`logout`、`test-domain`，以及 `/api/ai/conversations` 的创建、列表、消息、删除和重命名；不保留空实现或 opaque token 兼容认证。微信用户/会话与 owner 专属会话/展示消息的实体、Repository、Service、请求响应类均不再注册。

移除 `/api/files` 与 `/api/v1/files` 下旧 `upload-policy`、`complete`、`/{fileId}` 元数据和 `/{fileId}/view-token` 刷新入口。保留 `/{fileId}/view?token=...` 的 GET/HEAD、既有文件记录和 token 校验；签名继续固定文件保存的平台，null 平台使用 DB 的 `legacyNullPlatform` 映射，不能换成当前默认平台。`OssFileService` 只使用 DB registry，不再保留旧微信上传入口或测试专用 Nacos OSS 回退构造器；`AiProperties` 不再绑定旧微信/OSS 业务凭据。

普通 User 对话附件仍使用 `attachments` 中已可访问的 HTTP(S) URL（包括合法的既有文件 token view URL），由原 `MediaInputValidator` 检查数量、协议、Content-Type 和 MIME；本批没有创建 User 直传、登记或文件 owner 管理 API，也不把 User subject 复用为旧 Long owner。User SSE、命名空间记忆与审计，以及存储控制面、X File Storage 和平台管理员门禁保持。

现存 PostgreSQL/MySQL 基线中仍包含退役表结构，历史脚本不会因删代码自动 DROP 或清数据；运行库专属数据/表处理必须单独备份、精确迁移并读回。本批不执行数据库删除，不重放真实模型请求。

## 1.7.0 缺失路由的状态与隐私

1.6.9 已移除旧控制器，但原回环路由测试未导入生产 `ApiExceptionHandler`；实际缺失路由会被其兜底异常处理转成 500。1.7.0 为 Spring MVC 的 `NoResourceFoundException` / `NoHandlerFoundException` 增加通用 404 映射，响应沿用 `AiChatResponse`，固定错误码 `AI_RESOURCE_NOT_FOUND`，不回显路径、查询串或异常原文。没有新增退役路由占位控制器，也不把其它失败视为路由验收成功。

未知异常仍返回 HTTP 500，兜底响应只含固定 `AI_REQUEST_FAILED`，不再拼接异常消息，也不记录原始异常文本。真实 Advice 与合成抛错 Controller 的 HTTP 回归覆盖包含合成凭据、内部 URL、SQL 标记的直接/嵌套异常，验证均不回显；已有公开入参错误的 400 状态和定制文案保持。

回归将生产 Advice 与真实 Controller 一起加载，分别开启/关闭静态资源映射，验证全部 21 个退役路由及任意缺失路由均为安全 404，同时保留文件 view GET/HEAD。离线构建与修复后实际部署的重新读回分别验收；首次实际 500 证据保留，不重写成原先已通过。

## 2.1.5 MinIO 退役，S3 兼容改用 AWS SDK v2

- 依赖 utils 2.4.0：它删了 MinIO 平台，S3 兼容存储改走 X File Storage 的 Amazon S3 V2 平台（AWS SDK for Java v2）。NAS 上的 MinIO 服务端换成了 RustFS，在控制台里按“S3 兼容存储”（`S3_COMPATIBLE`）配置：路径式访问，区域留空时按 `us-east-1` 签名；连接 3 秒、读写 5 秒，不重试、不跟随重定向。阿里云 OSS、腾讯 COS 与默认上传平台都不变。
- 控制台的存储类型只剩阿里云 OSS、腾讯 COS、S3 兼容存储；提交 `MINIO` 与未知类型一样返回 `STORAGE_PROVIDER_UNAVAILABLE`。
- Flyway `V9__retire_minio_storage_configuration.sql` 只改数据，整个在一个事务里：历史空平台映射指向 MinIO 配置、又没有平台为空的文件时，映射改成当前默认平台（设置行 `version` 加 1）；然后按控制台删除的同样条件（不是默认平台或历史映射、没有文件引用、没有进行中或待清理的探针）软删除 MinIO 配置。还有删不掉的 MinIO 配置时报 `MINIO_CONFIG_REMAINS`，整个迁移回滚、服务不启动。这时先换回 2.1.4（V9 没有生效，数据不用还原），处理好拦住它的原因再升 2.1.5：它还是默认平台，就在控制台换默认平台；它有探针在跑，就等探针结束。有文件登记在它名下、有平台为空的文件靠它的映射读取、或它的探针清理没有成功，这三种控制台处理不了，要先在库里处理好对应的记录。
- `AGENTS.md` 要求默认与历史空平台映射保持稳定、被引用的配置不许删。V9 是一次性例外：只在映射指向的 MinIO 服务端已经不在、且没有平台为空的文件时才改映射；规则本身不变。
- 回滚：停 ai，换回 2.1.4（utils 2.3.0）。V9 的数据改动不影响旧版本启动；要连数据一起还原，在一个事务里把那条 MinIO 配置的 `is_deleted` 改回 `false`、设置行的 `legacy_null_platform` 改回原平台，并删掉 `flyway_schema_history` 里 V9 这一条（不删的话以后重新升级时 V9 不会再跑）。

## 2.1.6 服务间熔断限流：对话心跳、附件总时限、查模型计入熔断

- 依赖 utils 2.5.1（fleet-resilience 1.0.0、fleet-observability 0.1.6）：调 ai-agent 走的内部 HTTP 客户端加了熔断，等响应头最多 8 秒（超时计为失败），之后正文两段数据之间最多 45 秒（超时以失败结束对话，不计入熔断）；熔断打开时请求不发出，对话直接返回“[模型调用失败]”。档位在 Nacos `traffic-governance.yaml` 的 `fleet.resilience.mode`，模板上线时是 observe（只记日志和指标，不拒绝），2026-12-23 起是 enforce（熔断与并发上限生效）。
- 对话心跳：`POST /api/ai/chat` 做完准备工作（校验附件、取知识库，仍在接口线程上，因为换令牌要用这个线程上的登录用户）就发第一行 SSE 注释 `:keep-alive`，之后每 15 秒一行（utils `SseHeartbeat`），模型想得久时网关与客户端也看得到连接还活着。注释行不是 `data`，按 SSE 规范客户端会跳过；ai 读 ai-agent 的流时同样跳过它的心跳行。
- 附件校验一次请求合计最多 45 秒（`ai.dialogue.media-validation-timeout`）：每次连接、等响应头、等一块正文的超时取原来的值（连接 5 秒；探测类型与读文本 5 秒，读二进制 15 秒）与剩余时间中较小的，到点按“读不到附件”失败。取附件改用 JDK 的 HttpClient：原来的 HttpURLConnection 连上之后改读超时不生效，从别的线程断开也要等读超时到点才返回（实测），正在等的一块会越过截止时间最多一个读超时，网关等对话响应头的 60 秒可能先到。
- 对话流偶发截断（随 utils 2.5.1 修好）：utils 2.5.0 下，心跳第一行由线程池提交响应，同一时刻接口线程上 Spring Security 还在补写安全头、观测过滤器还在读响应头，Tomcat 的响应头不加锁，偶尔报空指针、截断响应（本机全量构建 256 例中出过 1 次），或丢掉安全头（探针实测约万分之七的响应没有 `X-Content-Type-Options`）。2.5.1 改成安全头在请求开头写、观测过滤器在异步开始以后不在接口线程上读响应头，ai 的生产代码不用改。测试夹具 `ResourceServerFixture` 逐个列出要装的自动配置，已把 2.5.1 新加的 `FleetSecurityHeadersAutoConfiguration` 列上，`AiDialogueHeartbeatHttpTest.securityHeadersAreWrittenBeforeTheStreamStarts` 守着它（漏列时测试里还是晚写，问题照旧）。
- 查模型（`GET /api/agents/model`）不再另包 `ai.agent-client.timeout`（已删除），只靠上面两段超时，等响应头超时计入熔断；外面另包限时的话，熔断只看到调用方取消，不会计成失败。已知边界：收到响应头以后，正文只受两段数据间隔 45 秒的限制，比网关缺省的 9 秒长；ai-agent 发了响应头、正文卡住时，网关照样 9 秒回 504，ai 要等满 45 秒才放弃，多占一个线程（设计稿要求只靠等响应头的 8 秒，正文的限时没写）。
- 数据库连接池借连接最多等 1 秒（原 3 秒），比调用方的时限短，提供方先放弃。
- 上线：要与带心跳的 ai-agent 一起升级，先升 ai-agent 再升 ai；新 ai 配旧 ai-agent 时，ai-agent 8 秒内没发出第一段数据的对话会被切断，旧 ai-agent 没有心跳，对话中途连续 45 秒没有数据也会被切断。不单独重启 ai，统一在 Mac Studio 上停、升级、重启；全部服务升到 utils 2.5.0 或以上（ai、ai-agent 是 2.5.1）后再把 `fleet.resilience.mode` 从 observe 改成 enforce（2026-12-23 已切换）。
- 回滚：先把 `fleet.resilience.mode` 改回 observe 或 off（不用重启），再换回 2.1.5（utils 2.4.0）。2.1.5 读 `ai.agent-client.timeout`，没配时是 8 秒；本次没有迁移，数据不用动。

## 2.1.7 Nacos 地址不带默认值

- 去掉 dev、test、prod 三套配置里 Nacos 地址的默认值（原为开发环境 Nacos 的私网地址，公开仓库不该带）：`custom.nacos-ip` 先读 `GITHUB_NACOS_DEV_SERVER_ADDR`、再读 `GITHUB_NACOS_SERVER_ADDR`，两者都缺时启动即失败（Nacos 配置解析报 `illegal URI: http://${GITHUB_NACOS_SERVER_ADDR}/…`），不再静默连到写在仓库里的地址；值由私有引导文件 `config/application-dev.*`、托管启动的 application.properties 或同名环境变量提供。
- 生产代码与接口不变。
- 回滚：退回 `2.1.6`（熔断限流那一版，仍带默认地址）。

## 2.2.0 环境由部署时给

- 三个 profile 的 Nacos 地址只读 `GITHUB_NACOS_SERVER_ADDR`，命名空间（也就是环境名）只读 `GITHUB_NACOS_NAMESPACE`，都不带默认值，仓库里不再写环境名；`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 不再读，升级前先把私有引导文件或进程环境里的键名改过来、补上命名空间。同一份制品靠这组变量部署到任意环境：开发机用私有引导文件，服务器与容器用进程环境变量，Kubernetes 用 values 与 Secret。
- `com:utils` 升到 `2.6.0`（`com:fleet-identity` `1.3.0`：可以用 Kubernetes 服务账号令牌向 OpenBao 取证；策略文件可放行没有证书的存活、就绪探针，缺省关），同一版起 Nacos 里的地址与端口只写在共享地址表 `reuse-configuration.yaml` 一份里，换服务器只改它，生产代码与接口不变。
- 回滚：退回 `2.1.7`（utils `2.5.1`）并把键名改回去（utils 的配置校验脚本只认新键名，各仓库与 utils 一起退）。

## 2.2.1 Nacos 连接信息写回引导配置

- Nacos 连接信息写回引导配置（维护者 2026-12-25 定）：dev、test、prod 三个 profile 的 `custom.nacos-ip`、`custom.namespace`、`custom.nacos-username`、`custom.nacos-password` 改成 `${变量:缺省值}`，拉下代码、选好 profile 就能连上，不再靠开发机上的私有文件。每个 profile 只连自己的环境：dev 连 `github-dev`、test 连 `github-test`、prod 连 `github-prod`，账号是该环境的应用账号 `<环境名>-app`；dev 与 test 带口令缺省值，生产环境还没有建、prod 的口令仍由部署给。同名变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` 照旧可以覆盖（OS 环境变量优先于私有引导文件，私有引导文件优先于缺省值），服务器、容器与 Kubernetes 的部署方式不变。本仓库公开，写进来的地址与口令随之公开，靠的是这台 Nacos 只在内网可达；换地址或口令时 9 个服务一起改，utils 的配置校验会点名漏改的服务。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `2.2.0`（utils 的配置校验脚本只认新写法，各仓库与 utils 一起退），没有数据库变更。

## 2.2.2 跟 utils 2.6.1

- 跟 `com:utils:2.6.1`（`fleet-identity` 1.3.1）：1.3.0 取证书续期抖动用的随机算法在 `jdk.random` 模块里，只带 JRE 的镜像没有这个模块，服务在容器里一启动就失败；1.3.1 改用 `java.util.Random`。开发机跑完整 JDK，行为不变。镜像由 utils 的可复用流水线构建，见“服务镜像”一节。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `2.2.1`（它做成的 JRE 镜像起不来），没有数据库变更。

## 2.3.0 只有一份环境配置，按规则走灰度

- 只有一份环境配置，按名单和比例走灰度（维护者 2026-12-26 定；`com:utils` 升到 `2.7.0`）：引导配置只剩 `application.yml` 与 `application-prod.yml`，缺省 profile 就是 `prod`；`application-dev.yml`、`application-test.yml` 删除，再写 `APP_ENV=dev` 或 `test` 会启动失败。连的还是原来 dev 那一套环境，四项缺省值与覆盖用的变量不变；私有引导文件 `config/application-dev.yml` 不再需要，移走。不给 `APP_ENV` 起的是正常实例，灰度实例用 `APP_ENV=prod,canary`；谁走灰度由 Nacos `canary.yaml` 决定，改了不用重启。开发机专用的那一套本机灰度（Nacos `local-canary.yaml`）去掉。检索资料失败时，只有这次该由 rag 的灰度实例处理才终止本轮；rag 没有灰度实例时，灰度请求和普通请求一样，只是少了资料。灰度实例不灌演示内容。上线前先发布 Nacos 的 `canary.yaml` 与 `traffic-governance.yaml`。回滚：退回 `2.2.2`，移走的私有引导文件放回去；没有数据库变更。

## 2.3.1 跟 utils 2.7.1，Dubbo 升到 3.3.8

- 跟 `com:utils:2.7.1`：Dubbo 升到 3.3.8，消费端的 TLS 上下文由 utils 直接交给 Dubbo，两处过渡补丁随之撤掉。本服务代码、接口与配置不变，没有数据库变更；新旧版本能混着跑。回滚：退回 `2.3.0`。

## 2.3.2 响应输出到一半才出错的，不再当成处理完了

- 响应已经开始输出以后才出错的，由新加的 `CommittedResponseExceptionResolver` 收尾：对方自己断开了的只记 DEBUG；别的抛给容器，由它记成 ERROR、断开连接，调用方看得出没收全。以前有两个毛病：调用方中途断开（Prometheus 抓指标超时、用户关掉对话页面）时多记一条 `Failure in @ExceptionHandler` 的 WARN；响应是 JSON 的，后面被接上一段错误报文、照常收尾，调用方以为收全了，真正的异常也没有记下来。响应还没开始输出时不变：找不到路径回 404，入参错误回 400，其余回 500 与 `AI_REQUEST_FAILED`。对话里的出错提示也不变，仍是一条 `event:error`，再正常结束。接口与配置不变，没有数据库变更。回滚：退回 `2.3.1`。

## 2.3.3 跟 utils 2.7.2，响应写到一半失败的收尾由它统一做

- 跟 `com:utils:2.7.2`：2.3.2 加的 `CommittedResponseExceptionResolver` 搬进了 utils，由它自动装到每个服务，本仓库自己的那一份删掉。行为不变，只多一条：牵涉 SQL 异常的，包过一层的也算，报错原文不进日志，只留状态码与出错的位置。接口与配置不变，没有数据库变更；新旧版本能混着跑。回滚：退回 `2.3.2`。
