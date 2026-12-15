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

这两个参数对同一套 k8s-server 管理的集群共用。内置 Chart 使用 `platform-cert-manager` 作为 release 名，若控制器实际使用同名服务账号，启用租户签发策略时需配置 `CERT_MANAGER_CONTROLLER_SERVICE_ACCOUNT=cert-manager:platform-cert-manager`。启用策略之前先核对实际控制器身份和集群资源命名空间。若使用独立审批器、定制控制器账号、Ingress 或 Gateway 自动申请证书，先评估下方的原生准入限制。

## 平台部署在 default 租户时

平台管理员可以代管已分配的命名空间。部署 k8s-server 的空间决定服务端 TLS Secret 存放位置。集群签发者的 CA 私钥保存在 cert-manager 控制器的集群资源命名空间，两者可分别归属同一个平台自用租户，无需迁移应用或取消分配。平台按实际分配和管理权限判断，租户名 `default` 没有特殊权限。

| 签发方式和 CA 所在空间 | 平台行为 |
|---|---|
| 集群级 ClusterIssuer，集群资源空间未分配 | 保持原流程，可引用已有 CA 或初始化内部根 CA。 |
| 集群级 ClusterIssuer，集群资源空间已分配，租户由平台管理 | 页面显示租户和空间名称。租户可无成员，也可仅保留持有效平台 `admin` 角色的历史成员。平台管理员核对实际访问权限后勾选确认。 |
| 集群资源空间存在普通成员、租户停用、分配过期、非唯一或 UID 不匹配 | 禁止在这里创建或引用集群 CA。检查实际归属和控制器的集群资源命名空间。服务端证书仍可存放在业务空间。 |
| 命名空间级 Issuer | CA 密钥和服务在同一命名空间。已分配给租户的空间改用受信的 ClusterIssuer。 |
| 自签名 SelfSigned | 不引用 CA Secret，不可授权租户使用。 |

平台在 ClusterIssuer 和初始化的辅助资源注解 `platform.coding/ca-binding` 中记录管理员确认的集群、空间、UID、租户 ID 与分配 ID。每次列出、创建、授权、申请、更新和手动续期时重新检查。分配记录缺少历史 UID 时使用当前 Namespace UID。若已分配的空间中有未经确认的外部 CA 签发者，可核对已有 CA Secret 后使用新名称创建 ClusterIssuer。旧对象不会被平台改写。

**成员检查不能替代集群 RBAC。** 该租户的服务账号可能已获得读取 Secret 和部署 Pod 的权限。确认只有可信的维护人员和控制器能使用这些权限，持有租户凭据的其他程序也要纳入检查。加入业务成员、向外提供凭据或重新分配空间前，应先将 CA 隔离并按需更换根密钥。平台复查失败会阻止经平台发起的新签发和手动续期，不会移除已有 RoleBinding、销毁密钥或停止 cert-manager 自主续期。

## 从应用、工作负载或 Service 快速填写证书

在平台视图的 **集群 → 证书管理** 或租户视图的 **资源 → 证书** 中打开 **申请证书**。表单顶部的 **快速填写** 按当前账号的权限显示以下入口。

| 入口 | 如何关联 | 所需列表权限 |
|---|---|---|
| 从应用填写 | 选择应用，按 Service 的 `platform.coding/app` 标签匹配应用 ID。正式和灰度 Service 使用各自实际名称。 | `tenant:service:list`、`tenant:application:read` |
| 从工作负载填写 | 选择 Deployment、StatefulSet 或 DaemonSet，匹配 Service 的非空选择器和工作负载的 Pod 模板标签。 | `tenant:service:list`、`tenant:workload:list` |
| 从 Service 填写 | 直接选择当前命名空间里的 Service，包括无选择器的服务。 | `tenant:service:list` |

1. 选择入口后，平台按需查询当前集群和命名空间。只有一个匹配的 Service 时自动选中，有多个时请选择客户端实际访问的服务。
2. 核对并勾选 DNS 名称。例如在 `team` 空间选择 `orders-http`，默认预选 `orders-http.team.svc`。若客户端使用短名或完整域名，勾选相应名称。集群域默认 `cluster.local`，请按实际配置修改。若集群域为 `corp.internal`，完整名称为 `orders-http.team.svc.corp.internal`。租户只能勾选签发策略允许的域名。参阅 [Kubernetes 服务 DNS](https://kubernetes.io/docs/concepts/services-networking/dns-pod-service/)。
3. 点击 **填入表单**。上述示例的证书和 Secret 名称都默认为 `orders-http-tls`。名称取自实际 Service，超过 59 个字符的服务名使用 `<service>.tls`，避免单段超过 63 个字符。已填的名称保持不变。若证书名称已自定义且 Secret 名称为空，Secret 沿用自定义证书名。
4. 可继续选择其他服务。表单合并勾选的 DNS 名称并去重，保留已填 IP。核对签发者、有效期和续期设置后，点击 **提交申请**。快速填写本身不会提交申请或更改业务资源。

编辑证书时，证书和 Secret 名称固定。使用 **DNS 名称** 下方的入口选取服务，再点击 **添加所选 DNS**。Service 改名后请重新核对域名。没有列表权限、尚未发布服务或尚未创建 Service 时仍可手填。ExternalName 指向外部服务，请按实际访问域名手填。提交时手填内容同样经过授权检查。

## 先给 GPU Webhook 签发证书

本功能延续现有 GPU 方案。GPU Operator 负责设备组件，分规格配额由 k8s-server 的准入 Webhook 校验。[GPU Operator 安装策略](../../k8s-server/src/main/resources/charts/components/gpu-operator/README.md)保留集群级驱动与 Toolkit 自动部署。[WSL 节点扩容](cluster-prerequisites.md#工作节点扩容中的-wsl-识别)仍在首次注册时单独跳过这两项，复用宿主机驱动和节点维护的 Toolkit。签发证书不会触发节点变更或重新验收。

1. 在平台视图打开 **集群 → 证书管理**。选择部署 k8s-server 的集群和实际命名空间。管理员可以选择未分配租户的命名空间。
2. 在 **签发者** 中优先选择已就绪的内部 CA。只有在集群资源空间中确实存在包含 CA 证书和对应私钥的 Secret 时，才选择「集群 → 使用已有 CA Secret」。该字段填已有的 Secret 名称。多租户业务签发应使用独立的业务信任链。
3. 首次搭建时，在 **新建签发者 → 集群 → 初始化内部根 CA** 填入 `platform`。若 `cert-manager` 归属平台自用的 `default` 租户，核对权限并勾选确认。平台创建辅助 Issuer `platform-selfsigned`、根 Certificate `platform-root` 和 ClusterIssuer `platform`。cert-manager 生成根 Secret `platform-root`。刷新到签发者就绪后再申请服务端证书。同一次分配下部分创建失败可以用相同名称重试。
4. 打开 **证书列表 → 申请证书 → 快速填写 → 从 Service 填写**，选择实际承接准入回调的 Service。以 `platform-system` 空间内的 `k8s-server` 为例，勾选 `k8s-server.platform-system.svc` 并点击 **填入表单**，证书和 Secret 名称默认均为 `k8s-server-tls`。若沿用 [GPU 准入部署示例](../../k8s-server/README.md#gpu-分规格准入部署)中的 `gpu-admission-tls`，可在快速填写前将证书名称设为该值，留空 Secret 名称。跨集群时补充回调地址实际使用的 DNS 名或 IP。选择刚才的 CA 签发者后提交申请。
5. 提交后刷新，确认 Certificate 已就绪、同命名空间的 TLS Secret 已有证书和私钥。将 **服务端 Secret** 挂载到 k8s-server。CA 私钥只保留在签发端。私有 CA 的公开信任链应经独立可信途径核对，缺少 `ca.crt` 时单独提供 CA 文件。
6. 按 [GPU 准入部署说明](../../k8s-server/README.md#gpu-分规格准入部署) 配置挂载、环境变量、Service 端口和回调来源。默认业务 HTTP 仍为 8080，准入 HTTPS 使用 8443，同集群 Service 以 443 转发。无需客户端证书或修改 kube-apiserver 启动参数。发布后再启用准入并检查 dry-run 探针。

签发操作不会修改 Deployment、Service 或 GPU 配额。k8s-server 当前在启动时加载证书。续期后请手动滚动重启 k8s-server，逐个检查副本提供的证书及各集群的回调。根 CA 更换须单独安排新旧信任链交叠和各集群的 caBundle 切换。

## 租户自助申请

- 平台管理员需要 `admin` 角色和 `platform:cluster:manage`。在 **签发策略** 下选已分配的租户命名空间，每个空间授权一个已就绪的签发者。只向业务命名空间授权签发叶子证书。CA 密钥留在平台管理的空间。
- 租户视图通过 **资源 → 证书** 进入，需要当前租户的有效分配、页面权限及 `tenant:certificate:read`。写操作还要 `tenant:certificate:manage`。SQL 默认给租户管理员读写，已有 Secret 列表权限的租户角色增加只读入口。平台管理员也可以打开这个入口，沿用顶栏所选集群和命名空间，以平台权限管理证书。页面标明管理员身份，签发者和策略仍在平台视图维护。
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
| 平台代管空间创建集群 CA | 归属与实际分配一致，确认后可以初始化或引用已有根证书。切换范围或签发方式后重新确认。 |
| 普通成员加入、重新分配或重建 CA 所在空间 | 原确认无法继续用于平台签发，签发者列表提示原因。 |
| 管理员切换租户视图 | 资源菜单显示证书入口，仅管理顶栏所选空间。普通租户仍按授权申请。 |
| 同名 Secret 或另一张证书已引用目标 Secret | 拒绝创建，不覆盖原对象 |
| 平台申请 GPU 服务端证书 | 探针使用实际 Service DNS 完成 HTTPS 校验，8080 的业务接口正常 |
| 租户申请授权范围外的域名、IP 或超过最长有效期 | 前端提示，直接请求接口也被拒绝 |
| 通过原生 API 在受管空间以非管理身份写 Certificate | 集群拒绝，合法的 cert-manager 状态更新和自动续期仍可执行 |
| 变更策略、撤销、重建命名空间或重新分配 | 新请求遵守新策略，旧授权不再生效 |
| 申请时从应用、工作负载或 Service 快速填写 | 仅展示当前集群和命名空间的候选。单个 Service 自动选中，多个时可选。证书和 Secret 名称按所选 Service 生成，未授权的域名不可选。 |
| 自定义名称、追加服务及编辑证书 | 保留已填名称和 IP，DNS 追加并去重。编辑时通过选择器追加 DNS，证书和 Secret 名称保持不变。 |
| 挂载 TLS 证书 | 仅目标容器有只读挂载，重复路径被拦截。应用发布后可从证书反查挂载。 |
| 证书续期与手动重载 | 核对签发版本、到期时间与 Secret 更新，确认平台未自动修改 Pod 模板。热加载或手动滚动后，检查服务实际提供的证书及各控制面回调。 |

本地回环测试覆盖 Kubernetes API 调用与拒绝分支，浏览器验证使用模拟数据。表中真实签发、准入策略执行和 GPU 回调联调须在发布后验证。另见 [cert-manager 证书生命周期](https://cert-manager.io/docs/usage/certificate/) 和 [Kubernetes 原生准入策略](https://kubernetes.io/docs/reference/access-authn-authz/validating-admission-policy/)。
