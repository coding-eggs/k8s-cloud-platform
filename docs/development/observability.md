# 指标、日志、链路和告警

排查一次请求时，先固定集群、命名空间、服务和时间窗口。用指标判断受影响的范围，再用日志和 Trace ID 检查具体请求。没有采样、数据源不可达、权限不足与查询结果为零应分别显示。

## 1. 数据源与范围

| 需要回答的问题 | 数据来源 | 首先检查 |
|---|---|---|
| 集群和租户还有多少可用资源 | 集群资源快照、命名空间配额、Thanos 时序 | 分配关系、采样时间、单位和缺失的配额项 |
| 哪条调用路径出现了异常 | Istio 指标、Tempo | 网关和 waypoint 的抓取目标、业务流量、采样及上下文传播 |
| 容器上次为什么重启 | Kubernetes Pod 日志 | Pod、容器名、重启记录和 previous 选项 |
| 已删除对象当时发生了什么 | 已采集的 Elasticsearch 日志、平台告警及审计记录 | 时间窗口、索引保留期和当时的对象标识 |
| 告警为什么没有通知 | 规则状态、Alertmanager 回调、告警事件与投递记录 | 按第 4 节分段检查，区分未触发、未入库和未投递 |

## 2. 指标与拓扑

- 集群概览先返回健康摘要、资源总量和存储状态，按需加载命名空间明细。租户概览按分配的集群和命名空间聚合，使用同一组采样结果计算总计、小计和缺额名单。核对采样时间，保留部分失败信息。未设配额不能按零配额处理，分配量也不能当成实时用量。
- Prometheus 经 [remote_write](../remote-write-prometheus-thanos.md) 写入 Thanos。先查目标集群的标签值，再逐层加入命名空间、Pod 和容器条件。CPU、内存、网络、磁盘的实际粒度取决于采样标签，缺少容器标签时不能把 Pod 的值复制给每个容器。
- ServiceMonitor 选择 Service，PodMonitor 直接选择 Pod。检查标签选择器和命名端口的作用对象。滚动升级后不应依赖旧版本的 `pod-template-hash`。改动 relabel 规则时区分抓取前的目标筛选与抓取后的样本过滤，参见[示例](../learning/prometheus-relabeling.md)。
- 网格中 L4 连接和字节来自 ztunnel，L7 请求、响应码和延迟来自网关或 waypoint。相同端点对同时有两层数据时只显示一条 L7 边，并附带字节速率。5xx 比例用错误请求数除以全部请求数。只有 L4 时不能推算错误率和 P95。
- 区分入口与内部调用的 reporter，避免重复计数。检查[网格采集对象](cluster-prerequisites.md#mesh-metrics)和[应用监控口径](application-monitoring.md)，再核对实际经过的代理。

## 3. 日志与链路

**实时日志**　先按工作负载定位 Pod，再按容器读取。聚合结果应保留 Pod 和容器来源，某个副本不可读时仍要区分其余副本的结果。`previous` 指同一 Pod 中该容器的上一次实例。Pod 已删除或日志被轮转时，需要转查历史索引。

**历史日志**　[日志查询服务](../../platform-api/src/main/java/com/coding/platformapi/logs/LogQueryService.java)读取 `otel-logs-YYYY.MM.DD` 索引。核对 `@timestamp`、`Body`、`TraceId`、`Resource.cluster.name` 和 `Resource.k8s.namespace.name`。跨天查询要覆盖两天的索引。平台连接由 `PLATFORM_ES_URL` 等配置提供。

**分布式追踪**　核对 Collector 导出、`TEMPO_QUERY_URL` 和业务服务的 `traceparent` 透传。先用同一请求的 Trace ID 验证跨服务关联，再按服务、耗时、错误和时间段查询。日志中缺少 Trace ID 时，先核对应用是否写入关联字段。

[链路查询服务](../../platform-api/src/main/java/com/coding/platformapi/trace/TraceService.java)按租户当前有效的分配限制查询，进入租户视图的管理员也受此限制。查询列表和候选服务时，先与所选集群和命名空间取交集，交集为空就直接返回空列表。每条 TraceQL 都保留集群、空间和分配 ID 的对应关系。摘要只显示匹配的 Span。按 ID 获取详情时，平台过滤掉租户无权访问的 Span，全部不可见时按链路不存在处理。

[Tempo 客户端](../../platform-api/src/main/java/com/coding/platformapi/trace/TempoTraceClient.java)按完整 TraceQL 的 UTF-8 字节数分批，每批最多 1000 字节，计入转义和 `select`。单个分配先查服务标签，标签为空时再查匹配的 Span。同一批包含多个分配时直接从匹配的 Span 提取候选，避免标签接口把其他空间的服务混入。补查和多分配查询每批最多检索 200 条链路，低频服务可能未出现在下拉框，可手动输入服务名查询。

## 4. 从告警规则到通知

1. **规则**　创建或修改 PrometheusRule 时，平台用规则所在命名空间覆盖告警规则的 `labels.namespace`，用于确认通知归属。记录规则不产生告警，不附加该标签。通过集群外部工具直接写入的规则可能带有自填标签，不能单凭该字段授予查询权限。新规则需要等待 Prometheus 加载，运行状态查询失败不能阻断规则管理。
2. **回调**　按[集群侧前提 §1.8](cluster-prerequisites.md)核对接收地址、认证和恢复事件。已触发但平台无记录时，先查看 Alertmanager 的路由、分组和回调结果。
3. **事件**　[接收服务](../../platform-api/src/main/java/com/coding/platformapi/services/AlertIngestService.java)以 `cluster_id + fingerprint + starts_at` 标识一次告警。重复推送更新同一事件，新一轮触发使用新的开始时间。区分告警本身的 firing / resolved 和人员认领、处理记录。
4. **渠道**　规则绑定的渠道必须启用、属于同一租户或可全局使用。不可用时回落默认渠道。没有可用渠道表示不投递，此时没有 FAILED 记录。已选中渠道但缺少收件人时查看失败原因。
5. **投递**　[投递服务](../../platform-api/src/main/java/com/coding/platformapi/services/AlertDispatchService.java)按事件、渠道和告警状态去重。重复 firing 不重复送达，resolved 可单独通知。当前最多发送 3 次（含首次），两次重试前分别等待 1 秒和 5 秒，检查 `platform_alert_delivery.last_error` 定位原因。

验收用独立测试渠道和可控规则。重复发送同一告警、发送恢复、再次触发，分别核对事件数和投递数。再用两个租户的同名空间检查日志、链路、事件详情和收件人范围。清理测试规则及渠道后回查绑定。

### 历史告警一直显示未恢复

先核对 Alertmanager 是否开启 `sendResolved`。收到恢复事件后，平台会保留该轮的恢复状态，迟到的同轮触发消息不能重新打开它。数据库写入或回查失败时回调返回 HTTP 503，允许重试。

[历史核对任务](../../platform-api/src/main/java/com/coding/platformapi/services/AlertRecoveryService.java)默认每两分钟运行一次。它只处理启用集群中开始时间和最后接收时间都已超过十分钟的触发记录，跳过 Watchdog 和平台自检。集群的 Prometheus 地址应指向评估这些规则的实例。任务通过 [Prometheus 规则接口](https://prometheus.io/docs/prometheus/latest/querying/api/#rules)核对同名规则及实例标签，保留仍在等待触发或正在触发的实例。连续两次独立评估都确认旧实例已消失，或确认同一指纹已有下一轮告警，才会更新旧记录。查询失败、规则缺失或异常、实例无法区分时，保留待查记录。

自动恢复保留原始接收时间和处理记录，不补发历史通知。缺少真实恢复时间时，结束时间使用确认时间或同一指纹下一轮的开始时间。后续收到真实恢复通知时会校正。列表和总览刷新后读取同一份状态。验收时请按集群和实例比对，别只比较总数。

如果同一集群汇入多套告警源，配置的 Prometheus 无法代表全部规则，请将 `platform.alert.recovery.enabled` 设为 `false` 关闭后台核对。Webhook 接收与恢复通知仍正常工作。
