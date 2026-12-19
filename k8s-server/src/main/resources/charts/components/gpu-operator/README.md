# NVIDIA GPU Operator 组件

## 选择安装策略

平台只提供 DRA 整卡分配。安装页应显示 GPUCluster、DRA 驱动版本、集群 API 探测结果、驱动与 NFD 的维护方、镜像来源和安装阻塞原因。Helm release 为 `platform-gpu-operator`，命名空间为 `gpu-operator`。

[NVIDIA 26.7 官方安装说明](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/dra-intro-install.html)将 GPUCluster 标记为实验性。使用全新集群安装，或升级已有同模式 release。发现 ClusterPolicy 时停止安装。官方不支持从现有 ClusterPolicy 或独立 DRA Helm release 原地转换。不要把修改 Helm 开关当作转换步骤。

| 现场情况 | 操作 |
| --- | --- |
| 全新集群 | 确认 Kubernetes 1.36+、DRA API 和 DRAExtendedResource。准备节点运行时、特权命名空间与组件权限。安装后检查 GPUCluster 及 ResourceSlice |
| 无 GPU 的节点 | 可以运行控制组件或 NFD，无可分配整卡时目录不显示供给 |
| 有 Linux GPU，需容器驱动 | 开启「由 Operator 部署驱动」，通过 NVIDIADriver 管理。核对系统、内核、驱动镜像和节点标签。需安装驱动的节点应使用一致的系统镜像基线 |
| 已有宿主驱动 | 全部预装时可关闭驱动开关。混合环境按节点确认驱动归属并排除不需要安装的节点 |
| 已有 NFD | 复用已探测到的外部 NFD。升级时若随附 NFD 仍服务于集群，请先迁移发现能力 |
| 已有外部 DRA | 核实来源后记录复用。平台不覆盖外部 release 或修改其控制器 |
| WSL2 单卡测试 | 保留 Windows 驱动和 WSL 宿主 Toolkit，在注册时跳过 Linux 驱动，使用[隔离测试工具](../../../../../../../tools/wsl-dra/README.md)。临时驱动仅为指定测试空间提供设备 |

## CDI 与宿主机 Toolkit

GPUCluster 不部署完整的 NVIDIA Container Toolkit。节点的容器运行时需要支持并启用 CDI。官方 DRA 驱动 v0.5.1 默认从镜像中[复制 nvidia-cdi-hook 到节点](https://github.com/kubernetes-sigs/dra-driver-nvidia-gpu/blob/v0.5.1/cmd/gpu-kubelet-plugin/main.go)，并[生成设备的 CDI 配置](https://github.com/kubernetes-sigs/dra-driver-nvidia-gpu/blob/v0.5.1/cmd/gpu-kubelet-plugin/cdi.go)。默认路径下无需单独为此预装整套 Toolkit。显式指定宿主机 hook 路径时，该文件需已存在且可执行。

本项目的 WSL 临时驱动复用宿主机 Toolkit 生成的 CDI 配置。保留 Windows 驱动与 WSL 内的 Toolkit。以下检查仅用于该测试环境或主动复用宿主机 Toolkit 的节点。

```bash
nvidia-smi
nvidia-ctk cdi list
command -v nvidia-cdi-hook
```

## 安装后核对

```bash
kubectl get gpucluster gpu-cluster
kubectl get nvidiadrivers.nvidia.com
kubectl -n gpu-operator get pods -o wide
kubectl get resourceslices
kubectl get deviceclasses
```

## 安装条件自动预检

打开管理员组件页时读取预检结果，提交和执行 Helm 前再次检查。无需勾选确认。后台 CUDA 盘点不执行以下探测。

- 在已存在的 gpu-operator 命名空间中以 dryRun=All 模拟创建特权 Pod，不拉取镜像、不运行容器。命名空间尚未创建时显示待验证。明确的特权策略拒绝会阻止安装，模拟通过只代表当前探测请求获准。
- 从 API Server 和目标 GPU 节点 kubelet 的 metrics 读取 DRAExtendedResource。每次按节点名最多读取 8 个目标节点，单次指标请求超时 2 秒。明确关闭时阻止安装。无权限、未返回指标或未探测的节点显示未验证，无需为此授予额外的节点代理权限。
- 根据每个节点上报的 containerd 版本推断 CDI 能力。1.6 及更早的 1.x 不支持 CDI，只有目标 GPU 节点命中才阻止安装。1.7 默认关闭，2.0 至 2.3 默认开启，这两类版本均可修改配置。2.4 起移除了 enable_cdi 开关，CDI 始终开启。参见 [containerd 1.7 发布说明](https://github.com/containerd/containerd/releases/tag/v1.7.0)和[配置变更记录](https://github.com/containerd/containerd/blob/main/RELEASES.md)。
- 运行时版本判定覆盖所有节点，独立于 kubelet 指标探测数量限制。CRI-O、预发布版本或无法识别的版本标为未知。预检不登录主机，不能确认可配置项的实际值、设备文件或宿主机 hook 是否可用。安装后查看节点管理中的 CUDA 验收记录，分别核对厂商矩阵与实测结果。消费卡和 WSL 的结果限于实际样本。

[固定版本、离线渲染与镜像](v26.7.3/README.md) · [发布与验收](../../../../../../../docs/superpowers/plans/2026-12-10-nvidia-gpu-management.md)
