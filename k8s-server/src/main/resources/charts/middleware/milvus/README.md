# Milvus（中间件 code: `milvus`）

> **组件级 README（跨版本）**：平台怎么建实例、约定是什么、踩过哪些坑、加新版本要改哪里。
> 具体 chart 版本的事实（来源/CRD 清单/镜像）在 `1.3.12/README.md`。
> 设计文档：[中间件部署与验收](../../../../../../../docs/development/middleware-store.md)。

## 1. 概览

| 项 | 值 |
|---|---|
| 部署方式 | Operator（`milvus-operator`，`milvus.io/v1beta1`） |
| Operator chart | `1.3.12`，release `platform-middleware-milvus` → `platform-middleware-system` |
| 实例形态 | `STANDALONE`（1 个 Milvus Pod）/ `CLUSTER`（proxy/mixcoord/datanode/querynode/streamingnode） |
| 数据存储 | **外部对象存储**（平台 SeaweedFS 桶 / 用户自带 S3）；集群里不拉起 minio/silo |
| etcd | Operator 在租户命名空间拉起，1–3 节点（表单选择，创建后不可改） |
| 凭据 | **可选**（创建时勾「开启鉴权」）：用户名固定 `root`，口令平台生成，写在 `<实例名>-milvus-auth`（`username` / `password`）；对象存储 AK/SK 写在 `<实例名>-milvus-storage`（`accesskey` / `secretkey`） |
| 端口 | gRPC 19530；指标/健康 9091 |
| 业务指标 | 各组件自带 Prometheus（9091 `/metrics`），平台只建 Service + ServiceMonitor |

## 2. 平台约定（所有版本都适用）

- **实例名**：`mw-milvus-<8 位随机>`，即 `Milvus` CR 名；Service 名是 `<实例名>-milvus`；
- **受管标签**：CR 带 `platform.coding/managed-by=middleware` + `platform.coding/middleware-instance=<id>`；
- **PVC 标签**：etcd PVC 带 `platform.coding/middleware-instance`，
  删实例且 `keepPvc=false` 时平台按它回收（单节点**没有**本地数据盘 PVC，见 §4.6）；
- **资源**：Milvus 组件与 etcd **必须**写 requests + limits（租户命名空间有 quota）；
- **租户 RBAC**：模板需要 `milvus.io`（`V2026_10_25_8`）+ **重下发全部模板**；
- **状态**：Pod 选择器 `app.kubernetes.io/instance=<实例名>,app.kubernetes.io/name=milvus`。

## 3. 形态与 CR 对应

| 形态 | CR 要点 |
|---|---|
| `STANDALONE` | `mode: standalone`；**不写 `spec.persistence`**（v1beta1 CRD 没这个字段，见 §4.6）；数据与 WAL 都落对象存储 |
| `CLUSTER` | `mode: cluster` + `dependencies.msgStreamType: woodpecker`；`components.queryNode.replicas` 由表单控制，其余组件固定 1；不配 persistence（woodpecker 写对象存储） |

## 4. 坑（实施与真跑时核对）

1. **对象存储一律 external**：`storage.external=true`、`type=S3`、`endpoint` 只写 `host:port`（带 scheme 会被解析错端口）；
2. **TLS 写两处**：`dependencies.storage.ssl.enabled` + `config.minio.useSSL`；
3. **`spec.config` 是 `milvus.yaml` 的顶层**：bucket / TLS / `useVirtualHost` 都写在 `config.minio.*`，
   **不要**包一层 `config.milvus.*`（operator 直接把 `spec.config` 合并进 milvus.yaml）；
4. **SeaweedFS 用路径风格**：`config.minio.useVirtualHost=false`；
5. **etcd chart 默认不写 resources**：平台必须补，否则租户 quota 直接拒；
6. **`spec.persistence` 在 v1beta1 里不存在（2026-11-17 真集群确认）**：`milvuses.milvus.io` 的
   v1alpha1 有 `persistence`，但 storage version 是 v1beta1，它的 `spec` 只有
   `components / config / dependencies / hookConfig / mode`。写 `spec.persistence` 会被 API server
   按 schema 拒绝：`failed to create typed patch object … spec.persistence: field not declared in schema`。
   单节点也不需要本地盘 —— 2.6 的数据/WAL 都写对象存储，线上健康实例的 stored spec 里同样没有该字段。
   表单里的「本地数据盘」已同步去掉；要本地盘只能自己建 PVC 后用 `components.volumes` + `volumeMounts` 挂；
7. **鉴权（2026-10-26 新增）**：勾了「开启鉴权」才写 ——
   - `spec.config.common.security.authorizationEnabled: true`（非敏感，直接进 milvus.yaml）；
   - root 口令**不进 CR**：`spec.components.env` 里放 `COMMON_SECURITY_DEFAULTROOTPASSWORD`，
     值用 `valueFrom.secretKeyRef` 指向 `<实例名>-milvus-auth` 的 `password` 键。
     Milvus 的 env 覆盖规则是「转小写 + 去掉 `.` 和 `_`」（`pkg/config/env_source.go` + `base_table.go`），
     所以这个变量名等价于 `common.security.defaultRootPassword`；
   - 用户名不能自定义：Milvus 只在首次初始化时建 root（`common.security.superUsers` 另说），
     所以平台固定写 `root`，改密码要用 Milvus 客户端（`update_password`），平台不提供改密入口；
   - 关闭鉴权的实例与旧实例完全不受影响（不写 Secret、不写 env）；
8. **`installCRDs: true` 且 CRD 在 `templates/`**：手工卸载 release 会连 CRD 与全部实例一起删，平台不提供卸载入口；
9. **「平台对象存储」的判据是"装过"不是"健康"**：`ClusterComponentService.seaweedInstalled` 看的是本集群最新一条
   成功的组件安装记录。组件被卸载或挂掉时选项仍在，错误会推迟到建桶那一刻（报底层 S3 错误）；
   这是对象存储页共用的既有语义，平台侧没有做健康探测。
10. **平台桶的归属租户**：租户作用域统一取**顶栏**（资源上下文 store）。中间件三页都带 `meta.context: 'full'`，
   顶栏级联的 `ensureDefaults` 会把平台视图落到第一个可用租户；没有可用租户时表单禁用「平台对象存储」。
   实例台账的 `tenant_id` 保持请求值（管理员平台视图 = null）——**桶归租户、实例归平台**。
11. **改密码只能走 Milvus 接口**（2026-10-26）：改 CR 的 `defaultRootPassword`、改 Secret、重启 ——
    **都不会改密码**（`MetaTable.InitCredential` 查到 root 已存在就直接返回，那条配置只在首次初始化生效）。
    平台的「改密码」是：k8s-server 从 Secret 读旧口令 → `POST /v2/vectordb/users/update_password`
    （`http://<实例名>-milvus.<ns>.svc:19530`）→ 成功后再写回 Secret。
    ⚠️ 地址是集群内 Service，和 `SeaweedS3Service` 一样要求 **k8s-server 能连到目标集群的业务网段**
    （平台主集群满足；跨集群托管且网络不通时会在第一次尝试就报连接失败）。
12. **用户/角色管理没有开放**：Milvus 本身支持（RESTful `/v2/vectordb/users/{create,list,drop,grant_role}`、
    `/v2/vectordb/roles/*`），平台目前只提供 root 一个账号 + 改口令。要加用户得决定口令怎么发、
    权限怎么在 UI 上表达，属于下一批的事。
13. **REST 认证头必须是 `Basic`，不是 `Bearer`（2026-11-17 真集群实测）**：开鉴权的实例上，
    `Authorization: Bearer base64(root:口令)` 会被拒成 `401 {"code":1800,"message":"user hasn't authenticated"}`；
    `Basic base64(root:口令)` 或 `Bearer root:<明文口令>` 才是 200。平台的 `MilvusRest`（用户管理）与
    `MilvusPasswordClient`（改口令）都发 Basic。改口令**必须**带这个头 —— 只在 body 里给旧口令，
    Milvus 仍然先回 401。

## 5. 业务指标

- 9091 `/metrics`，所有组件都暴露；Service/Pod 选择器与状态判定一致；
- 指标定义在 platform-api `MiddlewareCatalog.MILVUS_METRICS`；
- 开启指标（编辑里）不重启 Pod。

## 6. 加一个新版本怎么做

**升级 Operator chart**：

1. `helm pull`/下载新 chart 到 `charts/middleware/milvus/<新版本>/chart/`，新建 `<新版本>/README.md`；
2. 改 `MiddlewareOperatorCatalog` 的 `chartVersion` 与 `helmValues.image.tag`；
3. 核对新 Operator 的默认 Milvus 版本（上游 `pkg/config/config.go`），必要时同步 platform-api 的版本清单与 `MilvusMiddlewareAdapter.DEFAULT_VERSION`；
4. 跑测试 → 真集群装一次 → 建单节点/集群各一个 → 看 9091 出数。

**升级 Milvus 版本**：改平台版本清单 + 适配器默认值；大版本（2.x → 3.x）先按官方兼容表在测试集群验证 CRD 字段。

## 用户管理（2026-10-26）

- 改 root 口令沿用 `MilvusPasswordClient`（`/v2/vectordb/users/update_password`）。
- 增删用户：`users/create` + `roles/grant_role`、`users/drop`（RESTful v2）。
- 角色**现查** `roles/list`：实测只有 `admin` / `public`，`public` 无任何权限所以不给选；
  只读/读写要自建角色 + 授 privilege，不在本批。
- 前提：实例创建时勾了「开启鉴权」（Secret `<实例名>-milvus-auth`）。
