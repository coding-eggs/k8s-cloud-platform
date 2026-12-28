# 后端复审逐项讨论清单

基线为 `c05dd292`，沿用[首次审查](backend-review.md)的检查口径，并按[项目规范](../../AGENTS.md)和[审查清单](../standards/review.md)补查分层、异常、契约标签及接口文档。首次报告和 CSV 保留原始数据。

**当前进度**　01–06、08–10 已整改，07 按启动初始化例外保留，11–14 继续暂缓表结构调整。[R01 专项清单](backend-review-r01.md)已处理 R01-01 至 R01-29，其中 [R01-05 与 R01-27 合并为中间件重构专项](backend-review-middleware.md)。[两项 GPU 场景测试](backend-review-r01.md#测试场景)保留原结构，[27 项独立风险](backend-review-r01.md#独立风险)已修复。R02–R10 待复核。编号固定，结论和复测结果记入对应讨论清单。优先级表示建议讨论顺序，与手册条款等级分开。不同项可能命中同一位置，不汇总为违规总数。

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
| 06 · P2 | ClientAdminService 原有 1 条客户端 ID 查询和 2 条删除语句 | [ClientAdminJdbcRepository](../../platform-auth/src/main/java/com/coding/auth/repository/ClientAdminJdbcRepository.java) 补充框架缺少的列表及删除操作。[ClientAdminService](../../platform-auth/src/main/java/com/coding/auth/service/ClientAdminService.java#L63) 继续用原始框架仓库加载含停用客户端的列表，并在删除前校验内置客户端保护规则 |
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
| R04 | 空 catch | 48 | 4 | 生产 43 处有块内注释。其余见下文，核对是否允许忽略异常 |
| R05 | 捕获 Throwable | 2 | 0 | [AuditAspect 第 75、88 行](../../platform-common/src/main/java/com/coding/common/audit/AuditAspect.java#L75)，核对审计失败与原业务异常传播 |
| R06 | 方法级事务未显式指定 rollbackFor | 39 | — | 涉及 20 个文件，按异常类型验证实际回滚行为，避免批量改变事务语义 |
| R07 | 显式 Thread.sleep | — | 8 | 核对是否依赖时序，验证慢环境稳定性 |
| R08 | 公开方法或构造器无独立 Javadoc | 298 | 37 | 分别含 230、3 个构造器，排除继承契约和简单访问器后复核 |
| R09 | 枚举成员无独立 Javadoc | 239 | — | 涉及 26 个文件，先检查中文消息、构造参数和行内说明 |
| R10 | 循环查询风险 | 1 | — | [ClientAdminService 第 64 行](../../platform-auth/src/main/java/com/coding/auth/service/ClientAdminService.java#L64)逐个调用 findById，需用多条数据统计实际查询次数 |

R04 未写块内说明的 5 处见 [PodExecWebSocketHandler 第 433、454 行](../../k8s-server/src/main/java/com/coding/k8sserver/components/PodExecWebSocketHandler.java#L433)、[PodExecRelayHandler 第 284 行](../../platform-api/src/main/java/com/coding/platformapi/components/PodExecRelayHandler.java#L284)、[NamespaceGpuRequests 第 58 行](../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceGpuRequests.java#L58)、[AuditTrail 第 34 行](../../platform-common/src/main/java/com/coding/common/audit/AuditTrail.java#L34)。

另有 100 处 WARN、3 处 ERROR 日志命中 `getMessage()` 使用模式，与 10 可能重叠。需排除预期降级和已有上层日志。AUTH 测试回调按此前决定保留。同名类型使用全限定名的情况按项目例外处理。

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
| 06 | 原 SQL、绑定参数、删除顺序和事务边界不变 | [Repository 测试](../../platform-auth/src/test/java/com/coding/auth/repository/ClientAdminJdbcRepositoryTest.java)验证排序、删除范围及第一步失败时不删除注册记录。[Service 测试](../../platform-auth/src/test/java/com/coding/auth/service/ClientAdminServiceTest.java)覆盖停用、缺失及内置客户端 | 使用 H2，未在 MySQL 验证。逐条加载和删除原子性留待单独评估 |
| 07 | 启动初始化例外，保留现状 | [JwkBootstrapTest](../../platform-auth/src/test/java/com/coding/auth/bootstrap/JwkBootstrapTest.java) 的 2 个用例通过 | 未在多副本部署环境联调 |
| 08 | 生产 4 处、测试 3 处补齐 `@Override` | 编译器复扫未发现缺失，源码对比仅新增注解和空行 | 不统计编译器或 Lombok 自动生成的方法 |
| 09 | 补齐 256 条 `@param`、164 条 `@return` 和 4 条 `@throws` | 167 个方法复扫通过，`git diff --check` 通过 | 统计不含注解类型的成员、接口默认方法或其他有方法体的实现 |
| 10 | 解析失败时保留脱敏堆栈，仍跳过损坏记录 | [JwkServiceTest](../../platform-common/src/test/java/com/coding/common/components/JwkServiceTest.java) 覆盖正常与损坏记录混合加载、原因链和被抑制异常脱敏、数据库异常传播 | 使用模拟记录与临时密钥，未连接真实密钥库 |

01–02 回归用例见 [API](../../platform-api/src/test/java/com/coding/platformapi/configs/GlobalExceptionHandlerTest.java#L31)、[AUTH](../../platform-auth/src/test/java/com/coding/auth/internal/InternalClientControllerAuditTest.java#L90) 和 [k8s-server](../../k8s-server/src/test/java/com/coding/k8sserver/configs/GlobalExceptionHandlerTest.java#L44)。通过 MockMvc 验证响应和业务依赖未被调用，未进行浏览器或部署环境联调。

03–05 对照基线核查 8 个 Controller 的 65 个接口，路由、方法签名、OpenAPI 和审计注解保持一致。复扫 platform-api 的 61 个 Controller 文件，未发现直接注入 K8s Client、执行面网关或 Mapper。AlertController 和 NamespaceRequestController 引用了 Mapper 中声明的响应类型，未注入 Mapper。
