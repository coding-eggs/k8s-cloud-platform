# 后端代码审查基线

> **整改复测**　按下列规则复扫，原 2,621 处强制项中，2,518 处非表结构项已清零。剩余 103 处涉及表结构，按要求暂缓。项目建表和迁移脚本未改动，仅在 H2 测试建表语句中补齐已有字段。7 个模块执行 `mvn -o -fae test`，4,171 个测试全部通过。
>
> 下文和 CSV 保留整改前的统计与行号。当时移除了两处重复堆栈打印。普通 `BindException` 的字段提示已在后续 [R14 参数绑定错误提示](backend-review-c05dd292.md#r14-参数绑定错误提示)中复核并修复。

## 整改前快照

审查基于工作区快照（HEAD 为 `cdd27929`，含当时未提交的注释、导入整理等改动）。规则参照阿里巴巴 [《Java 开发手册》黄山版](https://github.com/alibaba/p3c/blob/master/Java%E5%BC%80%E5%8F%91%E6%89%8B%E5%86%8C%28%E9%BB%84%E5%B1%B1%E7%89%88%29.pdf)及[项目约定](../../README.md#710-java-开发与代码审查)。可按章节查阅[手册副本](https://file.cnxiaobai.com/Linux/Java/Java%E5%BC%80%E5%8F%91%E6%89%8B%E5%86%8C%28%E9%BB%84%E5%B1%B1%E7%89%88%29.pdf)。

**优先看两处参数校验异常处理，再看 9 个 Mapper 的 22 处全列查询。** 数量最多的是省略大括号，适合独立整理。数据库既有主键和时间字段涉及兼容性，应单独决策。

[下载逐项明细 CSV](backend-review.csv)。按“分类”筛选，再按“模块”和“规则”分组。4,812 行明细包含例外和观察项，不能当作缺陷数。行号基于本次快照，控制体的行号指向未加大括号的语句。

## 统计口径

- 7 个后端模块，1,396 个主源码文件、482 个测试文件、46 个 Mapper XML、安装脚本中的 51 张表。另读取根及模块共 8 个 POM。前端、构建产物和历史增量脚本不计入。建表检查只反映 [install.sql](../../platform-data/src/main/resources/db/install.sql)，未连接线上数据库。
- 用 JDK 21 的 javac 解析 Java 语法树并检查 Javadoc，结合 XML 解析、SQL 文本匹配和人工抽查。未运行官方 P3C 插件。该统计覆盖指定规则，未逐条验证整本手册，也未执行运行时安全、性能、并发或事务故障测试。
- **强制项偏差**计主代码及数据库 2,527 次，涉及 325 个文件。测试另有 94 次，涉及 47 个文件。按规则命中计数，同一张表、文件或方法可以命中多项。数据库字段和索引差异也按手册字面计入，未据此判定功能错误。
- **推荐项初筛**主代码 24 次、测试 2 次。**待复核**主代码 1,106 次、测试 718 次。其余为项目风格观察 329 次、工具和线程工厂例外 11 次、联调占位 1 次。上述分类互斥，风险等级另按业务影响判断。

## 强制项对照

| 规则 | 手册章节与统计单位 | 主代码及数据库 | 测试 |
|---|---|---:|---:|
| BRACE | 控制语句。每个无大括号的分支或循环体计一次，排除 else if 的外层 else | 2,085 | 82 |
| DOC | 注释规约。无方法体的接口或抽象方法缺少可关联的 Javadoc | 314 | 1 |
| PRINT | 日志规约。请求处理路径直接打印堆栈 | 2 | 0 |
| POOL | 并发处理。通过 Executors 创建固定或单线程池 | 1 | 11 |
| SQL | ORM 映射。投影使用星号或表别名加星号，排除 COUNT(*) | 22 | 0 |
| FK | SQL 语句。物理外键 | 1 | 0 |
| COL | 建表规约。未同时采用 id、create_time、update_time 这三个列名的表 | 51 | 0 |
| ID | 建表规约。存在 id 列但类型不符合 BIGINT UNSIGNED 的表 | 44 | 0 |
| INDEX | 建表规约。具名唯一或普通索引缺少 uk_ 或 idx_ 前缀 | 7 | 0 |

## 优先复核的业务影响

1. **校验错误可能缺少字段提示。** [AUTH 异常处理（原第 137 行）](../../platform-auth/src/main/java/com/coding/auth/config/GlobalExceptionHandler.java#L108) 和 [k8s-server 异常处理（原第 168 行）](../../k8s-server/src/main/java/com/coding/k8sserver/configs/GlobalExceptionHandler.java#L120) 均已调用日志框架，又在普通 BindException 分支打印堆栈，未赋值给 bindingResult。该分支跳过后续字段错误拼接。建议分别构造表单绑定错误和 JSON 参数校验错误，核对 400 响应中的字段名、错误信息及日志次数。此处与 PRINT 是相同的两个位置。
2. **联调回调会输出请求参数。** [CallbackController](../../platform-auth/src/main/java/com/coding/auth/controller/CallbackController.java#L20) 将 code 写到标准输出并拼入返回文本。按既有联调用途保留，单独列示。未证明发生真实授权码泄漏或浏览器重定向。联调只使用虚构值，生产部署需核实该入口的可达性。
3. **查询字段随表结构变化。** [PlatformUserMapper](../../platform-data/src/main/resources/mapper/auth/PlatformUserMapper.xml#L42) 的列表查询取全部列。先核对调用方需要哪些字段，避免列表加载不必要的认证数据。不能由查询本身推定接口已返回敏感字段。NamespaceRequestMapper 和 SnapshotAutomationMapper 分别占 6 和 5 处。修改时验证结果映射、联表别名和 FOR UPDATE 的锁定行为。
4. **固定线程池的排队策略。** [LonghornPreflight（原第 86 行）](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornPreflight.java#L111) 每次预检最多 10 个工作线程，按节点提交任务，并通过 try-with-resources 关闭。需结合节点上限和并发预检数评估排队压力。测试中的 11 处同类调用单独评估，不能由使用工厂方法推断已经出现资源耗尽。
5. **数据库兼容性。** [节点注册表](../../platform-data/src/main/resources/db/install.sql#L860) 有一条指向扩容任务的外键。若调整，应先验证父记录删除和并发注册时的完整性。51 张表均有主键，其中 7 张没有名为 id 的列，另外 44 张中 29 张用 varchar、15 张用有符号 bigint。时间字段按精确列名比对，created_at 等不计为 create_time。应先确认现有键值、框架表和迁移兼容性，避免批量改名或改类型。

## 模块分布

下表仅统计主 Java 源码。列中分别统计控制体、方法、异常块和物理行，不按行求和。

| 模块 | 主源码 | 测试文件 | 缺大括号 | 缺方法文档 | 长方法候选 | 空 catch | 超长行 | 事务复核 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| platform-api | 485 | 208 | 748 | 5 | 16 | 20 | 450 | 32 |
| platform-auth | 42 | 13 | 33 | 0 | 1 | 0 | 40 | 0 |
| platform-common | 398 | 27 | 127 | 9 | 0 | 2 | 54 | 1 |
| platform-data | 101 | 5 | 3 | 283 | 0 | 0 | 5 | 0 |
| platform-gateway | 15 | 14 | 0 | 0 | 0 | 0 | 9 | 0 |
| k8s-core | 142 | 72 | 520 | 13 | 2 | 6 | 187 | 0 |
| k8s-server | 213 | 143 | 654 | 4 | 5 | 20 | 269 | 6 |

接口文档中，platform-data 占 283 处，示例见 [AlertDeliveryMapper](../../platform-data/src/main/java/com/coding/data/mapper/alert/AlertDeliveryMapper.java#L16)。这里检查 Java 方法契约，OpenAPI 的 @Operation 和普通行注释不计入 Javadoc。控制体主要集中在 NamespaceRequestService（88 处）、WorkloadConverter（73 处）和 WorkloadValidator（56 处）。

## 推荐项、候选和例外

- **LONG** 按方法声明起点至闭括号计算，保留空行，剔除纯注释行，含方法注解。以超过 80 行初筛，注解和文本块会影响边界。主源码中最长的几项为 [ComponentInstallService.apply（原第 177 行）](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L118) 234 行、[同类 run（原第 2240 行）](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L537) 199 行、[ComponentInstallController.apply（原第 159 行）](../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/ComponentInstallController.java#L119) 189 行和 [AppReleaseService.plan（原第 917 行）](../../platform-api/src/main/java/com/coding/platformapi/services/AppReleaseService.java#L1066) 166 行。拆分前先覆盖失败重试、状态变更和资源清理。
- **WIDTH** 主源码 1,014 行、测试 706 行超过 120 个字符。按物理行计，包含 URL、注释、导入、文本块和测试数据，先筛选可读性问题。**STAR** 主源码 141 条、测试 188 条通配导入，包含静态导入，仅作观察，不计入手册违规。
- **CATCH / THROWABLE** 主源码有 48 个没有可执行语句的 catch，其中 43 个匹配范围内包含注释，另有 2 处捕获 Throwable。测试有 4 个空 catch。需结合上下文区分异常转换、清理和静默丢失。例如 NamespaceGpuRequests.cards 在捕获运算异常后统一抛出参数错误，AuditAspect.around 会重新抛出原异常。
- **TX** 39 个方法级事务注解未显式指定 rollbackFor。手册要求考虑回滚方案，不能仅凭未写属性认定事务失效。复核时跟踪受检异常、代理调用、事务外的远程副作用与补偿。未统计类级声明或编程式事务。
- **VIRTUAL / NEW** 3 处按任务创建虚拟线程的执行器单独评估外部连接和并发上限。另有 2 处 new Thread 位于显式线程池的线程工厂，排除出手工启动线程问题。
- **SLEEP / PRINT** 测试中 8 处显式等待需区分模拟延迟和依赖时序的断言。FakeHelm 的 5 处输出用于模拟命令行。主源码 4 处输出位于独立 main 入口，未当作服务请求日志。

## 范围限制和后续验证

本次未发现 Mapper XML 中的直接美元符号花括号插值、主源码中的常见注解 SQL 写法，或 API、AUTH、网关直接导入 Fabric8 和 k8s-core 包。仅检查上述具体模式。未穷举动态 SQL 展开、间接依赖、全链路越权、实际索引执行计划或测试断言质量。报告不代表通过全部规范。

整改时建议按业务影响拆分提交。先用回归测试确认行为，再处理 SQL 和线程池，格式调整单独提交。既有数据库约定先作兼容性决策。报告生成时未改动业务代码，也未重新执行 Maven 测试。
