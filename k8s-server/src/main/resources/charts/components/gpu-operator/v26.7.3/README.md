# NVIDIA GPU Operator v26.7.3

Chart 与应用版本均为 `v26.7.3`。内嵌 `node-feature-discovery 0.20.1`，可从本地目录渲染；实际安装所需容器镜像仍需由节点拉取。NGC 官方 Helm 索引与下载包的 SHA-256 均为 `506898724dc23aa55bbc9cbe6f3e28d413c20867e76715e726b6fff6ef13d4c7`。[NGC 版本页](https://catalog.ngc.nvidia.com/orgs/nvidia/-/helm-charts/gpu-operator/v26.7.3) · [包来源](provenance.yaml)

## Harbor 镜像清单

[harbor-images.json](harbor-images.json) 与原厂 `chart/` 同级，供同步脚本和平台镜像清单共同读取。基础组件锁定 Operator、Device Plugin、DCGM Exporter 和随附 NFD，额外按部署策略选取 Toolkit 与驱动。平台仅在选择 Harbor 时注入仓库地址。上游驱动按 OS 拼接标签，参见 [NVIDIA 私有仓库部署说明](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/install-gpu-operator-air-gapped.html)。

升级 Chart 时同时更新脚本中的版本路径、精确镜像及多架构摘要，跑脚本测试和 `ChartImageRenderGuardTest`，核对控制器、NFD、ClusterPolicy 和 Helm 钩子在两种来源下的渲染结果。

## 支持条件

| 项目 | v26.7 系列官方矩阵与本平台范围 |
|---|---|
| GPU | x86 数据中心型号涵盖 A100、H100、L4、L40S 等。GeForce RTX 4090 未列入官方矩阵；可复用宿主机驱动接入，实际可用性以对应节点池的 CUDA 验收为准。 |
| OS 与 Kubernetes | 上游裸机／直通虚拟机表列出 Ubuntu 22.04、24.04、26.04 LTS 与 Kubernetes 1.33–1.37 等组合。RHEL 8/9 需逐项核对具体小版本、发行版及容器运行时。Chart 元数据的最低版本约束为 `>= 1.16.0-0`。 |
| Linux 内核 | 安装容器驱动时，宿主机运行内核必须适配目标驱动。以 Ubuntu 22.04 为例，上游列出 5.15、6.5、6.8，其中 6.8 仅限非预编译驱动容器。预编译镜像需覆盖实际内核和发行版。 |
| containerd | 官方验证表列出 containerd 2.0–2.4 搭配 Ubuntu 22.04、24.04、26.04 或 RHEL 8、9。本平台仅在目标节点统一使用 Linux/containerd 且启用 Toolkit 时下发 containerd 路径。 |
| CRI-O | 按官方矩阵核对发行版。平台使用 Chart 默认的 Toolkit 配置。Docker、混合运行时和待发现节点的处理见[运行时策略](../README.md#选择安装策略)。 |
| 默认组件 | 驱动 `595.91.07`，内核模块类型 `auto`，Toolkit `v1.20.2`，Device Plugin 和 GFD `v0.20.2`，NFD `0.20.1`。 |

矩阵核对日期为 2026-12-10。现场需对照同一物理节点的型号、OS、内核、Kubernetes、containerd 与所选驱动。[NVIDIA 26.7 支持矩阵](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/platform-support.html)

## 本平台验证记录

2026-12-10 使用 Helm 4.2.0、模拟 Kubernetes 1.35.0，核对解包后全部 58 个文件与官方包内容一致。离线验证结果如下。

| 配置 | 实际渲染结果 |
|---|---|
| 默认安装 | 共 36 个对象（含 8 个 CRD）。Deployment 为 `gpu-operator/gpu-operator`，容器 `gpu-operator` 的镜像为 `nvcr.io/nvidia/gpu-operator:v26.7.3`。 |
| 复用驱动、Toolkit、NFD | 将三项全局开关设为 false 后，渲染 17 个对象（含 5 个 GPU CRD），ClusterPolicy 保留 `devicePlugin.enabled=true`。 |
| 自定义 containerd 路径 | 两个绝对路径作为 `CONTAINERD_CONFIG` 和 `CONTAINERD_SOCKET` 出现在 `ClusterPolicy.spec.toolkit.env`。 |
| 升级模板 | 默认 pre-upgrade Job `gpu-operator-upgrade-crd` 处理 ClusterPolicy、NVIDIADriver、GPUCluster CRD，启用 NFD 时也处理其 CRD。 |

在本版本目录可复现默认渲染与客户端安装演练。自定义值也可传给这两条命令。

```shell
helm template platform-gpu-operator ./chart -n gpu-operator --kube-version 1.35.0 --include-crds
helm install platform-gpu-operator ./chart -n gpu-operator --dry-run=client
```

## 测试集群现场记录

**2026-12-13 复核。** 平台管理的 `v26.7.3` 控制器就绪 1/1，使用平台 Harbor。当前整卡方案的驱动、Toolkit、随附 NFD 和 Device Plugin 均已启用，MIG 策略为 `none`，MIG Manager 关闭。以下结果仅覆盖本次测试环境。

| 检查项 | 实际观察 | 结论 |
|---|---|---|
| 普通节点 | 三台 Docker 29.8.1 节点经 NFD 盘点无 GPU | 保留现有运行时。未验证 Docker GPU 节点。 |
| WSL2 测试节点 | `gpu-node1` 运行 containerd 2.2.1，复用 Windows 驱动 621.47 和 WSL 本机 Toolkit。两个跳过标签都是 `false`，未下发驱动或 Toolkit Pod。 | 集群开关保持开启。Operator 驱动和 Toolkit 就绪节点数均为 0，符合逐节点跳过策略。 |
| 发现与上报 | WSL 经核验后手动补充发现标签。NFD、GFD、Device Plugin v0.20.2、DCGM Exporter 和 Operator Validator 在运行。 | 发现 1 台，已上报 1 台。Exporter 的运行状态不代表监控采样已经验收。 |
| 设备容量 | GeForce RTX 5090 D，标称档位由管理员确认是 32 GB，节点报告 32607 MiB。整卡资源 `nvidia.com/gpu` 可分配 1，已申请 0，剩余 1。 | 数量为复核时的快照。该组合的测试结果不扩展到其他卡型，也不改变官方支持矩阵。 |
| Operator 自带 CUDA 验证器 | Pod 为 `Succeeded` | 该节点已通过 Operator 的 CUDA 检查。 |
| 平台独立整卡验收 | 第 3 次验收于 2026-12-13 15:29:51（北京时间）通过。Job 申请 1 张卡，识别到 RTX 5090 D，CUDA 运行时报告 32579 MiB，256 项逐一校验正确，校验和为 `98176`。 | `PASSED` 只覆盖该节点当前配置。验收 Pod 已自动清理，剩余 1 张。官方矩阵仍为未列出。 |

**受阻与复测。** 第 1 次验收因旧模板缺少 Pod 级运行用户而超时。第 2 次验收的 Pod 事件显示设备插件 CDI 规范指向 `/usr/local/nvidia/toolkit/nvidia-cdi-hook`，WSL 的 Toolkit 1.20.2 实际提供 `/usr/bin/nvidia-cdi-hook`。在该节点为插件路径创建指向宿主机文件的兼容软链接后，第 3 次验收通过。没有重启 containerd 或 kubelet。平台当前预检显示 `AUTO`，驱动和 Toolkit 集群开关均开启。

管理员可在「集群组件 → CUDA 验收」查看设备和计算证据。基础节点盘点的 `cuda` 字段仍返回 `NOT_RUN`，当前配置的验收结论以独立验收记录为准。

**扩容包验证范围。** 用本机 WSL2 的实际内核和 WSLInterop 标识完成探测，并用临时 YAML、INI inventory 和 Kubespray v2.32.0 模板验证两个标签进入 WSL 的 kubelet 首次注册参数，普通 Linux 样例保留原配置。现有 WSL 节点未重新入群。跨主机 SSH 扩容和新增标准 Linux GPU 节点的驱动、Toolkit 自动部署仍待实机验证。

**镜像准备。** 复核时按 `--gpu-operator --gpu-full` 检查 9 个锁定镜像，基础 4 项、Toolkit 和 Driver Manager 已齐，缺少驱动 `595.91.07` 的 Ubuntu 22.04、24.04、26.04 标签。扩容时按[镜像来源与检查步骤](../README.md#镜像来源)重新核对实际仓库。平台独立 CUDA 验收镜像另行准备。

[集群安装策略、特殊路径与升级步骤](../README.md)
