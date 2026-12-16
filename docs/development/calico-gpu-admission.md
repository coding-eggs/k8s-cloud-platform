# Calico 主机安全与 GPU 准入回调

## 部署

已有测试库在原 GPU 配额和应用端口池迁移基础上，依次核对以下脚本。已经执行的版本不用重放。新库使用 [install.sql](../../platform-data/src/main/resources/db/install.sql)。

| 迁移 | 用途 |
| --- | --- |
| [V2026_12_16_1](../../platform-data/src/main/resources/db/migration/V2026_12_16_1__tenant_control_plane_scheduling.sql) | 控制面调度开关，回调要求目标集群关闭租户控制面调度 |
| [V2026_12_16_2](../../platform-data/src/main/resources/db/migration/V2026_12_16_2__calico_host_security.sql) | 全局网络策略及主机端点页面、接口和管理员授权 |
| [V2026_12_16_3](../../platform-data/src/main/resources/db/migration/V2026_12_16_3__gpu_admission_gateway.sql) | 停用 GPU 准入的接口权限 |

重新构建共享模块，依次发布 `k8s-server`、`platform-api`、`platform-web`。确认所有服务副本已升级。权限如有缓存，刷新登录状态。后台维护复用现有 GPU 配额重试周期。

## 平台视图 → 网络

- **主机端点**可查看每台节点的接口、地址、标签和 YAML。自动生成的 HostEndpoint 只读。在管理集群启用 Calico 自动创建后，核对每台节点都有由 `calico-kube-controllers` 管理的通配端点，包括无网关 Pod 的节点。手工创建端点前先核对放行策略、profile 和带外管理通道，避免影响现有主机流量。
- **全局网络策略**可查看和维护有序规则。编辑或删除均核对资源版本。对 NodePort 入站规则，先允许指定来源，再拒绝同一目标端口的其他来源。启用 preDNAT 时必须应用到转发流量。平台生成的 GPU 策略以 `platform-gpu-admission-` 开头，旧版存储名可能带 `default.`。请通过准入启停和重新探测维护。
- 平台优先使用 `projectcalico.org/v3`，未提供对应资源时兼容 `crd.projectcalico.org/v1`。权限不足时不自动降级。

## 准入前提

1. 管理集群提供 Istio 的 `istio-system/external-gateway`、Gateway API v1 的 ListenerSet、HTTPRoute 和 ReferenceGrant。Istio 组件中配置受信的 HTTPS 证书、域名和有空闲端口的应用端口池。池端口应已在该 Service 声明，名称为 `pool-端口号`，TCP 的 port、targetPort 和 nodePort 一致。保留 Cluster 转发模式。
2. 目标集群所有 API Server 能解析并访问管理集群的统一域名（默认 `ackcp.cloud`），证书覆盖此域名。公网受信证书通常可使用系统信任根，私有 CA 按 [入口配置](../../k8s-server/README.md#gpu-分规格准入部署)提供公开 CA。无需修改 API Server 启动参数或给应用增加 HTTPS 监听。
3. 留空 `GPU_ADMISSION_BASE_URL`，不为目标集群指定旧的本地 Service 回调或静态来源映射。后端默认是 `platform-system/k8s-server`。名称不同时设置 `GPU_ADMISSION_SERVICE_NAMESPACE` 和 `GPU_ADMISSION_SERVICE_NAME`。只有一个 TCP Service 端口时自动选取，多端口默认找 8080，也可用 `GPU_ADMISSION_BACKEND_PORT` 明确指定 HTTP Service 端口。
4. 管理集群须覆盖所有自动主机端点。目标集群到达入口的控制面源 IP 应包含在下述地址集合中。若经过 NAT 或共享出口、实际路径绕过节点入站策略、额外代理改写网关到后端的 TCP 对端，应先验证网络边界。禁止将租户 Pod 调度到控制面，不要将共享 SNAT 加入白名单。
5. 管理凭据需能读节点、EndpointSlice、Service、Gateway、证书 Secret 和控制器配置，管理平台自己的 Calico 策略、监听、路由、证书引用授权及命名空间监听标签。目标集群还需能管理 ValidatingWebhookConfiguration 和执行 Pod dry-run。仅可信管理员可以读写网关资源、Webhook、端点和相关日志。

## 控制面多网卡

托管网关保留目标集群 `default/kubernetes` EndpointSlice 中所有就绪、未终止的 IP。对带有 `node-role.kubernetes.io/control-plane` 或 `node-role.kubernetes.io/master` 标签的节点，若任一 InternalIP 或 ExternalIP 与就绪端点匹配，平台会合并该节点上报的全部 InternalIP、ExternalIP 和补充地址。控制面节点移除或不再匹配后，下次成功同步会移除该节点独有的补充地址。

Kubernetes 可能只上报主网卡。管理员可在对应控制面 Node 的 `platform.coding.com/gpu-admission-extra-ips` 注解中填写未上报的专用网卡 IP，多个地址用英文逗号分隔。下例使用文档示例地址，操作时替换为实际值。请限制修改 Node 的权限，并在网卡换址或释放前更新注解。

```sh
kubectl annotate node master platform.coding.com/gpu-admission-extra-ips=192.0.2.80,2001:db8::80
```

白名单去重后按 IPv4 /32 和 IPv6 /128 下发。补充地址不能填写网段、共享出口或其他节点 IP。无需额外执行出站网卡探测。启用时仍会自动执行原有的 Webhook dry-run。该注解仅作用于平台托管的网关，不改变直连模式的来源配置。

## 启用、验证和回收

在目标命名空间的 GPU 分规格配额面板选择「启用 GPU 准入」。申请审批中需要自动验证通用资源键时也走同一入口。每个目标集群共用一个专用端口，每个命名空间按 UID 独立注册。

1. 平台从管理集群端口池做独占预留，记录在 `platform_ingress_port`，归属类型为 `GPU_ADMISSION`。常规应用同步不会把该端口加入应用 ListenerSet。
2. 在管理集群检查主机端点后，按目标集群控制面地址生成仅覆盖专用 TCP 端口的 preDNAT 策略并核对读取结果。平台不会改变现有 NodePort 范围和业务访问模式。
3. 建立独立的 ListenerSet、同命名空间的 HTTPRoute 和必要的跨空间证书授权。路由限制域名、端口、POST 和精确路径。Istio 覆盖集群标记。后端校验原始 TCP 对端属于网关就绪端点，并核对随机路由标识、独立的网关标记和对应集群策略，核验结果最多缓存 10 秒。转发头和请求体不用于判定真实 IP。
4. 首次注册先限于 dry-run 探针，收到匹配的拒绝挑战后再切为正式规则并复验。探针失败可点「重试核验」。正式规则采用 `failurePolicy: Fail`。限制的是匹配规则的请求，配额通过也不保证 GPU 调度成功。
5. 「重新探测」和默认每 60 秒一次的 GPU 维护周期核对已分配的入口、端点和控制面地址。发生配置冲突时保留端口，避免仍有监听的端口被分配给业务。管理员可从全局策略、组件状态和 GPU 配额面板检查结果。
6. 停用前先撤销依赖通用键准入的规格授权并等待生效。删除最后一个注册后回收路由、监听、证书授权、来源策略，最后释放端口。命名空间删除后的遗留入口由维护任务检查。保留仍在引用的端口。先完成停用和回收，再解除纳管、关闭自动主机端点或更换统一域名。

## 上线核验

- 先选一个测试命名空间，检查管理集群的策略、监听状态及目标集群的 Webhook 名称。检查不同 API Server 的调用和非允许来源对专用端口的访问，抽查已有 HTTP、HTTPS、Harbor 端口。核对网络路径、更高优先级策略和 Calico failsafe 配置。策略对象读回成功无法证明所有节点的数据面已同步。
- 使用未授权规格、超额申请和额度内请求做 dry-run，确认拒绝原因和允许结果。检查两个命名空间复用同一端口，停用其中一个后另一个仍通过。仅验证回调无需实际显卡，验证调度和 CUDA 要使用已纳管 GPU 节点。
- 单向 HTTPS 下，来源限制依赖网络隔离。应限制对 Gateway Service、网关 Pod、后端 Service 及其他业务路由的访问，避免不受信任的流量绕开入口。不要在普通应用入口暴露准入路径。Webhook URL 和 HTTPRoute 含不应公开的随机标识，访问日志和排障材料应脱敏。此方案不提供 API Server 客户端证书级的身份保证。

可查阅 [Calico 节点保护](https://docs.tigera.io/calico/latest/network-policy/hosts/kubernetes-nodes)、[preDNAT 行为](https://docs.tigera.io/calico/latest/reference/host-endpoints/pre-dnat) 和 [Kubernetes 准入 Webhook](https://kubernetes.io/docs/reference/access-authn-authz/extensible-admission-controllers/)。
