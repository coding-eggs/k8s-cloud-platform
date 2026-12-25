# 后端 OpenAPI 字段描述审查

基线为 `c5fa8118`。本次统计衡量字段有无非空描述。是否向每条路径展示了正确的模型，需要另外核对引用关系。

## 源码

从 API、AUTH、k8s-server 的控制器映射方法出发，追踪参数、返回值、泛型参数、父类和嵌套字段。按 Java 声明类型及字段名去重，排除静态、合成和忽略的字段。网关只转发 API 和 AUTH 的文档，其文档配置与转发结果没有额外的项目实体。

| 声明位置 | 字段数 | 原有描述 | 本次补充 | 整改后 |
|---|---:|---:|---:|---:|
| platform-common | 2,352 | 347 | 2,005 | 2,352 |
| platform-api | 1,348 | 273 | 1,075 | 1,348 |
| platform-data | 283 | 0 | 283 | 283 |
| platform-auth | 64 | 2 | 62 | 64 |
| k8s-core | 24 | 0 | 24 | 24 |
| k8s-server | 17 | 0 | 17 | 17 |
| 合计 | 4,088 | 622 | 3,466 | 4,088 |

涉及 731 个有字段声明的类型。普通类补充 2,339 项，记录组件补充 1,127 项，合计覆盖率从 15.22% 提升到 100%。另有两个计算属性 `apiPath` 和 `cdiSupport` 在 getter 上补充描述，未计入声明字段。

## 生成文档

在隔离的 Spring Web 上下文中注册各服务实际控制器，读取 `/v3/api-docs`。按服务和 `components.schemas` 下的模型名、属性名统计，包含继承属性及泛型包装的重复出现。动态 Map 键、无固定结构的 JSON 内容和单独的路径、查询参数不进入该分母。

| 服务 | 操作数 | 属性数 | 整改前有描述 | 整改后有描述 | 覆盖率变化 |
|---|---:|---:|---:|---:|---:|
| platform-api | 523 | 4,315 | 563 | 4,291 | 13.05% → 99.44% |
| platform-auth | 15 | 104 | 2 | 104 | 1.92% → 100% |
| k8s-server | 421 | 2,921 | 301 | 2,921 | 10.30% → 100% |
| 合计 | 959 | 7,340 | 866 | 7,316 | 11.80% → 99.67% |

剩余 24 项来自第三方 Jackson `JsonNode` 的类型判断等属性。未为这些属性推测业务含义。仅计算项目属性时，覆盖率为 7,316 / 7,316。

引用属性使用单项 `allOf` 携带字段说明，引用目标保持不变。忽略描述和临时服务地址、展开单项引用包装后，对比三份文档的其余结构。核查范围包括路径、字段集合、类型、枚举、必填项和读写限制。此验证不访问业务数据或集群。

## 字段描述整改时发现的重名问题（已处理）

按各服务中同名且声明字段或类型不同的 Java 模型筛查，以下名称存在冲突风险。名称相同本身不能证明每条接口都引用错误。

- platform-api 有 21 组，涉及 `Binding`、`Change`、`Dependency`、`Detail`、`Group`、`Issue`、`Item`、`Listener`、`ListenerStatus`、`Preview`、`Query`、`Quota`、`Request`、`Resource`、`Row`、`Rule`、`SecretRef`、`Status`、`Target`、`View`、`Workload`。
- k8s-server 有 13 组，涉及 `Issue`、`Listener`、`ListenerStatus`、`Option`、`Preview`、`Query`、`Request`、`Row`、`Rule`、`Status`、`Target`、`View`、`Workload`。
- platform-auth 未发现此类重名。

整改前，platform-api 的 `POST /cluster/crds/instances` 和 `POST /cluster/gpu-validations` 都指向 `#/components/schemas/Query`。前者使用 `CrdDTO.Query`，后者使用 `GpuValidationView.Query`。文档只保留一套字段，导致部分说明无法在对应接口展示。

## 模型命名整改复核

复核从控制器签名递归追踪到嵌套模型，包含原文档中因上层冲突而未生成的类型，也包含字段暂时相同的不同类型。按服务分别检查，API 有 30 组同名类型，k8s-server 有 23 组。两端共享的类型只需修改一次。

为 82 个嵌套类型指定了独立的 `@Schema(name = "...")`。顶层 `SecretRef` 保持原名，两个嵌套引用分别使用 `PodMonitorEndpointSecretRef` 和 `ServiceMonitorEndpointSecretRef`。Java 类型名和 JSON 字段名均保持不变。

| 服务 | 接口操作数 | 文档模型数 | 文档属性数 | 整改后重名组 | 无法解析的引用 |
|---|---:|---:|---:|---:|---:|
| platform-api | 523 | 772 → 842 | 4,315 → 4,611 | 0 | 0 |
| k8s-server | 421 | 532 → 587 | 2,921 → 3,156 | 0 | 0 |

两份文档中所有改名模型均可从接口路径沿引用访问，字段集合与声明一致。对照控制器签名核实了直接引用发生变化的 68 个操作，其中 API 37 个、k8s-server 31 个。其余操作也可能通过嵌套属性间接使用改名模型。此前共用的查询模型已分开。

| Java 类型 | OpenAPI 模型名 | 区分字段 |
|---|---|---|
| `CrdDTO.Query` | `CrdQuery` | `crdName`、`continueToken` |
| `GpuValidationView.Query` | `GpuValidationQuery` | `groupKey`、`id` |
| `ResourceSearch.Query` | `ResourceSearchQuery` | `keyword`、`kind` |

**调用方注意**  部分泛型响应包装也随内部模型改名。例如原来的 `ResponseDataPreview` 现在按业务返回 `ResponseDataAdmissionWebhookPreview` 或 `ResponseDataNativeAdmissionPreview` 等不同模型。使用 OpenAPI 导入工具或生成客户端时，重新导入后需核对这些类型引用。HTTP 调用路径和参数绑定方式不变。
