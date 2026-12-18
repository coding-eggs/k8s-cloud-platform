# NVIDIA GPU Operator v26.7.3

[平台组件安装说明](../README.md)采用 GPUCluster，固定 NVIDIA DRA Driver v0.5.1，关闭 ComputeDomains，按整卡调度。驱动开关控制 NVIDIADriver，自带发现组件为 NFD v0.20.1。原厂 Chart 及来源信息保持原样。直接执行原厂 Chart 默认值无法得到平台安装配置。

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

[锁定摘要清单](harbor-images.json)供平台镜像页与同步脚本共用。基础 4 个，完整 8 个，外部 NFD 可减 1 个。驱动镜像按操作系统选择。准备新系统前核对驱动标签与系统兼容性。

## 验收范围

离线 Helm 测试检查镜像引用、NVIDIA 对象、NFD 开关和控制器钩子。测试集群的 WSL2 CUDA 结果使用单独的临时驱动，详见 [WSL 实测记录](../../../../../../../../tools/wsl-dra/README.md)。原生 Linux 的实卡验收需使用该版本实际发布的 ResourceSlice 和平台生成的 DeviceClass。

[厂商 DRA 安装条件](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/dra-intro-install.html) · [支持矩阵](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/platform-support.html)
