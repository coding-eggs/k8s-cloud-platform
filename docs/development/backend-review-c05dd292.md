# 后端复审逐项讨论清单

基线为 `c05dd292`，沿用[首次审查](backend-review.md)的检查口径，并按[项目规范](../../AGENTS.md)和[审查清单](../standards/review.md)补查分层、异常、契约标签及接口文档。首次报告和 CSV 保留原始数据。

**当前进度**　01–06、08–10 已整改，07 按启动初始化例外保留，11–14 继续暂缓表结构调整。[R01 专项清单](backend-review-r01.md)已处理 R01-01 至 R01-29，其中 [R01-05 与 R01-27 合并为中间件重构专项](backend-review-middleware.md)。[两项 GPU 场景测试](backend-review-r01.md#测试场景)保留原结构，[27 项独立风险](backend-review-r01.md#独立风险)已修复。R02、R03 保留现状，[R04 空 catch](#r04-空-catch-复核)、[R05 审计异常](#r05-审计异常)和 [R06 流水线清理事务](#r06-流水线清理事务)已复核并整改，R07–R09 保留基线统计，[R10 客户端列表查询](#r10-客户端列表查询)已整改。[R11 至 R17](#r11-至-r17-生产代码复审) 已登记，[R11 业务异常消息](backend-review-r11.md)、[R12 异常日志脱敏](backend-review-r12.md)、[R13 客户端删除事务](#r13-oauth-客户端删除事务)、[R14 参数绑定错误提示](#r14-参数绑定错误提示)和 [R15 虚拟线程并发限制](#r15-虚拟线程并发限制)已整改，[R16 后端生产注释](#r16-复杂调用与嵌套调用注释)已复核并补充，R16-F01 至 R16-F04 已单独修复，[R17 集群组件卸载](backend-review-r17.md)已完成 R17-01 至 R17-06，其中 [R17-06](backend-review-r17.md#r17-06-其他组件逐项评估) 分五项接入条件卸载。编号固定，结论和复测结果记入对应讨论清单。优先级表示建议讨论顺序，与手册条款等级分开。不同项可能命中同一位置，不汇总为违规总数。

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
| 04 · P1 | ResourceLookupController 与 MeshController 共注入 3 个 Mapper | [ResourceLookupService](../../platform-api/src/main/java/com/coding/platformapi/services/ResourceLookupService.java) 按有效租户检索应用和已分配命名空间，保留 12 个命名空间、3 秒扫描预算和 20 条结果上限。[MeshService](../../platform-api/src/main/java/com/coding/platformapi/services/MeshService.java#L132) 在查询集群能力前校验访问范围并负责组装追踪请求，拓扑默认时间窗由 [MetricsService](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java#L531) 处理 |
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

## 11–14 历史表结构偏差（暂缓）

按[数据访问规范](../standards/database.md)对照 [install.sql](../../platform-data/src/main/resources/db/install.sql) 的 51 张表。以下数字有重叠，未连接实际数据库。后续如单独立项，先核对旧数据、Java 映射、迁移与回退路径。

| 编号 | 统计及证据 | 后续核对重点 |
|---|---|---|
| 11 · FK | [第 860 行](../../platform-data/src/main/resources/db/install.sql#L860)有 1 个物理外键，注册表通过 job_id 引用扩容表。[迁移脚本第 29 行](../../platform-data/src/main/resources/db/migration/V2026_12_09_4__worker_expansion.sql#L29)为同一约束 | 父子记录删除顺序及孤立数据 |
| 12 · INDEX | [第 165 行](../../platform-data/src/main/resources/db/install.sql#L165)及第 544、545、765、801、841、859 行共 7 个索引名称不符合 uk_ 或 idx_ 约定 | 名称引用、唯一性及索引列顺序 |
| 13 · COL | 51 张表均未同时使用 id、create_time、update_time 三个名称。[第 28–29 行](../../platform-data/src/main/resources/db/install.sql#L28)示例使用 created_at、updated_at | 字段命名差异与实际字段缺失需分别确认 |
| 14 · ID | 7 张表没有名为 id 的列，另 44 张表的 id 类型不符合 BIGINT UNSIGNED 要求。缺主键的表为 0 | 业务主键语义、数值范围和外部引用 |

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
| k8s-core | 145 | 351 | 163 | 45 | 258 | 27 | [集群凭据](../../k8s-core/src/main/java/com/coding/k8score/factory/KubernetesClientFactory.java#L246)、资源转换与合并、工作负载历史、快照清理 |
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
