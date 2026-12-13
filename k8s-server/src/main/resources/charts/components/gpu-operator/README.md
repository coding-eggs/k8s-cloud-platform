# NVIDIA GPU Operator

组件中心使用固定的 Helm release `platform-gpu-operator` 和命名空间 `gpu-operator`。控制器协调集群级 `ClusterPolicy/cluster-policy`，Device Plugin 向 kubelet 注册整卡资源 `nvidia.com/gpu`。管理员可分别检查控制器就绪、副本镜像、已发现 GPU 的节点数和节点实际可分配资源。[v26.7.3 版本与兼容性](v26.7.3/README.md)

## 选择安装策略

| 节点或集群现状 | 安装策略 |
|---|---|
| 新建 Linux/containerd GPU 池 | 允许 Operator 管理驱动及 Toolkit，启用 Device Plugin。启用 PSA 的集群须允许 `gpu-operator` 命名空间运行 privileged Pod。 |
| Linux/CRI-O GPU 池 | 核对所选系统、CRI-O 与 CDI 的兼容性。使用 Chart 默认的 Toolkit 配置，不传入 containerd 路径。 |
| 当前仅有已跳过驱动和 Toolkit 的 WSL GPU 节点，后续扩容 Linux GPU 节点 | 保持两个集群开关开启。WSL 复用 Windows 驱动、本机 Toolkit 和运行时配置，继续运行 Device Plugin。见下方节点标签要求。 |
| 目标 GPU 节点的运行时无法统一 | 由各池维护 Toolkit。平台禁用统一的 Toolkit 自动配置，升级时需显式关闭旧配置。v26.7.3 在有 containerd GPU 节点时优先选择 containerd，即使该节点已跳过 Toolkit，此时仍需避免为其他 CRI-O GPU 节点开启自动配置。 |
| Docker 节点 | Docker 未列入 [NVIDIA 26.7 运行时验证矩阵](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/platform-support.html#supported-container-runtimes)。已确认无 GPU 的节点不参与判断。已发现 GPU 时，缺乏 GPU 证据的待发现 Docker 节点也不影响 Toolkit。确认 GPU 节点使用 Docker 后，平台限制 Helm 安装和升级，可复用已有的外部组件。 |
| 所有 GPU 节点（含未来新增节点）统一预装驱动 | 设 `driver.enabled=false`。若所有节点也已由宿主机维护 Toolkit、配置了可用的运行时集成，可另设 `toolkit.enabled=false`。 |
| 预装驱动的 GeForce 与需要安装驱动的 A100 共存 | 保持集群级 `driver.enabled=true`，由节点管理员在已核验宿主机驱动的节点上预先设置 `nvidia.com/gpu.deploy.driver=false`。Device Plugin 仍可由 Operator 管理。 |
| 已部署 NFD | 核对现有 NFD 正在向 GPU 节点发布 PCI 标签，再设 `nfd.enabled=false`。保留原 NFD 的升级责任。 |
| 已有外部 Operator 或独立 Device Plugin | 复用已有设备注册，保留其维护方。若准备迁移，先核对实际覆盖的节点、驱动与工作负载，分池迁移后再启用新插件。 |

这些 Helm 开关作用于整份 ClusterPolicy。节点是否已安装驱动或 Toolkit 需要核对宿主机或节点组件状态。基础发现使用 `feature.node.kubernetes.io/pci-10de.present=true`。安装后核对 ClusterPolicy、节点 Pod 和可分配资源，GPU 作业的 CUDA 结果另行记录。[NVIDIA 安装指南](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/getting-started.html)

## WSL 与 Linux GPU 混合测试

1. 在 Windows 维护驱动，在 WSL 核验 `/dev/dxg`、NVIDIA Container Toolkit 和 containerd 的 GPU 注入。仅在确认 WSL 能访问真实显卡后才开放 GPU 发现。该测试路径不代表 NVIDIA 官方支持 WSL 节点。
2. 通过「节点管理 → 添加工作节点」下载新版 Kubespray 扩容包。控制机在预览和 `--apply` 时通过 Ansible 读取新主机的 `uname -sr` 和 WSLInterop 标识。对 WSL 自动把 `nvidia.com/gpu.deploy.driver=false` 和 `nvidia.com/gpu.deploy.container-toolkit=false` 加到 kubelet 的首次注册参数。直接运行 `kubeadm join` 或使用旧包时，需自行在首次注册前配置这两个标签。若 NFD 无法从 PCI 发现已验证的 WSL 显卡，核对两个跳过标签后再补充 `feature.node.kubernetes.io/pci-10de.present=true` 和记录来源的 `platform.coding.com/gpu-discovery=wsl-dxg-manual`。普通 Linux GPU 节点依靠 NFD 自动发现。节点重建或发现标签变化后重新核对跳过标签。
3. 集群组件保留 `driver.enabled=true` 和 `toolkit.enabled=true`。对已识别的 WSL GPU，平台在安装或编辑时核对相应跳过标签，缺失时阻止提交并给出标签名称。预检只读取节点，无法拦截绕过平台直接加入集群的新节点。
4. 检查 WSL 上的 Device Plugin、GFD 和验证器，确认未运行驱动或 Toolkit DaemonSet 的 Pod。核对 `nvidia.com/gpu` 可分配数量，分别检查 Operator CUDA 验证器和平台整卡验收 Job。
5. 扩容前核对新节点 OS、内核、运行时、拉取权限和驱动镜像。标准路径的兼容 Linux/containerd GPU 节点由现有 Operator 自动管理，无需重装。新节点已有宿主机 Toolkit 时，应在发现前配置对应跳过标签。

平台默认从 `gpu-operator`、`node-feature-discovery`、`kube-system` 读取 NFD 的 NodeFeature 报告。若节点有 `platform.node-restriction.kubernetes.io/gpu-nfd-namespace` 标签，则只采信指定来源。报告缺失、不完整、相互冲突或 WSL 的 PCI 盘点未发现 GPU 时，单凭这些报告不能排除 GPU。

已确认无 GPU 或所有 GPU 节点明确跳过 Toolkit 时，平台使用 `AUTO`，不向 Chart 注入 containerd 路径。若尚无已知 GPU 且仍有节点待发现，平台保留运行时预检，Docker 或未知运行时会限制自动配置。升级沿用已保存的开关，原先关闭的开关需要显式开启。

## 镜像来源

新装默认选择平台 Harbor。先按[同步步骤](../../../../../../../docs/development/image-registry.md#同步-nvidia-gpu-operator)准备[对应版本的镜像](v26.7.3/harbor-images.json)，并核对目标节点能从该仓库拉取镜像。编辑或升级沿用已保存的镜像来源，缺少来源记录的旧快照沿用官方源。若选择官方或集群未配置平台仓库，节点需要能访问 `nvcr.io`，使用随附 NFD 时还需访问 `registry.k8s.io` 及其重定向地址。

运维机可执行 `python3 scripts/harbor-replication.py --gpu-operator --gpu-full --trigger` 补齐清单中的 9 个镜像，将 `--trigger` 换成 `--verify` 即可复核。此命令包含 3 个 Ubuntu 版本的驱动镜像。其他发行版需单独核实驱动来源。平台验收 Job 所用 CUDA 镜像另行准备。

平台通过 Helm values 覆盖各组件的 `repository` 及 `node-feature-discovery.image.repository`，保留上游 Chart 内容、镜像短名和版本。使用容器驱动时按目标节点 OS 准备驱动镜像，禁止给 WSL 部署 Linux 驱动。

## containerd 配置

Toolkit 可写入宿主机的 containerd 配置并通过 socket 触发 SIGHUP 重载。默认宿主机配置路径为 `/etc/containerd/config.toml`，socket 为 `/run/containerd/containerd.sock`。自定义路径按目标节点镜像核实后，通过 `toolkit.env` 中的 `CONTAINERD_CONFIG` 和 `CONTAINERD_SOCKET` 传递。两项均为宿主机绝对路径。若发行版区分配置模板与实际配置（如 MicroK8s），还要核对 `RUNTIME_CONFIG_SOURCE` 与实际 drop-in 目录。不同节点需要不同配置时，应先统一目标池配置或按节点基线预装 Toolkit。[运行时参数和发行版示例](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/getting-started.html#specifying-configuration-options-for-containerd)

## 升级与迁移

1. 保存原 Chart values、宿主机配置、驱动版本和节点工作负载记录。核对驱动或 Driver Manager 的变化，安排维护窗口。
2. 保留已选的驱动、Toolkit、NFD 策略与自定义路径。首次安装由 Helm 创建 CRD。升级使用上游 `operator.upgradeCRD=true` 的 pre-upgrade hook 和 `--disable-openapi-validation`。Job 需拉取控制器镜像并能更新集群级 CRD。
3. 核对控制器和 ClusterPolicy，再逐池核对驱动、Toolkit 与 Device Plugin Pod，以及节点的 `nvidia.com/gpu` 数量。变更宿主机配置的节点需同时验证 GPU 和普通容器能启动。若需恢复，按节点基线恢复驱动与运行时配置，并核验现有 CRD 与恢复后的控制器兼容。

平台使用默认 ClusterPolicy 整卡栈。若外部维护方采用实验性 GPUCluster/DRA，按其原流程管理 ComputeDomain CRD。[NVIDIA 升级指南](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/upgrade.html)
