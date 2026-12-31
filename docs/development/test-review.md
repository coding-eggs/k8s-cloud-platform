# 后端测试精简审查

基线为 `1562d72f`。本次只读源码和已有运行日志，未执行测试或改动代码。建议保留全部 482 个文件，优先补强 3 个方法，再合并重复的测试结构。暂无足够证据直接删除测试。

[文件清单（482 行）](test-review-files.csv) · [方法清单（4,080 行）](test-review-methods.csv)

## 分类结果

每个文件只计一次。E 表示包含集成场景，D 表示有方法值得改写，C 表示有优先参数化候选，A 表示本轮建议原样保留，B 仅收录已确认可删的重复。E 优先于 D 和 C，局部建议另列。A 含 375 个测试文件和 8 个辅助文件。未列入 B 不代表证明了所有场景均独一无二。

| 模块 | 文件 | A 保留 | B 可删 | C 参数化 | D 改写 | E 集成 | 测试方法 | 历史执行例数 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| k8s-core | 72 | 65 | 0 | 5 | 0 | 2 | 504 | 523 |
| k8s-server | 143 | 101 | 0 | 5 | 0 | 37 | 963 | 992 |
| platform-api | 208 | 170 | 0 | 8 | 3 | 27 | 2343 | 2388 |
| platform-auth | 13 | 9 | 0 | 0 | 0 | 4 | 62 | 62 |
| platform-common | 27 | 26 | 0 | 1 | 0 | 0 | 139 | 139 |
| platform-data | 5 | 5 | 0 | 0 | 0 | 0 | 8 | 8 |
| platform-gateway | 14 | 7 | 0 | 0 | 0 | 7 | 61 | 59 |
| 合计 | 482 | 383 | 0 | 19 | 3 | 77 | 4080 | 4171 |

## 先确认默认测试范围

- [HarborRegistryConcurrencyIT](../../platform-api/src/test/java/com/coding/platformapi/services/HarborRegistryConcurrencyIT.java#L78) 会启动独立 Redis。API 模块默认测试日志里没有该类。4 个方法中有 1 个双行参数化方法，共 5 个场景。建议在具备 Redis 的任务中显式运行并核对类名、例数和结果，不要据此判断 CI 从未执行。
- [GatewayLongConnectionIT](../../platform-gateway/src/test/java/com/coding/gateway/route/GatewayLongConnectionIT.java#L163) 的空闲连接和连接池复用场景标记了 slow。[网关 POM](../../platform-gateway/pom.xml#L97) 默认排除它们，历史记录为 5 个方法执行 3 个。建议定期在网关模块带 `-DexcludeSlow=` 验证。
- E 类的识别依据有 K8s 本地 HTTP 夹具 24 个文件、H2 数据库 23 个、本地 HTTP 服务 17 个、Spring 上下文 13 个、Helm 或其替身子进程 7 个、Redis 子进程 1 个。依赖有重叠。单独使用 Mockito、独立 MockMvc 或内存请求桩不自动归入 E。
- E 类在历史日志中累计约 83.6 秒，占全部测试类报告耗时之和的 63%。这不是可节省的构建时间。优先考虑将 Helm、Redis 和长连接测试分组，保留快速的权限、数据库和路由验证。混合文件按方法拆分依赖，避免整类关闭。

## D 类只改写这三个方法

- [AlertDeliveryRecoveryTest L36](../../platform-api/src/test/java/com/coding/platformapi/notify/AlertDeliveryRecoveryTest.java#L36) `a_failure_does_not_break_startup`。只验证启动不抛错。补验 failStalePending 确实被调用，防止没有触发数据库异常也通过。
- [RegistryDialectRegistryTest L64](../../platform-api/src/test/java/com/coding/platformapi/registry/RegistryDialectRegistryTest.java#L64) `everyConfiguredRegistryTypeHasADialect`。通过第 90 行反射访问 CredentialService.TYPES。保留类型覆盖约束，优先通过稳定的支持类型入口验证，避免绑定私有字段名。
- [IngressListenerSyncTest L171](../../platform-api/src/test/java/com/coding/platformapi/services/IngressListenerSyncTest.java#L171) `missingCrdIsFineWhenNothingToRemove`。仅调用 sync。补验空监听器请求已发送并返回 false 后仍正常结束，保留旁边的非空失败对照。

## C 类候选及 E 类中可合并的场景

21 个文件中有 24 组、58 个方法。若每组改写为一个参数化方法，可减少 34 个方法声明，保留全部输入、期望值、失败信息和用例名。预计删除场景数为 0。E 类的两组也计入下表。避免在共用测试中增加复杂分支。

| 首个方法 | 文件主类 | 声明行 | 参数或断言差异 |
|---|---|---|---|
| [PodMonitorConverterTest L52](../../k8s-core/src/test/java/com/coding/k8score/converter/impl/monitoring/PodMonitorConverterTest.java#L52) | C | 52, 60, 68 | 端口文本、目标字段和排除字段 |
| [PipelineRunConverterTest L61](../../k8s-core/src/test/java/com/coding/k8score/converter/impl/pipeline/PipelineRunConverterTest.java#L61) | C | 61, 73 | 条件状态和预期流水线状态 |
| [KubernetesOperationsFactoryGatewayVersionTest L54](../../k8s-core/src/test/java/com/coding/k8score/factory/KubernetesOperationsFactoryGatewayVersionTest.java#L54) | C | 54, 63 | 服务端能力和期望网关版本 |
| [WorkloadProbeOperationsTest L111](../../k8s-core/src/test/java/com/coding/k8score/operations/core/WorkloadProbeOperationsTest.java#L111) | C | 111, 123 | 镜像标签与版本提取结果 |
| [BuiltinNodesTest L603](../../k8s-core/src/test/java/com/coding/k8score/pipeline/nodes/BuiltinNodesTest.java#L603) | C | 603, 611 | 非法内存配置和错误信息 |
| [MiddlewareInstanceServiceTest L81](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MiddlewareInstanceServiceTest.java#L81) | C | 81, 89 | 资源归属标签名和取值 |
| [MiddlewareOperatorInstallerTest L314](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MiddlewareOperatorInstallerTest.java#L314) | C | 314, 328 | 镜像仓库项目名与期望镜像 |
| [MilvusUserAdapterTest L47](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MilvusUserAdapterTest.java#L47) | C | 47, 54 | REST 数据数组和解析结果 |
| [MysqlMiddlewareAdapterTest L51](../../k8s-server/src/test/java/com/coding/k8sserver/middleware/MysqlMiddlewareAdapterTest.java#L51) | C | 51, 58 | 请求成员数和期望副本数 |
| [PipelineRunFinisherTest L284](../../k8s-server/src/test/java/com/coding/k8sserver/pipeline/PipelineRunFinisherTest.java#L284) | C | 284, 297 | 失败终态与工作区保留行为 |
| [ThanosRetentionTest L32](../../platform-api/src/test/java/com/coding/platformapi/components/ThanosRetentionTest.java#L32) | C | 32, 45, 58, 63 | 合法保留周期和边界 |
| [ThanosRetentionTest L37](../../platform-api/src/test/java/com/coding/platformapi/components/ThanosRetentionTest.java#L37) | C | 37, 51, 75 | 非法周期与出错字段 |
| [AlertWebhookControllerTest L115](../../platform-api/src/test/java/com/coding/platformapi/controllers/AlertWebhookControllerTest.java#L115) | C | 115, 236 | 空数组和空信封两种请求体 |
| [CredentialProbeTest L23](../../platform-api/src/test/java/com/coding/platformapi/credential/CredentialProbeTest.java#L23) | C | 23, 38 | Git 地址输入与规范化结果 |
| [K8sServerGatewayTest L111](../../platform-api/src/test/java/com/coding/platformapi/k8s/K8sServerGatewayTest.java#L111) | E | 111, 121 | 上游错误响应和敏感内容排除断言 |
| [PromRulesClientTest L193](../../platform-api/src/test/java/com/coding/platformapi/metrics/PromRulesClientTest.java#L193) | C | 193, 202 | 空体或格式错误的响应 |
| [DockerHubDialectTest L70](../../platform-api/src/test/java/com/coding/platformapi/registry/DockerHubDialectTest.java#L70) | C | 70, 77, 83 | 仓库路径、命名空间和仓库名 |
| [HarborDialectTest L59](../../platform-api/src/test/java/com/coding/platformapi/registry/HarborDialectTest.java#L59) | C | 59, 65 | 检索词与编码后的 URL |
| [HarborDialectTest L337](../../platform-api/src/test/java/com/coding/platformapi/registry/HarborDialectTest.java#L337) | C | 337, 343, 349, 355 | 地址大小写、协议、末尾斜杠和路径拆分 |
| [RegistryTargetResolverTest L33](../../platform-api/src/test/java/com/coding/platformapi/registry/RegistryTargetResolverTest.java#L33) | C | 33, 48 | 镜像地址和预期主机名 |
| [RegistryTargetResolverTest L57](../../platform-api/src/test/java/com/coding/platformapi/registry/RegistryTargetResolverTest.java#L57) | C | 57, 62, 82 | 匹配端点、端口及路径 |
| [WorkloadServiceActionsTest L79](../../platform-api/src/test/java/com/coding/platformapi/services/WorkloadServiceActionsTest.java#L79) | C | 79, 88 | 空容器名和空镜像参数 |
| [PermissionRegistryRuntimeMatchTest L24](../../platform-common/src/test/java/com/coding/common/components/permission/PermissionRegistryRuntimeMatchTest.java#L24) | C | 24, 30, 42 | HTTP 方法、路径及匹配结果 |
| [AppWorkloadChartRenderTest L232](../../k8s-server/src/test/java/com/coding/k8sserver/app/AppWorkloadChartRenderTest.java#L232) | E | 232, 241, 250 | Service 类型、自动端口、指定端口 |

## 重复项与检查边界

使用 JDK 21 解析七个模块下全部 `src/test/java` 源码的语法树，提取测试方法、调用、断言及依赖。按方法体、同文件替换字面量后的结构及运行依赖做全量筛查，再人工复核重点候选。没有逐行人工审阅全部 4,080 个方法，也未做变异测试或覆盖率对比。

- 4 组、9 个方法的语法树输出一致，分别属于不同的转换器或适配器。比如三个不同资源的转换器均需满足空值契约。没有确认可安全删除的重复场景。
- 同一文件替换字面量后得到 48 组、105 个方法。选出其中 23 组，另补入一组 Service 端口渲染测试。其余同形方法保留独立语义，详见方法清单。
- 19 个方法没有命中常见断言或校验调用名。检查了辅助断言、正常返回和不抛异常契约，其中两个列入 D。反射读取私有字段另列一项。调用摘要只用于定位，不是完整调用图。
- 统计含 4,047 个普通测试方法和 33 个参数化方法。历史例数来自本地 `target/mandatory/full.log` 的 Maven 全量执行记录，按完整类名合并嵌套类。参数展开和默认排除使例数与方法数不同。日志对应此前工作区，未作为当前提交的复测结果。辅助类与未执行类的历史数据留空。
