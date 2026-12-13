# Prometheus 与 Thanos 的多集群指标链路

## 平台部署方式

每个集群的 Prometheus 通过 `remote_write` 向 Thanos Receive 写入样本。按集群核对 `cluster_name` 标签，确认 Thanos Query 能查出目标集群的时间序列。遇到空图时，依次核对抓取目标、写入地址、标签和查询时间范围。

同集群可使用 `http://platform-thanos-receive.monitor.svc:10908/api/v1/receive`。跨集群需填写业务集群能访问的 Receive 地址。10902 用于 HTTP 和指标，写入端口为 10908。部署细节见 [Prometheus Operator](../k8s-server/src/main/resources/charts/components/prometheus-operator/README.md) 和 [Thanos](../k8s-server/src/main/resources/charts/components/thanos/README.md)。标签处理示例见 [Relabeling 笔记](learning/prometheus-relabeling.md)。

```mermaid
flowchart LR
  A["集群 A · Prometheus"] -->|remote_write| R["Thanos Receive"]
  B["集群 B · Prometheus"] -->|remote_write| R
  R -->|上传数据块| O["对象存储"]
  C["Compactor"] <-->|压缩与合并| O
  Q["Thanos Query"] -->|近期数据| R
  Q -->|历史数据| S["Store Gateway"]
  S -->|读取数据块| O
  P["平台 / Grafana"] -->|PromQL| Q
```

## 备选方式 · Sidecar

Sidecar 与 Prometheus 同 Pod 运行，将本地 TSDB 数据块上传到对象存储，并通过 Store API 提供近期数据。采用这种拓扑时，Query 还需要能访问各集群的 Sidecar。当前平台安装流程使用上面的 Receive 链路。

```mermaid
flowchart LR
  A["Prometheus 本地 TSDB"] --> B["同 Pod 的 Sidecar"]
  B -->|上传数据块| O["对象存储"]
  Q["Thanos Query"] -->|近期数据| B
  Q -->|历史数据| S["Store Gateway"]
  S -->|读取数据块| O
  P["平台 / Grafana"] -->|PromQL| Q
```
