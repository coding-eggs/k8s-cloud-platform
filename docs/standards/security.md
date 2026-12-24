# 安全与权限

## 手册安全要求摘要

- 在服务端校验输入类型、长度、范围和资源归属。按当前身份检查对象级授权，覆盖按 ID 访问、批量操作、导出和下载。
- SQL 使用绑定参数。页面输出按上下文编码，涉及 Cookie 的状态变更核对 CSRF 防护。重定向、上传和文件路径限定允许范围。
- 保护敏感数据，错误响应不得泄露内部堆栈或凭据。日志、接口示例和测试样本避免明文 token、Cookie、密钥、kubeconfig 及个人敏感信息。

## 项目四层边界

| 层次 | 变更时检查 |
|---|---|
| platform-gateway | 服务、HTTP 方法、服务内路径对应 API 权限，按 ANY-of 判断，未匹配默认拒绝 |
| k8s-server 端点 | Controller 继承相应基类或实现 `AccessBoundaryAware`，核对 `PLATFORM`、`TENANT`、`UPSTREAM` 和 `PLATFORM_SCOPE` |
| k8s-server 资源 | `ResourceAccessResolver` 核对租户、集群、命名空间及分配记录，据此选择凭据 |
| 集群 RBAC | 校验租户 ServiceAccount 和管理端凭据的实际访问范围 |

- 不凭页面可见性、Client 类型、请求体中的租户 ID 或登录成功推断授权。区分页面码与 API 码，不把普通租户请求降级到管理端凭据。
- API 和 AUTH 端口保持网关访问限制。检查新增端点的权限数据及 `PermissionCrossCheckRunner`、`InternalEndpointCrossCheckRunner`，不得通过放开白名单解决漏配。
- 权限按当前实现获取，默认不能假定 token 携带全部权限。检查缓存刷新、权限撤销与失效行为。
- OAuth 保持同源。`AUTH_URL` 只含 origin，AUTH 上下文为 `/auth`，回调地址与注册值一致。内部接口沿用 JWT，禁止恢复共享密钥头。
- 区分平台身份、业务归属和代管权限。验证未登录、无权限、跨租户、未分配命名空间和合法访问。核对拒绝时没有产生写入或外部调用。

进一步核对 [README 第 7 节](../../README.md#7-必须知道的约定与注意事项)和[后端分层](../development/backend-layering.md)。
