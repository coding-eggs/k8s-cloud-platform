# Calico 主机安全与 GPU 准入回调

## 部署

已有测试库在原 GPU 配额和应用端口池迁移基础上，依次核对以下脚本。已经执行的版本不用重放。新库使用 [install.sql](../../platform-data/src/main/resources/db/install.sql)。

| 迁移 | 用途 |
| --- | --- |
| [V2026_12_16_1](../../platform-data/src/main/resources/db/migration/V2026_12_16_1__tenant_control_plane_scheduling.sql) | 控制面调度开关，回调要求目标集群关闭租户控制面调度 |
| [V2026_12_16_2](../../platform-data/src/main/resources/db/migration/V2026_12_16_2__calico_host_security.sql) | 全局网络策略及主机端点页面、接口和管理员授权 |
| [V2026_12_16_3](../../platform-data/src/main/resources/db/migration/V2026_12_16_3__gpu_admission_gateway.sql) | 停用 GPU 准入的接口权限 |
| [V2026_12_16_4](../../platform-data/src/main/resources/db/migration/V2026_12_16_4__gpu_admission_shared_ingress.sql) | 新增共享入口成员表 `platform_gpu_admission_member`，保存原应用和服务标识、最近一次关联的端口、同步状态及控制面地址，不保存回调口令 |
| [V2026_12_17_2](../../platform-data/src/main/resources/db/migration/V2026_12_17_2__gpu_admission_overview.sql) | 增加总览查询和手动同步接口权限、按目标集群串行同步用的 `sync_owner` 和 `sync_until` |
| [V2026_12_17_3](../../platform-data/src/main/resources/db/migration/V2026_12_17_3__gpu_policy_verification.sql) | 增加共享策略核验时间 `policy_checked_at` 和撤销标记 `revoking` |

若旧版已经启用独立端口模式，请先用旧版停用相关命名空间并等独立端口回收。没有旧版活动回调时可直接执行增量迁移。不要手动改写端口归属。

完成上述迁移后，重新构建 `platform-data` 和 `platform-common`，依次发布 `k8s-server`、`platform-api`、`platform-web`。确认所有服务副本已升级。权限如有缓存，刷新登录状态。后台维护复用现有 GPU 配额重试周期。

**首次升级窗口**　迁移后，已有成员的核验时间为空。新版 k8s-server 在首次核验成功前会拒绝这些网关回调。请预留默认 30 秒启动等待和实际核验时间，避开 GPU 工作负载集中发布。确认所有副本更新后，检查有效成员的核验时间和命名空间的回调探针。不要手工填充核验时间。旧版副本仍可能在探针失败时将额度归零。

## 平台视图 → 网络

- **主机端点**可查看每台节点的接口、地址、标签和 YAML。自动生成的 HostEndpoint 只读。在管理集群启用 Calico 自动创建后，核对每台节点都有由 `calico-kube-controllers` 管理的通配端点，包括无网关 Pod 的节点。手工创建端点前先核对放行策略、profile 和带外管理通道，避免影响现有主机流量。
- **全局网络策略**可查看和维护有序规则。编辑或删除均核对资源版本。对 NodePort 入站规则，先允许指定来源，再拒绝同一目标端口的其他来源。启用 preDNAT 时必须应用到转发流量。平台生成的 GPU 策略以 `platform-gpu-admission-` 开头，旧版存储名可能带 `default.`。启用和停用准入时立即更新策略，后续由 GPU 配额定时任务维护。组件页的「重新探测」只更新组件状态。
- 平台优先使用 `projectcalico.org/v3`，未提供对应资源时兼容 `crd.projectcalico.org/v1`。权限不足时不自动降级。

## 准入前提

1. 管理集群提供 Istio 的 `istio-system/external-gateway`、Gateway API v1 的 ListenerSet、HTTPRoute 和 ReferenceGrant。Istio 组件中配置受信的 HTTPS 证书、域名和应用端口池。池端口应已在该 Service 声明，名称为 `pool-端口号`，TCP 的 port、targetPort 和 nodePort 一致。保留 Cluster 转发模式。
2. 目标集群所有 API Server 能解析并访问管理集群的统一域名（默认 `ackcp.cloud`），证书覆盖此域名。公网受信证书通常可使用系统信任根，私有 CA 按 [入口配置](../../k8s-server/README.md#gpu-分规格准入部署)提供公开 CA。无需修改 API Server 启动参数。k8s-server 容器继续提供 HTTP。
3. 在管理集群的应用中选择 **k8s-server 服务 → 基本 → 对外暴露 → 网关 HTTPS**，路径前缀建议填 `/admission/gpu`，保存后发布。只保存的草稿不会被识别。所有集群使用这一个应用端口。Calico 对整个端口生效，启用后非白名单来源访问同一端口的其他路径也会受限。不要在该端口同时承载面向普通用户的流量。
4. 管理集群须覆盖所有自动主机端点。目标集群到达入口的控制面源 IP 应包含在下述地址集合中。若经过 NAT 或共享出口、实际路径绕过节点入站策略、额外代理改写网关到后端的 TCP 对端，应先验证网络边界。禁止将租户 Pod 调度到控制面，不要将共享 SNAT 加入白名单。
5. 管理凭据需能读节点、EndpointSlice、Service、Gateway、ListenerSet、证书 Secret 和控制器配置，管理平台自己的 Calico 策略及回调 HTTPRoute。目标集群还需能管理 ValidatingWebhookConfiguration 和执行 Pod dry-run。仅可信管理员可以读写网关资源、Webhook、端点和相关日志。

### 如何识别入口

保持 `GPU_ADMISSION_BASE_URL` 为空，目标集群不指定旧的本地 Service 回调或静态来源映射。默认查找管理集群 `platform-system` 中服务键为 `k8s-server` 的已发布应用。平台交叉核对应用端口、`platform-ingress` 的 HTTPS 监听、应用 HTTPRoute 和实际 Service。例如应用 slug 为 `k8s-cloud-platform` 时，路由后端为 `k8s-cloud-platform-k8s-server`。若命名空间不同或存在多个匹配项，可通过 `GPU_ADMISSION_SERVICE_NAMESPACE` 和 `GPU_ADMISSION_SERVICE_NAME` 指定命名空间和完整 Service 名。HTTP 后端端口按已发布路由读取，显式设置的 `GPU_ADMISSION_BACKEND_PORT` 必须与之相符。若缺少入口、只有草稿或匹配不唯一，平台会提示修正，不自动分配其他端口。

## 控制面多网卡

托管网关保留目标集群 `default/kubernetes` EndpointSlice 中所有就绪、未终止的 IP。对带有 `node-role.kubernetes.io/control-plane` 或 `node-role.kubernetes.io/master` 标签的节点，若任一 InternalIP 或 ExternalIP 与就绪端点匹配，平台会合并该节点上报的全部 InternalIP、ExternalIP 和补充地址。控制面节点移除或不再匹配后，下次成功同步会移除该节点独有的补充地址。

Kubernetes 可能只上报主网卡。管理员可在对应控制面 Node 的 `platform.coding.com/gpu-admission-extra-ips` 注解中填写未上报的专用网卡 IP，多个地址用英文逗号分隔。下例使用文档示例地址，操作时替换为实际值。请限制修改 Node 的权限，并在网卡换址或释放前更新注解。

```sh
kubectl annotate node master platform.coding.com/gpu-admission-extra-ips=192.0.2.80,2001:db8::80
```

白名单去重后按 IPv4 /32 和 IPv6 /128 下发。补充地址不能填写网段、共享出口或其他节点 IP。无需额外执行出站网卡探测。启用时仍会自动执行原有的 Webhook dry-run。该注解仅作用于平台托管的网关，不改变直连模式的来源配置。

## 启用、验证和回收

在目标命名空间的 GPU 分规格配额面板选择「启用 GPU 准入」。申请审批中需要自动验证通用资源键时也走同一入口。所有集群共用应用 HTTPS 端口，每个命名空间按 UID 独立注册。

1. 平台按目标集群保存对应用端口的引用，应用仍拥有端口、ListenerSet、证书引用授权及原有应用路由。
2. 所有已启用目标集群的控制面来源合并到同一份 Calico preDNAT 策略，按单个地址去重，仅作用于该 TCP 端口。后台定期更新各集群来源，探测失败保留该集群上次成功发现的地址。已回收或准备重新分配的来源 IP 应及时从集群中移除并核对策略。
3. 每个目标集群在应用的同一 ListenerSet 监听上附加一条精确 POST 回调 HTTPRoute，匹配各自的随机路径。Istio 覆盖集群标记，后端对网关就绪端点、路径和标记的核验最多缓存 10 秒。每次回调还按目标集群、入口和端口检查数据库中的策略核验时间及撤销状态。各集群的源地址共享网络访问范围，不能再依赖端口区分集群身份。严格限制 Webhook、路由和访问日志的读取权限。
4. 首次注册先限于 dry-run 探针，收到匹配的拒绝挑战后才切为正式规则并复验。探针失败可点「重试核验」。正式规则采用 `failurePolicy: Fail`。限制的是匹配规则的请求，配额通过也不保证 GPU 调度成功。
5. 停用前先撤销依赖通用键准入的规格授权并等待生效。该集群最后一个注册移除后删除该集群回调路由，白名单保留其他集群仍然使用的 IP。最后一个集群停用后删除共享策略，应用的 HTTPS 端口依然开放，按应用原有路由接收请求。若不再需要外部访问，请在应用中关闭暴露并发布。
6. 运行期间保留自动主机端点、关联集群和回调域名。端口变更按下述流程自动同步。

管理集群始终不可停用。已停用的业务集群须先启用才能设为管理集群。停用业务集群前，按提示检查相关命名空间，先撤销依赖额度并停用 GPU 准入，等待成员清理完成。

## 集群管理 → GPU 准入

平台管理员打开总览或刷新时，平台核对管理集群当前已发布的 HTTPS 入口，并分批查询各集群。点击 GPU 准入 Webhook 名称可查看具体规则。查询操作不修改集群，也不执行探针。

| 总览结果 | 处理方式 |
| --- | --- |
| 端口正常 | 仅表示地址中的端口正确。回调结果请在对应命名空间的 GPU 配额面板核对。 |
| 端口错误 | 有 Webhook 维护权限的管理员可点击「重新同步地址」。后台重新确认入口，按目标集群核对规则归属和命名空间 UID，更新端口后回读并执行 dry-run。部分失败时查看具体命名空间，后台继续重试。 |
| 无法确认当前 HTTPS 端口 | 暂停手动同步，检查已发布的应用、监听、路由和服务。 |
| 查询失败 | 检查集群连接与权限后重试。离线集群可能仍向旧地址发送请求。 |
| 规则缺失、规则异常、登记缺失或域名错误 | 核对命名空间授权、规则归属和入口配置。端口同步不会重建缺失的规则或接管未知规则。 |
| 未启用 | 已完成查询，未发现托管规则或相应准入依赖。 |

## 白名单核验与故障处理

后台复用 GPU 配额维护任务。先核对 Calico 策略和 HostEndpoint，再保存已确认的来源。单个集群无法发现来源时保留最近确认的地址。仅新增 IP 失败且回读确认旧策略仍匹配时，原成员可继续使用。撤销中的成员不再获准回调。策略无法确认时检查任务日志与实际网络策略，等待重新核验。

网关回调不再实时查询 Calico。`GPU_ADMISSION_POLICY_MAX_AGE_SECONDS` 默认 180 秒，以数据库时间为准。长轮次中，任务在处理集群或命名空间的间隙按需复核策略。单次操作阻塞仍可能导致核验时间过期。过期后拒绝回调，直到核验成功。配置时应覆盖任务等待时间和实际核验耗时。有效期越长，后台未及时发现策略变化时使用旧结果的时间也可能越长。

Webhook 核验失败时，平台保留审批值和当前原生 GPU 配额，标记 `PENDING` 并重试。新增额度要等核验通过后才生效。规则仍匹配且 `failurePolicy: Fail` 时，回调失败会阻止相应 Pod 创建。若规则被删除或不再匹配，原生总量限制仍在，共用资源键的分型号限制可能失效，应及时修复。

## 应用 HTTPS 端口变化

复用 k8s-server 的 GPU 配额维护任务。默认启动 30 秒后首次执行，每轮结束后等待 60 秒再执行下一轮，可通过 `platform.gpu.quota.initial-delay-ms` 和 `platform.gpu.quota.policy-retry-ms` 调整。没有托管成员时跳过入口探测。应用发布、关闭暴露和端口回收沿用通用流程。

| 情况 | 维护任务的处理 |
| --- | --- |
| 原服务改用新端口 | 核对管理集群、命名空间、应用 ID、服务键、后端 Service 及实际 HTTPS 监听和应用路由。先切换共享 Calico 策略，再将各集群的回调路由指向新监听，沿用原随机路径。 |
| 目标集群离线或部分命名空间核验失败 | 该集群保留 `PENDING`，其他集群继续同步。后续轮次重试，核对命名空间 UID 和原有规则，只更新托管 Webhook 地址的端口。全部读回并通过 dry-run 后转为 `ACTIVE`。 |
| 原服务关闭 HTTPS 或端口已释放 | 清理旧端口的托管回调路由和共享策略，保留成员记录与 Webhook，标记 `MISSING`。原服务重新发布 HTTPS 后自动恢复。同名新应用或占用旧端口的其他服务不会接管原准入关系。 |
| 管理集群或数据库暂时不可达 | 等待下轮重试。查询失败不能作为应用已关闭 HTTPS 的依据。 |

端口变更与后台同步之间存在时间差。正式 Webhook 保留 `failurePolicy: Fail`，期间匹配的请求可能被拒绝。旧地址可能仍被离线集群引用，先确认各集群的 Webhook 已切换，再将原端口用于其他服务。更换域名、应用 ID 或服务身份时，请先停用旧准入，再按新入口启用。

## 上线核验

- 在测试环境给原应用换一个 HTTPS 端口。检查 Calico 目标端口、各回调 HTTPRoute 的监听名称和 Webhook 地址同步变化，确认命名空间恢复「已验证」。再关闭并重新发布 HTTPS，检查旧规则清理和自动恢复。

- 先选一个测试命名空间，检查管理集群的策略、监听状态及目标集群的 Webhook 名称。检查不同 API Server 的调用和非允许来源对共享端口的访问，抽查已有 HTTP、HTTPS、Harbor 端口。核对网络路径、更高优先级策略和 Calico failsafe 配置。策略对象读回成功无法证明所有节点的数据面已同步。
- 使用未授权规格、超额申请和额度内请求做 dry-run，确认拒绝原因和允许结果。检查两个集群和多个命名空间复用同一端口，停用其中一个后另一个仍通过。仅验证回调无需实际显卡，验证调度和 CUDA 要使用已纳管 GPU 节点。
- 单向 HTTPS 下，来源限制依赖网络隔离。应限制对 Gateway Service、网关 Pod、后端 Service 及其他业务路由的访问，避免不受信任的流量绕开入口。不要在普通应用入口暴露准入路径。Webhook URL 和 HTTPRoute 含不应公开的随机标识，访问日志和排障材料应脱敏。此方案不提供 API Server 客户端证书级的身份保证。

可查阅 [Calico 节点保护](https://docs.tigera.io/calico/latest/network-policy/hosts/kubernetes-nodes)、[preDNAT 行为](https://docs.tigera.io/calico/latest/reference/host-endpoints/pre-dnat) 和 [Kubernetes 准入 Webhook](https://kubernetes.io/docs/reference/access-authn-authz/extensible-admission-controllers/)。
