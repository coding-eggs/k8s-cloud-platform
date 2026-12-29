# platform-gateway

平台 API 网关（Spring Cloud Gateway，WebFlux）。浏览器的 `/api/**` 全部经它：**接口级鉴权（权限表）+ 403 审计**在这里，
后端服务继续校验登录和业务对象归属。接口权限、执行面身份与审计的分工见[后端分层](../docs/development/backend-layering.md)。

```
浏览器 ─▶ nginx /api/**（原样，不去前缀）─▶ platform-gateway :8090
                                   ├─ /api/oauth-clients/**  ─▶ platform-auth  /auth/internal/clients/**
                                   ├─ /api/jwks/**           ─▶ platform-auth  /auth/internal/jwk/**
                                   └─ /api/**（含 /api/ws/**）─▶ platform-api   :8081 /api/**（context-path=/api）
```

**同一个请求在浏览器、nginx、网关、api 里路径相同**（auth 那两条除外：网关换成 auth 的实际路径）。
业务路由只匹配 `/api/`。网关自己提供健康检查和可选的文档入口。

## 开发环境查看接口文档

启动网关后打开 [Knife4j](http://localhost:8090/doc.html)，从左上角切换服务。聚合入口由 `GATEWAY_DOCS_ENABLED` 控制，当前配置默认开启，允许匿名读取。请仅在受控开发环境使用，其他环境应显式设置 `GATEWAY_DOCS_ENABLED=false` 并重启网关。此开关不改变各服务原有的独立文档入口。

| 分组 | 可供 Apifox 导入的 OpenAPI JSON | 请求路径 |
|---|---|---|
| 平台业务服务 | [platform-api](http://localhost:8090/v3/api-docs/platform-api) | `/api/**`，包括平台提供的 K8s 功能 |
| 认证授权服务 | [platform-auth](http://localhost:8090/v3/api-docs/platform-auth) | 管理接口使用 `/api/oauth-clients/**` 和 `/api/jwks/**`，其余使用 `/auth/**` |

网关复用路由中的 `API_URL`、`API_CONTEXT_PATH` 和 `AUTH_URL`，按需读取各服务的 `/v3/api-docs`。上游必须运行。直接访问 8090 可查看两组文档，调试 `/auth/**` 需要同源 Web 代理将其转给认证服务。若通过 Web 代理访问聚合页，需将 `/doc.html`、`/webjars/**` 和 `/v3/api-docs/**` 原样转给网关。业务接口沿用原有认证和授权。

`k8s-server` 保留[独立的内部文档](http://localhost:8080/doc.html)，网关不连接它。

## 1. 它做什么

| 步骤 | 说明 |
|---|---|
| 路由 | `platform.gateway.routes`：外部前缀**最长优先**；转发路径 = `context-path` + 内部路径，query 原样保留。命中哪条路由与鉴权用同一个 resolver（不用 Path 断言：`/x/**` 会连不带斜杠的 `/x` 一起吃掉） |
| 认证 | 校验 JWT（`AUTH_URL` 的 JWKS + aud 白名单）；**原 token 原样透传**给上游（上游各自再校验，纵深防御） |
| 授权 | `PermissionDecider`：命中权限行（同 `(service, 方法, 内部路径)` 多行 ANY-of）> 豁免 > 拒绝；匿名一律拒 |
| 权限闭包 | 按 token 的 `data.tenantInfo.tenantId` 现算，与 platform-api **共用同一份 Redis 缓存**（TTL 30s） |
| 403 审计 | `GatewayDeniedAuditor` 写 `platform_audit_log`（DENIED，action = 被判的码逗号拼接；requestPath 不含 query） |
| 公开路径 | `platform.gateway.public-paths`（照抄 api 的 ignore-urls，**按服务内路径写、不带 /api**）：只对 api 路由生效，**不解析 Bearer**（`/alert/webhook` 带的是共享密钥） |

- 权限表按 `service` 列区分服务（`platform-api` / `platform-auth`），`resource` 写**服务内路径**（context-path 之后，api 的行不带 `/api`）。
- 网关订阅 Redis 频道 `platform:rbac:api-rules:reload`，收到通知后从数据库重载所有服务的 API 规则。漏收通知时由 `platform.gateway.permission-reload-interval` 定时补偿，默认间隔 60 秒。**首次加载失败拒启**，之后重载失败沿用旧表并等待下次刷新。
- 权限点管理页只能改删 `service=platform-api` 的行；其它服务（auth 的 `/internal/**`）的行只读、随迁移维护 ——
  api 的写前校验看不到 auth 的端点，删错一行会让 auth 下次重启自检拒启。
- query 上的 `access_token` 只在 api 的 `/ws/**`（外部 `/api/ws/**`）接受（WS 握手带不了头）。
- SUCCESS / FAILED 审计不在网关：由各服务的 `@Auditable`（`platform-common` 的 `ServletAuditConfiguration`）记。
  网关转发时**覆写**头 `X-Platform-Original-Path`（外部路径、不含 query），服务审计优先记它 —— 同一操作在 DENIED 与 SUCCESS/FAILED 里路径一致（如都是 `/api/oauth-clients/create`，而不是 auth 实收的 `/auth/internal/clients/create`）。
  ⚠️ 2026-11 之前的审计行路径不带 `/api`（如 `/oauth-clients/create`），按路径查历史要两种都搜。
- 权限行的 `service` 对不上任何路由（多半是迁移拼错）时，加载/重载会 WARN 一次（同一批不重复刷屏）；这些行照装但永远不生效。

## 2. 配置

| 变量 | 默认 | 说明 |
|---|---|---|
| `JWT_AUDIENCES` | `platform-web-client` | aud 白名单，**与 api / auth 同值** |
| `API_URL` | `http://127.0.0.1:8081` | api 上游（本地默认；部署时必须覆盖，如 `http://platform-api:8081`） |
| `API_CONTEXT_PATH` | `/api` | api 的 `server.servlet.context-path`。**只在部署第 3–5 步设成空串**（那时跑的是加 `/api` 之前的 api 构建），见 §3 |
| `AUTH_URL` | `http://127.0.0.1:9527` | 认证服务 origin，如 `http://platform-auth:9527`。网关在此地址下访问 `/auth/oauth2/jwks` 与认证管理接口。 |
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_USER` / `MYSQL_PASSWORD` | 研发库 | 读权限表、算闭包、写 DENIED 审计；与 api 同一个库 |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` / `REDIS_DATABASE` | 研发 Redis，database 1 | **必须与 api 同库同 database**（共用闭包缓存键）；Redis 挂了直查库 |

## 3. 部署顺序

全新安装时，先导入[平台安装 SQL](../platform-data/src/main/resources/db/install.sql)，再按[平台启动顺序](../README.md)启动服务。以下步骤记录网关首次引入时的历史切换过程。

1. **重放迁移**：`V2026_11_03_2`（OAuth 客户端管理那一批，**若尚未重放**）→ `V2026_11_04_1`（权限表加 `service` 列 + JWK 行）
   → `V2026_11_04_2`（OAuth 客户端 8 行挪到 platform-auth）。本仓没有 Flyway，手工重放；新构建的 mapper 会读 `service` 列，缺列直接 SQL 报错。
   ⚠️ `V2026_11_04_2` 是按 id 的 UPDATE：`V2026_11_03_2` 没跑过时它静默影响 0 行，auth 启动自检随即拒启。
2. **部署网关**：配好上表的变量。网关起不来最常见的原因是权限表读不到（首载失败拒启）。
3. **部署 auth 与 api**：auth 用本批构建（`/internal/**` 改校验 JWT，启动自检要求 `/internal/**` 都有 `service=platform-auth` 的行）；
   api 用 **Task 11 的构建（`427753eb`），不含 Task 12** —— 这一步 api 仍自己判权限，网关漏判也不至于全开。
   ⚠️ `427753eb` 的 api **没有** context-path `/api`：这一步网关要设 `API_CONTEXT_PATH=`（空串）。
4. **nginx 切 `PLATFORM_GATEWAY_URL`**（platform-web 镜像的运行时变量，默认 `http://platform-gateway:8090`，**不要以 `/` 结尾**——
   nginx 原样转发 `/api/**`，带了 `/` 会把前缀剥掉）→ 重新登录 → 跑 §6 验收。
5. **按 §4 切换告警投递，再启用 NetworkPolicy**。
6. **确认 5 生效之后**，再部署本分支最新的 api 构建（含 Task 12：只校验登录；context-path=`/api`），
   **紧接着**把网关的 `API_CONTEXT_PATH` 去掉（回默认 `/api`）并重启网关。两步之间 api 路由会 404 几秒（api 单副本，本来就会断）。
   Alertmanager 若直连 api 推告警，webhook 地址同步改为带 `/api`。
   ⚠️ 顺序反了 = api 对所有登录用户全开（任何人直连 api 端口都不判权限码）。

Auth 的协议端点和管理接口共用 9527。Web 代理对 `/auth/internal/` 返回 404，只保护经过该代理的请求。跨环境登录的直连入口不经过 Web 或 Gateway。[Auth 内部安全链](../platform-auth/src/main/java/com/coding/auth/config/InternalApiSecurityConfig.java)会独立校验 JWT、平台视图和对应的接口权限码。

## 4. 通过 Calico 限制平台服务入站来源

以下步骤由平台管理员执行。脚本仅生成 Kubernetes NetworkPolicy 清单，发布服务不会自动下发策略。

1. 先检查平台及监控空间的 Pod 标签、实际监听端口、探活、监控抓取、后台任务和现有策略。只有平台维护者可以在这两个空间创建工作负载或修改受信标签，包括通过应用、流水线和代操作入口。不能保证这一点时先收紧写权限。核对叠加生效的其他放行策略，保留修改前的清单。
2. 在 platform-api 配置环境变量 `ALERT_GATEWAY_URLS`。填写完整网关地址，多项用英文逗号分隔。例如同集群可用 `http://platform-gateway.platform-system.svc:8090/api/alert/webhook`，实际以 Service 名和端口为准。远端集群选择可达的 HTTPS 入口，经 Web 代理转到 Gateway。逐集群更新 Prometheus 组件，核对快照和 Alertmanager 实际配置。确认告警经 Gateway 到达 API、集群标识正确且错误密钥被拒绝。API 回环自测不覆盖这条链路。
3. 同一平台应用下的五个工作负载按实际的 `platform.coding/app` 和 `platform.coding/app-node` 填写。下例用 Bash，在仓库根目录执行。每个变量都应来自已核对的 Pod 标签。生成器默认输出四条规则。**若需保留 Istio 直连 Auth 的跨环境登录入口，先按下方说明选择规则**，否则默认的 Auth 来源限制会阻断该入口。

```bash
kubectl get pods -n platform-system -L platform.coding/app,platform.coding/app-node
kubectl get pods -n monitor -l app.kubernetes.io/name=alertmanager
# 告警经 Istio TCPRoute 直达 Gateway 时，先确认匹配入口 Pod，再启用以下两行。
extra=()
# kubectl get pods -n istio-system -l app=external-gateway,istio=external-gateway
# extra=(--istio-namespace istio-system --istio-gateway external-gateway)
python3 platform-gateway/deploy/platform_ingress.py --app-id "$APP_ID" \
  --web "$WEB_KEY" --gateway "$GATEWAY_KEY" --api "$API_KEY" \
  --auth "$AUTH_KEY" --k8s-server "$SERVER_KEY" "${extra[@]}" > platform-ingress-all.json
# 默认核对四条规则。如果像 coding-cluster 一样需要保留 20005 直连，改用下一行的 jq 命令。
cp platform-ingress-all.json platform-ingress.json
# jq 'del(.items[] | select(.metadata.name == "platform-auth-ingress"))' platform-ingress-all.json > platform-ingress.json
kubectl apply --dry-run=server -f platform-ingress.json
kubectl diff -f platform-ingress.json
```

| 目标 Pod 和 TCP 端口 | 允许来源 |
| --- | --- |
| Gateway 8090 | Web、monitor 空间的 Alertmanager，以及显式配置的 Istio 入口 Pod |
| API 8081 | Gateway |
| k8s-server 8080 | API |
| Auth 9527 | Web、Gateway、API、k8s-server |

可用 `--namespace`、`--monitor` 调整空间。分应用部署、自定义端口、其他合法入口和监控端口需按实际拓扑调整清单。逐项核对目标与来源选择器命中的 Pod 集合，不能仅凭 dry-run 成功判断。Auth 的管理接口和 JWKS 共用 9527，允许读取公钥的服务也能连接管理接口。两套 Web 代理均须拒绝 `/auth/internal/`，Auth 仍校验 JWT。

4. 先核对最终清单，再逐条下发并验证登录、JWKS、告警、终端、探活及采集。普通业务 Pod 直连 Gateway、API 和执行端须失败。仅在启用 Auth 策略时要求业务 Pod 直连 Auth 失败。过滤清单不会删除已下发的策略。核对已有的网络策略、服务网格和代理是否改变实际来源。回滚时恢复原有同名策略，仅删除本次新建的策略。回退告警地址前先恢复对应网络路径。

跨环境登录例外见[第 02 项](../docs/superpowers/plans/2026-12-21-permission-remediation.md#02-内部服务访问边界)。保留直连时须部署含管理接口权限校验的 Auth。分别验证登录、未认证管理请求返回 401、无权限请求返回 403 和获授权的平台管理操作。

## 5. 长连接

| 断点 | 现象 | 对策 |
|---|---|---|
| 连接池复用上游 Tomcat 已关的空闲连接 | 偶发 `Connection prematurely closed` → 502 | 池 `max-idle-time: 15s`（< Tomcat keepAliveTimeout 20s）、`max-life-time: 5m` |
| SCG WS 单帧默认 64KB | 终端粘贴大段文本 → 1009 断开 | `websocket.max-frame-payload-length: 2097152`（2MB） |
| 网关响应超时 | 慢接口、大文件下载被掐 | **不设** `response-timeout`（nginx 的 1800s 兜底）；`connect-timeout: 5000` |
| 网关服务端空闲超时 | 静默终端被掐 | 不设 `server.netty.idle-timeout`；静默连接靠终端心跳保活 |
| 网关缓冲响应体 | 下载等全部到齐才开始、内存暴涨 | 不加读 body 的 filter（SCG 默认流式），`GatewayLongConnectionIT` 钉住 |
| 网关发布重启 | 正在用的终端全断 | `server.shutdown: graceful` + 30s；WS 必断，由终端断线提示 + 重连兜底 |
| access log 泄露 token | WS 握手 URL 带 `access_token` | 不开 Reactor Netty access log |

**终端心跳**（`PodTerminal.vue` ⇄ api 的 `PodExecRelayHandler`）：前端每 25s 发 `{"type":"ping"}`，
api 中继直接回 `{"type":"pong"}`、**不转发给 k8s-server**；前端 60s 收不到任何消息（每 10s 检查一次，最迟 70s 发现）
就主动关闭并显示「重新连接」按钮（重连是新会话）。

**网关发布会断开所有打开的终端**：用户看到断开提示，点「重新连接」即可（shell 状态不保留）。

测试：`mvn -pl platform-gateway -am test -DexcludeSlow=` 才会跑 `@Tag("slow")` 的两例（静默 70s、上游 idle 关连接后复用），
默认构建跳过它们。

## 6. 真跑验收

逐项记录测试版本、身份、请求、预期与实际结果，保留脱敏证据。记录格式见[前端回归指南](../docs/development/frontend-regression.md)。

- [ ] 登录后菜单与改造前一致；租户视图切换正常
- [ ] 无权用户调有行接口 → 403，审计页出现一条网关写的 DENIED（requestPath 无 query）
- [ ] OAuth 客户端页增删改、重置密钥、停用全部可用，审计页出现 auth 写的 SUCCESS 记录
- [ ] 非管理员调 `/api/jwks/generate` → 403；直接访问 `/auth/jwk/generate` 与 `/auth/internal/jwk/generate` → 404
- [ ] 凭据有效期内终端静默 40 分钟后仍可输入。撤权或凭据过期后，终端在下一次权限复核时断开
- [ ] 终端里粘贴 300KB 文本不断开
- [ ] 下载 100MB 对象：进度立刻开始走，网关内存无明显上涨
- [ ] 终端打开时滚动重启网关 → 终端提示断开，点「重新连接」恢复
- [ ] 在权限点管理页新增 API 行，确认各网关收到通知后按新行判定。模拟漏收后，在数据库正常时验证下一次定时重载可生效。
- [ ] Alertmanager 经网关 `/api/alert/webhook` 投递成功，错误密钥被 API 拒绝
