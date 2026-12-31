# R12 异常日志脱敏复核

[返回后端复审总表](backend-review-c05dd292.md#r12-异常日志脱敏) · [安全要求](../standards/security.md#手册安全要求摘要) · [异常处理约定](../standards/java.md#其他编码约定)

**复核结论**　原清单涉及 76 个生产类、176 处日志。60 处直接输出异常消息的 WARN 已全部处理。其余 95 处 WARN / ERROR 和 21 处 DEBUG 逐处核对后，均存在传入原异常或间接带出消息的路径，已一并处理。五条关联风险均通过修改前的失败用例确认，已修复。

## 统计口径

基线 `1d6374e6` 有 86 处 WARN 直接传入 `getMessage()`。R11 完成后剩余 33 个文件、60 处，分为凭据及租户联动 13 处、缓存和解析 11 处、查询探测和校验 22 处、后台同步与资源清理 14 处。按 JDK 21 语法树统计实际日志调用，跨行调用只计一次。

| 后端模块 | 涉及文件 | 直接 WARN | 其余 WARN / ERROR | DEBUG | 合计 |
|---|---:|---:|---:|---:|---:|
| k8s-core | 9 | 9 | 5 | 4 | 18 |
| k8s-server | 14 | 2 | 33 | 7 | 42 |
| platform-api | 43 | 44 | 44 | 8 | 96 |
| platform-auth | 3 | 0 | 5 | 1 | 6 |
| platform-common | 4 | 5 | 5 | 1 | 11 |
| platform-gateway | 3 | 0 | 3 | 0 | 3 |
| 合计 | 76 | 60 | 95 | 21 | 176 |

- 其余 95 处含 84 处直接传入捕获的异常、5 处传入方法参数中的异常、3 处传入回调异常或原因、3 处通过局部变量、业务消息或辅助方法传递原文。分级共 77 处 WARN、18 处 ERROR。
- 21 处 DEBUG 含 7 处直接使用异常消息和 14 处输出异常对象。线上关闭 DEBUG 时仍保留相同的脱敏规则。
- 100 处保留异常类型和阶段。75 处通过 [FailureDiagnostics.diagnostic](../../platform-common/src/main/java/com/coding/common/exception/FailureDiagnostics.java#L29) 复制异常类型和栈帧，不复制原消息、原因链和附带异常。1 处 AUTH 业务异常仅记录异常类型和业务码，响应仍按原业务契约返回。
- 保留用于定位操作的集群、命名空间、资源、任务等必要标识。凭据、缓存键、请求地址、代理地址、外部响应正文及被拒绝的参数值不再从这些日志输出。以上数量表示调用位置，不代表实际发生过的泄露次数。

## 五条关联风险

| 链路 | 复现和修复 | 回归依据 |
|---|---|---|
| [凭据连通性测试](../../platform-api/src/main/java/com/coding/platformapi/credential/CredentialProbeClient.java#L156) | 网络异常可能带上完整请求，并通过结果写入 `last_verify_error`。改用固定的出站访问提示，地址格式、鉴权和跳转判断保持原逻辑 | [探测与日志](../../platform-api/src/test/java/com/coding/platformapi/credential/CredentialProbeClientTest.java#L142)、[保存结果](../../platform-api/src/test/java/com/coding/platformapi/services/CredentialServiceTest.java#L796) |
| [拉取凭据重发](../../platform-api/src/main/java/com/coding/platformapi/services/RegistryPullSecretService.java#L237) | 读取凭据或下发 Secret 失败时，原异常会进入失败列表。改为区分失败阶段，保留租户、空间和数量，单个失败仍继续处理其他项 | [同批成功与失败](../../platform-api/src/test/java/com/coding/platformapi/services/RegistryPullSecretServiceTest.java#L180) |
| [工作负载读取](../../k8s-core/src/main/java/com/coding/k8score/operations/core/WorkloadProbeOperations.java#L62)与[组件状态](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L1205) | 整批连接失败或某组探测失败时，原文可能进入组件详情和缓存。执行面只返回可公开原因，API 同时过滤旧执行面的未知错误。保留 UNKNOWN、短响应提示、优先命中与 401 抛出行为 | [分组查询](../../k8s-core/src/test/java/com/coding/k8score/operations/core/WorkloadProbeOperationsTest.java#L429)、[状态与权限](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L2031) |
| [命名空间回收](../../k8s-server/src/main/java/com/coding/k8sserver/services/NamespaceRecoveryWorker.java#L112) | 回收失败会把底层消息写入生命周期记录，准入失败还会拼接集群响应。只允许本地回收保护提示进入记录，保留对配额拒绝的识别。原事务回滚后仍独立加锁，状态和过期时间都匹配才记录 | [配额准入](../../k8s-server/src/test/java/com/coding/k8sserver/services/NamespaceRecoveryWorkerTest.java#L259)、[回滚与重新加锁](../../k8s-server/src/test/java/com/coding/k8sserver/services/NamespaceRecoveryWorkerTest.java#L338) |
| [流水线创建](../../k8s-core/src/main/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperations.java#L425) | Secret、工作区 PVC、PipelineRun 创建被拒时，原文可能带有请求内容。复用[集群拒绝分类](../../k8s-core/src/main/java/com/coding/k8score/util/KubernetesRejection.java#L23)，保留失败阶段、HTTP 状态及明确的 RBAC、配额或准入提示。仍用 `K8S_OPERATION_REJECTED`，清理顺序不变 | [错误分类](../../k8s-core/src/test/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperationsTest.java#L618)、[逐阶段创建与清理](../../k8s-core/src/test/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperationsTest.java#L648) |

以上变更只约束后续写入和输出，未改表或批量改写既有记录。

## 同链路补充核对

- [执行面权限拒绝](../../k8s-server/src/main/java/com/coding/k8sserver/components/BoundaryAuthorizationManager.java#L69)的两处日志原来记录原始路径，其中一处还会输出调用方名称。[权限回归](../../k8s-server/src/test/java/com/coding/k8sserver/components/BoundaryAuthorizationManagerTest.java#L213)确认未声明边界和缺失平台权限仍拒绝，映射失败仍继续匹配。现在只记录处理器、方法和拒绝阶段。
- [代理配置缺失](../../platform-api/src/main/java/com/coding/platformapi/outbound/OutboundProxy.java#L72)时原样打印白名单，误填完整地址会暴露其中的凭据。[代理回归](../../platform-api/src/test/java/com/coding/platformapi/outbound/OutboundProxyTest.java#L107)确认仍按原规则直连，只记录目标数量。连接失败不打印请求和代理地址。
- [流水线启动时间解析失败](../../k8s-server/src/main/java/com/coding/k8sserver/pipeline/PipelineRunOrphanSweeper.java#L259)时 DEBUG 会打印异常的原字段。[计时回退测试](../../k8s-server/src/test/java/com/coding/k8sserver/pipeline/PipelineRunOrphanSweeperTest.java#L328)确认仍取当前时间，日志只记录运行标识和异常类型。

以上 4 处直接输出原始字段，单独统计。[远程 JWK 缓存](../../platform-auth/src/main/java/com/coding/auth/config/RemoteJwkSetCache.java#L73)的加载、成功、清除和失败日志也统一移除了地址，抛出的加载异常携带脱敏诊断。按完整地址取缓存、失效时间和刷新规则不变。新增 4 条 WARN 用于区分凭据读取、凭据下发、工作负载分组读取和流水线资源创建失败，不计入原清单。

## 验证

- 定向回归覆盖 82 个测试类、1,214 项测试，失败、错误、跳过均为 0。除五条风险外，用模拟敏感值覆盖[发布凭据](../../platform-api/src/test/java/com/coding/platformapi/services/ApplicationDeployCredentialsTest.java#L104)、[缓存回源](../../platform-common/src/test/java/com/coding/common/components/cache/RedisJsonCacheTest.java#L178)、[无效身份声明](../../platform-common/src/test/java/com/coding/common/security/AuthContextTest.java#L103)、[认证异常](../../platform-auth/src/test/java/com/coding/auth/config/AuthFailureLoggingTest.java#L23)、[远程 JWK](../../platform-auth/src/test/java/com/coding/auth/config/RemoteJwkSetCacheLoggingTest.java#L22)、[拒绝审计](../../platform-gateway/src/test/java/com/coding/gateway/audit/GatewayDeniedAuditorTest.java#L118)和[权限表重载](../../platform-gateway/src/test/java/com/coding/gateway/security/PermissionRegistryReloaderTest.java#L49)。流水线三处拒绝由真实 Fabric8 客户端连接本机模拟服务验证。
- JDK 21 解析七个后端模块的 1,477 个生产 Java 文件，共 493 处日志调用。逐一对应原清单的 176 处位置，复查日志级别、入参和占位符。未再发现直接传入异常消息、捕获的异常或方法异常参数的日志。静态扫描无法证明第三方库或任意运行时数据都不会包含敏感内容。
- 根目录运行 `mvn -o -fae test`。七个模块共 5,478 项测试全部通过，失败、错误、跳过均为 0。独立核对 529 份 Surefire XML，测试用例数与 Maven 汇总一致，17 个本次修改或新增的测试类均已执行。定向和全量通过批次的日志、全量报告均未检出模拟敏感标记 `r12-private`。
- 已检查文件差异、未跟踪文件及 `git diff --check`。80 个生产文件中 69 个仅涉及日志、导入和排版，其余 11 个涉及关联风险和共用异常处理。
- 未连接真实业务集群、生产 Redis、外部镜像仓库或认证服务进行故障演练。

## 逐项清单

以下行号指整改后的生产源码，类名链接指向首个命中位置。“类型”保留异常类别，“位置”保留脱敏后的栈帧，“业务码”记录平台异常类型和业务码。 下表保留 R12 的统计口径。[R15](backend-review-c05dd292.md#r15-虚拟线程并发限制)调整了镜像查询的中断处理，查询失败记录 WARN，取消和超时记录 DEBUG。

### k8s-core

| 生产类 | 直接 WARN | 其余 WARN / ERROR | DEBUG |
|---|---|---|---|
| [CalicoIpamOperations](../../k8s-core/src/main/java/com/coding/k8score/operations/calico/CalicoIpamOperations.java#L473) | 473 类型 | — | — |
| [ClusterAggregationOperations](../../k8s-core/src/main/java/com/coding/k8score/operations/core/ClusterAggregationOperations.java#L135) | — | — | 135 类型、145 类型 |
| [CoreV1NodeConverter](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverter.java#L175) | — | 175 类型 | — |
| [CoreV1PersistentVolumeClaimOperations](../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1PersistentVolumeClaimOperations.java#L145) | 145 类型 | — | — |
| [CoreV1StorageClassOperations](../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1StorageClassOperations.java#L78) | 78 类型 | — | — |
| [KubernetesClientFactory](../../k8s-core/src/main/java/com/coding/k8score/factory/KubernetesClientFactory.java#L102) | 102 类型、152 类型、166 类型、392 位置 | 466 位置 | — |
| [KubernetesOperationsFactory](../../k8s-core/src/main/java/com/coding/k8score/factory/KubernetesOperationsFactory.java#L382) | 382 类型 | — | — |
| [PipelineRunOperations](../../k8s-core/src/main/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperations.java#L263) | — | 263 类型、494 位置、830 位置 | 965 类型、1032 类型 |
| [WorkloadOperations](../../k8s-core/src/main/java/com/coding/k8score/operations/workload/WorkloadOperations.java#L582) | 582 类型 | — | — |

### k8s-server

| 生产类 | 直接 WARN | 其余 WARN / ERROR | DEBUG |
|---|---|---|---|
| [AppPodDiagnosis](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppPodDiagnosis.java#L92) | — | — | 92 类型 |
| [BoundaryAuthorizationManager](../../k8s-server/src/main/java/com/coding/k8sserver/components/BoundaryAuthorizationManager.java#L96) | — | — | 96 类型 |
| [ComponentDiagnostics](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/ComponentDiagnostics.java#L69) | — | 69 类型、103 类型、124 类型、324 类型 | — |
| [GpuValidationWorker](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationWorker.java#L58) | — | 58 类型、72 类型 | — |
| [MiddlewareInstanceService](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareInstanceService.java#L204) | 204 类型 | — | — |
| [NamespaceAllocationLabels](../../k8s-server/src/main/java/com/coding/k8sserver/services/NamespaceAllocationLabels.java#L43) | 43 位置 | 47 位置 | — |
| [NamespaceRecoveryWorker](../../k8s-server/src/main/java/com/coding/k8sserver/services/NamespaceRecoveryWorker.java#L77) | — | 77 位置、120 位置 | — |
| [PipelineRunFinisher](../../k8s-server/src/main/java/com/coding/k8sserver/pipeline/PipelineRunFinisher.java#L64) | — | 64 位置、73 位置、84 位置、104 类型、127 位置、153 位置、163 位置、177 位置 | — |
| [PipelineRunOrphanSweeper](../../k8s-server/src/main/java/com/coding/k8sserver/pipeline/PipelineRunOrphanSweeper.java#L126) | — | 126 位置、152 类型、182 位置、192 类型 | — |
| [PipelineRunWatchManager](../../k8s-server/src/main/java/com/coding/k8sserver/pipeline/PipelineRunWatchManager.java#L114) | — | 114 类型 | — |
| [PipelineWorkspaceReaper](../../k8s-server/src/main/java/com/coding/k8sserver/pipeline/PipelineWorkspaceReaper.java#L53) | — | 53 位置、63 类型、79 类型 | — |
| [PodExecWebSocketHandler](../../k8s-server/src/main/java/com/coding/k8sserver/components/PodExecWebSocketHandler.java#L160) | — | 160 位置、215 类型、220 位置、300 类型、409 位置 | 310 类型、323 类型、361 类型、380 类型、593 类型 |
| [TektonSchedulingProbe](../../k8s-server/src/main/java/com/coding/k8sserver/pipeline/TektonSchedulingProbe.java#L83) | — | 83 类型 | — |
| [WorkerExpansionService](../../k8s-server/src/main/java/com/coding/k8sserver/services/WorkerExpansionService.java#L139) | — | 139 位置、164 位置 | — |

### platform-api

| 生产类 | 直接 WARN | 其余 WARN / ERROR | DEBUG |
|---|---|---|---|
| [AlertIngestService](../../platform-api/src/main/java/com/coding/platformapi/services/AlertIngestService.java#L105) | 172 位置、217 位置 | 105 位置 | — |
| [AlertRecoveryService](../../platform-api/src/main/java/com/coding/platformapi/services/AlertRecoveryService.java#L85) | — | 85 位置 | — |
| [AlertWebhookService](../../platform-api/src/main/java/com/coding/platformapi/services/AlertWebhookService.java#L90) | — | 90 位置、99 位置 | — |
| [AppExecutionAudit](../../platform-api/src/main/java/com/coding/platformapi/services/AppExecutionAudit.java#L49) | — | 49 位置 | — |
| [AppExecutionWorker](../../platform-api/src/main/java/com/coding/platformapi/services/AppExecutionWorker.java#L126) | 162 位置 | 126 位置 | — |
| [AppFeatureGate](../../platform-api/src/main/java/com/coding/platformapi/services/AppFeatureGate.java#L97) | 97 类型、178 类型 | — | — |
| [AppImageUpdates](../../platform-api/src/main/java/com/coding/platformapi/services/AppImageUpdates.java#L127) | 127 类型 | — | — |
| [ApplicationDeployCredentials](../../platform-api/src/main/java/com/coding/platformapi/services/ApplicationDeployCredentials.java#L81) | 81 类型、102 类型、119 类型 | — | — |
| [ApplicationService](../../platform-api/src/main/java/com/coding/platformapi/services/ApplicationService.java#L261) | 261 位置 | — | — |
| [AppMonitoringService](../../platform-api/src/main/java/com/coding/platformapi/services/AppMonitoringService.java#L254) | — | 254 类型、329 类型 | — |
| [AppServiceConfigService](../../platform-api/src/main/java/com/coding/platformapi/services/AppServiceConfigService.java#L323) | 323 位置 | — | — |
| [AuthorizationInvalidation](../../platform-api/src/main/java/com/coding/platformapi/services/AuthorizationInvalidation.java#L74) | — | 74 位置 | — |
| [CalicoService](../../platform-api/src/main/java/com/coding/platformapi/services/CalicoService.java#L396) | 396 类型 | — | — |
| [ClusterCapabilityService](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterCapabilityService.java#L81) | 81 类型 | — | — |
| [ClusterComponentService](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L134) | 134 类型、196 类型、655 位置、977 类型 | 153 类型、210 类型、286 类型、540 类型 | — |
| [CredentialProbeClient](../../platform-api/src/main/java/com/coding/platformapi/credential/CredentialProbeClient.java#L151) | — | 151 位置、155 位置 | — |
| [CredentialService](../../platform-api/src/main/java/com/coding/platformapi/services/CredentialService.java#L683) | — | 683 位置 | — |
| [DockerHubDialect](../../platform-api/src/main/java/com/coding/platformapi/registry/DockerHubDialect.java#L223) | — | 223 类型、321 类型、444 位置 | — |
| [HarborDialect](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborDialect.java#L133) | — | 133 类型、227 类型、295 类型、316 类型、330 类型、351 类型 | — |
| [HarborInstallLocator](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborInstallLocator.java#L129) | 222 位置 | 129 位置 | — |
| [ImageRegistryService](../../platform-api/src/main/java/com/coding/platformapi/images/ImageRegistryService.java#L81) | — | 81 类型 | — |
| [K8sProvisioningService](../../platform-api/src/main/java/com/coding/platformapi/services/K8sProvisioningService.java#L102) | 102 位置、135 位置 | — | — |
| [MiddlewareBuckets](../../platform-api/src/main/java/com/coding/platformapi/middleware/MiddlewareBuckets.java#L27) | 27 位置 | — | — |
| [MiddlewareExposeService](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareExposeService.java#L192) | 192 位置、203 位置 | — | 307 类型 |
| [NamespaceService](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceService.java#L171) | 171 位置 | — | — |
| [NodePortAllocator](../../platform-api/src/main/java/com/coding/platformapi/services/NodePortAllocator.java#L250) | 250 位置 | — | — |
| [OutboundProxy](../../platform-api/src/main/java/com/coding/platformapi/outbound/OutboundProxy.java#L87) | — | 87 位置 | — |
| [PermissionController](../../platform-api/src/main/java/com/coding/platformapi/controllers/PermissionController.java#L77) | — | 77 位置 | — |
| [PipelineCapabilityService](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineCapabilityService.java#L89) | — | 89 类型、116 类型、183 类型 | — |
| [PipelineRunService](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineRunService.java#L239) | — | 239 位置、379 位置、541 位置 | 792 类型 |
| [PlatformOverviewService](../../platform-api/src/main/java/com/coding/platformapi/services/overview/PlatformOverviewService.java#L164) | — | 164 类型、173 类型、309 位置、328 位置 | — |
| [PodExecRelayHandler](../../platform-api/src/main/java/com/coding/platformapi/components/PodExecRelayHandler.java#L126) | — | 276 位置 | 126 类型、142 类型、219 类型、231 类型、339 类型、358 类型 |
| [PodMonitorService](../../platform-api/src/main/java/com/coding/platformapi/services/PodMonitorService.java#L173) | 173 类型、219 类型 | — | — |
| [PrometheusRuleService](../../platform-api/src/main/java/com/coding/platformapi/services/PrometheusRuleService.java#L171) | 171 类型 | — | — |
| [RegistryPullSecretService](../../platform-api/src/main/java/com/coding/platformapi/services/RegistryPullSecretService.java#L145) | 145 类型、168 类型、196 位置、208 类型 | — | — |
| [RegistryService](../../platform-api/src/main/java/com/coding/platformapi/services/RegistryService.java#L529) | 529 位置 | — | — |
| [RegistrySuggestExecutor](../../platform-api/src/main/java/com/coding/platformapi/registry/RegistrySuggestExecutor.java#L150) | — | 150 类型、152 类型（R15 调至 DEBUG） | — |
| [ResourceLookupService](../../platform-api/src/main/java/com/coding/platformapi/services/ResourceLookupService.java#L107) | — | 107 类型 | — |
| [ScopeSummaryService](../../platform-api/src/main/java/com/coding/platformapi/services/overview/ScopeSummaryService.java#L192) | 192 类型、201 类型 | — | — |
| [ServiceMonitorService](../../platform-api/src/main/java/com/coding/platformapi/services/ServiceMonitorService.java#L172) | 172 类型、218 类型 | — | — |
| [TenantService](../../platform-api/src/main/java/com/coding/platformapi/services/TenantService.java#L85) | 85 位置、124 位置、134 位置、140 位置、180 位置、203 位置 | — | — |
| [VolumeSnapshotClusterService](../../platform-api/src/main/java/com/coding/platformapi/services/VolumeSnapshotClusterService.java#L71) | — | 71 类型 | — |
| [WorkloadService](../../platform-api/src/main/java/com/coding/platformapi/services/WorkloadService.java#L724) | 724 类型 | — | — |

### platform-auth

| 生产类 | 直接 WARN | 其余 WARN / ERROR | DEBUG |
|---|---|---|---|
| [GlobalExceptionHandler](../../platform-auth/src/main/java/com/coding/auth/config/GlobalExceptionHandler.java#L42) | — | 42 业务码、64 位置、94 位置、109 位置 | — |
| [RedisConnectionKeepalive](../../platform-auth/src/main/java/com/coding/auth/config/RedisConnectionKeepalive.java#L34) | — | — | 34 类型 |
| [RemoteJwkSetCache](../../platform-auth/src/main/java/com/coding/auth/config/RemoteJwkSetCache.java#L85) | — | 85 位置 | — |

### platform-common

| 生产类 | 直接 WARN | 其余 WARN / ERROR | DEBUG |
|---|---|---|---|
| [AESUtils](../../platform-common/src/main/java/com/coding/common/utils/AESUtils.java#L54) | — | 54 位置、91 位置 | — |
| [AuthContext](../../platform-common/src/main/java/com/coding/common/security/AuthContext.java#L59) | — | — | 59 类型 |
| [PlatformJwtAuthenticationConverter](../../platform-common/src/main/java/com/coding/common/components/jwt/PlatformJwtAuthenticationConverter.java#L55) | — | 55 位置 | — |
| [RedisJsonCache](../../platform-common/src/main/java/com/coding/common/components/cache/RedisJsonCache.java#L124) | 164 类型、174 类型、189 类型、205 类型、239 类型 | 124 类型、137 类型 | — |

### platform-gateway

| 生产类 | 直接 WARN | 其余 WARN / ERROR | DEBUG |
|---|---|---|---|
| [GatewayDeniedAuditor](../../platform-gateway/src/main/java/com/coding/gateway/audit/GatewayDeniedAuditor.java#L51) | — | 51 位置 | — |
| [PermissionRegistryReloader](../../platform-gateway/src/main/java/com/coding/gateway/security/PermissionRegistryReloader.java#L99) | — | 99 位置 | — |
| [PermissionTableConfig](../../platform-gateway/src/main/java/com/coding/gateway/security/PermissionTableConfig.java#L35) | — | 35 位置 | — |
