# WSL2 单卡实验 · NVIDIA DRA v0.5.1 源码补丁

本目录用于隔离测试。基于 [上游 v0.5.1](https://github.com/NVIDIA/k8s-dra-driver-gpu/tree/v0.5.1) 编译 kubelet 插件。平台 Chart 在 Harbor 模式下自动选择兼容镜像。这是平台单卡实验，NVIDIA 未承诺支持该环境。上一级目录的独立测试驱动没有参与本次实验。

## 实测结果

Kubernetes v1.37.4、containerd 2.2.1、Windows 驱动 621.47、Toolkit 1.20.2。仅测试一台 WSL2 节点上可见一张 RTX 5090 D 的情况。

- 原版在补齐 WSL 库路径后仍因 NVML GetMinorNumber 返回 Not Supported 而退出。补丁仅在显式开启 WSL_SINGLE_GPU_TEST=1 时使用 WSL 路径，单卡缺少 Linux 次编号时以 gpu-0 作为逻辑名。设备的 UUID、产品、架构和显存均来自 NVML。
- 保留上游的 kubelet 注册、ResourceSlice 发布、Claim 处理和检查点。WSL 专用路径在发现和准备时校验内核、/dev/dxg、单卡数量和宿主 Toolkit 的 CDI 文件。准备时再次校验 UUID，返回 nvidia.com/gpu=all，跳过原生 NVML 生成的逐 Claim CDI 文件。
- kubelet 注册成功。gpu.nvidia.com 自动发布了 1 个 ResourceSlice，包含 1 个 Blackwell 设备，容量 32607 MiB。WSL 未提供 PCIe 根和 NUMA 属性。
- 测试 Pod 直接设置 limits 中的 deviceclass.resource.kubernetes.io/gpu.nvidia.com 为 1。调度器在 gpu-node1 上分配了设备，未在业务 Pod 中手工挂载显卡。项目 probe.cu 执行成功，CUDA 版本值 12040，可见显存 32579 MiB，UUID 匹配，计算校验和 98176。
- Pod 仍处于 Succeeded 时，自动创建的 Claim 已消失，requests.deviceclass.resource.kubernetes.io/gpu.nvidia.com 配额用量由 1/1 恢复到 0/1。随后使用 Chart 渲染的 NodeFeatureRule 和 DaemonSet 再次实测。GPUCluster 就绪，Operator 验证器通过，DCGM Exporter 启动，平台 CUDA 验收 Job 完成。没有验证所有监控指标、原生 Linux 实卡或多租户隔离。

## 复现编译

在 Linux 上准备 Go 1.26.12，并在本目录执行。使用上游 vendored 依赖。

```bash
set -eu
lab=$(mktemp -d)
curl -fsSL https://codeload.github.com/NVIDIA/k8s-dra-driver-gpu/tar.gz/refs/tags/v0.5.1 -o "$lab/src.tgz"
echo "891d411cbe1edfdf15b858c826c06064d4ab5b0eb320e7146056b45697242880  $lab/src.tgz" | sha256sum -c -
tar -xzf "$lab/src.tgz" --strip-components=1 -C "$lab"
patch -d "$lab" -p1 < v0.5.1-wsl.patch
cd "$lab"
go test -mod=vendor ./cmd/gpu-kubelet-plugin
go build -mod=vendor -trimpath -ldflags='-s -w' -o gpu-wsl-test ./cmd/gpu-kubelet-plugin
```

## 发布镜像

已发布 `harbor.ackcp.cloud/platform/dra-driver-nvidia-gpu:v0.5.1-wsl.1`，linux/amd64 清单摘要为 `sha256:565ecc839e8f56b796b4a0bf2df1f95f1e5cf1a1cff03d8f7fe63d50d30a562b`。Chart 固定使用该摘要，重新构建时应使用新标签并更新摘要。以下在包含编译产物的目录操作，保留原镜像中附带的 NVIDIA 工具。

```dockerfile
FROM nvcr.io/nvidia/dra-driver-nvidia-gpu:v0.5.1
COPY --chmod=0755 gpu-wsl-test /usr/local/bin/gpu-wsl-test
```

## 运行边界

测试镜像在原版 linux/amd64 镜像上追加 /usr/local/bin/gpu-wsl-test。仅对 WSL 节点使用独立标签。复用原插件的 ServiceAccount 和 kubelet 注册目录，将启动命令改为该文件的绝对路径。只读挂载 /usr/lib/wsl 到同一路径，设置 LD_LIBRARY_PATH=/usr/lib/wsl/lib:/lib/distroless/ 和 WSL_SINGLE_GPU_TEST=1。宿主需预先具有 /var/run/cdi/nvidia.yaml，包含唯一的 all 设备和 /dev/dxg。

同一节点不能同时运行两份 gpu.nvidia.com 插件。仅适用于隔离的整卡实验，无法限制 Windows 本机进程使用显卡。测试前确认没有业务 GPU 申请，暂停该节点的原驱动、验证器和 DCGM Exporter。结束时先释放测试 Claim，停掉测试插件，确认测试 ResourceSlice 已消失后再恢复原标签，避免管理 Pod 申请已下线的设备。
