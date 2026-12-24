# 测试与验证

## 手册单元测试要求摘要

- 测试可自动执行、彼此独立、可重复，不依赖测试顺序或人工观察输出。使用断言验证结果和必要的副作用。
- 测试置于 `src/test/java`。隔离外部依赖，清理本次创建的资源，避免共享可变状态和真实业务数据。

## 项目验证选择

在仓库根目录使用 JDK 21 和 Maven。按变更选择最小有效范围，多个领域取并集。

| 变更 | 验证方式 |
|---|---|
| 仅文档或注释 | 核对差异、链接、示例和事实依据，确认未改变可执行逻辑 |
| 单模块 Java | 例如 `mvn -pl platform-api -am test`，替换为实际模块 |
| Mapper 和 SQL | `mvn -pl platform-data -am test`，确认 `MapperXmlBindingTest` 执行，并运行调用模块的相关查询测试 |
| 权限和路由 | 核对 `PermissionCrossCheckTest`、`InternalEndpointCrossCheckRunnerTest`、`GatewayAuthorizationManagerTest`、`BoundaryAuthorizationManagerTest` 中涉及的模块 |
| 网关文档 | `mvn -pl platform-gateway -am -Dtest=GatewayDocsIT "-Dsurefire.failIfNoSpecifiedTests=false" test`，核对该类实际执行数量 |
| 跨模块批量重构 | `mvn test`，需要汇总独立模块失败时用 `mvn -fae test` |

- `-am` 包含上游依赖，不自动覆盖下游调用方。按类筛选时允许无匹配的上游模块通过，目标类零执行不能算验证通过。
- 重构先固定旧行为。覆盖正常、空值、边界、失败、权限拒绝和重试。并发测试优先用同步信号与超时，区分模拟延迟和依赖时序的断言。
- SQL 测试核对动态分支、参数、实际结果、排序和数据隔离。H2 与 MySQL 的语法、类型和锁行为有差异，说明未验证部分。
- 不删除断言、跳过失败用例或放宽权限来换取通过。测试夹具与现有契约不符时，单独说明修正依据。
- 运行 `git diff --check`，检查新增文件及暂存差异。报告命令、实际执行范围、失败、错误和跳过数量。构建成功不代表未执行的集成测试通过。
