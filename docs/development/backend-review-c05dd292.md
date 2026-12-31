# 后端复审逐项讨论清单

基线为 `c05dd292`，沿用[首次审查](backend-review.md)的检查口径，并按[项目规范](../../AGENTS.md)和[审查清单](../standards/review.md)补查分层、异常、契约标签及接口文档。首次报告和 CSV 保留原始数据。

**当前进度**　01–06、08–10 已整改，07 按启动初始化例外保留，[11–14](#数据库结构与升级) 已完成本地迁移演练，实库结果待核对。[R01 专项清单](backend-review-r01.md)已处理 R01-01 至 R01-29，其中 [R01-05 与 R01-27 合并为中间件重构专项](backend-review-middleware.md)。[两项 GPU 场景测试](backend-review-r01.md#测试场景)保留原结构，[27 项独立风险](backend-review-r01.md#独立风险)已修复。R02、R03 保留现状，[R04 空 catch](#r04-空-catch-复核)、[R05 审计异常](#r05-审计异常)和 [R06 流水线清理事务](#r06-流水线清理事务)已复核并整改，R07–R09 保留基线统计，[R10 客户端列表查询](#r10-客户端列表查询)已整改。[R11 至 R17](#r11-至-r17-生产代码复审) 已登记，[R11 业务异常消息](backend-review-r11.md)、[R12 异常日志脱敏](backend-review-r12.md)、[R13 客户端删除事务](#r13-oauth-客户端删除事务)、[R14 参数绑定错误提示](#r14-参数绑定错误提示)和 [R15 虚拟线程并发限制](#r15-虚拟线程并发限制)已整改，[R16 后端生产注释](#r16-复杂调用与嵌套调用注释)已复核并补充，R16-F01 至 R16-F04 已单独修复，[R17 集群组件卸载](backend-review-r17.md)已完成 R17-01 至 R17-06，其中 [R17-06](backend-review-r17.md#r17-06-其他组件逐项评估) 分五项接入条件卸载。编号固定，结论和复测结果记入对应讨论清单。优先级表示建议讨论顺序，与手册条款等级分开。不同项可能命中同一位置，不汇总为违规总数。

**本轮进度**　[R18](#r18-新开命名空间的执行期限)、[R19](#r19-响应和业务记录中的技术异常)、[R20-01](#r20-01-轮询中断与空口令)、[R20-02](#r20-02-未完成操作恢复与凭据一致性)、[R21-01](#r21-01-六层嵌套)、[R21-02](#r21-02-五层嵌套)、[R21-03](#r21-03-四层嵌套)、[R21-04](#r21-04-三层嵌套)、[R21-05](#r21-05-组件状态合成)、[R21-F01](#r21-f01-calico-ipam-地址统计)、[R21-F02](#r21-f02-jws-签名与验签的密钥检查)、[R22](#r22-公开方法的参数说明) 和 [R22-F01](#r22-f01-节点驱逐布尔参数顺序) 已完成。[R23、R24、R27、R28](#后端复审收尾) 已处理，本次后端复审结束。R17 的[真实集群验收](backend-review-r17.md#真实集群验收待办)仍待执行，代码复审后单独安排。

## 01–02 请求异常与响应安全

依据为 [Java 编码](../standards/java.md)、[安全边界](../standards/security.md)和[接口契约](../standards/api.md)。

### 01　异常原因强制转换（P1，2 处）

基线中 AUTH 第 92 行和 k8s-server 第 124 行直接将请求体读取异常的原因转为 `InvalidFormatException`。修复前用截断的 JSON 复现了类型转换异常，用空请求体复现了空指针异常。两个场景最终都由框架返回 HTTP 400。

**处理决定**　[AUTH](../../platform-auth/src/main/java/com/coding/auth/config/GlobalExceptionHandler.java#L77) 和 [k8s-server](../../k8s-server/src/main/java/com/coding/k8sserver/configs/GlobalExceptionHandler.java#L89) 用 `instanceof` 判断直接原因，仅用于保留 HTTP 状态。遇到 `InvalidFormatException` 返回 200，其余读取失败返回 400。[API](../../platform-api/src/main/java/com/coding/platformapi/configs/GlobalExceptionHandler.java#L72) 沿用 HTTP 200。

### 02　响应拼入原始输入值（P1，3 处）

基线中 API 第 75 行、AUTH 第 97 行和 k8s-server 第 128 行将字段路径、原始值和 Java 目标类型拼入提示。已用模拟值复现回显行为。

**处理决定**　三处全局处理器共用[错误码 1003 的固定提示](../../platform-common/src/main/java/com/coding/common/exception/EnumResponseType.java#L20)“请求体格式不正确，请检查后重试”，`data` 为空。处理器日志只记录原因类型，避免记录含原始输入的异常消息和堆栈。Secret、告警 Webhook 的专用响应及其他参数校验提示保持原样。

## 03–05 API 分层

依据为[接口与分层](../standards/api.md)。基线中 03 和 04 都涉及 ResourceLookupController，03–05 去重后共 8 个 Controller。

| 编号 | 基线问题 | 整改结果 |
|---|---|---|
| 03 · P1 | 4 个 Controller 直接依赖 Client，ResourceLookupController 直接调用网关并硬编码执行面路径 | [GPU 配额](../../platform-api/src/main/java/com/coding/platformapi/services/GpuQuotaService.java)、[GPU 验收](../../platform-api/src/main/java/com/coding/platformapi/services/GpuValidationService.java)、[节点扩容](../../platform-api/src/main/java/com/coding/platformapi/services/WorkerExpansionService.java)、[工作负载 GPU](../../platform-api/src/main/java/com/coding/platformapi/services/WorkloadGpuService.java) 分别通过独立 Service 调用原 Client。资源检索的路径和请求封装移到 [K8sResourceLookupClient](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sResourceLookupClient.java) |
| 04 · P1 | ResourceLookupController 与 MeshController 共注入 3 个 Mapper | [ResourceLookupService](../../platform-api/src/main/java/com/coding/platformapi/services/ResourceLookupService.java) 按有效租户检索应用和已分配命名空间，保留 12 个命名空间、3 秒扫描预算和 20 条结果上限。[MeshService](../../platform-api/src/main/java/com/coding/platformapi/services/MeshService.java#L132) 在查询集群能力前校验访问范围并负责组装追踪请求，拓扑默认时间窗由 [MetricsService](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java#L537) 处理 |
| 05 · P1 | AlertWebhookController 编排告警处理，ClusterController 处理组件操作、管理员判断及审计目标 | [AlertWebhookService](../../platform-api/src/main/java/com/coding/platformapi/services/AlertWebhookService.java) 校验共享密钥、解析、落库、分发并决定是否重试，入口按结果映射 HTTP 状态。[ClusterOperationService](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterOperationService.java) 负责镜像源信息、操作人、组件查询、管理员校验和准入审计目标，入口保留审计注解 |

## 06–07 Java 内嵌 SQL

按 [JDBC 适用范围](../standards/database.md#jdbc-适用范围)复核，以下 5 条 SQL 均保留 JDBC。06 调整职责归属，07 保留原实现。

| 编号 | 基线情况 | 处理决定 |
|---|---|---|
| 06 · P2 | ClientAdminService 原有 1 条客户端 ID 查询和 2 条删除语句 | [ClientAdminJdbcRepository](../../platform-auth/src/main/java/com/coding/auth/repository/ClientAdminJdbcRepository.java) 补充框架缺少的列表及删除操作。[ClientAdminService.delete](../../platform-auth/src/main/java/com/coding/auth/service/ClientAdminService.java#L129) 在删除前校验内置客户端保护规则，列表优化见 [R10](#r10-客户端列表查询)，删除事务和授权清理见 [R13](#r13-oauth-客户端删除事务) |
| 07 · P2 | [JwkBootstrap 第 30、41 行](../../platform-auth/src/main/java/com/coding/auth/bootstrap/JwkBootstrap.java#L30)有 2 条启动初始化 SQL | 只对空表初始化，用单条语句写入一对密钥，主键冲突时保留已有记录。启动代码和 SQL 均不变 |

连接级锁 `MysqlIngressNamespaceLock` 依赖同一连接，`MysqlUserAdapter` 管理目标数据库用户。两者单独评估，未计入上述业务和初始化 SQL。

## 08–10 Java 契约和日志

依据为 [Java 编码及注释规范](../standards/java.md)。

### 08　缺少 @Override（P2，已补齐 7 处）

- 生产 4 处。为 [SnapshotCreationReceipt](../../k8s-core/src/main/java/com/coding/k8score/operations/snapshot/SnapshotCreationReceipt.java#L47) 的 `Watcher` 回调 `eventReceived`、`reconnecting`、`onClose` 和 [ResourceLookupController](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/namespace/ResourceLookupController.java#L27) 的 `accessBoundary` 补注解。
- 测试 3 处。为 [ClientAdminServiceTest](../../platform-auth/src/test/java/com/coding/auth/service/ClientAdminServiceTest.java#L46) 内存仓库的 `save`、`findById`、`findByClientId` 补注解。

本轮使用 JDK 21 编译器和 Lombok 注解处理器核对继承关系，仅检查源码中显式声明的方法。覆盖 7 个模块的 1,406 个生产文件和 491 个测试文件。整改前确认 7 处，整改后未发现漏标。

### 09　接口与抽象方法的 Javadoc 标签不全（P2，50 个文件、167 个方法已补齐）

整改前，148 个方法缺少共 256 条 `@param`，164 个缺少 `@return`，1 个方法声明了 4 种受检异常但缺少相应的 `@throws`。下表按方法签名去重。

| platform-data | k8s-server | platform-api | k8s-core | platform-common | platform-auth | platform-gateway |
|---:|---:|---:|---:|---:|---:|---:|
| 139 | 11 | 7 | 5 | 5 | 0 | 0 |

对照实现、Mapper XML、调用方和测试补齐标签。例如 [PlatformAppExecutionMapper.reopen](../../platform-data/src/main/java/com/coding/data/mapper/system/PlatformAppExecutionMapper.java#L140) 说明续跑条件和更新行数为 0 的含义，[JwtStrategy.parseToken](../../platform-common/src/main/java/com/coding/common/components/jwt/JwtStrategy.java#L43) 按接口声明逐项说明参数、返回值和 4 种受检异常。

### 10　JWK 解析失败日志（P2，已整改 1 处）

原实现记录 `kid` 和异常消息，缺少堆栈，且解析器的消息可能包含输入值。[JwkService](../../platform-common/src/main/java/com/coding/common/components/JwkService.java#L43) 改为传入脱敏异常对象，仅保留原异常类型名与栈帧，不附带原始消息、原因链或被抑制异常。记录主键仅在符合初始化或管理端生成格式时输出，其他情况显示“未知”。单条记录解析失败仍跳过，其他密钥按查询顺序加载。

## 数据库结构与升级

**状态**　安装脚本和增量迁移已在本地 MySQL 8.0.22 验证。现场反馈 SQL 已执行，实库验收结果尚未独立核对。下表是整改前的核对结果，实库统计和原安装脚本分开计算。

| 检查项 | 整改前状态 | 处理 |
|---|---|---|
| DB-01 发布说明 | 原安装脚本为 MEDIUMTEXT，实库为 VARCHAR(512)。普通发布合并 Git 正文和补充说明后可能超过上限 | 复用已有扩容脚本，保留历史说明 |
| DB-02 旧 GPU 表 | 实库 55 张表，其中 4 张属于已停用的专用准入和预占实现。旧表有 1 个级联删除外键 | 清理脚本独立执行，先删预占表，保留 `platform_gpu_validation_run` 及命名空间申请的 GPU 字段 |
| DB-03 外键（11） | 扩容主机通过 `job_id` 引用扩容任务，实库核对时无孤立主机 | 按关联表和列查找约束名。保留任务与主机的同事务登记、主键和主机名、IP、节点 UID 唯一约束 |
| DB-04 索引（12） | 5 个普通索引使用 `ix_`，2 个唯一索引名为 `code`、`username` | 核对旧索引列顺序和唯一性后重命名，保留索引定义 |
| DB-05 时间列（13） | 51 张保留表中，18 张已具备双时间字段，6 张可变业务表需要补充，27 张保留现状 | 中间件 Operator 安装记录和对象存储租户配额补 `created_at`。权限、命名空间申请和分配补 `updated_at`。快照计划补两列 |
| DB-06 主键（14） | 29 张字符串 ID、15 张有符号 BIGINT 自增 ID、7 张业务键或联合主键，均有主键 | 保留全部主键和引用，避免更改接口标识、业务唯一性及已有数据 |

### 旧库升级顺序

新库直接使用 [install.sql](../../platform-data/src/main/resources/db/install.sql)。以下步骤只适用于有对应历史结构的旧库。在低峰期核对目标库和待变更结构，备份表定义及受影响数据。MySQL DDL 会隐式提交，执行客户端遇错应停止。

1. [发布说明扩容](../../platform-data/src/main/resources/db/migration/V2026_12_12_2__application_release_commit_notes.sql)。长发布说明须在更新应用前具备存储空间。
2. [扩容外键和索引](../../platform-data/src/main/resources/db/migration/V2026_12_31_1__worker_and_index_names.sql)。先确认所有 `platform_worker_registration.job_id` 都能在 `platform_worker_expansion` 找到。若索引存在自定义变更，先核对列顺序、唯一性及新旧名称，避免名称冲突或漏改。
3. [业务记录时间](../../platform-data/src/main/resources/db/migration/V2026_12_31_2__business_record_times.sql)。迁移先加可空列，再设置新写入的默认值。历史时间不明时保留 NULL。租户命名空间的 `create_time` 仍用于[告警可见性判断](../../platform-data/src/main/resources/mapper/k8s/PlatformAlertEventMapper.xml#L34)和排序。
4. [清理旧 GPU 表](../../platform-data/src/main/resources/db/migration/V2026_12_31_3__retire_legacy_gpu_tables.sql)。确认所有旧准入和预占服务已停用，备份并验证这四张表可恢复。按顺序移除 `platform_gpu_pod_claim`、`platform_gpu_quota_scope`、`platform_gpu_quota_policy` 和 `platform_gpu_admission_member`，不关闭外键检查。

### 旧 GPU 准入权限和路由清理

2026-12-31 在测试管理集群通过平台权限页逐行软删除 `POST /cluster/gpu-quotas/enable-admission` 和 `POST /cluster/gpu-quotas/disable-admission`。同一权限组由 139 条变为 137 条，保留配额查询和配置接口。API 两次重载，网关两次收到权限刷新通知。其他旧库可使用[旧 GPU 准入权限清理脚本](../../platform-data/src/main/resources/db/migration/V2026_12_31_4__retire_gpu_admission_permissions.sql)，已通过页面清理的库无需重复执行。

现场另有一条旧准入 HTTPRoute，已无对应监听器和准入 Webhook。核对旧实现的归属标记、集群标识摘要、请求方法、匹配规则和目标服务，备份后按 UID 和资源版本删除。共享入口及其他路由未变。该操作只针对本次核实的对象，不随数据库迁移执行。

### 验收与回退

- 对照新装基线共 51 张表、618 列、51 个主键、44 个二级唯一索引、51 个普通索引、0 个物理外键。检查原列值、长发布说明、扩容冲突整批回滚和时间默认值。允许历史增量升级的列顺序不同。
- 回退前停止相关写入。按备份先恢复 GPU 父表再恢复子表。已写入新时间列的值先导出。按原定义反向重命名索引，核对无孤立主机后才恢复扩容外键。保留已扩容的发布说明列可兼容旧版，存在超过 512 个字符的记录时禁止缩列。
- 本地演练使用升级前的 12 张业务表定义、4 张 GPU 表的备份及合成的业务记录，覆盖中断续跑、重复执行、回退和再次升级。旧版写入 1,081 字符的说明报 MySQL 1406，升级和新装后均完整读回。上述结果不代表实库已升级。
- 相关测试 61 项通过。将测试进程的 MySQL 地址限定为本机后，在根目录执行 `mvn -o -fae test`，7 个模块共 6,483 项通过，失败、错误、跳过均为 0。

## R01–R10 待复核项

这些是筛查线索，不能按命中数量直接认定违规。破折号表示本轮未单列统计。

| 编号 | 检查项 | 生产 | 测试 | 复核重点 |
|---|---|---:|---:|---|
| R01 | [方法超过 80 行](backend-review-r01.md) | 29 | 2 | 生产涉及 25 个文件。含声明与注解，排除纯注释行。在 `840a2e61` 复扫数量一致。29 个生产方法已处理，2 个测试方法保留原结构。27 项独立风险已修复，见[独立风险复测](backend-review-r01.md#独立风险复测) |
| R02 | 超过 120 字符的物理行 | 969 | 756 | 包含文本块与注释，换行前核对字符串内容 |
| R03 | 通配符导入 | 141 | 188 | 检查静态导入与同名冲突 |
| R04 | [空 catch](#r04-空-catch-复核) | 48 | 4 | 本轮整改前生产 37 处，处理 15 处，保留生产 22 处和测试 4 处 |
| R05 | [捕获 Throwable](#r05-审计异常) | 2 | 0 | 业务调用保留 1 处，记录失败后原样抛回。审计阶段仅对普通异常降级，双重失败保留业务异常 |
| R06 | [方法级事务未显式指定 rollbackFor](#r06-流水线清理事务) | 39 | — | 保留 20 个文件的 39 处事务声明。修复流水线定时清理绕过事务代理的问题，失败日志脱敏 |
| R07 | 显式 Thread.sleep | — | 8 | 核对是否依赖时序，验证慢环境稳定性 |
| R08 | 公开方法或构造器无独立 Javadoc | 298 | 37 | 分别含 230、3 个构造器，排除继承契约和简单访问器后复核 |
| R09 | 枚举成员无独立 Javadoc | 239 | — | 涉及 26 个文件，先检查中文消息、构造参数和行内说明 |
| R10 | [客户端列表查询](#r10-客户端列表查询) | 1 | — | 原实现先查主键，再逐个调用 `findById`。现由管理仓库一次读取全部注册客户端 |

原始基线另有 100 处 WARN、3 处 ERROR 日志命中 `getMessage()` 使用模式，与 10 可能重叠。需排除预期降级和已有上层日志。当前生产代码的跨行统计见 [R12](#r12-异常日志脱敏)。AUTH 测试回调按此前决定保留。同名类型使用全限定名的情况按项目例外处理。

### R04 空 catch 复核

原始基线 `c05dd292` 中，生产代码有 48 处空 `catch`，其中 43 处带块内说明。未写块内说明的 5 处当时分布在 PodExecWebSocketHandler、PodExecRelayHandler、NamespaceGpuRequests 和 AuditTrail。后续复查按当前调用链判断，不根据注释数量认定问题。

在 `7f45e566` 上用 JDK 21 解析七个后端模块的 Java 语法树，按捕获块没有可执行语句统计，生产 37 处、测试 4 处。此次先加测试复现，再处理 15 处。整改后复扫 2,002 个 Java 文件，生产保留 22 处、测试保留原 4 处。

| 场景 | 修复前可复现的行为 | 处理与回归证据 |
|---|---|---|
| 租户链路查询 | 集群查询故障被当成集群已删除，可能只查到部分范围 | [TraceService](../../platform-api/src/main/java/com/coding/platformapi/trace/TraceService.java) 只跳过 `CLUSTER_NOT_EXIST`。其他错误在访问 Tempo 前上抛。无有效分配仍拒绝访问。[验证列表、详情和服务名查询](../../platform-api/src/test/java/com/coding/platformapi/trace/TraceServiceTest.java) |
| 中间件规格回写 | 集群确认后，实例台账写入异常或更新零行仍返回正常成功 | [MiddlewareService](../../platform-api/src/main/java/com/coding/platformapi/services/MiddlewareService.java) 保留 IK、指标和 Kibana 的写入顺序。未确认时按原租户范围回读，只补写一次，仍无法确认则提示核对配置、勿重复提交。操作记录保留集群成功事实和同步提示。[验证丢失回执、权限变化及持续写入失败](../../platform-api/src/test/java/com/coding/platformapi/services/MiddlewareProductContractTest.java) |
| 中间件附属资源清理 | 删除附属 CR、采集资源或凭据被拒时，实例仍可能被标为已删除 | [清理逻辑](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareResources.java) 接受 404，其他失败汇总后报告。平台保留实例、路由和桶供重试，卷和凭据仍遵循 `keepPvc`。创建失败补偿保留原异常。[Operator 回归](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/OperatorLifecycleTest.java)和 [Nacos 回归](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/NacosInstanceReadTest.java) |
| Operator 状态判定 | 一个工作负载就绪、另一个文档损坏时可以误报可用。大清单前部的资源还可能被截断 | [HelmRunner](../../k8s-server/src/main/java/com/coding/k8sserver/helm/HelmRunner.java) 保留成功清单全文并分离标准错误。[状态判定](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareOperatorInstaller.java) 忽略空段和纯注释，损坏时保留发布存在的事实，禁止判为可用、就绪或推断升级。[大清单回归](../../k8s-server/src/test/java/com/coding/k8sserver/helm/HelmRunnerTest.java)和[损坏清单回归](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MiddlewareOperatorInstallerTest.java) |

**脱敏日志**　GPU 观测、告警自检、Chart 镜像清单、安装包与源码预览临时资源清理仍按原规则降级。只记录必要的异常类型、状态码、内置 Chart 相对位置或计数，避免输出凭据、仓库地址、文件路径、SQL 和资源原文。可选 GPU 数据源缺少权限或资源时维持原处理。

**保留项**　保留输入解析与错误转换、重复授权幂等、可选数据和旧归档兼容等已有处理。流水线卷的到期时间无法确认时仍不删除。证书筛选、凭据解密、执行器停机和源码预览清理的 4 处测试捕获块及所在文件均未修改。

**清单验证**　使用 Helm 4.2.0 和空 kubeconfig，离线渲染目录中 7 个 Operator 的内置 Chart。3 份清单超过原有的 65,536 字符上限，默认排列下新旧逻辑均识别出各自的工作负载。用工作负载位于大段配置前的 70,153 字符清单复现了旧逻辑丢失头部的问题，修复后全文一致。

**回归结果**　先用旧实现复现异常，再运行定向测试及全量回归。新增 25 个测试方法，含参数化组合共 41 例。根目录 `mvn -o -fae test` 的 7 个模块共 5,308 例通过，失败、错误、跳过均为 0。前端用 `node --experimental-strip-types --test` 运行 64 个测试文件，379 例全部通过。集群错误、数据库故障和写入回执丢失使用本地服务或模拟对象验证，未连接真实 Kubernetes 集群和业务数据库。

### R05 审计异常

API 与 AUTH 共用 [AuditAspect](../../platform-common/src/main/java/com/coding/common/audit/AuditAspect.java#L72)。原实现会吞掉审计构建和写入阶段的 `Error`。回归测试还复现了读取动作码失败时，日志再次读取该属性导致原业务异常被覆盖。

| 业务调用 | 审计阶段 | 调用方收到的结果 |
|---|---|---|
| 正常返回 | 普通异常 | 保留原返回值，记录脱敏诊断 |
| 正常返回 | `Error` | 原样传播审计错误，不再记一次失败审计。业务变更可能已提交 |
| 抛出异常或错误 | 正常或失败 | 尝试一次失败审计，原样抛回业务异常。审计失败单独记录，不向原异常附加包含敏感信息的异常链 |

[写入失败日志](../../platform-common/src/main/java/com/coding/common/audit/AuditRecorder.java)仅保留格式和长度有效的动作码、已知结果、有效请求标识和异常类型。[目标解析](../../platform-common/src/main/java/com/coding/common/audit/AuditTargetResolver.java)继续按原规则降级，日志省略表达式和异常正文。原有审计入库字段不变。

[切面回归](../../platform-common/src/test/java/com/coding/common/audit/AuditAspectTest.java)覆盖异常对象、审计次数、敏感操作和上下文恢复。[事务回归](../../platform-api/src/test/java/com/coding/platformapi/services/AuditTransactionIntegrationTest.java)使用 H2、实际 Mapper XML 和 Spring 事务代理验证 [AuditWriter](../../platform-common/src/main/java/com/coding/common/audit/AuditWriter.java#L27) 的 `REQUIRES_NEW`。业务回滚后失败审计仍保留，审计写入被拒时外层业务仍能提交。

**复测结果**　原实现上先复现严重错误被忽略、日志泄露和双重异常覆盖。新增 13 个测试方法，含参数化组合共 19 例。根目录运行 `mvn -o -fae test`，7 个模块共 5,327 例通过，失败、错误、跳过均为 0。另核对 API 和 AUTH 的 230 处 `@Auditable`，现有动作码均能保留。用 `LinkageError` 模拟严重错误，未连接真实业务数据库。

### R06 流水线清理事务

39 个方法中，33 个使用 `REQUIRED`，1 个使用 `REQUIRES_NEW`，5 个使用 `NOT_SUPPORTED`。复核未发现需要为受检异常扩展回滚规则的入口，所有事务声明保持原样。

原定时任务在同一类中直接调用 `purge()`，绕过了 Spring 事务代理。删除运行记录失败时，先前删除的日志无法回滚。现由 [PipelineRetentionScheduler](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineRetentionScheduler.java) 调用 [PipelineRetentionService.purge](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineRetentionService.java)，在同一事务中先删日志、再删运行记录。调度入口在事务外捕获异常，仅记录任务、重试安排和异常类型，等待下次调度重试。

[事务回归](../../platform-api/src/test/java/com/coding/platformapi/services/PipelineRetentionTransactionTest.java)用 H2 和实际 Mapper XML 执行 Spring 注册的定时任务。旧实现复现两条日志丢失及异常日志泄露 SQL、运行标识和堆栈。修复后，第二步失败时整批数据保留，解除故障后下一次调度清理成功。另核对默认与自定义调度、保留天数、空批次和部署状态过滤。

**复测结果**　新增 4 例，定向测试共 21 例通过。根目录执行 `mvn -o -fae test`，7 个模块共 5,331 例通过，失败、错误、跳过均为 0。测试手动触发已注册的任务，未连接真实 MySQL 或等待线上调度。

### R10 客户端列表查询

[ClientAdminJdbcRepository.listAll](../../platform-auth/src/main/java/com/coding/auth/repository/ClientAdminJdbcRepository.java#L28) 显式查询注册表的 13 个字段，沿用 `client_id_issued_at` 升序，由 Spring 的 `JsonMapperRegisteredClientRowMapper` 还原注册对象。[ClientAdminService.list](../../platform-auth/src/main/java/com/coding/auth/service/ClientAdminService.java#L70) 与单条详情共用视图转换，仍展示停用的客户端。密钥相关信息只返回存在标志和版本标识。R10 沿用认证端的停用过滤、单条查询、保存和删除逻辑，后续删除调整见 [R13](#r13-oauth-客户端删除事务)。

[查询回归](../../platform-auth/src/test/java/com/coding/auth/repository/ClientAdminJdbcRepositoryTest.java)使用 Spring 注册表结构和独立 H2 内存库，数据写入后再统计列表调用的 SQL 次数。0、1、10、100 条记录在整改前分别执行 1、2、11、101 次查询，整改后均为 1 次。另核对签发顺序、停用及内置标记、密钥脱敏、损坏配置的异常传播和删除结果。

**复测结果**　新增 6 例，客户端专项 47 例通过。在根目录执行 `mvn -o -fae test`，7 个后端模块共 5,346 例通过，其中 AUTH 101 例，失败、错误、跳过均为 0。查询次数在 H2 内存库验证，未测量真实 MySQL 延迟。

## R11 至 R17 生产代码复审

本批基线为 `1d6374e6`，只看七个后端模块的生产代码。带 R 的编号与暂缓的表结构 11–14 分开。R11 和 R12 分别检查给用户看的消息和服务日志，同一条异常链可同时涉及两项。下表保留基线口径并记录复核进展。

| 编号 | 优先级 | 范围 | 当前结论与下一步 |
|---|---|---|---|
| [R11](backend-review-r11.md) | P1 | 业务异常消息，45 处 | 已整改 36 处，保留 9 处已确认的业务提示。建桶补偿和命名锁释放两项风险均已复现并修复 |
| [R12](#r12-异常日志脱敏) | P1 | 基线 47 个文件、86 处 WARN | R11 后剩余 60 处全部整改，另复核并处理 95 处 WARN / ERROR 和 21 处 DEBUG。五条关联风险已复现并修复，见[逐项清单](backend-review-r12.md) |
| [R13](#r13-oauth-客户端删除事务) | P1 | AUTH 一条删除链路 | 已复现并修复部分提交和授权记录残留。三次删除共用事务，审计独立提交 |
| [R14](#r14-参数绑定错误提示) | P2 | 基线两个异常处理器，复核覆盖 API、AUTH 和 k8s-server | 已统一字段提示和默认文案。缺少必填请求参数、查询或路径参数类型不匹配统一返回 HTTP 400 和业务码 1005 |
| [R15](#r15-虚拟线程并发限制) | P2 | API 的组件安装、源码预览和镜像查询 | 已分别限制并发，补齐查询取消、超时后缓存和安装停机处理 |
| [R16](#r16-复杂调用与嵌套调用注释) | P3 | 七个后端模块 | 已复核 1,828 处候选，补充或修正 283 个生产文件的注释，R16-F01 至 R16-F04 已修复 |
| [R17](#r17-集群组件卸载) | 独立专项 | 集群组件 | [R17-01](backend-review-r17.md#r17-01-修复现有操作风险) 三项风险已整改，[R17-02](backend-review-r17.md#r17-02-操作类型与配方能力) 已统一操作类型和配方能力，[R17-03](backend-review-r17.md#r17-03-公共卸载流程) 已接入公共卸载流程，[R17-04](backend-review-r17.md#r17-04-longhorn-接入) 已完成存储保护和失败补偿，[R17-05](backend-review-r17.md#r17-05-metrics-server-试点) 新增 metrics-server 卸载，[R17-06](backend-review-r17.md#r17-06-其他组件逐项评估) 新增五个组件的条件卸载 |

### R11 业务异常消息

[逐项清单及验证结果](backend-review-r11.md)记录基线 35 个文件的 45 处构造调用。已处理 35 处技术异常拼接和 1 处仅替换 MySQL 连接口令的逻辑，保留 9 处业务校验与上下文。同步处理发布预检、任务记录、组件安装、中间件账号、审计和相关日志。两项[独立业务风险](backend-review-r11.md#单独讨论的业务风险)已通过回归用例复现并修复。内部建桶回执已区分本次新建和幂等成功。

### R12 异常日志脱敏

JDK 21 语法树按直接传入 `getMessage()` 的日志调用计数，包含跨行调用。基线 1,474 个生产 Java 文件中有 86 处 WARN。R11 完成后以相同口径复扫 1,476 个文件，剩余 60 处 WARN，分别为 platform-api 44 处、k8s-core 9 处、k8s-server 2 处、platform-common 5 处。两次扫描均无直接命中的 ERROR 日志。此统计不覆盖传入完整异常对象、响应预览或间接赋值的日志，不能据此判断已发生泄露。

[逐项清单及验证结果](backend-review-r12.md)记录 76 个生产类、176 处日志的复核结论。60 处直接输出异常消息的 WARN、95 处传入原异常或间接消息的 WARN / ERROR、21 处 DEBUG 已处理。[五条关联风险](backend-review-r12.md#五条关联风险)涵盖凭据测试、拉取凭据重发、工作负载探测、命名空间回收和流水线创建。另核对[同链路日志](backend-review-r12.md#同链路补充核对)，保留操作阶段与必要标识，未改动权限、事务、重试、缓存回源或异常降级规则。

### R13 OAuth 客户端删除事务

**复现结果**　用 Spring 事务代理和独立 H2 库调用 AUTH 删除接口。原实现中，注册记录删除失败时接口返回业务码 5000，两位用户的授权同意已经丢失。正常删除客户端后，`oauth2_authorization` 中仍保留该客户端的授权记录。单独增加授权清理后，后续步骤报错时仍会部分提交。

**整改范围**　[ClientAdminService.delete](../../platform-auth/src/main/java/com/coding/auth/service/ClientAdminService.java#L128) 在同一事务内加载客户端、校验内置标记并调用[管理仓库](../../platform-auth/src/main/java/com/coding/auth/repository/ClientAdminJdbcRepository.java#L45)。先按内部注册主键清理授权同意和授权记录，再删除客户端注册记录，任一步失败一起回滚。仍使用原 JDBC 数据源和绑定参数。删除权限、内置客户端保护、不存在时的业务码及 [AuditWriter 独立事务](../../platform-common/src/main/java/com/coding/common/audit/AuditWriter.java#L27)保持原样。未修改生产表结构，未批量清理此前已经遗留的记录。

**回归范围**　[仓库测试](../../platform-auth/src/test/java/com/coding/auth/repository/ClientAdminJdbcRepositoryTest.java#L149)覆盖不同客户端、主键同名、同一用户在多个客户端的记录和不依赖用户同意的授权。[删除接口回归](../../platform-auth/src/test/java/com/coding/auth/internal/ClientDeletionTransactionTest.java#L202)使用实际安全链、Spring JDBC 授权存储和审计 Mapper XML。[测试库约束](../../platform-auth/src/test/resources/client-deletion-test.sql#L1)分别阻断三次删除，核对回滚结果、独立失败审计以及解除阻断后重试成功。另验证无授权、重复删除、启用与停用、内置客户端、未登录、仅有查看权限、外层事务回滚和审计写入失败。

**验证结果**　定向执行 7 个测试类共 61 项，全部通过。根目录运行 `mvn -o -fae test`，七个模块共 5,488 项通过，失败、错误和跳过均为 0。530 份 Surefire XML 的汇总与 Maven 一致，两个改动的测试类均已执行。验证使用隔离 H2 库，未连接真实 MySQL，未验证其并发锁行为。

### R14 参数绑定错误提示

**复核范围**　按生产源码中的 MVC 映射方法声明计数，API 517 个、AUTH 15 个、k8s-server 189 个，共 721 个。未发现显式声明的 `@ModelAttribute` 或 `@Valid` 参数。普通 `BindException` 的提示差异通过直接调用处理器复现。另有 19 个方法声明了 28 个非字符串查询或路径参数，实际请求可触发转换异常。

**复现与整改**　[AUTH](../../platform-auth/src/main/java/com/coding/auth/config/GlobalExceptionHandler.java#L108) 和 [k8s-server](../../k8s-server/src/main/java/com/coding/k8sserver/configs/GlobalExceptionHandler.java#L120) 原先遗漏普通绑定异常的字段提示，[API](../../platform-api/src/main/java/com/coding/platformapi/configs/GlobalExceptionHandler.java#L98) 会把框架转换消息和原值返回给调用方，只有对象错误时还会覆盖默认消息。三端现在通过 `BindException` 统一接收其子类 `MethodArgumentNotValidException`，使用[公共提示规则](../../platform-common/src/main/java/com/coding/common/exception/RequestParameterErrors.java#L26)按顺序返回可用字段提示。转换失败只提示字段，跳过含原值的提示和含字符串键的字段路径。无可用提示时保留“实体类参数校验异常”。

**接口行为**　缺少必填请求参数或查询、路径参数类型错误，原来可能返回 HTTP 200 和业务码 5000。另有[命名空间申请](../../platform-api/src/main/java/com/coding/platformapi/controllers/NamespaceRequestController.java#L37)的 `usage`、`review-usage`、`list` 三个接口，会由本地业务异常处理器返回枚举或布尔转换原文。上述绑定失败统一返回 HTTP 400、业务码 1005、空数据。命名空间原有业务校验提示和状态、请求体读取失败的 1003 及约束校验的 1004 保持不变，未修改接口签名或新增生产校验注解。

**回归范围**　[API 测试](../../platform-api/src/test/java/com/coding/platformapi/configs/GlobalExceptionHandlerTest.java#L117)使用专用 Controller 验证表单转换和 JSON 字段校验，另通过现有接口核对数字、枚举、布尔值、路径参数、缺失参数及业务提示。[AUTH 授权确认](../../platform-auth/src/test/java/com/coding/auth/config/AuthFailureLoggingTest.java#L58)和[密钥生成](../../platform-auth/src/test/java/com/coding/auth/internal/InternalClientControllerAuditTest.java#L145)覆盖必填范围、中文参数名、鉴权顺序和审计边界。[执行面测试](../../k8s-server/src/test/java/com/coding/k8sserver/configs/GlobalExceptionHandlerTest.java#L178)核对错误参数不会调用集群访问依赖。

**验证结果**　修改前定向运行 47 项，18 项失败。修复后原组全部通过，补充边界场景后 4 个相关测试类共 51 项通过，较本次整改前新增 20 项。根目录执行 `mvn -o -fae test`，七个模块 5,508 项全部通过，失败、错误、跳过均为 0。530 份 Surefire XML 汇总与 Maven 一致。定向和全量验证的日志及全量测试报告均未发现本次用于检查输入回显的标记。使用本地 MockMvc 和测试依赖，未对部署环境逐个调用接口。

### R15 虚拟线程并发限制

**已整改**　保留虚拟线程。原来多个请求叠加时，Git 节点、镜像连接和不同集群的安装都能同时进入下游。镜像补全的三秒等待未覆盖 Harbor 预检，应用轮询还会把没查完的镜像缓存成两分钟内没有更新。三个场景现在分别限制并发，以下配置均为正数，按单个 `platform-api` 实例生效。多副本部署时，下游可能承受各副本并发量之和。

| 场景 | 配置项 | 默认值与范围 |
|---|---|---|
| [组件安装](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L267) | `platform.components.install.max-concurrent` | 4 个，跨集群共享，满额立即提示稍后重试 |
| [流水线源码预览](../../platform-api/src/main/java/com/coding/platformapi/services/SourcePreviewService.java#L255) | `platform.pipeline.preview.max-concurrent`、`platform.pipeline.preview.max-per-request` | 实例共 16 个节点，单次请求最多 4 个，取两者较小值 |
| 源码预览整批等待 | `platform.pipeline.preview.batch-timeout-ms` | 30,000 毫秒，包含排队和查询。原 `platform.pipeline.preview.timeout-ms` 仍控制单条 JGit 命令 |
| [镜像补全](../../platform-api/src/main/java/com/coding/platformapi/services/RegistryService.java#L208)和[应用版本提示](../../platform-api/src/main/java/com/coding/platformapi/services/AppImageUpdates.java#L68) | `platform.registry.suggest.max-concurrent`、`platform.registry.suggest.timeout-ms` | 实例共 16 个查询，每批 3,000 毫秒。补全的来源读取、排队和 Harbor 预检共用这段时间 |

- **安装**　在 OTel 建桶和写入 `PENDING` 之前取得名额。准备、入库或投递失败时由请求线程释放，投递成功后由工作线程在退出时释放。保留同集群同组件的数据库互斥、两次权限复核和失败记账。GPU 的 `REUSE` 只写复用记录，不占用后台名额。[停机](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L287)时停止接收新安装，允许已受理的请求完成投递，最多等待 10 秒，不强行中断已经下发的 Helm 操作。仍由[原有超时检查](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L1006)处理长期没有结果的记录。
- **源码**　每批按需读取一次最近 20 次成功运行，逐节点匹配基线。仍校验连接和租户，按画布顺序返回。超时前没有确认提交的节点返回错误，已确认的 SHA 保留，未完成的基线或变更信息通过警告说明。分支列表、历史运行的差异和单文件补丁接口保持原有处理。
- **镜像**　先调度不同端点，避免多个项目同时等待同一个慢 Harbor 的预检。按连接名合并候选，保留已完成的结果。[在途查询](../../platform-api/src/main/java/com/coding/platformapi/registry/RegistrySuggestExecutor.java#L108)仅在租户、当前有效授权和业务键都相同时合并，等待方超时不取消发起方。应用提示遇到普通仓库错误，仍按可见凭据顺序尝试最多三条连接。确认没有更新或普通查询失败时，空结果保留两分钟。超时、中断和未获名额的任务不写空结果。Redis 批量读写仍使用原有客户端超时。
- **取消**　源码和镜像分别使用[查询执行器](../../platform-api/src/main/java/com/coding/platformapi/outbound/BoundedQueryExecutor.java#L54)，两者不争用名额。超时、中断或停机后停止领取新任务。调用方无需等待忽略中断的客户端退出，工作线程在底层调用实际返回后归还名额。

**回归范围**　修改前分组验证，去重后共 12 个失败或报错的用例。补充验证覆盖[迟到的返回值和名额释放](../../platform-api/src/test/java/com/coding/platformapi/outbound/BoundedQueryExecutorTest.java)、[源码基线和固定提交](../../platform-api/src/test/java/com/coding/platformapi/services/SourcePreviewConcurrencyTest.java)、[同端点预检和来源超时](../../platform-api/src/test/java/com/coding/platformapi/services/RegistryServiceTest.java#L622)、[跨身份隔离与空结果缓存](../../platform-api/src/test/java/com/coding/platformapi/services/AppImageUpdatesTest.java)以及[安装容量、失败重试和停机](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L5423)。使用本地测试依赖模拟慢查询，未对部署环境进行多副本压测。

**结构复核**　使用 JDK 21 语法树核对本次涉及的 42 个生产方法和构造器，控制结构最多嵌套两层。[单节点解析](../../platform-api/src/main/java/com/coding/platformapi/services/SourcePreviewService.java#L486)在 R15 复核时共 83 行。为方便核对临时仓库的创建、差异计算失败后的降级和 `finally` 清理，保留在同一个方法中。

**验证结果**　新增 27 项回归用例。定向运行 15 个测试类，490 项全部通过。根目录执行 `mvn -o -fae test`，七个模块共 5,535 项通过，失败、错误和跳过均为 0。532 份 Surefire XML 的汇总与 Maven 一致。定向及全量通过批次的日志和全量报告均未发现本次模拟异常中的敏感标记。

## 复审后待办

### R16 复杂调用与嵌套调用注释

**后端生产代码已复核。** 本轮按[复杂调用与嵌套调用](../standards/java.md#复杂调用与嵌套调用)检查方法内部的业务步骤。只改生产源码注释和本清单，保留原有方法结构、调用顺序和异常处理。四项已复现的行为单独跟踪。后续已单独修复 R16-F01 至 R16-F04。

以 R11–R15 整改后的工作区为基线，用 JDK 21 解析七个模块的 `src/main/java`。初筛连续三条及以上包含项目方法调用的语句，以及将一个项目调用的结果传给另一个项目调用的语句，共 2,479 处。排除已有中文行注释的 288 处、仅为网关请求指定响应类型的 150 处、同名字段与基础类型转换的 213 处后，逐处复核 280 个文件、880 个方法中的 1,828 处候选。扫描结果只用于定位，未命中也可能需要解释。

| 模块 | 扫描文件 | 初筛后候选 | 候选中补注释 | 修改文件 | 新增行注释 | 修订原注释 | 主要核对位置 |
|---|---:|---:|---:|---:|---:|---:|---|
| platform-api | 532 | 1,002 | 843 | 130 | 1,151 | 37 | [应用线上状态](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L1470)、组件与中间件、流水线重试、授权与事务 |
| k8s-server | 237 | 424 | 288 | 90 | 441 | 43 | [Helm 就绪检查与回滚](../../k8s-server/src/main/java/com/coding/k8sserver/helm/HelmRunner.java#L326)、资源归属、证书授权、[运行归档](../../k8s-server/src/main/java/com/coding/k8sserver/pipeline/PipelineArchiveService.java#L107) |
| k8s-core | 145 | 351 | 163 | 45 | 258 | 27 | [集群凭据](../../k8s-core/src/main/java/com/coding/k8score/factory/KubernetesClientFactory.java#L247)、资源转换与合并、工作负载历史、快照清理 |
| platform-auth | 43 | 29 | 26 | 7 | 35 | 5 | [客户端密钥重置](../../platform-auth/src/main/java/com/coding/auth/service/ClientAdminService.java#L149)、认证方式、账户与授权确认 |
| platform-gateway | 15 | 1 | 1 | 1 | 2 | 0 | [权限首次加载](../../platform-gateway/src/main/java/com/coding/gateway/security/PermissionRegistryReloader.java#L76)与[运行中重载](../../platform-gateway/src/main/java/com/coding/gateway/security/PermissionRegistryReloader.java#L94)的失败处理 |
| platform-common | 406 | 21 | 20 | 10 | 26 | 2 | [缓存回源](../../platform-common/src/main/java/com/coding/common/components/cache/RedisJsonCache.java#L107)、代管授权、审计目标、模型字段说明 |
| platform-data | 101 | 0 | 0 | 0 | 0 | 0 | Mapper 声明和数据模型为主，未发现需要补充的复杂调用说明 |
| **合计** | **1,479** | **1,828** | **1,341** | **283** | **1,913** | **114** | |

- 1,339 处说明紧贴调用语句，另有 [两个单行方法](../../platform-api/src/main/java/com/coding/platformapi/services/AuthorizationInvalidation.java#L52)的声明与调用在同一行，说明放在声明上方。其余 487 处为简单转调、同类字段映射或附近已有足够说明，保留原状。
- 另查 137 处涉及权限、加锁、回滚等行为的短调用，其中 77 处补充说明。沿调用链还补充了分支、回调和异常处理等说明。新增行注释包含这些位置。修订原注释按位置计数，其中 68 处为 Javadoc。
- 核对 [Harbor 安装后处理](../../platform-api/src/main/java/com/coding/platformapi/components/install/HarborInstallHandler.java#L174)时确认，公开读配置和租户同步均使用本次安装入口，最终提示按网关、垃圾回收、公开读和租户同步排列。[规范中的旧示例](../standards/java.md#复杂调用与嵌套调用)仍写作沿用历史入口，后续更新示例时以生产实现为准。

**源码验证**　与本轮修改前逐文件比较，1,046,673 个 Java 词法标记的类型和原文一致，含注解、字符串和文本块。1,479 个文件去除注释后的语法树一致，9,934 处 Javadoc 的声明归属未变。本轮修订的 68 处 Javadoc 均通过文档语法解析。

**回归验证**　在仓库根目录执行 `mvn -o -fae test`，七个模块共 5,535 项通过，失败、错误和跳过均为 0。本轮 532 份 Surefire XML 的分模块统计与 Maven 一致，283 个修改过的生产文件均已重新编译。`git diff --check` 通过。以下四项使用本地数据和模拟依赖单独复现，未对真实集群、业务数据库或网关执行变更。

- [ ] 原跨项目复审中的前端、脚本和测试源码另行安排。本轮未修改这些文件，也未修改数据库结构、存量数据或运行配置。

#### R16-F01 权限变更提交后刷新失败（已修复）

- [x] 权限变更已经提交时，区分写入结果和刷新结果。API 实例增加 Redis 订阅及定时补偿，修复租户概览在规则过期时仍返回明细的问题。
- **修复前复现**　先用 H2、项目 Mapper XML 和 Spring 事务代理跑回归。新增、编辑、删除写入成功后令本地重读失败，三个接口均抛错并跳过网关通知。手动重载校验后还会再次查询。另一个实例撤掉 `/tenant/overview/breakdown` 的 `tenant:overview:view` 权限、保留 `platform:allocation:list` 时，未收到通知的 API 仍用旧规则把命名空间明细合并进概览。
- **写入与通知**　保留 [PermissionRowWriter](../../platform-api/src/main/java/com/coding/platformapi/services/PermissionRowWriter.java) 的独立写事务、更新和删除时提交后失效授权缓存及原有重试。[PermissionService](../../platform-api/src/main/java/com/coding/platformapi/services/PermissionService.java#L183) 在写事务成功返回后才刷新。跨域编辑只要涉及 API 域就刷新。写前校验、写入及事务内持有人查询失败仍抛错。
- **同步与补偿**　[通知实现](../../platform-api/src/main/java/com/coding/platformapi/security/PermissionRuleNotifications.java#L34) 独立投递两个频道。网关沿用 `platform:rbac:api-rules:reload` 和消息 `reload`。API 订阅后缀为 `:platform-api` 的独立频道，按发送实例标识过滤自身消息，避免影响网关订阅计数。订阅断开后重连。收到信号只重读数据库，不转发、不清授权缓存。[API 刷新](../../platform-api/src/main/java/com/coding/platformapi/security/PermissionRuleReloader.java#L40) 在每个实例内串行读取、校验并替换同一份规则快照。两侧默认每 60 秒重读，持续故障时保留最近成功的快照。
- **租户概览**　[合并明细前](../../platform-api/src/main/java/com/coding/platformapi/services/TenantOverviewService.java#L81) 先在同一份本地快照中核对两个端点的权限码。仅当两者相同且非空时，每份概览再查一次有效权限。数据库中两者的权限码均须与本地一致。权限有差异、缺失或查询失败时，保留概览统计并省略 `breakdown`，明细仍由独立接口鉴权。

| 操作及结果 | 接口反馈 | 后续处理 |
|---|---|---|
| 写前拒绝或事务回滚 | 原异常 | 不发通知，不失效授权缓存 |
| 仅涉及 Page 或 K8S 域 | `NOT_REQUIRED` | 不刷新 URL 规则，原有授权缓存处理保留 |
| 本地成功，两个频道均有订阅者 | `NOTIFIED` | 表示 Redis 已报告订阅者，不保证全部实例已刷新 |
| 写入已提交，本地重读或校验失败 | `PENDING` | 保留旧快照，两个频道仍分别尝试发送，无需重复写入 |
| 本地成功，任一频道发送异常或未确认有订阅者 | `PENDING` | 另一频道照常发送，等待定时刷新或手动重载 |
| 手动重载时本地读取或校验失败 | 原异常 | 保留旧快照，不发通知 |

**验证**　[事务及租户回归](../../platform-api/src/test/java/com/coding/platformapi/services/PermissionRefreshTransactionTest.java) 和 [订阅与并发回归](../../platform-api/src/test/java/com/coding/platformapi/security/PermissionRuleSyncTest.java) 覆盖写事务边界、缓存重试、跨域变更、单次读库、订阅重连、并发刷新和失败降级。定向运行 172 项通过。根目录执行 `mvn -o -fae test`，七个模块 5,562 项全部通过，比 R16 注释阶段多 27 项。534 份 Surefire XML 与 Maven 汇总一致，失败、错误和跳过均为 0。

**独立验证**　使用本地回环 Redis、H2、两个 API 上下文与两份网关订阅及重载实现。关闭其中一份网关的定时重载，确认本地读失败后，另一个 API 和两个网关都能靠广播更新。验证了发送方定时恢复、Redis 停启、订阅重连和网关无订阅者时的 `PENDING`。前端类型检查与生产构建通过。模拟接口和页面依赖调用实际操作函数，12 组状态提示与 4 组异常路径通过。未连接业务环境。

#### R16-F02 Elasticsearch 未分配主分片计数（已修复）

- [x] [ElasticsearchRest.redSummary](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/ElasticsearchRest.java#L321) 按有效的未分配主分片行计数。原先用去重后的索引数填入分片总数，同一索引有多个未分配主分片时会少报。仍按索引首次出现的顺序列出最多 3 个索引及首个原因，超出时显示索引总数。健康状态判定未改。
- 先补 [3 项回归测试](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/ElasticsearchRestTest.java#L128)，覆盖同一索引多个主分片、夹杂副本和无效行、超过列名上限。旧实现分别将 2、3、5 个主分片报成 1、2、4 个。修复后 132 项定向测试全部通过。根目录运行 `mvn -o -fae test`，七个模块共 5,565 项通过，失败、错误和跳过均为 0。与上一轮相比，仅该测试类增加 3 项。

#### R16-F03 Deployment 回滚遇到无效版本注解（已修复）

- [x] [WorkloadOperations.deploymentRevisionTemplate](../../k8s-core/src/main/java/com/coding/k8score/operations/workload/WorkloadOperations.java#L621) 保留原有属主筛选。版本注解缺失、空白、非数字或超出 `Long` 范围时，原先会在自动拆箱时抛出空指针异常。回滚现在与历史列表一样，跳过这些 ReplicaSet，继续查找目标版本。找不到时仍返回业务码 `10002`，不写入集群。属主 UID 校验已在 R16-F04 补齐。
- 先补 [版本匹配](../../k8s-core/src/test/java/com/coding/k8score/operations/workload/WorkloadOperationsActionsTest.java#L197) 和 [回滚写入校验](../../k8s-core/src/test/java/com/coding/k8score/operations/workload/WorkloadOperationsSchedulingTest.java#L101) 共 8 项回归测试，在旧实现上均复现空指针。修复后 78 项定向测试全部通过。根目录运行 `mvn -o -fae test`，七个模块共 5,573 项通过，失败、错误和跳过均为 0。与上一轮相比，仅这两个测试类分别增加 5 项和 3 项。
- 通过本地模拟 Kubernetes API 验证 20 个场景。10 次成功回滚均只写入一次目标 Deployment，模板保留业务标签并移除 `pod-template-hash`。5 次版本不存在、3 次写入前校验拒绝和 2 次读取返回 `403` 均未写入。未连接真实集群。

#### R16-F04 工作负载历史模板归属（已修复）

- [x] [回滚弹窗](../../platform-web/src/components/workload/WorkloadRollbackDialog.vue#L41) 和 [API](../../platform-api/src/main/java/com/coding/platformapi/controllers/WorkloadController.java#L248) 用列表行的 `kind`、`uid` 标识目标。历史查询在查询参数中传递，回滚在请求体中传递。两个字段都必填，旧页面需刷新。切换对象或访问范围、关闭后重新打开弹窗时，旧响应不能覆盖新选择。
- [x] [执行面](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/namespace/WorkloadController.java#L239) 沿用租户和命名空间校验。[回滚](../../k8s-core/src/main/java/com/coding/k8score/operations/workload/WorkloadOperations.java#L482) 按指定类型重读线上对象，核对命名空间、名称及 UID，同名重建后返回 `10002`。受管检查和写入基于同一次读取。原有 Pod、调度、GPU 检查和 Server-Side Apply 保留。
- [x] [历史列表和回滚](../../k8s-core/src/main/java/com/coding/k8score/operations/workload/WorkloadOperations.java#L542) 先核对控制器标记、类型、名称、UID 和命名空间，再排除同一属主下的重复版本。Deployment 使用 ReplicaSet，StatefulSet 和 DaemonSet 使用 ControllerRevision。明确声明其他类型的历史模板不参与选择，未声明类型的补丁仍可按属主类型解析。目标版本不唯一或不存在时返回 `10002`，不写集群。
- 先补 [API 请求](../../platform-api/src/test/java/com/coding/platformapi/controllers/WorkloadHistoryRouteTest.java#L35)、[执行面读写](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/namespace/WorkloadRevisionRouteTest.java#L66) 和 [弹窗](../../platform-web/src/components/workload/__tests__/workloadRollback.test.ts#L65) 回归，另补 [模板类型冲突](../../k8s-core/src/test/java/com/coding/k8score/operations/workload/WorkloadOperationsActionsTest.java#L324) 用例。后端增加 33 项，定向 172 项通过。根目录执行 `mvn -o -fae test`，七个模块共 5,606 项通过，536 份 Surefire XML 与 Maven 汇总一致，失败、错误和跳过均为 0。前端新增 6 项，全部 385 项测试、类型检查和生产构建通过。
- 隔离环境核对 API 与 k8s-server 的默认及分组 OpenAPI，响应模型未变。Chrome 在同名三类工作负载上验证目标参数、当前版本禁选和只读权限。另以本地 HTTP 串联 API、执行面和模拟 Kubernetes 服务，12 次请求中仅 3 次合法回滚各写入一次。UID 过期和无命名空间权限均未写入。未连接真实集群。

### R17 集群组件卸载

详见[集群组件卸载专项](backend-review-r17.md)。R17-01 已收紧组件动作校验，区分 Longhorn 卸载结果、节点标记清理和删除确认开关补偿结果。[Longhorn](longhorn.md#卸载)、[metrics-server](backend-review-r17.md#r17-05-metrics-server-试点)、cert-manager、Tekton、NFS CSI 支持在两种画像下卸载。OTel 和 Prometheus 仅对业务集群开放。Istio、Calico、GPU Operator、Harbor、SeaweedFS 均不开放。

[R17-02](backend-review-r17.md#r17-02-操作类型与配方能力) 已统一五种操作编码，API 提交校验和页面操作入口按同一份画像配方确定范围。[R17-03](backend-review-r17.md#r17-03-公共卸载流程) 已完成预检、二次确认、并发复核和结果反馈，处理了[五项关联风险](backend-review-r17.md#五项关联风险处理结果)。[R17-04](backend-review-r17.md#r17-04-longhorn-接入) 已修复 Longhorn 的六个直接问题和一个关联问题。[R17-05](backend-review-r17.md#r17-05-metrics-server-试点) 已为 metrics-server 接入归属检查、HPA 依赖保护和公共卸载流程。[R17-06](backend-review-r17.md#r17-06-其他组件逐项评估) 已实现五个组件的条件卸载，检查平台配置、全局使用情况和 CRD 保护。[配方目录及构造方式](backend-review-r17.md#配方目录与构造方式)已按组件拆分，支持的操作、发布顺序和表单在各自配方中声明。

- [ ] **R17 真实集群验收**　上线前在隔离环境按[专项验收清单](backend-review-r17.md#真实集群验收待办)验证占用阻断、卸载、资源保留与重装。在专项清单记录各组件实测结果后，再更新本项。

## R18 至 R22 生产代码复审

基线为 `02228354`。本轮静态检查七个后端模块的 1,526 个生产 Java 文件和 46 个 Mapper XML。表中保留基线范围，运行验证结果记入各项。结构和注释数量按[项目规范](../standards/java.md)筛选，同一方法可能同时命中多项。

| 编号 | 优先级 | 复审范围 | 状态 |
|---|---|---|---|
| [R18](#r18-新开命名空间的执行期限) | P1 | 带 GPU 配额的新开申请，重试或等待执行期间到期 | 两种场景均已复现并修复，定向及全量回归通过 |
| [R19](#r19-响应和业务记录中的技术异常) | P1 | 9 处异常文本进入响应、状态或持久化字段的路径 | 9 处及历史查询已整改，两条 Pod 日志入口已修复，全量回归通过 |
| [R20](#r20-kafka-账号轮询中断) | P2 | Kafka 账号创建、重置口令涉及的两处等待 | [R20-01](#r20-01-轮询中断与空口令) 已修复，[R20-02](#r20-02-未完成操作恢复与凭据一致性) 已支持重试原操作 |
| [R21](#r21-控制结构嵌套与方法长度) | P2 | 初查 147 个文件、234 个方法的控制结构超过两层，另有 1 个长方法 | [R21-01](#r21-01-六层嵌套) 至 [R21-05](#r21-05-组件状态合成) 已完成。[R21-04 复核](backend-review-r21-04.md#保留的-118-个方法)后剩 118 个三层方法，[R21-F02](#r21-f02-jws-签名与验签的密钥检查) 再减少 1 个，当前剩 117 个。组件配方与状态判定已分开 |
| [R22](#r22-公开方法的参数说明) | P3 | 96 个文件、184 个公开方法及构造器的 Javadoc 缺少部分参数标签 | 基线 361 个缺项，此前补齐 4 个，本轮补齐 357 个。[R22-F01](#r22-f01-节点驱逐布尔参数顺序) 已统一驱逐选项 |

### R18 新开命名空间的执行期限

**整改前**　新开申请（`OPEN`）含 GPU 配额，尚未保存 `gpuNamespaceUid`。申请的 `expiresAt` 会成为[新分配的到期时间](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L673)。首次执行在创建前失败，管理员可能在到期后重试。即使没有重试，审批通过后等待执行或获取锁也可能跨过截止时间。

原实现只在首次批准和后续分配时检查期限。[第一段执行事务](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L565)需先取得 UID，[执行面](../../k8s-server/src/main/java/com/coding/k8sserver/services/K8sProvisioningService.java#L170)在空间不存在且未指定 UID 时会创建空间。等到分配阶段拒绝过期申请时，集群可能已经留下未完成分配的空间。

**影响**　数据库回滚无法撤销集群创建。`EXEC_FAILED` 仍受[在途申请检查](../../platform-data/src/main/resources/mapper/auth/NamespaceRequestMapper.xml#L58)限制。即使管理员结束了失败申请，只要该命名空间仍存在，重新申请同名空间也会被[名称占用检查](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L308)拦截。

**处理结果**　[首次批准](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L486)和[创建前复查](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L581)共用[期限判断](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L658)，分别读取当前时间。无截止时间时继续执行，达到或超过截止时间时提示“申请截止时间已过”。

1. 首次批准前已过期时仍保留 `PENDING`，不登记执行批次。重试仍沿用原审批决定并递增批次。
2. 首次执行和重试均在锁定申请、核对批次、集群和同名分配归属后复查期限。此时已到期的申请不下发创建、不进入分配。原[失败回写](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L610)只更新当前批次为 `EXEC_FAILED`，仍可[人工结束](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L508)。
3. 若请求发出后才到期，保留已确认并独立提交的 UID。[第二段执行事务](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L591)仍由[分配层](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceAllocationService.java#L281)核对期限。重试沿用 UID，平台不自动删除空间。已创建的空间需先核对归属与使用情况。

**回归验证**　使用 H2、生产 Mapper XML 和 Spring 事务，集群调用使用替身。通过独立连接调整测试申请的截止时间，避免依赖运行速度。旧实现的[过期重试](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceApprovalFlowTest.java#L202)、[审批提交后到期](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceApprovalFlowTest.java#L225)和[并发重试](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceApprovalFlowTest.java#L278)均错误保存了模拟集群返回的 UID。修复后这三项均在创建前停止，旧执行的迟到失败未覆盖新批次。

另验证[截止时刻](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceRequestServiceTest.java#L39)、[首次批准前过期](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceApprovalFlowTest.java#L185)、[创建期间到期](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceApprovalFlowTest.java#L247)、[有效重试的 UID 提交顺序](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceApprovalFlowTest.java#L316)和[普通及 GPU 分配入口的过期保护](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceAllocationTransactionTest.java#L174)。审批测试模拟分配层拒绝，分配测试另用实际事务代理验证过期时没有配额、授权或分配写入。

**验证结果**　新增 9 项用例。6 个相关测试类共 126 项通过。另用 JUnit Platform 重复运行 8 个过期、并发与事务用例，10 轮共 80 次通过。根目录执行 `mvn -o -fae test`，7 个后端模块共 6,252 项通过，与本轮 548 份 Surefire XML 报告逐模块核对一致。失败、错误、跳过均为 0。未连接真实 MySQL 或 Kubernetes 集群。

### R19 响应和业务记录中的技术异常

沿用 [R11](backend-review-r11.md) 的消息处理原则。下列 9 处按写入点计数，使用带标记的模拟异常复现了原文进入响应、状态或业务记录的路径。未读取真实环境中的历史异常内容。

| 场景 | 生产代码位置 |
|---|---|
| 失败原因落库后可被查询 | [命名空间申请](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L617)、[命名空间分配](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceAllocationService.java#L433) |
| 返回操作结果或预检问题 | [告警自检](../../platform-api/src/main/java/com/coding/platformapi/services/AlertService.java#L333)、[应用晋级](../../platform-api/src/main/java/com/coding/platformapi/services/AppPromotionService.java#L278)、[节点驱逐预检](../../k8s-core/src/main/java/com/coding/k8score/operations/core/DrainImpact.java#L130)、[节点驱逐](../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1NodeOperations.java#L318) |
| 返回实时状态、诊断或日志读取失败原因 | [中间件详情](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareInstanceDetails.java#L97)、[Elasticsearch 健康诊断](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/ElasticsearchMiddlewareAdapter.java#L529)、[Pod 日志读取](../../k8s-server/src/main/java/com/coding/k8sserver/components/PodLogQuery.java#L88) |

**处理范围**

- 申请和分配失败时用 [NamespaceFailureMessages](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceFailureMessages.java) 转换落库原因。申请人列表、审批队列、撤回及审批结果、分配列表、到期提醒和回收队列在返回时转换历史记录。人工结束申请保留审批人填写的原因，拼接前先处理上一次执行错误。查询不回写历史错误字段，未迁移存量数据。
- 保留截止时间、UID、配额变化、等待确认和回收阻塞等已知提示。常规配额只显示申请表允许的字段名。保留批次校验、事务边界、重试以及提醒投递机制。
- 告警自检区分连接失败、超时和已收到的 HTTP 响应。应用晋级预检失败仍阻止提交，远端渲染异常保留业务码和认证失败类型，本地发布冲突沿用原处理。
- 节点驱逐预检无法确认控制器时保留未知副本数。驱逐结果按 Pod 返回失败原因，只有带有 `DisruptionBudget` 原因的 429 才识别为预算拒绝。强制驱逐和删除前置条件不变。
- 中间件详情按六个区块独立降级。Elasticsearch 分片明细读取失败仍保留 Operator 的 red 状态。Pod 日志错误按已知原因转换，正常日志字节流保持原样。技术异常日志通过 [FailureDiagnostics](../../platform-common/src/main/java/com/coding/common/exception/FailureDiagnostics.java) 去除原文。

**关联问题**　前端的“上一次”选项已发送 `previous=true`。MockMvc 复现普通 Pod 和节点视图两个入口都丢弃了该参数。已通过 API 的 Controller、Service、Client 和[共享查询参数组装](../../platform-api/src/main/java/com/coding/platformapi/k8s/StreamQueryParams.java)透传。默认及显式 false 保持原请求，回看参数优先级不变。使用本机 HTTP 服务核对 Fabric8 发出的实例选择、容器名、时间戳及行数，并验证两份日志按原文返回。

**验证结果**　先在原实现复现异常原文回传和 `previous` 丢失。根目录运行 `mvn -o -fae test`，7 个后端模块共 6,278 项通过，失败、错误和跳过均为 0。逐模块核对本轮 550 份 Surefire XML，其中 14 个相关测试类共 182 项。构建日志和相关测试报告未发现模拟敏感标记。H2 独立连接核对了失败写入、历史回读不改原值、授权回滚和重试。未连接真实 MySQL 或 Kubernetes 集群。

### R20 Kafka 账号轮询中断

#### R20-01 轮询中断与空口令

[KafkaUserAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/KafkaUserAdapter.java) 创建和重建账号后通过 `awaitSecret` 等待 Strimzi 的实际口令。重置口令还需通过 `awaitGone` 确认旧 KafkaUser 和同名 Secret 均已删除。原来的 `sleep` 恢复中断标记后直接返回，外层循环仍可继续查询，甚至进入下一阶段。

**中断处理**　已修复。提交创建、删除和重建请求前检查中断标记。轮询休眠或等待 HTTP 响应期间收到中断时，保留中断标记，按当前阶段提示已提交的操作并结束等待。等待删除被中断时不重建，等待凭据被中断时不登记口令。正常等待仍为每阶段最多 10 轮，未就绪时每轮等待 1 秒。普通 403 等集群异常沿用原处理。

**空口令**　已通过 [MiddlewareUserService](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareUserService.java) 复现。创建和重置时，如果 Strimzi 的口令解码后为空串或全空白，原实现会把请求中的口令写入平台凭据并返回成功。现在 Kafka 适配器继续等待，只有读到所属实例的有效口令才原样返回，超时不写入。保留 SCRAM 监听、同名资源、平台账号登记和集群标签校验，其他中间件的口令处理不变。

**回归覆盖**　[轮询与凭据登记](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/KafkaUserPollingTest.java) 使用本机 HTTP 服务模拟 Kubernetes 接口，验证实际写入的口令、超时、请求中断和普通拒绝响应。[线程中断](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/KafkaUserInterruptionTest.java) 核对中断标记、轮询次数以及中断后未提交的操作。

**验证结果**　先在原实现复现中断后继续轮询、HTTP 请求中断时缺少阶段提示、空口令误登记。新增 17 项回归测试，相关 7 个测试类共 51 项通过，其中 12 项中断测试另连续运行 10 轮均通过。根目录运行 `mvn -o -fae test`，核对本轮 7 个后端模块的 552 份 Surefire XML，共 6,295 项通过，失败、错误和跳过均为 0。构建日志和相关测试报告未发现模拟口令或其 Base64 编码。未连接真实 Kubernetes、Strimzi 或 Kafka 环境。

#### R20-02 未完成操作恢复与凭据一致性

**已修复**　创建、删除或重建请求发出后，等待中断、超时和凭据登记失败都不能撤销已提交的集群操作。原实现重试新增时会遇到重名，旧账号删除后会失去改密入口，重建成功后重试改密还可能再次删除新账号。

**恢复方式**　由用户在同一实例对同一账号重试原操作。继续使用原有 API 权限、租户和空间校验、SCRAM 监听及平台登记校验。查询列表不触发写入，不增加后台任务或补偿删除。操作说明见[中间件常见失败](middleware-store.md#4-常见失败)。

| 请求及当前状态 | 处理 |
|---|---|
| 新增请求尚未提交 | 核对 KafkaUser 和同名 Secret 均不存在后，只允许新建。遇到同名冲突立即停止。 |
| 已提交新增，尚未登记 | 再次新增时核对原操作，只等实际口令并补登记。正式登记后再次新增仍拒绝，不重复返回口令。 |
| 重置期间旧用户正在删除或已消失 | 为已登记且有原重置记录的账号保留改密入口。只允许删除记录中的旧 UID，已在删除中的用户只等待。旧用户和同名 Secret 都消失后才重建。 |
| 重建已提交，平台仍是旧口令 | 重试改密时核对新用户，直接同步实际凭据。恢复完成前旧口令可能已经失效，禁止借删除入口清理未完成的账号。 |

**归属与并发**　[KafkaUserRegistry](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/KafkaUserRegistry.java) 在平台管理的 `<实例名>-users` Secret 上按用户名保存[操作记录](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/KafkaUserOperation.java)。标注仅保存平台实例 ID、Kafka UID、用户名、操作类型、操作标识及新旧用户 UID。先登记意图再执行，记录写入失败时停止。新用户使用仅创建的 POST，删除时带原版本条件。新 UID 绑定后不允许同名替换。完成状态和实际凭据在同一次带版本条件的更新中提交，冲突时停止，保留其他账号数据和标注。

**凭据核对**　[KafkaUserAdapter](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/KafkaUserAdapter.java) 在操作中复核实例和用户身份。Strimzi 同名 Secret 的集群标签必须匹配，属主引用必须指向本次 KafkaUser。没有属主引用时须匹配本次下发的[凭据模板标注](../../k8s-server/src/main/resources/charts/middleware/kafka/1.3.0/chart/crds/044-Crd-kafkauser.yaml#L199)。平台 Secret 还须带有原有的 `platform.coding/managed-by=middleware` 标签。无操作记录的历史账号沿用平台登记及线上集群标签校验，无法确认来源的历史遗留资源不自动接管或补建。

**回归覆盖**　[恢复测试](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/KafkaUserRecoveryTest.java) 新增 26 项，使用实际 Fabric8 客户端和本机模拟 Kubernetes HTTP 接口，在两次请求之间重新创建账号服务。覆盖创建及重置中断后的继续执行、操作记录及凭据写冲突、人工同名资源、集群或账号被替换、凭据归属冲突及其他账号记录保留。原轮询测试增加中断和超时后的重试断言，保留中断标记、轮询次数和口令未提前登记的检查。

**验证结果**　根目录执行 `mvn -o -fae test`，核对 7 个后端模块的 553 份 Surefire XML，共 6,321 项通过，失败、错误和跳过均为 0。11 个相关测试类共 83 项独立复跑通过。38 项中断和恢复测试另连续运行 10 轮均通过。3 份运行日志和 11 份相关报告未发现模拟口令或其 Base64 编码。未连接真实 Kubernetes、Strimzi 或 Kafka 环境，实际 Operator 的凭据生成和客户端重新认证仍需在隔离环境验收。

### R21 控制结构嵌套与方法长度

R20 完成后用 JDK 21 语法树复核 7 个后端模块的 1,529 个生产 Java 文件。按[方法拆分与嵌套](../standards/java.md#方法拆分与嵌套)统计单个方法内的最大控制结构深度，平级分支不叠加。147 个文件中有 234 个方法超过两层。下表保留整改前数量，前四项按最大深度互斥分组，第五项单独复核长度。

| 子项 | 范围 | 处理方式 | 进度 |
|---|---|---|---|
| [R21-01](#r21-01-六层嵌套) | 6 层，2 个 | 简化应用清单校验和工作负载转换，修复固定 IP 注解丢失 | 已完成 |
| [R21-02](#r21-02-五层嵌套) | 5 层，8 个 | 简化应用晋级、IPAM 块统计、源码差异、流水线日志、应用复制、调度规则、应用状态和 Secret 引用判断 | 已完成 |
| [R21-03](#r21-03-四层嵌套) | 4 层，40 个 | 先简化分支和循环，再提取独立职责，保留事务和异常处理范围 | 已完成 |
| [R21-04](#r21-04-三层嵌套) | 3 层，184 个 | 整理 66 个，保留 118 个，见[逐项复核清单](backend-review-r21-04.md) | 已完成 |
| [R21-05](#r21-05-组件状态合成) | 超过 80 行，单独复核 1 个 | 将 [ClusterComponentService.compose](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L1191) 中的配方字段初始化独立出来，状态判定仍集中在一处 | 已完成 |

沿用[减少嵌套的优先顺序](../standards/java.md#减少嵌套的优先顺序)，调整前后对照业务结果和调用顺序。另两个长方法 [R01-12](backend-review-r01.md#r01-12-卷来源参数校验) 和 [R01-15](backend-review-r01.md#r01-15-默认认证过滤器链) 沿用保留结论，其中 R01-12 已包含在三层统计内。

#### R21-01 六层嵌套

- [BusinessPodPolicy.manifest](../../k8s-server/src/main/java/com/coding/k8sserver/services/BusinessPodPolicy.java#L134) 按清单顺序处理资源，只提取 Service 校验。先检查暴露权限，再核对 NodePort。范围内的端口跳过线上查询，范围外的端口仍逐个核对同名服务的应用归属、类型及历史端口。预览与发布沿用原有凭据检查，模板无改动时返回原 YAML。
- [WorkloadConverter.base](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/workload/WorkloadConverter.java#L114) 先填充工作负载元数据，缺少模板或规格时直接返回。镜像摘要只取普通容器。固定 IP 在模板注解副本上解析，成功后移入 `staticIps`，保留其他注解和完整 Pod 规格。

**固定 IP 注解丢失**　先用 Fabric8 客户端对本机模拟的 Kubernetes 接口执行读取、编辑和完整更新。原实现有 6 项失败。Deployment、StatefulSet 和 DaemonSet 读取时都保留了无法解析的 `cni.projectcalico.org/ipAddrs`，只改镜像后，转换器因 `staticIps` 为空而从发出的 PATCH 中移除了原注解。

[完整表单更新](../../k8s-core/src/main/java/com/coding/k8score/operations/workload/WorkloadOperations.java#L106) 在模板校验前[核对本次查询的线上原值](../../k8s-core/src/main/java/com/coding/k8score/converter/impl/workload/WorkloadConverter.java#L909)。仅当 `staticIps` 为 `null`、表单原样带回线上注解且其值为空白或无法解析时才保留。显式提交空列表、删除该注解或填写新地址时，以本次编辑为准。创建和更新都不能通过普通注解新增或改写固定 IP。行内改镜像和回滚沿用各自的模板。

**回归覆盖**　新增 19 项回归，覆盖[清单权限、端口边界和错误顺序](../../k8s-server/src/test/java/com/coding/k8sserver/services/BusinessPodPolicyTest.java)、[模板元数据和空值](../../k8s-core/src/test/java/com/coding/k8score/converter/impl/workload/WorkloadTemplateMetadataTest.java)、[三种工作负载的更新请求及固定 IP 的保留、替换和清空](../../k8s-server/src/test/java/com/coding/k8sserver/services/WorkloadStaticIpUpdateTest.java)。复扫全部生产 Java 文件，两个目标方法均由六层降至两层，新增方法均不超过两层，其他超两层方法清单未变。

**验证结果**　13 个相关测试类共 140 项定向测试通过，包含修复前失败的 6 项。根目录执行 `mvn -o -fae test`，核对 7 个后端模块的 555 份 Surefire XML，共 6,340 项通过，失败、错误和跳过均为 0。固定 IP 测试核对了客户端发出的请求体，未在真实集群验证服务端字段归属和 Calico 行为。

#### R21-02 五层嵌套

先在原实现上增加 14 项回归，8 个测试类共 260 项通过。整理后复扫 1,529 个生产 Java 文件，8 个目标方法中 3 个降至一层，5 个降至两层。新增方法均未超过两层。剩余 146 个文件中有 40 个四层方法、184 个三层方法，清单与本项开始时一致。

| 原五层方法 | 当前深度 | 保留的行为与验证依据 |
|---|---|---|
| [CalicoIpamOperations.blockStats](../../k8s-core/src/main/java/com/coding/k8score/operations/calico/CalicoIpamOperations.java#L190) | 2 层 | 保留地址池过滤、节点及 CIDR 搜索。块内地址分类已在 [R21-F01](#r21-f01-calico-ipam-地址统计) 统一。[回归测试](../../k8s-core/src/test/java/com/coding/k8score/operations/calico/CalicoIpamOperationsTest.java) |
| [SecretConsumers.podSpecUsesSecret](../../k8s-server/src/main/java/com/coding/k8sserver/components/SecretConsumers.java#L172) | 1 层 | 按直接挂载、投射卷、初始化容器和普通容器的原顺序检查，命中即停止。空来源不影响后续判断。 [回归测试](../../k8s-server/src/test/java/com/coding/k8sserver/components/SecretConsumersTest.java) |
| [AppScheduling.k8sAffinity](../../platform-api/src/main/java/com/coding/platformapi/app/AppScheduling.java#L22) | 1 层 | 分别处理节点必选和偏好条件，跳过空条件，保留权重、规则顺序和同级 Pod 规则。 [回归测试](../../platform-api/src/test/java/com/coding/platformapi/app/AppSchedulingTest.java) |
| [AppCopyResources.fields](../../platform-api/src/main/java/com/coding/platformapi/services/AppCopyResources.java#L23) | 2 层 | 镜像拉取凭据和投射卷各自收集引用。字段路径和替换回调使用原位置，避免空槽及重复名称导致错写。 [回归测试](../../platform-api/src/test/java/com/coding/platformapi/services/AppCopyBindingsTest.java) |
| [AppPromotionService.preflight](../../platform-api/src/main/java/com/coding/platformapi/services/AppPromotionService.java#L241) | 2 层 | 保留并发发布检查、依赖和能力检查、发布校验及试渲染的顺序。预览与提交的异常处理、事务和加锁范围不变。 [回归测试](../../platform-api/src/test/java/com/coding/platformapi/services/AppPromotionServiceTest.java) |
| [AppReleaseService.liveStates](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L1481) | 2 层 | 在同一个异常处理范围内逐项回填对象状态、Pod 异常和实际端口。中途异常仍保留已有结果，其余已部署对象缺少状态时显示 UNKNOWN。 [回归测试](../../platform-api/src/test/java/com/coding/platformapi/services/AppReleaseServiceTest.java) |
| [PipelineRunService.liveLogs](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineRunService.java#L690) | 2 层 | 所有容器共用本轮起始时间，下一轮才使用本批最大游标。只有边界行时保留游标，整批无时间戳时仍按原规则回退。 [回归测试](../../platform-api/src/test/java/com/coding/platformapi/services/PipelineRunServiceTest.java) |
| [SourcePreviewService.diff](../../platform-api/src/main/java/com/coding/platformapi/services/SourcePreviewService.java#L772) | 1 层 | 在读取器关闭前汇总 JGit 新旧行区间。列表截断不影响总数，二进制文件不计行数，删除和重命名路径沿用原规则。 [回归测试](../../platform-api/src/test/java/com/coding/platformapi/services/SourcePreviewServiceTest.java) |

**定向验证**　扩展到 16 个测试类共 393 项通过。另用固定随机种子 2102 生成 10,000 组流水线日志输入，对照整理前后的方法实现。日志文本、增量标记、游标和容器读取顺序均一致，包含 3,960 组全量重读。

**全量验证**　根目录执行 `mvn -o -fae test`，核对 7 个后端模块本次生成的 555 份 Surefire XML，共 6,354 项通过，失败、错误和跳过均为 0。未在真实 Kubernetes 或 Calico 集群执行操作。

#### R21-03 四层嵌套

先在原实现上补充 20 项回归，88 个相关测试类共 851 项通过。再整理 4 个模块中 38 个生产文件的 40 个方法，优先用提前返回、跳过无效项和合并条件减少嵌套。涉及单个资源的异常处理、按批次复用的查询结果和独立校验时，按职责提取。

用 JDK 21 语法树复扫 1,529 个生产 Java 文件。原四层方法中 5 个降至一层、35 个降至两层，新增方法均未超过两层。剩余 128 个文件中的 184 个三层方法与本项开始时一致，留给 R21-04 逐项复核。

| 范围 | 原四层方法与当前深度 | 保留的行为 | 相关测试 |
|---|---|---|---|
| 授权与标签 | [KubernetesClientFactory.ensureRoleBindings](../../k8s-core/src/main/java/com/coding/k8score/factory/KubernetesClientFactory.java#L370) 2 层、[NamespaceAllocationLabels.backfill](../../k8s-server/src/main/java/com/coding/k8sserver/services/NamespaceAllocationLabels.java#L30) 2 层 | 补建 RoleBinding 前复核分配、角色和空间 UID，已有绑定不覆盖。补标签时每条分配单独加锁和提交，一条失败后继续。 | [TenantCredentials](../../k8s-core/src/test/java/com/coding/k8score/factory/TenantCredentialsTest.java)、[NamespaceAllocationLabels](../../k8s-server/src/test/java/com/coding/k8sserver/services/NamespaceAllocationLabelsTest.java) |
| IPAM | [CalicoIpamOperations.parseBlock](../../k8s-core/src/main/java/com/coding/k8score/operations/calico/CalicoIpamOperations.java#L415) 1 层 | 优先采用显式空闲列表，包括空列表。仅在列表不可用时读取分配位图。重复扣减已在 [R21-F01](#r21-f01-calico-ipam-地址统计) 修复。 | [CalicoIpamOperations](../../k8s-core/src/test/java/com/coding/k8score/operations/calico/CalicoIpamOperationsTest.java) |
| GPU 设备与声明 | [DraInventory.merge](../../k8s-core/src/main/java/com/coding/k8score/operations/core/DraInventory.java#L133) 2 层、[DraPodClaims.read](../../k8s-core/src/main/java/com/coding/k8score/operations/core/DraPodClaims.java#L22) 2 层 | 按资源池最新代次收集切片，同代设备去重，未收齐时只展示详情。保留普通容器和初始化容器的声明引用。 | [DraDetails](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/DraDetailsTest.java) |
| GPU 依赖与配额 | [GpuDeviceClassCleanup.scan](../../k8s-core/src/main/java/com/coding/k8score/operations/core/GpuDeviceClassCleanup.java#L118) 2 层、[GpuDeviceClassOperations.quotas](../../k8s-core/src/main/java/com/coding/k8score/operations/core/GpuDeviceClassOperations.java#L109) 2 层 | 逐页核对依赖，游标重复或对象身份不完整时阻止清理。只统计有效配额，分别读取各规格的限制和用量。 | [GpuDeviceClassCleanup](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/GpuDeviceClassCleanupTest.java)、[GpuDeviceClass](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/GpuDeviceClassTest.java) |
| GPU 供给与调度 | [GpuNodeEvidence.runningPlugins](../../k8s-core/src/main/java/com/coding/k8score/operations/core/GpuNodeEvidence.java#L107) 2 层、[GpuScheduling.preview](../../k8s-core/src/main/java/com/coding/k8score/operations/core/GpuScheduling.java#L63) 2 层、[GpuCatalog.from](../../platform-api/src/main/java/com/coding/platformapi/services/GpuCatalog.java#L81) 2 层 | 按运行中容器的镜像标识核实版本。保留节点首个排除原因和单节点剩余量判定，供给目录仍区分未知绑定和空绑定。 | [GpuScheduling](../../k8s-core/src/test/java/com/coding/k8score/operations/core/GpuSchedulingTest.java)、[NodeService](../../platform-api/src/test/java/com/coding/platformapi/services/NodeServiceTest.java) |
| 组件维护 | [WebhookMaintenance.change](../../k8s-core/src/main/java/com/coding/k8score/operations/core/WebhookMaintenance.java#L126) 2 层、[ChartImageOverlay.of](../../k8s-server/src/main/java/com/coding/k8sserver/components/ChartImageOverlay.java#L55) 2 层 | 清理失效回调前复核 Service，删除最后一项沿用版本校验。子 Chart 按依赖别名或目录名合并，最后处理模板中的固定镜像。 | [WebhookMaintenance](../../k8s-server/src/test/java/com/coding/k8sserver/WebhookMaintenanceTest.java)、[ChartImageOverlay](../../k8s-server/src/test/java/com/coding/k8sserver/components/ChartImageOverlayTest.java) |
| 对象存储 | [SeaweedS3ConfigObjects.anonymousReadBuckets](../../k8s-server/src/main/java/com/coding/k8sserver/components/SeaweedS3ConfigObjects.java#L154) 2 层、[SeaweedS3Service.bucketStats](../../k8s-server/src/main/java/com/coding/k8sserver/services/SeaweedS3Service.java#L217) 1 层 | 匿名读取授权保留顺序和重复项。单桶统计达到 5,000 个对象时，仅有下一项才标为截断。 | [SeaweedS3ConfigObjects](../../k8s-server/src/test/java/com/coding/k8sserver/components/SeaweedS3ConfigObjectsTest.java)、[SeaweedBucketReceipt](../../k8s-server/src/test/java/com/coding/k8sserver/services/SeaweedBucketReceiptTest.java) |
| 凭据与挂载 | [SecretConsumers.containersUseSecret](../../k8s-server/src/main/java/com/coding/k8sserver/components/SecretConsumers.java#L205) 2 层、[BusinessCredentials.middleware](../../k8s-server/src/main/java/com/coding/k8sserver/services/BusinessCredentials.java#L146) 1 层、[BusinessPodPolicy.enforce](../../k8s-server/src/main/java/com/coding/k8sserver/services/BusinessPodPolicy.java#L46) 2 层、[CertificateUsageService.mounts](../../k8s-server/src/main/java/com/coding/k8sserver/services/CertificateUsageService.java#L111) 2 层 | 按原顺序检查容器和投射卷引用，中间件凭据按命名空间匹配，重名取首条。证书只统计实际挂载并核对 subPath。 | [SecretConsumers](../../k8s-server/src/test/java/com/coding/k8sserver/components/SecretConsumersTest.java)、[BusinessPodPolicy](../../k8s-server/src/test/java/com/coding/k8sserver/services/BusinessPodPolicyTest.java)、[CertificateUsageService](../../k8s-server/src/test/java/com/coding/k8sserver/services/CertificateUsageServiceTest.java) |
| 清单执行 | [ManifestApplier.apply](../../k8s-server/src/main/java/com/coding/k8sserver/kube/ManifestApplier.java#L159) 2 层、[ManifestApplier.deleteManifest](../../k8s-server/src/main/java/com/coding/k8sserver/kube/ManifestApplier.java#L215) 2 层 | 预览沿用 dryRun 和字段管理器，单项失败后继续处理后续资源。删除时不计入原本就不存在的资源。 | [ManifestApplier](../../k8s-server/src/test/java/com/coding/k8sserver/kube/ManifestApplierTest.java) |
| 流水线 | [PipelineArchiveService.mergeCommits](../../k8s-server/src/main/java/com/coding/k8sserver/pipeline/PipelineArchiveService.java#L150) 2 层、[PipelineRunOrphanSweeper.bootScan](../../k8s-server/src/main/java/com/coding/k8sserver/pipeline/PipelineRunOrphanSweeper.java#L121) 2 层、[PipelineAutoDeployService.tick](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineAutoDeployService.java#L243) 2 层 | 提交信息按成功节点、仓库和 SHA 匹配，全部处理后才回写。启动扫描保留重试条件，自动部署隔离单次失败并在退出时复位并发标记。 | [PipelineArchiveService](../../k8s-server/src/test/java/com/coding/k8sserver/pipeline/PipelineArchiveServiceTest.java)、[PipelineRunOrphanSweeper](../../k8s-server/src/test/java/com/coding/k8sserver/pipeline/PipelineRunOrphanSweeperTest.java)、[PipelineAutoDeployService](../../platform-api/src/test/java/com/coding/platformapi/services/PipelineAutoDeployServiceTest.java) |
| 应用表单 | [AppScheduling.podTerms](../../platform-api/src/main/java/com/coding/platformapi/app/AppScheduling.java#L81) 2 层、[AppSettings.normalize](../../platform-api/src/main/java/com/coding/platformapi/app/AppSettings.java#L46) 2 层 | 调度条件保留原有过滤、顺序和偏好权重。追踪采样率仍先于网格相关校验。 | [AppScheduling](../../platform-api/src/test/java/com/coding/platformapi/app/AppSchedulingTest.java)、[AppSettings](../../platform-api/src/test/java/com/coding/platformapi/app/AppSettingsTest.java) |
| 监控存储 | [MonitoringStorage.clearRetrySelections](../../platform-api/src/main/java/com/coding/platformapi/components/MonitoringStorage.java#L111) 1 层、[MonitoringStorage.check](../../platform-api/src/main/java/com/coding/platformapi/components/MonitoringStorage.java#L155) 2 层 | 显式清空固定节点时保留其他选择器。按表单顺序校验，同一次请求内按需复用节点与存储类查询结果。 | [MonitoringStorage](../../platform-api/src/test/java/com/coding/platformapi/components/MonitoringStorageTest.java) |
| 监控采样 | [ExpansionUsage.aggregate](../../platform-api/src/main/java/com/coding/platformapi/metrics/ExpansionUsage.java#L142) 2 层、[GpuMemorySamples.latest](../../platform-api/src/main/java/com/coding/platformapi/metrics/GpuMemorySamples.java#L46) 2 层、[AppMonitoringService.read](../../platform-api/src/main/java/com/coding/platformapi/services/AppMonitoringService.java#L308) 2 层 | 扩容统计和显存采样跳过无效点，显存只取最新有效时刻。应用监控遇到异常则结束当次查询，保留先前已写入的序列。 | [ExpansionUsage](../../platform-api/src/test/java/com/coding/platformapi/metrics/ExpansionUsageTest.java)、[GpuMemorySamples](../../platform-api/src/test/java/com/coding/platformapi/metrics/GpuMemorySamplesTest.java)、[AppMonitoringService](../../platform-api/src/test/java/com/coding/platformapi/services/AppMonitoringServiceTest.java) |
| 租户观测范围 | [MetricsService.tenantAggregate](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java#L449) 2 层、[TempoTraceClient.serviceNames](../../platform-api/src/main/java/com/coding/platformapi/trace/TempoTraceClient.java#L222) 2 层 | 按集群及租户分配过滤指标。Tempo 多分配查询或单分配标签为空时，仅从命中范围的 Span 取服务名。 | [MetricsServiceTenant](../../platform-api/src/test/java/com/coding/platformapi/metrics/MetricsServiceTenantTest.java)、[TempoTraceClient](../../platform-api/src/test/java/com/coding/platformapi/trace/TempoTraceClientTest.java) |
| 告警与规则 | [RuleRuntimeMatcher.match](../../platform-api/src/main/java/com/coding/platformapi/metrics/RuleRuntimeMatcher.java#L81) 2 层、[AlertService.firstAllocatedNamespace](../../platform-api/src/main/java/com/coding/platformapi/services/AlertService.java#L388) 1 层、[PrometheusRuleService.stampNamespace](../../platform-api/src/main/java/com/coding/platformapi/services/PrometheusRuleService.java#L196) 2 层 | 保留规则匹配歧义及加载宽限期的处理，仅告警规则注入平台标签和注解。自检取首个有效空间，反查失败仍可继续。 | [RuleRuntimeMatcher](../../platform-api/src/test/java/com/coding/platformapi/metrics/RuleRuntimeMatcherTest.java)、[AlertSelfTest](../../platform-api/src/test/java/com/coding/platformapi/services/AlertSelfTestTest.java)、[PrometheusRuleService](../../platform-api/src/test/java/com/coding/platformapi/services/PrometheusRuleServiceTest.java) |
| 命名空间审批 | [NamespaceRequestService.review](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java#L459) 2 层 | 申请行锁、原分配与 UID 复核、GPU 确认及批次登记均留在原事务中。提交后才执行，失败重试和人工结束条件不变。 | [NamespaceApprovalFlow](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceApprovalFlowTest.java)、[NamespaceRequestService](../../platform-api/src/test/java/com/coding/platformapi/services/NamespaceRequestServiceTest.java) |
| 权限与审计 | [PermissionService.withCandidate](../../platform-api/src/main/java/com/coding/platformapi/services/PermissionService.java#L200) 2 层、[AuditTargetResolver.probe](../../platform-common/src/main/java/com/coding/common/audit/AuditTargetResolver.java#L134) 2 层 | 权限变更在副本上按原顺序模拟。审计按参数顺序取第一个非 null 值，空字符串也算命中。 | [PermissionService](../../platform-api/src/test/java/com/coding/platformapi/services/PermissionServiceTest.java)、[AuditTargetResolver](../../platform-common/src/test/java/com/coding/common/audit/AuditTargetResolverTest.java) |
| 工作负载 | [WorkloadValidator.validateC](../../platform-api/src/main/java/com/coding/platformapi/services/validation/WorkloadValidator.java#L257) 2 层、[WorkloadService.exposeFor](../../platform-api/src/main/java/com/coding/platformapi/services/WorkloadService.java#L218) 2 层 | 先检查普通容器和初始化容器挂载，再检查 StatefulSet 声明模板引用。保留服务选择器匹配条件和有效端口的原顺序。 | [WorkloadMountValidation](../../platform-api/src/test/java/com/coding/platformapi/services/validation/WorkloadMountValidationTest.java)、[WorkloadServiceActions](../../platform-api/src/test/java/com/coding/platformapi/services/WorkloadServiceActionsTest.java) |

**定向验证**　整理后复跑同一组 88 个测试类，851 项全部通过，失败、错误和跳过均为 0。 建立基线时修正了两处测试模拟。租户凭据测试先取得命名空间操作对象，再配置按名称查询的返回值，避免嵌套设置 Mockito 桩。清单预览按 Fabric8 的实际返回类型模拟 `NamespaceableResource`，并显式返回 `dryRun()` 后的操作对象。

**行为对照**　将整理前的实现单独编译，与当前实现对照。固定随机种子 2103 生成 10,000 组 GPU 调度预览，返回值和排除原因顺序一致。另用 6,000 组卷挂载和声明模板组合核对 `validateC`，用 520 组追踪、采样率和服务网格设置核对 `normalize`。接受或拒绝、归一化结果、异常类型及提示均一致。

**全量验证**　根目录执行 `mvn -o -fae test`，核对 7 个后端模块本次生成的 556 份 Surefire XML，共 6,374 项通过，失败、错误和跳过均为 0。已逐项确认新增的 20 项回归和跨模块的 4 个权限测试类均有执行。测试使用本地数据和模拟客户端，未连接真实 Kubernetes、对象存储、监控、链路追踪服务或生产数据库。

#### R21-04 三层嵌套

[逐项复核清单](backend-review-r21-04.md) 列出全部 184 个方法、源码位置和处理理由。整理 4 个模块中 52 个生产文件的 66 个方法。优先提前退出、合并重复转换及分离独立判断。节点统计改用现有 DTO 的具名字段，移除 8 个数组下标。网关端口分配仍按原有顺序回收和重试，告警认领保留事件行锁与同一事务。

**保留结论**　90 个文件中的 118 个方法保持三层。例如 PodMonitor 和 ServiceMonitor 的采集池查询仍在同一个 `try` 内，任一查询失败沿用整批降级。另有逐项隔离失败、资源关闭、版本冲突重试及直接遍历层级数据等情况，拆分会让处理范围更难判断。JDK 21 复扫 1,529 个生产文件，保留方法的原始内容均未变化，未新增超过两层的方法。

**回归覆盖**　先补 10 项测试，覆盖[普通及初始化容器状态、重启次数和异常去重](../../k8s-core/src/test/java/com/coding/k8score/converter/impl/core/CoreV1PodConverterTest.java)、[HPA 指标优先级](../../k8s-core/src/test/java/com/coding/k8score/converter/impl/autoscaling/HpaV2ConverterTest.java)、[Prometheus 标签和采集目标](../../platform-api/src/test/java/com/coding/platformapi/metrics/PromDiscoveryClientTest.java)、[租户边界与重复认领](../../platform-api/src/test/java/com/coding/platformapi/services/AlertServiceTest.java)、[流水线复用节点](../../platform-api/src/test/java/com/coding/platformapi/services/PipelineRunServiceTest.java)和[探针错误与容忍时间清理顺序](../../platform-api/src/test/java/com/coding/platformapi/services/validation/WorkloadProbeValidationTest.java)。整理前后同一组 75 个测试类各通过 1,073 项，均无失败、错误或跳过。

**行为对照**　单独编译整理前的实现。固定随机种子 2104，对照 [CoreV1NodeOperations.aggregate](../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1NodeOperations.java#L389) 的 5,000 批输入，共 30,156 个 Pod、9,332 组节点统计，数量、状态、资源请求、上限及设备绑定一致。对照 [ManagedResourceGuard.managedBy](../../k8s-server/src/main/java/com/coding/k8sserver/components/ManagedResourceGuard.java#L75) 的 27,648 组标签、Helm 注解和属主组合，组件、中间件及无匹配三类结果一致。

**全量验证**　根目录执行 `mvn -o -fae test`，核对 7 个后端模块本轮生成的 559 份 Surefire XML，6,384 项通过，失败、错误和跳过均为 0。确认新增 10 项及跨模块的 4 个权限测试类均已执行。验证使用本地数据、模拟客户端与本机 HTTP 服务，未在真实集群或生产数据库执行操作。

#### R21-05 组件状态合成

原 `compose` 共 86 行。前半段根据组件定义和集群画像组装配方字段，独立为 [initialStatus](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L1142)（38 行）。在判断探测结果前填好操作范围、版本、发布清单和表单，确保提前返回时仍有配方信息。[compose](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java#L1191)（51 行）保留原有的判定顺序，便于对照各个分支何时返回未知、未安装、健康或不健康。两个方法最多嵌套两层。

**回归覆盖**　新增[能力快照为空](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L849)和[副本数缺项](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L870)共 3 项，前者不填运行信息，后者保留已观测到的版本和计数。补强[画像不可读](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L1682)时的断言，确认缺少配方仍正常判断安装状态。整理前后同一组 8 个测试类各通过 553 项，无失败、错误或跳过。

**行为对照**　单独编译整理前的实现，遍历 12 种组件、4 种画像输入（管理、业务、`null`、空串）、3 种能力快照、14 种探测结果和 5 种告警网关配置。共 10,080 组，9,996 组返回的完整状态 JSON 一致，84 组无效告警地址触发的异常类型、业务码和提示一致。

**模块验证**　根目录执行 `mvn -o -fae -pl platform-api -am test`。核对本轮 283 份 Surefire XML，platform-api 3,400 项、platform-common 185 项、platform-data 8 项，共 3,593 项通过，失败、错误和跳过均为 0。JDK 21 复扫 1,529 个生产文件，原有 118 个三层方法清单未变。未在真实集群验证。

#### R21-F01 Calico IPAM 地址统计

**已修复**　[块统计](../../k8s-core/src/main/java/com/coding/k8score/operations/calico/CalicoIpamOperations.java#L190)和[地址池汇总](../../k8s-core/src/main/java/com/coding/k8score/operations/calico/CalicoIpamOperations.java#L137)共用[地址分类](../../k8s-core/src/main/java/com/coding/k8score/operations/calico/CalicoIpamOperations.java#L235)。已分配的地址始终计入占用，释放后若仍在保留段内才计入保留。未分配且未保留才算空闲。接口字段不变，[池汇总](../../platform-common/src/main/java/com/coding/common/models/k8s/dto/PoolIpamSummaryDTO.java)的 `reserved` 现在排除保留段中的在用地址。

| 复现场景 | 原结果 | 修复后 |
|---|---|---|
| 构造 `10.2.0.0/19` 的块，全部未分配，保留第一个地址 | 空闲 8,192、保留 1、已分配 −1 | 空闲 8,191、保留 1、已分配 0 |
| `/26` 池中末两个地址已分配，随后将这两个地址加入保留段 | 空闲 60、保留 2、已分配 2 | 空闲 62、保留 0、已分配 2 |

**范围与性能**　项目内置的 [Calico v3.33.0 IPPool 校验](../../k8s-server/src/main/resources/charts/components/projectcalico-crds/v3.33.0/chart/templates/calico/projectcalico.org_ippools.yaml#L229)限制单块最多 4,096 个地址。`/19` 是防御性测试，第二种场景在常规块大小下也可复现。块统计只遍历已返回的未分配地址，忽略越界偏移。池汇总先合并保留段，再按区间计算覆盖量，只在有占用的块内排除重叠。未创建的块不逐个遍历，逐 IP 明细仍限制 4,096 个地址。IPv6 区间计算使用精确整数，输出时各字段独立封顶。

**回归验证**　[统计测试](../../k8s-core/src/test/java/com/coding/k8score/operations/calico/CalicoIpamOperationsTest.java#L168)覆盖已分配后保留、释放、重叠和跨池区间、已删除块、IPv6 饱和、4,096 地址边界及超大稀疏块。修正旧用例中已分配地址又计为保留的预期。[API 测试](../../platform-api/src/test/java/com/coding/platformapi/services/CalicoServiceTest.java#L180)验证读缓存前仍校验能力，删除前绕过缓存重新检查占用。权限、缓存键、有效期和删除守卫未改。

**独立对照**　固定随机种子 2101，用逐地址分类核对 5,000 个 IPv4 和 5,000 个 IPv6 构造池，109,847 条块统计、10,000 次空闲点查和 70,384 条地址明细均一致。同一批输入分别运行修复前后的实现，已分配数、容量、块数量、常规块统计、空闲点查和分页结果一致。另在 Java 堆上限 192 MiB 的条件下核对一个 IPv6 `/64` 池中的 12,000 个已物化块及 12,000 段互不相交的保留地址，汇总与逐块结果符合预期。

**全量验证**　根目录执行 `mvn -o -fae test`，核对 7 个后端模块本轮生成的 559 份 Surefire XML，6,399 项通过，失败、错误和跳过均为 0。确认新增 12 项回归均已执行，IPAM、缓存和权限相关的 8 个测试类共 71 项通过。未在真实集群验证。

#### R21-F02 JWS 签名与验签的密钥检查

**已修复**　原 [getJWT](../../platform-common/src/main/java/com/coding/common/components/jwt/impl/JwsTokenStrategy.java#L161) 在算法受支持、首选密钥实际类型不符时可能直接返回未经验证的对象。[sign](../../platform-common/src/main/java/com/coding/common/components/jwt/impl/JwsTokenStrategy.java#L98) 在相同情况下会在序列化阶段抛出非预期异常。用隔离的测试密钥和内存密钥源复现了两条路径。生产调用中确认 [Auth 编码器](../../platform-auth/src/main/java/com/coding/auth/config/AuthorizationServerConfig.java#L415) 使用签名入口，未发现业务请求通过此工具验签，未认定存在现网鉴权绕过。

**选择与校验**　[Auth 密钥源](../../platform-auth/src/main/java/com/coding/auth/PlatformAuthApplication.java#L46)和[数据库加载顺序](../../platform-common/src/main/java/com/coding/common/components/JwkService.java#L30)保持原样。验签按原有密钥编号、算法和新增的签名用途筛选，并复核来源返回的首项。两条路径均要求 `use=sig`，若声明了 `key_ops`，还须允许本次签名或验签操作。客户端 HMAC 仍可没有 `kid`。缺少候选、用途或类型不符时直接失败，不改用后续密钥。

**处理边界**　[签名器](../../platform-common/src/main/java/com/coding/common/components/jwt/impl/JwsTokenStrategy.java#L118)和[验签器](../../platform-common/src/main/java/com/coding/common/components/jwt/impl/JwsTokenStrategy.java#L200)只接受原有 HMAC、RSA（含 PSS）、ECDSA 算法族。签名成功后才序列化，验签明确成功后才返回 JWT。保留验签结果为假时的异常类型和调用方降级约定。异常只使用固定提示，底层故障仅保留类型和栈帧。未改动 Auth 编码器、JWE、资源服务器解码器、权限及声明校验。

**回归验证**　[公共策略](../../platform-common/src/test/java/com/coding/common/components/jwt/impl/JwsTokenStrategyTest.java#L39)覆盖三类算法、密钥轮换、用途和操作限制、无候选、类型错误、无效签名和异常脱敏。[Auth 编码器](../../platform-auth/src/test/java/com/coding/auth/config/AuthorizationServerJwsTest.java#L50)覆盖无编号的客户端 HMAC、按优先级签名后加密为 JWE、首选密钥异常时终止。单独编译修复前的实现，使用本地临时密钥对 HS、RS、PS、ES 各 256、384、512 共 12 种算法双向验签，24 次验证通过，令牌头和声明一致。

**全量验证**　根目录执行 `mvn -o -fae test`，核对 7 个后端模块本轮生成的 561 份 Surefire XML，6,433 项通过，失败、错误和跳过均为 0。上述结果含新增的 34 项回归，密钥、签发、解码和权限相关的 13 个测试类共 103 项通过。JDK 21 复扫确认 `getJWT` 降至两层，其余三层方法清单未变。验证使用本地临时密钥，未读取生产密钥或连接在用认证服务。

### R22 公开方法的参数说明

**已完成**　按[注释规范](../standards/java.md#注释规范)核对有方法体、已写部分 `@param` 且未标记 `@Override` 的公开方法及构造器。排除类型参数和测试代码，与 09 的接口及抽象方法分开统计。基线为 184 个声明、361 个缺失参数。[BusinessPodPolicy.manifest](../../k8s-server/src/main/java/com/coding/k8sserver/services/BusinessPodPolicy.java#L134) 在此前整改中已补齐 4 个，本轮补齐其余 182 个方法和 1 个构造器。

| 模块 | 文件 | 方法及构造器 | 补齐的参数 | 这些声明的参数总数 |
|---|---:|---:|---:|---:|
| platform-api | 49 | 102 | 192 | 325 |
| k8s-server | 26 | 50 | 108 | 187 |
| k8s-core | 10 | 17 | 34 | 52 |
| platform-common | 7 | 9 | 14 | 24 |
| platform-auth | 4 | 5 | 9 | 16 |
| 合计 | 96 | 183 | 357 | 604 |

**契约复核**

- [API 调用](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sLifecycleClient.java#L200)和[执行面](../../k8s-server/src/main/java/com/coding/k8sserver/services/K8sProvisioningService.java#L170)统一说明命名空间归属与 UID 校验。仅在未传预期 UID 且目标空间不存在时允许创建，已存在的空间仍须核对申请或分配标识。
- [父网关查询](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sMeshClient.java#L94)补充租户可访问的其他命名空间。[IPAM 分页](../../platform-api/src/main/java/com/coding/platformapi/services/CalicoService.java#L375)说明未认领的块内仍可能有保留地址。
- [文件补丁预览](../../platform-api/src/main/java/com/coding/platformapi/services/PipelineRunService.java#L993)将原先合写的 `sha/baseSha` 拆成两条 `@param` 说明。[运行监听](../../k8s-core/src/main/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperations.java#L948)说明重复事件可能再次触发回调，[归档快照](../../k8s-core/src/main/java/com/coding/k8score/operations/pipelinerun/PipelineRunOperations.java#L986)明确按容器限制日志读取量。

**验证**　JDK 21 复扫 7 个后端模块的 1,529 个生产 Java 文件。183 个目标声明的 604 个参数均有非空说明，名称、顺序和数量与签名一致，原口径剩余缺项为 0。对照整改前工作区快照，96 个 Java 文件仅目标 Javadoc 有变化，可执行代码、字符串和注解均未变。根目录使用 `mvn -o -fae` 指定 27 个测试类执行 `test`，7 个模块构建成功，核对 Surefire 报告共 446 项通过，失败、错误和跳过均为 0。本轮未跑全量测试。

#### R22-F01 节点驱逐布尔参数顺序

**已整改**　原先预览和执行分别按 `deleteEmptyDir, force` 和 `force, deleteEmptyDir` 传递布尔值。原调用方传参正确，但调用时容易误换位置。现在[执行面两个入口](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/NodeController.java#L273)均先核对集群，再按相同规则构造本次请求的 [`EnumSet<DrainOption>`](../../k8s-core/src/main/java/com/coding/k8score/operations/core/DrainOption.java#L4)。字段缺失、为 `null` 或为 `false` 时不启用对应选项。HTTP 路径、请求字段、响应、平台权限边界和审计保持原样。

| 请求字段 | 选项 | [预览](../../k8s-core/src/main/java/com/coding/k8score/operations/core/DrainImpact.java#L63)与[执行](../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1NodeOperations.java#L300)的行为 |
|---|---|---|
| `deleteEmptyDir` | `ALLOW_EMPTY_DIR` | 允许处理带 emptyDir 的 Pod。镜像 Pod、无控制器 Pod 和 DaemonSet 管理的 Pod 仍跳过 |
| `force` | `FORCE_ON_PDB` | 预览只对预计受预算阻断的 Pod 标记强制删除。执行时先申请驱逐，只有收到带 `DisruptionBudget` 原因的 HTTP 429 才允许使用原 UID 和资源版本请求删除，普通限流不会触发删除 |

**回归验证**　[执行面 HTTP 测试](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/NodeDrainControllerTest.java#L47)使用 MockMvc 和本地模拟 Kubernetes API，覆盖四种开关组合、缺省值、显式空值、预览无写入、跳过条件、普通限流、驱逐和删除的身份前置条件，以及集群校验失败时不访问节点。先在原实现运行 11 个新增用例和 10 个已有用例，重构后按相同业务断言复测，21 项全部通过。

在临时副本中互换两个请求字段的映射后，4 个只启用一项的用例均按预期失败，覆盖另一项为 `false` 或 `null` 的情况。正常映射下 11 个新增用例全部通过。根目录执行 `mvn -o -fae test`，7 个模块共 6,444 项通过，失败、错误、跳过均为 0。未在真实集群执行驱逐。

## 后端复审收尾

本轮只处理 R23、R24、R27、R28。先补回归测试，R24、R27、R28 均在原实现复现后修复。数据库结构 11–14 另见[数据库升级记录](#数据库结构与升级)。R17 真实集群验收单独处理。

| 编号 | 原实现的可观察结果 | 处理和边界 |
|---|---|---|
| R23 | 租户发布预检和中间件 Operator 安装失败时，命令输出可能随异常返回 | [发布预检](../../k8s-server/src/main/java/com/coding/k8sserver/app/AppTargetGuard.java#L204)和[Operator 安装](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/MiddlewareOperatorInstaller.java#L122)统一使用 `HelmResult.failureMessage`。保留原业务码、阶段和平台生成的提示，普通失败只补充正数退出码。更新了原来要求返回原文的测试 |
| R24 | 同一实例并发登记或改密会覆盖其他账号，清理最后一个账号可能误删新登记的凭据 | [共享 Secret 写入](../../k8s-server/src/main/java/com/coding/k8sserver/middleware/UsersSecret.java#L123)首次只创建，更新和删除带资源版本。仅遇到 409 时重读合并，含首次最多 3 次。已有资源 UID 变化、正在删除或目标口令、角色变化时停止。保留其他账号及元数据，不重放产品操作，Kafka 仍自行登记 |
| R27 | 两个请求可同时占用最后一个建桶名额，失败补偿可能删掉另一请求已登记的桶，登记失败也可能遗留新桶 | [建桶入口](../../platform-api/src/main/java/com/coding/platformapi/services/ObjectStorageService.java#L104)按集群和物理桶名前缀串行处理。[登记异常](../../platform-api/src/main/java/com/coding/platformapi/services/ObjectStorageService.java#L222)时回读本次记录，已提交则返回成功。仅在确认本次新建、地址和创建时间未变、无活动台账且仍持锁时尝试[补偿](object-storage.md#建桶失败处理) |
| R28 | 读取结束或客户端断开时，执行面未主动关闭集群日志输入流 | [日志转发](../../k8s-server/src/main/java/com/coding/k8sserver/components/PodLogQuery.java#L64)在退出时关闭输入流，响应流仍由容器管理。保留四种查询方式的优先级和 previous 语义，写出与关闭同时失败时保留写出异常 |

**回归验证**　新增 36 项用例，覆盖 R23 的 4 项、R24 的 10 项、R27 的 17 项及 R28 的 5 项。首轮在原实现运行的 138 项中，27 项断言失败、2 项报错。修复并补充边界用例后，根目录执行 `mvn -o -fae test`，7 个模块共 6,480 项全部通过，失败、错误、跳过均为 0。

**并发验证**　用两个独立的 Redisson 客户端连接本地同一 Redis，配合 H2、生产 Mapper XML 和模拟 S3，分别运行 20 轮最后一个名额争用和 20 轮补偿期间同名重试，全部通过。这 40 轮独立于 Maven 用例。未连接真实 Kubernetes 或 SeaweedFS。

## 覆盖范围和回归结果

| 模块 | 生产 Java | 测试 Java | OpenAPI 操作 |
|---|---:|---:|---:|
| platform-api | 485 | 209 | 523 |
| platform-auth | 42 | 13 | 15 |
| platform-common | 399 | 29 | — |
| platform-data | 101 | 5 | — |
| platform-gateway | 15 | 14 | — |
| k8s-core | 142 | 72 | — |
| k8s-server | 213 | 144 | 421 |
| 合计 | 1,397 | 486 | 959 |

另检查 46 个 Mapper XML、8 个 POM、1 份安装脚本和 44 个迁移脚本。采用静态扫描、Java 语法树和重点人工复核。工作区已有本地配置及测试审查材料，未纳入整改。

- 本轮未命中 `var`、控制体缺大括号、直接打印堆栈、已检查的固定或单线程池工厂、浮点字面量直接构造 BigDecimal、finally 直接返回、定义 equals 未定义 hashCode、测试禁用注解。
- 具名类型和接口或抽象方法未发现整段 Javadoc 缺失，record 参数名及顺序未发现不匹配。标签完整度另见 09。
- 未命中 MyBatis 注解 SQL、Mapper XML 星号投影或 `${}`。COUNT(*) 不属于星号投影。
- 复用上次生成的 OpenAPI 文档，生成后无更新的生产 Java 源文件。959 个操作均有摘要和标签。未发现项目自定义模型描述缺失，第三方 JsonNode、StreamingResponseBody 缺少类型描述，24 个缺少描述的属性均属于 JsonNode。
- 本轮未重新生成接口文档，未运行完整 P3C、Maven 测试、数据库执行计划或运行时故障验证。首次报告中的测试结果仅对应当时版本。

## 讨论与复测记录

按[测试与验证](../standards/testing.md)在仓库根目录执行测试。01–05 使用 `mvn -o -fae test`，其余批次单列命令。

- 01–02 修复后，7 个后端模块共 4,185 个测试通过，失败、错误、跳过均为 0。
- 03–05 整改后，7 个后端模块共 4,206 个测试通过，失败、错误、跳过均为 0。其中 platform-api 通过 2,413 个测试，较上轮新增 21 个。
- 06–07 单独执行 `mvn -o -pl platform-auth -am test`，platform-data、platform-common、platform-auth 共 220 个测试通过，失败、错误、跳过均为 0。其中 AUTH 新增 5 个测试。
- 08 补齐注解后执行 `mvn -o -fae test`，7 个后端模块共 4,211 个测试通过，失败、错误、跳过均为 0。
- 09 仅修改文档与 Javadoc。使用 JDK 21 的语法树和文档注释树复扫 1,897 个 Java 文件，检查 482 个无方法体的接口及抽象方法，参数名和顺序、返回值及声明异常标签均无缺口。逐文件剔除 Javadoc 注释块后，50 个文件的其余内容与基线一致。未重跑 Maven 测试。
- 10 执行 `mvn -o -pl platform-auth -am test`，platform-data、platform-common、platform-auth 共 223 个测试通过，失败、错误、跳过均为 0。复查测试日志，未发现用例设置的敏感标记。

| 编号 | 决定及适用范围 | 验证命令与结果 | 剩余风险 |
|---|---|---|---|
| 01 | 已修复 2 处强转。空请求体与语法错误也返回统一响应体 | 3 个服务分别覆盖空请求体、截断 JSON 和字段类型错误，9 例通过 | 保留服务间原有 HTTP 状态差异 |
| 02 | 已移除 3 处响应拼接。业务码 1003，固定中文提示 | 同一组用例验证消息全文和空数据，复查处理器日志未发现模拟输入值 | 只覆盖全局请求体读取失败分支 |
| 03 | 已移除 5 个 Controller 的 Client 或网关依赖 | [GPU 与节点扩容](../../platform-api/src/test/java/com/coding/platformapi/controllers/GpuAndWorkerEndpointsTest.java)核对调用路径、请求参数，[配额测试](../../platform-api/src/test/java/com/coding/platformapi/controllers/GpuQuotaControllerTest.java)覆盖受保护命名空间 | 使用模拟网关或 Client，未连接实际集群 |
| 04 | 已移除 2 个 Controller 的 3 个 Mapper 依赖 | [检索测试](../../platform-api/src/test/java/com/coding/platformapi/controllers/ResourceLookupControllerTest.java)覆盖有效租户、空结果、排序、截断和部分失败，[网格测试](../../platform-api/src/test/java/com/coding/platformapi/controllers/MeshGatewayClassRefsTest.java)覆盖拒绝及授权路径 | 3 秒预算按代码复核，未模拟真实慢查询 |
| 05 | 告警及集群业务编排已下沉 | [告警测试](../../platform-api/src/test/java/com/coding/platformapi/controllers/AlertWebhookControllerTest.java)覆盖部分落库、分发失败和重试，[组件端点](../../platform-api/src/test/java/com/coding/platformapi/controllers/ComponentLifecycleEndpointsTest.java)与[准入测试](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterOperationServiceTest.java)覆盖角色、操作人、查询优先级及审计目标 | 未联调实际 Alertmanager、Helm 或集群准入策略 |
| 06 | 原 SQL、绑定参数、删除顺序和事务边界不变 | [Repository 测试](../../platform-auth/src/test/java/com/coding/auth/repository/ClientAdminJdbcRepositoryTest.java)验证排序、删除范围及第一步失败时不删除注册记录。[Service 测试](../../platform-auth/src/test/java/com/coding/auth/service/ClientAdminServiceTest.java)覆盖停用、缺失及内置客户端 | 使用 H2，未在 MySQL 验证。逐条加载已由 [R10](#r10-客户端列表查询) 处理，删除原子性及授权清理已由 [R13](#r13-oauth-客户端删除事务) 处理 |
| 07 | 启动初始化例外，保留现状 | [JwkBootstrapTest](../../platform-auth/src/test/java/com/coding/auth/bootstrap/JwkBootstrapTest.java) 的 2 个用例通过 | 未在多副本部署环境联调 |
| 08 | 生产 4 处、测试 3 处补齐 `@Override` | 编译器复扫未发现缺失，源码对比仅新增注解和空行 | 不统计编译器或 Lombok 自动生成的方法 |
| 09 | 补齐 256 条 `@param`、164 条 `@return` 和 4 条 `@throws` | 167 个方法复扫通过，`git diff --check` 通过 | 统计不含注解类型的成员、接口默认方法或其他有方法体的实现 |
| 10 | 解析失败时保留脱敏堆栈，仍跳过损坏记录 | [JwkServiceTest](../../platform-common/src/test/java/com/coding/common/components/JwkServiceTest.java) 覆盖正常与损坏记录混合加载、原因链和被抑制异常脱敏、数据库异常传播 | 使用模拟记录与临时密钥，未连接真实密钥库 |

01–02 回归用例见 [API](../../platform-api/src/test/java/com/coding/platformapi/configs/GlobalExceptionHandlerTest.java#L58)、[AUTH](../../platform-auth/src/test/java/com/coding/auth/internal/InternalClientControllerAuditTest.java#L90) 和 [k8s-server](../../k8s-server/src/test/java/com/coding/k8sserver/configs/GlobalExceptionHandlerTest.java#L60)。通过 MockMvc 验证响应和业务依赖未被调用，未进行浏览器或部署环境联调。

03–05 对照基线核查 8 个 Controller 的 65 个接口，路由、方法签名、OpenAPI 和审计注解保持一致。复扫 platform-api 的 61 个 Controller 文件，未发现直接注入 K8s Client、执行面网关或 Mapper。AlertController 和 NamespaceRequestController 引用了 Mapper 中声明的响应类型，未注入 Mapper。
