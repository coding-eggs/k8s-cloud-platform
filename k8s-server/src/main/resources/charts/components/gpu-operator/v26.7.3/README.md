# NVIDIA GPU Operator v26.7.3

[平台组件安装说明](../README.md)采用 GPUCluster，固定 NVIDIA DRA Driver v0.5.1，关闭 ComputeDomains，按整卡调度。驱动开关控制 NVIDIADriver，自带发现组件为 NFD v0.20.1。上游包摘要记录在 provenance.yaml。平台补丁只增加 WSL2 规则与独立 DaemonSet，GPUCluster 继续引用上游驱动。直接执行原厂 Chart 默认值无法得到平台安装配置。

## 离线渲染

在此目录执行。为 Helm 提供 DeviceClass API 仅用于离线渲染，实际安装需要目标集群提供对应 API。

```bash
helm template platform-gpu-operator ./chart -n gpu-operator \
  --api-versions resource.k8s.io/v1/DeviceClass \
  --set clusterPolicy.deployCR=false \
  --set gpuCluster.deployCR=true \
  --set driver.nvidiaDriverCRD.enabled=true \
  --set driver.enabled=true \
  --set draDriver.computeDomains.enabled=false \
  --set nfd.enabled=true
```

检查输出中存在 GPUCluster/gpu-cluster，spec.draDriver 指向指定来源的 dra-driver-nvidia-gpu。driver.enabled 为 true 时检查 NVIDIADriver 和 Driver Manager。复用外部 NFD 时关闭 nfd.enabled。

[锁定摘要清单](harbor-images.json)供平台镜像页与同步脚本共用。基础 5 个（含 CUDA 验收镜像），完整 9 个，外部 NFD 可减 1 个。驱动镜像按操作系统选择。准备新系统前核对驱动标签与系统兼容性。

## 单卡 WSL2 兼容插件

安装或同版本升级时选择平台 Harbor。Chart 从 DRA 镜像仓库推断 Harbor 主机，在该主机的 platform 项目按摘要拉取兼容镜像。自定义 Helm 部署可以指定 `wslDra.registry=主机[:端口]`。没有 Harbor 主机或设置 `wslDra.enabled=false` 时不创建兼容资源。只选官方源时沿用上游行为。

1. NFD 的 NodeFeatureRule 从 kernel.version.full 匹配 microsoft-standard-WSL2，设置 `feature.node.kubernetes.io/platform-wsl2=true` 和 `nvidia.com/gpu.deploy.dra-driver=false`。复用外部 NFD 时需支持 NodeFeatureRule 并允许发布 nvidia.com 标签。无需修改 GPUCluster 中的镜像。
2. 独立 DaemonSet 同时要求上述两个标签、Linux amd64 和 NVIDIA GPU 线索。线索可以是已有 gpu.present 或 PCI 标签，也可以是扩容探针写入的 `platform.coding.com/gpu-discovery=wsl-dxg` 或原有 wsl-dxg-manual。无卡且无发现线索的节点不会运行兼容插件。直接加入的旧节点若缺少线索，应先在节点实查 /dev/dxg、nvidia-smi 和 CDI。
3. 保留 Windows 驱动与 WSL Toolkit。插件只读挂载 /usr/lib/wsl 和 /var/run/cdi，复用 GPUCluster 的 kubelet 插件 ServiceAccount。插件会检查内核、显卡数量、UUID 和宿主 CDI 设备。仅限单卡实验，无法隔离 Windows 应用对显卡的访问。
4. 两种插件都注册为 gpu.nvidia.com。原生 Linux 不会命中该规则。切回原版或卸载前，先释放 WSL 上的 GPU 申请，确认设备已下线再恢复分配。

```bash
kubectl get nodes -L feature.node.kubernetes.io/platform-wsl2,nvidia.com/gpu.deploy.dra-driver
kubectl -n gpu-operator get ds,pods -o wide
kubectl get gpuclusters.nvidia.com,resourceslices.resource.k8s.io
```

## 验收范围

离线 Helm 测试检查镜像引用、NVIDIA 对象、NFD 开关和控制器钩子。测试集群使用本 Chart 的 NFD 规则和兼容 DaemonSet 验证了 WSL2 单卡 CUDA、配额释放及 Operator 自检，详见 [WSL 实测记录](../../../../../../../../tools/wsl-dra/official/README.md)。原生 Linux 的实卡验收需使用该版本实际发布的 ResourceSlice 和平台生成的 DeviceClass。

[厂商 DRA 安装条件](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/dra-intro-install.html) · [支持矩阵](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/platform-support.html)
