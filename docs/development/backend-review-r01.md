# R01 后端长方法逐项讨论清单

**下一项**　[R01-07 命名空间回收状态流转](#r01-07-命名空间回收状态流转)。R01-01 至 R01-06 和 R01-27 已完成，其中 [R01-05 与 R01-27 合并为中间件重构专项](backend-review-middleware.md)。业务问题另见[独立风险](#独立风险)。

[返回后端复审总表](backend-review-c05dd292.md#r01r10-待复核项) · [方法拆分与嵌套](../standards/java.md#方法拆分与嵌套) · [测试与验证](../standards/testing.md)

## 讨论进度

| 编号 | 讨论范围 | 数量 | 初步建议 |
|---|---|---:|---|
| [R01-01 至 08](#优先讨论的业务流程) | 跨步骤的业务流程 | 8 | 优先梳理执行顺序与失败处理，再讨论拆分 |
| [R01-09 至 24](#可局部提取的逻辑) | 查询、校验、渲染及配置 | 16 | 按职责提取局部逻辑 |
| [R01-25 至 29](#可保留主体的映射与配置) | 字段映射与配置组装 | 5 | 倾向保留主体结构 |
| [R01-30 至 31](#测试场景) | GPU 测试 | 2 | 提取夹具，保留场景和断言 |
| [R01-F01 至 F11](#独立风险) | 复核时发现的潜在业务问题 | 11 | 先复现，再单独决定是否修复 |

31 个方法中已处理 7 个，剩余 24 个方法和 11 个独立风险待讨论。关联方法可合并实施并保留原编号。结论记入文末的[决定与复测记录](#决定与复测记录)，并更新下一项。可决定拆分、保留或暂缓。涉及行为变化的修复单列，避免混入仅调整结构的改动。

### 复核口径

- 在 `840a2e61` 上用 JDK 21 语法树复扫 1,898 个 Java 文件。从第一条方法注解或声明算到结束大括号，包含空行，排除纯注释行。保留基线行数，源码链接随整改更新。
- 超过 80 行触发可读性复核。生产代码共 25 个文件、29 个方法，其中 platform-api 16 个、k8s-server 7 个、k8s-core 4 个、platform-auth 2 个。另有 k8s-server 测试方法 2 个。独立风险不计入方法数。
- 初次复核为静态分析。测试链接提供相关用例入口，实际执行情况见文末记录。总表 11–14 的表结构问题继续暂缓。

## 优先讨论的业务流程

### R01-01 组件安装的参数准备与任务提交

[ComponentInstallService.apply](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L118) · platform-api · 基线 265 行，当前 43 行 · [新增回归用例](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3437)

**已整改**　入口按组件编码选择处理器。按顺序完成表单解析、配置合并、存储检查、模板渲染、镜像来源选择、版本校验和任务提交。GPU 复用仍直接返回。成功记录和重试基线分别使用，保留用于回填的快照和实际下发参数之间的差异。

先校验新卷再准备 Tempo 存储，先插入 `PENDING` 再携带身份投递任务。保留事务边界和凭据发放时机，任务投递失败的处理见 [R01-F06](#r01-f06-组件任务启动失败后可能持续占锁)，存储凭据风险见 [R01-F02](#r01-f02-安装参数被拒绝后可能遗留存储凭据)。[ReleaseSpec.withContractValues](../../platform-api/src/main/java/com/coding/platformapi/components/ReleaseSpec.java#L57) 只更新 Chart 参数，保留主发布、应用版本、占位符策略和清单执行方式。

讨论 Longhorn 卸载后的安装基线时提出的[组件卸载功能](backend-review-c05dd292.md#复审后待办)已单列，待本轮复审完成后另开会话处理。

### R01-02 组件安装的异步执行与终态

[ComponentInstallService.run](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L537) · platform-api · 基线 199 行，当前 30 行 · [原有撤权测试](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L1011) · [新增回归用例](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3566)

**已整改**　主方法直接列出两次权限复核、凭据准备、整批下发、成功后联动、终态写入和刷新步骤。[InstallTask](../../platform-api/src/main/java/com/coding/platformapi/components/install/InstallTask.java) 保存操作标识、集群、组件、动作和发布列表。发起人令牌单独传递，Tempo 凭据仅由本次 OTel 处理步骤持有，任务摘要只显示操作 ID。

- 准备 Secret 前和提交 release 前分别复核权限。API 侧拒绝时标记整批未执行，第二次拒绝时可能已经写入 Secret。执行面返回部分跳过时按实际明细区分取消和失败。
- 告警联动失败、已配置 HTTPS 的 Istio 网关下发失败会使操作失败。ServiceMonitor、Telemetry 和 Harbor 的后置联动失败保留安装成功状态。Harbor 迁移暂停时仍可合并 HTTPS 监听器，跳过依赖 Core 的操作。
- 先写入终态，再独立刷新组件状态和集群能力。并发写入规则未变，见 [R01-F01](#r01-f01-组件操作的终态可能被覆盖)。首次写入 `RUNNING` 失败时的行为见 [R01-F06](#r01-f06-组件任务启动失败后可能持续占锁)。安装成功后保存终态失败的行为见 [R01-F07](#r01-f07-组件安装成功后可能误报失败)。

Harbor 首次安装和更换入口时的公开读问题已单列为 [R01-F03](#r01-f03-harbor-公开读设置依赖历史安装地址)。本轮保留原有执行顺序和权限行为。

### R01-03 执行面逐个安装组件

[ComponentInstallController.apply](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/ComponentInstallController.java#L119) · k8s-server · 198 行 → 7 行 · [批次执行](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L88) · [撤权用例](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L163)

**已整改**　入口保留 `PLATFORM` 边界和集群访问校验。[ComponentReleaseInstaller](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L88) 的批次方法共 58 行，负责发布身份检查、逐条复核权限、执行和结果汇总。[清单模式](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L228)写入资源并等待 CRD，[Helm 模式](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L253)保留预检、就绪等待和成功后的联动。

Prometheus 试点完成后，其余 11 个组件均已接入。Spring 在两个模块中分别按组件编码选择实现。没有额外步骤的组件单独注册编码，共用标准实现。下表按安装配方统计，Thanos 和 Tempo 分别随 Prometheus 和 OTel 下发。

- **API**　[ComponentInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/ComponentInstallHandler.java) 定义表单和异步步骤。处理器单例只保留依赖与配置，表单、凭据和执行结果按操作隔离。共享模板仍支持 `${thanos.receive.url}`，只有实际引用时才检查占位符是否为空。
- **执行面**　[ComponentLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentLifecycle.java) 定义实时预检、首次引导判断和单条发布的专项操作。所有请求都先核对 Longhorn 和 GPU 的保留标识。未指定或不认识的组件编码仍可走普通 Chart 流程，不能借此跳过保留标识检查。
- **中止与清理**　撤权时保留已完成结果，当前及后续项记为 `SKIPPED`。普通失败记下当前项后停止。每条发布结束时清理已取得路径的临时文件，写入失败时的遗留风险见 [R01-F04](#r01-f04-helm-临时文件可能清理不完整)。

| 组件编码 | API 处理器 | k8s-server 生命周期 | 保留的行为 |
|---|---|---|---|
| `prometheus-operator` | [PrometheusInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/PrometheusInstallHandler.java) | [PrometheusLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/PrometheusLifecycle.java) | 区分管理和业务集群的远程写入目标。主 Chart 的 Istio 联动失败会停止 Thanos 安装，整批成功后才配置告警。 |
| `otel-operator` | [OtelInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java) | [OtelLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/OtelLifecycle.java) | 先校验卷，再准备 Tempo 存储和 ES。采集对象只进入最后一次 Operator 发布。 |
| `istio` | [IstioInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/IstioInstallHandler.java) | [IstioLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/IstioLifecycle.java) | 仅从成功记录继承 HTTPS，保留端口与 HBONE 窗口校验、证书导入、监听合并和追踪联动。 |
| `calico` | [CalicoInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/CalicoInstallHandler.java) | [CalicoLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/CalicoLifecycle.java) | 保留网络参数回填和资源版本检查。HostEndpoint 变更只在 Helm 成功后写入。 |
| `tekton` | [TektonInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/TektonInstallHandler.java) | [TektonLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/TektonLifecycle.java) | 保留规格回填及默认值。与 OTel 共用两阶段引导判断，满足条件时只省略首条发布。 |
| `seaweedfs` | [SeaweedInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/SeaweedInstallHandler.java) | [SeaweedLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/SeaweedLifecycle.java) | 按存储需求变化检查新卷。启用管理台时准备口令，关闭时仍准备 S3 配置。 |
| `harbor` | [HarborInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java) | [HarborLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/HarborLifecycle.java) | 按实际 PVC 核对存储，保留外部口令和证书的处理顺序。迁移暂停时将应用副本数置零并关闭迁移钩子，保留快照和 HTTPS 监听合并。 |
| `gpu-operator` | [GpuInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/GpuInstallHandler.java) | [GpuOperatorLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/GpuOperatorLifecycle.java) | 外部能力复用只记录探测结果。实际安装前重新核对集群归属、驱动和 NFD 策略。 |
| `longhorn` | [LonghornInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/LonghornInstallHandler.java) | [LonghornLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornLifecycle.java) | 校验固定发布和管理员权限。每次操作独立创建 [LonghornManagedRelease](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java)，保留[节点预检](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornPreflight.java)、标记补偿、存储验收和卸载保护。 |
| `csi-driver-nfs` | [CsiNfsInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/CsiNfsInstallHandler.java) | [StandardLifecycles](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/StandardLifecycles.java) | API 用实时 StorageClass 检查 NFS 参数与回收策略，执行面沿用通用安装。 |
| `metrics-server` | [StandardInstallHandlers](../../platform-api/src/main/java/com/coding/platformapi/components/install/StandardInstallHandlers.java) | [StandardLifecycles](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/StandardLifecycles.java) | 使用配方参数与通用安装流程。 |
| `cert-manager` | [StandardInstallHandlers](../../platform-api/src/main/java/com/coding/platformapi/components/install/StandardInstallHandlers.java) | [StandardLifecycles](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/StandardLifecycles.java) | 使用配方参数与通用安装流程。 |

两侧的 Spring 装配、[接口访问校验](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallEndpointTest.java#L88)、失败补偿与重构前后对照见[全部组件的回归验证](#全部组件的回归验证)。 [收尾复核](#组件安装收尾复核)记录目录归属、两层调用、逐项注册与异常路径。

### R01-04 应用发布计划

[AppReleaseService.plan](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L1066) · platform-api · 基线 178 行，当前 50 行 · [回归验证](#应用发布计划的回归验证)

**已整改**　[预览](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L152)、[手动发布和自动部署](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L279)共用同一份计划计算逻辑。每次调用重新读取复制应用的待绑定项、线上快照和原始草稿。预览不落库，正式发布仍在[原事务内](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L303)按版本号写回变更。

- **镜像和差异**　自动部署用原始草稿检查已有改动，待发布差异用[覆盖镜像后的服务行](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L1146)计算。只变更镜像标签也能发布。自动部署保留旧配置省略的字段。
- **补选与渲染**　[补选服务](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L1276)按直接引用和外部依赖变化依次提示。[保留清单](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L1307)决定实际渲染范围。被引用服务删除或端口变化时，未勾选的引用方也要用**线上配置**重新校验和渲染，其草稿继续待发布。
- **应用设置与来源**　只有勾选 `@app` 才使用新设置。保留灰度期间的 L7 和 waypoint 限制。检查复制绑定后，再按勾选顺序[收集摘要镜像对应的提交](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L1363)。

### R01-05 中间件创建与失败补偿

[MiddlewareService.create](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L488) · platform-api · 基线 136 行，当前 41 行 · [中间件重构专项](backend-review-middleware.md)

**已整改**　与 [R01-27](#r01-27-中间件连接信息) 合并实施。公共入口保留租户、资源校验、台账与集群调用的原顺序。八种产品分别提供部署规则、配置和连接信息。执行面由七个 Operator 适配器和 Nacos Helm 实现处理实例操作。

五项业务待办分别见 [R01-F05](#r01-f05-集群创建成功后平台可能误删实例台账) 和 [R01-F08 至 F11](#r01-f08-milvus-建桶后准备失败可能遗留资源)。重构保留现有结果，行为修复单独讨论。

### R01-06 命名空间分配与并发重试

[NamespaceAllocationService.allocate](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceAllocationService.java#L194) · platform-api · 基线 123 行，当前 37 行 · [回归验证](#命名空间分配的回归验证)

**已整改**　主方法保留新建、已生效审批提前返回和重试认领三个分支。九个私有方法分别处理原分配匹配、台账准备、手动校验、审批准备、首次插入、UID 绑定与复核、资源初始化、授权生效和失败记录。

- **审批**　两个审批入口继续以 `NOT_SUPPORTED` 挂起外层事务。先确认空间 UID，有 GPU 配额回调时先执行回调，再判断已生效的申请是否直接返回。手动重试不能走这个提前返回分支。
- **事务**　[首次插入](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceAllocationService.java#L343)按集群锁、CA 存储检查、租户锁、写入分配记录的顺序执行。初始化资源后，[授权事务](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceAllocationService.java#L393)锁定分配，复核状态、本轮时间戳、台账和集群 UID，再补标签、绑定角色、下发拉取凭据并写入 `ACTIVE`。数据库回滚不撤销已执行的集群操作。
- **重试**　[原条件更新](../../platform-data/src/main/resources/mapper/auth/PlatformTenantNamespaceMapper.xml#L216)只允许认领失败或执行超过十分钟的分配。插入或认领成功后才允许回写失败。绑定 UID 和写入终态沿用同一个 `attemptAt`，旧任务失去执行权后不能覆盖新任务。

### R01-07 命名空间回收状态流转

[NamespaceRecoveryWorker.advance](../../k8s-server/src/main/java/com/coding/k8sserver/services/NamespaceRecoveryWorker.java#L135) · k8s-server · 116 行 · [测试参考](../../k8s-server/src/test/java/com/coding/k8sserver/services/NamespaceRecoveryWorkerTest.java#L54)

过期、停用、恢复和删除在同一方法中推进。有些步骤只允许本轮执行一次，提前返回决定了下一轮能做什么。

- **建议**　保留入口状态与归属校验，分别提取撤销访问、恢复、发起删除和删除后清账。确认原命名空间消失后再清理关联数据。
- **验证**　覆盖 UID 不匹配、删除尚未完成、撤销 RoleBinding 后返回、删除回收配额后下轮继续恢复。

### R01-08 命名空间申请提交

[NamespaceRequestService.submit](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L150) · platform-api · 110 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceApprovalFlowTest.java#L82)

开通、扩容、续期共享提交入口，交织申请人校验、幂等判断、集群锁、配额规则与重复键处理。

- **建议**　外层保留 `@Transactional`。按申请人和来源校验、申请类型、配额校验及落库拆分，保留幂等返回和锁定顺序。
- **验证**　检查同一请求重复提交、跨租户重新提交、同名空间并发申请、扩容目标未增加、续期携带 GPU 配额。

## 可局部提取的逻辑

### R01-09 网格拓扑查询

[MetricsService.meshTopology](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java#L448) · platform-api · 128 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/services/MeshTopologyServiceTest.java)

同一个方法并行查询指标、合并边和构建节点。可分开查询、聚合和响应组装，保留各个查询独立的降级行为。

- **验证**　同一对端点的 L4 与 L7 流量不重复计边。覆盖仅有 L4 及 waypoint 查询失败的情况。

### R01-10 组件探测

[ClusterComponentService.probe](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L415) · platform-api · 123 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java)

探测目标、返回结果和组件状态按下标关联。建议分开生成目标、对齐结果与评估状态。

- **验证**　返回条数不足时不能把未知判为未安装。单次请求的 401 不应污染共享缓存。

### R01-11 流水线渲染

[PipelineRenderer.render](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineRenderer.java#L119) · k8s-core · 114 行 · [测试参考](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRendererTest.java#L111)

节点校验、依赖顺序、工作空间声明与绑定交织。可提取图校验、单任务渲染和工作空间绑定。

- **验证**　核对普通任务的 `runAfter` 和 `onError`，拒绝连接收尾节点的边，保留工作空间绑定。

### R01-12 卷来源参数校验

[AppServiceDesired.normalizeVolumeSource](../../platform-api/src/main/java/com/coding/platformapi/app/AppServiceDesired.java#L789) · platform-api · 111 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/app/AppServiceDesiredTest.java)

不同卷类型的校验集中在一个 `switch`。建议保留类型分发，抽出投影卷、CSI 等复杂分支。

- **验证**　检查合法保留引用、空投影来源、无效驱动名和负容量的处理。

### R01-13 应用清单渲染

[AppRenderService.render](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java#L64) · k8s-server · 111 行 · [测试参考](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppRenderServiceTest.java)

单节点渲染、临时文件管理、清单检查和旧清单保留放在一起。可按节点渲染、对象校验、保留对象合并拆分。

- **验证**　核对命名空间错误、资源重复、保留节点缺失和渲染失败时的临时文件清理。

### R01-14 应用晋级计划

[AppPromotionPlan.build](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java#L53) · platform-api · 108 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java)

来源快照、目标线上配置和目标草稿同时参与合并，变量和镜像的优先级容易混淆。建议分别提取准入、环境绑定与草稿合并。

- **验证**　覆盖缺失变量、显式绑定、草稿已修改镜像、目标已有依赖和灰度限制。

### R01-15 默认认证过滤器链

[SecurityConfig.defaultSecurityFilterChain](../../platform-auth/src/main/java/com/coding/auth/config/SecurityConfig.java#L83) · platform-auth · 103 行 · 尚未找到直接覆盖该方法的专项测试

表单登录、未认证、拒绝访问、会话失效及登出处理集中在配置链。可提取各回调，保持过滤器配置顺序和响应差异。

- **验证**　补测 JSON 与浏览器请求分流、会话失效、登出后 `SESSION` 清理。内部接口安全链测试不能代替默认链测试。

### R01-16 容器终端连接

[PodExecWebSocketHandler.connect](../../k8s-server/src/main/java/com/coding/k8sserver/components/PodExecWebSocketHandler.java#L121) · k8s-server · 101 行 · 尚未找到直接覆盖该方法的专项测试

同一个入口根据路由选择身份，再处理交互终端或文件下载。建议分开请求解析、访问校验和两种执行方式。

- **验证**　检查租户和集群路由、无效路径、下载关闭 TTY、标准错误与文件内容隔离、连接失败后的资源清理。

### R01-17 快照读取验证

[SnapshotAutomationOperations.verify](../../k8s-core/src/main/java/com/coding/k8score/operations/snapshot/SnapshotAutomationOperations.java#L125) · k8s-core · 99 行 · [测试参考](../../k8s-core/src/test/java/com/coding/k8score/operations/snapshot/SnapshotAutomationOperationsTest.java#L86)

源快照归属校验、验证卷和 Pod 准备、退出状态判断在同一方法。建议按资源分步提取。

- **验证**　仅观察模式不新建 PVC 或 Pod，保留首个消费者触发绑定的路径，成功须同时满足容器退出码和 Pod 状态。

### R01-18 平台概览汇总

[PlatformOverviewService.overview](../../platform-api/src/main/java/com/coding/platformapi/services/overview/PlatformOverviewService.java#L75) · platform-api · 96 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/services/overview/PlatformOverviewServiceTest.java)

健康探测、并行采样、节点和命名空间汇总交织。可提取单集群统计及跨集群合计。

- **验证**　离线或命名空间统计失败的集群不计入应用和告警总量，保留现有并行采样方式。

### R01-19 外部客户端组装

[ExternalClientAssembler.assemble](../../platform-auth/src/main/java/com/coding/auth/service/ExternalClientAssembler.java#L77) · platform-auth · 91 行 · [测试参考](../../platform-auth/src/test/java/com/coding/auth/service/ClientAdminServiceTest.java#L112)

授权方式、回调地址、有效期、PKCE 和密钥复用共同影响客户端配置。可分组提取校验与凭据处理。

- **验证**　通过创建和更新入口核对公共客户端的 PKCE、机密客户端认证方式、既有摘要保留及新密钥仅返回一次。

### R01-20 DaemonSet 就绪判定

[DaemonSetReadiness.check](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/DaemonSetReadiness.java#L86) · k8s-server · 基线 91 行，当前 79 行 · [测试参考](../../k8s-server/src/test/java/com/coding/k8sserver/components/health/DaemonSetReadinessTest.java)

R01-03 收尾时，将就绪等待与运行期诊断共用的代码移入 `components.health`，提取[在线节点筛选](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/DaemonSetReadiness.java#L61)和[副本计数核对](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/DaemonSetReadiness.java#L74)。先检查控制器状态，仅在需要判断离线豁免时读取节点、修订版本和 Pod。本编号后续单独复核版本识别和 Pod 归属是否还需细分。

- **验证**　对比原已离线与新离线节点、同名节点 UID 变化、非当前版本的 Pod 和副本数不一致。

### R01-21 外部网关监听配置

[ComponentInstallController.externalGateway](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/ComponentInstallController.java#L324) · k8s-server · 基线 89 行，当前入口 7 行 · [测试参考](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L633)

R01-03 接入全部组件时已将监听处理移入 [IstioLifecycle.externalGateway](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/IstioLifecycle.java#L59)，端口、域名和 TLS 检查归入 [validateListeners](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/IstioLifecycle.java#L113)。两处分别为 42 行、46 行。本编号后续复核覆盖模式与合并模式是否还需细分。

- **验证**　核对重复监听器、HTTPS 透传拒绝、证书缺失和合并 Harbor 监听器时保留 Istio 配置。

### R01-22 告警渠道与投递

[AlertDispatchService.dispatch](../../platform-api/src/main/java/com/coding/platformapi/services/AlertDispatchService.java#L99) · platform-api · 87 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/services/AlertDispatchServiceTest.java)

异步分发同时处理过滤、渠道选择、跨租户检查、投递去重及分组。可分离渠道选择和批次构建。

- **验证**　核对停用渠道回退、跨租户隔离、无渠道不写失败记录、重复事件不重发。保留异步入口。

### R01-23 应用环境变量解析

[AppEnvResolver.resolve](../../platform-api/src/main/java/com/coding/platformapi/app/AppEnvResolver.java#L142) · platform-api · 84 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/app/AppEnvResolverTest.java)

变量校验、引用查找、Secret 直绑和隐藏变量复用共用循环。建议分离引用解析与注入项构建。

- **验证**　整段 Secret 引用直接绑定，拼接文本按 Secret 名和键复用隐藏变量。核对重名和解析失败的错误信息。

### R01-24 GPU 验收结果判定

[GpuValidationJobs.evaluate](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationJobs.java#L309) · k8s-server · 83 行 · [测试参考](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationJobsTest.java#L78)

身份、调度、镜像与计算证据都影响返回状态。建议提取各项判定，保留当前判断优先级。

- **验证**　覆盖身份不符、计算失败、缺少运行时组件、镜像摘要不符和 GPU 资源不足。不能仅凭 Job 完成判为成功。

## 可保留主体的映射与配置

### R01-25 投影卷字段转换

[WorkloadConverter.toProjectedSource](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/workload/WorkloadConverter.java#L1381) · k8s-core · 95 行 · 尚未找到直接覆盖该方法的专项测试

各类投影来源的可选字段映射集中可查。建议保留分支，只抽取重复的字段转换。

- **验证**　通过上层工作负载转换核对多来源顺序、可选布尔值、证书与令牌字段，以及未设置字段。

### R01-26 节点对象转换

[CoreV1NodeConverter.revert](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverter.java#L54) · k8s-core · 92 行 · [测试参考](../../k8s-core/src/test/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverterTest.java#L27)

主体按元数据、规格和状态映射 Node。保留现有组织方式，后续可按对象分段。

- **验证**　核对空字段、操作系统来源优先级、内外网 IP、容量和就绪状态。

### R01-27 中间件连接信息

[MiddlewareService.connection](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L677) · platform-api · 基线 88 行，当前 8 行 · [专项验证](backend-review-middleware.md#验证记录)

**已整改**　与 [R01-05](#r01-05-中间件创建与失败补偿) 合并实施。先校验实例归属，再由同一产品生成展示地址和应用注入使用的结构化连接。可暴露端点独立计算，列表展示的鉴权提醒不参与更新前校验。

### R01-28 OpenTelemetry 网关配置

[OtelObjects.gateway](../../platform-api/src/main/java/com/coding/platformapi/components/OtelObjects.java#L194) · platform-api · 87 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/components/OtelObjectsTest.java)

导出器和处理管道是同一份配置的不同部分。建议保留整体结构，有重复时再提取单个导出器。

- **验证**　对比日志开关与各 Tempo TLS 模式生成的配置，核对 Pod 身份匹配条件。

### R01-29 安装快照中的平台参数

[ComponentInstallService.snapshotWithPlatformInputs](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L413) · platform-api · 基线 86 行，当前 11 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3252)

R01-03 接入全部组件时已将各组件的回填字段交给对应处理器的 [writeSnapshot](../../platform-api/src/main/java/com/coding/platformapi/components/install/ComponentInstallHandler.java#L106)，公共方法仍按发布名保存 Chart 参数并写入 `__platform` 和镜像来源。本编号后续复核快照字段的兼容性。

- **验证**　核对镜像来源、存储逻辑桶名、HTTPS 开关和代理回填。确认证书与私钥不进入快照。

## 测试场景

### R01-30 GPU 配额生命周期

[GpuQuotaManagementTest.createsClassAndNativeQuotaThenReadsUsageEvenWhenSupplyDisappears](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaManagementTest.java#L28) · k8s-server · 104 行

测试把集群夹具、配额变更和使用量核对放在一起。建议提取重复的数据准备和断言，保留同一场景的连续操作。

- **验证**　保留容量不足、版本冲突、跨命名空间配额、修复及供给消失后的用量读取断言。

### R01-31 GPU 验收任务恢复与删除

[GpuValidationJobsTest.recoversTheSameAttemptAndUsesUidGuardedForegroundDeletion](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationJobsTest.java#L248) · k8s-server · 89 行

模拟 HTTP 服务占据较多篇幅。建议提取请求分发和响应构造，继续在一个用例内验证原任务恢复与清理。

- **验证**　保留同一次尝试只创建一个 Job、删除时校验原 UID 和前台删除的断言，确保模拟服务最终关闭。

## 独立风险

以下风险单独决定是否修复。除另有验证记录外，均为静态分析发现的可能路径。原 R01-F03 中间件台账问题移至 [R01-F05](#r01-f05-集群创建成功后平台可能误删实例台账)，其余原有编号不变。

### R01-F01 组件操作的终态可能被覆盖

关联 [R01-02](#r01-02-组件安装的异步执行与终态)。[超时清理](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L713)与[管理员中止](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L756)先查状态，再通过[仅按主键更新的 SQL](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml#L45)写入。如果两步之间[工作线程写入成功](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L636)，成功记录可能被改为 `UNKNOWN` 或 `CANCELED`。

- **待决定**　哪些状态允许被清理、中止或被迟到的执行结果更新。可按允许的前置状态更新，并检查实际影响行数。
- **验证**　在[原有中止和超时测试](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L2001)基础上，用同步信号控制读取与写回顺序，覆盖工作线程先完成和中止先完成两种情况。

### R01-F02 安装参数被拒绝后可能遗留存储凭据

关联 [R01-01](#r01-01-组件安装的参数准备与任务提交)。安装 Tempo 且使用平台对象存储时，[存储准备早于 ES 配置校验](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java#L89)。[存储准备](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java#L325)可能创建桶并[发放有效凭据](../../platform-api/src/main/java/com/coding/platformapi/services/ObjectStorageService.java#L283)。若开启日志且 ES Secret 不合规，申请会在[安装记录入库](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L389)前失败。

- **待决定**　能否先完成无外部写入的校验，再发放凭据。若后续步骤仍失败，需区分本次新增资源与原有资源，避免误删复用桶或吊销仍在使用的凭据。
- **验证**　组合[平台存储](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3204)和[无效 ES Secret](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L2140)两个场景，记录建桶、发放凭据和保存安装记录的调用次数。

### R01-F03 Harbor 公开读设置依赖历史安装地址

关联 [R01-02](#r01-02-组件安装的异步执行与终态)。**已在本地复现，暂不改代码。** Harbor 迁移未暂停时，安装流程先[设置公共项目的匿名拉取权限](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java#L165)，再[保存本次成功记录](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L571)。[地址查询](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborInstallLocator.java#L90)只读取[最近一次成功记录](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml#L90)。首次安装查不到记录时，[公开读设置直接返回](../../platform-api/src/main/java/com/coding/platformapi/services/HarborRegistryService.java#L158)，不会报错。若升级时更换了域名、端口或协议，仍会请求旧入口。

- **影响**　[租户同步](../../platform-api/src/main/java/com/coding/platformapi/services/HarborRegistryService.java#L219)会处理 `platform` 和启用的租户项目，[新建项目默认私有](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborAdminClient.java#L122)，不会补设公开读。[仓库浏览页的“公开读”标识](../../platform-api/src/main/java/com/coding/platformapi/services/RegistryService.java#L403)按预设名称生成，无法证明项目已存在或允许匿名拉取。即使安装显示成功，未配置拉取凭据的节点仍可能拉取失败。
- **复现**　使用实际的 `HarborRegistryService` 和 `HarborInstallLocator`，模拟历史记录、集群客户端、项目锁和 Harbor 管理接口。无成功记录时，设置公开读的请求为 0 次。有旧快照时，`platform` 和 6 个上游项目的 7 次请求全部指向旧入口。未连接真实 Harbor 或集群。
- **建议**　沿用[租户同步传入本次地址与协议的做法](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java#L614)，保留成功状态写入时机、迁移暂停判断和项目锁。只处理[约定的 7 个公共项目](../../platform-api/src/main/java/com/coding/platformapi/services/HarborRegistryService.java#L145)，不开放租户项目。另行决定设置失败时如何提示用户。
- **待验证**　覆盖首次安装、更换入口、迁移暂停和公开读设置失败。检查请求目标、项目范围和租户同步是否继续。在受控环境中用无凭据客户端拉取已存在的公共镜像，并确认私有租户镜像仍拒绝匿名拉取。

### R01-F04 Helm 临时文件可能清理不完整

关联 [R01-03](#r01-03-执行面逐个安装组件)。[写入 values 文件](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L407)先创建临时文件，再序列化并写入。如果任一步骤在文件创建后抛错，[调用方](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L223)尚未取得路径，[外层清理](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L152)无法删除它。

- **待决定**　创建方法负责返回路径前的失败清理，成功返回后沿用调用方清理。清理异常不能覆盖原始异常。
- **验证**　使用临时目录和模拟数据，分别触发序列化失败、写入失败、后续安装失败，核对残留文件及传播的异常。

<a id="r01-f03-集群创建成功后平台可能误删实例台账"></a>

### R01-F05 集群创建成功后平台可能误删实例台账

关联 [R01-05](#r01-05-中间件创建与失败补偿)。[调用集群和记录成功](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L528)共用异常处理。如果集群创建已成功，随后[更新操作记录](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L1198)抛错，补偿逻辑仍尝试软删除实例。若软删除成功，[列表查询](../../platform-data/src/main/resources/mapper/system/PlatformMiddlewareInstanceMapper.xml#L92)将不再显示该实例。

- **待决定**　区分明确创建失败、集群执行结果未知、集群已成功但本地记账失败。讨论后两种情况如何保留可核对的记录，以及重试前如何确认集群实际状态。
- **现状验证**　[操作记录写入失败](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java#L240)模拟集群创建成功后第一次更新操作记录抛错，原实现与重构后都尝试软删除并记录失败。同时复核[集群调用失败时保桶](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareServiceTest.java#L1184)和[台账插入失败时回收桶](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareServiceTest.java#L1354)。

### R01-F06 组件任务启动失败后可能持续占锁

关联 [R01-01](#r01-01-组件安装的参数准备与任务提交) 与 [R01-02](#r01-02-组件安装的异步执行与终态)。**已用本地测试复现两条异常路径，保留原有行为。** 本项关注任务启动阶段的异常，[R01-F01](#r01-f01-组件操作的终态可能被覆盖)关注多个写入方竞争终态。

| 触发条件 | 当前行为 | 回归用例 |
|---|---|---|
| [插入操作](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L389)后[提交任务](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L445)被拒绝 | 调用方收到 `RejectedExecutionException`，已插入 `PENDING`，没有下发和后续状态写入 | [关闭本用例的执行器再提交](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4258) |
| 工作线程[首次写入 RUNNING](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L539)抛出异常 | 写入在执行异常处理范围外，未进入权限复核或下发。服务未读取提交返回的 `Future`，没有再次尝试写入终态 | [首次更新抛错](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3637) |

若首次更新未落库，记录可能停留在 `PENDING`。[并发检查](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml#L109)会继续阻止同集群同组件的安装。按[操作 ID 轮询](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L728)只读取记录。超过 35 分钟后，需在[应用启动](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentOperationStaleMarker.java#L25)或[读取操作列表](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L783)时触发超时检查，符合条件的记录才改为 `UNKNOWN`。管理员也可在确认没有在途操作后[手动中止](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L756)。

- **待决定**　区分确定没有投递和数据库写入结果不明两种情况。讨论失败提示、脱敏日志、条件更新和更新影响行数，避免覆盖已经中止或完成的操作。
- **后续验证**　用真实数据库复核并发锁和事务提交时机，覆盖更新失败、补偿失败、管理员中止和重试竞争。本轮用模拟 Mapper 验证调用顺序与写入意图，未改变状态流转。

### R01-F07 组件安装成功后可能误报失败

关联 [R01-02](#r01-02-组件安装的异步执行与终态)。**已在重构前的 `840a2e61` 和当前工作区分别用模拟依赖复现，暂未改动业务逻辑。** 即使没有管理员中止或超时清理，单个工作线程也可能写出与执行面结果不符的状态。

执行面返回成功、安装后联动也已完成时，[保存成功记录](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L571)仍在安装流程的异常处理范围内。若 [Mapper 更新](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L636)抛出数据库异常，工作线程会[转入失败处理](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L579)，尝试把同一操作[写为 `FAILED`](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L671)，并跳过组件状态和集群能力刷新。

用 `metrics-server` 安装请求验证。每个场景只向模拟执行面下发一次，均返回成功。模拟 Mapper 依次写入 `PENDING`、`RUNNING`，再按下表模拟终态写入。抛错的写入均未生效。

| 写入条件 | 模拟记录最终状态 | 影响 |
|---|---|---|
| 正常写入 `SUCCESS` | `SUCCESS` | 安装结果与操作记录一致 |
| 写入 `SUCCESS` 抛错，随后写入 `FAILED` 成功 | `FAILED` | 用户看到安装失败，可能重复提交已经完成的安装 |
| 写入 `SUCCESS` 和随后的 `FAILED` 均抛错 | `RUNNING` | [并发检查](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml#L109)仍会阻止该集群同一组件的下一次安装 |

- **待决定**　区分安装执行失败与操作结果保存失败。保留执行面结果供核对，讨论如何重试保存、提示用户及恢复状态。结合 [R01-F01](#r01-f01-组件操作的终态可能被覆盖)确定允许更新的前置状态，避免迟到的写入覆盖已确认的终态。
- **后续验证**　将上述三种场景补成回归测试，断言下发次数、状态写入顺序和刷新行为。另用真实数据库核对提交后连接中断、[更新](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml#L45)影响行数为零及并发中止的情况。本次未连接真实集群或数据库。

### R01-F08 Milvus 建桶后准备失败可能遗留资源

**待办，优先级高。** 平台桶创建成功后，签发凭据或获取 S3 地址抛错时，调用方尚未拿到完整的存储信息，也还没有进入创建补偿的 try 块。桶及已发放的凭据可能遗留。自带 S3 不属于平台回收范围。

- **现状验证**　[存储准备](../../platform-api/src/main/java/com/coding/platformapi/middleware/MilvusProductHandler.java#L98)按建桶、签发凭据、读取地址的顺序执行。[两种失败路径](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java#L270)均未触发平台桶回收、写入实例或下发集群。
- **复现与决策**　分别模拟签发失败和读取地址失败，核对没有实例、操作记录或集群下发，记录实际遗留项。另行讨论如何跟踪本次新建的桶和凭据，避免误删既有数据。

### R01-F09 删除主资源异常后仍可能清理数据

**待办，优先级高。** Operator 实例删除主资源时和失败补偿共用忽略运行时异常的删除方法。如果主资源删除被拒或结果未知，流程仍可能继续。未保留数据卷时可能尝试清理 PVC、凭据和平台桶，平台还可能将实例软删除并记录成功。

- **现状验证**　[主资源删除](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/OperatorLifecycle.java#L164)调用[忽略异常的清理方法](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareResources.java#L72)。[模拟 Milvus 主资源删除返回 403](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/OperatorLifecycleTest.java#L211)后，保留卷时不删除卷和凭据，放弃保留时仍尝试两项清理。另见[API 收到明确失败时的行为](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java#L300)。
- **复现与决策**　区分已不存在、权限拒绝、结果未知和附属资源失败。分别模拟保留和不保留数据卷，核对后续调用及台账。另行决定哪些错误必须中止清理、哪些允许重试。

### R01-F10 Elasticsearch 仅开启 IK 时台账与集群可能不一致

**待办，优先级中。** 仅提交 IK 开关时，执行面按副本和资源字段判断是否更新主资源，可能跳过 IK 安装。调用正常返回后 API 仍会尝试记录已安装。

- **现状验证**　[规格变更判断](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/OperatorLifecycle.java#L153)未包含 IK。[执行面用例](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/ElasticsearchInstanceServiceTest.java#L246)确认未提交主资源变更，[平台用例](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java#L284)确认调用成功后仍写入标记。
- **复现与决策**　对比仅开启 IK、同时调整副本和不传 IK 三种请求，核对实际提交的 Pod 模板及配置快照。另行评估触发条件和已有实例的状态核对。

### R01-F11 Redis 集群配额预检可能少算从节点

**待办，优先级中。** Redis 集群创建的配额预检使用请求副本数，状态计算还会计入每个分片的从节点。三个分片、每个分片一个从节点时，前者按 3 个 Pod 估算，后者期望 6 个。

- **现状验证**　[预检估算](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareQuota.java#L50)和[期望副本数计算](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/RedisMiddlewareAdapter.java#L268)使用不同口径。[参数化用例](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MiddlewareInstanceServiceTest.java#L148)核对三个分片的预检结果仍为 3。[默认从节点用例](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/RedisMiddlewareAdapterTest.java#L166)核对期望 Pod 数为 6。
- **复现与决策**　以不同分片数、未填及显式指定从节点数验证预检和资源定义。另行确认估算规则与兼容性，避免在本次重构中改变准入结果。

## 决定与复测记录

每次讨论后按编号追加。决定保留或暂缓时写明依据，实施改动后补充验证命令、结果和未覆盖范围。

| 编号 | 决定与依据 | 实施范围 | 验证结果及遗留问题 |
|---|---|---|---|
| R01-01 | 主方法展示关键步骤，各组件独立解析表单，复用已有的配置转换与校验方法 | 仅重构 `ComponentInstallService.apply` 及其新增私有实现。原有异步执行逻辑保持不变 | JDK 21 语法树复核主方法为 57 行，本次变更的方法控制结构最多嵌套两层。测试过程见下文 |
| R01-02 | 异步任务按执行顺序分步处理，在调用处说明执行条件和失败影响 | 拆分 `ComponentInstallService.run`，保留工作线程身份、两次权限复核、异常处理和状态写入顺序 | 参数从 16 个减至 3 个，JDK 21 语法树复核主方法为 51 行，本次涉及的方法控制结构最多嵌套两层。见[异步执行的回归验证](#异步执行的回归验证) |
| R01-03 | 将执行批次与组件专项处理分开，先用 Prometheus 验证接口与执行顺序 | API 表单和异步步骤、执行面的批次安装与 Helm 成功后联动 | JDK 21 语法树复核入口由 198 行减至 7 行。本次修改的方法控制结构最多嵌套两层。见 [Prometheus 试点的回归验证](#prometheus-试点的回归验证) |
| R01-03 后续 | 将 Prometheus 试点扩大到其余 11 个安装配方 | 两侧均按 12 个组件编码分发。集群访问、权限复核、操作记录和批次清理由公共流程控制 | 见[全部组件的回归验证](#全部组件的回归验证) |
| R01-04 | 将镜像覆盖、勾选校验、补选服务和清单保留分开计算，保留共享计划入口 | 调整 `AppReleaseService.plan` 及其私有步骤，补充调用处说明和回归测试 | JDK 21 语法树复核主方法由 178 行降至 50 行，方法内控制结构由 4 层降至 2 层。见[应用发布计划的回归验证](#应用发布计划的回归验证) |
| R01-05、R01-27 | 同一产品的创建、连接和暴露规则一起维护，按执行方式复用流程 | 两侧实例操作、关联资源、产品装配和回归测试 | [专项验证记录](backend-review-middleware.md#验证记录)。R01-F05 和 R01-F08 至 R01-F11 仅记录现状，待单独处理 |
| R01-06 | 主方法保留执行分支和失败处理，两个事务分别在原步骤内完成 | 仅拆分 API 的 `NamespaceAllocationService.allocate`，保留审批入口、Mapper 和执行面协议 | JDK 21 语法树复核主方法由 123 行降至 37 行，控制结构由 3 层降至 1 层，私有步骤最多 2 层。见[命名空间分配的回归验证](#命名空间分配的回归验证) |

### 组件安装请求的回归验证

在仓库根目录对组件安装和直接调用方执行以下命令。

```shell
mvn -o -pl platform-api -am "-Dtest=ComponentInstallServiceTest,MonitoringStorageTest,ClusterComponentEndpointsTest,ComponentLifecycleEndpointsTest,ClusterOperationServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

- 原实现先运行 169 个用例，补充 4 个用例后在原实现上运行 173 个，再用相同用例验证重构后的实现。三轮失败、错误和跳过均为 0。
- 新增用例检查默认安装动作、同一主键的状态写入与下发顺序、存储类校验失败时不申请 Tempo 对象存储、Istio 重试不启用失败记录中的 HTTPS 设置，以及 Longhorn 卸载后重装时的磁盘和镜像来源。
- 最终版本在根目录执行 `mvn -o -fae test`，7 个后端模块共 4,218 个测试通过，其中 platform-api 2,417 个。失败、错误、跳过均为 0。
- 在上述定向命令中加入 `'-Djunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random'` 和 `'-Djunit.jupiter.execution.order.random.seed=840021'` 后再次运行。对比 Surefire 报告，5 个测试类的执行顺序均有变化，173 个用例清单一致，全部通过。
- 安装测试使用模拟 Mapper 与客户端，验证调用及快照内容。未连接真实集群、Helm、对象存储或 MySQL，未实测跨连接的事务可见性。

### 异步执行的回归验证

- 先在原实现上补充 13 个回归用例，沿用[组件安装请求的定向命令](#组件安装请求的回归验证)。原实现和重构后各执行 186 个用例，其中 `ComponentInstallServiceTest` 168 个。加入 `'-Djunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random'` 和 `'-Djunit.jupiter.execution.order.random.seed=840022'` 再次运行，5 个测试类内的顺序均有变化。三轮用例清单一致，失败、错误、跳过均为 0。
- 新用例覆盖准备凭据后撤权、Secret 写入失败、Longhorn 管理员校验、Harbor 迁移暂停及多项同步异常、网关与追踪联动、GPU 探测失败、结果截断和刷新失败。等待工作线程结束后核对调用顺序和实际写入次数。
- 在隔离的原实现副本中逐项模拟 13 种错误，新增用例均能检出对应错误。对比 20 个回归场景以及 Harbor 网关、租户同步和 GC 刷新的 27 种结果组合，重构前后各记录 841 次模拟依赖调用，核对调用顺序及参数。时间字段按是否写入比较，快照按 JSON 内容比较，结果一致。
- 在仓库根目录执行 `mvn -o -fae test`，7 个后端模块共 4,231 个测试通过，其中 platform-api 2,430 个。失败、错误、跳过均为 0。
- 本次使用模拟 Mapper 和客户端，未连接真实集群、Helm、对象存储或 MySQL。未验证跨连接事务可见性及终态并发覆盖。

### Prometheus 试点的回归验证

在仓库根目录执行以下定向测试，覆盖 [API 安装与快照](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3857)、[执行顺序与失败处理](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L775)、权限和通用组件逻辑。

```shell
mvn -o -fae -pl k8s-server,platform-api -am "-Dtest=ComponentInstallServiceTest,MonitoringStorageTest,ThanosRetentionTest,AlertGatewayTest,ComponentRecipeCatalogTest,ClusterComponentEndpointsTest,ComponentLifecycleEndpointsTest,ClusterOperationServiceTest,ComponentInstallControllerTest,LonghornLifecycleTest,ComponentReadinessTest,ChartImageOverlayTest,IstioMonitorsTest,BoundaryAuthorizationManagerTest,ResourceAccessResolverTest" "-Dsurefire.failIfNoSpecifiedTests=false" '-Djunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random' '-Djunit.jupiter.execution.order.random.seed=840023' test
```

- 原实现的 15 个定向测试类共 316 个用例。先补充 11 个用例，原实现和重构后各通过 327 个。后续补齐 Spring 装配、Longhorn 预检与卸载、通用模板和缺省组件编码等场景，最终为 335 个，API 244 个、执行面 91 个。对比常规与随机顺序运行的报告，用例清单一致，14 个含多个用例的测试类均改变了执行顺序。
- 另在本地隔离副本中使用原构造方式回放安装测试。除两端新增的 Spring 装配用例外，原实现通过 175 个 API 用例和 45 个执行面用例。逐项模拟 9 种逻辑错误，回归测试均能检出。
- 本地对照 52 个 API 场景和 46 个执行面场景。两版各记录 624 次 API 依赖调用和 252 次执行面依赖调用，顺序、参数、异常和结果一致。时间字段按是否写入比较，快照和临时参数按 JSON 内容比较，临时文件按使用次序区分。
- 使用 Spring 装配的 API 服务同时挂起 32 个模拟集群的安装任务，全部到达第一次权限复核后再一起放行。核对 64 次权限复核、16 份 Thanos 对象存储配置、32 个告警目标及各集群的指标标签和远程写入地址，未发现串用。
- 根目录执行 `mvn -o -fae test`，7 个后端模块共 4,250 个用例通过，其中 platform-api 2,438 个、k8s-server 1,007 个。定向和全量测试最终失败、错误、跳过均为 0。
- 安装流程使用模拟 Mapper、客户端、Helm 和本地 Kubernetes API 夹具。未向真实集群安装或卸载组件，未连接真实 MySQL、对象存储或告警网关。

### 全部组件的回归验证

本轮以 Prometheus 试点完成后的工作区为基线，新增 83 个用例，API 18 个、k8s-server 65 个。两侧分别校验 [API 处理器与配方目录](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4144)和[执行面生命周期注册表](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L931)。[InstallValuesTest](../../platform-api/src/test/java/com/coding/platformapi/components/install/InstallValuesTest.java) 覆盖两种集群画像下的发布顺序、版本、执行方式和占位符，[ComponentInstallEndpointTest](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallEndpointTest.java) 覆盖接口访问约束、错误响应和集群资源写入。

| 验证项 | 结果 |
|---|---|
| 定向回归 | 重构前先补 31 个用例，50 个测试类共 658 个用例通过。完成重构后共 52 个测试类、710 个用例，API 460 个，k8s-server 250 个。常规和随机顺序各通过一次，清单一致，44 个类的用例顺序发生变化。 |
| 根目录全量测试 | `mvn -o -fae test` 通过 7 个后端模块共 4,333 个用例，其中 API 2,456 个，k8s-server 1,072 个。全量和定向测试失败、错误及跳过均为 0。 |
| 接口和结构 | JDK 21 语法树对照 18 个执行面接口的映射、文档注解、入参、响应和首个集群访问检查，内容一致。扫描 49 个 Java 文件，本轮新增或修改的方法控制结构最大嵌套深度为 2。 |

在根目录用 PowerShell 复跑定向测试。第一次使用常规顺序，第二次固定随机种子。

```powershell
$tests = @(
    'ComponentInstallServiceTest,MonitoringStorageTest,ThanosRetentionTest,AlertGatewayTest'
    'ComponentRecipeCatalogTest,ClusterComponentEndpointsTest,ComponentLifecycleEndpointsTest'
    'ClusterOperationServiceTest,TempoTraceClientTest,TempoTraceClientSpringWiringTest'
    'HarborRegistryServiceTest,CsiNfsStorageClassCheckTest,ComponentFeatureGateTest'
    'ClusterComponentServiceTest,HarborInstallLocatorTest,K8sComponentClientTest,ValueTemplateTest'
    'OtelObjectsTest,IngressPortPoolTest,HboneWindowsTest,DeepMergeTest,ClusterComponentCatalogTest'
    'OtelInjectionTest,InstallValuesTest,ComponentInstallControllerTest,LonghornLifecycleTest'
    'ComponentReadinessTest,ChartImageOverlayTest,IstioMonitorsTest,BoundaryAuthorizationManagerTest'
    'ResourceAccessResolverTest,ThanosObjstoreObjectsTest,TempoObjstoreObjectsTest,SecretConsumersTest'
    'SeaweedSigV4Test,SeaweedS3ConfigObjectsTest,SeaweedAdminSecretObjectsTest,PlatformAlertingObjectsTest'
    'OtelTelemetryObjectsTest,OtelServiceMonitorObjectsTest,OtelEsSecretObjectsTest'
    'IstioGatewayCertificateTest,HarborSecretObjectsTest,HarborExternalSecretObjectsTest'
    'ExternalGatewayObjectsTest,ChartImageRenderGuardTest,ChartImageCatalogServiceTest'
    'TektonSchedulingProbeTest,GpuOperatorPreflightControllerTest,DaemonSetReadinessTest'
    'ComponentDiagnosticsTest,ComponentInstallEndpointTest'
) -join ','
mvn -o -fae -pl k8s-server,platform-api -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae -pl k8s-server,platform-api -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" `
    '-Djunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random' `
    '-Djunit.jupiter.execution.order.random.seed=840024' test
```

以下为本地隔离副本的补充对照，和 Maven 用例有重叠，不计入上表的测试总数。

- **行为对照**　用旧版和新版分别回放 API 192 个、批次执行 67 个、组件接口 44 个用例。每版记录 3,036 次模拟依赖调用和 248 次本地 Kubernetes API 请求，顺序和参数一致。另对照 98 个专项场景的返回值、异常和操作记录，未发现差异。时间戳只核对是否写入，快照和临时参数按 JSON 内容比较。
- **并发隔离**　用 Spring 装配的 API 同时提交 48 个模拟集群的任务，每个组件 4 个。等待所有任务到达首次权限复核后统一放行。每轮 96 次权限复核，逐项核对发起人身份、管理员限制、快照、下发目标及操作终态。旧版一轮与新版两轮结果一致。
- **离线渲染**　使用本机 Helm 4.2.0 和仓库中的 Chart，比较 23 种有效组件与画像组合、43 组发布。两版生成的 1,048 个资源条目的 API 版本、类型、命名空间及名称一致。41 组输出逐字节一致。对 Harbor 和管理集群 Prometheus 另行重复渲染，差异仅出现在 Harbor、Grafana 模板生成的凭据、证书及对应校验和，同一版本重复执行也有相同字段变化。
- **回归断言**　分别在临时副本中引入 26 种错误，均触发对应测试断言。覆盖 [Longhorn 节点补偿](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1209)、[GPU 实时复核](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1165)、[Istio 证书与监听同步](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L541)、[Harbor 提示顺序](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3714)和[已有凭据保护](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallEndpointTest.java#L143)等场景。

本轮没有连接真实集群执行安装、升级或卸载。集群访问、持久化、第三方服务与失败补偿使用模拟对象或本地夹具验证。R01-F01 至 R01-F04 的业务处理维持现状。

### 组件安装收尾复核

范围为 R01-01 至 R01-03。遵循[组件包划分](../standards/api.md#组件安装与健康检查)、[两层边界](../standards/java.md#组件生命周期的两层边界)和[注册验证](../standards/testing.md#组件安装回归)。

#### 目录和状态归属

- `controllers.cluster` 下的 26 个 Java 文件均为 Controller。组件端点继续声明访问边界、校验目标集群和探测范围，安装与诊断逻辑按职责迁出。
- `components.install` 接收 [ComponentReleaseInstaller](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java)、[LonghornLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornLifecycle.java)、[LonghornManagedRelease](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java) 和 [LonghornPreflight](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornPreflight.java)。原 `LonghornInstallLifecycle` 改为统一的生命周期入口。原来持有客户端和磁盘计划的 `LonghornLifecycle` 改为单次发布对象。保留标识校验仍在分发前执行，逐条权限复核通过后才创建发布对象。
- `components.health` 接收 [ComponentReadiness](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/ComponentReadiness.java)、[DaemonSetReadiness](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/DaemonSetReadiness.java)、[ComponentDiagnostics](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/ComponentDiagnostics.java) 和 [ComponentReplicas](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/ComponentReplicas.java)。等待和诊断共用离线节点与副本判定。前者每轮重取状态，后者只在单次诊断请求中缓存资源。
- 单元测试与包内实现同包。[健康端点测试](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentHealthControllerTest.java#L31)独立验证访问被拒、目标数量和可探测范围。迁移前后两个 Controller 的 19 个接口保留原来的声明、调用顺序和响应。

#### 业务调用层数

沿入口逐步核对。公共安装流程与组件生命周期通过明确的阶段输入、结果和失败契约交接，表中每个入口直接列出本流程的步骤。读表单、模板转换和独立校验不另计为编排。

| 公共入口 | 组件或发布入口 | 直接步骤与失败边界 |
|---|---|---|
| [R01-01 参数准备](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L118) | [OTel 存储准备](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java#L73) | 公共流程先校验新卷。组件核对存储设置、复用或新建桶、发放凭据，再校验 ES。租户选择只为创建新桶提供归属。原发证时机见 R01-F02。 |
| [R01-02 异步执行](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L537) | [Harbor 安装后联动](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java#L158) | 配置网关，迁移暂停时提前返回。正常路径依次设置公开读、同步租户、刷新垃圾回收计划。联动失败保留安装成功状态，原地址查询见 R01-F03。 |
| R01-02 异步执行 | [Istio 安装后联动](../../platform-api/src/main/java/com/coding/platformapi/components/install/IstioInstallHandler.java#L76) | 按需处理证书、下发网关、同步发生变化的监听器、应用追踪规则。HTTPS 网关写入失败阻断后续步骤。 |
| [R01-03 逐条执行](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L88) | [Longhorn 安装](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L194)和[卸载](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L360) | 公共层负责逐条授权、渲染和 Helm 预检。安装对象在同一个补偿范围内完成归属复核、标记节点、执行 Helm 和磁盘验收。卸载保留占用检查、删除确认和失败恢复。 |
| R01-03 单次预检 | [节点检查](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornPreflight.java#L132) | 批次按计划顺序汇总并发结果。单个节点检查负责准入、创建探测 Pod、等待本次 Pod 并在退出时清理。单个节点报错不丢弃其他节点的结果。 |
| R01-03 就绪等待 | [每轮检查](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/ComponentReadiness.java#L139) | 公共等待控制截止时间和中断。每轮按顺序核对资源，首个问题即停止本轮。403 立即返回，其余读取异常仍可重试。 |

#### 注册与异常验证

- [API 注册映射](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4232)从配方目录取编码，[执行面注册映射](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1280)使用独立清单。每侧 12 个用例核对实际 Bean 类型或标准实现的实例身份。Spring 装配测试不再显式补注册安装器及 Longhorn。迁移前仅扫描安装包时，Longhorn 的映射断言如期失败。
- [预检入口](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1065)和[标记补偿](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1209)通过本地 Kubernetes API 夹具验证请求和写入。保留临时 Pod 的身份检查、清理及已有节点标记，检查预检单独调用时不执行 Helm。
- R01-F06 保持原有状态写入和异常处理方式。对拒绝投递和首次写状态失败分别使用可重复的测试。

#### 收尾验证结果

本次在[上轮专项清单](#全部组件的回归验证)的 710 个用例上增加 37 个。API 增加 13 个，执行面增加 24 个。逐项对照测试名称，原有用例全部保留。迁入健康端点测试的用例按原名核对。

| 验证项 | 结果 |
|---|---|
| 专项回归 | 53 个测试类共 747 个用例，API 473 个、k8s-server 274 个。常规顺序和随机顺序均通过，清单一致。38 个顶层测试类至少有一组方法执行顺序发生变化。 |
| 根目录全量回归 | 7 个模块共 4,370 个用例，其中 API 2,469 个、k8s-server 1,096 个。全量和专项回归的失败、错误、跳过均为 0。 |
| 结构及接口 | 用 JDK 21 语法树检查 53 个相关 Java 文件的 696 个方法和构造器声明，控制结构最多两层，按项目口径最长 79 行。两个 Controller 的 19 个接口逐一比对，注解、签名及方法体一致。 |

在根目录用 PowerShell 复跑时，先使用[上轮脚本](#全部组件的回归验证)中声明 `$tests` 的部分构造列表，再加入独立的健康端点测试。

```powershell
$wrapupTests = "$tests,ComponentHealthControllerTest"
mvn -o -fae -pl k8s-server,platform-api -am "-Dtest=$wrapupTests" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae -pl k8s-server,platform-api -am "-Dtest=$wrapupTests" "-Dsurefire.failIfNoSpecifiedTests=false" `
    '-Djunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random' `
    '-Djunit.jupiter.execution.order.random.seed=840026' test
mvn -o -fae test
```

另在本地隔离副本中执行两项验证，结果不计入 Maven 用例总数。

- **行为对照**　用重构前后的执行面代码各回放 7 个测试类中的 150 个场景。初次对照时，两个并发节点读取请求的到达顺序不同，返回报告均按计划排序。[预检测试](../../k8s-server/src/test/java/com/coding/k8sserver/components/install/LonghornLifecycleTest.java#L77)改为让第二个节点先返回，连续单独执行 30 次均通过。再次回放时，每版 510 次 HTTP 请求、44 份请求体和 691 次模拟依赖调用的对照结果一致。
- **回归断言**　分别引入 14 种错误，均触发对应断言。覆盖注册错配、预检串行化、探测 Pod 身份和清理、就绪重试与中断、离线节点身份变化，以及吞掉投递异常和改变首次状态写入的异常处理等情形。

本轮使用本地 Kubernetes API 夹具及模拟依赖，未在真实集群执行安装、升级或卸载。[R01-F06](#r01-f06-组件任务启动失败后可能持续占锁) 的真实数据库并发与事务时机仍待单独验证。

### 应用发布计划的回归验证

在仓库根目录执行以下命令。前两次只运行应用、流水线自动部署和归档查询相关用例，第二次打乱方法执行顺序。最后运行全量测试。

```powershell
$tests = (Get-ChildItem -LiteralPath platform-api/src/test/java -Recurse -File -Filter '*Test.java' |
    Where-Object { $_.BaseName -match '^(App|PipelineAutoDeploy|ReleaseArtifactLookup)' } |
    Sort-Object -Property Name | Select-Object -ExpandProperty BaseName) -join ','
mvn -o -fae -pl platform-api -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae -pl platform-api -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" `
    '-Djunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random' `
    '-Djunit.jupiter.execution.order.random.seed=840027' test
mvn -o -fae test
```

- **先补回归**　35 个测试类原有 531 例。在旧实现上新增 19 例并加强 2 个既有用例的断言，`AppReleaseServiceTest` 由 101 例增至 120 例。覆盖[读取顺序和未选草稿](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L651)、[镜像覆盖目标](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L1340)、[自动部署兼容旧配置](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L470)、[补选顺序](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L674)、[清单复用与端口变化](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L714)、[灰度限制](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L2466)和[提交说明](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L310)。
- **执行结果**　补测后的旧实现、重构后和随机顺序各通过 550 例。全量 7 个模块共通过 4,389 例，其中 platform-api 2,488 例。最后校正两处注释，再次通过 550 例，发布服务及其测试的 9 个编译文件与全量测试时逐字节一致。各轮失败、错误、跳过均为 0。
- **结构复核**　用 JDK 21 语法树核对，扣除纯注释行后，`plan` 和新增的 12 个私有方法均不超过 50 行，控制结构最多两层。两个私有记录分别保存镜像覆盖结果和差异。其余 42 个原有方法及构造器的声明、注解和执行语句未变。原有 `preview`、`launch`、`liveStates` 中超过两层的控制结构不在本次拆分范围内。

以下对照在本地隔离副本中执行，未计入 Maven 用例数。

- **计划结果**　给新旧实现各输入相同的 2,181 组数据，包括 155 组自动部署。1,851 组返回计划，330 组抛出业务异常。逐项核对计划的 9 个字段、实际参与发布的服务、异常类型及错误码和消息，每版 10,136 次模拟读取的顺序和参数均一致。复制场景共用同一份带随机占位符的草稿，时间戳只核对是否赋值。
- **入口行为**　分别回放 120 个发布服务用例。每版记录 1,583 次模拟调用，顺序及核对的业务参数一致，包括 19 次渲染请求、各 54 次发布记录与执行记录插入、32 次按版本更新服务。JSON 按内容比较，保留服务集合不区分顺序。
- **回归断言**　在隔离副本中逐个引入 23 种错误，测试全部检出。覆盖颠倒复制绑定读取顺序、误用镜像覆盖后的草稿做自动部署校验、漏报补选、错误复用清单、多写一次草稿版本和改变提交顺序等情况。

发布计划对照使用模拟的 Mapper、集群客户端和构建归档，未向真实集群发布，也未验证真实数据库并发。

### 命名空间分配的回归验证

在仓库根目录执行以下命令。定向范围包括分配、审批、回收、租户授权、拉取凭据、执行面访问边界和 Mapper XML 绑定。

```powershell
$tests = 'Namespace*Test,RequestedNamespaceTest,RegistryPullSecretServiceTest,TenantCreationTest,TenantBusinessRbacTest,MapperXmlBindingTest,BoundaryAuthorizationManagerTest'
mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae test
mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" `
    '-Djunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random' `
    '-Djunit.jupiter.execution.order.random.seed=840006' test
```

- **基线**　旧实现先补 29 例，重构前后相同的 184 例全部通过。复核时再补[配额回调失败](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceAllocationServiceOneTenantTest.java#L303)和[授权提交前失败后重试](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceAllocationTransactionTest.java#L286)两例。用保存的旧实现和新实现分别回放分配服务的 39 例，全部通过。
- **事务**　[审批事务测试](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceAllocationTransactionTest.java#L173)通过 Spring 代理调用两个审批入口。外层审批回滚后分配仍生效。首次插入失败时不留占用记录，授权事务失败时保留首段记录并回写失败。初版测试在同一 MyBatis 会话中重复查询，改用独立连接核实已提交状态。
- **并发**　用同步信号控制[同名空间并发接管](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceAllocationTransactionTest.java#L335)和[重试接替](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceAllocationTransactionTest.java#L369)。旧版、新版各重复 30 轮，两种场景合计 120 次均通过。前者只有一方授权，后者先拒绝未超时的认领，再调整测试库时间戳模拟超时。新任务认领后，旧任务不能授权或改写新状态。
- **行为对照**　在隔离副本中回放 759 组输入，包括 252 组调用异常。两版均返回成功 179 次、抛出异常 580 次。将生成的 ID 和本轮时间戳按同一执行内的引用关系比对，每版 9,840 次模拟调用的顺序和参数、核对的返回字段、异常类型、业务码及消息一致。另对副本分别引入 15 种错误，测试均能检出，包括改变事务范围、忽略时间戳或 UID、误判条件更新结果。
- **测试结果**　扩展后的 23 个测试类共 186 例，正常顺序和打乱方法顺序各通过一次。全量 7 个模块共 4,520 例通过，失败、错误、跳过均为 0。按模块、类和用例名称与上轮全量报告比对，原有 4,489 例全部保留，新增 22 例单元测试和 9 例事务、并发测试。

事务和并发测试使用 H2 的 MySQL 兼容模式、Spring JDBC 事务管理器和实际分配 Mapper，集群与租户查询、Kubernetes 操作等使用替身。未在真实 MySQL 或 Kubernetes 集群验证。隔离回放、额外并发轮次和故障注入不计入 Maven 用例数。
