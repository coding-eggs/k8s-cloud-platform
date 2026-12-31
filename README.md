# K8s 云管平台（k8s-cloud-platform）

面向**多集群 Kubernetes** 的 Web 管理平台。平台管理员负责纳管集群、网络与组织；租户在自己的命名空间里
做应用交付、资源管理、中间件与观测。仓库是 **Maven 多模块后端 + Vue 3 单页前端**，四个可部署服务、三个库模块。

![平台总览：平台服务与集群健康、按资源类型的整体汇总](docs/images/platform-overview.png)

> 全新安装只需向空的 MySQL 8 数据库导入一份 [install.sql](platform-data/src/main/resources/db/install.sql)。导入结果给出管理员初始口令。认证服务首先启动，生成本站 OAuth 密钥。

### 产品特点

- **两个视图，各司其职**：平台视图管集群、网络、组织与运维；租户视图只看自己的命名空间，做应用、资源、存储和观测。
- **多租户隔离分四层**：权限表、端点边界、资源边界、K8s RBAC 层层把关，默认拒绝；权限行漏配时应用直接拒启。
- **跨集群交付**：首次搭建环境时，把线上应用复制为目标草稿，重新绑定依赖后手动发布。后续从成功的发布记录中选择服务，按镜像摘要晋级到已有应用。见 [§3.2 应用交付](#32-应用交付核心链路)。
- **多集群对比**：并排查看 2～4 个集群的版本、运行时、组件状态和安装配置，分别筛选有差异或信息不完整的项目。
- **中间件开箱即用**：Redis、MySQL、PostgreSQL、Kafka、RabbitMQ、Elasticsearch、Nacos、Milvus 八款，
  支持创建实例、改规格、查连接方式、管理用户与对外暴露。
- **集群组件一键安装**：仓库内置 Helm chart，Istio、Calico、Prometheus、Thanos、Tempo、SeaweedFS、Harbor 等
  可直接从页面安装；**新建集群向导**免登录生成一套可执行的 kubespray 部署包（在线 / 全离线）。
- **从发布排查故障**：在应用监控中对照发布时间、入口流量和依赖健康状态，点击发布号查看执行日志、集群事件及相关告警，再跳到事发时段的工作负载日志。
- **网络能力到位**：Gateway API 七类对象、ListenerSet 端口池、Istio ambient、Calico 地址池与 BGP 都有可视化管理。
- **租户自助**：租户提交空间开通、扩容与续期申请，管理员集中审批，也可提前回收空间或恢复已归零的空间。
- **全域搜索**：`Ctrl + K` 命令面板同时匹配菜单、页内操作和资源名，直接落到详情。
- **操作可追溯**：写操作和被拒绝的请求都进审计日志；权限点可按 URL 反查覆盖关系，排障直接定位到权限码。
- **深浅双主题**可在顶栏切换。本文截图均取自测试环境的浅色模式。

---

## 1. 架构总览

```
浏览器（同源）
   │
   ▼
platform-web（nginx）
   ├── /api/**  ──▶  platform-gateway（:8090）── 接口级鉴权 + 403 审计
   │                    ├── /**              ──▶ platform-api（:8081）── HTTP ──▶ k8s-server（:8080）── fabric8 ──▶ 被纳管的 K8s 集群
   │                    └── /oauth-clients/**、/jwks/** ──▶ platform-auth 的 /auth/internal/**
   └── /auth/** ──▶  platform-auth（:9527/auth）── 签发 JWT、暴露 JWKS

网关 / platform-api / k8s-server / auth 的 /internal/** 都校验 JWT（网关原样透传 token）；MySQL / Redis 由后端服务按需访问。
```

| 模块 | 类型 | 端口 | 职责 |
|---|---|---|---|
| [`platform-web`](platform-web) | 部署单元 | 80（dev 50000） | Vue 3 SPA + nginx 反向代理、TLS 终止（可选） |
| [`platform-gateway`](platform-gateway) | 部署单元 | 8090 | API 网关：接口级鉴权（权限表）、403 审计、路由到 api / auth |
| [`platform-api`](platform-api) | 部署单元 | 8081 | 管理面 BFF：业务规则、数据库、聚合与缓存（只校验登录，接口级权限在网关） |
| [`k8s-server`](k8s-server) | 部署单元 | 8080 | K8s **执行面/适配器**：零业务逻辑，唯一直接访问 K8s API 的进程 |
| [`platform-auth`](platform-auth) | 部署单元 | 9527（`/auth`） | 统一认证与授权服务器：登录、OAuth2/OIDC、令牌签发、会话续期 |
| [`k8s-core`](k8s-core) | 库 | — | fabric8 封装：operations / converter / factory，只被 k8s-server 依赖 |
| [`platform-common`](platform-common) | 库 | — | 公共组件：JWT 编解码、响应码、通用模型与工具 |
| [`platform-data`](platform-data) | 库 | — | 持久层：MyBatis Mapper、实体、**SQL 迁移脚本** |

**请求链路**：浏览器 → nginx（`/api` 原样转发）→ platform-gateway（接口级鉴权）→ platform-api（业务）→ HTTP → k8s-server（边界判定 + K8s 调用）。
platform-api **不依赖 fabric8**，也不直接连集群。

**两个特例**：

- **新建集群向导**（`/clusters/new`）是纯前端页面，**免登录**（挂在 `PublicLayout` 上）：只生成 kubespray 部署包，
  不落库、不发请求，因此不需要后端参与，也不占权限码。
- **集群连接**：kubeconfig 加密存库，k8s-server 解密后用 fabric8 直连；镜像里**没有 kubectl**，
  需要落盘的清单（Calico CRD、应用发布、初始化 Job）统一走 `ManifestApplier`。

---

## 2. 技术栈与依赖

### 2.1 后端

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | **21** | 全部模块；`-parameters` 编入字节码 |
| Spring Boot | **4.1.2** | 以 BOM import，不是 `spring-boot-starter-parent` |
| fabric8 Kubernetes Client | **7.9.0** | k8s-core 使用；含同版本 `tekton-client` |
| MyBatis Spring Boot Starter | 4.0.1 | `mapper/**/*.xml`，下划线转驼峰 |
| PageHelper | 4.1.1 | 分页（mapper 里不写 LIMIT） |
| Spring Security | Boot BOM | OAuth2 授权服务器（auth）/ 资源服务器（api、k8s-server、gateway） |
| Nimbus JOSE+JWT | 10.4 | JWS/JWE 编解码 |
| Google Tink | 1.21.0 | 加密工具 |
| Knife4j | 4.6.0 | OpenAPI 文档（三个服务都开） |
| Jackson | 3.x（`tools.jackson`） | Boot BOM 管理；k8s-server 同时存在 Jackson 2（fabric8 / MinIO 带入） |
| JGit | 6.10 | 流水线「触发前预览 commit」与变更清单解析（platform-api） |
| MinIO Java SDK | 8.5.17 | S3 协议客户端（SeaweedFS 桶/对象操作） |
| Caffeine | 3.2.3 | 本地缓存（auth） |
| Spring Session Redis | Boot BOM | 会话放 Redis，多实例/重启不丢 |
| Spring WebSocket | Boot BOM | Pod exec / 日志 follow 的 WS 升级 |
| Spring Data Elasticsearch | Boot BOM | 日志查询中心数据源 |
| JavaMail | Boot BOM | 告警邮件通知 |
| Helm | **4.2.0** | k8s-server 镜像内置（`docker/tools/linux-amd64/` 预置 tar 包），组件安装用 |

### 2.2 前端（`platform-web`）

| 组件 | 版本 | 用途 |
|---|---|---|
| Vue / Vue Router | 3.5 / 4.5 | SPA、history 路由 |
| Vite | 8.1 | 构建与 dev server（`/api`、`/auth` 代理） |
| TypeScript / vue-tsc | 6.0 / 3.3 | 类型检查（`npm run build` 会先跑） |
| Element Plus | 2.9 | UI 组件库 |
| Tailwind CSS | 3.4 | 原子化样式 |
| ECharts | 5.6 | 指标曲线、拓扑 |
| Vue Flow | 1.48 | 流水线画布、应用拓扑 |
| dagre | 3.1 | 网格拓扑自动布局 |
| xterm.js | 6 | 容器终端 |
| highlight.js | 11 | YAML 展示与高亮 |
| pinyin-pro | 3.29 | 命令面板（拼音首字母匹配菜单） |
| axios | 1.7 | HTTP 客户端 |

**Node 版本**：`^22.18.0 || >=24.12.0`（见 `package.json` 的 `engines`）。

### 2.3 外部基础设施

| 依赖 | 必需性 | 用途 |
|---|---|---|
| MySQL | 必需 | 用户/租户/角色/权限/集群注册/分配表/流水线与发布台账等 |
| Redis | 必需 | auth 会话、api 的跨实例 TTL 缓存和 Harbor 项目同步锁 |
| Kubernetes 集群 | 必需 | 被纳管对象；kubeconfig 加密存库 |
| Prometheus / Thanos | 可选 | 集群概览、指标曲线、告警规则 |
| Alertmanager | 可选 | 告警事件推送到 `/alert/webhook` |
| Elasticsearch | 可选 | 日志查询中心 |
| Tempo + OTel Collector | 可选 | 链路追踪 |
| Harbor | 可选 | 镜像仓库组件 + 平台镜像来源改写目标 |
| SeaweedFS | 可选 | 对象存储组件（桶、凭据、对象浏览） |

### 2.4 仓库内置 Helm chart

`k8s-server/src/main/resources/charts/` 下是平台"集群组件安装"和"中间件商店"直接使用的 chart：

- **components**：cert-manager、csi-driver-nfs、gateway-api、harbor、istio（base/cni/istiod/ztunnel/gateway）、metrics-server、
  otel-operator、prometheus-operator、projectcalico-crds、tigera-operator、seaweedfs、tekton-operator、tempo、thanos
- **middleware**：redis、mysql、postgresql、kafka、rabbitmq、elasticsearch、nacos、milvus
- **app**：应用发布渲染出的工作负载模板

各 chart 的约定与踩坑写在 `charts/components/<chart>/README.md`（**组件级 README**，版本目录只记录该版本事实）。

---

## 3. 功能一览

平台管理员从集群和租户的角度查看资源，租户在已分配的命名空间内交付应用。下表按操作入口列出主要能力。

| 域 | 主要能力 |
|---|---|
| **总览** | 平台总览展示服务与集群健康、资源状态、集群容量及命名空间分布。租户总览汇总告警、应用与流水线状态，按配额统计 CPU 和内存占用，可从异常项定位资源 |
| **集群** | 加密登记 kubeconfig、免登录新建集群向导、集群探活与启停、版本与配置对比、节点管理（封锁调度、驱逐、详情）、容量与命名空间用量、配额与 LimitRange、存储类、卷快照类与快照内容 |
| **组织** | 租户与成员、命名空间分配、租户申请审批、待回收空间、用户、角色与权限、权限点、RBAC 模板、OAuth 客户端 |
| **网络** | Service、Gateway API 七类对象（GatewayClass / Gateway / ListenerSet / HTTP·GRPC·TCP·TLS·UDPRoute）、路由五合一页面、网格拓扑、Calico（IPPool 与 IPAM 派生视图 / 保留 IP / BGP 配置·对等体·过滤器） |
| **应用** | 服务与后台进程编排、中间件与外部依赖、配置文件、变量引用、调度与挂载、HPA、网格、拓扑、应用复制、发布预览、入口灰度、取消、回滚、下线、环境晋级、应用监控与故障时间线 |
| **中间件与流水线** | 八款中间件的实例、用户、对外暴露与指标管理，五种依赖的初始化脚本示例。Tekton 流水线编排、运行、日志、源码预览与差异、重试和产物发布，Git 凭据、镜像仓库与镜像来源纳管 |
| **资源** | Deployment、StatefulSet、DaemonSet 的副本调整、重启、历史与回滚，识别 Operator 管理的工作负载。Pod 日志、Exec 终端与文件下载，HPA、ConfigMap、Secret、PVC、持久卷 |
| **存储** | PVC / PV、卷快照（创建/恢复）、对象存储（SeaweedFS 桶、凭据、对象浏览与预览、桶配额、匿名读） |
| **观测** | 告警（列表/详情/认领/备注/排障入口）、ServiceMonitor / PodMonitor / PrometheusRule、日志查询（ES）、链路追踪（Tempo） |
| **运维** | 审计日志、通知方式、个人中心；命令面板（`Ctrl+K`：菜单、页内操作、资源名搜索） |

平台域与租户域使用**两套权限码**（`platform:*` / `tenant:*`）。管理员可持有两类权限，租户角色只能持有 `tenant:*`。授予或回收租户角色后，权限随缓存刷新生效，默认约需 30 秒。

### 节点维护、扩容与快照计划

- **节点管理 → Drain** 先按命名空间、工作负载查看可能受影响的就绪副本、emptyDir 临时数据与 Pod 中断预算。预览有效期为一分钟，提交时集群会再次判断能否驱逐。
- **节点管理 → 添加工作节点** 登记工作节点名称、IPv4 和 SSH 用户、端口，下载扩容包。在原 Kubespray 环境按包内说明校验 inventory 与集群身份后执行。平台持续跟踪节点注册与 Ready 状态。SSH 私钥留在运维端。
- **集群组件 → NVIDIA GPU Operator** 仅支持 DRA 整卡分配。请先核对 [GPU 整卡管理的部署前置要求与运行流程](docs/development/gpu-dra.md)，再查看[组件安装说明](k8s-server/src/main/resources/charts/components/gpu-operator/README.md)和 [WSL 单卡验证范围](tools/wsl-dra/official/README.md)。
- **租户扩容申请 / 管理员审批 → 扩容用量对照** 展示当前 requests、配额、七天用量均值与观测峰值。CPU 和内存分别列出配对样本差距最大的五个工作负载。历史指标来自 Thanos，每 30 分钟采样，缺样时标注覆盖范围。
- **卷快照 → 定时快照与恢复验证** 为已绑定的 PVC 设置每日执行时间、时区、保留份数与失败通知。恢复验证会从快照创建临时文件系统卷，挂载后读取目录，记录结果并清理。需要支持快照的 CSI 驱动和集群可拉取的验证镜像；离线集群可在 k8s-server 配置 `platform.snapshot.verification-image`。

### 3.1 集群与租户管理

[Kubernetes 准入 Webhook 实战](docs/development/admission-webhooks/README.md) 从 Pod 标签练习入手，演示变更、验证和准入排错。

在 **集群管理 → 版本与配置对比** 中选择 2～4 个集群，核对 Kubernetes、Istio、Calico 版本和组件配置。页面区分集群登记值、组件探测结果和最近安装的规格快照。下图选择了「有差异」，可见两个集群的 Kubernetes 版本、容器运行时和角色不同。选择「含未知」可查看因集群停用或探测失败而缺失的信息。

![测试环境中两个集群的版本、容器运行时与角色差异](docs/images/cluster-comparison.png)

租户可在 **租户总览 → 空间申请与回收** 中申请开通、扩容或续期。管理员在「组织 → 租户申请审批」集中处理申请，在「待回收空间」处理到期空间，也可从租户详情提前回收。回收前可查看受影响的工作负载、Pod、数据卷和回收策略。

- **Pod 归零**会暂停 CronJob、撤销租户访问，保留命名空间、工作负载定义和普通 PVC。已过期的空间需先续期。恢复空间时会解除 Pod 数量限制，恢复租户访问和本次暂停的 CronJob。独立 Pod 需要手动重建。
- 空间到期后可选择**删除整个空间**。这会删除命名空间及其中的资源，卷数据可能随存储回收策略删除。此操作无法通过「恢复空间」撤销。

<details>
<summary>查看租户总览中的交付状态、配额和运行资源</summary>

![租户总览中的告警、交付状态、CPU 和内存配额](docs/images/tenant-overview.png)

</details>

### 3.2 应用交付（核心链路）

**首次搭建环境用「复制应用」，后续发布新版本用「晋级」。** 两者都支持同一租户内跨集群、跨命名空间操作。

| 场景 | 操作入口 | 目标环境会发生什么 |
|---|---|---|
| 首次搭建生产环境 | 应用详情 → [复制应用](docs/development/application-copy.md) | 从当前线上快照创建独立草稿，不包含源应用的待发布改动。重新绑定依赖、凭据和存储，核对入口及环境配置后手动发布。镜像和卷数据需另行准备 |
| 将验证过的版本推到生产 | 发布记录 → 成功版本 → [晋级](docs/development/environment-promotion.md) | 选择已有且已发布的目标应用，按服务预览镜像差异。默认保留目标线上配置及依赖，目标草稿中其他改动单独发布。确认后可从目标发布记录追溯源版本 |

#### 配置服务与依赖

服务可通过环境变量引用依赖、其他服务或自身。例如，`DB_HOST=${db.host}` 引用数据库地址，`PORT=${api.port}` 让 `api` 读取自己配置的端口。服务可通过 NodePort 或 Istio 网关对外暴露，依赖支持跨命名空间绑定。

在「应用详情 → 依赖 → [初始化脚本](docs/development/application-release.md#中间件依赖初始化)」中，MySQL、PostgreSQL 提供 SQL 示例，Redis 提供命令示例，Elasticsearch 提供目标路径和 JSON 请求体，Kafka 提供 Topic、分区数和副本数示例。「填入示例」只填充空白表单。实例就绪后手动执行，后续发布不会重跑脚本。执行日志可能包含脚本内容，请勿写入明文口令。

<table>
  <tr>
    <td width="50%" valign="top"><img src="docs/images/app-copy-draft.png" alt="复制应用时核对线上发布号并选择目标位置"><br>复制前核对线上发布号，目标应用先保存为草稿。</td>
    <td width="50%" valign="top"><img src="docs/images/app-init-example.png" alt="Elasticsearch 初始化示例中的索引路径和映射"><br>Elasticsearch 的目标路径与 JSON 请求体分开填写。</td>
  </tr>
</table>

#### 运行时切换分支和构建参数

流水线列表在名称旁显示「运行中」「待部署」或「部署中」。勾选「只看执行中」可筛选有任务的流水线。点击单个任务的标记可直接查看运行详情，并发任务会显示数量，点击进入运行历史。页面可见时每 5 秒自动更新任务状态。

「上次构建分支」取运行历史中最近一次触发的分支或标签，包括执行中和失败的构建。悬停可查看各 Git 节点的完整引用。同名分支会合并显示，使用仓库默认分支时显示「默认分支」。没有运行记录或没有参与构建的 Git 节点时显示「—」。

在流水线列表、编辑器或运行历史中点击「运行」。弹窗中的修改只对本次生效。每个 Git 节点可独立搜索远程分支或标签，切换后重新预览并锁定提交。分支和标签同名时优先列出分支。变更对比从最近 20 次成功运行中查找同一节点、仓库和分支或标签的提交。

- 「使用上次运行参数」从最近的运行快照恢复仍适用的参数和发布目标，重新获取所选分支的最新提交。确认前请核对镜像 Tag 和自动部署开关。断点重试沿用原提交和构建配置，不会再次发起自动部署。
- Java 节点留空命令时可填写 Maven Profile（多个用英文逗号分隔）并调整是否跳过测试，默认仍跳过。自定义命令原样执行，只有显式引用对应变量才显示输入项。例如 `mvn -B -P${MAVEN_PROFILE} -DskipTests=${SKIP_TESTS} clean package` 需要在节点或运行时填写 Profile，测试变量默认值为 `false`。已写死 `-Pdev -DskipTests` 的命令不会追加参数。
- 镜像 Tag 留空时沿用节点生成规则。临时指定固定 Tag 可能覆盖仓库中的同名标签。
- 自动部署默认关闭。开启后，选择同租户、集群和命名空间中已发布的应用，勾选一个或多个服务，或点击「全选可部署服务」。镜像节点上预先配置的目标会作为默认选项。使用上次运行参数时也能恢复旧版的单服务选择。
- 平台按镜像仓库地址匹配本次运行的镜像节点，匹配到多个节点时需要手动指定来源。屏蔽镜像节点或其上游时，隐藏对应的 Tag 输入框并取消相关部署勾选。服务的全部镜像来源都被屏蔽时，该服务也会隐藏。恢复节点后可重新勾选。原本没有匹配镜像、未上线、有待发布改动或正在灰度的服务会显示不可选的原因。
- 构建成功后，平台逐项核对选中服务的镜像摘要，并提交一次应用发布。任一目标校验失败，整批不提交。构建和发布状态分别记录。发布权限或临时凭据失效、线上版本变化时可核对后从构建产物手动发布。

已有数据库升级时，按顺序执行尚未应用的 [流水线运行参数脚本](platform-data/src/main/resources/db/migration/V2026_12_12_1__pipeline_run_parameters.sql) 和 [发布说明扩容脚本](platform-data/src/main/resources/db/migration/V2026_12_12_2__application_release_commit_notes.sql)，再更新 k8s-server、platform-api 和 platform-web。全新安装已包含相关列和权限。

#### 从构建产物到发布

1. 在应用发布窗口采用仓库推荐的镜像版本，或从流水线运行详情选择「发布到应用」。平台保留镜像标签和对应的 SHA-256 摘要。悬停在服务的镜像标签上可查看完整摘要。
2. 勾选要上线的服务，核对差异、告警和阻断项后确认发布。每次发布都生成不可变快照。手填普通标签仍可发布，后续晋级要求源快照中所选镜像具有可验证的摘要。
3. 对外提供 HTTP 服务时可按需启用入口灰度。发布后对照监控判断影响，必要时从发布记录回滚。

#### 发布说明

普通应用发布和流水线自动部署会把本次镜像对应的 Git 提交信息写入发布说明。每个上游 Git 节点取实际检出的那次提交，包含标题和正文。每条信息保留最多 2048 个 UTF-8 字节，超长部分以省略号标记。多个服务使用同一次提交时只记录一次。

手动发布时可以预览只读的提交信息。手动发布和自动部署都可以填写最多 512 个字符的补充说明。平台在发布时根据构建归档生成最终说明并保存，后续切换分支或清理流水线记录不会改变它。复用上次运行参数时不会带入上次的补充说明。

从应用中选择镜像时，平台按同租户、集群、命名空间内的仓库、标签和摘要核对成功构建的归档。只有普通标签、来源存在歧义、旧归档未保存提交信息或仅变更服务配置时，可以手动填写发布说明。

### 3.3 应用监控与故障时间线

在「应用详情 → [监控](docs/development/application-monitoring.md)」选择最近 1、6 或 24 小时。先看经平台 HTTP 网关进入应用的请求速率、5xx 错误率和 P95 延迟，再按服务查看就绪副本、重启、CPU、内存及流量趋势。图中的竖虚线标记发布时间，缺少采样的区间留空。

![应用入口近 24 小时的请求速率、5xx 错误率、P95 延迟和发布标记](docs/images/app-entry-metrics.png)

**从指标跳到发布记录**。点击上图下方的发布号 `#73`，或在「发布记录」中打开「故障时间线」，按时间查看发布步骤、Kubernetes 事件与关联告警。可筛选「只看异常」，也可跳到事发时段的工作负载日志。集群事件受 Kubernetes 保留时间限制，过期后可查当次发布的执行日志。

<details>
<summary>查看发布 #73 的故障时间线</summary>

![同一次发布的关联时间范围、日志入口和预检记录](docs/images/release-timeline.png)

</details>

**检查依赖**。八种中间件按指标类型展示状态变更、整数柱状图或趋势折线。以 Elasticsearch 为例，绿色表示分片全部分配，黄色表示副本分片未分配，红色表示主分片未分配。未分配分片持续为零时显示摘要，查询速率用折线展示。共享实例的指标也包含其他应用的负载。

![Elasticsearch 集群状态变更、未分配分片和查询速率](docs/images/app-elasticsearch-health.png)

---

## 4. 快速开始

### 4.1 前置

- JDK 21、Maven 3.9+（本机实测 3.10）
- Node `^22.18 || >=24.12`、npm
- MySQL（库 `k8s_cloud_platform`）、Redis
- 一个可访问的 K8s 集群及 kubeconfig（首次纳管时在页面里导入）
- **仅「新建集群向导」需要**：一份 [kubespray v2.32.0](https://github.com/kubernetes-sigs/kubespray) checkout，用来执行生成的 inventory

### 4.2 全新安装数据库

在 MySQL 8.0 中创建空库，从仓库根目录打开 MySQL 客户端后执行以下命令。先确定用户在浏览器中访问平台前端的地址。安装脚本使用这个地址为内置 OAuth 客户端 `platform-web-client` 登记登录回调。SQL 使用当前选中的库，遇错请停止执行。

```sql
CREATE DATABASE k8s_cloud_platform CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
USE k8s_cloud_platform;
-- 本地使用 http://localhost:50000 时可直接执行 SOURCE。
-- 使用其他入口时，取消下一行注释，换成实际的协议、域名（或 IP）及端口。
-- SET @platform_origin = 'https://k8s.example.com';
SOURCE platform-data/src/main/resources/db/install.sql
```

脚本会自动追加 `/callback`。`@platform_origin` 只在当前 MySQL 连接生效。使用 Navicat 时，选择空库，在同一查询窗口执行 `SET`（如需）和整份 [install.sql](platform-data/src/main/resources/db/install.sql)，从最后一个查询结果保存管理员初始口令。

使用结果中的 `admin` 和随机生成的 `initial_password` 登录。首次成功登录会把安装口令摘要更新为 BCrypt，管理员可在个人中心设置自己的密码。安装包含权限目录、内置角色和角色授权、命名空间 RBAC 模板及 Web OAuth 客户端，租户、集群和业务数据从空状态开始。首次启动 `platform-auth` 时，`JwkBootstrap` 会在空的 `oauth2_jwk` 表中生成本站的签名密钥和加密密钥，后续启动复用表中已有的密钥。

#### 前端登录回调

| 浏览器访问前端的地址 | 安装前的 `@platform_origin` | 客户端管理页的「登录回调」 |
|---|---|---|
| `http://localhost:50000` | 可省略，使用默认值 | `http://localhost:50000/callback` |
| `https://k8s.example.com` | `https://k8s.example.com` | `https://k8s.example.com/callback` |
| `http://192.168.1.20:50000` | `http://192.168.1.20:50000` | `http://192.168.1.20:50000/callback` |

安装后增加域名或更换端口时，用管理员账号打开「OAuth 客户端」，编辑 `platform-web-client`，在「登录回调」中填写完整地址并保存。若域名和内网 IP 都用于登录，每个地址单独一行。更换入口时，可先从原入口登记新地址，再从新入口验证登录。

前端默认按浏览器当前地址生成回调，多个入口可沿用这个默认值。显式配置时，前端依次使用容器运行时变量 `PLATFORM_OAUTH_REDIRECT_URI`、构建期变量 `VITE_OAUTH_REDIRECT_URI`、当前页面的 `origin + /callback`。更新容器运行时变量后，按新配置启动容器并刷新页面。

如果点击登录后停在认证服务错误页，可在浏览器开发者工具的「网络」中找到 `/auth/oauth2/authorize` 请求，将其查询参数里解码后的 `redirect_uri` 与「登录回调」逐项对照。协议、主机、端口和路径都须精确匹配，`/callback` 与 `/callback/` 是两个不同的地址。

### 4.3 编译与测试

```bash
# 后端全量构建 + 测试
mvn -B clean package

# 只构建某个服务（含它依赖的库模块）
mvn -B -pl platform-api -am -DskipTests package

# 前端类型检查 + 构建；集群向导的纯函数有单测
cd platform-web && npm ci && npm run build
npm run test:install-plan
```

从仓库根目录可单独复验两个多副本场景：

```bash
mvn -pl k8s-server -am -Dtest=PipelineArchiveConcurrencyTest -Dsurefire.failIfNoSpecifiedTests=false test
mvn -pl platform-api -am -Dtest=HarborRegistryConcurrencyIT -Dsurefire.failIfNoSpecifiedTests=false test
```

流水线用例默认使用 H2。验证 InnoDB 行锁时，将 `PIPELINE_ARCHIVE_TEST_MYSQL_URL`、`PIPELINE_ARCHIVE_TEST_MYSQL_USER` 和 `PIPELINE_ARCHIVE_TEST_MYSQL_PASSWORD` 指向一次性的空 MySQL 测试库；用例会在其中建表。Harbor 用例通过 PATH 中的 `redis-server` 启动独立的本机 Redis，也可通过 Maven 参数 `-Dredis.test.executable=绝对路径` 指定程序。

> 父 POM 用的是 BOM import，所以 `spring-boot-maven-plugin` 的 `repackage` 已在父 POM 里显式绑定 ——
> 产物是可执行的 fat jar；没有这段绑定会得到"没有 Main-Class"的瘦 jar。

### 4.4 本地启动顺序

1. MySQL、Redis
2. `platform-auth`（9527）—— **必须最先起**：其它服务首次校验令牌就要拉 JWKS，auth 没起来会全站 401
3. `k8s-server`（8080）、`platform-api`（8081）、`platform-gateway`（8090，启动即读权限表）
4. `platform-web`

```bash
java -jar platform-auth/target/platform-auth-1.0.0.jar
java -jar k8s-server/target/k8s-server-1.0.0.jar
java -jar platform-api/target/platform-api-1.0.0.jar
java -jar platform-gateway/target/platform-gateway-1.0.0.jar
```

前端开发（Vite 代理 `/api` → 网关 8090、`/auth` → `OAUTH_UPSTREAM`；默认端口 50000）：

```bash
cd platform-web && npm ci && npm run dev
```

生产构建：

```bash
cd platform-web && VITE_OAUTH_ISSUER=/auth VITE_OAUTH_CLIENT_ID=platform-web-client \
  npm ci && npm run build-only
```

登录回调的地址示例、多入口登记和排查步骤见[前端登录回调](#前端登录回调)。部署时如需固定回调，`platform-web` 容器在启动时会把 `PLATFORM_OAUTH_REDIRECT_URI` 写入 `/runtime-config.js`，同一份前端构建可复用。

### 4.5 新建集群向导（免登录）

`/clusters/new`（集群页的「新建集群」）是**纯前端**的 kubespray 配置生成器：不执行、不落库、不发请求。

- 五步：基础（名称 / K8s 版本 / 运行时）→ 节点（逐行填写或批量导入）→ 网络与入口（CIDR、API 入口、CNI）
  → 介质（在线 / 离线，镜像源与代理）→ 部署包。
- 末步给出拓扑、校验结果与 `inventory/<集群名>/`（`hosts.yaml` + `group_vars/**` + `README.md`，
  离线时含 `offline.yml`），可单文件下载或打包 `.zip`。
- 在 kubespray **v2.32.0** checkout 根目录执行：

  ```bash
  cp -r <下载目录>/<集群名> inventory/
  ansible-playbook -i inventory/<集群名>/hosts.yaml cluster.yml
  ```

- CNI 选「平台管理」时，向导里的 Pod CIDR 必须与之后在组件页安装 Calico 时填的 CIDR **一字不差**，
  否则集群立即断网 —— 生成的 README 里会写明这一点。

### 4.6 镜像构建（**两步，Dockerfile 不编译**）

```bash
# 1) 先在仓库根编译
mvn -B -pl platform-api -am -DskipTests package
# 2) 再打包镜像，构建上下文是模块目录
docker build -f platform-api/Dockerfile -t k8s-cloud-platform/platform-api:latest platform-api
```

`k8s-server` 镜像额外内置 **Helm 4.2.0**（构建期从 `docker/tools/linux-amd64/` 的预置 tar 包解压，全程离线），
并复制内置 chart 到 `/app/charts`；**镜像里没有 kubectl**（2026-11-06 起改由 `ManifestApplier` 落盘）。
四个服务的 Dockerfile 头部都写了该服务的运行参数与必填环境变量，部署前值得逐个读一遍。

---

## 5. 配置（环境变量）

默认值写在各自的 `application.yaml` / `application.yml` 里，**多数是研发环境地址**（192.168.x），
容器部署时必须覆盖为真实地址。常用项：

| 变量 | 服务 | 说明 |
|---|---|---|
| `MYSQL_HOST` / `MYSQL_PORT` / `MYSQL_USERNAME` / `MYSQL_PASSWORD` | api、auth、k8s-server | 同一个库；**网关用的是 `MYSQL_USER`**（不是 USERNAME） |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` / `REDIS_DATABASE` | api、auth、gateway | auth 会话固定用 database 1；api 缓存默认同库，键前缀区分（`spring:session:*` vs `platform:cache:*`） |
| `AUTH_URL` | api、k8s-server、gateway | auth 的 origin，**不带 `/auth`**；各服务自己拼 `/auth/oauth2/jwks` |
| `API_URL` / `API_CONTEXT_PATH` | gateway | platform-api 上游；context-path 默认 `/api` |
| `JWT_AUDIENCES` | api、auth、k8s-server、gateway | aud 白名单（逗号分隔），**四处同值**，默认 `platform-web-client` |
| `K8S_SERVER_URL` | api | k8s-server 地址，默认 `http://127.0.0.1:8080` |
| `KUBECONFIG_AES_KEY` | api、k8s-server | 解密集群 kubeconfig；**与库中密文绑定**，不可随意更换 |
| `CREDENTIAL_AES_KEY` | api | 凭据库主密钥；**与库中密文绑定** |
| `ALERT_WEBHOOK_TOKEN` | api | Alertmanager webhook 共享密钥 |
| `THANOS_QUERY_URL` | api | 指标曲线数据源 |
| `TEMPO_QUERY_URL` | api | 链路追踪数据源 |
| `PLATFORM_ES_URL` / `PLATFORM_ES_USERNAME` / `PLATFORM_ES_PASSWORD` | api | 日志查询（留空 = 页面提示未配置） |
| `DOCKERHUB_ENABLED` | api | 是否探测 Docker Hub 公开仓库（镜像来源解析） |
| `OBJECT_STORAGE_DEFAULT_MAX_BUCKETS` / `_MAX_UPLOAD_MB` / `_MAX_DOWNLOAD_MB` | api | 对象存储默认每租户桶上限、单次上传/下载大小上限 |
| `OUTBOUND_PROXY_SERVER` / `_PORT` / `_TARGETS` | api | **白名单**出站代理：只有列出的目标走代理，内网一律直连 |
| `PIPELINE_LOG_MAX_BYTES` / `PIPELINE_LOG_RETENTION_DAYS` | api | 单步日志上限、日志保留天数 |
| `PIPELINE_ARCHIVE_ENABLED` / `PIPELINE_RUN_TIMEOUT` / `PIPELINE_TIMEOUT_CHECK` | k8s-server | CI 归档与超时对账 |
| `PIPELINE_LOG_MAX_BYTES` | k8s-server | **必须与 platform-api 那份一致** |
| `COMPONENT_CHARTS_DIR` | k8s-server | 内置 chart 目录，镜像里是 `/app/charts` |
| `OBJECT_STORAGE_NAMESPACE` / `OBJECT_STORAGE_CONFIG_SECRET` / `OBJECT_STORAGE_S3_DEPLOYMENT` | k8s-server | SeaweedFS 组件的定位参数 |
| `HARBOR_DEFAULT_HOST` / `HARBOR_TLS_CERT_FILE` / `HARBOR_TLS_KEY_FILE` | api | Harbor 安装表单默认值 |
| `VITE_OAUTH_ISSUER` / `VITE_OAUTH_CLIENT_ID` | platform-web（**构建期**） | 改了要**重新构建**，不是重启容器 |
| `PLATFORM_OAUTH_REDIRECT_URI` | platform-web（**运行时**） | 优先指定登录回调。留空时采用构建期值，两者均为空时使用当前页面 origin + `/callback` |
| `VITE_OAUTH_REDIRECT_URI` | platform-web（**构建期，可选**） | 运行时值为空时才生效；仅为兼容保留 |
| `PLATFORM_GATEWAY_URL` / `PLATFORM_AUTH_URL` | platform-web（nginx） | `/api/**` 一律转网关（不再直连 api）；地址**不要以 `/` 结尾** |
| `OAUTH_UPSTREAM` | platform-web dev server | 真实 auth 的 origin（不带 `/auth`） |

### 5.1 纳管集群的集群侧前提

接入或重建集群时，按[集群侧前提](docs/development/cluster-prerequisites.md)核对 Tekton 特性开关、配额下的容器默认资源、可动态供应的 StorageClass、RWX 存储及 Alertmanager 回调地址。

- **Istio 指标采集**。平台安装或升级 Istio 时维护 4 个 PodMonitor 和 1 个 ServiceMonitor。先安装 Istio 的集群，在平台安装或升级 Prometheus 时会补齐规则。应用入口三张图都缺少样本时，先核对 Prometheus 选择器和外部网关抓取目标。详见[网格指标采集](docs/development/cluster-prerequisites.md#mesh-metrics)。
- **Harbor 数据源迁移**。切换到内置 PostgreSQL 前，先暂停后台任务，在组件配置中勾选「暂停应用以迁移数据」并保存。待应用暂停后导出旧库，保持暂停并切换数据源。自行导入、验证数据后，取消勾选并保存以恢复应用。

---

## 6. 目录结构

```
k8s-cloud-platform/
├── k8s-core/            fabric8 operations / converter / factory（仅 k8s-server 依赖）
├── k8s-server/          K8s 执行面；内置 charts、预置 Helm 与 ManifestApplier
├── platform-auth/       OAuth2/OIDC 授权服务器（/auth）
├── platform-gateway/    API 网关：接口级鉴权、403 审计、路由
├── platform-api/        管理面 BFF：业务、DB、聚合缓存
├── platform-common/     JWT、响应码、通用模型
├── platform-data/       MyBatis Mapper/实体 + resources/db/install.sql（全新安装）
├── platform-web/        Vue 3 SPA；src/views 按域分目录，utils/clusterInstall 是向导的纯函数
├── docs/                开发与运维文档（见 §8）、学习笔记、在研设计和截图
├── scripts/             harbor-replication.py（镜像同步进 Harbor）、fetch-k8s-tools.sh（更新 Helm 包）
└── cert/                本地部署证书（被 .gitignore 排除）
```

被 `.gitignore` 排除的本地内容：`cert/`（部署证书）、`.claude/`、`.superpowers/`、各模块 `target/`。

---

## 7. 必须知道的约定与注意事项

### 7.1 安装 SQL 与开发变更记录

全新安装使用 `platform-data/src/main/resources/db/install.sql`。开发阶段的增量 SQL 保存在同目录的 `migration/`。修改表结构、内置角色或接口权限时，同步更新安装 SQL，使空库安装能够通过启动权限校验。

已有数据库的发布说明扩容、扩容任务外键与索引、时间字段和旧 GPU 表清理，见[数据库升级顺序与回退说明](docs/development/backend-review-c05dd292.md#数据库结构与升级)。旧 GPU 清理脚本会删除数据，须先确认旧服务停用并验证备份。

### 7.2 权限是 fail-closed 的，权限行必须进迁移

- API 域按 `(服务, HTTP 方法, 服务内路径)` 映射到权限码，默认拒绝，**判定在 platform-gateway**；
  各服务启动期自检（api 的 `PermissionCrossCheckRunner`、auth 的 `InternalEndpointCrossCheckRunner`），
  **漏配权限行 = 应用拒绝启动**。API 域规则写入提交后，当前 API 刷新本地规则并通过 Redis 通知网关和其他 API 实例。
  两侧默认每 60 秒重读一次，补偿漏收的通知或上次刷新失败。写接口返回 `PENDING` 时数据已提交，无需重复写入。
- ⚠️ api 自己只校验登录：api / auth 端口必须只对网关开放（NetworkPolicy），见 [platform-gateway/README.md](platform-gateway/README.md)。
- 权限码**不在 token 里**（2026-10-09 起）：platform-api 在请求期现算权限闭包（30s TTL 缓存），
  角色变更后可能短暂读到旧权限。等缓存刷新后重新请求 `/user/me`，再核对菜单和实际操作。
- 回滚开关：`platform.jwt.permissions-in-token=true`。
- 可分配权限集合由后端 `/role/permission/assignable` 下发，**前端不要自己按 `platform:` / `tenant:` 前缀过滤**。
- **页面码与 API 码是两件事**：页面可见性用 `pageCodes.ts` 的 Page 域码（`meta.requiresPerm`），
  接口是否放行仍由权限表按 API 码判定。

### 7.3 分层是硬规则

```
HTTP → Controller（只做绑定与包装）→ Service（业务/编排/降级）→ Client（传输）→ k8s-server
```

- controller **禁止**注入 `K8s*Client` / `K8sServerGateway`，**禁止**出现 k8s-server 路径字符串，**禁止**业务判断。
- 每个资源一个 Service，即使当前是纯透传。
- **k8s-server 零业务逻辑**（用户钦定）：它只回答"能不能碰这个端点""能碰哪些 namespace""用谁的凭据"。
- **同类资源不抽公共基类**：宁可逐资源各写一份（2026-10-09 明确否决抽象提案）。
- 完整判据与自查清单：[docs/development/backend-layering.md](docs/development/backend-layering.md)。

### 7.4 安全边界分四层，`K8s*Client` 不是边界

| 层 | 实现 | 判什么 |
|---|---|---|
| ① 网关权限表（platform-gateway） | 权限码 ANY-of，默认拒绝 | 细粒度"能不能做这件事" |
| ② k8s-server 端点边界 | `AccessBoundary`（`PLATFORM` / `TENANT` / `UPSTREAM`）+ `PLATFORM_SCOPE` | 哪个端点是平台侧 |
| ③ k8s-server 资源边界 | `ResourceAccessResolver` + 分配表三元组 | 能碰哪些 namespace、用谁的凭据 |
| ④ K8s RBAC | 租户 SA / admin kubeconfig | 集群侧第二道闸 |

新增 controller 必须继承基类或实现 `AccessBoundaryAware`，**读不到声明会被 fail-closed 拒绝**（连平台管理员一起 403）。
普通租户的命名空间范围按 `platform_tenant_namespace` 核对。平台身份优先使用管理端 client，业务归属和代管权限另见[后端分层](docs/development/backend-layering.md)。

### 7.5 OAuth 必须同源

- `platform-auth` 配了 `server.servlet.context-path=/auth`，所有端点都在 `/auth/**`；
  反代只需一条 `/auth/` 前缀，且 **proxy_pass 不能带 URI**（会剥掉前缀）。
- platform-api / k8s-server / gateway 的 `AUTH_URL` **只写 origin**（不带 `/auth`），各服务自己拼 JWKS 地址。
- 前端 `VITE_OAUTH_ISSUER` 只写上下文路径 `/auth`；`redirect_uri` 必须与 auth 库中注册的一字不差。
- 续期/keepalive/登出依赖 `SameSite=Lax` 的会话 Cookie：`localhost` 与 `127.0.0.1` 也算跨站。
- `/internal/**` 不再用共享密钥头，改为校验 JWT（网关原样透传 token）；`X-Platform-Internal-Token` 已删除。
- 局域网 **http 是非安全上下文**：`crypto.subtle`、`navigator.clipboard` 不存在，代码里已有纯 JS / execCommand 兜底，
  新代码不要假设它们可用。

### 7.6 写 K8s 对象：SSA 与 ManifestApplier

- fabric8 7.9.0 的 `create` / `update` 统一走 Server-Side Apply，`fieldManager=platform-system`、`force`。
- **atomic list 字段**（如 Gateway 的 `listeners`、某些 CRD 的列表）SSA 不会合并，必须建模或
  "读线上对象 → 整体覆写"（fetch-overlay），否则会丢字段。
- 部分字段（如 Deployment 回滚用的 `pod-template-hash`）必须在写入前剥掉。
- **原样清单（YAML 字符串）一律走 `ManifestApplier`**，不要调 kubectl（镜像里已经没有）：Calico CRD、应用发布、
  初始化 Job 都是这条路。三个约束：按 **YAML 1.1** 解析；没建模的 CRD 落成通用模型；缺 `metadata.namespace`
  时补调用方的默认命名空间。单份清单 30s 超时。

### 7.7 数量单位

K8s `Quantity` 在 DTO 层统一为 **`BigDecimal` 基础单位**：CPU = 核数，内存/存储 = 字节。
接口用 JSON 数字传递。前端可用 m、Mi、Gi 输入和展示，提交前换回基础单位，例如 250m 传 `0.25`、1 Gi 传 `1073741824`。
后端用 [QuantityUtil](k8s-core/src/main/java/com/coding/k8score/util/QuantityUtil.java) 转换。读取时调用 `getNumericalAmount()`，写回时用 `new Quantity(bd.toPlainString())` 避免科学计数法。双向转换都保留 `null`，测试需区分未填写和显式填零。

### 7.8 前端

- 菜单由**路由 meta**（`domain` / `icon` / `order` / `requiresPerm`）派生，加页面 = 在路由上补 meta，
  不要维护第二份菜单清单。同名域跨视图时必须用 `resolveNavLocation().otherFace` 换对面那份。
- 命令面板与侧栏**同源**（`buildSearchEntries`）：页内功能靠路由 `meta.actions` 声明，页面用
  `usePaletteAction` 接住 `?do=<key>`；声明了不接 = 选中后什么也不发生。
- 平台视图 = 管理员专属：非管理员没有该选项，bootstrap 自动落进第一个启用租户。
- **免登录页必须挂 `PublicLayout`**（如 `/clusters/new` 新建集群向导）：`MainLayout` 依赖登录态与权限引导，
  挂上去只会得到空壳侧栏和一串 401。
- 跨命名空间列表是**只读**的：行内操作按顶栏上下文的 namespace 解析，在全局视图里操作会作用到别的命名空间。
- 权限码不再写进 token（2026-10-09 起）。`data.permissions` 缺失表示"由服务端下发"，前端若用 `?? []` 兜底
  会把菜单清空 —— 必须区分"字段不存在"与"空数组"。
- Element Plus 弹窗内部节点没有 `data-v-*`，scoped `:deep()` 匹配不到 —— 用非 scoped 块 + 独有 class 前缀。

### 7.9 运行形态

- 命名空间回收通过数据库行锁复核状态，应用发布执行器通过租约协调。多个执行面副本可以观察同一条流水线运行；归档时先在事务外采集 Pod 日志，再对该次运行加 MySQL 行锁、复核终态并落库。
- 删除流水线运行记录后，平台检查工作区 PVC 的引用。重试或其他运行仍引用时保留，最后一条引用删除后立即尝试回收。每次运行或重试会刷新 24 小时保留期，定时任务兜底清理过期工作区。
- 依赖初始化使用执行令牌隔离重试，防止旧任务覆盖新结果。Job 成功或失败后，平台取完日志即清理脚本 ConfigMap。等待超时或失联时，脚本保留至 Job 结束后由 Kubernetes 级联回收。详见[任务认领与脚本回收](docs/development/application-release.md#中间件依赖初始化)。
- 轮换集群凭据或停用集群时，执行面按连接版本使旧客户端缓存失效。节点和网络资源列表会保留所选集群，原集群不可用时提示切换结果。
- Harbor 同步通过 `platform-common` 的 Redisson 分布式锁按集群和项目互斥。平台 API 的所有副本需使用相同的 Redis 连接配置。Redis 不可用时，项目同步失败，恢复后可从镜像仓库页重试。其他功能的接入方式见[分布式锁](docs/development/distributed-lock.md)。
- 本地开发与集群**共用同一个库**时，两个发布 worker 会抢执行：执行记录带 `owner_id` + 租约，别手工改这两列。
- `CREDENTIAL_AES_KEY` / `KUBECONFIG_AES_KEY` 必须与库中已有密文一致：换值 = 所有凭据/kubeconfig 解不开。
- 缓存读取失败可以回查数据源。默认配置下，缓存、Harbor 同步锁和 auth 会话共用一个 Redis database，运行期间执行 `FLUSHDB` 会同时清除会话和正在持有的锁。
- 告警投递和超时检查按事件 ID 共用 [Redisson 分布式锁](docs/development/distributed-lock.md#告警触发恢复与中断检查)。所有 API 副本须连接同一 Redis 逻辑库。未取得锁时不发送，结果未知的投递不自动补发。集群侧配置见 [cluster-prerequisites.md](docs/development/cluster-prerequisites.md) §1.8。

### 7.10 Java 开发与代码审查

类、方法与关键代码块按[注释规范](docs/standards/java.md#注释规范)维护。以调用方、实现及测试为依据，优先说明调用约束和容易误读的边界行为。

**项目强制约定**　后端生产和测试代码默认禁用 `var`，局部变量、循环变量和 try-with-resources 资源均显式声明类型。类型选择、特殊情况及验证方式见 [Java 编码](docs/standards/java.md)。

Agent 开发从 [AGENTS.md](AGENTS.md) 开始。按任务查阅 [Java 编码](docs/standards/java.md)、[数据访问](docs/standards/database.md)、[接口与分层](docs/standards/api.md)、[安全边界](docs/standards/security.md)、[测试与验证](docs/standards/testing.md) 和[审查清单](docs/standards/review.md)。专题文档提炼手册高频规则和项目约定，条款等级以手册原文为准。

以下约定适用于各后端模块的业务代码和测试代码。

后端开发和代码审查采用阿里巴巴 [《Java 开发手册》黄山版](https://github.com/alibaba/p3c/blob/master/Java%E5%BC%80%E5%8F%91%E6%89%8B%E5%86%8C%28%E9%BB%84%E5%B1%B1%E7%89%88%29.pdf) 作为基准，以下项目约定补充手册。审查时区分**强制、推荐、参考**三个等级。强制项逐条核实，推荐项结合维护成本评估，参考项作为设计建议。Java 21 新特性、框架约束和外部协议需要单独判断，记录例外理由，避免机械替换。

审查覆盖 Java 编程、异常与日志、单元测试、安全、MySQL、工程结构和设计。重点检查空值与集合处理、线程池与资源释放、异常传播、敏感信息、租户隔离、SQL 参数绑定、事务边界和模块依赖。问题记录应注明规则依据、文件与行号、影响和验证方式。扫描候选与确认项分开统计，生产代码与测试代码分别列出。参见[后端首次审查报告](docs/development/backend-review.md)。

- **类引用**。在文件顶部用 `import` 导入类型，正文使用短类名。同包和 `java.lang` 中可直接使用的类型无需导入。同一文件需要两个同名类型时，导入其中一个，另一个保留全限定名。例如已导入 Spring 的 `@Service` 时，Kubernetes 的服务对象可以写作 `io.fabric8.kubernetes.api.model.Service`。整理引用时保留反射、配置和字符串中有实际用途的完整类名。
- **代码注释**。用中文说明容易误读的业务条件、状态变化、权限边界和异常处理。以实现、调用关系和测试能确认的行为为准，无法确认的设计动机或历史原因不写。简单转调无需逐行解释。修改逻辑时同步检查已有注释。
- **数据访问**。平台业务 SQL 写在 [Mapper XML 目录](platform-data/src/main/resources/mapper)下对应的 XML 文件中，禁止注解 SQL。XML 的 `namespace` 使用 Mapper 接口的全限定名，语句 `id` 与方法名一致。迁移时核对参数绑定、动态条件和结果映射，保留必要的 `@Param`。框架原生 JDBC 的直接扩展可沿用 `JdbcTemplate`，集中在独立 Repository。启动初始化和连接级锁等场景见 [JDBC 适用范围](docs/standards/database.md#jdbc-适用范围)。
- **接口文档**。对纳入 OpenAPI 文档的控制器使用 `@Tag` 分组，接口方法用 `@Operation` 说明用途。按需用 `@Parameter` 和 `@Schema` 说明参数、字段、单位和默认行为。接口变更时同步更新文档，权限配置按第 7.2 节核对。
- **变更验证**。整理类引用、补注释或迁移 SQL 时保持业务行为不变。提交前检查 `git diff --check`，按影响范围运行相关测试。仅改注释时可核对差异是否只涉及注释。修改 Mapper 时运行 [MapperXmlBindingTest](platform-data/src/test/java/com/coding/data/mapper/MapperXmlBindingTest.java) 和相关查询测试。跨模块批量重构后在仓库根目录运行 `mvn test`。

---

## 8. 文档索引

| 文档 | 内容 |
|---|---|
| [docs/development/backend-layering.md](docs/development/backend-layering.md) | 后端分层、client 划分、四层安全边界、新增端点 checklist |
| [docs/development/frontend-permission-conventions.md](docs/development/frontend-permission-conventions.md) | 前端权限约定、页面码 vs API 码、视图收敛 |
| [docs/development/cluster-prerequisites.md](docs/development/cluster-prerequisites.md) | 纳管集群的集群侧前提（Tekton、配额、存储、网格指标、告警链路） |
| [docs/development/middleware-store.md](docs/development/middleware-store.md) | 中间件商店：可用条目、实例形态、指标接入、已知限制 |
| [docs/development/object-storage.md](docs/development/object-storage.md) | 对象存储：桶、凭据、权限、限制 |
| [docs/development/application-release.md](docs/development/application-release.md) | 应用发布：模型、变量引用、配置文件、暴露 / 灰度 / 调度挂载 / 事件、上线步骤与验收清单 |
| [应用监控](docs/development/application-monitoring.md) | 应用、服务、依赖的指标口径、数据来源与验证 |
| [环境晋级](docs/development/environment-promotion.md) | 从成功发布推进制品、目标环境配置与发布追溯 |
| [跨集群复制应用](docs/development/application-copy.md) | 首次建立环境时从线上版本创建独立草稿，配置依赖后手动发布 |
| [分布式锁](docs/development/distributed-lock.md) | 公共 Redisson 组件、业务键、事务边界与并发验证 |
| [2026 年 12 月平台功能与验收记录](docs/development/2026-12-platform-changes.md) | 本次开发的功能入口、安装与多副本验证记录 |
| [docs/development/image-registry.md](docs/development/image-registry.md) | 常规复制规则、[GPU Operator 定向同步](docs/development/image-registry.md#同步-nvidia-gpu-operator)、[Calico 扩容预拉](docs/development/image-registry.md#扩容前同步-calico-v3303)与证书轮换 |
| [GPU 节点接入](k8s-server/src/main/resources/charts/components/gpu-operator/README.md) | [WSL 扩容](docs/development/cluster-prerequisites.md#wsl-worker-registration)、[DRA 分规格配额](docs/superpowers/specs/2026-12-10-nvidia-gpu-management-design.md)和[整卡实施与验收](docs/superpowers/plans/2026-12-10-nvidia-gpu-management.md) |
| [docs/development/resource-protection.md](docs/development/resource-protection.md) | 受管资源保护（组件/中间件实例不可误删） |
| [k8s-server/README.md](k8s-server/README.md) | 执行面设计原则、端点边界、模块协作 |
| [platform-api/README.md](platform-api/README.md) | 管理面服务、接口授权边界和启动检查 |
| [platform-auth/README.md](platform-auth/README.md) | 授权服务器、令牌签发、session-renewal grant |
| [platform-gateway/README.md](platform-gateway/README.md) | 网关：鉴权与审计、**部署顺序**、NetworkPolicy、长连接、验收清单 |
| [docs/CHEATSHEET.md](docs/CHEATSHEET.md) | fabric8 Kubernetes Java Client 速查 |
| [前端回归指南](docs/development/frontend-regression.md) | 六条业务链路、分角色验收、复测记录及待核对项 |
| [Prometheus 与 Thanos](docs/remote-write-prometheus-thanos.md) | 现行 remote_write 链路及 Sidecar 备选方案 |
| [Prometheus Relabeling 学习笔记](docs/learning/prometheus-relabeling.md) | 采集目标与指标的标签处理示例 |
| [跨版本资源处理](docs/resource-version-handling.md) | 集群能力、资源版本与 converter 选择 |
| [Tekton 流水线](docs/development/pipeline.md) | 源码预览、参数覆盖、断点重试、工作区回收和自动部署 |
| [指标、日志、链路和告警](docs/development/observability.md) | 采集与查询范围、拓扑、告警去重和通知排查 |

---

## 9. 当前状态

- 全新环境按第 4 节导入安装 SQL、构建并启动服务。部署和验收以本页及第 8 节的专题文档为准。在研设计和实施计划放在 `docs/superpowers/`。历史设计中的章节号可用 `git ls-tree -r --name-only e185e540 -- docs/superpowers/specs` 找到对应文件，再用 `git show e185e540:文件路径` 查阅。
