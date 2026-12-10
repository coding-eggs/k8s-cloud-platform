# GPU 分规格配额账本运维

受管命名空间的 Pod 创建准入与后台对账共用一个数据库行锁。准入会核对命名空间 UID，通过 Kubernetes 一致性 LIST 读取 Pod，并逐规格合并存量用量和已批准、尚未观测到的预占。多规格请求必须整笔通过并提交数据库事务，Webhook 才会放行。数据库不可写或无法核对用量时，GPU 请求失败。

## 安装与升级

新库执行 [install.sql](../../../platform-data/src/main/resources/db/install.sql)。已有库按版本顺序执行[账本迁移](../../../platform-data/src/main/resources/db/migration/V2026_12_10_7__gpu_quota.sql)及[策略与权限迁移](../../../platform-data/src/main/resources/db/migration/V2026_12_10_8__gpu_quota_policy.sql)。所有 k8s-server 副本需连接同一事务数据库，使用支持行锁的 InnoDB。所有受管集群需要允许管理客户端读取 Namespace、Node 和受管命名空间的 Pod。

| 表 | 记录内容 |
| --- | --- |
| `platform_gpu_quota_scope` | 集群、命名空间名称、当前命名空间 UID、供准入使用的整组分规格上限与选择条件 |
| `platform_gpu_pod_claim` | 实际 Pod UID、最终名称、准入请求 UID、逐规格卡数、数据库预占时间及是否观测到 Pod。首次纳管前已存在的 Pod 没有准入请求 UID |
| `platform_gpu_quota_policy` | 管理员提交的期望额度、版本和应用状态。重试核对命名空间 UID 与策略版本，保留同步失败原因 |

## Pod 生命周期

- **Pending、Running、正在终止**的 Pod 按实际 UID 保持用量。只有 Succeeded、Failed 或先前已被观测的 UID 在完整 LIST 中消失，才释放相应记录。删除后同名重建会使用新 UID。
- **dry-run** 核对余额并返回判定，跳过账本写入。多个 API 服务副本重试同一准入请求时，校验请求 UID、实际 Pod UID 与卡数，避免重复扣额。
- **数据库事务失败**时，本次预占及同事务写入回滚。若数据库已提交而响应在途中丢失，账本会保留对应预占，直到对账确认归属或满足下述孤立回收条件。
- **命名空间重建**后，原额度按旧 UID 失效。新命名空间需要显式配置额度。Pod 的存储键含命名空间名称，旧请求的写入可能跨越同名重建。旧 UID 仍有未观测的预占时，账本会暂缓新 UID 的配置，直至确认该实际 Pod UID 已出现或旧请求已超过可信上界。
- **存量 Pod 无法归类**、用量与先前记录不一致、节点证据缺失或 LIST 不完整时，系统保留已有预占。先核对实际 Pod 的资源键、节点与规格，再重新对账。

## 已放行但未创建的 Pod

Webhook 返回允许后，API Server 仍可能等待其他准入检查、排队或持久化。某次 LIST 暂时缺少 Pod，无法证明该请求已结束。默认配置 `platform.gpu.quota.max-create-lifetime-ms=0` 会持续保留这类预占，即使服务已重启或已超过多个扫描周期。

若需要自动回收，集群运维须核实**从预占到请求再也不可能写入存储的最大时长**。上界须覆盖所有控制平面副本、代理队列、准入链、存储提交和已知时钟误差。单个 Webhook 的 `timeoutSeconds` 只约束那一次 Webhook 调用。需保持数据库时钟稳定，尤其要防止故障切换造成的时钟前跳。如果平台管理多个集群，请使用对所有集群都成立的保守上界；无法核实时保留默认值。

在所有 k8s-server 副本设置同一经核实的毫秒上界（Spring 配置键 `platform.gpu.quota.max-create-lifetime-ms`）。对账先读取共享数据库时间，之后才读取集群的一致性 Pod 列表。只有记录在 LIST 开始前已超过该上界、对应 Pod UID 仍未出现、命名空间 UID 双重校验一致时，才回收孤立预占。读取失败会保留记录，运维可在权限或集群连接修复后重试。

定时对账初始等待 `platform.gpu.quota.initial-delay-ms`（默认 30000），每轮间隔 `platform.gpu.quota.reconcile-ms`（默认 60000）。查询已纳管额度、调整目标和新 GPU 准入也会读取最新状态。遇到“额度不足”且 Pod 列表中没有相应对象时，可用以下只读查询核对预占和已观测记录，再检查相应请求的 API Server 审计与存储结果。

```sql
SELECT namespace_name, pod_name, pod_uid, request_uid, observed, reserved_at, amounts_json
FROM platform_gpu_pod_claim
WHERE cluster_id = ? AND namespace_name = ?
ORDER BY reserved_at;
```

在无法证明未完成的写入已经结束时，保持预占或先恢复 API Server 证据链。仅凭记录年龄手工删除预占可能让迟到的 Pod 与后续申请共用同一份余额。

## 本地验收记录

2026-12-10 在仓库根目录执行以下命令，`GpuQuotaLedgerTest` 共 9 个测试通过，失败、错误、跳过均为 0。

```powershell
mvn -o -pl k8s-server -am test '-Dtest=GpuQuotaLedgerTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

测试通过 MyBatis 和 H2 的 MySQL 兼容模式加载实际迁移 DDL。两个实例使用同一数据库，在同时争抢最后一张卡时只放行一个请求。其他用例覆盖多规格原子回滚、dry-run、重复回调、存量 Pod、终止中与终态 Pod、删除释放、Pod／命名空间同名重建、迟到写入、权限不足、落库失败、完整 LIST 和策略版本冲突。真实 MySQL、API Server 和 GPU 集群上的行为仍需现场验收。
