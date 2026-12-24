# 接口与后端分层

以下是项目约定。涉及资源端点时同时读[后端分层](../development/backend-layering.md)和[安全边界](security.md)。

## 调用路径

1. `platform-api` 的 Controller 只绑定参数、声明接口文档、调用 Service 并按现有契约包装响应。禁止注入 `K8s*Client` 或 `K8sServerGateway`、硬编码执行面路径或加入业务判断。
2. 每种资源有独立 Service，即使目前只透传。存在性校验、业务规则、编排、降级、缓存和 DTO 组装放在 Service。同类资源不抽公共业务基类。
3. Client 处理路径、参数及传输，经 `K8sServerGateway` 透传身份。Client 的名称不能作为授权依据。API、AUTH 和网关不直接依赖 Fabric8 或 k8s-core 执行集群操作。
4. `k8s-server` 负责端点访问边界、资源范围、凭据选择及集群操作。不要下沉平台业务决策。集群底层能力复用 `k8s-core`。

## 接口与文档

- 纳入 OpenAPI 的控制器用 `@Tag` 分组，接口用 `@Operation` 描述用途。按需用 `@Parameter` 和 `@Schema` 描述必填性、单位、枚举、默认值和空值语义。
- 以实际路由、校验器、序列化规则和测试为准。不要编造示例或为了补文档公开内部端点。
- 保留 HTTP 方法、路径、状态码、错误码、字段名和响应类型。普通 API 沿用 `ResponseData`，下载、流式响应、OAuth 等遵循各自协议。
- 新增或调整端点时核对权限行、安装与升级数据、启动自检、前端调用方及接口测试。
- 网关文档聚合范围限于 API 和 AUTH，保持网关与 k8s-server 的现有边界。涉及 `GatewayDocsController` 时，启用 `platform.gateway.docs-enabled` 并核对 `/doc.html` 和 `/v3/api-docs/swagger-config` 的分组。

## Kubernetes 数据契约

- DTO 数量用 `BigDecimal` 基础单位，CPU 用核，内存与存储用字节。传 JSON 数字，使用 `QuantityUtil` 转换，保留未填写与零的区别。
- 创建和更新遵循现有 Server-Side Apply 策略，核对字段所有者、原子列表、只读字段及回滚字段。原样 YAML 走 `ManifestApplier`，不要调用 kubectl。
- 资源写入、删除和重试要检查集群、命名空间、版本、资源归属及并发覆盖。详见 [README 第 7 节](../../README.md#7-必须知道的约定与注意事项)。
