# 中间件重构专项

[R01-05 创建与补偿](backend-review-r01.md#r01-05-中间件创建与失败补偿)与 [R01-27 连接信息](backend-review-r01.md#r01-27-中间件连接信息)合并实施。原清单按两个方法计数。基线为本轮开始时的工作区，包含已有的组件安装和应用发布改动。

**已完成结构调整和业务修复**　八种产品共 15 种部署模式。五项风险的处理见[业务修复](#业务修复)。接口路径、请求响应字段、权限和数据库结构不变。

## 实施顺序与结果

1. 在原实现上固定创建、补偿、连接、暴露、账号、指标和删除的行为，再补充边界用例。
2. 先接入 PostgreSQL，核对主备地址、存储检查、产品注册和下发参数。
3. 将其余七种产品接入 `MiddlewareProductHandler`。产品声明专属规则，公共流程继续处理平台业务。
4. 将执行面五种操作统一到 `MiddlewareLifecycle`。七种 Operator 产品共用一套执行流程，Nacos 保留 Helm。
5. 核对账号、指标、索引、密码、应用依赖和对外访问。保留原支持范围、调用身份和异常处理顺序。
6. 使用旧版编译结果回放行为测试，核对两侧真实 Spring 装配与新旧请求结果，运行定向、随机顺序和全量回归。

## 代码入口

- **平台**　[MiddlewareController](../../platform-api/src/main/java/com/coding/platformapi/controllers/MiddlewareController.java) 的 25 个入口保持不变。[创建](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L488)先检查分配、产品、版本和资源，再准备产品依赖。插入台账后创建操作记录，随后组装含凭据的下发请求。[配置快照](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L1253)保留原字段和缺省值，不写入密码、AccessKey 或 SecretKey。
- **产品**　[产品目录](../../platform-api/src/main/java/com/coding/platformapi/middleware/MiddlewareCatalog.java)维护模式、版本和指标模板，[创建入口](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L492)按编码查找[产品处理器](../../platform-api/src/main/java/com/coding/platformapi/middleware/MiddlewareProductHandler.java)。[连接入口](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L677)在校验实例归属后分发。未匹配时仍返回原提示。[暴露服务](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareExposeService.java)负责端口、路由和监听器，鉴权提醒在组装列表时计算。
- **执行面**　[K8sMiddlewareClient](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sMiddlewareClient.java)的 18 条不同 POST 路径对应实例、Operator 安装及状态入口。[MiddlewareInstanceService](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareInstanceService.java)创建时先选择客户端，再按需检查监控能力并校验配额。调整规格时先拒绝不支持的存储变更，再选择客户端并按需检查监控能力。[实例生命周期](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareLifecycle.java)定义创建、调整规格、详情、状态和删除。[Operator 流程](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/OperatorLifecycle.java)按适配器提交资源，[Nacos 流程](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/NacosLifecycle.java)通过 Chart 安装和升级。[关联资源读取](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareInstanceDetails.java)保留按区块降级的规则。[Operator 安装和状态查询](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareOperatorInstaller.java)沿用单独的集群访问路径。
- **应用和监控**　[应用依赖创建](../../platform-api/src/main/java/com/coding/platformapi/services/AppDependencyService.java#L476)可补选默认模式并保留应用和节点标识。[依赖注入](../../platform-api/src/main/java/com/coding/platformapi/services/AppDependencyService.java#L317)继续读取结构化连接。[应用监控](../../platform-api/src/main/java/com/coding/platformapi/services/AppMonitoringService.java#L281)使用原监控客户端路径，普通详情继续按实例归属读取。
- **专属能力**　[账号管理](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareUserService.java)独立选择七个账号适配器。Redis 仍拒绝新增和删除账号，Nacos 不提供账号管理。索引仅支持 Elasticsearch，[Milvus 实例口令](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MilvusInstancePassword.java)先更新实例再回写 Secret。

## 产品与模式

| 产品处理器 | 模式 | 执行实现 | 应用默认连接 | 可暴露端点 |
|---|---|---|---|---|
| [Redis](../../platform-api/src/main/java/com/coding/platformapi/middleware/RedisProductHandler.java) | STANDALONE、SENTINEL、CLUSTER | [RedisMiddlewareAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/RedisMiddlewareAdapter.java) | 按形态选节点、主库或主分片，6379 | 仅单机 6379 |
| [MySQL](../../platform-api/src/main/java/com/coding/platformapi/middleware/MysqlProductHandler.java) | SINGLE、CLUSTER | [MysqlMiddlewareAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MysqlMiddlewareAdapter.java) | HAProxy 读写 3306 | 读写 3306、只读 3307 |
| [PostgreSQL](../../platform-api/src/main/java/com/coding/platformapi/middleware/PostgresqlProductHandler.java) | SINGLE、HA | [PostgresqlMiddlewareAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/PostgresqlMiddlewareAdapter.java) | 主库 5432 | 主库与只读库分别提供 5432 |
| [Elasticsearch](../../platform-api/src/main/java/com/coding/platformapi/middleware/ElasticsearchProductHandler.java) | CLUSTER | [ElasticsearchMiddlewareAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/ElasticsearchMiddlewareAdapter.java) | ES 9200，TLS 缺省开启 | ES 9200、可选 Kibana 5601。开启 TLS 时使用 TCP |
| [RabbitMQ](../../platform-api/src/main/java/com/coding/platformapi/middleware/RabbitmqProductHandler.java) | SINGLE、CLUSTER | [RabbitmqMiddlewareAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/RabbitmqMiddlewareAdapter.java) | AMQP 5672 | AMQP 5672、管理台 15672 |
| [Kafka](../../platform-api/src/main/java/com/coding/platformapi/middleware/KafkaProductHandler.java) | CLUSTER | [KafkaMiddlewareAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/KafkaMiddlewareAdapter.java) | Bootstrap 9092 | 不支持，客户端还需访问各 broker 的通告地址 |
| [Milvus](../../platform-api/src/main/java/com/coding/platformapi/middleware/MilvusProductHandler.java) | STANDALONE、CLUSTER | [MilvusMiddlewareAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MilvusMiddlewareAdapter.java) | gRPC 19530 | 仅 gRPC 19530，未开启鉴权时列表提示 |
| [Nacos](../../platform-api/src/main/java/com/coding/platformapi/middleware/NacosProductHandler.java) | STANDALONE、CLUSTER | [NacosLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/NacosLifecycle.java) | nacos-cs 8848 | 不支持，客户端还依赖相差 1000 的 gRPC 端口 |

## 失败与清理边界

- 平台创建 Milvus 专用桶后，存储准备失败时由产品处理器回收。拿到完整授权后、下发之前由创建流程负责回收。已进入集群调用或结果不明时保留桶，用户自带 S3 不参加回收。实例和操作记录入库均须确认，操作终态按前置状态更新。
- 核心 CR 提交失败时，撤回已提交的资源和原有规则要求清理的凭据。采集资源创建失败只撤回本次成功创建的采集资源。创建用 SSA，Operator 编辑时补开指标沿用 `createOrReplace`，Nacos 先完成 Helm 升级。
- 调整规格仍依次回写 IK、业务指标和 Kibana。集群已确认时仅核对和补写台账。无法确认同步时提示核对实例配置，勿重复下发。
- 删除保留应用引用检查。主资源清理失败时立即停止。附属资源清理未完成时，保留实例、暴露和平台桶供重试。`keepPvc` 对卷和凭据的影响由执行方式决定。详见 [R04 复核与回归](backend-review-c05dd292.md#r04-空-catch-复核)。

<a id="业务待办"></a>

## 业务修复

五项风险已完成独立修复。编号链接指向实现、测试及原复核依据。下方验证记录保留结构调整时的对照结果，本次测试见 [R01 独立风险复测](backend-review-r01.md#独立风险复测)。

| 编号 | 当前处理 |
|---|---|
| [R01-F05](backend-review-r01.md#r01-f05-集群创建成功后平台可能误删实例台账) | 明确成功后只重试记账，无法确认执行结果时保留实例和数据供核对 |
| [R01-F08](backend-review-r01.md#r01-f08-milvus-建桶后准备失败可能遗留资源) | 只在下发前回收本次新建的平台桶和凭据，不动外部存储 |
| [R01-F09](backend-review-r01.md#r01-f09-删除主资源异常后仍可能清理数据) | 主资源删除失败立即停止后续清理，已不存在的资源允许幂等重试 |
| [R01-F10](backend-review-r01.md#r01-f10-elasticsearch-仅开启-ik-时台账与集群可能不一致) | 仅开启 IK 时也更新并校验 Elasticsearch 主资源，收到明确回执后才改台账 |
| [R01-F11](backend-review-r01.md#r01-f11-redis-集群配额预检可能少算从节点) | 预检和创建共用分片与从节点规则，按主从总数计算配额 |

## 约束

遵循[中间件产品与生命周期](../standards/api.md#中间件产品与生命周期)、[两层边界](../standards/java.md#方法拆分与嵌套)和[中间件回归](../standards/testing.md#中间件回归)。结构调整阶段保留原有失败处理。后续仅针对上表风险调整补偿、回执和操作状态写入。

## 验证记录

| 阶段 | 实际结果 |
|---|---|
| 改动前 | 原有 48 个测试类共 516 例。补充用例后在原实现上通过 574 例，其中 API 245 例、k8s-server 329 例。 |
| 分批接入 | PostgreSQL 试点通过 API 245 例。八种产品接入后连同装配测试通过 247 例。执行面统一入口后通过 331 例。 |
| 旧版回放 | 保留重构前编译结果，使用原构造方式和相同业务断言重新执行。除 4 个依赖新增类型的装配测试外，50 个测试类共 608 例通过，API 252 例、k8s-server 356 例。 |
| 定向回归 | 新版 52 个测试类共 612 例通过，其中 API 254 例、k8s-server 358 例。常规与随机顺序的用例清单相同，51 个含多个用例的类均改变了执行顺序。 |
| 全量回归 | 根目录执行 `mvn -o -fae test`，7 个模块共 4,485 例通过，失败、错误、跳过均为 0。与 R01-04 的全量报告逐项对比，原 4,389 例全部保留。新增的 96 例均属于本专项，API 增加 53 例，k8s-server 增加 43 例。 |
| 接口复核 | 对照修改前源码，平台 25 个对外入口和执行面 18 条路径未变。监控仍复用实例详情路径。两侧实例服务与 API 暴露服务的 39 个公开方法签名及 LiveStatus 记录声明保持一致，API 服务构造器按内部依赖调整。 |
| 结构复核 | 按 [R01 口径](backend-review-r01.md#复核口径)用 JDK 21 语法树检查两个模块中路径或类名含 `middleware` 的 Java 文件。生产 78 个文件、757 个方法及构造器，测试 43 个文件、500 个方法及构造器。最长 60 行，控制结构最多两层。`MiddlewareService.create` 从 136 行降至 38 行，`connection` 从 88 行降至 4 行。 |

- **装配与执行**　[产品注册](../../platform-api/src/test/java/com/coding/platformapi/middleware/MiddlewareProductHandlerTest.java)和[执行面注册](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MiddlewareLifecycleTest.java)在 Spring 上下文中扫描生产包。检查编码、实现类型、重复注册和未知编码。七个 Operator 产品通过[实例公共入口](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/OperatorLifecycleTest.java)核对 13 种模式、资源顺序和失败清理。[Nacos 用例](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/NacosInstanceReadTest.java)单独验证 Chart、采集和卷的行为。
- **新旧对照**　使用隔离的旧版和新版类路径比对 105 组创建、90 组规格调整、396 组连接、396 组暴露列表，另测 12 组 Milvus 暴露更新顺序。忽略时间与随机标识的具体值，口令和密钥按是否存在及长度比较。共 999 组，其中 12 组人为缺失产品编码的连接查询均抛出 `NullPointerException`，仅 JVM 自动生成的异常细节不同。[安装脚本](../../platform-data/src/main/resources/db/install.sql#L456)要求 `code` 非空。其余 987 组的比较结果一致。
- **执行面对照**　用新旧两套类路径分别执行 19 个 Operator 场景和 12 个 Elasticsearch 场景。对本地 Kubernetes 服务按请求方法和路径保留的最后一次写入做规范化比较。31 个场景的 59 条记录一致，已记录的资源成功回调顺序一致。该比较未保留同一路径此前的请求体。
- **回归边界**　对照发现 Milvus 快照为 JSON `null` 时，提前读取鉴权提醒会改变暴露更新的写入时机。已恢复为原有的列表阶段读取，并用[更新顺序和错误优先级测试](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareExposeServiceTest.java)固定行为。保留该异常及上列五项业务风险。
- **环境**　使用模拟依赖、本地回环 Kubernetes API、单元测试和仓库内的 Helm 模板验证。未连接真实业务集群或生产数据库，未向实际中间件下发变更。新旧版本的临时对照程序仅用于本次复核，长期回归由仓库测试承担。

### 复测命令

仓库根目录执行 `mvn -o -fae test`。定向验证可用下面的 PowerShell 命令，第二次运行使用固定随机种子。

```powershell
$tests = @(
    'AppDependencySecretServiceTest', 'AppDependencyServiceTest', 'AppMonitoringServiceTest',
    'ApplicationReferenceGuardTest', 'ChartImageRenderGuardTest', 'ElasticsearchInstanceServiceTest',
    'ElasticsearchMiddlewareAdapterTest', 'ElasticsearchRestTest', 'ElasticsearchUserAdapterTest',
    'ImagesTest', 'KafkaMiddlewareAdapterTest', 'KafkaUserAdapterTest',
    'ListenerSetServiceTest', 'ManagedResourceGuardTest', 'MiddlewareAccountCrdTest',
    'MiddlewareAdapterVersionTest', 'MiddlewareExposeObjectsTest', 'MiddlewareExposeServiceTest',
    'MiddlewareInstanceServiceTest', 'MiddlewareLifecycleTest', 'MiddlewareMetricsResourcesTest',
    'MiddlewareOperatorCatalogTest', 'MiddlewareOperatorInstallerTest', 'MiddlewareProductContractTest',
    'MiddlewareProductHandlerTest', 'MiddlewareServiceTest', 'MiddlewareStatusEvaluatorTest',
    'MiddlewareTenantRbacTest', 'MiddlewareUserOwnershipTest', 'MiddlewareUserServiceTest',
    'MiddlewareUserSupportTest', 'MilvusMiddlewareAdapterTest', 'MilvusPasswordClientTest',
    'MilvusRestTest', 'MilvusUserAdapterTest', 'MysqlMiddlewareAdapterTest',
    'MysqlUserAdapterTest', 'NacosChartInstallerTest', 'NacosInstanceReadTest',
    'NodePortAllocatorTest', 'OperatorLifecycleTest', 'PlatformOverviewServiceTest',
    'PostgresqlMiddlewareAdapterTest', 'PostgresqlUserAdapterTest', 'RabbitmqMiddlewareAdapterTest',
    'RabbitmqUserAdapterTest', 'RedisMiddlewareAdapterTest', 'RedisUserAdapterTest',
    'ScopeSummaryServiceTest', 'UsersSecretTest'
) -join ','
mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" `
    '-Djunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random' `
    '-Djunit.jupiter.execution.order.random.seed=840027' test
```
