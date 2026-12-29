# 后端复审逐项讨论清单

基线为 `c05dd292`，沿用[首次审查](backend-review.md)的检查口径，并按[项目规范](../../AGENTS.md)和[审查清单](../standards/review.md)补查分层、异常、契约标签及接口文档。首次报告和 CSV 保留原始数据。

**当前进度**　01–06、08–10 已整改，07 按启动初始化例外保留，11–14 继续暂缓表结构调整。[R01 专项清单](backend-review-r01.md)已处理 R01-01 至 R01-29，其中 [R01-05 与 R01-27 合并为中间件重构专项](backend-review-middleware.md)。[两项 GPU 场景测试](backend-review-r01.md#测试场景)保留原结构，[27 项独立风险](backend-review-r01.md#独立风险)已修复。R02、R03 保留现状，[R04 空 catch](#r04-空-catch-复核)、[R05 审计异常](#r05-审计异常)和 [R06 流水线清理事务](#r06-流水线清理事务)已复核并整改，R07–R09 保留基线统计，[R10 客户端列表查询](#r10-客户端列表查询)已整改。编号固定，结论和复测结果记入对应讨论清单。优先级表示建议讨论顺序，与手册条款等级分开。不同项可能命中同一位置，不汇总为违规总数。

## 01–02 请求异常与响应安全

依据为 [Java 编码](../standards/java.md)、[安全边界](../standards/security.md)和[接口契约](../standards/api.md)。

### 01　异常原因强制转换（P1，2 处）

基线中 AUTH 第 92 行和 k8s-server 第 124 行直接将请求体读取异常的原因转为 `InvalidFormatException`。修复前用截断的 JSON 复现了类型转换异常，用空请求体复现了空指针异常。两个场景最终都由框架返回 HTTP 400。

**处理决定**　[AUTH](../../platform-auth/src/main/java/com/coding/auth/config/GlobalExceptionHandler.java#L78) 和 [k8s-server](../../k8s-server/src/main/java/com/coding/k8sserver/configs/GlobalExceptionHandler.java#L122) 用 `instanceof` 判断直接原因，仅用于保留 HTTP 状态。遇到 `InvalidFormatException` 返回 200，其余读取失败返回 400。[API](../../platform-api/src/main/java/com/coding/platformapi/configs/GlobalExceptionHandler.java#L70) 沿用 HTTP 200。

### 02　响应拼入原始输入值（P1，3 处）

基线中 API 第 75 行、AUTH 第 97 行和 k8s-server 第 128 行将字段路径、原始值和 Java 目标类型拼入提示。已用模拟值复现回显行为。

**处理决定**　三处全局处理器共用[错误码 1003 的固定提示](../../platform-common/src/main/java/com/coding/common/exception/EnumResponseType.java#L20)“请求体格式不正确，请检查后重试”，`data` 为空。处理器日志只记录原因类型，避免记录含原始输入的异常消息和堆栈。Secret、告警 Webhook 的专用响应及其他参数校验提示保持原样。

## 03–05 API 分层

依据为[接口与分层](../standards/api.md)。基线中 03 和 04 都涉及 ResourceLookupController，03–05 去重后共 8 个 Controller。

| 编号 | 基线问题 | 整改结果 |
|---|---|---|
| 03 · P1 | 4 个 Controller 直接依赖 Client，ResourceLookupController 直接调用网关并硬编码执行面路径 | [GPU 配额](../../platform-api/src/main/java/com/coding/platformapi/services/GpuQuotaService.java)、[GPU 验收](../../platform-api/src/main/java/com/coding/platformapi/services/GpuValidationService.java)、[节点扩容](../../platform-api/src/main/java/com/coding/platformapi/services/WorkerExpansionService.java)、[工作负载 GPU](../../platform-api/src/main/java/com/coding/platformapi/services/WorkloadGpuService.java) 分别通过独立 Service 调用原 Client。资源检索的路径和请求封装移到 [K8sResourceLookupClient](../../platform-api/src/main/java/com/coding/platformapi/k8s/K8sResourceLookupClient.java) |
| 04 · P1 | ResourceLookupController 与 MeshController 共注入 3 个 Mapper | [ResourceLookupService](../../platform-api/src/main/java/com/coding/platformapi/services/ResourceLookupService.java) 按有效租户检索应用和已分配命名空间，保留 12 个命名空间、3 秒扫描预算和 20 条结果上限。[MeshService](../../platform-api/src/main/java/com/coding/platformapi/services/MeshService.java#L132) 在查询集群能力前校验访问范围并负责组装追踪请求，拓扑默认时间窗由 [MetricsService](../../platform-api/src/main/java/com/coding/platformapi/metrics/MetricsService.java#L435) 处理 |
| 05 · P1 | AlertWebhookController 编排告警处理，ClusterController 处理组件操作、管理员判断及审计目标 | [AlertWebhookService](../../platform-api/src/main/java/com/coding/platformapi/services/AlertWebhookService.java) 校验共享密钥、解析、落库、分发并决定是否重试，入口按结果映射 HTTP 状态。[ClusterOperationService](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterOperationService.java) 负责镜像源信息、操作人、组件查询、管理员校验和准入审计目标，入口保留审计注解 |

## 06–07 Java 内嵌 SQL

按 [JDBC 适用范围](../standards/database.md#jdbc-适用范围)复核，以下 5 条 SQL 均保留 JDBC。06 调整职责归属，07 保留原实现。

| 编号 | 基线情况 | 处理决定 |
|---|---|---|
| 06 · P2 | ClientAdminService 原有 1 条客户端 ID 查询和 2 条删除语句 | [ClientAdminJdbcRepository](../../platform-auth/src/main/java/com/coding/auth/repository/ClientAdminJdbcRepository.java) 补充框架缺少的列表及删除操作。[ClientAdminService.delete](../../platform-auth/src/main/java/com/coding/auth/service/ClientAdminService.java#L126) 在删除前校验内置客户端保护规则，列表的后续优化见 [R10](#r10-客户端列表查询) |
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

另有 100 处 WARN、3 处 ERROR 日志命中 `getMessage()` 使用模式，与 10 可能重叠。需排除预期降级和已有上层日志。AUTH 测试回调按此前决定保留。同名类型使用全限定名的情况按项目例外处理。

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

[ClientAdminJdbcRepository.listAll](../../platform-auth/src/main/java/com/coding/auth/repository/ClientAdminJdbcRepository.java#L28) 显式查询注册表的 13 个字段，沿用 `client_id_issued_at` 升序，由 Spring 的 `JsonMapperRegisteredClientRowMapper` 还原注册对象。[ClientAdminService.list](../../platform-auth/src/main/java/com/coding/auth/service/ClientAdminService.java#L69) 与单条详情共用视图转换，仍展示停用的客户端。密钥相关信息只返回存在标志和版本标识。认证端的停用过滤、单条查询、保存和删除逻辑均保持原样。

[查询回归](../../platform-auth/src/test/java/com/coding/auth/repository/ClientAdminJdbcRepositoryTest.java)使用 Spring 注册表结构和独立 H2 内存库，数据写入后再统计列表调用的 SQL 次数。0、1、10、100 条记录在整改前分别执行 1、2、11、101 次查询，整改后均为 1 次。另核对签发顺序、停用及内置标记、密钥脱敏、损坏配置的异常传播和删除结果。

**复测结果**　新增 6 例，客户端专项 47 例通过。在根目录执行 `mvn -o -fae test`，7 个后端模块共 5,346 例通过，其中 AUTH 101 例，失败、错误、跳过均为 0。查询次数在 H2 内存库验证，未测量真实 MySQL 延迟。

## 复审后待办

- [ ] **组件卸载功能**。本轮后端 Review 完成后另开会话处理。当前保留 [Longhorn 的卸载流程](longhorn.md#卸载)，其他组件的卸载入口保持关闭。
  - 新会话先逐组件核对卸载条件，列出可开放、有条件开放和暂不开放的组件。评估由 [ComponentRecipe](../../platform-api/src/main/java/com/coding/platformapi/components/ComponentRecipe.java) 声明支持的操作，具体名单和实现方案待讨论。
  - 设计时核对平台管理员权限、安装归属、反向组件依赖和业务资源占用。无法确认安全条件时拒绝卸载。区分组件移除与业务数据删除，明确二次确认、审计、失败恢复及卸载后重装的行为。
  - 验证权限不足、外部安装、依赖未清、探测失败、卸载失败和成功重装等场景，回归现有 Longhorn 保护逻辑。

- [ ] **全量复审其余代码，补齐复杂调用与嵌套调用的注释**。参照 [ComponentInstallService](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java) 的调用处注释，逐模块复审项目其余自维护源码，覆盖七个后端模块、前端、脚本及测试。短方法、两层以内的调用和 R01 清单以外的代码均纳入复审。
  - 按[复杂调用与嵌套调用](../standards/java.md#复杂调用与嵌套调用)逐处核对。使用对应语言的注释语法，在每个业务步骤的调用语句正上方说明用途、关键条件和内外层依赖。已有说明与实现不符时校正，无法确认的内容单列待核实。
  - 按模块记录已复审范围、补注释的位置和待核实项。对照修改前后的源码，确认仅注释发生变化，按[测试与验证](../standards/testing.md)核对结果。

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
| 06 | 原 SQL、绑定参数、删除顺序和事务边界不变 | [Repository 测试](../../platform-auth/src/test/java/com/coding/auth/repository/ClientAdminJdbcRepositoryTest.java)验证排序、删除范围及第一步失败时不删除注册记录。[Service 测试](../../platform-auth/src/test/java/com/coding/auth/service/ClientAdminServiceTest.java)覆盖停用、缺失及内置客户端 | 使用 H2，未在 MySQL 验证。逐条加载已由 [R10](#r10-客户端列表查询) 处理，删除原子性留待单独评估 |
| 07 | 启动初始化例外，保留现状 | [JwkBootstrapTest](../../platform-auth/src/test/java/com/coding/auth/bootstrap/JwkBootstrapTest.java) 的 2 个用例通过 | 未在多副本部署环境联调 |
| 08 | 生产 4 处、测试 3 处补齐 `@Override` | 编译器复扫未发现缺失，源码对比仅新增注解和空行 | 不统计编译器或 Lombok 自动生成的方法 |
| 09 | 补齐 256 条 `@param`、164 条 `@return` 和 4 条 `@throws` | 167 个方法复扫通过，`git diff --check` 通过 | 统计不含注解类型的成员、接口默认方法或其他有方法体的实现 |
| 10 | 解析失败时保留脱敏堆栈，仍跳过损坏记录 | [JwkServiceTest](../../platform-common/src/test/java/com/coding/common/components/JwkServiceTest.java) 覆盖正常与损坏记录混合加载、原因链和被抑制异常脱敏、数据库异常传播 | 使用模拟记录与临时密钥，未连接真实密钥库 |

01–02 回归用例见 [API](../../platform-api/src/test/java/com/coding/platformapi/configs/GlobalExceptionHandlerTest.java#L31)、[AUTH](../../platform-auth/src/test/java/com/coding/auth/internal/InternalClientControllerAuditTest.java#L90) 和 [k8s-server](../../k8s-server/src/test/java/com/coding/k8sserver/configs/GlobalExceptionHandlerTest.java#L44)。通过 MockMvc 验证响应和业务依赖未被调用，未进行浏览器或部署环境联调。

03–05 对照基线核查 8 个 Controller 的 65 个接口，路由、方法签名、OpenAPI 和审计注解保持一致。复扫 platform-api 的 61 个 Controller 文件，未发现直接注入 K8s Client、执行面网关或 Mapper。AlertController 和 NamespaceRequestController 引用了 Mapper 中声明的响应类型，未注入 Mapper。
