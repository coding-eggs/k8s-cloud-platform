# cert-manager 证书管理与 GPU 准入接入

## 发布

1. 已有库执行 [V2026_12_15_1__managed_tls_certificates.sql](../../platform-data/src/main/resources/db/migration/V2026_12_15_1__managed_tls_certificates.sql)。新库使用 [install.sql](../../platform-data/src/main/resources/db/install.sql)。增量只增加页面、接口权限和角色绑定，不保存证书、私钥或租户策略。
2. 同一版本依次发布 `k8s-server`、`platform-api`、`platform-web`。前两者应使用本次构建的公共模块。请重新登录或刷新权限缓存。
3. 目标集群需要安装 cert-manager 并提供 `cert-manager.io/v1`。平台可以复用外部安装。集群组件页负责探测，实际申请时按所选集群读取资源。无需为已启用 GPU 的每个业务集群都安装一份证书管理服务。
4. 管理凭据需要读取 Namespace、Issuer、ClusterIssuer、Certificate、Secret，创建签发者和证书，更新或删除 Certificate 及更新 `certificates/status`。启用租户授权还需要 Kubernetes 1.30+ 的原生准入策略，以及 get、create、update 策略和绑定的能力。租户 SA 无需写 cert-manager 资源。

### k8s-server 配置

| 环境变量 | 默认值 | 作用 |
|---|---|---|
| `CERT_MANAGER_CLUSTER_RESOURCE_NAMESPACE` | `cert-manager` | ClusterIssuer 读取 CA Secret 的命名空间，对应控制器的 `--cluster-resource-namespace` |
| `CERT_MANAGER_CONTROLLER_SERVICE_ACCOUNT` | `cert-manager:cert-manager` | 允许更新状态和创建底层请求的 cert-manager 控制器身份，格式为 `命名空间:服务账号` |

这两个参数对同一套 k8s-server 管理的集群共用。启用策略之前先核对实际控制器身份和集群资源命名空间。若使用独立审批器、定制控制器账号、Ingress 或 Gateway 自动申请证书，先评估下方的原生准入限制。

## 先给 GPU Webhook 签发证书

本功能延续现有 GPU 方案。GPU Operator 负责设备组件，分规格配额由 k8s-server 的准入 Webhook 校验。[GPU Operator 安装策略](../../k8s-server/src/main/resources/charts/components/gpu-operator/README.md)保留集群级驱动与 Toolkit 自动部署。[WSL 节点扩容](cluster-prerequisites.md#工作节点扩容中的-wsl-识别)仍在首次注册时单独跳过这两项，复用宿主机驱动和节点维护的 Toolkit。签发证书不会触发节点变更或重新验收。

1. 在平台视图打开 **集群 → 证书管理**。选择部署 k8s-server 的集群和实际命名空间。管理员可以选择未分配租户的命名空间。
2. 在 **签发者** 中优先选择已就绪的内部 CA。只有一个平台命名空间需要证书时，建议使用该空间的 Issuer。已有 CA Secret 时选择「使用已有 CA Secret」，确认包含 CA 证书和对应私钥。多租户业务签发应使用独立的业务信任链。
3. 没有内部 CA 的测试环境可选 **新建签发者 → 当前命名空间 → 初始化内部根 CA**。假设名称为 `platform-ca`，平台依次创建自签名辅助 Issuer `platform-ca-selfsigned`、根 Certificate `platform-ca-root` 和 CA Issuer `platform-ca`。cert-manager 生成同名根 Secret。等待刷新到 CA Issuer 就绪后再申请服务端证书。部分创建失败可以用相同名称重试，已有外部对象不会被接管。
4. 打开 **证书列表 → 申请证书 → GPU 准入 · 同集群 k8s-server**，选择刚才的 CA 签发者。默认生成 `gpu-admission-tls`。如果 Service 名或命名空间不同，请改为真实的 `<service>.<namespace>.svc`。跨集群时把回调实际使用的 DNS 名或 IP 也加到证书中。
5. 提交后刷新，确认 Certificate 已就绪、同命名空间的 TLS Secret 已有证书和私钥。将 **服务端 Secret** 挂载到 k8s-server。CA 私钥只保留在签发端。私有 CA 的公开信任链应经独立可信途径核对，缺少 `ca.crt` 时单独提供 CA 文件。
6. 按 [GPU 准入部署说明](../../k8s-server/README.md#gpu-分规格准入部署) 配置挂载、环境变量、Service 端口和回调来源。默认业务 HTTP 仍为 8080，准入 HTTPS 使用 8443，同集群 Service 以 443 转发。无需客户端证书或修改 kube-apiserver 启动参数。发布后再启用准入并检查 dry-run 探针。

签发操作不会修改 Deployment、Service 或 GPU 配额。k8s-server 当前在启动时加载证书。续期后请手动滚动重启 k8s-server，逐个检查副本提供的证书及各集群的回调。根 CA 更换须单独安排新旧信任链交叠和各集群的 caBundle 切换。

## 申请时从应用和工作负载添加 DNS

平台端与租户端的申请和编辑表单共用以下入口。在当前集群和命名空间下，点击「DNS 名称」下方的按钮，选择实际使用的 Service，核对域名后点击「添加所选 DNS」。

| 入口 | 如何关联 | 所需列表权限 |
|---|---|---|
| 从应用添加 | 选择应用，按 Service 的 `platform.coding/app` 标签匹配应用 ID。正式和灰度 Service 使用各自实际名称。 | `tenant:service:list`、`tenant:application:read` |
| 从工作负载添加 | 选择 Deployment、StatefulSet 或 DaemonSet，匹配 Service 的非空选择器和工作负载的 Pod 模板标签。 | `tenant:service:list`、`tenant:workload:list` |
| 从 Service 添加 | 直接选择当前命名空间里的 Service，包括无选择器的服务。 | `tenant:service:list` |

- 只在打开对应选择器时读取资源。可以反复追加多个服务，保留手填域名和 IP，重复的 DNS 名称自动合并。没有列表权限、尚未发布服务或尚未创建 Service 时仍可手填。ExternalName 指向外部服务，请核对实际访问域名后手动填写。
- 例如访问 `k8s-server.platform.svc`，默认只预选该名称。通过短名或完整域名访问时，另勾选相应名称。集群域输入框预填 `cluster.local`，请按实际配置修改。自定义集群域为 `corp.internal` 时，完整名称是 `k8s-server.platform.svc.corp.internal`。参阅 [Kubernetes 服务 DNS](https://kubernetes.io/docs/concepts/services-networking/dns-pod-service/)。
- 租户只能勾选签发策略允许的域名。即使直接填写，提交时仍执行原有授权检查。选择器只把所选名称写入本次证书的 DNS 列表，不改变应用、工作负载或路由。Service 改名后需自行编辑证书，重新核对所需域名。

## 租户自助申请

- 平台管理员需要 `admin` 角色和 `platform:cluster:manage`。在 **签发策略** 下选已分配的租户命名空间，每个空间授权一个已就绪的签发者。CA 私钥不得存放在租户可访问的空间，也不要把保存根密钥的命名空间再分配给租户。
- 租户视图通过 **资源 → 证书** 进入，需要当前租户的有效分配、页面权限及 `tenant:certificate:read`。写操作还要 `tenant:certificate:manage`。SQL 默认给租户管理员读写，已有 Secret 列表权限的租户角色增加只读入口。平台身份不能借租户入口代签。
- 默认无签发授权。每项 DNS 规则是完整域名或单层通配规则。例如 `*.example.com` 匹配 `api.example.com`，不匹配 `example.com` 或 `a.b.example.com`。只有单独允许申请通配符证书时，才可直接申请已授权的 `*.example.com`。IP 地址逐个匹配。禁止签发 CA。表单默认有效期 90 天，提前 30 天续期，可切换续期时是否更换私钥。最终到期时间以签发结果为准。
- 平台使用受限请求字段生成 Certificate。创建前检查同名 Certificate、目标 Secret 和其他 Certificate 的目标名称。租户只能查看和操作本次分配下由租户端创建的证书。修改、手动续期和删除均检查 resourceVersion。外部证书与初始化的根证书只读。手动续期通过状态子资源触发，旧证书保留到新证书就绪。
- 托管 Secret 带 `platform.coding/managed-by=cert-manager` 标签。普通 Secret 列表、详情和 YAML 隐藏其数据内容，限制直接修改和删除。具有 Kubernetes 读 Secret 权限或可挂载该 Secret 的工作负载仍能使用私钥，应按命名空间划分信任边界。

### 策略作用范围

启用时创建一对 `platform-certificates.<namespace UID>` 命名的 ValidatingAdmissionPolicy 和 Binding。授权保存在策略的注解中，绑定平台集群 ID、命名空间 UID 和分配记录 ID。命名空间重建或重新分配后需要重新授权。租户申请、修改和手动续期还会发起带专用名称的 dry-run，只有目标策略实际拒绝探针才允许继续。

策略只影响目标命名空间。它限制通过原生 API 或 Ingress、Gateway 注解绕过平台写入签发资源。拥有更新 ValidatingAdmissionPolicy 权限的集群管理身份仍可维护资源。指定控制器可处理状态、底层请求与 ACME 验证。不要给租户分配此类管理权限。ClusterIssuer 可在其他命名空间使用，必须另行限制其他空间的 RBAC 和自动签发渠道，必要时配置[集群审批策略](https://cert-manager.io/docs/policy/approval/)。同一空间如果依赖其他签发工作流，请先在隔离空间验证兼容性。

撤销授权会停止租户新申请、修改和手动续期，保留原生准入保护。已有 Certificate 仍会自动续期。删除 Certificate 会停止后续续期，Secret 是否被回收取决于 cert-manager 的所有者引用配置。删除前请检查挂载方，删除资源不会吊销已签发的证书。

## 在工作负载与应用中引用证书

先在「集群 → 证书管理」或「资源 → 证书」申请证书。确认目标命名空间和证书就绪后，按工作负载来源选择入口。

| 使用场景 | 操作 |
|---|---|
| 新建或编辑工作负载 | 存储 → 挂载 TLS 证书，选择主容器、其他业务容器或初始化容器。保存工作负载。 |
| 应用服务 | 服务详情 → 配置 → 挂载 → 挂载 TLS 证书。保存配置后发布。灰度配置的挂载页也可使用。 |
| 查看关联 | 证书列表 → 查看挂载。按需读取已发布的工作负载模板及独立 Pod，显示工作负载、应用 ID、服务标识、容器和路径。 |

快捷挂载沿用 `tenant:secret:list` 权限。候选仅来自同一集群、同一命名空间的 cert-manager 叶子证书。只有证书已就绪且在有效期内、关联的 TLS Secret 包含证书和私钥时才可选择。手动导入的 TLS Secret 仍可通过普通 Secret 卷挂载。挂载不会复制私钥到应用参数，也不会替应用开启 HTTPS。

挂载路径默认 `/etc/tls`。表单自动生成只读目录挂载，已有同名 Secret 的完整卷可以复用。卷内的 `tls.crt` 和 `tls.key` 分别对应证书链和私钥。是否包含 `ca.crt` 取决于签发方式。挂载前检查目录中是否有需要保留的镜像文件。应用需要显式配置证书路径。本文的 GPU 部署示例采用 `/run/gpu-admission`，请将挂载目录改为该值，或将环境变量同步指向实际目录。

### 续期和加载

1. 平台创建 Certificate，默认申请 90 天有效期，提前 30 天续期，`privateKey.rotationPolicy` 默认为 `Always`。cert-manager 根据实际签发结果计算 `status.renewalTime`。在证书列表中查看预计续期时间、到期时间及签发错误。手动续期也由 cert-manager 完成。
2. 新证书签发完成后，cert-manager 更新原 Secret。[Kubernetes 会逐步更新挂载目录中的文件](https://kubernetes.io/docs/concepts/configuration/secret/#using-secrets-as-files-from-a-pod)。应用若支持证书热加载，请确认它已经读取新证书。仅在启动时加载的服务需要由维护方安排滚动重启。平台不会自动重启 Pod。
3. 「查看挂载」会标出已有的 `subPath` 或 `subPathExpr` 引用。这些挂载不会接收后续文件更新，需要重建 Pod，建议改用完整目录。若初始化容器将证书复制到其他目录，副本同样需要单独处理。
4. 租户查看挂载还需 `tenant:workload:list`、`tenant:pod:list` 和相应 Kubernetes 读取权限。查询包含 Secret 卷和投射卷，不含网关、环境变量或尚未发布的配置。空列表不能证明证书已无人使用。

k8s-server 不为证书续期运行轮询任务或 Watch。证书列表和挂载关系在打开页面或刷新时按需查询。使用方可以在「证书列表 → 查看挂载」核对受影响的服务，并根据应用的热加载能力安排操作。更换服务端证书后，请检查各副本实际提供的证书和有效期。

## 上线验收

| 检查项 | 预期结果 |
|---|---|
| 未安装 cert-manager、没有签发者或签发者未就绪 | 有明确提示，无法提交到未就绪的签发者 |
| 同名 Secret 或另一张证书已引用目标 Secret | 拒绝创建，不覆盖原对象 |
| 平台申请 GPU 服务端证书 | 探针使用实际 Service DNS 完成 HTTPS 校验，8080 的业务接口正常 |
| 租户申请授权范围外的域名、IP 或超过最长有效期 | 前端提示，直接请求接口也被拒绝 |
| 通过原生 API 在受管空间以非管理身份写 Certificate | 集群拒绝，合法的 cert-manager 状态更新和自动续期仍可执行 |
| 变更策略、撤销、重建命名空间或重新分配 | 新请求遵守新策略，旧授权不再生效 |
| 申请时选择应用或工作负载 | 候选 Service 限当前命名空间。多个 Service 可分别选取，未授权的域名不可选。已填域名只追加去重，已有 IP 保留。 |
| 挂载 TLS 证书 | 仅目标容器有只读挂载，重复路径被拦截。应用发布后可从证书反查挂载。 |
| 证书续期与手动重载 | 核对签发版本、到期时间与 Secret 更新，确认平台未自动修改 Pod 模板。热加载或手动滚动后，检查服务实际提供的证书及各控制面回调。 |

本地回环测试覆盖 Kubernetes API 调用与拒绝分支，浏览器验证使用模拟数据。表中真实签发、准入策略执行和 GPU 回调联调须在发布后验证。另见 [cert-manager 证书生命周期](https://cert-manager.io/docs/usage/certificate/) 和 [Kubernetes 原生准入策略](https://kubernetes.io/docs/reference/access-authn-authz/validating-admission-policy/)。
