# external-gateway（Istio 组件的对外入口 release）

> **这是 chart 级 README（跨版本）**。本 chart 部署集群对外入口（Deployment + Service），
> release 名固定 `external-gateway` —— 集群对外拓扑、平台路由与 Telemetry 都按这个名字引用。
> 组件总文档见 [istio-base/README.md](../istio-base/README.md)；本次安装的版本见版本目录 `<version>/README.md`。

## 要点

平台安装或升级此 release 后，会为网关维护 `istio-system/istio-external-gateway` PodMonitor。采集规则以网关 Deployment 为属主，抓取 `http-envoy-prom` 端口的 `/stats/prometheus`。先安装 Istio 的集群会在平台安装 Prometheus 组件后补建该规则。

- chart **只建 Deployment + Service，不建 Gateway CR**；Gateway CR 由平台 SSA 下发并维护
  `spec.addresses` 绑定（否则 `Programmed=False / AddressNotUsable`）；
- 可编辑：`service.type` + 端口表（一行同时描述 Service 端口与 Gateway listener）；
- 入口名不能改（改了 = 换入口，路由与 Telemetry 全部指错）。

## 应用端口池（2026-11-08）

- 编辑表单里的「应用端口池」是一个范围（默认 `20000-20999`，最多 5000 个，都留空 = 停用），
  值存在 values 的 `platform.ingressPortPool`，下发 helm 前由平台展开成 `service.ports` 里的
  `pool-<端口>` 行（`nodePort = port`），`platform` 键不进 helm；
- **为什么要预声明**：ListenerSet 用了 Service 上没声明的端口，整个 Gateway 会变成
  `Programmed=False / AddressNotUsable`（实测）。所以应用只能用池里的端口；
- 启用时 Gateway 设 `allowedListeners`：只放行带 `ingress.platform.coding/ports=true` 标签的命名空间里的
  ListenerSet（每个命名空间一个 `platform-ingress`，由平台维护，租户不能自己建）；
- 校验：不能与端口表的 port / nodePort 重叠；缩小或停用时，新范围之外还有应用在用的端口会被拒并逐条列出；
- 端口数超过 1000 时表单提示：上线前核对 kube-proxy（本集群 ipvs）规则同步耗时。

## 应用发布时的网关 HTTPS

应用选择「基本 → 对外暴露 → 网关 HTTPS」后，使用本集群 Istio 组件配置的统一访问域名，每个服务独占一个应用端口池端口。已启用端口池的集群无需修改 Helm values，无需为应用在静态端口表重复添加 HTTPS 监听。本次功能沿用原端口表，无 SQL 迁移。

### 集群首次配置

- 确认网关支持 ListenerSet 与 ReferenceGrant。在 Istio 安装或编辑表单的「对外入口（external-gateway）」下方找到「应用网关 HTTPS 证书」。首次安装可选「暂不配置」，需要启用时再编辑组件。
- 统一访问域名默认 `ackcp.cloud`，请将其解析到目标网关。证书需覆盖所选域名，可引用 `istio-system` 中已有 TLS Secret，或在安全连接下导入、更新组件专用的 `ackcp-cloud-tls`。非本机 HTTP 管理端应引用已有 Secret，也可按[网关证书准备步骤](../../../../../../../docs/development/cert-manager.md#应用网关-https-的平台证书)用 kubectl 手动创建后引用。
- 组件配置只保留域名和 Secret 名称，PEM 不进入 Helm values。变更域名或 Secret 名称时，平台按命名空间自动重新同步已发布 HTTPS 应用的 ListenerSet 及引用授权。应用无需配置域名、选择证书或挂载 Secret。
- 只将同一信任范围的服务放在该域名下。[Cookie 不按端口隔离](https://www.rfc-editor.org/rfc/rfc6265.html#section-8.5)，不同端口的服务可能收到同一个会话 Cookie。

### 发布与回收

以 `shop` 命名空间的订单服务为例，假设使用默认域名，端口池分配到 20003，服务本身在 8080 接收 HTTP。

1. 保存时仅预留端口，`protocol=HTTPS_R`。同命名空间其他应用同步 ListenerSet 时会跳过该预留行，修改已有监听的草稿也不会立刻切换协议。
2. 发布预检时，平台在 `shop/platform-ingress` 中同步 `p20003-https` 监听，父级为 `istio-system/external-gateway`。网关以 `hostname` 限制域名，以 `tls.mode=Terminate` 终止 TLS，`certificateRefs` 引用 `istio-system` 中选定的证书。
3. k8s-server 在 `istio-system` 自动维护 [ReferenceGrant](https://gateway-api.sigs.k8s.io/reference/api-spec/main/spec/#referencegrant)。`from` 指定来源命名空间 `shop` 和资源类型 `ListenerSet`，`to` 限定为此集群选定的 TLS Secret。授权按来源命名空间和资源类型生效，应让平台维护业务命名空间的 ListenerSet。
4. 工作负载就绪后，HTTPRoute 通过 `parentRefs.sectionName` 指向 `p20003-https`，由监听执行域名限制。HTTPRoute 按路径将 `https://ackcp.cloud:20003` 的匹配请求转发给订单服务。仅 HTTPS 可设置 `gatewayPathPrefix`，默认 `/`。例如 `/v1/orders` 按路径段匹配并原样转发，外部灰度的权重与 header 规则都受此前缀限制。
5. 回滚按快照恢复协议和前缀，HTTPS 继续使用平台当前证书。切回 HTTP 或 TCP 时沿用端口，监听名恢复为 `p20003`。`shop` 最后一个 HTTPS 监听移除后，平台撤销该命名空间的授权，保留统一证书。

排查时先确认网关 Service 存在 `pool-20003`，再检查对应 ReferenceGrant、监听的 `ResolvedRefs` 和 `Programmed`、路由绑定及实际请求。验收步骤见[应用发布](../../../../../../../docs/development/application-release.md)。
