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

## 复用宿主机 Toolkit 时检查 CDI 路径

GPUCluster 不负责部署 Toolkit。节点维护方需预装兼容的 NVIDIA Container Toolkit，配置支持 CDI 的容器运行时。新增工作节点流程识别 WSL 并写入跳过标签，不能代替设备驱动注册。测试前检查 /dev/dxg、宿主机生成的 CDI 设备名及 hook 路径。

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

只读 API 探测不能确认各组件实际的特性开关，也不能确认容器内可计算。查看节点管理中的 CUDA 验收记录，分别核对厂商矩阵与实测结果。消费卡和 WSL 的结果限于实际样本。

[固定版本、离线渲染与镜像](v26.7.3/README.md) · [发布与验收](../../../../../../../docs/superpowers/plans/2026-12-10-nvidia-gpu-management.md)
