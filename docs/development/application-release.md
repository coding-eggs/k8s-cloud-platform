# 应用发布

服务配置保存期望状态，发布快照记录实际发布的版本。运行记录、回滚、复制和灰度均需区分这两种状态。相关流程见[流水线](pipeline.md)、[应用复制](application-copy.md)和[环境晋级](environment-promotion.md)。

## 1. 模型

**应用 = 一组服务 + 一组依赖 + 一串不可变的发布。** 没有画布，没有整份 spec。

| 概念 | 存在哪 | 说明 |
|---|---|---|
| 应用 | `platform_application` | 只登记集群、命名空间、名称（slug）；`spec_json` 新应用恒为 null |
| 服务 | `platform_app_service` | 每个服务一行 `desired`（镜像、端口、副本、环境变量、配置文件……），带乐观锁 `version` |
| 依赖 | `platform_app_dependency` | 中间件（应用创建 / 绑定已有）或外部连接；**中间件不进发布**，增删即生效；外部连接可改（§1.2） |
| 发布 | `platform_app_release` | 一次发布的不可变快照：勾选服务的 desired + 解析结果；回滚 = 用旧快照再发一次 |
| 执行 | `platform_app_execution` | 发布/回滚的阶段机，`PENDING → … → DONE`；platform-api 正常重启 / 滚动更新时由新实例接着跑（凭据在 Redis，TTL=token 有效期）；凭据取不到（Redis 不通 / token 过期）才进入「已中断」，可继续 |
| 对象台账 | `platform_application_resource` | 平台建过的 K8s 对象；prune 差集、冲突判定、删除应用时清理 |

从发布记录可将一次成功发布的镜像晋级到同租户的其他应用。目标环境的配置、草稿和回滚规则见[环境晋级](environment-promotion.md)。检查上线前后的服务、依赖和入口指标，可进入应用详情的[监控页](application-monitoring.md)。

**待发布改动代替草稿**：服务页保存只改 `desired`；应用页列出「与线上不同」的服务，勾选后发布。
未勾选的服务不会带着自己的待发布改动上线，但仍会从线上快照重新渲染；
若它引用的服务端口或中间件实例的连接信息变了，其 configHash 随之变化，也会滚动重启。
外部连接被修改的情况例外：引用方被列为待发布，并且必须一并勾选（§1.2）。

### 1.1 变量引用代替连线

环境变量和配置文件里写 `${名称.字段}`，名称是服务 key 或依赖 key，在 platform-api 渲染前解析
（`AppEnvResolver`）。

- 环境变量可引用全部字段；凭据字段（`username` / `password`）渲染成 `secretKeyRef`，明文不进快照。
- **自建 Secret** 在应用所在命名空间选择 Secret 和数据键即可注入环境变量，变量名可以与数据键不同。需要文件时也可以直接挂载。自建 TLS、仓库凭据和自定义类型均可使用。平台托管的镜像拉取凭据仅供拉取，托管的业务证书在容器内仅支持文件挂载。
- **业务 API Key** 新建时建议选择 `Opaque`。已有 API Key 若误选了 `bootstrap.kubernetes.io/token`，通过归属和键名检查后也可注入或挂载，无须复制密钥或更改现有引用。[集群引导令牌](https://kubernetes.io/docs/reference/access-authn-authz/bootstrap-tokens/)不能用于业务。
- **配置文件只能引用 `host` / `port` / `address` / `url`**：文件内容会原样进 ConfigMap，凭据请走环境变量。
  保存时校验，渲染时再拦一次。
- 引用了不存在的 key 会在发布预览里报出来，不能发布。
- **依赖可以绑定租户内其他命名空间的实例**（同集群）。地址是 `<服务>.<命名空间>.svc.cluster.local`，
  跨 ns 直接可用；但 `secretKeyRef` 不能跨命名空间，所以平台在发布 / 初始化前把实例的凭据 Secret
  复制到应用所在的命名空间（副本名 `mwdep-<应用>-<依赖名>-<源 Secret>`，带
  `platform.coding/managed-by=app-dependency-secret` 与 `platform.coding/app-id` 标签）。副本随依赖
  增删自动对齐：不再需要的副本在下次发布时删掉，删除应用时一并清掉；只认平台标签，用户自建的 Secret
  不会被覆盖或删除。

### 1.2 修改外部连接（`/application/dependency/update`）

依赖抽屉「修改连接信息」，只对外部连接：地址、端口、Secret 名、用户名键、密码键可改；依赖名和协议不可改
（要换协议就新增一个依赖）。中间件依赖没有这个入口，规格在中间件实例页改。

- **不改线上**。发布时外部连接信息取自当前依赖台账并写进快照，而发布总是把线上所有服务整份重新渲染，
  所以改完之后**任何一次发布**都会把新地址带给引用方。为了不让它们「被顺带改掉」：
  - 待发布判定（`AppPending.compute`）把「引用的外部依赖与线上快照不同」也算作改动，字段名 `依赖 <key>`；
  - 发布时勾了别的服务、没勾这些引用方 → 进 `requiredKeys`，必须一并勾选（与「引用了未发布的服务」同一个机制）。
- 去掉端口 / 键名后仍有服务引用对应字段：保存放行，发布预览按「引用不存在的字段」拦下。
- 没有乐观锁（依赖表无 version 列）：两人同时改，后保存的覆盖先保存的。
- 回滚用的是旧快照里的外部连接信息；回滚后引用方会重新显示为待发布，再发布一次即用上当前登记的值。

#### 中间件依赖初始化

在「应用详情 → 依赖 → 初始化脚本」中，可对已就绪且支持初始化的中间件实例手动执行脚本。`platform_app_dependency` 每行记录一个应用的一项依赖，`init_status` 和 `init_log` 保存该依赖最近一次初始化的状态和日志。

1. **排队**。平台用一次数据库更新将该行置为 `RUNNING`，清除上次日志，并向 `init_attempt_id` 写入随机排队令牌。只有当前未处于 `RUNNING` 的行可更新，因此多个副本同时收到请求时只有一个能提交任务。线程池拒绝任务时，平台凭该排队令牌记录失败。
2. **认领与回写**。工作线程凭排队令牌认领仍在有效期内的任务，换入新的执行令牌后才调用集群运行脚本。结束时，仅在依赖仍为 `RUNNING` 且执行令牌匹配时，写入状态和日志并清空令牌。成功时还记录脚本内容摘要 `init_hash`。
3. **中断与重试**。副本启动时及之后的定时清理（默认每 5 分钟）按数据库时钟检查 `RUNNING` 记录。排队或认领后超过 15 分钟仍无结果的记录会被置为 `FAILED` 并清空令牌。此时集群可能已执行脚本，先核实实例状态，再决定是否点击「再次执行」。重试获得新令牌，旧任务迟到的结果无法覆盖它。

#### 初始化脚本的回收

`k8s-server` 先解析 Job 和 ConfigMap，再创建暂停的 Job。脚本写入同一命名空间的 `<Job 名>-sql`，其 `ownerReferences` 指向本次 Job 的 UID。配置创建成功后才启动该 Job。同名资源冲突时保留原对象。

| 场景 | 回收行为 |
|---|---|
| Job 创建失败 | 此时还没有写入脚本。 |
| 配置创建或启动失败 | 重新读取 Job，确认 UID 一致且仍暂停后按资源版本撤销，清理本次创建的脚本。 |
| Job 成功或失败 | 取完日志立即删除本次脚本。清理失败时保留原执行结果，由 Kubernetes 在 Job 结束 1 小时后按 TTL 级联回收。 |
| 等待超时或失联 | 任务可能仍在运行，保留配置，待 Job 结束后级联回收。 |

如果进程在创建与启动之间退出，暂停的 Job 没有进入终态，TTL 尚未开始计时。排查时先核对命名空间、Job UID、暂停状态和关联 Pod。旧版本遗留的无归属 ConfigMap 需要单独核实，平台不会根据名称批量删除。

### 1.3 拓扑

应用页的「拓扑」页签是只读图：节点 = 服务 + 依赖，边由服务的环境变量与配置文件引用生成
（使用方 → 被使用的一方）。不存储、不可拖拽、不可连线。点服务进服务页，点依赖打开依赖抽屉。

### 1.4 下线（`/application/release/offline`）

下线 = 一条 `type=OFFLINE`、快照不含服务的发布，走同一个执行器（租约、凭据、失败可「继续」都一样）：
PRECHECK 后直接跳到 PRUNE，删掉台账 `platform_application_resource` 里本应用的**全部**对象（不分发布号、去重），
**PVC 保留**（重新上线后 StatefulSet 挂回同一个卷）；结束时线上发布号指向这条下线记录、应用状态 `OFFLINE`。
服务配置、依赖与中间件实例都不动。线上快照为空 → 所有服务显示为「新增，待发布」，**重新上线就是一次普通发布**。
下线记录不能作为回滚目标（不含服务）；回滚到下线前的某个版本也可以重新上线。

### 1.5 对外暴露（NodePort / 网关端口）

在服务配置「基本 → 对外暴露」中，有端口的服务可选「不暴露」「NodePort」「网关 HTTP」「网关 HTTPS」或「网关 TCP」。

- **NodePort** 由应用、独立 Service 和中间件共用的 NodePortAllocator 管理。新端口范围为 30000～32767。应用保存时将分配结果写入 desired，发布和回滚复核端口占用。独立 Service 可一次指定多个端口，其余留空项由平台分配。原服务端口和协议不变时可保留已有范围外编号。
  平台检查当前集群的业务端口、网关端口、负载均衡健康检查端口，以及应用草稿和中间件预留。读取占用情况失败时停止分配。多个请求同时选中同一端口时，Kubernetes 写入仍可能拒绝其中一个请求，请刷新后重新分配。
  独立 Service 的 LoadBalancer 和 externalIPs 仅限平台管理员代管。租户可以删除外部 IP 或切回集群内访问。
- **网关 HTTP / HTTPS / TCP** 经 `istio-system/external-gateway` 转发。应用 Service 保持 ClusterIP，外部端口从 Istio 组件的应用端口池分配，默认范围为 20000–20999。每个服务独占一个端口，端口号保存在 `platform_ingress_port`，不写入 desired。

| 对外暴露 | desired 中的 `expose` | `platform-ingress` 监听名 | 路由与后端 |
|---|---|---|---|
| 网关 HTTP | `gateway-http` | `p<端口>` | HTTPRoute 转发至 HTTP 服务 |
| 网关 HTTPS | `gateway-https` | `p<端口>-https` | 网关终止 TLS，HTTPRoute 转发至 HTTP 服务 |
| 网关 TCP | `gateway-tcp` | `p<端口>` | TCPRoute 转发 TCP 字节流，适合应用自行终止 TLS 的场景 |

#### 配置网关 HTTPS

**在「对外暴露」选择「网关 HTTPS」，保存并发布即可。** 所有网关 HTTPS 服务使用当前集群 Istio 组件配置的统一访问域名与证书。应用继续在原端口提供 HTTP 服务，无需填写域名、选择 Secret、挂载证书或新增 HTTPS 端口。

- **集群首次启用**时，管理员在 Istio 安装或编辑表单的「对外入口（external-gateway）」下方设置[应用网关 HTTPS 证书](cert-manager.md#应用网关-https-的平台证书)。统一访问域名默认 `ackcp.cloud`，需解析到目标网关。可引用 `istio-system` 中已有的 TLS Secret，也可通过安全连接导入或更新组件专用的 `ackcp-cloud-tls`。非本机 HTTP 管理端请引用已有 Secret。
- **应用服务**独占分配到的外部端口，可选填路径前缀，留空或填 `/` 时转发全部路径。以默认域名为例，订单服务在 8080 接收 HTTP，保存后分到 20003 端口，下列配置发布后可访问 `https://ackcp.cloud:20003/v1/orders`。

```json
{
  "port": 8080,
  "expose": "gateway-https",
  "gatewayPathPrefix": "/v1/orders"
}
```

仅网关 HTTPS 支持 `gatewayPathPrefix`。HTTPRoute 使用 `PathPrefix` 按路径段匹配，示例允许 `/v1/orders` 和 `/v1/orders/42`，不匹配 `/v1/orders-test`。后端收到完整原路径。敏感接口仍需身份认证和访问控制。

> **共享域名的信任范围**。浏览器 Cookie 不按端口隔离。一个服务设置的会话 Cookie 可能随请求发给同一域名下另一个端口的服务。仅对同一信任范围内的服务使用此入口，不能依靠端口或路径前缀隔离互不信任的租户会话。详见 [RFC 6265 §8.5](https://www.rfc-editor.org/rfc/rfc6265.html#section-8.5)。

若 DNS 尚未生效，可替换示例中的域名、网关 IP 与端口，验证目标网关的证书和路由。

```sh
curl --resolve ackcp.cloud:20003:192.0.2.10 https://ackcp.cloud:20003/v1/orders/42
```

#### 保存、发布和回滚

1. **保存**时锁定端口。新 HTTPS 草稿在分配表的 `protocol` 列使用 `HTTPS_R` 标记预留。同一命名空间的其他应用同步时会跳过该预留行，已有监听继续沿用原协议。
2. **PRECHECK** 在命名空间锁内按快照补齐端口、更新协议，将 HTTPS 预留标记切换为 `HTTPS`，整份同步业务命名空间的 `platform-ingress`。校验或同步失败时回滚本次协议的数据库更新，已预留端口继续由原服务持有。
3. **TLS** 在网关终止。k8s-server 将 HTTPS 监听的 `hostname` 设为集群统一访问域名，配置 `tls.mode=Terminate`，通过 `certificateRefs` 引用 `istio-system` 中选定的 Secret。k8s-server 在 `istio-system` 自动维护 ReferenceGrant，`from` 指向指定业务命名空间的 ListenerSet 类型，`to` 限定为该平台 Secret。平台不向业务命名空间复制私钥。该业务命名空间最后一个 HTTPS 监听移除后撤销对应授权，其他命名空间继续使用各自的授权。
4. **ROUTE** 在工作负载就绪后下发 HTTPRoute。示例中 `parentRefs.sectionName` 指向 `p20003-https`，HTTPRoute 沿用路径匹配规则，域名限制由 HTTPS 监听执行，路由不再单独指定 `hostnames`。切换协议时沿用端口，HTTPS 与明文 HTTP 使用不同监听名，旧路由不会自动绑定到另一种协议。监听先于路由更新，切换时可能短暂中断。若预检成功而后续阶段失败，需修复后重新发布或回滚。
5. **回滚**按目标快照恢复协议和路径前缀。HTTPS 始终使用目标集群当前的域名和平台证书，发布快照不保存证书内容或私钥。复制到其他集群后，目标集群也需完成首次配置。

管理员修改 Istio 的域名或 Secret 名称后，平台自动按命名空间重新同步已有 HTTPS 服务的 ListenerSet 和 ReferenceGrant。应用端口、HTTPRoute 绑定和后端服务保持原状。切换域名前请安排 DNS 和调用方地址变更，保存后验证每个入口。

#### 端口释放与状态

- 从未发布的服务改回不暴露或删除时立即释放端口。**已上线的端口等发布成功后**，且快照与期望配置都不再需要网关时才释放。下线、删除应用时回收全部端口。
- 发布或下线后先同步 ListenerSet，失败则保留端口供重试。删除应用或未上线服务时，即使同步失败也会释放端口，残留监听在命名空间下次同步时移除。
- 同一集群、同一命名空间的 ListenerSet 同步用 MySQL `GET_LOCK` 跨实例串行执行，最长等待 30 秒。
- 启用网关方式依赖 Istio 的 `routes` 旗标。Istio 组件操作进行中（PENDING / RUNNING）时暂停分配网关端口，入口 Gateway 或 ListenerSet CRD 缺失时 PRECHECK 失败。
- 端口释放后冷却 10 分钟才分给别的服务。原服务重新上线时，只要端口仍在池内、已在网关 Service 上声明且仍归原服务，就能立即拿回。
- 一个命名空间最多 64 个网关端口，含预留端口，达到上限后保存会被拒绝。
- 在「网络 → ListenerSet」只读页查看各监听的归属，`platform-ingress` 标为「平台维护」，分配表中找不到的监听标为「无归属（残留）」。租户只看本命名空间，平台可看集群全部命名空间。
- 逐条查看 listener 的 `Conflicted`、`ResolvedRefs`、`Accepted` 和 `Programmed`。HTTPS 需等待网关确认引用。ListenerSet 顶层 Programmed 反映父 Gateway 的
  地址判定，Istio 1.31 会把 Gateway 的 `AddressNotUsable`（"port N not found for hostname"）抄给所有 ListenerSet。
  成因（读 istiod 源码确认）：`ServiceIndex.instancesByPort` 只在 **Service 变化**时重建，EndpointSlice 的端点增量
  不触发重建；端口池扩进 Service 时端点还没就绪，索引就缺这些端口，直到集群里**任意** Service 再变一次（或 istiod
  重启）才恢复。此时各 listener 仍 Programmed=True、流量正常（2026-11-08 实测 20000 端口 200）。
- 应用详情页服务列表有「对外端口」列：网关端口（异常时带状态）/ 线上 NodePort（概览现读 Service，自动分配的也能看到）/ 仅集群内。
- 「不暴露」不存 `expose` / `nodePort`。
- k8s-server 侧端点在 `/application/ingress-listenerset`、`/application/service-ports`（UPSTREAM 边界：调用方是租户的
  保存 / 发布，`/components/**` 要求平台侧身份会 403）。命名空间放行标签 `ingress.platform.coding/ports` 用独立
  field manager `platform-ingress-label` 维护；命名空间编辑提交的 `ingress.platform.coding/` 前缀标签会被剔除。

### 1.6 过程日志（`/application/execution/logs`）

表 `platform_app_execution_log`（迁移 `V2026_11_06_2`），执行器每个阶段追加一条：预检结论、渲染出哪些对象、
冲突检查、下发到哪个命名空间、健康检查、清理 / 删除了哪些对象、完成 / 失败 / 中断（含原因）、谁点了继续。
健康检查每 3 秒一拍，**只在内容变化时追加**（与该执行上一条相同就跳过）；内容逐个列出未就绪对象，
工作负载再下钻到 Pod（k8s-server `AppPodDiagnosis`：调度失败、拉镜像失败、CrashLoopBackOff + 上次退出码、
配置引用缺失、初始化容器未完成、探针没过；说不清时补该 Pod 最近一条 Warning 事件），最多 3 个 Pod。
第一个 Pod 原因也拼进执行的 `message`，所以超时失败的报错里能直接看到。
写日志失败只记 warn，不影响发布。前端：进度面板下方时间线（随轮询刷新）、发布记录详情抽屉里也有一份。

### 1.7 HPA / 可观测 / 服务网格

都**随发布渲染**；资源页不能改应用对象（`platform.coding/managed=true` 被 `ManagedResourceGuard` 拒绝写入），
所以不在工作负载页 / Service 页配。服务页只做配置与摘要，细节跳已有页面。

**链路追踪与服务网格是应用级设置**（网格的使用说明在应用设置「服务网格」旁的「网格说明」，`AppMeshGuide.vue`，行为改了要同步）（应用详情「应用设置」，存 `platform_application.settings_json`，发布快照的 `app` 字段）：
一条链路跨多个服务，只开一部分就断，采样由入口决定（parent-based），各服务各设采样率没有意义；网格的 mTLS / L7 策略也要调用双方都在网格里。
日志采集、HPA、指标各服务确实不同，留在服务级。渲染与门禁前先用 `AppSettings.effective` 把应用设置合并进每个服务，
之后的注入（`AppServiceInjection`）和旗标判定（`AppServiceFeatures`）不区分设置来自哪一级。

| 位置 / 键 | 渲染到 | 说明 |
|---|---|---|
| 服务 `autoscalingEnabled` / `minReplicas` / `maxReplicas` / `targetCpu` / `targetMemory` | HPA | CPU 指标始终生成（`targetCpu` 缺省 60）；`targetMemory` 有值才加内存指标；只在 HPA 相关字段变化时校验 `1 ≤ min ≤ max` |
| 服务 `otel {language, logs, logMode, logFile}` | Pod 模板注解 + 容器 env（+ file 模式的 emptyDir 卷） | 与工作负载页「可观测接入」共用 `OtelInjection`；`OTEL_SERVICE_NAME` 固定为工作负载名 `<slug>-<key>`；语言与日志都没有 = 不存这个键；服务里写 `tracing` / `sampling` / `mesh` 会被拒（提示去应用设置） |
| 应用 `tracing` / `sampling` | 同上（探针注解 + 采样 env） | 只对**选了语言**的服务生效；没选语言的服务（Nginx、Go）不注入、也不需要组件 |
| 应用 `mesh {mode, waypoint}` | 见下表 | 没有 `mesh` = 跟随命名空间（不写任何标签）；L7 的 waypoint 必填，候选只列本命名空间 `waypoint-for` 为 service / all |

| `mesh.mode` | Pod 模板 `istio.io/dataplane-mode` | 有端口服务的 Service `istio.io/use-waypoint` | 得到什么 |
|---|---|---|---|
| `none` | `none` | 不写 | 显式不加入网格（盖过命名空间的 ambient） |
| `l4` | `ambient` | `none` | ztunnel：自动 mTLS、按身份 / 端口的 L4 授权、TCP 指标；显式不走 waypoint（盖过命名空间级 waypoint） |
| `l7` | `ambient` | `<waypoint>` | L4 全部 + 经 waypoint：HTTP 路由（HTTPRoute 挂 Service）、重试超时、L7 授权、请求级指标与拓扑 L7 边；后台进程没有 Service，只有 L4 |

**发布**：应用设置的期望值与线上快照 `app` 不同时，待发布列表多一项伪 key `@app`（`AppSettings.KEY`），发布对话框里单独一行。
勾选才带新值（全部服务滚动），不勾沿用线上值。回滚与服务同口径：期望 = 线上（没有未发布编辑）才同步为旧快照的值，否则保留为待发布。
下线快照保留 `app`，重新上线不会显示成改动。

**组件门禁**（`AppFeatureGate` → `ComponentFeatureGuard`，未探测 = 不可用）：

| 功能 | 旗标 |
|---|---|
| HPA | `hpa-resource-metrics` |
| 暴露指标（ServiceMonitor） | `servicemonitor` |
| 链路追踪 / 日志框架方式的日志 | `otel-collection` |
| 日志采集（两种方式） | `otel-logs` |
| ambient / 具体 waypoint | `ambient-mesh`（「跟随」和 `none` 任何时候都能设） |

- **保存**只拦「从关到开」（换成另一个 waypoint 也算开）；已开的始终能关、能保留。服务保存看合并后的生效配置：
  应用开着追踪时给服务首次选语言 = 该服务开始被追踪，同样要组件。应用设置的 waypoint 换了名才校验是否存在且能处理服务流量，
  查询本身失败（集群断开、无 RBAC）放行。
- **发布预览 / 创建**：勾选的服务（勾了 `@app` 则是全部服务）里相对线上新开启、而组件不可用的 → 拦；其余生效中但组件已不可用的 →
  只警告，照常发布（不追溯）。同一原因涉及多个服务合并成一条；waypoint 只查一次，报「应用设置：…」。
- **回滚**不调门禁：回滚是止血手段，确认框里只列警告。
- 前端：开关在组件不可用且保存值为关时置灰并给原因；服务概览只按**线上快照**显示「自动扩缩容 / 可观测 / 服务网格」三行，
  按钮跳 HPA 列表、日志查询（`?workload=`）、链路追踪（`?service=`）、网格拓扑（`?focus=<ns>/<workload>`），目标页无权限则不显示。
  HPA 行只有当前副本 / min–max / 指标目标：`HpaDTO` 没有 status（当前指标值、`ScalingActive` 等条件），要看去 HPA 页。

**HPA 开启时清单不写 `spec.replicas`**（Deployment 与 StatefulSet 都是）：发布带 SSA `forceConflicts`，写了就会每次把
HPA 扩出来的副本强制打回。配置页「副本数」此时只读。只省略还不够：字段若只有 `platform-app` 拥有（手动副本，
或 HPA 还没改过它），SSA 省略它会把字段删掉、回默认 1（StatefulSet 会被缩到 1 个序号）。所以 k8s-server
`AppApplyService` 在 apply 前，对清单里不写 replicas 且线上已存在的 Deployment / StatefulSet，先用 fieldManager
`platform-app-replicas-handover` 按**线上当前值**认领一次 `spec.replicas`（K8s SSA 文档「Transferring ownership」），
交接失败就不写清单、发布报错。真集群结论见 §5 的真跑项。

### 1.8 入口灰度

**模型**：灰度状态只存在发布快照里 —— `services.<key>.canary = {desired, replicas, weight, header{name,value}|null, external}`，
不建新表。线上快照带这个块 = 该服务正在灰度；服务台账的 desired 始终是 stable。`AppCanary` 是唯一读写这个块的地方；
`AppPending` 不把它算作待发布改动。

**渲染**：灰度中的服务 `X` 多一个节点 `X-canary`（对象名 `<slug>-X-canary`），用灰度版本的 desired 渲染，
副本取 `canary.replicas`，不自动扩缩、不暴露、不带路由。stable 的路由带两个加权后端（`weight` / `100-weight`），
HTTP 且开了 header 时再加一条优先的 header 匹配规则直达 canary。`-canary` 是保留后缀，服务 key 不能以它结尾。

**四个操作**都是普通发布（`AppCanaryService`，走同一执行路径）：

| 操作 | 发布 type | 快照里的服务 | 台账 |
|---|---|---|---|
| 开始 `/application/canary/start` | `CANARY_START` | stable + 灰度块（默认副本 1、权重 10、HTTP 默认 `x-canary: true`） | 不动 |
| 调整 `/application/canary/update` | `CANARY_UPDATE` | 只改给出的字段 | 不动 |
| 全量 `/application/canary/promote` | `CANARY_PROMOTE` | = 灰度版本 desired，去掉灰度块 | 写成灰度版本 desired |
| 回退 `/application/canary/abort` | `CANARY_ABORT` | = 线上 stable，去掉灰度块 | 与线上 stable 不同时写回 |

灰度要求服务已上线、无状态（`persistenceEnabled` 不为 true），且应用没有进行中的执行。**应用线上设置为 L7 网格或服务通过网关暴露（HTTP / HTTPS / TCP）**时才可灰度，具体见下文「内部灰度」。灰度版本的端口、暴露方式、服务类型、协议（HTTP / TCP）必须与 stable 一致。权重范围为 0–100，header 仅适用于 HTTP 后端。

**网关 HTTPS 灰度**沿用 stable 的监听端口和路径前缀。修改前缀前需先结束灰度。网关终止 TLS 后按 HTTP 分流，权重规则与直达 canary 的 header 规则都受相同域名和路径前缀限制。例如前缀为 `/v1/orders` 时，请求 `/admin` 即使携带灰度请求头也不会通过这条路由。前缀只作用于入口路由，内部 waypoint 规则保持原有范围。

live_release_no 只在执行成功时切换，所以失败的操作不改变「是否在灰度」：全量失败后可以回退，回退会把台账一并写回 stable。

**ROUTE 阶段**：`PRECHECK → RENDER → CONFLICT → APPLY → HEALTH → ROUTE → PRUNE → DONE`。APPLY 跳过
`HTTPRoute` / `TCPRoute`（`AppApplyRequestDTO.skipKinds`），HEALTH 不看路由，全部工作负载就绪后 ROUTE 只下发路由
（`onlyKinds`；k8s-server 按 `---` 切文档保留原文过滤）。所以 canary 没就绪前权重不会生效；ROUTE 只确认写入成功，
不读 Istio 的 Programmed（顶层状态在本集群不可信）。下线仍是 `PRECHECK → PRUNE`。

**锁**：灰度中的服务不能改配置、不能移除、不能在普通发布里勾选；有任何服务在灰度时不能回滚、不能下线。
回滚目标快照里若带灰度块会被剥掉（回滚只还原 stable）。

**指标** `/application/canary/metrics`（`window` 只收 5m / 15m / 1h，其余按 15m）：Istio `istio_requests_total` /
`istio_request_duration_milliseconds_bucket`（HTTP：请求/秒、5xx 错误率、P50 / P99）与 `istio_tcp_*`（TCP：新建连接/秒、
收发字节/秒），按 `cluster_name` + `destination_workload_namespace` + `destination_workload=~"<stable>|<canary>"` + `reporter`
过滤、`sum by (destination_workload)` 拆两列（canary 不是独立 Service，只能按工作负载分）。返回
`{window, protocol, internal, external}`：`internal` = `reporter="waypoint"`（集群内调用，应用为 L7 时才有），
`external` = `reporter="source"`（网关进来，服务网关暴露时才有），没有的组为 null；单项查不到为 null（前端「暂无数据」）。
前端只在 canary 错误率比 stable 高 1 个百分点以上时标橙，不拦操作。

**内部灰度**：

- 前提三分：应用线上设置为 L7 网格（`mesh.mode=l7` 且选了 waypoint，`AppSettings.isL7`）→ 集群内调用也分流，没网关暴露的服务也能灰度；
  非 L7 但网关暴露 → 只分网关流量（同入口灰度）；两者都不是 → 不能灰度。
- 网格路由：L7 时灰度中的服务多一条 GAMMA 路由 `<slug>-<key>-mesh`（HTTP 服务 HTTPRoute，TCP 服务 TCPRoute），
  parentRef 是 stable Service 本身（`group: ""`、`kind: Service`、`port`），后端权重 / header 规则与网关路由同一份。
  k8s-server 只认通用参数 `meshRoute` / `protocol`，不知道「灰度」。没在灰度的服务不渲染、调用路径不变。
- 网关 HTTPS 的后端协议固定为 HTTP，网关 TCP 的后端协议为 TCP。其他方式按探针区分，`probeType=tcp` 时用 TCP，默认 HTTP。TCP 服务的 Service 端口名（及 ServiceMonitor 端口）
  为 `tcp`（chart `expose.portName`），`targetPort` 仍是 `http`。
- `external`（「外部流量参与灰度」，默认 true）：只在 L7 且网关暴露时可关；关掉后网关路由不带 canary 后端，网关流量全进 stable。
  非 L7 时传 false 报错；没有网关暴露时存 false。旧灰度块没有这个字段按 true 读。**一个权重**同时管内部与外部。
- header 直达对集群内调用同样生效，但需要调用方把请求头往下传（平台不注入）。
- 网格锁：有服务在灰度时，应用设置不能进出 L7、不能换 waypoint（`AppServiceConfigService.updateSettings` 与发布勾选
  「应用设置」两处都拦，「有服务在灰度（…），先全量或回退再改网格」）；跟随 / 不加入 / L4 之间、链路追踪仍可改。前端：原本 L7 → 网格整块只读；
  原本非 L7 → L7 选项置灰。

**界面**：入口在应用页服务列表的操作列 —— 未灰度显示「开启灰度」（直接弹对话框，顶部说明分流范围；未上线 / 非 L7 且无网关暴露 / 有状态时置灰并提示原因），
灰度中显示「管理灰度」（抽屉：分流范围说明、权重滑块 + 快捷档、「外部流量参与」开关（L7 且网关暴露才有）、header 规则、
指标按「内部调用」「网关进来」分两张表、两个版本的 Pod、修改灰度版本配置 / 全量 / 回退）；
服务详情页不放灰度；应用详情页状态旁「灰度中 N%」；发布对话框里灰度中的服务不可勾选；
发布记录显示四种灰度类型。

### 1.9 取消进行中的发布（`/application/execution/cancel`）

执行在 PENDING / RUNNING 时占着应用（`uk_app_exec_active`），此时只能等它自己走完或失败：健康检查阶段最长等
`platform.application.timeout-minutes`（默认 30 分钟）。「取消」让使用者立刻停下，不用干等。

- 语义 = **置 INTERRUPTED**（不新增状态）：worker 的 `claim` 只认 PENDING / RUNNING，下一步就不再推进；
  之后可以「继续」（从当前阶段接着跑，发布号不变），或直接发新版本取代它（`supersedeInterrupted`）。
- **不回滚**：已经下发到集群的对象、已经切过去的新版本 Pod 都留在原地；正在执行的那一步可能已经把对象发出去。
  要回到上个版本得自己回滚或再发一次。
- 竞态：`cancel` 与进度落库都是条件更新（`status in ('PENDING','RUNNING')`）。取消正好落在某一步执行中时，
  那一步收尾写 0 行、不改回 RUNNING；`finish` 的「执行行 + 线上发布号 + 发布状态」三处写入在同一个事务里，
  先确认执行行还能写（0 行 = 已被取消 / 取代，整笔不写），崩溃则回滚后下一拍重跑。
- 权限：`tenant:application:write`（谁能发布谁能取消，迁移 `V2026_11_09_3` 从「创建发布」的绑定复制）。

### 1.10 调度与挂载（nodeSelector / tolerations / affinity / volumes）

服务页拆成两个页签：**「调度」**（nodeSelector / 亲和 / 容忍）与**「挂载」**（卷 + 挂载点），
表单直接复用工作负载编辑器的同一批组件（`NodeLabelEditor` / `AffinityEditor` / `TolerationEditor` /
`VolumeEditor` / `VolumeMountEditor`），形状也与工作负载页一致；渲染时 platform-api
（`AppScheduling`）再翻成 K8s 原生字段交给 chart。

写进 desired 的键（都进快照，随发布下发；空对象 / 空列表不存，否则「没有这个键」和「空」会被当成待发布改动）：

| 字段 | 形状 | 规则 |
|---|---|---|
| `nodeSelector` | `{ "disktype": "ssd" }` | 标签名按 K8s qualified name 校验；值可为空 |
| `tolerations` | 工作负载页的 `Toleration[]` | operator 缺省 `Equal`；`Equal` 必须有 key；`Exists` 不能带 value，key 为空 = 容忍所有污点；effect ∈ `NoSchedule / PreferNoSchedule / NoExecute`；`tolerationSeconds` 只用于 `NoExecute` |
| `affinity` | 工作负载页的紧凑结构（`nodeAffinity.required/preferred`、`podAffinity`、`podAntiAffinity`） | 发布时翻成 K8s 的 `requiredDuringSchedulingIgnoredDuringExecution` 等字段；没有内容的 term 丢掉（空 term 会废掉整条 required）；Pod 亲和的 `matchLabels` 进 `labelSelector`；没有 `topologyKey` 的 Pod 亲和 term 丢掉 |
| `volumes` | 工作负载页的 `VolumeDef[]` | 类型与工作负载页相同：`emptyDir / configMap / secret / persistentVolumeClaim / hostPath / projected / downwardAPI / csi / nfs`；卷名 DNS 标签（≤63）且唯一；`configMap`、`secret` 的 items 必须同时填 key 与 path；`projected` 至少一个来源，`downwardAPI` 至少一个文件项；`emptyDir.sizeLimit` 在 desired 里按字节存，渲染成 `Gi / Mi` 数量 |
| `volumeMounts` | 工作负载页的 `VolumeMount[]`（`name / mountPath / readOnly / subPath`） | `name` 必须引用本次定义的卷；`mountPath` 绝对路径、唯一，不能互相覆盖，也不能与持久化数据卷（默认 `/data`）、配置文件路径、日志目录重叠 |

- **应用挂载宿主机目录需要平台管理员身份**。平台管理员切入租户后，仍可使用 `hostPath`，包括只换镜像的流水线自动部署。流水线按本次触发人核对当前角色，普通成员不会继承应用创建人的权限。切入后仍使用目标租户的 ServiceAccount。
- 直接 NFS、CSI 内联卷及独立工作负载的宿主机目录仍限平台管理员在平台视图代管。普通成员可以移除受限挂载或改用 PVC。PVC 底层使用 NFS、CSI 不受限制。
- 候选下拉：节点标签来自 `nodeCatalog`（按应用所在集群）；ConfigMap / Secret / PVC 来自资源域上下文，
  切到「挂载」页签时服务页会把命名空间对齐到应用所在命名空间（与「打开工作负载页」同一做法）。
- 渲染：`AppScheduling` 产出 `podAffinity` / `podVolumes` / `podVolumeMounts`，chart 里与
  `configFiles`、`platform-otel-logs`、StatefulSet 的持久化 `data` 卷并列。都在 Pod 模板里，
  改了自然滚动；**不进 `configHash`**（那是给 subPath 配置文件的）。

## 2. 配置文件

服务页「配置文件」页签：每条一个绝对路径 + 内容。

| 规则 | 值 |
|---|---|
| 路径 | 绝对路径，不以 `/` 结尾，每段只含 `[A-Za-z0-9._@+=,-]`，不能有 `.` / `..` / 空段，≤255 字符 |
| 冲突 | 路径不能重复、不能互相嵌套；不能落在持久化数据卷（默认 `/data`）之内 |
| 数量 / 大小 | 每服务至多 20 个，内容合计至多 512KiB |
| 引用 | 只允许 `host` / `port` / `address` / `url` |

渲染：一个服务一个 ConfigMap `<slug>-<key>-files`（键 `file-0..N`），每个文件 `subPath` **只读**挂到
它的路径，不覆盖目录里的其他文件。`subPath` 挂载**不会跟随 ConfigMap 更新**，所以文件内容计入
Pod 模板注解 `platform.coding/config-hash`：改文件 → 哈希变 → 发布时滚动。没有配置文件的服务哈希不变
（老服务升级后不会因此重启）。`-files` 与 `-env` / `-secret` / `-headless` 一样是保留后缀，服务和依赖
key 不能以它结尾。

## 3. 上线

新环境按[全新安装步骤](../../README.md#42-全新安装数据库)初始化，直接前往第 5 节验收。下文及 §3.1 只记录旧画布版本的一次性迁移，所列开发期 SQL 并非当前版本安装步骤。已有环境升级前先确认来源版本、数据备份及对应迁移是否齐全。

1. **上线前在平台库查旧应用，并用线上现有构建删掉部署过的**（仅限旧画布迁移）：
   ```sql
   SELECT id, name, namespace, status, current_revision,
          EXISTS (SELECT 1 FROM platform_application_resource r WHERE r.app_id = a.id) AS has_objects
     FROM platform_application a
    WHERE deleted_at IS NULL AND spec_json IS NOT NULL AND spec_json <> '';
   ```
   `current_revision > 0` 或 `has_objects = 1` 的是**部署过的旧画布应用**，必须在升级前用线上现有构建的页面删除
   （会 prune 它建过的对象，PVC 与中间件实例保留）。新构建已没有「旧模型只读」守卫，这类应用留到升级后会被当成
   新应用放行发布，它在资源台账里的旧对象从此无人认领。其余（从未部署过的）由清理迁移转成新模型的空应用，无需处理。
   提前和使用方确认要删的应用。
2. **手工重放迁移**（本仓没有 Flyway，启动日志不会有 Migrating schema），按文件名顺序：
   `V2026_11_02_10__application_release` → `V2026_11_02_11__application_release_permissions` →
   `V2026_11_02_12__application_release_rollback_permission` → `V2026_11_02_13__application_dependency_permissions` →
   `V2026_11_02_14__drop_application_canvas_legacy`。最后这条是画布遗留清理（§3.1），**第 0 步报
   「存在已部署的旧画布应用…」表不存在就说明第 1 步没做干净**：回到第 1 步删掉后再重放本条（它会跳过所有结构改动，
   可重复执行）。之后再重放 `V2026_11_03_1__application_dependency_update_permission`（修改外部连接的权限行）、
   `V2026_11_06_1__application_release_offline_permission`（下线的权限行）。
   main 上的 `V2026_11_01_1__object_storage_platform_page`、`V2026_11_01_2` 与本批无关，照各自说明重放。
   **取消发布**：`V2026_11_09_3__application_execution_cancel_permission` 要先重放再部署 platform-api
   （新端点没有权限行会被 `PermissionCrossCheckRunner` 判为缺口、直接拒启），重放后重新登录或等权限缓存 TTL。
3. **上线前在真 MySQL 上各跑一次两条条件更新**（单测只覆盖了 mock）：执行表 mapper 的 `reopen`
   （继续已中断的执行）、`supersedeInterrupted`（新发布取代已中断的执行）、`cancel`（取消发布）与
   `updateProgress`（进度落库，只认 PENDING / RUNNING）。用一条手工造的
   `INTERRUPTED` 执行行跑一遍，确认语法与影响行数后删掉这行。**不要留到上线后**：这两条 SQL 平时不走，
   写错了不会在启动或普通发布时暴露，只会在第一次「继续已中断的执行」或「新发布取代已中断的执行」时
   才报错 —— 那正是用户最需要它们的时候。
4. **重建** k8s-server、platform-api、platform-web（platform-data / platform-common 作为依赖一起构建）。
   **k8s-server 必须先于 platform-api 部署，且升级窗口内不要发布**：新 platform-api 对旧 k8s-server 会写出
   未展开的 `$(_REF_n)` 值、丢掉 configFiles，并沿用旧的就绪判定。另外先让仍在进行的旧画布部署操作跑完再升级，
   它们的 worker 随升级一并删除，不会再被续跑。
5. **platform-api 只能单副本**：执行器的进度、依赖初始化的恢复都假设只有一个实例；
   多副本会出现两个实例同时推进同一个执行。
6. **「重下发全部模板」**：私有镜像拉取依赖命名空间 default SA 已挂 `platform-registry-pull`
   （命名空间分配时下发；渲染时不再注入）。没挂的命名空间发布会卡在拉镜像。
7. **重新登录**：权限行有新增，旧会话拿不到新码。

**网关端口暴露及 HTTPS 升级步骤（§1.5）**

1. **本次 HTTPS 功能无需执行 SQL。** 复用现有 `platform_ingress_port.protocol` 列。连同 platform-common、platform-data 依赖重新构建后，按 k8s-server → platform-api → platform-web 顺序部署。待新版本全部就绪再启用网关 HTTPS。
2. 在 Istio 组件中核对[应用端口池](../../k8s-server/src/main/resources/charts/components/istio-gateway/README.md)。已启用端口池的集群沿用现有配置。首次启用时确认没有占用池段的 NodePort，再保存组件配置，生成网关 Service 的 `pool-<端口>` 端口及 Gateway 的 `allowedListeners`。检查集群已安装 ListenerSet 与 ReferenceGrant CRD。
3. 按[证书管理](cert-manager.md)准备好平台证书和 DNS。网关静态端口表无需逐个添加应用监听。ListenerSet 和 ReferenceGrant 由平台维护，租户无需写权限。使用只读页时确认租户模板包含 `listenersets` 的 get/list/watch，旧模板缺少权限时更新并重新下发。

旧环境可按历史版本号核对端口表（`V2026_11_08_1`）及 ListenerSet 只读页权限和租户模板（`V2026_11_08_2`）。

**HPA / 可观测 / 服务网格（§1.7）**：先重放 **V2026_11_07_1**（`platform_application` 加 `settings_json` / `settings_version`
两列 + `/application/settings/update` 权限行，绑 admin / tenant_admin；新 mapper 读这两列，不重放直接 SQL 报错），
重新登录拿新码。然后重建 k8s-server → platform-api → platform-web，
**k8s-server 先部署**：新 platform-api 发的注入参数（`podAnnotations` / `podLabels` / `serviceLabels` / `extraEnv` /
`logMountDir` / `targetMemory`）旧 k8s-server 不认，会被静默忽略 —— 发布成功但注解、标签、内存指标都不生效。

**入口灰度（§1.8）**：
1. 重放 **V2026_11_09_2**（五条权限行：四个写端点 `tenant:application:write`、指标 `tenant:application:read`；
   按已持有「创建发布」/「应用概览」的角色回填绑定）。不重放则 platform-api 被 `PermissionCrossCheckRunner` 拒启。
2. 重建 k8s-server → platform-api → platform-web，**k8s-server 先部署**：新 platform-api 发的 `skipKinds` / `onlyKinds`
   旧 k8s-server 不认，APPLY 会把路由一并下发（canary 没就绪就接流量），ROUTE 再下发一次；chart 的 canary values 旧版也没有。
3. 重新登录或等权限缓存 30 秒。

**内部灰度（§1.8「内部灰度」）**：无 SQL。重建 k8s-server → platform-api → platform-web，**k8s-server 先部署**：
新 platform-api 发的 `meshRoute` / `protocol` 旧 k8s-server 不认，会被静默忽略 —— 灰度「成功」但集群内调用不分流、TCP 服务端口名不变。
注意 TCP 服务（`probeType=tcp` 或网关 TCP）下次发布 Service 端口名会从 `http` 变成 `tcp`（滚动不影响连接，但按端口名匹配的外部配置要跟着改）。

### 3.1 画布遗留清理（V2026_11_02_14）

画布模型的遗留在代码和库里都已删除：

- 库：`platform_application.spec_json` / `current_revision` 两列，`platform_application_revision` /
  `platform_application_operation` 两张表，旧接口（`/application/update`、`/application/preview`、
  `/application/deploy`、`/application/operation/get`、`/application/revision/list`）的 5 条权限行及其角色绑定。
- 代码：对应实体与 mapper、`AppGuard` 的「旧模型应用只读」守卫、`ApplicationView` / 概览的 `legacy` 字段、
  前端的「旧模型」标签与提示条。
- **保留**：`platform_application_resource`（新发布也记账）、`platform_application_reference` 与
  `platform_middleware_instance.app_id` / `app_node_id`（新依赖也用）。

迁移对从未部署过的旧应用：状态改回 `DRAFT`、画布建的中间件实例解除归属（回到中间件商店）、画布引用行删除。
部署过的旧应用**不能**交给迁移处理，见 §3 第 1 步。

## 4. 旧模型应用

上线后不再有「旧模型应用」：部署过的已在升级前删除，没部署过的成了新模型的空应用，照常添加服务、发布。

## 5. 验收清单（未验证，部署后由使用者在真集群执行）

在目标集群按以下清单逐条核验并记录结果。

- [ ] 重复发布不新建中间件实例，也不重跑初始化脚本。
- [ ] 只改环境变量会滚动 Pod，未勾选的服务不重启。
- [ ] 只改配置文件会滚动 Pod；容器内文件内容与路径正确、只读；同目录其他文件还在。
- [ ] 镜像拉取失败时，发布停在 HEALTH，旧 Pod 继续服务。
- [ ] 平台「发布自己」（或发布中滚动更新 platform-api）：旧 Pod 停机释放租约，新 Pod 几秒内接手并走到成功，不进「已中断」。
- [ ] Redis 不通时重启 platform-api，执行进入「已中断」，点继续能完成（顺带验证 `reopen` 的 SQL）。
- [ ] 发布卡在健康检查时点「取消发布」：几秒内变「已中断」、发布/下线按钮恢复可用；点「继续」能从当前阶段跑完；
      已下发的对象仍在（取消不回滚）。断得准一点：取消瞬间正好在某一步执行中，那一步收尾不能把状态改回「进行中」。
- [ ] 下线：对象全部删除、PVC 还在；再发布一次（全选）后服务恢复，StatefulSet 挂回原来的卷。
- [ ] NodePort：留空时概览显示平台分配的端口且可访问；改成固定端口后发布，端口变成固定值；改回「不暴露」后 Service 变 ClusterIP。
- [ ] 已中断时直接发新版本，旧执行被取代（顺带验证 `supersedeInterrupted` 的 SQL）。
- [ ] 一个应用卡住时，其他应用仍能发布。
- [ ] 回滚后线上配置与旧快照一致。
- [ ] 口令不出现在快照、清单和接口响应中。
- [ ] 依赖初始化：MySQL / PostgreSQL / Redis / ES / Kafka 各成功一次、各故意失败一次，失败时状态为失败且日志可读。
- [ ] 跨命名空间绑定：应用 ns 里出现 `mwdep-*` 凭据副本，引用 `${依赖.password}` 的服务能启动、能连上实例；
      移除该依赖再发布后副本被清理；同名实例在另一个 ns 时不会互相覆盖。
- [ ] Harbor 选 tag、新版本提示、资源页跳转在真实 Harbor 上可用。
- [ ] 清理迁移：有部署过的旧应用时第 0 步报错且表结构不变；删掉后重放，两列两表与 5 条权限行消失，未部署的旧应用变成可发布的空应用。

网关端口暴露（§1.5）：

- [ ] 网关 HTTP：`curl http://节点IP:端口` 通；网关 TCP（如 MySQL / TLS 服务）`节点IP:端口` 通；概览显示「已生效」。
- [ ] 仅保存网关 HTTPS 后，发布同空间另一应用，预留端口仍未出现在 ListenerSet 中。发布本应用后检查 `p<端口>-https`、`ResolvedRefs`、HTTPRoute 和原 HTTP 后端，按 §1.5 验证访问。
- [ ] 同一命名空间两个 HTTPS 服务均可通过统一访问域名的不同端口访问。移除一个仍保留对应 ReferenceGrant，移除最后一个后授权撤销，平台证书和其他命名空间的入口不受影响。
- [ ] 更改 Istio 组件的统一访问域名或 Secret 名称后，已有 HTTPS 服务所在的各命名空间自动同步监听和授权。复核监听域名、证书引用、端口和路径，确认实际握手返回预期证书。
- [ ] 更改 HTTPS 路径前缀后仅保存，线上入口不变。发布后新前缀生效，回滚后旧前缀恢复。
- [ ] HTTP、HTTPS 和 TCP 切换时端口不变，路由类型（HTTPRoute / TCPRoute）与 listener 协议正确。HTTPS 切回 HTTP 后旧路由没有附着到明文监听。
- [ ] 同一命名空间两个应用各有网关服务：ListenerSet 里两条 listener 都在；其中一个下线后另一个不受影响。
- [ ] 下线：本应用端口释放；命名空间里没有别的网关服务时 ListenerSet 删除、命名空间标签 `ingress.platform.coding/ports` 去掉。
- [ ] 下线后再发布：重新分到端口并可访问（端口可能变化）。
- [ ] Istio 组件里把端口池缩小到不含在用端口：保存被拦下，逐条列出「应用 / 服务 / 端口」；端口池与端口表重叠被拦下。
- [ ] 没装 Istio（或没有 ListenerSet CRD）的集群：网关选项置灰；发布含网关服务的旧快照在 PRECHECK 失败并提示 ListenerSet。

HPA / 可观测 / 服务网格（§1.7）：

- [ ] **真跑**：从「手动副本 3」切到 HPA（min 2）的那次发布，副本保持 3、不被重置为 1（交接 manager 生效；managedFields 里 `spec.replicas` 归 `platform-app-replicas-handover`）。StatefulSet 与 Deployment 各验一次。结论：（待回填）
- [ ] **真跑**：HPA 经 scale 子资源写的 replicas 在 managedFields 里是独立 manager，之后连续发布两次，HPA 扩出的副本不被打回。结论：（待回填）
- [ ] 没装 metrics-server / Prometheus Operator / OTel / Istio 的集群：对应开关置灰；直接调接口开启被拒；已开启的服务在组件卸载后仍能发布，预览有警告；关闭能发布。
- [ ] 应用设置开链路追踪 + 一个 Java 服务选语言、一个 Nginx 服务不选：只勾「应用设置」发布，两个服务都滚动，只有 Java 服务带探针注解；日志在 ES、链路在 Tempo，服务概览「历史日志」「链路」直接过滤到它。
- [ ] 应用设置 L4：全部服务纳管后网格拓扑能看到（只有 TCP 边）；命名空间另配了 waypoint 时，本应用服务仍不走它。
- [ ] 应用设置 L7 选 waypoint：有端口的服务出现 L7 边，后台进程不受影响；waypoint 删掉后发布预览报「应用设置：…不存在」。
- [ ] 回滚到接入前的版本，注解 / 标签随之消失。
- [ ] 卸载 OTel 后回滚到接入后的版本：确认框有警告，回滚照常完成。

调度与挂载（§1.10）：

- [ ] nodeSelector 指向带该标签的节点并发布：Pod 落在目标节点；标签改成不存在的值后发布，Pod 一直 Pending、
      发布停在 HEALTH，诊断里能看到调度失败原因（旧 Pod 继续服务）。
- [ ] tolerations：给节点打 `NoSchedule` 污点，加对应容忍后可调度；去掉容忍再发布变成 Pending。
- [ ] affinity：在工作负载同款表单里配一条 podAntiAffinity 让副本分散；空 term 被丢掉（不会废掉整条 required）。
- [ ] 挂载：emptyDir / ConfigMap / Secret / PVC 各挂一次，卷定义与挂载点分开填；挂载点引用不存在的卷、
      路径与持久化 `/data` 或配置文件重叠时保存被拒；projected / downwardAPI / CSI / NFS 至少各在 helm 清单里渲染一次。
- [ ] 平台管理员切入租户后，应用可配置 `hostPath`，手动发布和流水线换镜像后路径不变。撤销管理员角色后再次发布被拒。普通租户成员不能新增或保留该挂载发布。
- [ ] 切入租户后，直接 NFS、CSI 内联卷及独立工作负载的 `hostPath` 仍不可新增，接口拒绝保留这些挂载提交。
- [ ] 回滚到设置调度前的版本：nodeSelector / tolerations / affinity / volumes 随之消失。

入口灰度（§1.8）：

- [ ] 为网关 HTTPS 设置路径前缀并开启灰度，验证前缀下请求按权重或 header 命中，前缀外的路径即使带灰度 header 也不会通过该路由。
- [ ] 网关按权重分流，含 0 和 100 两个边界；HTTP 带 `x-canary: true` 的请求总进 canary（header 规则优先于权重）。
- [ ] 开始灰度时 canary 镜像不存在：执行停在 HEALTH 失败，canary 收不到任何流量（ROUTE 没执行）；之后可直接「回退」。
- [ ] 全量期间持续请求不中断，没有 5xx 尖峰。
- [ ] 指标 label 核对：`destination_service_name` / `destination_service_namespace` / `cluster_name` 在网关上报的序列上存在，
      两个版本能分开统计；HTTP 延迟用 `_milliseconds_bucket`。结论：（待回填）
- [ ] TCP 服务按权重分连接。
- [ ] 全量失败（如新配置起不来）后回退：服务恢复为灰度前配置，台账不残留待发布改动。

内部灰度（§1.8「内部灰度」）：

- [ ] waypoint 上挂 Service 的 HTTPRoute 按权重分流，含 0 / 100 边界；header 规则优先于权重；集群内另一个服务（如 web）调 stable Service 的结果符合权重。
- [ ] TCPRoute 挂 Service 在 waypoint 上是否支持。不支持则 TCP 服务前提里加一条（L7 下也不能内部灰度），HTTP 不受影响。结论：（待回填）
- [ ] `external=false` 时网关进来的请求 100% 进 stable；`external=true` 时按权重。
- [ ] 指标：`reporter`（`waypoint` / `source`）与 `destination_workload` 的实际取值，两组、两个版本能分开且不重复计数。结论：（待回填）
- [ ] 结束灰度后网格路由被删除，内部调用全部回到 stable，没有 5xx 尖峰。
- [ ] 非 L7 网格、网关暴露的服务灰度行为与入口灰度一致，且不渲染网格路由。
- [ ] TCP 服务 Service 端口名改为 `tcp` 后，网关 TCP 暴露、L4 / L7 网格下连接正常，ServiceMonitor 照常抓取。

## 6. 已知限制

- **调度与挂载**：`nodeSelector` 只是标签匹配，租户能选到任何带该标签的节点（含控制面，只要标签对得上）；
  应用的 hostPath 允许平台管理员切入租户后使用，直接 NFS、CSI 内联卷仍限平台视图代管。灰度版本若挂了 ReadWriteOnce 的 PVC，
  两个副本可能抢不到同一块盘（与「有状态服务不能灰度」同源）。
- **灰度**：集群内调用分流依赖应用为 L7 网格（非 L7 时 canary 只接网关进来的流量）；内部 header 直达要调用方透传请求头；
  TCPRoute 挂 Service 在 waypoint 上未核对（见 §5）；有状态服务不能灰度；
  灰度版本不自动扩缩；指标 label 名与 reporter 取值未在真集群核对（见 §5）；灰度配置弹窗开放镜像、环境变量、配置文件、
  资源与命令、调度（nodeSelector / 亲和 / 容忍）与挂载（卷 + 挂载点）（开始时另有副本数），
  探针、HPA、可观测、持久化等沿用 stable（接口本身接受完整 desired）。

- 网关 HTTPS 使用本集群 Istio 组件配置的域名，一个服务一个端口。管理员维护证书与 DNS，应用不能覆盖域名或 Secret，启用后不会自动设置 HTTP 到 HTTPS 的重定向。
- 缩小端口池的拦截只看分配表里的 ACTIVE 行，不看集群上残留的 listener。
- 依赖新建不支持 Milvus，以及 ES Kibana/TLS/IK、Redis 分片副本等高级参数：先去中间件商店建，再绑定。
- ES 初始化的 `initPath` 可调该实例的任意 ES API（只作用于自己的实例，暂不收紧）；集群内 TLS 用 `curl -k`。
- 初始化排队超过 15 分钟会过期。出队后单次 Job 最长运行 10 分钟，若平台 15 分钟仍未取得结果，清扫任务把此次尝试标为失败。手动重试前需核实脚本已产生的变更。
- `MYSQL_PWD` 已被 MySQL 标记弃用，但客户端仍认。
- Harbor 镜像下，用户自填的 `imagePullSecrets` 列表里删不掉平台 Secret（保存时会再并入）；
  字符串形式的 `imagePullSecrets` 不合并；之前已自填列表的服务需要再保存一次才会并入平台 Secret。
- 发布列表的运行状态取台账而非实时探测。
- 只读成员除了在界面上，也能通过 API（`overview.desired`、`release/get`）看到环境变量的字面值；
  敏感值请用 Secret 引用而不是字面值。
- 一个 EXTERNAL 依赖被修改（或删除后以新地址重新添加）后回滚：会部署旧快照里的旧地址，而概览显示的是新地址；
  引用方随即显示为待发布，再发布一次即恢复为新地址。
- `${依赖.url}` 对非 HTTP 类型依赖拼出的是 `http://host:port`，只对说 HTTP 的依赖有意义
  （ES 按实例 TLS 开关取 http/https）。
- HEALTH 等待应用内**所有**服务：未勾选的服务若不健康，会挡住其他服务的发布，直到它修好；
  执行记录的消息（进行中与超时失败）会点名未就绪的对象。
- 回滚没有单独的预览接口：前端用 `release/get` 读两份快照对比。
- **快照 / 清单列的容量**：`platform_app_release` 的 `snapshot_json`、`manifest` 是 MEDIUMTEXT（16MiB）。
  配置文件每服务至多 512KiB，内容同时进快照和清单（ConfigMap），所以一次发布里配置文件大的服务
  一多（十几个服务都接近上限）就可能写不进去，发布在建记录时失败。真遇到再改 LONGTEXT 或给每次发布设总量上限。
- **`-env` / `-files` ConfigMap 在 APPLY 阶段就被覆写**，早于 HEALTH：发布失败停在 HEALTH 时旧 Pod 仍在跑
  旧配置（环境变量启动时读一次、subPath 不跟随更新），但这期间任何旧 Pod 重启（崩溃、驱逐、节点故障）
  都会读到**新**的环境变量和配置文件，配旧镜像。ConfigMap 名不带版本号，是有意的取舍（不留历史 ConfigMap）；
  发布失败后尽快修复再发，或回滚。

## 7. 应用事件（2026-11-17）

应用页「事件」页签读的是**本应用对象的 Kubernetes 事件**（排障第一现场：为什么没起来、为什么重启），
不是平台操作流水 —— 「谁改了什么、发没发成功」看「发布记录」，两者不重复。

- **端点**：`POST /application/events` → platform-api → k8s-server `POST /application/events`。
  权限码 `tenant:application:read`，迁移 `V2026_11_17_1`（**先重放再部署 platform-api**，否则启动即 fail-closed）。
- **归属口径**：标签 `platform.coding/app=<appId>` 找 Pod / Service / Deployment / StatefulSet；
  ReplicaSet 与 Pod 按「工作负载名-」前缀并入。**不含依赖（中间件）的事件** —— 那边详情页有自己的事件块。
- **现读、不缓存、不轮询**：打开页签拉一次 + 手动刷新；默认 200 条，`limit` 夹在 1~500。
- **`warningsOnly` 在服务端过滤**：事件有条数上限，在前端筛会漏掉更早的 Warning。
- **`serviceKey` 由 platform-api 回填**：按对象名匹配 `<slug>-<服务 key>`，key 按长度降序匹配
  （否则 `api` 会把 `api-v2` 的对象先认走）。对不上的对象前端显示为「未归属」。
- **服务行联动**：概览的 `ServiceRow.podIssues`（k8s-server 已经算好的 Pod 级归因）在服务表格「状态」列
  显示第一条，点了把事件页签切过去并只看这个服务（`v-model:service-key` 双向绑定）。
- **保留期**：apiserver 的事件默认只留 1 小时（`--event-ttl`）。页面上「没有事件」不等于「没有问题」。

