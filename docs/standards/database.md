# 数据访问与事务

## 手册强制项摘要

- 查询显式列出所需字段，禁止 `SELECT *` 和 `t.*`。统计行数使用 `COUNT(*)`，注意 `COUNT(列)` 忽略空值。
- MyBatis 值参数用 `#{...}` 绑定，禁止将请求值直接拼入 SQL。不要直接将不受控的列名或排序方向放入 `${...}`。
- 禁止用物理外键、级联更新或存储过程承载业务逻辑。表名、字段名用小写字母、数字和下划线，避免保留字。
- 新表按手册核对 `id`、`create_time`、`update_time`，主键 `id` 使用 `BIGINT UNSIGNED`。唯一索引用 `uk_`，普通索引用 `idx_`。精确小数用 `DECIMAL`。
- 事务必须考虑回滚方案。更新、删除前核对条件和影响范围，避免空条件扩大写入范围。

## 项目约定

- 平台可变业务表沿用 `created_at`、`updated_at`。新增列时区分历史记录和新写入，无法确认的历史时间保留 NULL。租户命名空间沿用 `create_time`，保留告警可见性边界和分配顺序。
- 框架表、只追加的日志、关联表和已有业务时间的生命周期记录按各自契约维护。现有字符串 ID、自增 ID、业务主键和联合主键保留原有类型及语义，不批量转换。结构变更的核对和回退见[数据库升级记录](../development/backend-review-c05dd292.md#数据库结构与升级)。

- 平台业务 SQL 统一放在 [Mapper XML](../../platform-data/src/main/resources/mapper)，Java 接口只声明契约和必要的 `@Param`。不用 `@Select`、`@Insert`、`@Update`、`@Delete` 或 Provider 绕过该约定。允许直接使用 JDBC 的场景见下文。
- XML 的 `namespace` 用接口全限定名，语句 `id` 对应方法名。核对参数别名、`resultMap`、列别名、类型转换、生成主键和影响行数。
- 动态标识符通过有限枚举或 `<choose>` 选择固定 SQL。分别验证空列表、空值、零值、动态条件和批量参数。
- 替换星号时对照安装脚本与映射，保留列顺序、别名和联表来源。保留租户、状态、软删除、排序、分页以及锁语义。
- 既有表结构偏差单列报告。仅在任务明确涉及结构时安排兼容迁移，先核对旧数据、Java 类型、升级路径及回退方案。
- 表结构、内置角色或接口权限发生变化时，同步更新 [install.sql](../../platform-data/src/main/resources/db/install.sql) 与 [migration](../../platform-data/src/main/resources/db/migration)。区分权限数据变更和结构变更，不重写已执行的历史记录。

## JDBC 适用范围

- Spring Security、Spring Authorization Server 等框架提供 JDBC 持久化实现时，优先复用框架仓库及对象映射。直接补充框架缺少的操作时可沿用 `JdbcTemplate`，将扩展 SQL 封装在独立 Repository，并说明框架缺少的能力。Service 负责业务校验和编排。例如 [ClientAdminJdbcRepository](../../platform-auth/src/main/java/com/coding/auth/repository/ClientAdminJdbcRepository.java) 补充客户端列表和删除操作，列表通过一次查询获取完整注册信息，复用框架的行映射器。单条查询和保存仍使用框架仓库。
- 启动初始化和数据库连接级锁可在专用组件内使用 JDBC，注明初始化时机、并发幂等条件或同一连接的使用要求。例如 [JwkBootstrap](../../platform-auth/src/main/java/com/coding/auth/bootstrap/JwkBootstrap.java) 只在空表时初始化，单条语句写入一对密钥，主键冲突时保留已写入的密钥。
- 上述例外按具体用途判断，不扩大到同模块的其他业务查询。JDBC 同样要求显式列出查询字段、绑定参数、保留租户及权限条件。重构时核对数据源、操作顺序、异常传播和事务边界，测试覆盖实际 SQL 和失败路径。

## 推荐与复核

- 按实际过滤、连接和排序条件检查索引、执行计划、分页稳定性、循环查询与批量大小。未经验证不宣称索引已生效。
- 跟踪事务代理入口、自调用、受检异常、异常捕获和提交点。缺少 `rollbackFor` 不能直接判为缺陷。
- 外部调用、事件、异步任务、缓存与数据库的失败边界分别核对。检查重试幂等、租约、行锁后状态复核及补偿，避免旧任务覆盖新结果。
- 执行[绑定与查询测试](testing.md)，断言过滤条件和参数映射。仅在 SELECT 列表中发现租户列不能证明存在租户过滤。
