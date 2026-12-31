# R11 业务异常消息复核

[返回后端复审总表](backend-review-c05dd292.md#r11-至-r17-生产代码复审) · [安全要求](../standards/security.md#手册安全要求摘要) · [异常处理约定](../standards/java.md#其他编码约定)

**状态**　已整改 36 处技术异常消息，保留 9 处能明确来源的业务提示。两项独立风险均通过回归用例复现并修复。对外业务码、HTTP 状态规则、权限判断、事务范围和重试策略沿用原约定。内部建桶响应增加[本次是否新建的回执](#单独讨论的业务风险)。

## 统计口径

以 `1d6374e6` 为基线。用 JDK 21 解析七个模块的 1,474 个生产 Java 文件，统计 `new CloudPlatformException(...)` 第二个实参中直接或嵌套调用无参 `getMessage()` 的位置，包含跨行调用。共有 35 个文件、45 处构造调用。38 处为字符串拼接，其中 3 处是业务上下文包装。另有 6 处直接传入校验异常消息，1 处调用 MySQL 口令替换函数。

| 消息来源 | platform-api | k8s-server | 合计 | 处理结果 |
|---|---:|---:|---:|---|
| [文件与证书](#文件与证书) | 1 | 6 | 7 | 说明失败步骤，省略路径和底层原因 |
| [远程请求](#远程请求) | 10 | 5 | 15 | 区分连接、查询、上传和回执异常 |
| [响应解析](#响应解析) | 2 | 3 | 5 | 隐去响应片段，保留操作名称 |
| [已发生写入的操作](#已发生写入的操作) | 2 | 4 | 6 | 说明已完成、失败和待确认的步骤 |
| [命令与数据库](#命令与数据库) | 1 | 2 | 3 | 隔离命令输出和数据库异常 |
| [业务校验与上下文](#业务校验与上下文) | 4 | 5 | 9 | 保留已确认的校验原因及定位信息 |
| 合计 | 20 | 25 | 45 | 其余五个模块无此模式 |

统计单位为构造位置。同一条调用链可能经过多处包装，命中数不能用作泄露次数。下文另列间接赋值、上游错误体和持久化路径，均不加进 45 处。原 [02](backend-review-c05dd292.md#0102-请求异常与响应安全) 已处理请求体读取失败，这里的业务异常沿用各自的响应契约。

## 消息会到哪里

- **接口响应**　[业务异常](../../platform-common/src/main/java/com/coding/common/exception/CloudPlatformException.java#L36)将提示同时存为异常消息和 `msg`。[执行面异常处理器](../../k8s-server/src/main/java/com/coding/k8sserver/configs/GlobalExceptionHandler.java#L42)按业务码返回提示，[API 转发执行面错误](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sServerGateway.java#L261)并经 [API 异常处理器](../../platform-api/src/main/java/com/coding/platformapi/configs/GlobalExceptionHandler.java#L38)写回调用方。两侧业务异常日志仅记类型和业务码。参数校验日志不打印被拒绝的值。
- **安装与操作记录**　[执行面安装](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L132)生成单项和批次结果，API 写入[摘要及执行明细](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L734)。[异步任务抛错](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L808)时先区分业务提示和步骤失败，再按原长度限制保存，供[操作轮询](../../platform-api/src/main/java/com/coding/platformapi/controllers/ClusterController.java#L283)读取。[中间件操作](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L1010)与 [Harbor 同步记录](../../platform-api/src/main/java/com/coding/platformapi/services/HarborRegistryService.java#L476)同样隔离技术异常，保留状态、失败步骤和已知结果。
- **发布预检**　[依赖解析](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleasePipeline.java#L418)保留依赖标识和已知业务原因，[回滚校验](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L497)保留发布版本及原业务码。[渲染失败](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L201)进入问题列表前先判断来源，[依赖初始化](../../platform-api/src/main/java/com/coding/platformapi/services/AppDependencyService.java#L859)的提交失败与执行失败分别记录。保留原任务认领、失败状态、脚本回收条件及独立的 Job 日志尾部。
- **审计**　[创建中间件账号](../../platform-api/src/main/java/com/coding/platformapi/controllers/MiddlewareController.java#L299)的[动作码](../../platform-common/src/main/java/com/coding/common/audit/AuditAction.java#L159)不含 `password`。[审计切面](../../platform-common/src/main/java/com/coding/common/audit/AuditAspect.java#L146)已将创建账号显式纳入敏感动作，与改密一样记录固定失败提示。其余业务异常沿用 512 字符限制。

## 逐项清单

下表对照基线行为和整改结果，源码链接指向整改后的对应位置。技术故障通过 [FailureDiagnostics](../../platform-common/src/main/java/com/coding/common/exception/FailureDiagnostics.java) 记录异常类型和定位用的栈帧，省略原始消息、原因链及附带异常。

### 已发生写入的操作

| 位置 | 基线行为 | 整改结果 |
|---|---|---|
| [ObjectStorageService:215](../../platform-api/src/main/java/com/coding/platformapi/services/ObjectStorageService.java#L215) | 建桶后设置容量上限失败，补偿删桶抛错后仍提示“已回滚本次建桶”。失败分支未执行后续台账插入 | 仅清理有明确新建回执且复核通过的桶。未确认清理时提示核对桶和配额状态，保留失败码，不写入成功台账 |
| [InstallSecrets:48](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/InstallSecrets.java#L48)、[OtelLifecycle:121](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/OtelLifecycle.java#L121) | 凭据已写入，后续工作负载或 Collector 滚动更新抛错。[逐个更新消费方](../../k8s-server/src/main/java/com/coding/k8sserver/components/SecretConsumers.java#L105)可能只完成一部分 | 说明 Secret 已更新、滚动更新未完成，请核对消费方。省略底层异常，不断言所有 Pod 都使用旧值 |
| [MiddlewareUserService:77](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareUserService.java#L77)、[MiddlewareUserService:111](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareUserService.java#L111) | 创建账号或修改口令已执行，随后同步 Secret 失败 | 保留“账号已创建”或“口令已生效”，提示核对凭据同步状态。省略原异常，不重复创建、不回滚已完成的账号操作 |
| [ClusterService:144](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterService.java#L144) | 已插入集群记录，开通失败时先写 `ERROR`。已知业务异常原样抛出，其余异常拼入提示 | 保留 `ERROR` 状态和已知业务异常。其他故障提示集群已登记、开通失败，核对状态后重新开通 |

### 命令与数据库

| 位置 | 基线行为 | 整改结果 |
|---|---|---|
| [PodExec:52](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/PodExec.java#L52)、[MysqlUserAdapter:183](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MysqlUserAdapter.java#L183) | Pod 执行异常拼入技术消息。[退出码异常](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/PodExec.java#L44)还会拼入标准错误。[MySQL 执行入口](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MysqlUserAdapter.java#L175)只替换连接用的 root 口令，[建用户](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MysqlUserAdapter.java#L120)和[改密](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MysqlUserAdapter.java#L129)的 SQL 还可能包含另一个口令 | 只返回操作、失败阶段和可确认的退出码。移除单一口令替换，不转发标准错误、SQL 和驱动原文 |
| [MysqlIngressNamespaceLock:63](../../platform-api/src/main/java/com/coding/platformapi/services/MysqlIngressNamespaceLock.java#L63) | 获取连接、获取锁、释放锁或关闭连接的 SQL 异常都报“获取网关端口同步锁失败”，并拼入驱动消息 | 区分获取、释放和关闭连接失败，保留锁竞争提示及回调抛出的原始业务异常 |

### 文件与证书

| 位置 | 基线行为 | 整改结果 |
|---|---|---|
| [HarborInstallHandler:297](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java#L297) | 读取 Harbor 平台证书或私钥文件失败时直接拼入配置路径和异常消息 | 保留证书与私钥的区别，提示管理员检查文件配置和可读权限，省略实际路径 |
| [ChartFetcher:61](../../k8s-server/src/main/java/com/coding/k8sserver/chart/ChartFetcher.java#L61)、[ChartFetcher:99](../../k8s-server/src/main/java/com/coding/k8sserver/chart/ChartFetcher.java#L99)、[ChartFetcher:114](../../k8s-server/src/main/java/com/coding/k8sserver/chart/ChartFetcher.java#L114) | Chart 临时目录创建、包读取或摘要计算失败，异常可能包含文件系统路径 | 分别指明三个阶段，保留现有包大小等业务校验 |
| [ChartInstallService:148](../../k8s-server/src/main/java/com/coding/k8sserver/chart/ChartInstallService.java#L148)、[NacosChartInstaller:201](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/NacosChartInstaller.java#L201)、[ChartImageCatalogService:111](../../k8s-server/src/main/java/com/coding/k8sserver/components/ChartImageCatalogService.java#L111) | 通用 Chart 和 Nacos 的临时 values 写入失败，或内置 Chart 遍历失败 | 按操作提示，不附带路径和内容。保留单份清单失败时的既有跳过行为 |

### 远程请求

| 位置 | 基线行为 | 整改结果 |
|---|---|---|
| [K8sServerGateway:188](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sServerGateway.java#L188)、[K8sServerGateway:212](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sServerGateway.java#L212)、[K8sServerGateway:323](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sServerGateway.java#L323) | 执行面普通请求、上传、流式请求失败时拼入传输异常，可能带出内部地址 | 区分三种操作。保留已解析的业务码、401、Secret 和 Istio 专用处理及中间件“执行结果未确认”。流已开始写出时不追加 JSON |
| [K8sProvisioningService:91](../../k8s-server/src/main/java/com/coding/k8sserver/services/K8sProvisioningService.java#L91)、[CsiNfsInstallHandler:66](../../platform-api/src/main/java/com/coding/platformapi/components/install/CsiNfsInstallHandler.java#L66) | 纳管探测时解析 kubeconfig 或访问集群失败，NFS 安装前读取存储类失败 | 连接探测保留 10017，提示检查集群连接和凭据配置。存储类读取失败仍阻止安装，保留目标存储类的业务说明 |
| [EsLogClient:76](../../platform-api/src/main/java/com/coding/platformapi/logs/EsLogClient.java#L76)、[PromDiscoveryClient:167](../../platform-api/src/main/java/com/coding/platformapi/metrics/PromDiscoveryClient.java#L167)、[ThanosQueryClient:158](../../platform-api/src/main/java/com/coding/platformapi/metrics/ThanosQueryClient.java#L158)、[TempoTraceClient:314](../../platform-api/src/main/java/com/coding/platformapi/trace/TempoTraceClient.java#L314) | 日志查询直接拼入 `spring.elasticsearch.uris`。Prometheus、Thanos、Tempo 查询拼入客户端异常 | 说明数据源与查询阶段，保留可信的状态码和已有“未找到”分支，省略地址、查询参数和响应原文 |
| [ElasticsearchRest:215](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/ElasticsearchRest.java#L215)、[MilvusPasswordClient:82](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MilvusPasswordClient.java#L82)、[MilvusRest:68](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MilvusRest.java#L68)、[RabbitmqUserAdapter:248](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/RabbitmqUserAdapter.java#L248) | Elasticsearch、Milvus、RabbitMQ 的调用失败消息含服务地址和异常原文 | 区分中间件、操作与失败阶段，保留原中断处理。写入请求无回执时不提示操作一定未执行 |
| [RegistryHttpClient:107](../../platform-api/src/main/java/com/coding/platformapi/registry/RegistryHttpClient.java#L107)、[RegistryHttpClient:131](../../platform-api/src/main/java/com/coding/platformapi/registry/RegistryHttpClient.java#L131) | 镜像仓库访问和登录请求失败时拼入底层原因 | 保留 10036 和地址格式错误的专用提示。网络失败不推断为密码错误 |

### 响应解析

| 位置 | 基线行为 | 整改结果 |
|---|---|---|
| [ElasticsearchUserAdapter:86](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/ElasticsearchUserAdapter.java#L86)、[MilvusUserAdapter:179](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MilvusUserAdapter.java#L179)、[RabbitmqUserAdapter:177](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/RabbitmqUserAdapter.java#L177) | Elasticsearch、Milvus、RabbitMQ 列表解析或处理失败，解析器消息可能携带响应片段 | 说明哪类列表读取失败，保留原有过滤、失败和空列表语义 |
| [HarborAdminClient:290](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborAdminClient.java#L290)、[HarborAdminClient:310](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborAdminClient.java#L310) | 查询 Harbor 机器人或项目时，通用捕获分支把请求和解析失败都报成解析失败，并附上原文 | 只有 Jackson 解析失败才提示格式问题。其他情况提示查询失败，保留项目 404 分支。[创建机器人时省略响应原文的实现](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborAdminClient.java#L218)采用同样的区分方式 |

### 业务校验与上下文

保留 5 处 GPU 和设备类校验、1 处 Istio 名称校验以及 3 处应用发布上下文。前 5 处只接受平台生成的 [BusinessValidationException](../../platform-common/src/main/java/com/coding/common/exception/BusinessValidationException.java) 提示。该异常继承 `IllegalArgumentException`，普通解析、客户端参数错误则使用同一业务码和步骤提示。

| 位置 | 保留的业务内容和限制 |
|---|---|
| [AppApplyService:112](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppApplyService.java#L112)、[WorkloadController:111](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/namespace/WorkloadController.java#L111)、[WorkloadController:126](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/namespace/WorkloadController.java#L126) | [GPU 发布配额](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppGpuRelease.java#L32)、[工作负载规格与资源请求](../../k8s-server/src/main/java/com/coding/k8sserver/services/WorkloadGpuService.java#L199)的具体限制和业务码 1005。普通参数异常保留 1005 并改用当前检查步骤的提示 |
| [NodeController:136](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/NodeController.java#L136)、[NodeController:157](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/NodeController.java#L157) | [设备类清理](../../k8s-core/src/main/java/com/coding/k8score/operations/core/GpuDeviceClassCleanup.java#L61)的依赖、身份和版本变化提示。检查与删除仍分开，保留冲突处理 |
| [IstioInstallHandler:158](../../platform-api/src/main/java/com/coding/platformapi/components/install/IstioInstallHandler.java#L158) | [应用网关 HTTPS 设置](../../platform-common/src/main/java/com/coding/common/models/app/AppGatewayHttps.java#L38)对具体域名和 Secret 名称给出的固定校验文案，不返回证书内容 |
| [AppControlPlaneGuard:37](../../platform-api/src/main/java/com/coding/platformapi/services/AppControlPlaneGuard.java#L37)、[AppDependencyService:212](../../platform-api/src/main/java/com/coding/platformapi/services/AppDependencyService.java#L212)、[AppReleaseService:502](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L502) | 保留服务名、依赖标识、回滚版本及原业务码。仅包装[调度限制](../../platform-common/src/main/java/com/coding/common/security/ControlPlaneScheduling.java#L31)、[依赖连接](../../platform-api/src/main/java/com/coding/platformapi/services/AppDependencyService.java#L277)及[卷和端口校验](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleasePipeline.java#L408)抛出的业务异常 |

## 关联路径

这些分支单独核对，不计入上表的 45 处。

- **改密后的凭据核对**　[用户改密](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareUserService.java#L96)成功后，[读取账号 Secret](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/UsersSecret.java#L100)与后续更新一起处理。任一步骤失败均提示口令已生效、凭据同步状态待确认。内置账号按原逻辑不新增平台账号条目。
- **上游拒绝和错误体**　[Elasticsearch](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/ElasticsearchRest.java#L176)、[Milvus 改密](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MilvusPasswordClient.java#L90)、[Milvus 请求](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MilvusRest.java#L76)、[RabbitMQ](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/RabbitmqUserAdapter.java#L242)、[Tempo](../../platform-api/src/main/java/com/coding/platformapi/trace/TempoTraceClient.java#L309)、[Prometheus](../../platform-api/src/main/java/com/coding/platformapi/metrics/PromDiscoveryClient.java#L52) 和 [Thanos](../../platform-api/src/main/java/com/coding/platformapi/metrics/ThanosQueryClient.java#L173) 仅保留可确认的操作、状态、产品错误码或查询位置，省略地址、响应片段及查询表达式。
- **执行面和存储**　[Kubernetes 拒绝](../../k8s-core/src/main/java/com/coding/k8score/util/KubernetesRejection.java#L23)仅用原始消息判断拒绝类型。明确的 RBAC 拒绝仍返回专用业务码，保留配额、准入策略和端口冲突等不同原因。[S3 错误转换](../../k8s-server/src/main/java/com/coding/k8sserver/services/SeaweedS3Service.java#L514)只映射已知错误码，例如桶非空、对象不存在或访问被拒。
- **命令和同步结果**　[拉取 Chart](../../k8s-server/src/main/java/com/coding/k8sserver/chart/ChartFetcher.java#L84)和[写入应用清单](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppApplyService.java#L120)的失败提示不包含原始执行输出。Helm 仍在内部使用命令结果判断恢复和回滚。[Harbor 机器人探测](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborAdminClient.java#L263)失败时[同步结果与项目记录](../../platform-api/src/main/java/com/coding/platformapi/services/HarborRegistryService.java#L454)不保存原始响应。API 已移除对执行面错误的[响应预览](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sServerGateway.java#L252)，解析失败仅记录状态、已读字节数及安全诊断。相关生产日志已在 [R12](backend-review-r12.md) 单独复核。

## 单独讨论的业务风险

1. **建桶补偿误删已有桶，已复现并修复。** 旧逻辑下，台账无记录且配额写入失败时，幂等成功也会触发删桶。[执行面建桶](../../k8s-server/src/main/java/com/coding/k8sserver/services/SeaweedS3Service.java#L173)现在仅在 `makeBucket` 明确成功时返回 `true`。已有桶及并发同名冲突仍按幂等成功返回 `false`。[客户端](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sObjectStorageClient.java#L99)只接受 JSON 布尔值 `true` 作为新建依据，旧响应空值、字符串和数字均不触发补偿。[API 建桶入口](../../platform-api/src/main/java/com/coding/platformapi/services/ObjectStorageService.java#L151)只在有新建回执、持锁、地址及创建时间未变、台账无活动记录时调用[删除入口](../../k8s-server/src/main/java/com/coding/k8sserver/services/SeaweedS3Service.java#L195)。删除成功或已不存在才提示完成回滚，无法确认时提示先核对桶和配额，不重复下发。
2. **释放命名锁覆盖业务失败，已复现并修复。** 回调和释放同时失败时保留原业务异常及业务码，单独记录释放异常的安全诊断。回调已完成后释放或关闭连接失败时，提示核对同步结果。[命名锁](../../platform-api/src/main/java/com/coding/platformapi/services/MysqlIngressNamespaceLock.java#L58)沿用同一连接、原锁名和 30 秒等待时间，[分配事务](../../platform-api/src/main/java/com/coding/platformapi/services/IngressListenerSync.java#L73)仍在原回调中执行。未新增业务重试。

**部署边界**　内部[建桶接口](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/ObjectStorageController.java#L155) `/object-storage/buckets/create` 的成功响应 `data` 从空值变为布尔值，平台对外建桶结果不变。新 API 读取旧执行面空回执时跳过自动清理，可能需要人工核对。旧 API 不检查回执，升级时建议先更新 API。[R27](backend-review-c05dd292.md#后端复审收尾) 补充平台建桶串行和创建时间复核。存储操作和平台台账没有跨系统原子性，最后一次核对与删除之间的外部同名替换仍需单独防范。

## 回归与验证

- 先用原实现验证失败场景，再修改对应代码。覆盖 1005 校验、10017 集群连接、10036 镜像仓库、10054 端口冲突、[执行面 401](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sServerGateway.java#L271)、[中间件回执不明](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sServerGateway.java#L258)，以及普通请求和流式错误中的非法业务码。缺失 `code` 的代理响应不会使用本地成功默认值。
- [建桶回执](../../k8s-server/src/test/java/com/coding/k8sserver/services/SeaweedBucketReceiptTest.java)、[配额失败补偿](../../platform-api/src/test/java/com/coding/platformapi/services/ObjectStorageServiceTest.java) 和 [命名锁异常](../../platform-api/src/test/java/com/coding/platformapi/services/MysqlIngressNamespaceLockTest.java) 用模拟依赖覆盖并发同名、地址切换、台账变化、清理结果不明、双重失败和回调完成后的释放失败。
- [中间件](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MiddlewareFailureTest.java)、[组件安装](../../k8s-server/src/test/java/com/coding/k8sserver/components/install/InstallFailureTest.java) 和 [执行面转发](../../platform-api/src/test/java/com/coding/platformapi/k8s/K8sServerGatewayTest.java) 等用例以虚构敏感标记检查提示、操作记录和日志。核对业务码、状态、权限、重试和降级行为。测试使用本地回环服务和模拟依赖，未连接实际业务集群、对象存储或外部数据库。
- 用 JDK 21 按原口径复扫 1,476 个生产 Java 文件，剩余 9 处与保留清单逐项一致。platform-api 整改 16 处、保留 4 处，k8s-server 整改 20 处、保留 5 处。逐项比对 45 处业务码，34 处沿用 5000，5 处沿用 1005，1 处沿用 10017，2 处沿用 10036，3 处继续转发原业务码。

**验证结果**　定向回归通过 1,191 个用例。根目录执行 `mvn -o -fae test`，七个模块共 5,451 个用例通过，失败、错误、跳过均为 0。定向与全量结果有重叠，分开统计。本次改动的 41 个测试类均已执行。两轮 Maven 日志均未检出本次测试使用的 76 个 `private-` 前缀模拟敏感值。
