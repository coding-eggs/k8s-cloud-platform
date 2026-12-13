# NVIDIA GPU Operator

组件中心使用固定的 Helm release `platform-gpu-operator` 和命名空间 `gpu-operator`。控制器协调集群级 `ClusterPolicy/cluster-policy`，Device Plugin 向 kubelet 注册整卡资源 `nvidia.com/gpu`。管理员可分别检查控制器就绪、副本镜像、已发现 GPU 的节点数和节点实际可分配资源。[v26.7.3 版本与兼容性](v26.7.3/README.md)

## 选择安装策略

**希望后续新增 Linux GPU 节点自动接管时，保留集群级驱动和 Toolkit 两个开关。** 仅在由宿主机维护的节点上跳过对应组件。新增节点仍需满足系统、驱动、运行时和镜像拉取条件。兼容节点加入后沿用现有 Operator，无需按型号或按节点重装。

平台采用整卡方案，启用 Device Plugin，设置 `mig.strategy=none` 和 `migManager.enabled=false`。NFD 发现硬件，GPU Feature Discovery（GFD）补充 GPU 特征，Device Plugin 向 kubelet 注册设备。DCGM Exporter 提供监控指标。平台分别记录这些组件的运行状态和 CUDA 验收结果。参见[本次测试集群记录](v26.7.3/README.md#测试集群现场记录)和 [NVIDIA 安装指南](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/getting-started.html)。

### 先看集群中已有的组件

| 预检结果 | 操作 |
|---|---|
| 没有 Operator、独立 Device Plugin 或外部 NFD | 启用随附 NFD。安装前核对 `gpu-operator` 命名空间允许特权 Pod。纯 CPU 集群也可以先安装。 |
| 已有外部 NFD | 确认其向目标节点发布 PCI 标签，设 `nfd.enabled=false` 复用，原维护方继续升级。 |
| 当前 NFD 随平台 release 安装 | 保持 `nfd.enabled=true`。关闭前先迁移发现服务。外部与随附 NFD 并存时，先解决来源冲突再升级。 |
| 云厂商或运维已安装 Operator、独立 Device Plugin，或已有外部 GPU 资源 | 核对设备注册来源，选择「记录复用」。若需平台接管，先分池迁移，避免同一资源重复注册。 |
| 探测权限不足、宿主机与 Operator 均显示在维护同一组件 | 补齐只读探测权限或核对节点上的实际维护方，重新预检。不要把未知状态当成未安装。 |

### 再按节点选择维护方

下表中的「开」「关」均指集群级 `driver.enabled` 和 `toolkit.enabled`。跳过驱动使用节点标签 `nvidia.com/gpu.deploy.driver=false`，跳过 Toolkit 使用 `nvidia.com/gpu.deploy.container-toolkit=false`。两个标签独立生效，值为小写字符串 `"false"`。

| 节点情况 | 驱动 | Toolkit | 节点处理与预期结果 |
|---|---|---|---|
| 已确认无 GPU，包括普通 Docker 控制面或工作节点 | 沿用集群策略 | 沿用集群策略 | 可运行 NFD 和控制组件。无需跳过标签，不下发 GPU 驱动、Toolkit 或设备插件。 |
| 新增兼容的 Linux/containerd GPU 节点，未预装 GPU 软件 | 开 | 开 | 先准备好 containerd 和对应 OS 驱动镜像。不加跳过标签，等待 NFD 发现、Operator 部署和设备上报。 |
| Linux 仅预装可用驱动 | 开 | 开 | 默认驱动初始化流程可识别预装驱动。明确由宿主机维护时可提前跳过该节点的驱动，Toolkit 仍由 Operator 配置。 |
| Linux 已配置宿主机 Toolkit 和运行时，其他池仍需自动配置 | 按驱动来源 | 开 | 先在预装节点跳过 Toolkit。若驱动也由宿主机维护，按需同时跳过驱动。未确认例外时，预检会阻止覆盖已识别的外部 Toolkit。 |
| 当前及以后所有 GPU 节点均按统一镜像预装 | 可关 | 可关 | 只关闭已由镜像完整提供的项目。关闭后新节点也须自行准备该项。后续要接入空白节点，先为预装节点设置对应跳过标签，再显式开启集群开关。 |
| Windows 宿主机有卡 | 不适用 | 不适用 | 当前平台的整卡接入流程面向 Linux 工作节点。Windows 本机负责维护 Windows 驱动，可用下述 WSL2 方案进行测试。 |
| WSL2 测试节点与普通 Linux 节点共存 | 开 | 开 | 仅 WSL 跳过两项。Windows 负责驱动，WSL 维护本机 Toolkit 和容器运行时。发现真实 GPU 后继续由 Operator 管理设备插件。 |
| GeForce 与数据中心卡混合 | 按节点基线 | 按节点基线 | 一套兼容的 Operator 可管理多个型号。核对驱动对各型号的覆盖范围，分别记录官方支持和对应配置的实测结果。 |

跳过标签只说明部署策略。宿主机维护证据包括 `pre-installed` 或管理员核实后设置的 `platform.node-restriction.kubernetes.io/gpu-driver-owner=host`、`platform.node-restriction.kubernetes.io/gpu-toolkit-owner=host`。若所有 GPU 节点都跳过，两项 Operator 就绪节点数均为 0 也符合预期，仍须核实设备上报和 CUDA 计算。

### Toolkit 预检和运行时

| 现场情况 | 平台处理 |
|---|---|
| 已确认全为无卡节点，或所有已知 GPU 节点都跳过 Toolkit | `AUTO` 保留 Chart 默认配置，不注入 containerd 路径。首次安装可保持开关开启，编辑或升级沿用上次保存值。 |
| 需要配置的节点统一使用 Linux/containerd | `CONTAINERD` 允许核对配置文件和 socket，开启 Toolkit 时才下发路径。 |
| 目标统一为 CRI-O，Operator 可正确选取运行时 | `CRIO` 使用 Chart 默认配置，核对发行版和 CDI，省略 containerd 路径。 |
| 目标混用 containerd 和 CRI-O，或跳过的 containerd GPU 节点仍影响 CRI-O 目标 | `HOST` 要求关闭统一配置，按池维护 Toolkit 或先统一运行时。[v26.7.3 的运行时选择逻辑](https://github.com/NVIDIA/gpu-operator/blob/v26.7.3/controllers/state_manager.go#L673-L710)会优先选择 containerd。 |
| 尚无 GPU 证据，仍有 Docker 或未知运行时节点待发现 | 暂时限制 Toolkit 自动配置。补齐 NFD 报告后重新探测。已有明确 GPU 目标时，无 GPU 证据的待发现节点不参与运行时选择。 |
| 已确认 GPU 节点使用 Docker | 该组合未列入 [26.7 运行时验证矩阵](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/platform-support.html#supported-container-runtimes)。平台阻止安装或升级，先迁移至兼容运行时或复用外部 GPU 能力。 |

若需要 Operator 部署驱动的 GPU 节点存在多个不同的 OS 镜像版本，平台会阻止统一部署。先统一系统基线，或为相应节点准备宿主机驱动。把多种 OS 的驱动镜像同步到 Harbor 只解决镜像可用性。

## WSL 与 Linux GPU 混合测试

1. 在 Windows 维护驱动，在 WSL 核验 `/dev/dxg`、本机 NVIDIA Container Toolkit 和 containerd 的设备注入。WSL 属于平台测试路径，官方兼容性另查支持矩阵。
2. 通过「节点管理 → 添加工作节点」下载新版 Kubespray 扩容包。在原控制机预览和执行 `--apply` 时，[扩容脚本](../../../../../../../platform-web/src/utils/clusterInstall/worker_inventory.py)均通过 Ansible 读取本批主机的 `uname -sr` 和 WSLInterop 标识。识别为 WSL 时，把两项跳过标签合入 `kubelet_custom_flags`，随 kubelet 首次注册生效。脚本保留原有注册参数和其他标签。探测失败、标签冲突或最终参数被覆盖时停止写入 inventory。
3. 旧扩容包或直接执行 `kubeadm join` 不经过该逻辑，需事先自行配置这两个首次注册标签。已入群的 WSL 节点应先核对现有标签。节点重建或发现标签发生变化后重新检查。组件安装、编辑和升级预检会提示已识别 WSL GPU 缺少的对应标签，无法拦截绕过扩容包的入群操作。
4. 扩容包不会安装 Toolkit，也不会声明机器有 GPU。仅当已在 WSL 验证真实显卡可用、两个跳过标签都生效、NFD 仍无法从 PCI 发现显卡时，才由管理员为该测试节点补充 `feature.node.kubernetes.io/pci-10de.present=true` 和来源标记 `platform.coding.com/gpu-discovery=wsl-dxg-manual`。普通 Linux 节点使用 NFD 自动发现。
5. 核对 WSL 上 Device Plugin、GFD 和验证器状态，确认没有驱动和 Toolkit Pod。后续新增普通 Linux GPU 节点时，分别核对其驱动、Toolkit、设备注册以及普通容器能否启动。

### 复用宿主机 Toolkit 时检查 CDI 路径

Operator 自带验证器和申请整卡的业务 Pod 可能使用不同的 CDI 规范。遇到 `BackoffLimitExceeded` 时，先查看验收 Pod 的 `Failed` 事件。若包含 `nvidia-cdi-hook: no such file or directory`，容器在启动阶段就已受阻。

1. 在目标节点核对设备插件生成的 `/var/run/cdi/k8s.device-plugin.nvidia.com-gpu.json` 中的 hook 路径。另一个文件 `/var/run/cdi/nvidia.yaml` 可以同时存在，仅核对后者不足以确认插件的路径可用。
2. 核实插件引用的文件存在且可执行。若插件指向 `/usr/local/nvidia/toolkit/nvidia-cdi-hook`，宿主机软件包只提供 `/usr/bin/nvidia-cdi-hook`，可由节点维护方在确认文件来源、目录权限和目标路径空闲后建立兼容软链接。不要覆盖现有文件或直接编辑自动生成的 CDI 规范。节点重建、Toolkit 升级或维护方变化后重新核对。
3. 在「集群组件 → CUDA 验收」重新验收，核实实际设备、计算结果和卡数回收。

新版扩容包在预览及 `--apply` 时只读核对这两个常见路径。带 `/dev/dxg` 的 WSL 若还没有插件规范，脚本会在默认路径不可执行时提醒后续检查。该提示不会阻止入群或改写主机文件。组件页只提供检查提示，Kubernetes 节点 API 无法直接确认文件状态。

## 如何判断接入结果

| 观察到的状态 | 下一步 |
|---|---|
| 控制器就绪，发现 0 台 GPU | 纯 CPU 集群可接受。预期有卡时检查 NFD Worker、NodeFeature 来源及 PCI 标签，WSL 另查上方流程。 |
| 已发现 GPU，未上报 `nvidia.com/gpu` | 查看目标节点的组件 Pod 和事件，核对跳过标签、驱动、Toolkit、运行时注入与 Device Plugin 注册。镜像拉取失败时先核对来源、对应 OS 标签和仓库权限。 |
| 已上报卡数，剩余为 0 | 对照节点可分配总量和 Pod 申请量。等待整卡释放，验收不抢占业务。 |
| Operator CUDA 验证器已成功 | 继续在「集群组件 → CUDA 验收」核对平台独立申请一张整卡的 Job。只有证据齐全、计算正确的当前配置才能标记为整卡验收通过。 |
| 平台验收受阻或超时 | 查看该次 Job、Pod 事件和归档日志，分别检查调度、镜像拉取、容器创建和设备注入。修复后重测，并确认验收卡已释放。 |

平台默认读取 `gpu-operator`、`node-feature-discovery`、`kube-system` 的 NFD 报告。若节点有 `platform.node-restriction.kubernetes.io/gpu-nfd-namespace`，只采信指定来源。报告缺失、不完整、相互冲突或 WSL 的 PCI 盘点未发现 GPU 时，保留待发现状态，避免误判无卡。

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
