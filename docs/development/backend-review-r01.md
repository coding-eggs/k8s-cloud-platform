# R01 后端长方法逐项讨论清单

**复核结果**　R01-01 至 R01-29 已处理，其中 [R01-05 与 R01-27 合并为中间件重构专项](backend-review-middleware.md)。[两项 GPU 场景测试](#测试场景)保留原结构。[27 项独立风险](#独立风险)已分别修复，验证范围见[本轮复测](#独立风险复测)。

[返回后端复审总表](backend-review-c05dd292.md#r01r10-待复核项) · [方法拆分与嵌套](../standards/java.md#方法拆分与嵌套) · [测试与验证](../standards/testing.md)

## 讨论进度

| 编号 | 讨论范围 | 数量 | 初步建议 |
|---|---|---:|---|
| [R01-01 至 08](#优先讨论的业务流程) | 跨步骤的业务流程 | 8 | 优先梳理执行顺序与失败处理，再讨论拆分 |
| [R01-09 至 24](#可局部提取的逻辑) | 查询、校验、渲染及配置 | 16 | 按职责提取局部逻辑 |
| [R01-25 至 29](#可保留主体的映射与配置) | 字段映射与配置组装 | 5 | 倾向保留主体结构 |
| [R01-30 至 31](#测试场景) | GPU 测试 | 2 | 保留现有场景和断言，不因行数拆分 |
| [R01-F01 至 F27](#独立风险) | 复核时发现的潜在业务问题 | 27 | 已修复，保留逐项证据与测试入口 |

31 个方法包含 29 个生产方法和 2 个测试方法。独立风险单独计数，保留登记时的编号和复现依据。[决定与复测记录](#决定与复测记录)中的原始行数、测试数和行为对照对应各阶段的工作区。当前业务行为以[独立风险](#独立风险)中的修复结论为准。

### 复核口径

- 在 `840a2e61` 上用 JDK 21 语法树复扫 1,898 个 Java 文件。从第一条方法注解或声明算到结束大括号，包含空行，排除纯注释行。保留基线行数，源码链接随整改更新。
- 超过 80 行触发可读性复核。生产代码共 25 个文件、29 个方法，其中 platform-api 16 个、k8s-server 7 个、k8s-core 4 个、platform-auth 2 个。另有 k8s-server 测试方法 2 个。独立风险不计入方法数。
- 初次复核为静态分析。测试链接提供相关用例入口，实际执行情况见文末记录。总表 11–14 的表结构问题继续暂缓。

## 优先讨论的业务流程

### R01-01 组件安装的参数准备与任务提交

[ComponentInstallService.apply](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L145) · platform-api · 基线 265 行，R01 整改时 43 行 · [新增回归用例](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3768)

**已整改**　入口按组件编码选择处理器。按顺序完成表单解析、配置合并、存储检查、版本校验、模板渲染、镜像来源选择和任务提交。[R15](backend-review-c05dd292.md#r15-虚拟线程并发限制) 在版本校验通过后、准备 Tempo 存储前取得安装名额。GPU 复用仍直接返回。成功记录和重试基线分别使用，保留用于回填的快照和实际下发参数之间的差异。

先校验新卷再准备 Tempo 存储，先插入 `PENDING` 再携带身份投递任务。保留原事务边界，平台存储凭据延后到工作线程首次复核权限通过后发放。任务投递失败的处理见 [R01-F06](#r01-f06-组件任务启动失败后可能持续占锁)，发证和补偿规则见 [R01-F02](#r01-f02-安装参数被拒绝后可能遗留存储凭据)。[ReleaseSpec.withContractValues](../../platform-api/src/main/java/com/coding/platformapi/components/ReleaseSpec.java#L57) 只更新 Chart 参数，保留主发布、应用版本、占位符策略和清单执行方式。

讨论 Longhorn 卸载后的安装基线时提出的[组件卸载功能](backend-review-r17.md)已单列，操作风险、安装历史和后续开放范围按 R17-01 至 R17-06 跟踪。

### R01-02 组件安装的异步执行与终态

[ComponentInstallService.run](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L688) · platform-api · 基线 199 行，R01 整改时 30 行 · [原有撤权测试](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L1126) · [新增回归用例](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3897)

**已整改**　主方法直接列出两次权限复核、凭据准备、整批下发、成功后联动、终态写入和刷新步骤。[InstallTask](../../platform-api/src/main/java/com/coding/platformapi/components/install/InstallTask.java) 保存操作标识、集群、组件、动作和发布列表。发起人令牌单独传递，队列中只保存 Tempo 桶的绑定与 Secret 引用，任务摘要只显示操作 ID。

- 准备 Secret 前和提交 release 前分别复核权限。API 侧拒绝时标记整批未执行，第二次拒绝时可能已经写入 Secret。执行面返回部分跳过时按实际明细区分取消和失败。
- 告警联动失败、已配置 HTTPS 的 Istio 网关下发失败会使操作失败。ServiceMonitor、Telemetry 和 Harbor 的后置联动失败保留安装成功状态。Harbor 迁移暂停时仍可合并 HTTPS 监听器，跳过依赖 Core 的操作。
- 先写入终态，再独立刷新组件状态和集群能力。按前置状态写入并核对影响行数，见 [R01-F01](#r01-f01-组件操作的终态可能被覆盖)。首次写入 `RUNNING` 失败时的行为见 [R01-F06](#r01-f06-组件任务启动失败后可能持续占锁)。安装成功后保存终态失败的行为见 [R01-F07](#r01-f07-组件安装成功后可能误报失败)。

Harbor 首次安装和更换入口时的公开读问题已修复，见 [R01-F03](#r01-f03-harbor-公开读设置依赖历史安装地址)。公开读只针对约定的公共项目。

### R01-03 执行面逐个安装组件

[ComponentInstallController.apply](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/ComponentInstallController.java#L134) · k8s-server · 198 行 → 7 行 · [批次执行](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L92) · [撤权用例](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L179)

**已整改**　入口保留 `PLATFORM` 边界和集群访问校验。[ComponentReleaseInstaller](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L92) 的批次方法共 58 行，负责发布身份检查、逐条复核权限、执行和结果汇总。[清单模式](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L243)写入资源并等待 CRD，[Helm 模式](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L268)保留预检、就绪等待和成功后的联动。

Prometheus 试点完成后，其余 11 个组件均已接入。Spring 在两个模块中分别按组件编码选择实现。没有额外步骤的组件单独注册编码，共用标准实现。下表按安装配方统计，Thanos 和 Tempo 分别随 Prometheus 和 OTel 下发。

- **API**　[ComponentInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/ComponentInstallHandler.java) 定义表单和异步步骤。处理器单例只保留依赖与配置，表单、凭据和执行结果按操作隔离。共享模板仍支持 `${thanos.receive.url}`，只有实际引用时才检查占位符是否为空。
- **执行面**　[ComponentLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentLifecycle.java) 定义实时预检、首次引导判断和单条发布的专项操作。所有请求都先核对 Longhorn 和 GPU 的保留标识。未指定或不认识的组件编码仍可走普通 Chart 流程，不能借此跳过保留标识检查。
- **中止与清理**　撤权时保留已完成结果，当前及后续项记为 `SKIPPED`。普通失败记下当前项后停止。每条发布结束时清理已取得路径的临时文件，写入失败时由创建方清理，见 [R01-F04](#r01-f04-helm-临时文件可能清理不完整)。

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
| `csi-driver-nfs` | [CsiNfsInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/CsiNfsInstallHandler.java) | [CsiNfsLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/CsiNfsLifecycle.java) | API 用实时 StorageClass 检查 NFS 参数与回收策略，卸载还需检查卷、挂载和共享快照。 |
| `metrics-server` | [MetricsServerInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/MetricsServerInstallHandler.java) | [MetricsServerLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/MetricsServerLifecycle.java) | 使用配方参数与通用安装流程。[R17-05](backend-review-r17.md#r17-05-metrics-server-试点) 新增固定发布卸载、资源归属和 HPA 检查。 |
| `cert-manager` | [CertManagerInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/CertManagerInstallHandler.java) | [CertManagerLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/CertManagerLifecycle.java) | 使用通用安装流程，卸载检查签发、CA 注入和 OTel 依赖。 |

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

五项业务修复分别见 [R01-F05](#r01-f05-集群创建成功后平台可能误删实例台账) 和 [R01-F08 至 F11](#r01-f08-milvus-建桶后准备失败可能遗留资源)。

### R01-06 命名空间分配与并发重试

[NamespaceAllocationService.allocate](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceAllocationService.java#L194) · platform-api · 基线 123 行，当前 37 行 · [回归验证](#命名空间分配的回归验证)

**已整改**　主方法保留新建、已生效审批提前返回和重试认领三个分支。九个私有方法分别处理原分配匹配、台账准备、手动校验、审批准备、首次插入、UID 绑定与复核、资源初始化、授权生效和失败记录。

- **审批**　两个审批入口继续以 `NOT_SUPPORTED` 挂起外层事务。先确认空间 UID，有 GPU 配额回调时先执行回调，再判断已生效的申请是否直接返回。手动重试不能走这个提前返回分支。
- **事务**　[首次插入](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceAllocationService.java#L343)按集群锁、CA 存储检查、租户锁、写入分配记录的顺序执行。初始化资源后，[授权事务](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceAllocationService.java#L393)锁定分配，复核状态、本轮时间戳、台账和集群 UID，再补标签、绑定角色、下发拉取凭据并写入 `ACTIVE`。数据库回滚不撤销已执行的集群操作。
- **重试**　[原条件更新](../../platform-data/src/main/resources/mapper/auth/PlatformTenantNamespaceMapper.xml#L216)只允许认领失败或执行超过十分钟的分配。插入或认领成功后才允许回写失败。绑定 UID 和写入终态沿用同一个 `attemptAt`，旧任务失去执行权后不能覆盖新任务。

### R01-07 命名空间回收状态流转

[NamespaceRecoveryWorker.advance](../../k8s-server/src/main/java/com/coding/k8sserver/services/NamespaceRecoveryWorker.java#L135) · k8s-server · 基线 116 行，当前 69 行 · [回归测试](../../k8s-server/src/test/java/com/coding/k8sserver/services/NamespaceRecoveryWorkerTest.java#L113)

**已整改**　保留原有状态分发、归属校验、撤权和发起删除的分支。仅将恢复和删除后清账提取为同类私有方法。定时任务和手动重试仍由 `process` 按原事务边界锁定分配记录。

- **过期与停用**　请求删除租户 RoleBinding 后结束本轮，后续确认绑定消失才能标记过期或停用工作负载。
- **[恢复](../../k8s-server/src/main/java/com/coding/k8sserver/services/NamespaceRecoveryWorker.java#L245)**　解除回收配额后返回。后续确认配额消失才恢复本次分配暂停的定时任务，重新核对或补建绑定后写入 `ACTIVE`。
- **[删除后清账](../../k8s-server/src/main/java/com/coding/k8sserver/services/NamespaceRecoveryWorker.java#L216)**　集群仍在删除时保留台账。仅在删除任务确认空间消失、唯一归属和阻塞项复核通过后清理关联数据，最后删除分配记录。

### R01-08 命名空间申请提交

[NamespaceRequestService.submit](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L150) · platform-api · 基线 110 行，当前 42 行 · [校验和幂等](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTest.java) · [事务与并发](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTransactionTest.java)

**已整改**　`submit` 保留原有 `@Transactional`、身份回填、申请 ID 生成、首次查重、期限检查和写入。所有锁和写入仍在同一事务内。审批和执行流程未调整。

- **重提**　首次查重命中后核对申请内容，仅相同申请直接返回。未命中且有来源时，[锁定原申请](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L203)，核对租户、申请人、原状态和类型，再校验本次申请类型。
- **开通**　[检查名称和集群](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L222)并查询 GPU 选项后才锁定启用的集群。锁内再次核对名称占用，同 ID 的在途申请还需比较内容。其他同名申请或已有分配仍报冲突。
- **扩容与续期**　[核对原分配归属](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L255)后回填实际集群、空间和原期限。扩容要求分配生效且未过期，续期要求原期限存在且新期限更晚。
- **配额与落库**　[处理配额](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L275)时先检查提交格式，再处理 GPU 快照和普通配额。保留单项、空列表与非空列表的存储差异。仅在插入抛出 `DuplicateKeyException` 时按 ID 加锁复查，查不到记录或租户、申请人不符时原样抛出异常，记录归属一致时继续核对申请内容。

持锁范围和提交标识的修复分别见 [R01-F12](#r01-f12-开通申请持有集群行锁期间查询-gpu-选项) 和 [R01-F13](#r01-f13-同一提交标识修改内容后重试仍可能返回成功)。

## 可局部提取的逻辑

### R01-09 网格拓扑查询

[MetricsService.meshTopology](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java#L471) · platform-api · 基线 128 行，当前 21 行 · [拓扑聚合与降级](../../platform-api/src/test/java/com/coding/platformapi/services/MeshTopologyServiceTest.java) · [查询模板](../../platform-api/src/test/java/com/coding/platformapi/metrics/MeshTopologyQueryTest.java)

**已整改**　入口校验集群、确定时间窗，直接调用六个私有方法，完成查询、按有向端点聚合、组装边和节点。私有记录 `TopologyQueries` 只保存六组已完成的样本。保留接口和租户分配边界，查询时限与采集状态按独立风险结论处理。

- **并发与权限**　[并发查询](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java#L505)使用独立的有界线程池，通过 `DelegatingSecurityContextRunnable` 传递当前身份。指定命名空间时，四条边指标要求源、目标同时匹配。哨兵和 waypoint 名单不附加此过滤，六路仍由客户端统一应用[租户两端分配范围](../../platform-api/src/main/java/com/coding/platformapi/metrics/TenantMetricScope.java#L45)。
- **失败处理**　六路查询共享截止时间。请求总量、5xx 或采集状态查询失败时向外传播异常。P95、L4 或 waypoint 名单查询失败时各自记录告警，分别保留空延迟、仅返回 L7 边或不标记中转连接。
- **聚合与构图**　[请求、错误与字节速率](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java#L563)按同向端点累加，[P95](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java#L577)保留最后一个有效值。先生成 L7 边并合并同向 L4 字节数，再补充其余 L4 边。反向调用独立，节点按首次出现的顺序去重。

采集提示和慢查询的修复分别见 [R01-F14](#r01-f14-租户仅有-l4-流量时可能被提示未采集) 和 [R01-F15](#r01-f15-慢查询可能占用公共线程池并拖慢拓扑响应)。

### R01-10 组件探测

[ClusterComponentService.probe](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L474) · platform-api · 基线 123 行，当前 24 行 · [组件状态与功能回归](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java)

**已整改**　[组装探测任务](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L516)时，为每个候选绑定自己的结果处理规则。仍然只发起[一次批量请求](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L545)，按照[执行面返回顺序](../../k8s-core/src/main/java/com/coding/k8score/operations/core/WorkloadProbeOperations.java#L58)逐项消费结果，移除并行维护的组件编码列表、下标和分段偏移量。相同命名空间和资源类型的候选分别保留。

- **缺项与失败**　空项占用原来的位置。响应提前结束时，剩余目标继续按各自规则处理。[主体候选](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L565)缺项先记为读取失败，再按可信命中、读取失败、明确未命中的顺序合并。401 原样抛出，避免将单次身份异常写入共享缓存。其他整批异常仍逐目标记录失败。
- **功能与告警**　[必需依赖](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L579)保留首个阻断原因，[节点覆盖](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L591)读取失败时忽略。按集群画像过滤后，[逐组件合并提示](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L606)，Calico 只参考命中位置的节点代理。最后从操作记录恢复表单参数。

多个候选混合返回和并发刷新分别见 [R01-F16](#r01-f16-多个候选均未命中时可能把探测失败判为未安装) 和 [R01-F17](#r01-f17-并发刷新时旧探测结果可能覆盖新缓存)。

### R01-11 流水线渲染

[PipelineRenderer.render](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineRenderer.java#L134) · k8s-core · 基线 114 行，当前 30 行 · [图校验与执行策略](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRendererTest.java#L193) · [序列化结果](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRenderYamlTest.java)

**已整改**　入口依次检查节点、连线、环和普通任务数量，整张画布共用一次渲染时间。逐节点调用现有实现，组装内联任务、绑定工作区、应用运行策略，最后按普通任务与收尾任务分别输出。

- **节点输出**　[Git](../../k8s-core/src/main/java/com/coding/k8score/pipeline/nodes/GitCloneNode.java#L172) 声明 `git-commit`，[镜像推送](../../k8s-core/src/main/java/com/coding/k8score/pipeline/nodes/ImagePushNode.java#L266) 依次声明 `image-ref` 和 `image-digest`。公共渲染器直接使用 [RenderedStep](../../k8s-core/src/main/java/com/coding/k8score/pipeline/RenderedStep.java#L15) 返回的结果，其他节点沿用原构造器，未声明输出时省略 `results`。
- **工作区**　[声明与绑定](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineRenderer.java#L243)共用同一份任务工作区列表。每个任务挂载共享目录和自身所需的额外目录，流水线按首次使用顺序去重。实际 PVC、Secret 和缓存降级仍由 [PipelineRunOperations](../../k8s-core/src/main/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperations.java#L623) 处理。
- **运行控制**　[普通与收尾任务](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineRenderer.java#L259)均校验 `onError`。普通任务的 `runAfter` 按连线首次出现顺序去重，收尾任务禁止连线，只按收尾时机设置 `when`。

四项修复包括[匿名 Git 连接](#r01-f18-选择匿名-git-连接后可能在克隆前失败)、[同一仓库主机的多个账号](#r01-f19-同一镜像仓库主机的多个账号可能互相覆盖)、[节点 ID 校验](#r01-f20-保存与运行对节点-id-的校验不一致)和[环路提示](#r01-f21-环检测提示可能指向未参与环路的节点)。

### R01-12 卷来源参数校验

[AppServiceDesired.normalizeVolumeSource](../../platform-api/src/main/java/com/coding/platformapi/app/AppServiceDesired.java#L791) · platform-api · 基线 111 行，当前 94 行 · [卷来源回归](../../platform-api/src/test/java/com/coding/platformapi/app/AppServiceDesiredTest.java#L527)

**保留主体**　各卷类型的专属规则留在原 `switch` 中。ConfigMap、Secret 和 PVC 共用资源引用校验，投影卷和 Downward API 共用非空列表检查及默认文件权限转换。

### R01-13 应用清单渲染

[AppRenderService.render](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java#L69) · k8s-server · 基线 111 行，当前 26 行 · [应用清单渲染的回归验证](#应用清单渲染的回归验证)

**已整改**　入口保留节点循环和原异常边界。每个请求单独保存 GPU 额度、已见对象、清单原文、对象引用和问题列表。正式发布使用[第一个阻断错误](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseExecutor.java#L318)，因此保留问题的收集顺序。

- **逐节点渲染**　[组装参数并校验调度策略](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java#L104)后才写入临时文件。Helm 返回失败时继续下一节点，运行时异常中止后续渲染。已取得路径的文件在每次调用结束时清理。
- **本次发布**　[新资源](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java#L146)核对资源标识和显式命名空间，再按类型和名称去重。GPU 汇总和静态检查只处理本次渲染的对象。
- **局部发布**　[合并线上清单](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java#L180)保留原文和节点标记。只有对应的 Deployment 或 StatefulSet 才能确认服务已保留。执行面仍[单独核对旧资源](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppApplyService.java#L68)，不重复下发。

三项修复分别见[临时文件清理](#r01-f04-helm-临时文件可能清理不完整)、[单节点清单截断](#r01-f22-应用渲染可能截断单节点清单)和[异常文档被跳过](#r01-f23-异常文档可能在静态检查前被跳过)。

### R01-14 应用晋级计划

[AppPromotionPlan.build](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java#L71) · platform-api · 基线 108 行，当前 75 行 · [应用晋级计划的回归验证](#应用晋级计划的回归验证)

**已整改**　保留服务遍历、镜像选择、草稿补丁和依赖合并，只提取两个步骤。[预览明细](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java#L158)按来源与目标线上配置计算缺失变量。[绑定校验](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java#L181)按变量名匹配声明类型和规整结果，保留首次绑定及提交顺序。类型不符时保留预览并报告问题，配置校验抛出业务异常时跳过当前服务的快照和草稿更新。

四项修复分别见[未选服务的发布范围](#r01-f24-未选服务仍参与晋级发布)、[草稿合并冲突](#r01-f25-晋级补入的变量可能与目标草稿冲突)、[历史端口兼容](#r01-f26-补充变量时可能拒绝原有-nodeport)和[仅构建来源变化](#r01-f27-仅构建来源变化也可能触发晋级)。

### R01-15 默认认证过滤器链

[SecurityConfig.defaultSecurityFilterChain](../../platform-auth/src/main/java/com/coding/auth/config/SecurityConfig.java#L83) · platform-auth · 基线 103 行，当前 97 行 · [会话回归测试](../../platform-auth/src/test/java/com/coding/auth/config/SessionCookieRegressionTest.java#L98)

**保留配置链**　连续阅读过滤器顺序、各类请求分流和失效回调更方便。上轮仅修复失效会话的 Cookie 清理。浏览器跳转前按应用路径清除 `SESSION`，并发会话过期复用已执行的登出处理，保留有效会话中的原始请求。

### R01-16 容器终端连接

[PodExecWebSocketHandler.connect](../../k8s-server/src/main/java/com/coding/k8sserver/components/PodExecWebSocketHandler.java#L164) · k8s-server · 基线 101 行，当前 51 行 · [容器终端的回归验证](#容器终端的回归验证)

**结构调整**　提取请求解析、路由身份校验、交互 Shell 和文件下载。主流程保留执行连接登记、初始尺寸同步和退出回调注册的先后顺序。租户与管理员凭据选择、bash 回退到 sh、下载路径作为独立参数以及标准错误隔离保持原有行为。

**五项风险已修复**

1. 初始尺寸同步、退出回调注册或就绪帧发送失败时，立即回收执行连接，审计保留 `FAILED`。权限拒绝仍记为 `DENIED`。
2. 错误帧使用固定提示或平台预定义文案。[API 中继](../../platform-api/src/main/java/com/coding/platformapi/components/PodExecRelayHandler.java)转发关闭码时移除对端的关闭原因，避免将异常详情给浏览器。
3. 交互输出跨多次写入保留不完整的 UTF-8 字节，进程退出时完成解码。下载仍按原始字节分块编码。
4. 进程退出后先发送剩余输出和退出帧，再关闭执行连接和 WebSocket。浏览器断开、撤权或服务关闭后，迟到的退出回调不重复清理。
5. [前端](../../platform-web/src/components/PodTerminal.vue#L160)收到执行面的 `ready` 后才同步最新尺寸并开放输入。心跳不能延长就绪等待时间。对旧页面提前发来的消息，中继仅在本次连接内按序暂存，最多 16 帧、共 16,384 个字符，超限断开。

如需分批发布，先完成 k8s-server 更新，再更新 platform-api，最后更新 platform-web。旧执行面不会发送 `ready`，新中继与页面依赖该通知。文件下载不使用就绪帧。

### R01-17 快照读取验证

[SnapshotAutomationOperations.verify](../../k8s-core/src/main/java/com/coding/k8score/operations/snapshot/SnapshotAutomationOperations.java#L137) · k8s-core · 基线 99 行，当前 12 行 · [快照读取的回归验证](#快照读取的回归验证)

**结构调整**　入口按顺序校验源快照、准备验证 PVC、准备读取 Pod、判定读取结果。保留创建前记录列表版本、按 UID 或创建回执恢复、超时后仅观察已有资源的流程。[调度任务](../../k8s-server/src/main/java/com/coding/k8sserver/services/SnapshotAutomationWorker.java#L98)保留原有事务、加锁顺序和权限复查。清理时先确认原命名空间及资源归属，等 Pod 消失后再删除 PVC。

**三项风险已修复**

1. 即使已经取得 Pod 的 UID，判定成功前也要核对实际挂载和读取命令。目标必须是本次恢复卷，卷声明和挂载点均为只读，挂载路径为 `/restore`，不允许子目录挂载。只有 `reader` 以预定命令退出且退出码为 0、Pod 为 `Succeeded` 才判成功。验证范围限于列出恢复卷根目录，未校验文件内容。
2. 确认归属后，验证 PVC 为 `Lost` 时立即失败并进入清理，不再创建读取 Pod。`Pending` 或尚无状态的卷仍可启动消费者，保留 `WaitForFirstConsumer` 延迟绑定。
3. 运行记录、[历史查询](../../platform-api/src/main/java/com/coding/platformapi/services/SnapshotAutomationService.java#L133)和[失败通知](../../platform-api/src/main/java/com/coding/platformapi/services/SnapshotFailureNotifier.java#L33)共用[快照任务提示](../../platform-common/src/main/java/com/coding/common/models/k8s/SnapshotRunMessages.java)。保留已识别的等待原因、数字退出码和清理状态，过滤集群、存储驱动和通知渠道的异常原文。查询和发送通知时兼容旧记录，不批量回写历史数据。

### R01-18 平台概览汇总

[PlatformOverviewService.overview](../../platform-api/src/main/java/com/coding/platformapi/services/overview/PlatformOverviewService.java#L75) · platform-api · 基线 96 行，当前 48 行 · [平台与集群概览的回归验证](#平台与集群概览的回归验证)

**结构和并发**　入口启动异步平台服务探活，在原请求线程按启用集群的顺序调用 `collectCluster` 和 `ClusterTotals.include`。采样结束后在同一线程分别统计应用、告警，组装响应时等待探活结果。保留默认异步执行器、集群采样顺序和调用者身份，合计仅在本次请求内使用。

**四项风险已修复**

1. 中间件按命名空间归类一次，总数和定位明细共用同一批分组。查询失败、出现 `UNKNOWN` 或实例无法定位到命名空间时，仅排除该集群的中间件。[响应](../../platform-api/src/main/java/com/coding/platformapi/models/overview/PlatformOverviewView.java)通过 `clusters.middlewareUnavailableNames` 标出集群名称，[平台总览](../../platform-web/src/views/overview/PlatformOverview.vue)提示影响范围。全部缺数显示「—」，确认没有实例显示 0。
2. [执行面](../../k8s-core/src/main/java/com/coding/k8score/operations/core/ClusterAggregationOperations.java#L173)增加一次集群级 Namespace 列表查询，将没有资源的空间补成零值行，保留已观察到的资源。完整采样由固定 9 次变为 10 次列表查询，另有原有版本查询。平台和[集群概览](../../platform-api/src/main/java/com/coding/platformapi/services/overview/ScopeSummaryService.java#L74)共用[分类规则](../../platform-api/src/main/java/com/coding/platformapi/services/overview/NamespaceCategory.java)，系统空间优先，其他空间按所属集群的分配记录归类。
3. [集群快照](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterService.java#L344)入缓存前核对数量、空间名与切片。[读取统计行](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceStatService.java#L114)时逐键核对归属，再[校验整批名单](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceStatMerge.java#L48)。缺行、重复、错名或读取失败时，平台总览排除该集群及其应用和告警，集群概览保留独立信息，租户概览仍按空间报告错误。
4. 应用与告警只查询采样完整的集群。任一集群的该项查询失败时舍弃该项部分结果，受影响的卡片显示「—」并提示，保留其他独立统计。

### R01-19 外部客户端组装

[ExternalClientAssembler.assemble](../../platform-auth/src/main/java/com/coding/auth/service/ExternalClientAssembler.java#L102) · platform-auth · 基线 91 行，当前 45 行 · [外部客户端的回归验证](#外部客户端的回归验证)

**组装顺序**　入口直接处理授权方式、认证方式、范围与回调、令牌时长、客户端配置、签名、加密和客户端密钥。签名与加密各自决定密钥能否复用。复杂调用前说明所用的历史配置和变更条件。[管理服务](../../platform-auth/src/main/java/com/coding/auth/service/ClientAdminService.java#L88)仍负责加载和保存记录。内置客户端仍只允许更新登录回调、登出回调和访问令牌时长。

**六项风险已修复**

1. 复用客户端密钥摘要时一并保留过期时间，改名不能恢复已过期的密钥。主动重置仍生成新密钥并移除旧期限，停用 Basic 和 Post 后不保留旧摘要或期限。
2. [认证方式](../../platform-auth/src/main/java/com/coding/auth/client/ClientAdminRequest.java)在新建时省略才取默认值，编辑时省略沿用原值。机密客户端提交空集合或仅提交 `none` 时拒绝保存，避免自动开启 Basic 并生成密钥。
3. 编辑时沿用现有令牌和客户端扩展配置，保留授权码与设备码时长、令牌格式和刷新令牌复用策略。[表单](../../platform-web/src/components/oauthclient/clientForm.ts)只回传改过的外部客户端时长，未改动的时长保留原有精度。
4. 公共客户端从仅会话续期改为支持授权码时，未指定 PKCE 默认开启，显式关闭仍会被拒绝。连续打开[编辑抽屉](../../platform-web/src/components/oauthclient/OAuthClientForm.vue)也按本次客户端回显，未启用授权码时服务端仍存为关闭。
5. 只有新建时主动切换类型才筛选授权项，编辑回显保留库中已有的历史授权项。移除并保存后，不能重新添加目录外的值。
6. 私钥认证和非对称 JWE 共用 JWK Set 地址。更新时省略或传 `null` 保留，显式空白表示清除。仍有任一用途时拒绝清空，表单在停用最后一项用途时才主动清除。

**补测后修复**　[授权方式复选框](../../platform-web/src/components/oauthclient/OAuthClientForm.vue#L65)在授权码和设备码都被取消后，[自动取消刷新令牌](../../platform-web/src/components/oauthclient/clientForm.ts#L60)并提示一次。仍有任一项时保留刷新令牌，重新勾选前置授权时不自动恢复。回显不修改原记录，旧配置中的刷新令牌可以手动取消。授权方式为空或刷新令牌缺少前置授权时，页面在提交前提示，AUTH 校验规则保持不变。

### R01-20 DaemonSet 就绪判定

[DaemonSetReadiness.check](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/DaemonSetReadiness.java#L88) · k8s-server · 基线 91 行，当前 80 行 · [测试参考](../../k8s-server/src/test/java/com/coding/k8sserver/components/health/DaemonSetReadinessTest.java)

R01-03 收尾时，将就绪等待与运行期诊断共用的代码移入 `components.health`，提取[在线节点筛选](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/DaemonSetReadiness.java#L61)和[副本计数核对](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/DaemonSetReadiness.java#L74)。此次保留 `check()` 的主体结构和 Pod 遍历，安装验收与运行期诊断共用 [OnDelete 判断](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/ComponentReplicas.java#L69)。

**已修复的业务风险**

1. `OnDelete` 不再等待旧 Pod 自动替换，仍检查控制器代次、调度状态、可用性和离线节点身份。
2. 期望节点数为零时，先确认没有误调度的 Pod 且当前调度数为零，再直接通过。
3. 滚动更新需要豁免离线副本且仍有可用副本时，即使控制器上报全部更新，也要按修订记录核对在线 Pod。版本无法确认时继续等待，读取被拒时沿用原有权限提示。全部可用、全离线和 `OnDelete` 均不额外读取修订记录。

### R01-21 外部网关监听配置

[ComponentInstallController.externalGateway](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/ComponentInstallController.java#L340) · k8s-server · 基线 89 行，当前入口 7 行 · [批次预检测试](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L654) · [监听合并和冲突重试](../../k8s-server/src/test/java/com/coding/k8sserver/components/install/IstioLifecycleTest.java)

`istio-gateway` Chart 创建入口 Service 和工作负载。平台由 Istio 维护 `istio-system/external-gateway`，Harbor 只在 HTTPS 路由模式下使用专用监听。保留原安装分发和 Helm 发布顺序，复用既有的 `preflight` 钩子。两个组件通过[同一套规则](../../platform-common/src/main/java/com/coding/common/models/k8s/GatewayListenerRules.java#L28)预检，由[执行面](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ExternalGatewayReconciler.java#L73)读取最新网关并提交。

**已修复的业务风险**

1. **监听归属**　Istio 端口表不能声明 `harbor-https`。Harbor 只能合并指定域名、HTTPS 443 和同命名空间 `harbor-tls` 的监听。现有网关缺少平台管理标记或同名监听不符合约定时拒绝接管。
2. **合并冲突**　先拒绝空项、重名和非法 TLS 设置，再检查[合并后的监听](../../k8s-server/src/main/java/com/coding/k8sserver/components/ExternalGatewayObjects.java#L94)。限制最多 64 条，检查端口、协议、域名和 TCP 直通冲突。保留 TCP 和 UDP 同端口、默认 TLS 透传与指定域名 HTTPS 共用 443。
3. **端口不一致**　[表单](../../platform-web/src/utils/istioPorts.ts)和 [API](../../platform-api/src/main/java/com/coding/platformapi/components/install/GatewayValues.java#L39)按实际目标端口校验。仅 Service 可用命名端口。启用监听时，填写的 `targetPort` 必须是有效数字，省略时取 `port`。发布前用 Istio 计划值或 Harbor 所依赖的现有 Service 核对 TCP 443 到 443 的映射，提交时再查一次。
4. **旧监听残留**　Harbor 退出 HTTPS 路由后清理自己的监听，保留其他监听、应用 HTTPS 设置、端口池授权和证书 Secret。Istio 全选「仅 Service」时，启用应用端口池或应用 HTTPS 会阻止提交。两者均停用时显式回收 Istio 监听，保留 Harbor。只有平台网关没有剩余监听且无需保留应用入口时，才带版本条件删除 Gateway。普通空列表不触发删除。
5. **故障不可见**　[Istio](../../platform-api/src/main/java/com/coding/platformapi/components/install/IstioInstallHandler.java#L238) 未启用应用 HTTPS 时，网关未下发保留成功状态并写入操作提示，继续处理追踪。显式配置或继承应用 HTTPS 时仍按失败处理。[Harbor](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java#L615) 网关同步失败保留安装成功，使用固定提示，不拼接上游错误正文。
6. **并发覆盖**　首次 SSA 指定版本 `0`。更新带 UID 和 `resourceVersion`，删除带版本前提。遇到 409 或首次创建时仅版本字段冲突的 422，重新读取、合并并校验，含首次最多 3 次。权限拒绝和其他参数错误不重试。

### R01-22 告警渠道与投递

[AlertDispatchService.dispatch](../../platform-api/src/main/java/com/coding/platformapi/services/AlertDispatchService.java#L69) · platform-api · 基线 87 行，当前 22 行 · [分发测试](../../platform-api/src/test/java/com/coding/platformapi/services/AlertDispatchServiceTest.java) · [投递并发与真实 SQL](../../platform-api/src/test/java/com/coding/platformapi/services/AlertDeliveryConcurrencyTest.java)

保留原异步入口、四线程执行器和 webhook 入库响应。分发服务筛选事件、选择渠道、批量解析来源并按租户和邮箱分组。[投递服务](../../platform-api/src/main/java/com/coding/platformapi/notify/AlertDeliveryService.java#L95)负责领取、发送和结果写回。Watchdog 和无主键事件不发送。停用或跨租户的绑定回退租户默认及全局默认，所有渠道均不可用时不创建失败记录。

**已修复的业务风险**

1. **同名表达式**　按命名空间、`platform_rule` 和告警名匹配 [PromQL](../../platform-api/src/main/java/com/coding/platformapi/notify/AlertNotifyContextService.java#L100)。缺少规则注解时要求空间内名称唯一。上游有警告、未返回完整列表或来源不唯一时保留通知，省略无法确定的表达式。
2. **异常隔离**　单条绑定读取、领取或结果写入异常不阻断其他告警。已成功发送时只补写数据库一次，结果写入不触发再次发送。
3. **触发和恢复顺序**　同一事件共用[分布式锁](distributed-lock.md#告警触发恢复与中断检查)。[领取和发送前检查](../../platform-data/src/main/resources/mapper/alert/AlertDeliveryMapper.xml#L24)限定集群、事件和当前状态。最多尝试三次，退避一秒、五秒，重试前复核渠道和告警。原唯一键保持不变。
4. **邮箱兜底**　先核对成员资格和账号状态，再依次选择指定用户、租户管理员和平台管理员。每个账号只接受一个语法有效的邮箱，同一级有可用邮箱时只跳过无效地址。无当前归属的历史事件不使用新租户的收件人。
5. **同名规则绑定**　缺少 CR 注解时同一租户和空间只反查一次。同一 CR 的多个组仍可定位绑定，多个 CR 同名时回退管理员。
6. **超时记录**　启动后每分钟检查超过五分钟的 `PENDING`，跳过仍持锁的任务。无法确认外部结果时标记 `UNKNOWN`，在列表和详情显示“结果未知”，不自动补发。
7. **诊断信息**　日志保留异常类型和定位信息，投递失败写入固定提示。查询时同样过滤旧记录中的 SMTP 原文，不迁移存量数据。

### R01-23 应用环境变量解析

[AppEnvResolver.resolve](../../platform-api/src/main/java/com/coding/platformapi/app/AppEnvResolver.java#L215) · platform-api · 基线 84 行，当前 42 行 · [解析回归](../../platform-api/src/test/java/com/coding/platformapi/app/AppEnvResolverTest.java#L166) · [发布预检](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleasePipelineTest.java#L123) · [清单解析](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppWorkloadChartRenderTest.java#L127)

按行校验名称、来源和引用，查找完本行全部字段后再生成注入项。`ReferenceMatch` 同时保存原文区间和字段值，移除了两组列表按下标配对的逻辑。整段凭据直接绑定 Secret，拼接凭据按 `SecretRef` 的名称和键在单个节点内复用。失败行不占隐藏变量编号，重复名称和字段错误仍按原顺序报告。稳定版和灰度版各自从 `_REF_0` 开始。

**已修复的业务风险**

1. **YAML 类型转换**　[Deployment](../../k8s-server/src/main/resources/charts/app/workload/1.0.0/chart/templates/deployment.yaml#L95) 和 [StatefulSet](../../k8s-server/src/main/resources/charts/app/workload/1.0.0/chart/templates/statefulset.yaml#L86) 对环境变量名、ConfigMap 和 Secret 的名称及键加引号。`ON`、`NULL`、`no` 和 `001` 经 Helm 渲染和清单解析后仍是原字符串。
2. **凭据前的美元符号**　[生成隐藏引用前](../../platform-api/src/main/java/com/coding/platformapi/app/AppEnvResolver.java#L374)只转义会干扰它的单个 `$` 和未闭合的 `$(`。保留原有 `$(NAME)`、已成对的 `$$`、普通 ConfigMap 值和草稿原文。处理规则与 [Kubernetes 的变量展开实现](https://github.com/kubernetes/kubernetes/blob/v1.35.0/third_party/forked/golang/expansion/expand.go#L35-L96) 对照。
3. **保留变量名**　[保存及晋级补入](../../platform-api/src/main/java/com/coding/platformapi/app/AppServiceDesired.java#L368)和发布时共同拒绝 `_REF_` 前缀，仍按大小写区分，`_ref_0` 可用。
4. **异常历史快照**　[预检和渲染](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleasePipeline.java#L443)均检查列表结构、行内容和引用。未知类型、残缺引用、缺少 Secret 名或键都会报错，回滚在写入草稿和发布记录前中止。保留未声明类型的旧文本行及自动识别引用的行为。
5. **配置文件字段限制**　[保存](../../platform-api/src/main/java/com/coding/platformapi/app/AppEnvResolver.java#L126)和[发布](../../platform-api/src/main/java/com/coding/platformapi/app/AppEnvResolver.java#L89)共用 `host`、`port`、`address`、`url` 白名单。内置用户名仍可用于环境变量，禁止通过配置文件引用。任何一处解析失败都不返回部分文件内容。

### R01-24 GPU 验收结果判定

[GpuValidationJobs.evaluate](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationJobs.java#L403) · k8s-server · 基线 83 行，当前 22 行 · [判定回归](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationEvaluationTest.java#L31) · [归档回归](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationWorkerTest.java#L283)

主流程按 Job 与 Pod 身份、实际节点、失败、完成、未结束的顺序判定。观测时复用已核对的探针模板。`ProbeState` 汇总同次观测的状态，`ProbeEvidence` 按字段名读取七段协议，去掉 Java 端的数组下标。保留原 Job 清单、探针命令、配置指纹和数据库结构。

**已修复的业务风险**

1. **日志读取失败**　[终止日志](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationJobs.java#L195)暂不可读时保留证据和原 Job、Pod UID。重试前及日志读回后核对 Pod 身份，拒绝同名替换。[原任务确认释放](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationWorker.java#L169)后才允许其他组继续。同组仍等待归档，原日志无法恢复时不自动删除。
2. **异常探针输出**　[解析终止消息](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationJobs.java#L710)时核对版本、字段数、UUID、型号、显存、CUDA 版本、校验和与驱动。证据异常或设备不符判受阻。设备吻合且有效数值与预期不同才判计算未通过。保留显存原有的整数取整范围。
3. **退出码 41 误判**　[计算失败判定](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationJobs.java#L501)要求 Job 失败、Pod 失败、实际节点匹配、真实镜像 ID 属于该架构的固定清单或配置摘要。证据不足时禁止把环境问题报成计算失败。
4. **错误重选节点**　[调度原因](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationJobs.java#L579)精确匹配目标资源，排除同名前缀和混合冲突。通用 DRA 分配失败还需[本轮盘点](../../platform-common/src/main/java/com/coding/common/models/k8s/gpu/GpuValidationGroups.java#L217)确认原节点及原规格可调度且无余量。保留最多三次自动重试。
5. **已调度误报运行中**　[容器状态](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationJobs.java#L550)区分等待启动、实际运行、退出后等待 Job 终态和启动失败。[查询结果](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationWorker.java#L464)展示实际进度，数据库继续用 `RUNNING` 保留执行名额。
6. **原始诊断外露**　[验收提示](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationMessages.java#L113)只保留已知类别、固定短提示及必要状态码。旧记录在读取时过滤，不改写存量数据。完整探针日志仍由原有授权接口单独读取。

## 可保留主体的映射与配置

### R01-25 投影卷字段转换

[WorkloadConverter.toProjectedSource](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/workload/WorkloadConverter.java#L1389) · k8s-core · 基线 95 行，当前 60 行 · [六种来源往返测试](../../k8s-core/src/test/java/com/coding/k8score/converter/impl/workload/WorkloadConverterProjectedTest.java#L24) · [写入校验](../../platform-api/src/test/java/com/coding/platformapi/services/validation/ProjectedVolumeValidatorTest.java#L72)

**已整改**　保留六种来源的并列分支，只单独提取[集群信任根](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/workload/WorkloadConverter.java#L1457)和[Pod 证书](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/workload/WorkloadConverter.java#L1479)的字段转换。来源顺序、同类型多条配置、显式 `false`、零权限、资源单位和未填写字段继续按原规则处理。保留已有模板中令牌字段的转换能力，[执行面](../../k8s-server/src/main/java/com/coding/k8sserver/services/BusinessPodPolicy.java#L73)仍禁止普通业务投射 ServiceAccount 令牌并检查 Secret 用途。

**已修复的业务风险**

1. **来源缺失或多选**　[工作负载创建和更新](../../platform-api/src/main/java/com/coding/platformapi/services/validation/WorkloadValidator.java#L54)、[GPU 预览](../../platform-api/src/main/java/com/coding/platformapi/services/WorkloadGpuService.java#L38)、[应用保存](../../platform-api/src/main/java/com/coding/platformapi/app/AppServiceDesired.java#L781)和[快照发布](../../platform-api/src/main/java/com/coding/platformapi/app/AppScheduling.java#L177)共用[来源校验](../../platform-api/src/main/java/com/coding/platformapi/services/validation/ProjectedVolumeValidator.java#L80)。每行选择一种来源，检查空行、空文件项、键名和 Downward API 字段引用。未列出键的 ConfigMap、Secret 仍投影全部键。[没有文件的 Downward API 来源](../../platform-api/src/test/java/com/coding/platformapi/app/AppSchedulingTest.java#L164)保留原有位置。
2. **信任根匹配范围变化**　`name` 和 `signerName` 二选一，标签条件只用于签名者。按 [Kubernetes 信任根字段定义](https://github.com/kubernetes/kubernetes/blob/v1.36.0/staging/src/k8s.io/api/core/v1/types.go#L1862-L1887)，省略选择器不匹配任何信任根，显式 `{}` 匹配该签名者的全部信任根。[表单](../../platform-web/src/components/workload/ProjectedSourcesEditor.vue#L92)、[工作负载写回](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/workload/WorkloadConverter.java#L1465)和[应用清单](../../platform-api/src/main/java/com/coding/platformapi/app/AppScheduling.java#L293)保留区别，[条件校验](../../platform-api/src/main/java/com/coding/platformapi/services/validation/ProjectedVolumeValidator.java#L143)阻止错误表达式被清理成空选择器。
3. **证书配置与文件冲突**　按 [Kubernetes 投影校验](https://github.com/kubernetes/kubernetes/blob/v1.36.0/pkg/apis/core/validation/validation.go#L1203-L1279)检查[证书签名者、密钥类型和输出文件](../../platform-api/src/main/java/com/coding/platformapi/services/validation/ProjectedVolumeValidator.java#L207)。证书包、私钥和证书链至少填写一个路径，允许分别指定。[同卷显式路径](../../platform-api/src/main/java/com/coding/platformapi/services/validation/ProjectedVolumeValidator.java#L237)须为相对路径，检查越界、重复、等价路径和文件与目录冲突。不同卷互不影响，不查询集群来推测未列出的键名。
4. **文件权限误写**　投影卷默认权限与 ConfigMap、Secret、Downward API 文件权限只接受十进制整数 0–511，`420` 对应八进制 `0644`。[表单](../../platform-web/src/utils/workloadSubmit.ts#L31)提示越界，[请求绑定](../../platform-common/src/main/java/com/coding/common/models/k8s/ProjectedVolumeDeserializer.java#L28)和[保存与发布](../../platform-api/src/main/java/com/coding/platformapi/services/validation/ProjectedVolumeValidator.java#L227)拒绝字符串、小数及溢出值，避免取整、丢弃或自动改写成最大权限。其他卷的绑定与存储规则保持不变。

### R01-26 节点对象转换

[CoreV1NodeConverter.revert](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverter.java#L57) · k8s-core · 基线 92 行，当前 20 行 · [转换测试](../../k8s-core/src/test/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverterTest.java#L113) · [地址与就绪状态测试](../../k8s-core/src/test/java/com/coding/k8score/operations/core/CoreV1NodeAddressesTest.java#L49)

**已整改**　按元数据、规格、系统信息、资源和状态条件分段。[GPU 标签](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/NodeGpuInventory.java#L14)仍只提供发现与归属线索，整卡供给仍由现有设备切片和供给规则判定。详情保留最后一条 Ready 的原始状态，缺失时保持空值。[租户直连](../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1NodeOperations.java#L132)只返回名称、内网 IP、外网 IP 和就绪标记，后者仅在最后一条 Ready 为 `True` 时为真。

**已修复的五项直接风险**

1. **Pod 网段缺失**　[读取节点规格](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverter.java#L101)时过滤空网段，按上报顺序拼接 `podCIDRs`。没有可用项时回退到 `podCIDR`，都没有时返回空值。两个字段均来自 [NodeSpec](https://kubernetes.io/docs/reference/kubernetes-api/cluster-resources/node-v1/)。
2. **Pod 上限误读或中断请求**　[上限换算](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverter.java#L163)读取完整 Quantity。允许能精确表示为非负长整数的值，保留零。若不是整数、为负数、格式错误或越界，仅将该上限标为未知，其他字段照常返回。
3. **空项中断转换**　缺标签时按空标签处理。[批量读取](../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1NodeOperations.java#L85)在 GPU 发现前排除空节点，读取污点、地址、状态条件时仅跳过空项，保留有效项顺序。缺失的调度开关和 Ready 不补默认值。
4. **双栈选址不一致**　详情和直连共用[地址选择规则](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/NodeAddresses.java#L20)。内外网分别优先选 IPv4，其次选 IPv6，同地址族取最后一个有效 IP。[拼接端口](../../platform-web/src/utils/ipUtil.ts#L8)时才为 IPv6 加一层方括号，NodePort 保留原有就绪与外网优先顺序。
5. **空系统标签阻止回退**　`kubernetes.io/os` 非空白时优先采用，否则使用[节点报告的操作系统](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverter.java#L130)。不改动可用运行时、Ready 和封锁状态的判定条件。

**已修复的三个关联问题**

1. **标签或污点被误清、时间丢失**　[更新请求](../../platform-api/src/main/java/com/coding/platformapi/models/NodeLabelTaintRequest.java#L16)中省略字段或传 `null` 保留原值，空对象或空数组清空对应字段。[执行层](../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1NodeOperations.java#L223)在同一次编辑中匹配键、值和作用方式，未改动的污点保留 `timeAdded`。未填值与表单空串等价，新增或修改的条目不继承旧时间。写入列表中含空项时拒绝整次请求。
2. **节点 Pod 内存统计偏差**　[请求量和限制量](../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1NodeOperations.java#L433)统一按 Quantity 换算字节，区分 `1G` 和 `1Gi`，正数有不足一字节的部分时向上取整。CPU 和设备请求统计保持原口径。
3. **保存后丢失观测数据**　[节点详情页](../../platform-web/src/views/NodeDetailView.vue#L244)保存成功后重读同一目标的完整详情和 Pod 统计，保留设备切片和遥测。切换节点或集群后忽略旧提交的响应。写入失败保留表单，重读失败显示加载失败，不重复提交。

### R01-27 中间件连接信息

[MiddlewareService.connection](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java#L677) · platform-api · 基线 88 行，当前 8 行 · [专项验证](backend-review-middleware.md#验证记录)

**已整改**　与 [R01-05](#r01-05-中间件创建与失败补偿) 合并实施。先校验实例归属，再由同一产品生成展示地址和应用注入使用的结构化连接。可暴露端点独立计算，列表展示的鉴权提醒不参与更新前校验。

### R01-28 OpenTelemetry 网关配置

[OtelObjects.gateway](../../platform-api/src/main/java/com/coding/platformapi/components/OtelObjects.java#L209) · platform-api · 基线 87 行，当前 47 行 · [配置测试](../../platform-api/src/test/java/com/coding/platformapi/components/OtelObjectsTest.java) · [表单与回放测试](../../platform-api/src/test/java/com/coding/platformapi/components/install/OtelInstallHandlerTest.java)

**已整改**　保留网关配置主体，分别生成 Tempo、Elasticsearch 导出器和共用处理器。链路与日志继续依次执行 `memory_limiter → resource → k8sattributes → batch`。两次 Operator 发布之间仅管理集群安装 Tempo，七份附加资源只在第二次下发。

1. **ES 证书开关未生效**　[渲染第二次发布](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelValues.java#L94)时直接传递布尔值，`false` 启用[证书校验](../../platform-api/src/main/java/com/coding/platformapi/components/OtelObjects.java#L277)，`true` 跳过。与 Tempo TLS 模式、对象存储证书开关相互独立。旧快照缺少该字段时，编辑回填与升级沿用原有自签证书行为。
2. **导出地址校验不足**　[校验实际使用的地址](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java#L428)。Tempo 使用带端口的主机名、IPv4 或方括号 IPv6。启用日志时，ES 需要 HTTP(S) 服务地址，允许代理路径和默认端口。拒绝内嵌用户信息、查询串和片段，错误消息不回显地址。无效 ES 地址和 Secret 引用在申请对象存储前拒绝，见 [R01-F02](#r01-f02-安装参数被拒绝后可能遗留存储凭据)。
3. **网关请求量超过上限**　[合并表单、历史和默认值](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java#L255)后沿用原有格式限制，再通过 `K8sQuantity.compare` 分别比较 CPU 与内存。允许等量的不同单位，原单位保留到发布清单。
4. **仅追踪探针仍发送日志**　用 [Operator 0.161.0 默认版本](https://github.com/open-telemetry/opentelemetry-operator/blob/v0.161.0/versions.txt#L17-L25)的 Java、Python 探针在本机复现。仅追踪模板显式设置 `OTEL_LOGS_EXPORTER=none`，另外两种模板保留 `otlp`。追踪搭配文件日志时，日志仍由 sidecar 采集。
5. **自报名称干扰元数据回填**　[Collector 0.161.0](https://github.com/open-telemetry/opentelemetry-collector-contrib/blob/v0.161.0/processor/k8sattributesprocessor/processor.go#L315-L320) 保留已有的非空属性。[网关](../../platform-api/src/main/java/com/coding/platformapi/components/OtelObjects.java#L291)在关联前额外删除自报的 Pod、Deployment、StatefulSet、DaemonSet、Job 和 Node 名称。保留 Pod UID，同时核对连接来源，租户分配标识仍从匹配到的命名空间标签读取。未匹配时不使用自报名称补缺。

### R01-29 安装快照中的平台参数

[ComponentInstallService.snapshotWithPlatformInputs](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L550) · platform-api · 基线 86 行，R01 整改时 11 行 · [测试参考](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L3593)

**已处理**　保留 R01-03 的组件处理器和 [writeSnapshot](../../platform-api/src/main/java/com/coding/platformapi/components/install/ComponentInstallHandler.java#L123)。直接修复以下配置问题。

1. **Tempo 桶归属与桶名**　[表单](../../platform-api/src/main/java/com/coding/platformapi/models/TempoStorageConfig.java#L44)与平台快照统一使用 `bucketName`。平台存储填写逻辑名，外部存储填写实际桶名。平台另存租户及桶 ID，[重放](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java#L350)时核对集群、租户、桶 ID、全名和状态。原桶失效时停止操作，禁止自动改绑或新建。Helm 仍使用实际桶名。
2. **地址携带凭据**　[拒绝地址中的账号口令、查询串和片段](../../platform-api/src/main/java/com/coding/platformapi/components/install/InstallSupport.java#L31)，覆盖 Harbor 代理、Tempo 对象存储、关闭日志时保留的 ES 地址、Thanos 存储及接收地址、SeaweedFS S3 入口。错误消息不回显原值。
3. **Harbor 代理**　按字段保留省略的值。显式清空时覆盖 Chart 参数中的历史代理，只调整端口时保留独立设置的 HTTP 和 HTTPS 地址。
4. **升级与重试**　[组件表单](../../platform-web/src/components/cluster/ClusterComponentsPanel.vue#L727)优先回填已选值，使用仍在候选列表中的告警网关。普通组件保留已选择的镜像来源，Harbor 和自举组件仍使用官方镜像。[Istio HTTPS](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L729) 只从成功记录回填，失败后需要重新选择。

## 测试场景

### R01-30 GPU 配额生命周期

[GpuQuotaManagementTest.createsClassAndNativeQuotaThenReadsUsageEvenWhenSupplyDisappears](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaManagementTest.java#L28) · k8s-server · 104 行

**保留原结构**　按同一操作序列验证配额变更和用量，不单独拆分测试夹具。

- **验证**　保留容量不足、版本冲突、跨命名空间配额、修复及供给消失后的用量读取断言。

### R01-31 GPU 验收任务恢复与删除

[GpuValidationJobsTest.recoversTheSameAttemptAndUsesUidGuardedForegroundDeletion](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationJobsTest.java#L279) · k8s-server · 89 行

**保留原结构**　模拟 HTTP 服务与恢复和删除断言共同说明一次验收尝试，不单独拆分。

- **验证**　保留同一次尝试只创建一个 Job、删除时校验原 UID 和前台删除的断言，确保模拟服务最终关闭。

## 独立风险

27 项均已处理。每项先列当前行为、实现与测试，再保留原复核时的现象供对照。最初归入 R01-F03 的中间件台账问题已移至 [R01-F05](#r01-f05-集群创建成功后平台可能误删实例台账)。本轮没有变更数据库结构或迁移存量数据。

### R01-F01 组件操作的终态可能被覆盖

**已修复**　只有 `PENDING` 能转为 `RUNNING`，只有 `RUNNING` 能转为 `SUCCESS`。失败、中止、超时只处理仍在等待或执行的记录。抢占失败不下发，管理员中止未命中会提示刷新，超时统计只计算实际更新行数。中止仍仅释放平台锁，不能终止已发出的 Helm 命令。

- **实现**　[PlatformComponentOperationMapper.xml](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml)、[ComponentInstallService](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)
- **验证**　[ComponentOperationTransitionTest](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentOperationTransitionTest.java)、[ComponentInstallServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

关联 [R01-02](#r01-02-组件安装的异步执行与终态)。[超时清理](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)与[管理员中止](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)先查状态，再通过[仅按主键更新的 SQL](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml)写入。如果两步之间[工作线程写入成功](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)，成功记录可能被改为 `UNKNOWN` 或 `CANCELED`。

</details>

### R01-F02 安装参数被拒绝后可能遗留存储凭据

**已修复**　先校验 Tempo、ES、网关资源和存储归属。表单与任务只携带桶绑定及 Secret 引用，操作入库、任务启动且首次权限复核通过后才签发凭据。新密钥读取、匹配或记账失败时尝试吊销本次未交付的凭据。已登记的桶不因后续安装失败自动删除，已向执行面交付或结果不明的凭据不自动吊销。

- **实现**　[OtelInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java)、[ObjectStorageService](../../platform-api/src/main/java/com/coding/platformapi/services/ObjectStorageService.java)
- **验证**　[ComponentInstallServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java)、[ObjectStorageServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ObjectStorageServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

关联 [R01-01](#r01-01-组件安装的参数准备与任务提交) 与 [R01-28](#r01-28-opentelemetry-网关配置)。R01-28 已提前校验 ES，其余发证时机在此次修复中调整。

- **复现与处理**　管理集群使用平台对象存储，选用已有桶并提交其他命名空间的 ES Secret。旧流程先读取 S3 地址、查桶并发证，再因 Secret 命名空间错误退出。现在[校验 ES](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java)通过后才访问存储。[回归测试](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java)覆盖无效 Tempo、ES 地址、ES Secret 和两种资源超限，确认均无对象存储调用、操作记录插入和安装下发。

</details>

### R01-F03 Harbor 公开读设置依赖历史安装地址

**已修复**　首次安装与更换域名、端口或协议都使用本次安装入口。只对 `platform` 和六个预设上游项目设置公开读，租户项目沿用原权限。迁移暂停时仍跳过依赖 Core 的操作。公开读设置失败会在成功记录中追加脱敏提示，并继续后续同步。

- **实现**　[HarborInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java)、[HarborRegistryService](../../platform-api/src/main/java/com/coding/platformapi/services/HarborRegistryService.java)
- **验证**　[HarborRegistryServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/HarborRegistryServiceTest.java)、[ComponentInstallServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

关联 [R01-02](#r01-02-组件安装的异步执行与终态)。Harbor 迁移未暂停时，安装流程先[设置公共项目的匿名拉取权限](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java)，再[保存本次成功记录](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)。[地址查询](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborInstallLocator.java)只读取[最近一次成功记录](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml)。首次安装查不到记录时，[公开读设置直接返回](../../platform-api/src/main/java/com/coding/platformapi/services/HarborRegistryService.java)，不会报错。若升级时更换了域名、端口或协议，仍会请求旧入口。

- **影响**　[租户同步](../../platform-api/src/main/java/com/coding/platformapi/services/HarborRegistryService.java)会处理 `platform` 和启用的租户项目，[新建项目默认私有](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborAdminClient.java)，不会补设公开读。[仓库浏览页的“公开读”标识](../../platform-api/src/main/java/com/coding/platformapi/services/RegistryService.java)按预设名称生成，无法证明项目已存在或允许匿名拉取。即使安装显示成功，未配置拉取凭据的节点仍可能拉取失败。
- **复现**　使用实际的 `HarborRegistryService` 和 `HarborInstallLocator`，模拟历史记录、集群客户端、项目锁和 Harbor 管理接口。无成功记录时，设置公开读的请求为 0 次。有旧快照时，`platform` 和 6 个上游项目的 7 次请求全部指向旧入口。未连接真实 Harbor 或集群。

</details>

### R01-F04 Helm 临时文件可能清理不完整

**已修复**　组件、应用、通用 Chart、Nacos 和中间件 Operator 都先生成参数内容再创建文件。路径返回前写入失败由创建方清理，返回后由调用方在 `finally` 清理。临时 kubeconfig 设置权限失败也会清理。清理异常写日志，不覆盖原结果。

- **实现**　[HelmValuesFile](../../k8s-server/src/main/java/com/coding/k8sserver/helm/HelmValuesFile.java)、[HelmRunner](../../k8s-server/src/main/java/com/coding/k8sserver/helm/HelmRunner.java)
- **验证**　[HelmValuesFileTest](../../k8s-server/src/test/java/com/coding/k8sserver/helm/HelmValuesFileTest.java)、[MiddlewareOperatorInstallerTest](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MiddlewareOperatorInstallerTest.java)、[HelmRunnerTest](../../k8s-server/src/test/java/com/coding/k8sserver/helm/HelmRunnerTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

关联 [R01-03](#r01-03-执行面逐个安装组件) 和 [R01-13](#r01-13-应用清单渲染)。[组件安装](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java)和[应用渲染](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java)都先创建临时 values 文件，再序列化并写入。创建后、返回路径前抛出异常时，[组件安装调用方](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java)和[应用渲染调用方](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java)都拿不到文件路径，无法清理。

- **本地核对**　对应用渲染的写入方法使用隔离临时目录和模拟序列化异常。重构前后均留下一个零字节文件，验证后已清理。文件写入成功后，Helm 返回失败或抛出异常仍能清理，见[逐节点文件测试](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppRenderServiceTest.java)。

</details>

<a id="r01-f03-集群创建成功后平台可能误删实例台账"></a>

### R01-F05 集群创建成功后平台可能误删实例台账

**已修复**　确认实例和操作都已入库才下发。明确创建失败沿用原补偿。回执缺失、传输中断或结果不明时保留实例和数据，操作标记 `UNKNOWN`。创建已成功时仅重试保存成功记录一次，必要时回读核对，绝不重新下发。超时清理不能覆盖已确认的终态，也不能把创建结果未知的实例判成失败。

- **实现**　[MiddlewareService](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java)、[K8sServerGateway](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sServerGateway.java)、[PlatformMiddlewareOperationMapper.xml](../../platform-data/src/main/resources/mapper/system/PlatformMiddlewareOperationMapper.xml)
- **验证**　[MiddlewareProductContractTest](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java)、[MiddlewareServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareServiceTest.java)、[ComponentOperationTransitionTest](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentOperationTransitionTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

关联 [R01-05](#r01-05-中间件创建与失败补偿)。[调用集群和记录成功](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java)共用异常处理。如果集群创建已成功，随后[更新操作记录](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java)抛错，补偿逻辑仍尝试软删除实例。若软删除成功，[列表查询](../../platform-data/src/main/resources/mapper/system/PlatformMiddlewareInstanceMapper.xml)将不再显示该实例。

- **原行为验证**　[操作记录写入失败](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java)模拟集群创建成功后第一次更新操作记录抛错，原实现与重构后都尝试软删除并记录失败。同时复核[集群调用失败时保桶](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareServiceTest.java)和[台账插入失败时回收桶](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareServiceTest.java)。

</details>

### R01-F06 组件任务启动失败后可能持续占锁

**已修复**　操作未写入或缺少操作 ID 时不投递。执行器拒绝任务或首次写入 `RUNNING` 抛错时，尝试写入带结束时间的 `FAILED`，不下发安装。若数据库持续不可用，仍依靠原有的超时检查恢复。

- **实现**　[ComponentInstallService](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)
- **验证**　[ComponentInstallServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

关联 [R01-01](#r01-01-组件安装的参数准备与任务提交) 与 [R01-02](#r01-02-组件安装的异步执行与终态)。本项关注任务启动阶段的异常，[R01-F01](#r01-f01-组件操作的终态可能被覆盖)关注多个写入方竞争终态。

| 触发条件 | 修复前行为 | 回归用例 |
|---|---|---|
| [插入操作](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)后[提交任务](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)被拒绝 | 调用方收到 `RejectedExecutionException`，已插入 `PENDING`，没有下发和后续状态写入 | [关闭本用例的执行器再提交](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java) |
| 工作线程[首次写入 RUNNING](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)抛出异常 | 写入在执行异常处理范围外，未进入权限复核或下发。服务未读取提交返回的 `Future`，没有再次尝试写入终态 | [首次更新抛错](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java) |

若首次更新未落库，记录可能停留在 `PENDING`。[并发检查](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml)会继续阻止同集群同组件的安装。按[操作 ID 轮询](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)只读取记录。超过 35 分钟后，需在[应用启动](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentOperationStaleMarker.java)或[读取操作列表](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)时触发超时检查，符合条件的记录才改为 `UNKNOWN`。管理员也可在确认没有在途操作后[手动中止](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)。

</details>

### R01-F07 组件安装成功后可能误报失败

**已修复**　成功执行与终态记账分开处理。写入异常只重试同一份结果一次，重试未命中则回读核对。仍无法确认时尝试写入简短的 `UNKNOWN` 提示。只有确认成功才刷新组件状态和集群能力，刷新失败不覆盖已保存的结果。

- **实现**　[ComponentInstallService](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)
- **验证**　[ComponentInstallServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java)、[ComponentOperationTransitionTest](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentOperationTransitionTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

关联 [R01-02](#r01-02-组件安装的异步执行与终态)。在 `840a2e61` 和结构调整后的工作区分别使用模拟依赖复现。 即使没有管理员中止或超时清理，单个工作线程也可能写出与执行面结果不符的状态。

执行面返回成功、安装后联动也已完成时，[保存成功记录](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)仍在安装流程的异常处理范围内。若 [Mapper 更新](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)抛出数据库异常，工作线程会[转入失败处理](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)，尝试把同一操作[写为 `FAILED`](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java)，并跳过组件状态和集群能力刷新。

用 `metrics-server` 安装请求验证。每个场景只向模拟执行面下发一次，均返回成功。模拟 Mapper 依次写入 `PENDING`、`RUNNING`，再按下表模拟终态写入。抛错的写入均未生效。

| 写入条件 | 模拟记录最终状态 | 影响 |
|---|---|---|
| 正常写入 `SUCCESS` | `SUCCESS` | 安装结果与操作记录一致 |
| 写入 `SUCCESS` 抛错，随后写入 `FAILED` 成功 | `FAILED` | 用户看到安装失败，可能重复提交已经完成的安装 |
| 写入 `SUCCESS` 和随后的 `FAILED` 均抛错 | `RUNNING` | [并发检查](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml)仍会阻止该集群同一组件的下一次安装 |

</details>

### R01-F08 Milvus 建桶后准备失败可能遗留资源

**已修复**　平台创建 Milvus 专用桶后，在签发凭据、读取 S3 地址或下发前的准备阶段出错，只回收本次新建的桶和相关凭据。已进入集群调用时保留桶供核对。用户自带 S3 不参与回收。

- **实现**　[MilvusProductHandler](../../platform-api/src/main/java/com/coding/platformapi/middleware/MilvusProductHandler.java)、[ObjectStorageService](../../platform-api/src/main/java/com/coding/platformapi/services/ObjectStorageService.java)
- **验证**　[MiddlewareProductContractTest](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java)、[MiddlewareServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareServiceTest.java)、[ObjectStorageServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ObjectStorageServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

平台桶创建成功后，签发凭据或获取 S3 地址抛错时，调用方尚未拿到完整的存储信息，也还没有进入创建补偿的 try 块。桶及已发放的凭据可能遗留。自带 S3 不属于平台回收范围。

- **原行为验证**　[存储准备](../../platform-api/src/main/java/com/coding/platformapi/middleware/MilvusProductHandler.java)按建桶、签发凭据、读取地址的顺序执行。[两种失败路径](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java)均未触发平台桶回收、写入实例或下发集群。

</details>

### R01-F09 删除主资源异常后仍可能清理数据

**已修复**　按产品逐个删除主资源，允许重试时遇到已不存在的资源。其他异常立即停止，不继续回收 PVC、凭据或桶。平台只有收到明确成功回执才清理暴露记录和实例台账，保留原有 `keepPvc` 条件。

- **实现**　[OperatorLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/OperatorLifecycle.java)、[MiddlewareService](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java)
- **验证**　[OperatorLifecycleTest](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/OperatorLifecycleTest.java)、[MiddlewareProductContractTest](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

Operator 实例删除主资源时和失败补偿共用忽略运行时异常的删除方法。如果主资源删除被拒或结果未知，流程仍可能继续。未保留数据卷时可能尝试清理 PVC、凭据和平台桶，平台还可能将实例软删除并记录成功。

- **原行为验证**　[主资源删除](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/OperatorLifecycle.java)调用[忽略异常的清理方法](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareResources.java)。[模拟 Milvus 主资源删除返回 403](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/OperatorLifecycleTest.java)后，保留卷时不删除卷和凭据，放弃保留时仍尝试两项清理。另见[API 收到明确失败时的行为](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java)。

</details>

### R01-F10 Elasticsearch 仅开启 IK 时台账与集群可能不一致

**已修复**　单独开启 IK 也进入 Elasticsearch 主资源更新流程，校验变更后的安装配置。执行面未明确成功时不回写 IK 标识。副本数、资源、指标及 Kibana 的原有处理顺序不变。

- **实现**　[OperatorLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/OperatorLifecycle.java)、[MiddlewareService](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java)
- **验证**　[ElasticsearchInstanceServiceTest](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/ElasticsearchInstanceServiceTest.java)、[MiddlewareProductContractTest](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

仅提交 IK 开关时，执行面按副本和资源字段判断是否更新主资源，可能跳过 IK 安装。调用正常返回后 API 仍会尝试记录已安装。

- **原行为验证**　[规格变更判断](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/OperatorLifecycle.java)未包含 IK。[执行面用例](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/ElasticsearchInstanceServiceTest.java)确认未提交主资源变更，[平台用例](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java)确认调用成功后仍写入标记。

</details>

### R01-F11 Redis 集群配额预检可能少算从节点

**已修复**　预检与集群清单共用分片数和每分片从节点数。分片至少三个，每分片从节点数默认一个，可显式为零。总 Pod 数按分片数乘以每分片主从节点总数计算，溢出时停止。其他 Redis 模式沿用原算法。

- **实现**　[MiddlewareQuota](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareQuota.java)、[RedisMiddlewareAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/RedisMiddlewareAdapter.java)
- **验证**　[MiddlewareInstanceServiceTest](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MiddlewareInstanceServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

Redis 集群创建的配额预检使用请求副本数，状态计算还会计入每个分片的从节点。三个分片、每个分片一个从节点时，前者按 3 个 Pod 估算，后者期望 6 个。

- **原行为验证**　[预检估算](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareQuota.java)和[期望副本数计算](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/RedisMiddlewareAdapter.java)使用不同口径。[参数化用例](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MiddlewareInstanceServiceTest.java)核对三个分片的预检结果仍为 3。[默认从节点用例](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/RedisMiddlewareAdapterTest.java)核对期望 Pod 数为 6。

</details>

### R01-F12 开通申请持有集群行锁期间查询 GPU 选项

**已修复**　保留提交事务、原申请锁及身份检查。先完成 GPU 查询，再锁定启用中的目标集群并复核名称分配和在途申请。写入仍在原事务内，审批执行阶段仍复核快照。

- **实现**　[NamespaceRequestService](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java)
- **验证**　[NamespaceSubmissionTransactionTest](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTransactionTest.java)、[NamespaceSubmissionTest](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

开通申请通过名称检查后，在提交事务中[锁定目标集群](../../platform-data/src/main/resources/mapper/auth/NamespaceRequestMapper.xml)。若同时申请 GPU，写入申请前还要[向执行面查询 GPU 选项](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sComponentClient.java)。查询变慢时，同一集群其他开通申请即使使用不同空间名，也可能等待该行锁。

- **原行为验证**　[独立连接探测](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTransactionTest.java)确认，H2 中检查空间名时可取得集群行锁，查询 GPU 选项时无法取得，提交后可再次取得。

</details>

### R01-F13 同一提交标识修改内容后重试仍可能返回成功

**已修复**　首次查重、持锁核对同名申请和插入冲突三处都比较申请人、租户、类型、目标、原因、来源、期限与普通及 GPU 配额。同一提交标识只接受相同内容，忽略等值小数的尾零、列表顺序及服务端生成的字段。内容改变时提示重新提交，不修改旧申请。

- **实现**　[NamespaceRequestService](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java)
- **验证**　[NamespaceSubmissionTransactionTest](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTransactionTest.java)、[NamespaceSubmissionTest](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

[前端打开申请表单时生成提交标识](../../platform-web/src/components/tenant/NamespaceRequests.vue)。若首次提交已入库但响应丢失，用户留在同一表单修改内容再提交，租户、申请人和提交标识不变。服务端[按申请 ID 查重](../../platform-data/src/main/resources/mapper/auth/NamespaceRequestMapper.xml)，命中后直接返回，原记录不更新。用户可能误以为修改已保存。

- **原行为验证**　[服务层重试测试](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTransactionTest.java)先按原表单重试，再复用标识修改用途和来源。两次均正常返回，数据库只保留首份申请，未再次调用执行面检查空间名。

</details>

### R01-F14 租户仅有 L4 流量时可能被提示未采集

**已修复**　租户按源、目标两端均可见的 L4 或 L7 序列判断是否采集。当前序列缺失但窗口内仍有可见流量时也允许展示。平台继续使用 `istio_build`，不向租户开放集群级哨兵。

- **实现**　[TenantMetricScope](../../platform-api/src/main/java/com/coding/platformapi/metrics/TenantMetricScope.java)、[MetricsService](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java)
- **验证**　[MeshTopologyScopeTest](../../platform-api/src/test/java/com/coding/platformapi/metrics/MeshTopologyScopeTest.java)、[MeshTopologyServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/MeshTopologyServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

平台按 [`istio_build` 序列](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricQuery.java)判断采集状态。[租户范围处理](../../platform-api/src/main/java/com/coding/platformapi/metrics/TenantMetricScope.java)将该查询改写为统计租户可见的 L7 请求序列。若可见的 L4 字节序列存在，但没有符合两端分配条件的 L7 请求序列，接口可能同时返回 L4 边和 `meshMetricsAvailable=false`。[前端](../../platform-web/src/views/mesh/MeshTopologyView.vue)会先提示集群未采集，需手动选择“仍要试试”才显示拓扑。

- **原行为验证**　[租户 HTTP 查询测试](../../platform-api/src/test/java/com/coding/platformapi/metrics/MeshTopologyScopeTest.java)用本地 Thanos 替身返回一条 L4 连接和空的租户请求序列，确认响应中同时存在这条边和 `meshMetricsAvailable=false`。前端提示按代码核对。

</details>

### R01-F15 慢查询可能占用公共线程池并拖慢拓扑响应

**已修复**　六路查询仍并发并传递调用者身份。每个服务实例使用 24 个工作线程和 24 个排队位置，共享 8 秒时限，Thanos 查询时限 6 秒。请求量、5xx 和采集状态失败时立即返回错误，P95、L4 和 waypoint 可分别降级。退出时取消未完成任务，释放排队位置。

- **实现**　[MetricsService](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java)、[TopologyQueryBatch](../../platform-api/src/main/java/com/coding/platformapi/metrics/TopologyQueryBatch.java)、[ThanosQueryClient](../../platform-api/src/main/java/com/coding/platformapi/metrics/ThanosQueryClient.java)
- **验证**　[MeshTopologyConcurrencyTest](../../platform-api/src/test/java/com/coding/platformapi/metrics/MeshTopologyConcurrencyTest.java)、[MeshTopologyScopeTest](../../platform-api/src/test/java/com/coding/platformapi/metrics/MeshTopologyScopeTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

每次[拓扑请求](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java)向 `ForkJoinPool.commonPool()` 提交六个查询。[Thanos 客户端](../../platform-api/src/main/java/com/coding/platformapi/metrics/ThanosQueryClient.java)使用阻塞式 HTTP，连接超时 10 秒，读取超时 60 秒。允许降级的查询也要等到返回或抛错。[前端自动刷新](../../platform-web/src/views/mesh/MeshTopologyView.vue)间隔为 30 秒，慢响应可能与下一轮请求重叠，并影响共用线程池的其他任务。

- **原行为验证**　[并发测试](../../platform-api/src/test/java/com/coding/platformapi/metrics/MeshTopologyConcurrencyTest.java)控制 waypoint 查询最后返回，确认其他查询即使已有必需项失败，入口仍等待该查询结束。

</details>

### R01-F16 多个候选均未命中时可能把探测失败判为未安装

**已修复**　有可信命中时按目录顺序选取。所有候选都明确未命中时才可判定未安装。没有命中且任一候选读取失败、缺项或响应提前结束时返回 `UNKNOWN`，提示重新探测。

- **实现**　[ClusterComponentService](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java)
- **验证**　[ClusterComponentServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

同一组件的候选均未命中时，[`prefer`](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java) 优先保留正常返回的未命中结果，其他候选的读取错误或返回缺项可能被掩盖。以 [Calico 的四个候选](../../platform-api/src/main/java/com/coding/platformapi/components/ClusterComponentCatalog.java)为例，若 `calico-system` 下的控制器和节点代理均读取失败，`kube-system` 下两项均明确未找到，就无法确定 Calico 是否已安装。此时只要集群能力信息非空，`compose` 仍会返回 `NOT_INSTALLED`。

- **原行为验证**　[Calico 回归用例](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java)模拟上述两处安装位置的不同结果，原实现和重构后均返回 `NOT_INSTALLED`。

</details>

### R01-F17 并发刷新时旧探测结果可能覆盖新缓存

**已修复**　主动刷新与缓存未命中的探测共用原子采样顺序。缓存按集群和连接版本隔离，读写均核对数据库最新采样时间。主动刷新先按原逻辑逐字段保存版本，普通查询不写历史。Redis 只接受仍有效的最新采样，登记失败则只回源，状态缓存仍为 45 秒。

- **实现**　[ClusterComponentService](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java)、[ClusterService](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterService.java)、[RedisJsonCache](../../platform-common/src/main/java/com/coding/common/components/cache/RedisJsonCache.java)、[K8sClusterMapper.xml](../../platform-data/src/main/resources/mapper/k8s/K8sClusterMapper.xml)
- **验证**　[ClusterComponentServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java)、[ClusterConnectionRevisionMapperTest](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterConnectionRevisionMapperTest.java)、[ClusterServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

[重新探测](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java)先覆写集群共享的状态缓存，再调用 [`saveProbedVersions`](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterService.java) 保存版本。数据库写入会检查连接版本和采样时间，缓存写入没有这两项检查。若较早启动的探测较晚完成，即使数据库拒绝旧结果，组件页面和功能可用性判断仍可能读到旧状态，直到缓存再次刷新或 45 秒后过期。

- **原行为验证**　在本地用同步信号让同一集群的第二次刷新先完成。连接版本不变和中途变化两种情况，各在原实现和重构后回放 5 轮。20 轮中，版本保存都只接受了新结果，缓存写入调用顺序均为先新后旧。使用真实的 `refresh` 和 `saveProbedVersions`，模拟集群客户端、缓存、Mapper 和事务管理器。

</details>

### R01-F18 选择匿名 Git 连接后可能在克隆前失败

**已修复**　显式选择已授权的匿名 Git 连接时不挂认证文件。预览仅需元数据，运行时遇到未授权连接、缺失连接或非匿名凭据不完整仍拒绝。没有选择连接的公开仓库继续按原方式克隆。

- **实现**　[CredentialService](../../platform-api/src/main/java/com/coding/platformapi/services/CredentialService.java)、[GitCloneNode](../../k8s-core/src/main/java/com/coding/k8score/pipeline/nodes/GitCloneNode.java)、[SourcePreviewService](../../platform-api/src/main/java/com/coding/platformapi/services/SourcePreviewService.java)
- **验证**　[CredentialServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/CredentialServiceTest.java)、[PipelineRendererTest](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRendererTest.java)、[PipelineRunOperationsTest](../../k8s-core/src/test/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperationsTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

用户为公开仓库选用已授权的匿名 Git 连接时，[源码预览](../../platform-api/src/main/java/com/coding/platformapi/services/SourcePreviewService.java)允许匿名读取。[Git 节点](../../k8s-core/src/main/java/com/coding/k8score/pipeline/nodes/GitCloneNode.java)只要能找到连接，就在克隆前复制 `/creds/git-credentials`。如果本次运行的所有连接都没有用户名和密钥，[运行凭据 Secret](../../k8s-core/src/main/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperations.java)中不会生成这个文件，复制失败可能使脚本提前退出。

- **本地核对**　模拟一条匿名 Git 连接，旧版与新版都生成复制凭据文件的命令，运行侧的 `netrc` 内容均为空。未执行克隆脚本。

</details>

### R01-F19 同一镜像仓库主机的多个账号可能互相覆盖

**已修复**　同一运行仍使用一个临时 Secret。按用途和连接 ID 投影独立目录，每个 Git 或镜像节点只挂载自己的 `subPath`。同主机不同账号互不覆盖，同一连接重复使用只写一次。脚本和运行清单不含密钥，沿用原回收流程。

- **实现**　[PipelineCredentialFile](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineCredentialFile.java)、[PipelineRunOperations](../../k8s-core/src/main/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperations.java)、[PipelineRenderer](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineRenderer.java)
- **验证**　[PipelineRunOperationsTest](../../k8s-core/src/test/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperationsTest.java)、[PipelineRendererTest](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRendererTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

同一次运行中，两个镜像节点可能分别使用同一仓库主机上不同项目的账号。API [按连接 ID 去重](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineCanvasRefs.java)，[运行时生成的认证配置](../../k8s-core/src/main/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperations.java)按主机写入，后一条会覆盖前一条。[镜像节点](../../k8s-core/src/main/java/com/coding/k8score/pipeline/nodes/ImagePushNode.java)共用 `/creds/config.json`，可能使用与所选连接不一致的账号或因缺少项目权限而推送失败。

- **本地核对**　用两条同主机模拟连接交换顺序，生成的认证配置始终与仅使用后一条连接时相同。两版的镜像任务都读取同一路径，未实际推送。

</details>

### R01-F20 保存与运行对节点 ID 的校验不一致

**已修复**　预览、保存及运行前解析共用节点 ID 校验。长度 1 至 63，仅允许小写字母、数字和连字符，首尾不能为连字符。继续拒绝重复 ID。中文显示名保留，不改写历史记录。历史画布中不合规的 ID 需修正后才能重新保存或运行。

- **实现**　[PipelineNodeId](../../platform-common/src/main/java/com/coding/common/models/pipeline/PipelineNodeId.java)、[PipelineCanvasMask](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineCanvasMask.java)、[PipelineRenderer](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineRenderer.java)
- **验证**　[PipelineRendererTest](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRendererTest.java)、[PipelineCanvasMaskTest](../../platform-api/src/test/java/com/coding/platformapi/services/PipelineCanvasMaskTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

[保存校验](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineService.java)调用[画布渲染器](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineRenderer.java)，渲染器检查重复 ID 后将节点 ID 直接用作任务名，未统一检查空白和格式。[运行前裁剪画布](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineRunService.java)会[拒绝空白 ID](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineCanvasMask.java)。因此含空白 ID 的画布可能通过保存校验，却无法启动运行。

- **本地核对**　对同一份含空白节点 ID 的 Shell 画布，两版渲染入口都能生成 YAML，运行前的 `PipelineCanvasMask.parse` 拒绝该 ID。未实际保存画布。

</details>

### R01-F21 环检测提示可能指向未参与环路的节点

**已修复**　用迭代方式按画布顺序遍历，只展示真正闭环的节点和连线。自环、多子图以及长前置链路均在渲染前拒绝，公共下游不会被误判为环。

- **实现**　[PipelineRenderer](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineRenderer.java)
- **验证**　[PipelineRendererTest](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRendererTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

[画布渲染器](../../k8s-core/src/main/java/com/coding/k8score/pipeline/PipelineRenderer.java)的 `hasCycle` 只返回是否发现环，`rejectCycles` 用本轮搜索起点生成错误提示。按 A、B、C 的顺序检查 `A → B → C → B` 时，画布会被正确拒绝，但提示 A 回到了自己，实际环路为 `B → C → B`。

- **本地核对**　[带前置节点的环路测试](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRendererTest.java)确认原实现与重构后都拒绝画布，均提示搜索起点。

</details>

### R01-F22 应用渲染可能截断单节点清单

**已修复**　本地模板渲染使用空集群配置。成功时完整读取标准输出，诊断流单独处理，读取不完整则阻断发布。失败信息仍限长。配置文件和工作负载都进入对象清单，避免缺失的头部资源被纳入删除差集。

- **实现**　[HelmRunner](../../k8s-server/src/main/java/com/coding/k8sserver/helm/HelmRunner.java)、[AppRenderService](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java)
- **验证**　[HelmRunnerTest](../../k8s-server/src/test/java/com/coding/k8sserver/helm/HelmRunnerTest.java)、[AppRenderServiceTest](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppRenderServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

[应用渲染](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java)使用 [HelmRunner.renderLocal](../../k8s-server/src/main/java/com/coding/k8sserver/helm/HelmRunner.java)。[默认执行路径](../../k8s-server/src/main/java/com/coding/k8sserver/helm/HelmRunner.java)对成功输出也[只保留末尾 65,536 个字符](../../k8s-server/src/main/java/com/coding/k8sserver/helm/HelmRunner.java)，按 Java 字符串长度计。单个服务的[配置文件总上限](../../platform-api/src/main/java/com/coding/platformapi/app/AppServiceDesired.java)为 512 KiB，文件内容会写入 [ConfigMap 模板](../../k8s-server/src/main/resources/charts/app/workload/1.0.0/chart/templates/configmap-files.yaml)。

- **本地复现**　[长输出测试](../../k8s-server/src/test/java/com/coding/k8sserver/helm/HelmRunnerTest.java)确认头部被截断。使用真实 Helm 与内置模板渲染同一服务，1 KiB 配置生成了 `shop-api-files`。改为 80 KiB 后工作负载仍引用该 ConfigMap，返回的对象列表中却没有它，且问题列表为空。重构前后均可复现。
- **可能影响**　若发布通过健康检查，缺失的旧资源可能被[删除差集](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseExecutor.java)判为多余。未执行集群写入或删除，未验证实际误删。

</details>

### R01-F23 异常文档可能在静态检查前被跳过

**已修复**　空文档和纯注释可以忽略。选中节点完全没生成资源、YAML 损坏或缺少对象标识时报告阻断错误。旧清单解析失败或保留工作负载的身份字段缺失也会阻断局部发布。错误提示不回显原始配置。

- **实现**　[AppRenderService](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java)
- **验证**　[AppRenderServiceTest](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppRenderServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

[收集新资源](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppRenderService.java)时，解析失败、缺少 `kind` 或 `metadata` 的文档无法生成对象引用，直接跳过。[静态检查](../../k8s-server/src/main/java/com/coding/k8sserver/chart/ManifestInspector.java)只接收已收集的文档，无法报告前面丢失的对象。即使没有截断，混合清单也可能只保留一部分资源。

- **本地复现**　[混合文档测试](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppRenderServiceTest.java)同时输入损坏的 YAML、缺少字段的对象和正常 Service。两版均只返回 Service，问题列表为空。

</details>

### R01-F24 未选服务仍参与晋级发布

**已修复**　沿用局部发布的保留服务判定，完整线上快照用于回滚和计算删除差集。未选服务保留原清单，不重新渲染或下发它的资源。无法核对原清单时阻断局部发布。

- **实现**　[AppPromotionPlan](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java)、[AppSnapshot](../../platform-api/src/main/java/com/coding/platformapi/app/AppSnapshot.java)
- **验证**　[AppPromotionPlanTest](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java)、[AppPromotionServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/AppPromotionServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

[晋级计划](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java)使用完整的目标线上服务集合构造快照，没有指定[保留服务](../../platform-api/src/main/java/com/coding/platformapi/app/AppSnapshot.java)。仅选择 `api` 时，`side` 的未发布草稿不会带入，但其线上配置仍参与[预检和渲染](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleasePipeline.java)，生成的资源也会进入[下发流程](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseExecutor.java)。未选服务的依赖异常可能阻断晋级。

- **原行为验证**　[选中服务与未选服务](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java)确认两者都在 `publishing()` 中，保留节点为空。

</details>

### R01-F25 晋级补入的变量可能与目标草稿冲突

**已修复**　补充环境变量后同时核对线上配置和合并后的草稿。与草稿保留变量等规则冲突时，预览报告问题，提交在写入前停止。既有草稿内容不被覆盖。

- **实现**　[AppPromotionPlan](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java)、[AppCopyBindings](../../platform-api/src/main/java/com/coding/platformapi/services/AppCopyBindings.java)
- **验证**　[AppPromotionPlanTest](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java)、[AppPromotionServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/AppPromotionServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

新增变量按目标线上配置校验，[合并到草稿](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java)后直接生成补丁。[提交](../../platform-api/src/main/java/com/coding/platformapi/services/AppPromotionService.java)核对版本后写回，合并后的配置可能无法通过下一次保存校验。

- **原行为验证**　[可观测配置冲突](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java)中，线上未启用 OpenTelemetry，草稿已启用。显式补入 `OTEL_SERVICE_NAME` 后，计划没有报错，但补丁中的配置违反[保留变量规则](../../platform-api/src/main/java/com/coding/platformapi/app/AppServiceDesired.java)。

</details>

### R01-F26 补充变量时可能拒绝原有 NodePort

**已修复**　补变量时传入同一目标服务的原线上 NodePort。仅原样保留时沿用既有例外。改端口或仅在草稿中存在的越界端口仍拒绝，占用检查继续由原端口分配器执行。

- **实现**　[AppPromotionPlan](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java)
- **验证**　[AppPromotionPlanTest](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

[晋级补入变量](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java)后才会额外校验完整配置，调用时没有传入原端口。[端口校验](../../platform-api/src/main/java/com/coding/platformapi/app/AppServiceDesired.java)因此可能拒绝同一线上服务原样保留的历史端口。

- **原行为验证**　[历史端口用例](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java)中，保留 `20001` 只换镜像时计划通过，同时补变量时被拒。最终发布仍由[端口分配器](../../platform-api/src/main/java/com/coding/platformapi/services/NodePortAllocator.java)核对实际占用。

</details>

### R01-F27 仅构建来源变化也可能触发晋级

**已修复**　镜像相同则保留目标构建来源，仅来源不同不产生新发布。确实补充了变量时仍发布变量变更，镜像改变时才跟随来源复制或移除构建信息。

- **实现**　[AppPromotionPlan](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java)
- **验证**　[AppPromotionPlanTest](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java)、[AppPromotionServiceTest](../../platform-api/src/test/java/com/coding/platformapi/services/AppPromotionServiceTest.java)

<details>
<summary>修复前的现象与复核依据</summary>

[复制镜像信息](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java)时一并复制或移除 `buildSource`，[无变更判断](../../platform-api/src/main/java/com/coding/platformapi/app/AppPromotionPlan.java)比较完整服务配置。镜像和绑定相同、仅构建来源不同的情况下，[预览](../../platform-web/src/components/app-release/AppPromotionDialog.vue)显示的前后镜像相同，仍可能生成新发布。同一次确认的[提交去重](../../platform-api/src/main/java/com/coding/platformapi/services/AppPromotionService.java)继续生效。

- **原行为验证**　[构建来源用例](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java)确认完整配置相同时提示无需晋级，仅增加或移除构建来源时生成变更。

</details>

### 独立风险复测

本轮覆盖 R01-F01 至 R01-F27。定向回归已包含在全量测试中，不重复计数。两项 GPU 场景测试保留原结构。

- **后端**　在仓库根目录运行 `mvn -o -fae test`，7 个模块共 5,267 例通过，失败、错误、跳过均为 0。
- **前端**　在 `platform-web` 下向 `node --experimental-strip-types --test` 传入 `src` 中全部 64 个 `*.test.ts` 文件，379 例通过，无失败、取消或跳过。本轮未改前端。
- **状态与事务**　H2 的 MySQL 模式覆盖组件及中间件终态的条件更新、命名空间申请并发查重和事务回滚。通过模拟 Mapper 写入异常或回执丢失，核对成功记账重试不会重复下发任务。
- **探测并发**　在本机回环地址启动临时 Redis，配合内存 H2、MyBatis、Spring JDBC 事务及模拟集群响应，核对主动刷新、普通查询未命中、连接变更、同毫秒采样及缓存过期。两轮各 32 组并发回放的业务断言均通过。临时 Redis 关闭时分别出现等待阻塞和连接重置，已确认进程退出并清理临时目录。
- **清单完整性**　使用本机 Helm、空 kubeconfig 和内置 Chart 渲染 7 组配置，覆盖 1 KiB、65,535／65,536／65,537 字节、80 KiB、中文多行和 512 KiB。逐字比对 ConfigMap 内容，核对 Deployment 挂载引用及 Service 等资源清单，7 组均通过。

本地并发回放与 Helm 渲染单独计数。未连接真实集群、业务 Redis 或 MySQL，未实测生产负载、真实数据库故障及集群安装、发布或删除。未修改表结构或迁移存量数据。

## 决定与复测记录

以下为各次结构调整时的决定与复测记录。历史验证中的“维持原行为”仅描述当时的重构范围。后续业务调整、验证结果和未覆盖范围见[独立风险复测](#独立风险复测)。

| 编号 | 决定与依据 | 实施范围 | 验证结果及遗留问题 |
|---|---|---|---|
| R01-01 | 主方法展示关键步骤，各组件独立解析表单，复用已有的配置转换与校验方法 | 仅重构 `ComponentInstallService.apply` 及其新增私有实现。原有异步执行逻辑保持不变 | JDK 21 语法树复核主方法为 57 行，本次变更的方法控制结构最多嵌套两层。测试过程见下文 |
| R01-02 | 异步任务按执行顺序分步处理，在调用处说明执行条件和失败影响 | 拆分 `ComponentInstallService.run`，保留工作线程身份、两次权限复核、异常处理和状态写入顺序 | 参数从 16 个减至 3 个，JDK 21 语法树复核主方法为 51 行，本次涉及的方法控制结构最多嵌套两层。见[异步执行的回归验证](#异步执行的回归验证) |
| R01-03 | 将执行批次与组件专项处理分开，先用 Prometheus 验证接口与执行顺序 | API 表单和异步步骤、执行面的批次安装与 Helm 成功后联动 | JDK 21 语法树复核入口由 198 行减至 7 行。本次修改的方法控制结构最多嵌套两层。见 [Prometheus 试点的回归验证](#prometheus-试点的回归验证) |
| R01-03 后续 | 将 Prometheus 试点扩大到其余 11 个安装配方 | 两侧均按 12 个组件编码分发。集群访问、权限复核、操作记录和批次清理由公共流程控制 | 见[全部组件的回归验证](#全部组件的回归验证) |
| R01-04 | 将镜像覆盖、勾选校验、补选服务和清单保留分开计算，保留共享计划入口 | 调整 `AppReleaseService.plan` 及其私有步骤，补充调用处说明和回归测试 | JDK 21 语法树复核主方法由 178 行降至 50 行，方法内控制结构由 4 层降至 2 层。见[应用发布计划的回归验证](#应用发布计划的回归验证) |
| R01-05、R01-27 | 同一产品的创建、连接和暴露规则一起维护，按执行方式复用流程 | 两侧实例操作、关联资源、产品装配和回归测试 | [专项验证记录](backend-review-middleware.md#验证记录)。R01-F05 和 R01-F08 至 R01-F11 已另行修复 |
| R01-06 | 主方法保留执行分支和失败处理，两个事务分别在原步骤内完成 | 仅拆分 API 的 `NamespaceAllocationService.allocate`，保留审批入口、Mapper 和执行面协议 | JDK 21 语法树复核主方法由 123 行降至 37 行，控制结构由 3 层降至 1 层，私有步骤最多 2 层。见[命名空间分配的回归验证](#命名空间分配的回归验证) |
| R01-07 | 保留短分支和跨轮返回，减少恢复路径的嵌套 | 仅调整 `NamespaceRecoveryWorker.advance` 及其两个私有步骤 | JDK 21 语法树复核主方法由 116 行降至 69 行，最深嵌套由 3 层降至 2 层。见[命名空间回收的回归验证](#命名空间回收的回归验证) |
| R01-08 | 保留事务入口和三处幂等判断，分开重提、开通、已有分配与配额处理 | 仅调整 `NamespaceRequestService.submit` 及四个直接步骤，R01-F12、R01-F13 已另行修复 | JDK 21 语法树复核主方法由 110 行降至 42 行，本次方法的控制结构最多嵌套两层。见[命名空间申请提交的回归验证](#命名空间申请提交的回归验证) |
| R01-09 | 分开并发查询、数值聚合、构建边与节点 | 仅重构 API 的 `MetricsService.meshTopology`，R01-F14 和 R01-F15 已另行修复 | JDK 21 语法树复核主方法由 128 行降至 21 行，直接步骤最长 47 行，控制结构最多两层。见[网格拓扑查询的回归验证](#网格拓扑查询的回归验证) |
| R01-10 | 每个目标绑定对应的处理规则，顺序接收结果，保留一次批量探测 | 重构 API 的 `ClusterComponentService.probe`，执行面只同步注释。R01-F16 和 R01-F17 已另行修复 | JDK 21 语法树复核主方法由 123 行降至 24 行，直接步骤最长 34 行，控制结构最多两层。见[组件探测的回归验证](#组件探测的回归验证) |
| R01-11 | 分开图校验、任务装配、工作区绑定和运行策略，由节点声明输出 | 重构 k8s-core 的 `PipelineRenderer.render`、`RenderedStep` 和 Git、镜像节点，R01-F18 至 F21 已另行修复 | JDK 21 语法树复核主方法由 114 行降至 30 行，控制结构最多两层。见[流水线渲染的回归验证](#流水线渲染的回归验证) |
| R01-12 | 保留卷类型分支，只提取重复规则 | 原有 `emptyDir` 和 CSI 分支仍有三层嵌套，保留各自的连续校验 | 新增 5 个用例，调整前后 `AppServiceDesiredTest` 均通过 45 个。`mvn -pl platform-api -am test` 通过 2800 个，无失败、错误或跳过 |
| R01-13 | 拆出节点渲染、新资源校验、静态检查与旧资源合并 | 仅调整执行面的 `AppRenderService`，R01-F04、F22 和 F23 已另行修复 | 入口 111 行降至 26 行，控制结构最多两层。见[应用清单渲染的回归验证](#应用清单渲染的回归验证) |
| R01-14 | 保留晋级主流程，按变量名校验绑定类型 | 仅提取预览明细和绑定处理，R01-F24 至 F27 已另行修复 | 入口由 108 行降至 75 行，控制结构最多两层。见[应用晋级计划的回归验证](#应用晋级计划的回归验证) |
| R01-15 | 保留默认安全配置链，修复过期 Cookie 清理 | 保留登录和登出分流，核对两个应用路径下的浏览器跳转 | 上轮根目录 `mvn test` 通过 4,632 例，含会话回归 5 例。使用本地会话仓库模拟过期 |
| R01-16 | 按逻辑块整理连接流程，修复五项风险 | 执行面、API 中继与前端终端协同处理就绪和断开 | 入口由 101 行降至 51 行，控制结构最多两层。见[容器终端的回归验证](#容器终端的回归验证) |
| R01-17 | 按资源和结果整理读取验证，修复三项风险 | 核对实际挂载和读取命令，遇到丢失的验证卷提前失败，统一运行记录和通知提示 | 入口由 99 行降至 12 行，控制结构最多两层。见[快照读取的回归验证](#快照读取的回归验证) |
| R01-18 | 按集群采样和汇总整理平台总览，修复四项风险 | 统一中间件总数与明细、计入空空间、校验统计完整性、独立降级应用和告警 | 入口由 96 行降至 48 行，控制结构最多两层。见[平台与集群概览的回归验证](#平台与集群概览的回归验证) |
| R01-19 | 按授权、认证、令牌和密钥整理外部客户端组装，修复六项风险 | 保留旧期限与扩展配置，区分省略和清空，统一 PKCE、历史授权项和公钥地址的处理 | 入口由 91 行降至 45 行，控制结构最多两层。见[外部客户端的回归验证](#外部客户端的回归验证) |
| R01-20 | 保留 DaemonSet 验收流程，修复三项风险 | 统一手动删除策略判断，核对零目标时的调度状态及离线豁免时的在线版本 | 入口 80 行，控制结构最多两层。见[DaemonSet 就绪判定的回归验证](#daemonset-就绪判定的回归验证) |
| R01-21 | 保留安装顺序，修复外部网关六项风险 | 共用监听校验，发布前检查 443，按归属清理，带版本条件写入并反馈失败 | Controller 入口 7 行，写入入口 19 行，控制结构最多两层。见[外部网关的回归验证](#外部网关的回归验证) |
| R01-22 | 保留异步并发与去重键，修复告警投递七项风险 | 按事件互斥，隔离规则来源、收件人和失败状态，过期记录不自动补发 | 分发入口 22 行，单组投递入口 37 行，改动方法的控制结构最多两层。见[告警投递的回归验证](#告警投递的回归验证) |
| R01-23 | 合并引用区间与解析值，修复环境变量五项风险 | 按节点复用凭据、保护拼接展开、统一保存与发布校验并保留 YAML 字符串类型 | 入口由 84 行降至 42 行，控制结构最多两层。见[应用环境变量解析的回归验证](#应用环境变量解析的回归验证) |
| R01-24 | 拆分 GPU 验收判定，修复六项业务风险 | 按名称解析证据，核对调度和容器状态，补读原 Pod 日志并过滤诊断 | 判定主流程由 83 行降至 22 行，改动方法最多两层。见[GPU 验收结果判定的回归验证](#gpu-验收结果判定的回归验证) |
| R01-25 | 保留六个映射分支，修复四项业务风险 | 统一校验来源、信任根条件、证书与路径、文件权限 | 主方法由 95 行降至 60 行，改动方法最多两层。见[投影卷字段转换的回归验证](#投影卷字段转换的回归验证) |
| R01-26 | 节点转换按字段分段，修复五项直接风险与三个关联问题 | 统一网段、上限、系统来源和双栈地址规则，保留 GPU、Ready 语义和租户字段边界 | 主方法由 92 行降至 20 行，改动方法最多两层。见[节点对象转换的回归验证](#节点对象转换的回归验证) |
| R01-28 | 保留网关主体，修复三项配置问题及两项经验证的关联风险 | 分开配置两个导出器，提前校验表单，明确日志开关并清理自报名称 | 主方法由 87 行降至 47 行，改动方法最多两层。见[OpenTelemetry 网关的回归验证](#opentelemetry-网关的回归验证) |
| R01-29 | 保留安装快照主方法与组件处理器 | 修复桶归属、桶名、地址、代理、表单回填和镜像来源问题 | 见[安装快照的回归验证](#安装快照的回归验证) |
| R01-30、R01-31 | 两个 GPU 场景测试保留原结构 | 未改动这两项测试 | 仍纳入根目录全量测试 |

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

在仓库根目录执行以下定向测试，覆盖 [API 安装与快照](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4356)、[执行顺序与失败处理](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L801)、权限和通用组件逻辑。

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

本轮以 Prometheus 试点完成后的工作区为基线，新增 83 个用例，API 18 个、k8s-server 65 个。两侧分别校验 [API 处理器与配方目录](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L5342)和[执行面生命周期注册表](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1003)。[InstallValuesTest](../../platform-api/src/test/java/com/coding/platformapi/components/install/InstallValuesTest.java) 覆盖两种集群画像下的发布顺序、版本、执行方式和占位符，[ComponentInstallEndpointTest](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallEndpointTest.java) 覆盖接口访问约束、错误响应和集群资源写入。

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
- **回归断言**　分别在临时副本中引入 26 种错误，均触发对应测试断言。覆盖 [Longhorn 节点补偿](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1619)、[GPU 实时复核](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1575)、[Istio 证书与监听同步](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L584)、[Harbor 提示顺序](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4157)和[已有凭据保护](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallEndpointTest.java#L143)等场景。

本轮没有连接真实集群执行安装、升级或卸载。集群访问、持久化、第三方服务与失败补偿使用模拟对象或本地夹具验证。R01-F01 至 R01-F04 在该阶段仅记录，后续已修复。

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
| [R01-01 参数准备](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L145) | [OTel 存储准备](../../platform-api/src/main/java/com/coding/platformapi/components/install/OtelInstallHandler.java#L112) | 公共流程先校验新卷。R01-28 后先核对采集目标、资源量、存储和 ES 设置，再按原租户匹配规则复用或新建桶。发证时机另见 R01-F02。 |
| [R01-02 异步执行](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L688) | [Harbor 安装后联动](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java#L174) | 配置网关，迁移暂停时提前返回。正常路径依次设置公开读、同步租户、刷新垃圾回收计划。联动失败保留安装成功状态，原地址查询见 R01-F03。 |
| R01-02 异步执行 | [Istio 安装后联动](../../platform-api/src/main/java/com/coding/platformapi/components/install/IstioInstallHandler.java#L98) | 按需处理证书、下发网关、同步发生变化的监听器、应用追踪规则。HTTPS 网关写入失败阻断后续步骤。 |
| [R01-03 逐条执行](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L92) | [Longhorn 安装](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L252)和[卸载](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L541) | 公共层负责逐条授权、渲染和 Helm 预检。安装对象在同一个补偿范围内完成归属复核、标记节点、执行 Helm 和磁盘验收。卸载保留占用检查、删除确认和失败恢复。 |
| R01-03 单次预检 | [节点检查](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornPreflight.java#L134) | 批次按计划顺序汇总并发结果。单个节点检查负责准入、创建探测 Pod、等待本次 Pod 并在退出时清理。单个节点报错不丢弃其他节点的结果。 |
| R01-03 就绪等待 | [每轮检查](../../k8s-server/src/main/java/com/coding/k8sserver/components/health/ComponentReadiness.java#L139) | 公共等待控制截止时间和中断。每轮按顺序核对资源，首个问题即停止本轮。403 立即返回，其余读取异常仍可重试。 |

#### 注册与异常验证

- [API 注册映射](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L5342)从配方目录取编码，[执行面注册映射](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1695)使用独立清单。每侧 12 个用例核对实际 Bean 类型或标准实现的实例身份。Spring 装配测试不再显式补注册安装器及 Longhorn。迁移前仅扫描安装包时，Longhorn 的映射断言如期失败。
- [预检入口](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1177)和[标记补偿](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1619)通过本地 Kubernetes API 夹具验证请求和写入。保留临时 Pod 的身份检查、清理及已有节点标记，检查预检单独调用时不执行 Helm。
- 该阶段保留 R01-F06 的原有状态写入和异常处理方式。对拒绝投递和首次写状态失败分别使用可重复的测试。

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

- **先补回归**　35 个测试类原有 531 例。在旧实现上新增 19 例并加强 2 个既有用例的断言，`AppReleaseServiceTest` 由 101 例增至 120 例。覆盖[读取顺序和未选草稿](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L651)、[镜像覆盖目标](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L1340)、[自动部署兼容旧配置](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L470)、[补选顺序](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L674)、[清单复用与端口变化](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L714)、[灰度限制](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L2484)和[提交说明](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L310)。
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

### 命名空间回收的回归验证

```powershell
mvn -o -fae -pl k8s-server -am "-Dtest=NamespaceRecoveryWorkerTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae test
$tests = 'Namespace*Test,RequestedNamespaceTest,RegistryPullSecretServiceTest,TenantCreationTest,TenantBusinessRbacTest,MapperXmlBindingTest,BoundaryAuthorizationManagerTest'
mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

- **前后对照**　先在原实现上补齐撤权、恢复及归属冲突用例，并扩展[删除测试](../../k8s-server/src/test/java/com/coding/k8sserver/services/NamespaceRecoveryWorkerTest.java#L261)覆盖发起删除、等待集群和按序清账。原实现和新实现各通过 14 例。完善测试替身后，在隔离目录分别编译两版，用同一份测试打乱方法顺序各回放两轮，均通过。
- **反向验证**　在隔离副本中分别引入 8 种错误，测试均能检出。覆盖撤权或删除配额后提前继续、恢复其他分配的定时任务、跳过绑定复核、绑定错误角色、忽略配额归属、提前清账和颠倒流水线清理顺序。
- **回归结果**　全量 7 个模块共 4,525 例通过，原有 4,520 例全部保留。调整测试替身后复跑 191 例定向测试，均通过。两次 Maven 验证的失败、错误和跳过均为 0。回收测试使用模拟的 Kubernetes 客户端和 Mapper，未操作真实集群或 MySQL。

### 命名空间申请提交的回归验证

```powershell
$tests = 'Namespace*Test,RequestedNamespaceTest,RegistryPullSecretServiceTest,TenantCreationTest,TenantBusinessRbacTest,MapperXmlBindingTest,BoundaryAuthorizationManagerTest'
mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae test
```

- **先固定旧行为**　新增 31 例单元测试和 10 例事务、并发测试。重构前后定向测试各通过 25 个测试类的 232 例，逐项比对用例清单一致。另用两组随机种子打乱新增用例的执行顺序，两版各通过两轮。
- **事务**　通过 Spring 代理直接调用提交入口，使用实际申请和分配 Mapper XML，另用独立连接核对[异常回滚与锁释放](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTransactionTest.java#L185)及[跟随外层事务回滚](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTransactionTest.java#L203)。隔离回放还确认，重提在检查空间名时已锁定原申请，提交和异常回滚后均释放原申请和集群的行锁。
- **幂等与并发**　在首次查重后同步放行两个请求。[同名开通](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTransactionTest.java#L290)时同标识均返回成功，不同标识仅一方成功。[同标识扩容](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTransactionTest.java#L312)触发插入冲突后均返回成功，三种场景均只新增一条记录。两版各重复 30 轮，共 180 次通过。另验证[冲突后查不到记录或归属不符](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceSubmissionTest.java#L289)时原样抛出重复键异常。
- **行为对照**　在隔离目录用新旧实现各回放 2,942 次提交，其中 597 次模拟依赖调用失败。每版 15,681 次模拟调用的顺序和参数、提交后的申请字段、异常类型及消息一致。另在副本中逐项引入 16 种错误，包括取消事务、改用独立事务、遗漏查重或集群锁、误判重复键和配额边界，新增测试均能检出。
- **全量结果**　7 个后端模块共 4,566 例通过。与上轮报告按模块、类和用例名对照，原有 4,525 例全部保留。定向和全量测试的失败、错误、跳过均为 0。

事务验证使用 H2 的 MySQL 兼容模式，身份上下文和执行面客户端使用测试替身。未连接真实 MySQL 或 Kubernetes 集群，未模拟浏览器丢失响应。隔离回放和故障注入不计入 Maven 测试数。

### 网格拓扑查询的回归验证

```powershell
$tests = 'MeshTopology*Test,MetricsService*Test,TenantMetricScopeTest,AppMonitor*Test,ExpansionUsage*Test,PermissionCrossCheckTest,InternalEndpointCrossCheckRunnerTest,GatewayAuthorizationManagerTest,BoundaryAuthorizationManagerTest'
mvn -o -fae -pl platform-api,k8s-server,platform-auth,platform-gateway -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae test
```

- **先固定旧行为**　新增 12 例服务测试、4 例身份与查询范围测试和 2 例并发测试。原实现和重构后各通过 14 个测试类的 93 例，按模块、类与用例名比对一致。另将 45 例拓扑测试打乱顺序，在默认环境和单处理器限制下分别回放，两版均通过。
- **身份与并发**　使用真实的 Spring 安全上下文、`AuthContext`、`TenantMetricScope` 和 `ThanosQueryClient`，在本地 HTTP 服务核对六条最终 PromQL。覆盖[平台原始查询](../../platform-api/src/test/java/com/coding/platformapi/metrics/MeshTopologyScopeTest.java#L210)、租户切换、[双租户同时查询](../../platform-api/src/test/java/com/coding/platformapi/metrics/MeshTopologyScopeTest.java#L158)和[缺少空间 UID 时不发送查询](../../platform-api/src/test/java/com/coding/platformapi/metrics/MeshTopologyScopeTest.java#L229)。正常等待、必需查询抛错后仍等待 waypoint、双租户并发三种场景在两版各重复 30 轮，共 180 次通过。
- **降级与结果**　[必需查询失败](../../platform-api/src/test/java/com/coding/platformapi/services/MeshTopologyServiceTest.java#L261)时检查异常类型与原始原因。P95、[L4](../../platform-api/src/test/java/com/coding/platformapi/services/MeshTopologyServiceTest.java#L275) 和 [waypoint](../../platform-api/src/test/java/com/coding/platformapi/services/MeshTopologyServiceTest.java#L299) 分别抛错时核对其余结果。另在隔离目录对五组指标样本分别覆盖六路查询的全部 64 种成败组合，连同窗口和命名空间边界，每版共回放 530 次。两版均正常返回 250 次、按预期抛错 280 次。按查询类型核对每版 3,180 次调用的参数与身份，响应字段、边和节点顺序、异常类型及原因均一致。
- **反向验证**　对隔离副本逐项引入 18 种错误，覆盖丢失异步身份、缺少一端过滤、串行查询、提前返回、错误降级、重复计边和分位数累加等，测试均能检出。
- **全量结果**　7 个后端模块共 4,584 例通过。与上轮报告比对，原有 4,566 例全部保留。调整测试换行后核对去除调试信息的字节码一致，再次通过 93 例定向测试。最终定向与全量测试的失败、错误、跳过均为 0。

本轮使用模拟的集群及分配 Mapper、本地 Thanos HTTP 替身和模拟的指标样本。未连接真实 Thanos、MySQL 或 Kubernetes 集群，未做线上并发容量评估。隔离回放、额外并发轮次和故障注入不计入 Maven 测试数。

### 组件探测的回归验证

```powershell
mvn -o -fae -pl platform-api -am "-Dtest=ClusterComponentServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
$tests = 'ClusterComponentServiceTest,ClusterComponentEndpointsTest,ClusterComponentCatalogTest,K8sComponentClientTest,WorkloadProbeOperationsTest,WorkloadProbeControllerTest,ComponentInstallServiceTest'
mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae test
```

- **先固定旧行为**　新增 7 例，覆盖[刷新遇到 401](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L112)、[同位置多个候选](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L129)、[空项与短响应](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L153)、多候选合并和 [Longhorn 告警顺序](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L243)。原实现和重构后的 `ClusterComponentServiceTest` 均通过 71 例。
- **顺序配对**　临时使用只允许顺序遍历的结果列表，旧实现首次调用 `get(0)` 即失败，重构后通过。当前 29 个目标仍一次发送，返回结果多出的尾项忽略。执行面接口和响应格式未变。
- **新旧对照**　两版各回放 2,605 组模拟场景、31,157 行组件状态，覆盖不同画像与能力快照、各长度的短响应、逐项失败和多候选混合结果。每次先核对可编辑字段顺序与当前配方一致，再按键归一化跨进程比较。请求内容、状态、功能阻断与告警顺序、缓存键、有效期和写入行为一致。
- **测试结果**　7 个定向测试类共 319 例通过。全量 7 个后端模块共 4,591 例通过，失败、错误、跳过均为 0。按模块、类和用例名与上一轮比对，原有 4,584 例全部保留。

本轮没有连接真实 Kubernetes 集群、Redis 或 MySQL。顺序访问检查、新旧对照和 R01-F17 并发回放使用本地临时夹具，未计入 Maven 测试数。

### 流水线渲染的回归验证

```powershell
$tests = 'PipelineRendererTest,PipelineRenderYamlTest,PipelineCanvasOperationsTest,PipelineCanvasTest,PipelineNodeRegistryTest,BuiltinNodesTest,PipelineRunOperationsTest,PipelineRunConverterTest,TektonSchedulingTest'
mvn -o -fae -pl k8s-core -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -fae -pl k8s-core -am "-Dtest=$tests" "-Dsurefire.failIfNoSpecifiedTests=false" '-Djunit.jupiter.testmethod.order.default=org.junit.jupiter.api.MethodOrderer$Random' '-Djunit.jupiter.execution.order.random.seed=840011' test
mvn -o -fae test
```

- **先固定旧行为**　先补 7 例图校验与任务控制测试、3 例真实节点 YAML 测试，原实现通过 9 个测试类的 148 例。再用[同一 Git 实现换用测试类型编码](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRendererTest.java#L108)检查输出归属。旧实现漏掉提交结果，该例按预期失败。下沉声明后，正常顺序和打乱方法顺序各通过 149 例。
- **输出和挂载**　检查 [Git 提交与凭据](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRenderYamlTest.java#L25)、[普通与收尾任务交错时的工作区](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRenderYamlTest.java#L61)、[镜像引用、摘要及时间戳标签](../../k8s-core/src/test/java/com/coding/k8score/pipeline/PipelineRenderYamlTest.java#L97)。逐项核对脚本变量与结果路径，确认未声明结果的节点不输出 `results`。
- **新旧对照**　用相同的固定时间和七种内置节点分别回放 1,305 组场景。643 份完整 YAML 逐字节一致，662 组拒绝场景的异常类型、业务码和消息一致。另在隔离副本中分别调换镜像结果路径、漏绑额外工作区、打乱依赖顺序和改变错误优先级，四种偏差均被测试检出。
- **结构与全量验证**　按原口径复核，`render` 由 114 行降至 30 行，新增的七个私有步骤最长 21 行，本次改动的方法控制结构最多两层。全量 7 个后端模块共 4,602 例通过，原有 4,591 例全部保留，新增 11 例。最终定向和全量测试的失败、错误、跳过均为 0。

本轮使用本地画布、模拟连接与真实的 Tekton 模型序列化。未向真实集群提交 PipelineRun，未执行 Git 克隆、镜像构建或推送。临时对照、故障注入和四项风险的额外检查不计入 Maven 测试数。

### 应用清单渲染的回归验证

先补充 12 个用例，再调整生产代码。[节点与清单](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppRenderServiceTest.java#L108)新增 7 例，[GPU 额度和调度](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppRenderGpuTest.java)新增 4 例，[Helm 本地渲染](../../k8s-server/src/test/java/com/coding/k8sserver/helm/HelmRunnerTest.java#L307)新增 1 例。重构前后分别从根目录执行以下定向测试。

```powershell
mvn -pl k8s-server -am "-Dtest=AppRenderServiceTest,AppRenderGpuTest,AppGpuReleaseTest,AppApplyServiceTest,AppWorkloadValuesTest,AppWorkloadChartRenderTest,AppTargetGuardTest,ManifestInspectorTest,HelmRunnerTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

- **定向测试**　两轮均通过 125 例，包括 34 个本地 Helm 模板用例。覆盖逐节点清理、失败后继续与异常中止、GPU 额度复用范围、命名空间、资源重名、旧资源标记和问题顺序。
- **新旧对照**　使用相同的 230 组模拟输入和 12 组真实 Helm 本地渲染输入。逐项比较清单原文、对象引用、问题列表及抛出异常的类型和消息，结果一致。其中 23 组损坏的旧清单仍向外抛出解析异常。另在隔离副本中故意改变调度校验、额度复用、命名空间和错误处理等行为，9 个测试检出差异。
- **结构与全量测试**　JDK 21 语法树复核入口为 26 行，四个直接步骤最长 32 行，控制结构最多两层。根目录 `mvn test` 通过全部 7 个后端模块，共 4,619 例，其中 k8s-server 1,156 例。定向和全量测试均无失败、错误或跳过。

使用本地 Helm 和内置 Chart，未连接真实集群执行发布或删除。独立对照和故障模拟不计入 Maven 测试数。R01-F04、R01-F22 和 R01-F23 在该阶段维持原有行为，后续已另行修复。

### 应用晋级计划的回归验证

先在 [AppPromotionPlanTest](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java#L105) 补 7 个现状用例并扩充未选服务的断言，原实现通过 310 例定向测试。再加 1 个[规整结果换序用例](../../platform-api/src/test/java/com/coding/platformapi/app/AppPromotionPlanTest.java#L135)，单跑该类的 13 例，只有新增用例失败。当前规整器保持输入顺序，测试特意反转返回列表，原实现将 `DB` 的类型错误报给了 `MODE`，改为按变量名校验后正确报告 `DB`。

重构前后在根目录执行以下定向测试。

```powershell
mvn -pl platform-api -am "-Dtest=AppPromotionPlanTest,AppPromotionServiceTest,AppReleasePipelineTest,AppReleaseServiceTest,AppReleaseExecutorTest,AppServiceDesiredTest,AppEnvResolverTest,AppPendingTest,AppCanaryTest,NodePortAllocatorTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

- **定向测试**　整改后 311 例全部通过。覆盖缺失变量与绑定顺序、重复和多余绑定、依赖引用、草稿保留、灰度限制、跨服务错误顺序及异常后继续处理。
- **新旧对照**　使用实际规整器比较 4,560 组输入。先核对草稿补丁有更新时间，再排除每次运行生成的时间戳。快照、预览明细、草稿补丁和问题列表及其顺序全部一致。
- **发布范围**　在本地模拟外部依赖，分别用新旧实现构造预览请求及快照反序列化后的执行请求。仅选择 `api` 时，两种请求都包含 `side` 的线上镜像，均未带入其草稿镜像。R01-F24 至 R01-F27 在该阶段维持原有行为，后续已另行修复。
- **结构与全量测试**　JDK 21 语法树复核 `build` 从 108 行降至 75 行，两个辅助方法分别为 19、31 行，控制结构最多两层。根目录 `mvn test` 通过全部 7 个后端模块，共 4,627 例，其中 platform-api 2,655 例。整改后定向和全量测试均无失败、错误或跳过。

独立对照和请求构造验证不计入 Maven 测试数。未连接实际业务数据库或 Kubernetes 集群执行晋级。

### 容器终端的回归验证

- **执行面**　[PodExecWebSocketHandlerTest](../../k8s-server/src/test/java/com/coding/k8sserver/components/PodExecWebSocketHandlerTest.java) 22 例。覆盖两条路由的凭据选择、初始尺寸和退出监听失败、断线与撤权、UTF-8 跨分块、退出帧顺序和下载字节校验。
- **API 和网关**　[PodExecRelayLifecycleTest](../../platform-api/src/test/java/com/coding/platformapi/components/PodExecRelayLifecycleTest.java) 13 例。覆盖上游首帧早于异步握手完成、就绪前输入的顺序与容量限制、握手中撤权、关闭原因和两端资源释放。连同执行面、授权、心跳和网关长连接等，定向测试共 76 例通过。
- **前端**　[PodTerminal 组件测试](../../platform-web/src/components/__tests__/podTerminal.test.ts) 10 例，包含就绪、超时、退出和重连。进入 `platform-web` 执行 `node --experimental-strip-types --test "src/**/*.test.ts"`，335 例全部通过。`npm run type-check` 和 `npm run build-only` 均通过，构建产物输出到临时目录，Vite 提示部分分块超过 500 kB。
- **结构与全量测试**　JDK 21 语法树复核 `connect` 从 101 行降至 51 行，两个后端处理器的方法内控制结构最多两层。根目录 `mvn test` 通过 7 个后端模块共 4,667 例。上述最终测试均无失败、错误或跳过。

另在本机通过两个实际 WebSocket 连接串联 API 中继和执行面。模拟执行连接，逐字节核对 36,000 字节的文本和二进制数据，初始尺寸失败时确认审计为 `FAILED`。再用项目的 Fabric8 客户端连接本地模拟的 Kubernetes 端点，检查终端命令参数、输入顺序、窗口尺寸、退出码及连接关闭。终端输出和文件下载各 100,000 字节，分别与源数据一致。联调不计入 Maven 用例数，未连接真实集群。

### 快照读取的回归验证

- **修复前复现**　先在原实现上运行新增回归。执行面 11 例、调度和 API 侧 7 例未通过，覆盖误报读取成功、丢失卷继续准备 Pod、等待和失败信息透传。
- **创建与读取**　[执行面测试](../../k8s-core/src/test/java/com/coding/k8score/operations/snapshot/SnapshotAutomationOperationsTest.java)和[创建回执测试](../../k8s-core/src/test/java/com/coding/k8score/operations/snapshot/SnapshotCreationReceiptTest.java)共 29 例。覆盖同名资源替换、创建前版本、延迟绑定、实际挂载、命令和退出状态。最后一轮可以确认已经完成的读取，缺少 PVC 或 Pod 时不会新建。
- **调度与清理**　[调度测试](../../k8s-server/src/test/java/com/coding/k8sserver/services/SnapshotAutomationWorkerTest.java)和[恢复验证测试](../../k8s-server/src/test/java/com/coding/k8sserver/services/SnapshotVerificationWorkerTest.java)共 15 例。其中 3 例通过两个本机模拟 Kubernetes API 端点区分租户和管理端，核对正常挂载、挂载到其他目录和 `Lost`。检查带资源版本的删除请求，并确认 Pod 消失前不删除 PVC。
- **提示与通知**　[提示过滤](../../platform-common/src/test/java/com/coding/common/models/k8s/SnapshotRunMessagesTest.java)、[历史查询与权限](../../platform-api/src/test/java/com/coding/platformapi/services/SnapshotAutomationServiceTest.java)及[失败通知](../../platform-api/src/test/java/com/coding/platformapi/services/SnapshotFailureNotifierTest.java)共 17 例。检查存量错误、清理重试、人工核对、通知投递错误及日志异常信息。
- **验证范围**　以上用例连同存储驱动、权限、Mapper 和接口模型等定向测试共通过 152 例。JDK 21 语法树复核，`verify` 主流程为 12 行，四个步骤分别为 26、40、22 和 32 行，控制结构最多两层。

根目录 `mvn test` 通过 7 个后端模块共 4,709 例。最终定向和全量测试均无失败、错误或跳过。模拟 Kubernetes API 的用例已计入上述数量，未连接真实集群和业务数据库，未向外部渠道发送通知。

### 平台与集群概览的回归验证

- **修复前复现**　先在原实现上运行新增测试。执行面有 4 例未通过，API 有 16 例断言失败和 3 例查询异常，前端 3 例缺少局部缺数提示。原实现的探活与采样重叠测试已通过。
- **空空间和权限**　[集群聚合测试](../../k8s-core/src/test/java/com/coding/k8score/operations/core/ClusterAggregationOperationsTest.java)核对只有空空间、资源和空空间混合、两次读取间名单变更、名单查询失败等情况，1 个和 100 个命名空间均执行固定 10 次列表查询。[执行面接口测试](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ClusterAggregationRouteTest.java)用 Fabric8 客户端访问本机模拟 Kubernetes API，验证空空间经过 JSON 往返仍保留零值、Namespace 查询被拒时整次聚合失败、无权访问集群时不获取管理客户端。
- **缓存和范围**　[集群概览测试](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterServiceTest.java)使用真实缓存编解码和内存 Redis 替身，核对总数、空间索引和资源明细一致，命中时无单空间补采。[批量读取测试](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceStatServiceTest.java)覆盖错键、互换和租户按空间降级。[集群分类测试](../../platform-api/src/test/java/com/coding/platformapi/services/overview/ScopeSummaryServiceTest.java)验证仅按集群索引统计空空间，避免为了分类发起逐个查询。
- **并发与故障**　[平台总览测试](../../platform-api/src/test/java/com/coding/platformapi/services/overview/PlatformOverviewServiceTest.java)覆盖同名空间隔离、系统名单优先级、缺行、错名、重复、中间件混合状态、应用或告警查询失败以及全部集群不可用。通过同步信号、线程身份和调用顺序验证探活与采样重叠，禁用集群不参与采样。单独复跑该并发用例 40 次，默认并行度下 30 次、公共线程池并行度设为 1 时 10 次，均通过，不重复计入测试总数。另以两个集群交叉组合 100 组中间件状态，逐项核对各状态总数与明细之和，全部一致。
- **展示**　[前端回归](../../platform-web/src/components/overview/__tests__/platformOverview.test.ts)覆盖缺数范围、旧响应兼容及中间件与 Pod 的明细跳转。前端 `node --experimental-strip-types --test "src/**/*.test.ts"` 共 339 例通过，`npm run type-check` 和 `npm run build-only` 均通过，构建仍提示部分产物超过 500 kB。另在内存中用模拟响应挂载平台总览和计数组件，核对正常零值、部分降级、中间件全部缺失和所有集群离线。
- **结构**　JDK 21 语法树复核，`overview` 由 96 行降至 48 行，单集群采样 27 行、跨集群合计 40 行、应用和告警各 16 行。本次调整的控制结构最多两层。入口直接安排采样、合计和两项查询，统计转换与校验复用独立方法。

后端定向测试通过 281 例。根目录 `mvn test` 通过 7 个模块共 4,744 例。上述后端定向、全量及前端测试均无失败、错误或跳过。验证使用本机模拟服务和测试替身，未连接真实集群、生产 Redis 或业务数据库。部署后执行面原管理身份需要具备列出 Namespace 的权限，旧概览快照沿用 45 秒缓存期限。

### 外部客户端的回归验证

- **修复前复现**　先在原实现上跑首批 15 例 JDBC 测试，10 例断言失败，1 例因 PKCE 校验抛出异常，原有 24 例通过。用模拟接口运行 Vue 表单脚本，6 个场景中 5 个未通过。后续补测复现了只改名称也会丢失令牌时长的毫秒部分，以及表单回传未修改的整秒值。
- **保存与认证**　[外部客户端测试](../../platform-auth/src/test/java/com/coding/auth/service/ExternalClientUpdateTest.java)使用 Spring 注册客户端表、独立 H2 内存库和 JDBC 仓库，保存后重新读取。覆盖过去和未来的到期时间、启停标记、令牌配置、历史授权项、PKCE、认证方式、共享公钥地址与密钥轮换。通过 [AUTH 配置的认证提供器](../../platform-auth/src/main/java/com/coding/auth/config/AuthorizationServerConfig.java#L438)验证启用中的客户端原密钥可用、过期后改名仍被拒绝、主动重置后新密钥可用。另复跑[管理服务](../../platform-auth/src/test/java/com/coding/auth/service/ClientAdminServiceTest.java)、[启用过滤](../../platform-auth/src/test/java/com/coding/auth/client/EnabledOnlyRegisteredClientRepositoryTest.java)和[管理仓库](../../platform-auth/src/test/java/com/coding/auth/repository/ClientAdminJdbcRepositoryTest.java)测试。
- **新旧实现对照**　对六项修复之外的行为，使用相同输入比较授权、认证、回调、有效期、签名与加密配置和校验错误。新建成功 976 组、编辑成功 1,668 组、拒绝新建 7,136 组、拒绝编辑 6,444 组，共 16,224 组无差异。新建时间只检查是否生成，随机密钥及版本标识按是否生成、是否复用和密钥长度核对。对照使用测试替身，不比较随机内容。
- **表单**　[9 例前端单测](../../platform-web/src/components/oauthclient/__tests__/oauthClientForm.test.ts)覆盖新建和回显、连续编辑、主动切换类型、共享地址、时长和回调。另用模拟接口运行 Vue 脚本 10 个场景，在内存中挂载编译后的模板，检查新建类型切换、连续编辑公共客户端、认证及公钥地址联动和内置客户端限制，均通过。
- **结构**　JDK 21 语法树复核，`assemble` 由 91 行降至 45 行，授权、认证、令牌时长、客户端配置分别为 12、17、17、41 行，签名、加密和客户端密钥分别为 19、23、8 行。上述方法的控制结构最多两层。

后端定向测试 44 例通过，`mvn -o -fae -pl platform-auth -am test` 包含依赖模块共 257 例通过。根目录 `mvn test` 通过 7 个模块共 4,764 例。前端 `node --experimental-strip-types --test "src/**/*.test.ts"` 通过 348 例。前后端测试均无失败、错误或跳过，各轮次数不累加。`npm run type-check`、新增测试的独立类型检查和 `npm run build-only` 均通过，构建仍提示部分产物超过 500 kB。密钥封装用测试替身，未连接真实 MySQL、生产密钥或第三方 OAuth 服务，未做浏览器端到端登录。

**刷新令牌联动复测**　[表单单测](../../platform-web/src/components/oauthclient/__tests__/oauthClientForm.test.ts#L78)新增 6 例，共 15 例通过。前端全量 354 例和 AUTH 定向 44 例均通过，无失败或跳过。类型检查和生产构建通过，仍有分包超过 500 kB 的提示。

使用 Playwright 在本机浏览器操作实际表单，通过隔离的测试入口调用 AUTH 的 Controller、Service 和 JDBC 仓库。168 种包含刷新令牌的注册组合按取消顺序展开为 224 条路径，均通过保存和回读。最后一项前置授权取消时每条路径只提示一次。两项同时存在时，先取消其中一项的 112 次操作均保留刷新令牌。56 次清空全部授权均被页面拦截，重新选择后能保存。直接提交无效组合时 AUTH 仍返回 `90017`。

另按注册方式 381 组、PKCE 与授权确认 1,210 组、签名与加密 1,113 组复跑新建、回读、改名和再次回读，均通过。三组分别验证，各维度未做全排列。浏览器测试使用 H2 内存数据库及临时生成的测试密钥，未连接部署环境、真实 MySQL 或第三方客户端，未验证网关鉴权和实际令牌签发。

### DaemonSet 就绪判定的回归验证

- **修复前后**　[副本与版本判定](../../k8s-server/src/test/java/com/coding/k8sserver/components/health/DaemonSetReadinessTest.java)和[安装等待](../../k8s-server/src/test/java/com/coding/k8sserver/components/health/ComponentReadinessTest.java)新增 6 个测试，原实现上均断言失败。既有离线场景补齐控制器修订记录和 Pod 版本标签。修复后连同[运行期诊断](../../k8s-server/src/test/java/com/coding/k8sserver/components/health/ComponentDiagnosticsTest.java)共 31 个测试通过，无失败、错误或跳过。
- **安装等待入口**　通过本机模拟 Kubernetes API 另验 18 组输入，覆盖手动删除与滚动更新、零目标、控制器代次、计数矛盾、在线旧版本、离线豁免和修订记录读取被拒。另用同一命名空间的两个 DaemonSet 验证首轮版本不一致时重试，第二轮按各自 UID 核对版本。每轮只读取一次该命名空间的 Pod 和修订记录，重复的离线节点只提示一次。
- **验证范围**　根目录 `mvn test` 共 4,770 个测试通过，失败、错误、跳过均为 0。包含本机 Helm 渲染 Prometheus Chart 和模拟集群验收，未在真实集群安装或升级组件。

### 外部网关的回归验证

- **修复前**　API 首轮复现 18 个断言失败，执行面首轮复现 8 个断言失败和 2 个异常，前端端口表原校验未通过 3 组新增断言。另补充清理权限、首次创建冲突及删除后旧写入的回归用例。
- **后端**　根目录 `mvn test` 共 4,822 个测试通过，无失败、错误或跳过。相关 9 个测试类共 401 个测试，覆盖[表单与异步结果](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java)、[清理请求](../../platform-api/src/test/java/com/coding/platformapi/k8s/K8sComponentClientTest.java)、[监听规则](../../platform-common/src/test/java/com/coding/common/models/k8s/GatewayListenerRulesTest.java)、[发布批次](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L654)及[版本条件与重试](../../k8s-server/src/test/java/com/coding/k8sserver/components/install/IstioLifecycleTest.java)等。确认末条 Gateway 发布存在 443 冲突时，整批不会执行 Helm。
- **前端**　在 `platform-web` 运行全部 62 个 `*.test.ts` 文件，359 个测试通过，无失败或跳过，含[端口表单](../../platform-web/src/utils/__tests__/istioPorts.test.ts)。`npm run type-check` 和 `npm run build` 通过。另用临时脚本执行 [Vue 表单提交](../../platform-web/src/components/cluster/ClusterComponentsPanel.vue#L1021)，安装、编辑、升级各 12 个场景通过，核对错误拦截和实际提交的端口值。
- **本机集成**　使用 Kubernetes `apiextensions-apiserver` v0.32.3、临时 etcd 和[内置 Gateway CRD](../../k8s-server/src/main/resources/charts/components/gateway-api/1.6.2/chart/templates/gateway.networking.k8s.io_gateways.yaml)，通过项目 Java 客户端完成 14 个检查点。验证首次创建竞争、并发修改后重读、Harbor 更换域名和重复清理、最后一条监听退出、重新创建和旧监听裁剪。另验证旧版本删除被拒绝，以及 UID 能阻止已删除网关被旧请求重建。
- **范围**　入口 Service 使用本机模拟响应。临时集成脚本不属于仓库测试套件。未连接部署集群，也未在浏览器操作页面或验证真实 Istio 转发、证书握手和镜像推拉。版本条件保护单个 Gateway 对象，Helm 发布和 Gateway 写入仍为两个步骤。

### 告警投递的回归验证

- **修复前**　原实现上先后加入分发和并发用例，复现 14 个断言失败。继续补测渠道在退避期间停用、无效邮箱与有效邮箱混用、逐级回退，以及通知类型不支持时部分事件没有拿到锁的情况。
- **后端**　[渠道和收件人](../../platform-api/src/test/java/com/coding/platformapi/services/AlertDispatchServiceTest.java)、[来源匹配](../../platform-api/src/test/java/com/coding/platformapi/notify/AlertNotifyContextServiceTest.java)、[并发与幂等](../../platform-api/src/test/java/com/coding/platformapi/services/AlertDeliveryConcurrencyTest.java)和[中断检查](../../platform-api/src/test/java/com/coding/platformapi/notify/AlertDeliveryRecoveryTest.java)等定向测试共 204 个通过。根目录 `mvn test` 覆盖 7 个测试模块，共 4,850 个测试通过。两轮均无失败、错误或跳过，数量不累加。使用 H2 的 MySQL 兼容模式执行实际 Mapper XML，核对有条件领取、过期事件过滤、去重和终态保护。
- **本机集成**　用独立的本机 Redis、两个 Redisson 客户端和临时 SMTP 接收端另验 9 个场景，均通过。两个客户端以相反顺序同时提交相同的一组事件，20 轮均只发一封，完成后两把锁均已释放。检查邮件信封与正文，确认同名规则按租户隔离、坏地址不阻断同级可用邮箱，无可用邮箱时才逐级回退。模拟拒收三次，投递记录和应用日志均未出现响应里的邮箱或主机名。
- **前端**　在 `platform-web` 运行 `node --experimental-strip-types --test "src/**/*.test.ts"`，62 个测试文件共 359 个测试通过，无失败或跳过。`npm run build` 含类型检查，构建通过，仍有分包超过 500 kB 的提示。另在内存中渲染[告警列表与详情](../../platform-web/src/views/AlertView.vue#L408)，各自验证四种投递状态和没有记录的情况，共 10 项通过。
- **范围**　本机集成与模板渲染使用临时脚本，未加入默认测试套件。Prometheus 使用模拟响应，未连接真实 MySQL、部署集群或外部邮件服务，未进行浏览器端到端验证。邮箱检查只确认语法，无法保证收件服务器接受或邮件最终到达。

### 应用环境变量解析的回归验证

- **先补回归**　新增 19 个测试用例，分批在原实现上验证，14 个复现问题，另 5 个固定已有行为。覆盖[整段直绑和跨行复用](../../platform-api/src/test/java/com/coding/platformapi/app/AppEnvResolverTest.java#L166)、[失败行的编号和错误顺序](../../platform-api/src/test/java/com/coding/platformapi/app/AppEnvResolverTest.java#L192)、[保留前缀](../../platform-api/src/test/java/com/coding/platformapi/app/AppServiceDesiredTest.java#L107)、[稳定版和灰度版隔离](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleasePipelineTest.java#L161)、[回滚写入前拦截](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java#L1571)及两类工作负载的变量解析。
- **后端测试**　根目录执行 `mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=App*Test,ManifestApplierTest" "-Dsurefire.failIfNoSpecifiedTests=false" test`，执行面 168 个、API 565 个，共 733 个通过。根目录 `mvn test` 覆盖 7 个测试模块，共 4,869 个通过。两轮均无失败、错误或跳过，数量不累加。
- **兼容性**　用改动前后的编译结果对比 10,092 组输入，覆盖普通值、模板、旧类型、同名依赖与服务、缺失字段及配置文件。排除有意修复的场景，保存内容、引用集合、注入顺序和错误列表逐项相同。按单次展开规则另验 28,562 组美元符号、括号、原生引用与多个隐藏变量的组合，包含长文本，结果与分段展开的预期一致。
- **清单验证**　36 个工作负载渲染测试均实际执行 Helm。另在本机串联 API 规范化、变量解析、`AppWorkloadValues`、YAML 序列化、`helm template` 和 `ManifestApplier.parse`，复核 Deployment 和 StatefulSet 的变量类型与顺序。[已有基线](../../k8s-server/src/test/resources/app-workload-baseline/service.yaml#L101)只修改三处字符串引号，修改前后解析出的 6 个资源对象相等，配置哈希一致，[逐字对比](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppWorkloadChartRenderTest.java#L403)仍保留。
- **范围**　语法树复核本次变动的生产与测试方法，控制结构最多两层。对照测试和展开模拟使用本地临时程序，未加入默认测试套件。未连接真实 Kubernetes 集群、读取实际 Secret 或在 Pod 内验证运行时展开。

### GPU 验收结果判定的回归验证

- **先补回归**　第一批新增 53 例，在原实现上执行，35 个断言失败，3 个因日志读取异常出错，15 个固定原有行为。后续覆盖[长驱动版本异常](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationEvaluationTest.java#L71)、[读取日志期间的同名替换](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationEvaluationTest.java#L211)、[空日志与释放查询被拒](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationWorkerTest.java#L378)、[临时用量与历史快照](../../platform-common/src/test/java/com/coding/common/models/k8s/gpu/GpuValidationGroupsTest.java#L94)等边界。四个核心测试类由 27 例增至 89 例。
- **事务与串行**　使用 H2 的 MySQL 模式和原 Mapper XML。[两个 Worker](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationWorkerTest.java#L438)同时在事务外确认原任务释放，只启动一个新任务。[推进事务回滚](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationWorkerTest.java#L482)后保留已提交的选点和尝试身份。另核对[重试上限](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationWorkerTest.java#L613)及[按 UID 和资源版本前台删除](../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationEvaluationTest.java#L243)。
- **兼容性**　用本地临时程序对照改动前后的实现，覆盖 amd64、arm64、默认仓库与镜像代理、默认和指定 RuntimeClass。32 份 Job 清单序列化后逐字相同。3,200 组镜像 ID、设备型号及显存边界组合的状态、原因、身份和设备字段相同，通过时的计算结果相同。验证旧分组快照可读取，临时余量和补读 UID 不进入创建请求。对照范围不含本次有意纠正的异常场景。
- **专项**　根目录执行 `mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=*Gpu*Test,*Dra*Test,MapperXmlBindingTest" "-Dsurefire.failIfNoSpecifiedTests=false" test`，5 个模块共 192 例通过，失败、错误、跳过均为 0。另用 24、4090、98176 三个随机种子打乱类和方法顺序，三轮分别通过 89 例。双实例争用、复测去重和事务回滚三个用例再重复 30 轮，90 次均通过。数量不累加。
- **补充核对**　本地对照 768 组调度诊断，覆盖同名资源前缀、其他调度限制、固定节点亲和性和抢占提示。42 条固定提示原样保留，213 条带模拟内部信息的提示均过滤掉附加内容。
- **全量与范围**　仓库根目录 `mvn test` 覆盖 7 个测试模块，共 4,931 例通过，失败、错误和跳过均为 0。语法树复核本次改动方法的控制结构最多两层。使用本地模拟 Kubernetes 接口和 H2，未连接真实集群、GPU 或 MySQL。原有 89 行测试的整理仍按 [R01-31](#r01-31-gpu-验收任务恢复与删除) 单独讨论。

### 投影卷字段转换的回归验证

- **先补回归**　原转换实现跑 9 例，3 例复现空选择器丢失。API 首轮 104 例中 47 例失败，覆盖空来源、多选、文件冲突及权限等问题。用旧的表单回填与校验逻辑跑 6 例，2 例失败。后续先复现再修复[文件与目录冲突](../../platform-api/src/test/java/com/coding/platformapi/services/validation/ProjectedVolumeValidatorTest.java#L151)、[切换选择方式残留的空字符串](../../platform-api/src/test/java/com/coding/platformapi/app/AppSchedulingTest.java#L145)和[空 Downward API 来源丢失](../../platform-web/src/utils/__tests__/workloadSubmit.test.ts#L50)。
- **后端专项**　根目录执行 `mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=Workload*Test,ProjectedVolumeValidatorTest,AppServiceDesiredTest,AppSchedulingTest,AppCopyBindingsTest,AppReleasePipelineTest,AppWorkloadChartRenderTest,BusinessPodPolicyTest,SecretConsumersTest,CertificateUsageServiceTest,GpuAndWorkerEndpointsTest,OpenApi*Test,AppWorkloadValuesTest,AppRenderServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false" test`，共 395 例通过，失败、错误、跳过均为 0。覆盖 ServiceAccountToken、ConfigMap、Secret、Downward API、ClusterTrustBundle 和 PodCertificate。[非法请求](../../platform-api/src/test/java/com/coding/platformapi/services/validation/ProjectedVolumeValidatorTest.java#L287)在创建、更新和 GPU 预览调用客户端前失败，应用同时覆盖保存和旧快照直接发布。
- **新旧对照**　排除有意修复的输入，穷举六种来源的 720 种排列。Deployment、StatefulSet、DaemonSet 共 2,160 份清单逐字一致，720 份应用卷列表相同。另对照 6 种密钥类型与 7 种非空文件组合、4 种选择器运算符及 27 组非投影卷输入，结果一致。对卷默认权限和三种文件权限分别测试 0–511 的全部合法值及 28 组越界配置，工作负载校验、应用保存和发布结果一致。
- **接口模型**　用项目的字段说明转换器本地生成前后各 65 个工作负载关联模型，差异仅为说明文字及三个权限字段的取值范围。
- **清单**　[两类工作负载模板](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppWorkloadChartRenderTest.java#L690)实际执行 `helm template`。另串联应用规整、快照 JSON 往返、`AppScheduling`、`AppWorkloadValues`、本地 Helm 和 `ManifestApplier.parse`。包含六种来源的九行配置在 Deployment 和 StatefulSet 中均保留所有字段和顺序。
- **前端**　`platform-web` 下执行 `node --experimental-strip-types --test "src/**/__tests__/*.test.ts"`，362 例全部通过。`npm.cmd run type-check` 和 `npm.cmd run build-only -- --outDir ../target/r01-25/web-dist-complete` 通过，Vite 提示主包超过 500 kB。另用 Vue 模拟渲染六种来源，检查切换、旧令牌提示与信任根选择器。真实 Element Plus 数字框覆盖四个权限位置各六组输入。
- **全量与范围**　根目录 `mvn test` 覆盖 7 个测试模块，共 5,013 例通过，失败、错误、跳过均为 0。专项包含在全量中。JDK 语法树复核本次涉及的 62 个生产和测试方法，控制结构最多两层。新旧对照、权限穷举、模型比较、跨模块清单及组件模拟使用本地临时程序。未连接真实 Kubernetes 集群、读取实际 Secret、申请证书或执行浏览器端到端测试。

### 节点对象转换的回归验证

- **先补回归**　原实现执行 57 例，19 例断言失败、8 例异常，覆盖单网段、异常上限、空标签、双栈、污点时间和内存单位等问题。前端原实现 8 例中 6 例失败。后续单独复现[列表空节点中断 GPU 发现](../../k8s-core/src/test/java/com/coding/k8score/operations/core/CoreV1NodeOperationsTest.java#L91)以及窄投影空项、写入空污点项问题。
- **后端专项**　根目录执行 `mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=CoreV1Node*Test,NodeLabelTaintUpdateTest,NodeServiceTest,NodeAddressRouteTest,NodeEvictionTest,*Gpu*Test,*Dra*Test,*ResourceSlice*Test,ClusterAggregation*Test,QuantityUtilTest,BoundaryAuthorizationManagerTest,InternalEndpointCrossCheckRunnerTest,ResourceAccessResolverTest,OpenApi*Test,MetricsServiceTest,*NodeController*Test,*NodePermission*Test,*EndpointAuth*Test" "-Dsurefire.failIfNoSpecifiedTests=false" test`，334 例全部通过，含节点核心 60 例，覆盖[供给条件](../../k8s-core/src/test/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverterTest.java#L219)、[污点顺序与生效时间](../../k8s-core/src/test/java/com/coding/k8score/operations/core/NodeLabelTaintUpdateTest.java#L93)、[内存单位与精度](../../k8s-core/src/test/java/com/coding/k8score/operations/core/CoreV1NodeOperationsTest.java#L118)、地址路由、权限及集群概览。
- **新旧对照**　组合 GPU 标签、Ready、封锁状态、内外网和运行时，排除本次有意调整的输入，仅忽略每次生成的 GPU 观测时间。2,016 组节点详情、租户地址及供给条件一致。每组再对照无切片、完整整卡、共享设备和新一代切片不完整四种情况，8,064 组设备清单与规格结果一致。
- **本地接口验证**　用两侧实际 Controller、API Service、Client 和 HTTP 传输验证标签及污点各自省略、`null`、空集合、非空集合的 16 种组合。模拟集群访问被拒绝，查询地址和写入均未进入集群操作。另用 Fabric8 对本地模拟服务执行 12 组编辑，应用实际生成的 JSON Patch 后核对标签、污点及其他节点字段。
- **前端**　`platform-web` 下执行 `node --experimental-strip-types --test "src/**/__tests__/*.test.ts"`，370 例全部通过，覆盖[保存与目标切换](../../platform-web/src/views/__tests__/nodeDetail.test.ts#L62)、[IPv6 地址和权限短路](../../platform-web/src/views/__tests__/nodeDetail.test.ts#L165)。另用临时脚本验证重读期间切换集群、重复提交、统计失败降级、无就绪候选时的选择及网关地址格式。`npm.cmd run type-check` 与 `npm.cmd run build-only -- --outDir ../target/r01-26/web-dist-complete` 通过，Vite 提示主包超过 500 kB。
- **全量与范围**　根目录 `mvn test` 覆盖 7 个测试模块，5,061 例通过，失败、错误、跳过均为 0。专项包含在全量中。JDK 语法树复核本次改动的 41 个 Java 生产及测试方法，控制结构最多两层。新旧对照和本地接口验证使用临时程序。未连接真实 Kubernetes 集群或 Prometheus，未执行浏览器端到端测试。

### OpenTelemetry 网关的回归验证

- **先补回归**　在原实现执行 76 例，48 例断言失败，无异常和跳过。修复后同一组全部通过。覆盖[两种导出器的独立设置](../../platform-api/src/test/java/com/coding/platformapi/components/install/OtelInstallHandlerTest.java#L47)、[快照回放](../../platform-api/src/test/java/com/coding/platformapi/components/install/OtelInstallHandlerTest.java#L80)、[状态回填](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L1334)、[身份与管道顺序](../../platform-api/src/test/java/com/coding/platformapi/components/OtelObjectsTest.java#L118)及[无效表单的零写入](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L2229)。
- **专项**　根目录执行 `mvn -o -fae -pl platform-api,k8s-server -am "-Dtest=Otel*Test,*ComponentInstall*Test,ClusterComponentServiceTest,*ComponentRecipe*Test,InstallValuesTest,*Telemetry*Test,*SecretConsumers*Test,*ClusterComponent*Test,*LogQuery*Test,*Tempo*Test,ValueTemplateTest,*Otel*Test,AppServiceInjectionTest,WorkloadServiceTest,*ComponentRelease*Test,K8sQuantityTest,*OpenApi*Test" "-Dsurefire.failIfNoSpecifiedTests=false" test`，624 例通过，失败、错误、跳过均为 0。包含[首次安装](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L2260)、[升级时首轮不继承附加资源](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L2691)和 [Secret 写入顺序](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L2661)。
- **发布清单**　对两种集群画像、日志开关、三种 Tempo 模式和两种 ES 证书开关组合生成 24 组新旧参数。除 ES 开关、仅追踪模板的日志设置和六个名称删除动作外，快照及各轮参数一致。用仓库内的 Chart 离线渲染 48 次 Operator 和 12 次 Tempo 发布，核对第二轮共 168 份附加资源及 Tempo 存储配置。
- **历史回放**　用上述 24 组旧值构造操作快照。每组连续执行省略表单、仅调副本数、关闭日志、重新启用日志、切换 ES 证书开关和再次省略表单。通过 JSON 反序列化、实际配方合并、处理器渲染和快照写入核对 144 次回放，首轮均未继承附加资源。
- **探针**　使用 Java Agent 2.32.0、Python 自动探针 0.66b1 与本机 OTLP 接收端，共 10 组新旧对照。传入已采样的父 Span，创建子 Span 并写一条应用日志。旧版仅追踪模板仍发出日志。新模板在两种网关日志开关下均只发链路，仅日志模板只发日志，两者都开时两种信号都收到，均无指标请求。
- **Collector 进程**　用官方 `otelcol-contrib 0.161.0 validate` 检查 24 份网关和 24 份边车配置。运行验证使用回环地址与本机模拟的 Kubernetes API。分别向新旧网关发送日志和链路，每种信号覆盖连接与 UID 匹配、缺少 UID、错误 UID、来源不符但自报 IP 一致四种情况。修复后仅匹配时取得租户归属和真实名称，未匹配时不保留六种自报名称。另用实际文件边车经 gRPC 投递，确认只收到启动后新增的日志且归属正确。
- **传输验证**　模拟 ES 批量写入接口和 Tempo 的 OTLP gRPC 接口。选择校验证书时，不受信的 ES 在旧配置下收到 4 条日志，新配置下收到 0 条，链路均正常送达。跳过校验或给本机验证进程提供测试 CA 后均可写入，HTTP 两种开关也均可写入。Tempo 单独启用证书校验时拒绝不受信的服务端，ES 写入不受影响。负向场景中的证书拒绝为预期结果，未调整系统信任库。
- **全量与范围**　根目录 `mvn test` 覆盖 7 个测试模块，5,126 例通过，失败、错误、跳过均为 0，包含上述专项。JDK 21 语法树复核本轮改动的 40 个 Java 方法，控制结构最多两层。新旧对照和本地进程验证使用临时程序。未在真实集群安装或升级，未连接真实 Tempo 或 Elasticsearch。

### 安装快照的回归验证

- **先补回归**　在修改实现前，后端 381 例中 24 例断言失败，前端 9 例中 8 例断言失败。原实现会重新选择同名桶，遗漏旧代理和地址中的认证信息，还会将升级表单恢复成首次安装默认值。增加缺失绑定、租户选择和接口字段测试后，又复现 4 个异常场景。
- **测试库处理**　核对两座集群的 22 条 OTel 记录。按集群、真实桶名和操作发生时的台账确认 11 条平台桶的 ID、租户和逻辑名，另有 10 条外部存储只需明确来源及实际桶名。试写回滚后提交 21 条更新，逐条核对 `tempoStorage` 之外的内容保持原样。仅安装采集器的 1 条未修改。没有变更表结构、存储桶、对象或凭据。
- **存储重放**　提交前后分别使用脱敏元数据、本地模拟存储和实际安装处理器验证。8 条绑定仍有效的记录正确使用原桶，10 条外部存储未调用平台发证。3 条历史记录指向已删除的桶，均在创建或发证前被阻止，包含删除后同名重建的情况。见[绑定测试](../../platform-api/src/test/java/com/coding/platformapi/components/install/ComponentSnapshotTest.java#L42)。
- **表单与渲染**　用[组件实际提交事件](../../platform-web/src/components/__tests__/componentInstallForm.test.ts)检查编辑、升级和失败重试。离线渲染 5 次 Harbor Chart，核对独立代理、修改端口、清空、重放和更换代理。分别渲染平台及外部存储的 Tempo Chart，核对实际桶名并检查模拟凭据未进入清单。
- **最终结果**　根目录 `mvn -fae test` 覆盖 7 个测试模块，5,159 例通过，其中安装和回填相关 4 个测试类共 388 例通过。前端 `node --experimental-strip-types --test` 执行 `src` 下 64 个测试文件，379 例通过。两侧均无失败、错误和跳过。前端 `npm run type-check` 与 `npm run build-only` 通过。未部署服务，未在真实集群安装组件或发放凭据。前端与 API 需一同更新，其他调用方也需改用 `bucketName`。
