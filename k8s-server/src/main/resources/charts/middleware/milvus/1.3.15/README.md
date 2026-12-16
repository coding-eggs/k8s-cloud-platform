# Milvus Operator 1.3.15

内置 [官方 Chart 发布包](https://github.com/zilliztech/milvus-operator/releases/download/milvus-operator-1.3.15/milvus-operator-1.3.15.tgz) 的原始内容，目录名统一为 `chart/`。发布包 SHA-256 为 `d6fc4ca105ddccd13b1a5ecd68c8bcbf0c65821373d154501b2eabf6cd81492e`。

| 配置 | 平台取值 |
| --- | --- |
| Operator 镜像 | `milvusdb/milvus-operator:v1.3.15` |
| Helm release | `platform-middleware-milvus`，命名空间 `platform-middleware-system` |
| 安装参数 | `installCRDs: true`、`enableWebhook: false`，禁用内置 cert-manager |
| 实例镜像 | 平台显式设置 `spec.components.image`，默认仍为 `milvusdb/milvus:v2.6.25`。上游 Operator 的默认值为 `v2.6.27`。 |

## 从 1.3.12 升级

[官方修复 #600](https://github.com/zilliztech/milvus-operator/pull/600) 让 CRD 转换跟随 Webhook 开关。关闭时，`milvuses.milvus.io` 使用 `None` 并仅提供 `v1beta1`，不再依赖转换 Service 或 CA 注入。独立资源 `MilvusCluster` 仍使用 `v1alpha1`。

1. 升级前检查 `kubectl get crd milvuses.milvus.io -o jsonpath='{.status.storedVersions}'`。如仍包含 `v1alpha1`，先完成存储版本迁移。确认旧客户端已改用 `Milvus/v1beta1`。
2. 使用平台 Harbor 时，先通过 `scripts/harbor-replication.py` 同步 `docker.io/milvusdb/milvus-operator:v1.3.15`。发布新版 `k8s-server` 后，进入「中间件 → Operator → Milvus → 升级」，对原 release 执行原地升级。不要卸载 release 或删除 CRD。
3. 核验 Operator 就绪、镜像标签为 `v1.3.15`，并确认 `kubectl get milvuses.v1beta1.milvus.io -A` 中已有实例仍然健康。检查 `milvuses.milvus.io` 的转换策略为 `None`，不再包含 Webhook 服务引用，API Server 日志中不再出现 Milvus 转换错误。旧版 Milvus API 不再提供是预期行为。
