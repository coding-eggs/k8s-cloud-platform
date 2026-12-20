# Longhorn 块存储

平台管理员在「集群详情 → 集群组件 → Longhorn 分布式块存储」按需操作。管理集群、业务集群均可用。发布平台代码、刷新组件清单都不会安装 Longhorn，也不会迁移已有 PVC。

## 部署准备

- 现有环境执行 [预检接口授权 SQL](../../platform-data/src/main/resources/db/migration/V2026_12_20_1__longhorn_preflight.sql)，新安装已包含在 `install.sql`。部署 `k8s-server`、`platform-api` 和 `platform-web`。安装、升级、卸载共用组件操作记录。
- 内置 [官方 Chart 1.12.2](https://github.com/longhorn/charts/releases/tag/longhorn-1.12.2)，包 SHA-256 为 `3514c3a802ec910b3e97698f0b816c038d66547e1bf3d1a4ebad44a9f5b8ac8a`。Chart 声明 Kubernetes 至少 1.25，实际平台版本和操作系统兼容性还需核对 [Longhorn 安装条件](https://longhorn.io/docs/1.12.2/deploy/install/)。使用 V1 数据引擎，未开启 V2 或 SPDK。
- 选择 Ready、允许调度且无硬污点的 Linux amd64 或 arm64 节点，不选 WSL。准备 `iscsiadm`，启动 `iscsid`，加载 `iscsi_tcp`，开启 kubelet 所在目录的共享挂载传播。RWX 还需 NFS 客户端。`longhorn-system` 需允许特权组件。
- 每台所选节点准备同一路径的独立、空白、可读写的 ext4 或 XFS 文件系统，例如 `/mnt/longhorn`。路径须在 `/mnt`、`/data` 或 `/srv` 下。配置开机挂载并确保先于 kubelet 启动。预检会排除根分区，无法判断不同分区是否共用底层物理盘或虚拟机宿主机，需另行核对故障域。

## 镜像同步

按[镜像运维手册](image-registry.md)设置 Harbor 地址和凭据。以下命令分别列出计划、仅同步缺失的标签、只读核对仓库。集群设置了额外的 Harbor 项目前缀时，三条命令均加 `--longhorn-project 项目名`。选官方源时节点需能访问 Docker Hub。

```powershell
python scripts/harbor-replication.py --longhorn --dry-run
python scripts/harbor-replication.py --longhorn --trigger
python scripts/harbor-replication.py --longhorn --verify
```

清单包含 Manager、UI、引擎、实例管理器、共享服务、备份镜像管理器、诊断工具、6 个 CSI 工具，以及节点检查使用的 BusyBox。按版本标签检查，未锁定摘要。平台通过 `global.imageRegistry` 改写组件与运行时创建的镜像。请确保节点能拉取目标项目中的镜像。

## 安装与升级

1. 选节点、路径、每卷副本数和磁盘预留比例。默认每卷 2 副本、预留 10%，至少选择两个节点。可选 1 至 3 副本，单副本无节点容灾。超配率为 100%，可用空间阈值为 25%。
2. 点击「检查所选节点」。每个节点会在 `kube-system` 启动短期检查 Pod，使用宿主 PID 视图，只读挂载工具目录和数据盘，不挂载服务账号令牌。60 秒超时，检查后请求删除。集群准入策略拒绝此 Pod 时检查会失败。平台不安装系统软件、不格式化磁盘。安装与升级会重新检查。
3. 提交后，平台写入节点标签 `platform.coding/longhorn=true` 和 `node.longhorn.io/create-default-disk=true`，并以同名平台注解记录磁盘路径。固定 release 为 `platform-longhorn`。Helm 完成后检查 StorageClass、每个节点的数据盘和 CSI 注册。失败时查看组件操作记录。若 Helm 已创建 release，保留现场供重试。
4. 新 PVC 显式选择 `longhorn`，文件系统为 ext4，支持扩容，回收策略为 `Retain`。原默认存储类保持不变。**使用这些卷的工作负载应设置节点选择器 `platform.coding/longhorn=true`**，因为只有所选节点运行 Longhorn CSI。未自动修改业务调度规则。
5. 「编辑」可添加已准备好的新节点或切换镜像源，保存时走 Helm 升级。平台有更新的内置版本时显示「升级」。不会接管外部 release、移除已有节点、移动数据或重写原存储类副本数。升级组件不等于升级已有卷的引擎，操作前请另行确认备份及[官方升级要求](https://longhorn.io/docs/1.12.2/deploy/upgrade/)。

## 卸载

先停止新建卷，迁移业务并确认数据可恢复。删除 PVC 后仍可能有保留的 PV 和底层卷。管理员明确处理依赖后，点击「卸载」并输入 `platform-longhorn`。

平台检查归属、所有命名空间的 PVC、PV、卷挂载、CSI 快照内容、Longhorn 卷、副本、快照、备份及孤立数据。检查失败或存在依赖时停止。通过后临时设置 `deleting-confirmation-flag`，再次检查并执行 [Helm 官方卸载钩子](https://longhorn.io/docs/1.12.2/deploy/uninstall/)。失败时尝试恢复确认开关，成功后清理平台添加的节点标记。平台不强删命名空间、主机目录或 finalizer。卸载后如需重装，请核对保留目录，勿将含旧数据的磁盘直接当成新盘。
