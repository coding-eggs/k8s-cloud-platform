# 中间件商店

固定目录决定可安装的中间件和版本。新增条目应同步维护 Operator 或 chart、实例适配器、表单、连接端点、采集与[受管资源保护](resource-protection.md)。通用 Chart 商店已下线，Helm 执行链仍供组件和中间件复用。

> 2026-10-23 真集群验证：redis 单节点/哨兵、mysql 单节点、kafka 三 broker、nacos 单节点已跑通，
> PostgreSQL / RabbitMQ 见文末验证记录；ES 在当天晚些的指标批次里补验（green + exporter 指标）。
> 业务指标（exporter / ServiceMonitor）见 §1.4，默认关闭、创建或编辑时按实例开启。

## 1. 可用的中间件

| 条目 | 类型 | 版本（chart） | 实例形态 | 凭据 |
|---|---|---|---|---|
| Redis | Operator（OT-Container-Kit） | 0.27.0 | 单节点 / 哨兵（数据节点 + 固定 3 哨兵）/ 集群分片 | 平台生成 → `<名称>-credentials` |
| MySQL | Operator（Percona PS） | 1.2.0 | 单节点 / 高可用集群（Group Replication） | Operator 生成 → `<名称>-secrets` |
| Kafka | Operator（Strimzi，KRaft） | 1.3.0 | 集群（brokers ≥3，NodePool 双角色） | 内网 plain 监听，用户管理走 SCRAM |
| Elasticsearch | Operator（ECK） | 3.5.0 | 集群（nodeSet，count ≥1） | ECK 生成 → `<名称>-es-elastic-user` |
| Nacos | **Chart**（不是 Operator） | 1.2.0（appVersion 3.2.4） | 单节点 / 集群（内嵌 JRaft 存储） | chart 默认不鉴权 |
| PostgreSQL | Operator（CloudNativePG） | 0.29.1（appVersion 1.30.1） | 单实例 / 主备（instances ≥3，自动 failover） | Operator 生成 → `<名称>-app` |
| RabbitMQ | Operator（官方 Cluster Operator，Bitnami 打包） | 4.4.34（appVersion 2.16.1） | 单节点 / 集群（replicas ≥3） | Operator 生成 → `<名称>-default-user` |
| Milvus | Operator（milvus-operator） | [1.3.15](../../k8s-server/src/main/resources/charts/middleware/milvus/1.3.15/README.md)（Milvus 2.6.25） | 单节点 / 集群（woodpecker WAL） | 可选鉴权；对象存储 AK/SK → `<名称>-milvus-storage` |

> Nacos 3.x 集群模式使用内嵌 JRaft 存储，**不需要外置 MySQL**。

> 📚 **每款中间件的约定、坑与「怎么加新版本」写在组件级 README 里**：
> `k8s-server/src/main/resources/charts/middleware/<code>/README.md`（跨版本）；
> 版本目录 `<code>/<version>/README.md` 只记该版本自己的来源 / digest / CRD 清单 / 版本特性。
> 改代码前先读对应那一份 —— 里面列的都是真集群踩过的坑。

## 1.0 页面构成

中间件分三个页面，**共用同一个页面码** `tenant:page:app`（收一个码三处一起变，不为拆页单开码）：

| 路由 | 菜单 | 职责 |
|---|---|---|
| `/apps` | 中间件 | 商店卡片（创建实例）+ Operator 安装（管理员） |
| `/apps/instances` | 中间件实例 | 已建实例列表：详情 / 编辑 / 连接 / 删除 |
| `/apps/:id` | 菜单不露 | 实例详情 |

- 实例列表原先挤在商店页的 tab 里，2026-10-24 独立成页：实例一多就要在商店与实例两个 tab 之间来回跳；
- 两页互跳：商店页右上角「实例列表」，实例页右上角「去商店创建」；
- 连接方式弹窗抽成 `components/middleware/MiddlewareConnectionDialog.vue`，两页共用（**打开时才拉数据**，
  列表页不为每行预取地址）。

## 1.1 创建表单

- 命名空间、StorageClass 都是**下拉**，选项由 `POST /middleware/form-options` 现算：命名空间按租户分配表收窄，
  StorageClass 走管理端读（租户 SA 没有 `storageclasses` 权限）；读失败降级为空列表，不影响其它字段；
- 资源一律「数字 + 单位」：CPU 填核数（可 0.1 步进，提交为 `0.5`），内存/存储填数字并选 `Mi`/`Gi`，
  提交时拼成 K8s quantity；不接受手写 `500m`/`1Gi` 这类字符串；
- 版本（Kafka / Elasticsearch）是**下拉**，选项来自 `MiddlewareCatalog` 里声明的受支持清单，接口层同样校验
  （绕过前端直接传别的 tag 会被拒）；清单为空的中间件（Redis/MySQL/PG/RabbitMQ/Nacos）不展示版本字段；
- 节点数按形态区分：单节点/单实例形态**锁定为 1**（只读），标签随形态变化（`主节点数` / `数据节点数` / `Broker 数` /
  `实例数`），不再一律叫「节点数」；Redis 集群形态额外给「每个主节点的副本数」（默认 1，0 = 不配备份，
  映射到 `redisFollower.replicas` = 主节点数 × 每个主节点的副本数，值记在 CR 注解
  `platform.coding/redis-replicas-per-shard`，扩主节点时按它同步副本总数）；
- Elasticsearch 表单有「安装 IK 中文分词器」开关（默认关）：开启后用 initContainer 从
  `get.infini.cloud/elasticsearch/analysis-ik/<版本>` 下载并解压到共享 emptyDir 的 `plugins/analysis-ik`。
  ⚠️ **不要用 `bin/elasticsearch-plugin install`**：它会对 config 目录 chown，而 ECK 默认
  `runAsNonRoot` + drop ALL，容器内必然 `Operation not permitted`；下载 zip 直接解压才可行。
  该 initContainer 必须带资源（配额要求），且集群 Pod 需要能访问 get.infini.cloud（离线集群要换内网源）。
- Elasticsearch 表单有「同时部署 Kibana」开关：勾选后平台额外建一个同名 Kibana CR（`elasticsearchRef` 指向该实例）；
  Kibana 的 `status.health` 非 green 时，实例状态降级并带原因，不会因为 ES 本身绿就报「运行中」。
  **这个开关在编辑里可双向改**（§1.2）：关掉 = 删同名 Kibana CR（ES 与数据不动），再打开 = 按线上 ES CR
  的版本/TLS 补建，不用重建实例。

- 创建成功后弹「连接方式」：集群内 Service 地址 + 凭据在哪个 Secret 的哪个键（口令不回传）；
  实例列表每行也保留「连接」入口。地址按 Operator 实际创建的 Service 命名（如 Redis 哨兵
  `<名称>-master/-replica/-sentinel`、集群 `<名称>-leader/-follower`、PG `<名称>-rw/-ro`、
  RabbitMQ `<名称>`、ES `<名称>-es-http`、Kafka `<名称>-kafka-bootstrap`）。

## 1.2 实例详情 / 编辑

- 列表点名称或「详情」进 `apps/:id`：概览（台账 + 规格 + 连接方式）、资源对象、YAML（CR 原文）、操作记录；
- 「资源对象」与状态判定用同一套 selector（Pod 用 `statusSelector`、PVC 用 `pvcSelector`），
  不会出现"列表 READY、详情没对象"；
- 「资源对象」除 CR / Pod / PVC / Service 外，还给出：
  - **附属 CR**（Redis 哨兵的 `RedisSentinel`、Kafka 的 `Kafka`、ES 勾选的 `Kibana`）；
  - **工作负载**（Operator/Helm 为该实例建的 StatefulSet / Deployment，含副本与镜像）——
    归属判据是「名字是实例名或以 `<实例名>-` 开头」/「ownerReferences 指向实例 CR」/
    「带 `app.kubernetes.io/instance` 或 `platform.coding/middleware-instance` 标签」，任一成立；
  - **凭据 Secret**（只给名字、类型与键名，不回传值）；
  - **状态条件**（主 CR 的 `status.conditions`，DEGRADED 时先看这里）；
  - **事件**（CR 与其派生对象上的最近 50 条，Pod 起不来/卷绑不上时是第一现场）。
  每一块独立读，租户 SA 缺某项权限（典型是 `events`）时只在该块上方提示，其余照常展示；
- **详情页的状态是现场读的**：台账里的 `status` 只在创建时写过 `CREATING`，之后没人回写，
  详情接口会先按列表同样的口径刷新一次，否则实例已经跑起来还显示「创建中」；
- **概览有监控曲线**：CPU / 内存 / 网络 / 磁盘四张图（`POST /middleware/instance/metrics`，一次请求返回全部），
  口径是「该实例 selector 命中的全部 Pod 聚合」——Pod 名单先由 k8s-server 按与状态判定相同的 selector 读出，
  再拼成 pod 名正则查 Thanos。**这几项不需要 ServiceMonitor**：来自 kubelet/cAdvisor，集群本就在采；
  中间件自己的业务指标见 §1.4；
  > 已知环境事实：本集群 Thanos 里没有 `container_network_*`（cAdvisor 网络指标未采），网络图会恒空，
  > 与工作负载详情的网络图同一现象；
- 资源对象里的名称都可点击跳到对应资源页（工作负载 / Pod / PVC / Service / Secret）；跳转前会把
  全局资源上下文（租户/集群/命名空间）对齐到实例所在位置，否则目标页查的是别处；
- 编辑做**副本数 + CPU/内存 + 显示名**，外加三个开关：IK（单向补装）、业务指标（单向开启）、
  **Kibana（唯一双向）**——ES 实例可以在编辑里关掉 Kibana（删除附属 CR）或再打开（按线上 ES 版本补建），
  提交时会先弹一次确认；形态与存储仍不可在线改（后端 scale 语义如此）；
  Nacos 走 chart，只允许改显示名；列表行与详情页右上角都有「编辑」入口；
- **ES 详情页多一个「索引」页签**（2026-10-29）：索引列表（名称/健康/状态/主副本/文档数/存储/创建时间，
  默认隐藏 `.` 开头的系统索引）+ 点索引名看 mapping / settings / aliases（别名里的 filter 也在）。
  **只读**；数据由 k8s-server 直接问 ES（`_cat/indices`、`GET /<索引>`），索引不是 K8s 对象，集群里列不出来。
  连接逻辑与用户管理共用一份（`ElasticsearchRest`），见 `charts/middleware/elasticsearch/README.md` §8；
- 实例列表（`/apps/instances`）：列 = 类型 / 名称 / 命名空间 / 形态 / 版本 / 状态 / 创建人 / 创建时间；
  可按类型筛选（`instance/list` 的 `code` 参数），只拉这一类实例的实时状态；创建人取台账 `created_by`
  （创建时写入的操作者，租户与平台账号同一字段）。
- **「版本」列有两个来源**：表单里选了版本的（ES / Kafka / Milvus）取台账（创建时写入、不会被覆盖）；
  版本由 Operator/chart 固定的（Redis / MySQL / PG / RabbitMQ / Nacos）台账里没有，按状态接口
  现读的**首个 Pod 主容器镜像 tag** 补上（`MiddlewareAdapter#deployedVersion`，`v2.4.3` → `2.4.3`）。
  两处都拿不到时显示「—」（Pod 还没起来就是这样，起来后的下一次刷新会补上）。

## 1.3 Operator 状态

- `middleware/catalog` 里的 Operator 状态按集群缓存 **30s（Redis）**：每个 Operator 都要查
  helm release + CRD + 工作负载，不缓存时进一次页面要查 6 遍（实测 1.9s → 0.01s）；
- 「已安装版本」取工作负载的 `helm.sh/chart` 标签，与目录里钉死的版本比较：
  一致 → 按钮显示「重装」，不一致 → 「升级」；不再对所有已安装的 Operator 都显示「升级」。

## 1.4 业务指标（每款中间件自己的指标）

- **开关**：创建表单有「采集业务指标」，**默认关**；打开后才装/开指标源并建 Service + ServiceMonitor。
  资源用量（CPU/内存/网络/磁盘）不受影响。开关值记在 `spec_json.metricsEnabled`，详情页据此展示业务指标区；
- **已建实例可在「编辑」里单向开启**（幂等，不支持关闭）：PG/RabbitMQ 只补采集资源**不重启**；
  Redis/Kafka/ES/MySQL 会给 CR 补 exporter（Pod 滚动重启）；Nacos 重新 `helm upgrade`（Pod 重启）。
  已开启的实例再提交不会重复改 CR；
- 机制：适配器给出 `MetricsSpec`（端口 / 路径 / scheme / Pod 选择器），平台建
  **`<名字>-platform-metrics` 的 Service + ServiceMonitor**（`targetPort` 用数字，不依赖 Operator 的容器端口名）；
  删除实例时一并删。集群没有 ServiceMonitor CRD 时自动跳过，**best-effort**，失败不阻断建实例；
- 命名坑：不能叫 `<名字>-metrics` —— Redis Operator 自己就给 exporter 建了同名 Service，会把平台的 label 覆盖掉；
- 查询：`MiddlewareCatalog` 按 code 声明 `MetricDef(key/label/unit/promql/kind)`，PromQL 里三个 `%s` 是
  cluster / namespace / pod 名正则；与资源用量图同一次请求返回（`business` 字段）；
- **展示形态按指标语义分**（`kind`）：
  - `STAT` 当前值卡片——连接数、节点数、分片数、文档数、存储大小、内存、运行时长等，
    这些画成 30 分钟折线只会是一条平线；
  - `STATE` 状态标签——存活、集群 green、持久化状态、活跃 Controller、组复制流控、资源告警，
    带好/坏两套文案（如「正常 / 无 Controller」）；
  - `CHART` 时序图——只有速率/比率才画：QPS、命令/秒、命中率、慢查询、复制延迟趋势等。

| 中间件 | 指标源 | 端口 | 指标 |
|---|---|---|---|
| PostgreSQL | instance manager 内置 | 9187 | 存活、连接/等待、事务提交与回滚、死锁、**缓存命中率**、最长事务、复制延迟、数据库大小（10 项） |
| RabbitMQ | `rabbitmq_prometheus` 插件（默认开，**免鉴权**） | 15692 | 就绪/未确认消息、连接/信道、队列/消费者、发布/投递/**重投**、**资源告警**（10 项） |
| Redis | `redisExporter` 边车（口令从 `<名字>-credentials` 注入） | 9121 | 存活、连接数、内存使用、**命中率**、命令/秒、键数量、过期/驱逐、阻塞客户端、持久化状态（10 项） |
| Kafka | `strimziMetricsReporter`（1.3 新增，无需 ConfigMap） | 9404 | 消息/字节出入、未充分复制/离线分区、Controller、分区/主题数、日志量、Broker 堆（10 项） |
| Elasticsearch | `elasticsearch-exporter` 边车（args 传 URI/TLS，`runAsUser: 65534`） | 9114 | 集群状态/节点/分片/未分配/待处理任务、堆、查询与索引速率、文档数、存储（10 项） |
| MySQL | `mysqld_exporter` 边车（`monitor` 用户） | 9104 | 存活、连接数/**连接使用率**、QPS、活跃线程、慢查询、**缓冲池命中率**、行锁等待、连接中断、组复制流控（10 项） |
| Nacos | chart 原生 `nacos.extraEnv` 开 actuator | 8848（`/nacos/actuator/prometheus`） | 堆/非堆、线程、类、GC、HTTP 请求与**平均响应时间**、CPU、负载、运行时长（10 项） |

## 1.5 列表范围与对外访问

实例列表可跨同一租户已分配的集群和命名空间。详情、改密、删除和对外访问均按实例实际位置重新校验。切换集群或租户后不要复用旧实例的连接信息。

「对外访问」按端点配置，保存后直接应用。网关方式与应用共用端口池，按实例与端点登记占用，重算命名空间的 ListenerSet，再下发路由。ListenerSet 下发失败时释放本次新分配的端口。退出网关方式时先移除路由，重算成功后才释放旧端口。NodePort 由平台分配并持久化，需避开应用已用端口。

| 实例 | 端点与限制 |
|---|---|
| MySQL、PostgreSQL | 区分读写和只读端点，核对实际 Service 与后端端口。 |
| Redis | 单机可用。哨兵和分片模式会向客户端返回内部节点地址，单入口不能完成访问。 |
| Elasticsearch、Kibana | 以实际启用的端点为准。后端已启用 TLS 时走 TCP 透传。 |
| RabbitMQ、Milvus | 分清 AMQP 与管理页面。Milvus 使用 gRPC 业务端点。 |
| Kafka、Nacos | Kafka 依赖各 broker 通告地址，Nacos 客户端还需配对的 gRPC 端口，不能按普通单端点转发。 |

验收时检查实际可达地址、鉴权、改端口和取消暴露后的路由与分配记录。受管路由和 Service 通过实例详情维护。端点目录和限制以 [MiddlewareExposeService](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareExposeService.java) 的返回为准。

**调度限制**　租户自选中间件节点和添加容忍的设计已搁置。启用前先确定租户可见节点范围和控制面隔离规则，再分别验证各 Operator、依赖组件、反亲和与已有本地卷的约束。

## 2. 执行链

```
前端（中间件页）
  → platform-api：权限 + 形态校验 + Operator 就绪 + 租户归属 + 实例台账 + 操作记录
  → k8s-server：
      Operator 类：配额预检 + 写凭据（按需）+ 建 CR（MySQL/Kafka/ES 由各自 Operator 接管）
      Nacos：helm upgrade --install（release = 实例名）
  → 列表页按 (类型, 命名空间) 批量读实时状态（Pod 就绪；Nacos 以 helm release 是否存在判断实例是否存在）
```

- Operator 安装：helm `platform-middleware-<code>` → 命名空间 `platform-middleware-system`，chart 随 k8s-server 镜像内置；
- 判定：必需 CRD 齐全 + 本 release 清单里的 Deployment/StatefulSet 就绪（不同 chart 的标签各不相同，故按 `helm get manifest` 解析）；安装前做 **CRD 归属预检**（他人 release / 非 Helm 管理一律拒）。

## 3. 部署

1. 全新安装使用 [install.sql](../../platform-data/src/main/resources/db/install.sql)。已有环境升级时，先对照目标版本核查中间件表、表单选项、详情、事件、指标、用户管理和 ES 索引接口的权限及角色绑定，再启动服务并检查权限自检结果。
2. 核对租户 RBAC 模板覆盖目标中间件的 CR、KafkaUser、只读事件和 ServiceMonitor。修改模板后在「租户 RBAC 模板」执行「重下发全部模板」，并用普通租户验证旧命名空间可读事件、可创建实例和采集资源。
3. 更新带内置 chart 的 k8s-server、platform-api 和前端。确认 Operator 的 CRD 已注册、控制器就绪且能监听目标命名空间，再部署测试实例。
4. 启用业务指标后先检查 exporter、Service 端口和 ServiceMonitor 选择器，再从 Prometheus 确认目标健康。用实例名、命名空间和集群标签核对曲线，不能仅凭面板有数据判定归属正确。

### 3.1 镜像和监听范围

- Operator 安装时平台会下发"监听全部命名空间"的 values（Percona `watchAllNamespaces`、Strimzi
  `watchAnyNamespace`）—— 这是 CR 能被 reconcile 的前提，手工安装时别漏；
- 集群需要能拉取的镜像：

| 中间件 | 镜像来源 |
|---|---|
| Redis | `quay.io/opstree/redis-operator`、`quay.io/opstree/redis`（数据）、`quay.io/opstree/redis-sentinel`（哨兵） |
| MySQL | `percona/percona-server-mysql-operator`、`percona/percona-server:8.4`、`percona/percona-xtradb-cluster-operator:1.14.1-haproxy` |
| Kafka | `quay.io/strimzi/operator`、`quay.io/strimzi/kafka` |
| Elasticsearch | `docker.elastic.co/eck/eck-operator`、`docker.elastic.co/elasticsearch/elasticsearch` |
| Nacos | `nacos/nacos-server:v3.2.4` |
| PostgreSQL | `ghcr.io/cloudnative-pg/cloudnative-pg`（Operator）、`ghcr.io/cloudnative-pg/postgresql`（实例） |
| RabbitMQ | `docker.io/bitnami/rabbitmq-cluster-operator`、`docker.io/bitnami/rabbitmq` |

> ⚠️ Percona 没有 `percona/percona-haproxy` 这个仓库；HAProxy 入口镜像在 PXC operator 的 `-haproxy` tag 里。
> 哨兵必须用 `redis-sentinel` 镜像，用 `redis` 镜像会以 standalone 起来、30s 后被探针判死循环重启。

### 3.2 实例与用户验收

在隔离实例中使用临时账号验证创建、权限、改密和删除。改密后新连接应接受新口令、拒绝旧口令。等待 Operator 再次协调后复查，避免把短暂成功当成持久生效。验收记录只保留结果，不复制口令和 Secret 内容。支持范围见 [MiddlewareUserRules](../../platform-common/src/main/java/com/coding/common/models/middleware/MiddlewareUserRules.java)。

| 实例 | 关键检查 |
|---|---|
| MySQL | 用只读账号查询并验证写入被拒。内置账号改密后核对连接与 Secret 同步。 |
| PostgreSQL | 核对登录角色、只读授权及口令 Secret。修改应用账号后再检查 CloudNativePG 是否回写。 |
| Redis | 仅验证 `default` 改密。确认新连接能执行 `PING`，重协调后仍有效。 |
| RabbitMQ | 核对测试账号在目标 vhost 的读、写和配置权限，删除后无法再登录。 |
| Elasticsearch | 核对页面用户名和集群用户的映射、CA 信任及改密后访问结果。 |
| Milvus | 开启鉴权后检查用户列表和 root 改密。另用样本向量验证写入、检索及 9091 指标。测试实例删除前核对保留选项，删除后分别回查 PVC 和平台桶。 |
| Kafka | 核对 9093 SCRAM 监听、KafkaUser 归属和生成的凭据，确认已有 9092 plain 客户端仍能工作。旧实例缺少监听时先核对实际配置。 |
| Nacos | 当前未开放用户管理。若启用，先按目标镜像验证首次管理员初始化、登录及角色授权。 |

### 3.3 Milvus 数据留存

区分平台分配的桶与外部 S3。删除前记录桶、授权、数据卷和 etcd 卷的归属。选择保留数据时，检查保留卷和平台桶能否被后续实例接管。选择清理时，实例删除成功后仍需回查平台桶和凭据，处理遗留的清理失败。外部存储由其所有者单独管理。版本与 CRD 细节见 [Milvus 组件说明](../../k8s-server/src/main/resources/charts/middleware/milvus/README.md)。

## 4. 常见失败

| 现象 | 原因 |
|---|---|
| 卡片「未装 Operator」 | 还没装或安装失败（Operator tab 看说明） |
| 安装 Operator 报 CRD 被占用 | 集群里已有别人装的同名 CRD；先清理或改用平台安装 |
| 创建实例 403 | 租户 RBAC 模板没重下发（批①-1 部署第 2 步） |
| 「命名空间配额不足」 | ResourceQuota 的 requests/limits 不够；提示里给了差额 |
| MySQL HAProxy Pod 起不来 | 配额要求每个容器都写 requests/limits，而 Operator 追加的 `haproxy-init` / `mysql-monit` 侧车没有资源字段 —— **配了 `limits.*` 配额的命名空间还需要一个 LimitRange** 给未声明资源的容器兜底（真集群验证实锤） |
| MySQL 一直 Degraded | 组复制成员数不足或 PVC 不可调度；看 CR 的 `status` 与 Pod 事件 |
| Kafka 起不来 | 检查 NodePool 是否有 `strimzi.io/node-pools: enabled` 注解（平台已自动加） |
| Kafka 新增账号时等待中断或超时 | 刷新用户列表。若尚未登记，在原实例用同一用户名重试「新增用户」。平台会核对未完成的操作，已下发的用户只补登记实际口令。已登记的账号不会重复返回口令。 |
| Kafka 改口令时等待中断或超时 | 在原账号重试「改口令」。旧用户删除期间仍保留改密入口。已重建的用户只同步凭据，不再次删除。恢复前平台保存的旧口令可能已经失效。 |
| Kafka 提示账号归属或操作记录不匹配 | 停止重试，核对原实例、KafkaUser、同名 Secret 和平台登记的归属。不要通过修改标注接管账号。无操作记录的历史遗留资源需人工核实，详见 [R20-02](backend-review-c05dd292.md#r20-02-未完成操作恢复与凭据一致性)。 |
| ES 拒绝创建 | `version` 不在 ECK 支持范围；换一个受支持的版本 |
| Nacos 一直 Pending | 存储未配（`persistence.enabled=false` 时用 emptyDir）或镜像拉不到 |
| Nacos 第二个实例安装失败 | chart 的 Service/ConfigMap 名固定为 `nacos-cs`，同一命名空间只允许一个实例 |
| 实例一直「创建中」 | 先看 CR 的 `status.conditions`；Operator 拒绝规格（版本不支持等）时不会建 Pod |
| ES 降级，消息是「…健康状况为 red：N 个主分片未分配：<索引>（<原因>）」 | 那个索引有一部分数据不可读（red 只由**主分片**未分配引起）。点名的若是 `.kibana_*` 之类的系统索引、业务索引全绿，删掉这些孤儿索引即可回 green；`NO_VALID_SHARD_COPY` = 三台节点都没有有效副本，ES 不会自愈，只能删索引或从快照恢复 |
| 租户创建 Milvus 报 403 | 内置 RBAC 模板缺 `milvus.io`，或重放了 `V2026_10_25_8` 但没「重下发全部模板」 |

## 5. 已知限制

- 中间件版本清单未做成可选列表（Kafka/ES 有下拉清单，MySQL/Redis 镜像固定）；
- 存储与形态不能在线修改（PVC 扩容依赖各 Operator，后端显式拒绝）。

## 6. 真集群验证记录（2026-10-23，coding-cluster）

| 条目 | 形态 | 结果 |
|---|---|---|
| Redis | 单节点 / 哨兵 2→3 数据节点 | ✅ 创建 / 状态 / 扩容 / 删除（PVC 一并清） |
| MySQL | 单节点（含 HAProxy） | ✅（需命名空间有 LimitRange，见 §4） |
| Kafka | 3 broker + Entity Operator | ✅ |
| Nacos | 单节点（内嵌存储） | ✅（`storageClassName: null` 才绑定默认 SC） |
| PostgreSQL | 单实例 / 主备 3 实例 | ✅（状态按 `cnpg.io/podRole=instance` 过滤，initdb Job 不算） |
| RabbitMQ | 单节点 / 集群 3 节点 | ✅（Pod/PVC 标签是 `app.kubernetes.io/name=<集群名>`） |
| Elasticsearch | 集群（1 节点 + Kibana） | ✅（2026-10-23 指标批次实测：集群 green、exporter sidecar 的 ServiceMonitor `up=1`、8 条 PromQL 全部有数据；TLS/凭据见 §1.4） |
