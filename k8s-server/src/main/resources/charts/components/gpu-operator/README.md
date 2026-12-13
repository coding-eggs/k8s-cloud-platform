# NVIDIA GPU Operator

组件中心使用固定的 Helm release `platform-gpu-operator` 和命名空间 `gpu-operator`。控制器协调集群级 `ClusterPolicy/cluster-policy`，Device Plugin 向 kubelet 注册整卡资源 `nvidia.com/gpu`。管理员可分别检查控制器就绪、副本镜像、已发现 GPU 的节点数和节点实际可分配资源。[v26.7.3 版本与兼容性](v26.7.3/README.md)

## 选择安装策略

| 节点或集群现状 | 安装策略 |
|---|---|
| 新建 Linux/containerd GPU 池 | 允许 Operator 管理驱动及 Toolkit，启用 Device Plugin。启用 PSA 的集群须允许 `gpu-operator` 命名空间运行 privileged Pod。 |
| Linux/CRI-O GPU 池 | 核对所选系统、CRI-O 与 CDI 的兼容性。使用 Chart 默认的 Toolkit 配置，不传入 containerd 路径。 |
| 多种运行时共存，或待发现节点的运行时无法确认 | 由各池维护 Toolkit。平台禁用统一的 Toolkit 自动配置，升级时需显式关闭旧配置。已确认无 GPU 的节点不参与判断。 |
| Docker 节点 | Docker 未列入 [NVIDIA 26.7 运行时验证矩阵](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/platform-support.html#supported-container-runtimes)。硬件待发现时禁用 Toolkit 自动配置。确认 GPU 节点使用 Docker 后，平台限制 Helm 安装和升级，可复用已有的外部组件。 |
| 所有 GPU 节点有可用驱动 | 设 `driver.enabled=false`。若所有节点也已由宿主机维护 Toolkit、配置了可用的运行时集成，可另设 `toolkit.enabled=false`。 |
| 预装驱动的 GeForce 与需要安装驱动的 A100 共存 | 保持集群级 `driver.enabled=true`，由节点管理员在已核验宿主机驱动的节点上预先设置 `nvidia.com/gpu.deploy.driver=false`。Device Plugin 仍可由 Operator 管理。 |
| 已部署 NFD | 核对现有 NFD 正在向 GPU 节点发布 PCI 标签，再设 `nfd.enabled=false`。保留原 NFD 的升级责任。 |
| 已有外部 Operator 或独立 Device Plugin | 复用已有设备注册，保留其维护方。若准备迁移，先核对实际覆盖的节点、驱动与工作负载，分池迁移后再启用新插件。 |

这些 Helm 开关作用于整份 ClusterPolicy。节点是否已安装驱动或 Toolkit 需要核对宿主机或节点组件状态。基础发现使用 `feature.node.kubernetes.io/pci-10de.present=true`。安装后核对 ClusterPolicy、节点 Pod 和可分配资源，GPU 作业的 CUDA 结果另行记录。[NVIDIA 安装指南](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/getting-started.html)

## 镜像来源

新装默认选择平台 Harbor。先按[同步步骤](../../../../../../../docs/development/image-registry.md#同步-nvidia-gpu-operator)准备[对应版本的镜像](v26.7.3/harbor-images.json)，并核对目标节点能从该仓库拉取镜像。编辑或升级沿用已保存的镜像来源，缺少来源记录的旧快照沿用官方源。若选择官方或集群未配置平台仓库，节点需要能访问 `nvcr.io`，使用随附 NFD 时还需访问 `registry.k8s.io` 及其重定向地址。

平台通过 Helm values 覆盖各组件的 `repository` 及 `node-feature-discovery.image.repository`，保留上游 Chart 内容、镜像短名和版本。使用容器驱动时按目标节点 OS 准备驱动镜像，禁止给 WSL 部署 Linux 驱动。

## containerd 配置

Toolkit 可写入宿主机的 containerd 配置并通过 socket 触发 SIGHUP 重载。默认宿主机配置路径为 `/etc/containerd/config.toml`，socket 为 `/run/containerd/containerd.sock`。自定义路径按目标节点镜像核实后，通过 `toolkit.env` 中的 `CONTAINERD_CONFIG` 和 `CONTAINERD_SOCKET` 传递。两项均为宿主机绝对路径。若发行版区分配置模板与实际配置（如 MicroK8s），还要核对 `RUNTIME_CONFIG_SOURCE` 与实际 drop-in 目录。不同节点需要不同配置时，应先统一目标池配置或按节点基线预装 Toolkit。[运行时参数和发行版示例](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/getting-started.html#specifying-configuration-options-for-containerd)

## 升级与迁移

1. 保存原 Chart values、宿主机配置、驱动版本和节点工作负载记录。核对驱动或 Driver Manager 的变化，安排维护窗口。
2. 保留已选的驱动、Toolkit、NFD 策略与自定义路径。首次安装由 Helm 创建 CRD。升级使用上游 `operator.upgradeCRD=true` 的 pre-upgrade hook 和 `--disable-openapi-validation`。Job 需拉取控制器镜像并能更新集群级 CRD。
3. 核对控制器和 ClusterPolicy，再逐池核对驱动、Toolkit 与 Device Plugin Pod，以及节点的 `nvidia.com/gpu` 数量。变更宿主机配置的节点需同时验证 GPU 和普通容器能启动。若需恢复，按节点基线恢复驱动与运行时配置，并核验现有 CRD 与恢复后的控制器兼容。

平台使用默认 ClusterPolicy 整卡栈。若外部维护方采用实验性 GPUCluster/DRA，按其原流程管理 ComputeDomain CRD。[NVIDIA 升级指南](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/upgrade.html)
