# 单卡 WSL2 的 DRA 验收工具

本目录独立于平台服务和 GPU Operator Chart。只用于一张 NVIDIA GPU 的隔离 WSL2 测试环境。生产节点使用官方 NVIDIA DRA 驱动。Pod 直接通过 DeviceClass 扩展资源键申请整卡，ResourceQuota 按规格计量。驱动名和 DeviceClass 的硬件选择条件由测试环境提供。

## 工具如何工作

- `main.go` 使用 Kubernetes v0.35.7 的 kubeletplugin 库。启动及每次准备设备时检查 WSL2、`/dev/dxg`、CDI、GPU UUID、型号和显存。只接受当前测试命名空间、节点和设备的单个独占分配。
- `--print-slice` 根据 nvidia-smi 实况生成一份 ResourceSlice。测试脚本等 kubelet 确认注册后再创建它。插件只持有临时命名空间内读取 ResourceClaim 的短期凭据，无权写集群级资源。
- kubelet 请求准备设备时，插件返回宿主 Toolkit 生成的 `nvidia.com/gpu=all`。由 Kubernetes 根据容器的扩展资源请求自动生成 Claim。取消准备不删除宿主的 CDI 文件。测试脚本检查 Claim 自动消失、配额已用量恢复为 0，并确认已结束的 Pod 仍存在，之后才做清理。
- 测试用 DeviceClass 精确匹配现场的型号和实测容量。此选择条件用于锁定本次样本。生产目录需要按标称显存档位划分，避免不同驱动报告的可见显存差异导致同规格卡分裂。

## 运行条件

在独立 WSL2 Kubernetes 节点上执行。当前 kubeconfig 必须指向该节点所在的测试集群，并能创建和删除测试命名空间、DeviceClass、ResourceSlice 及测试用 RBAC、配额、Claim 和 Pod。脚本核对 machine-id，要求目标节点 Ready、可调度、无现有 DRA 设备、无旧的 NVIDIA GPU 容量。默认 kubelet 根目录为 `/var/lib/kubelet`。需要本机 root 权限、Python 3、kubectl、nvidia-smi、nvidia-ctk、支持 CDI 的容器运行时、resource.k8s.io/v1 和 DRAExtendedResource。

同一张卡只能由一个分配入口用于测试。如有另一个集群或 Windows 程序共享宿主 GPU，要另行确认没有并发任务。该工具无法隔离宿主应用，禁止多卡、MIG、共享和多租户生产使用。它不会安装、卸载或切换正式集群的 GPU 组件。

在仓库根目录、WSL 的 Linux 文件系统下运行。测试使用项目的 [CUDA 探针](../../k8s-server/src/main/resources/gpu-validation/probe.cu)。镜像按与平台相同的 amd64 摘要锁定，需事先放入该测试节点的 CRI 镜像缓存。脚本使用 Never 拉取策略。

```bash
cd tools/wsl-dra
go test ./...
go build -o /tmp/wsl-dra .
# 以下在具备测试上下文的 WSL root shell 内执行
export KUBECONFIG=/path/to/test-kubeconfig
NODE=dra-lab
python3 smoke.py --binary /tmp/wsl-dra --node "$NODE"
python3 smoke.py --binary /tmp/wsl-dra --node "$NODE" --run
```

第一条 Python 命令做只读预检。第二条创建随机名称的测试资源，退出前删除这些资源并停止临时插件。异常中断时按输出的 Run 名核对残留命名空间、同名 DeviceClass、带对应 `wsl-dra-test` 标签的 ResourceSlice 和插件进程。应先完成 Pod 与 Claim 清理，再停止插件。失去连接时清理可能失败，避免在遗留资源存在时重新发布同一设备。

## 真实集群验收记录

在 Kubernetes v1.37.4 的 gpu-node1 上实测，WSL2 单张 NVIDIA GeForce RTX 5090 D，CUDA 12040，实测 32579 MiB。测试使用临时驱动和独立命名空间。未申请 GPU 的对照 Pod 看不到 /dev/dxg。

申请键为 `deviceclass.resource.kubernetes.io/wsl-dra-69e918a0e8`，命名空间配额在键名前加 `requests.`，上限为 1。测试名称每次随机生成。四次 GPU Pod 均由调度器选择节点，CUDA 校验和均为 98176。

| 场景 | Kubernetes 实际结果 |
| --- | --- |
| 首次运行期间再申请一张 | 第一张使用量 1/1，第二个 Pod 被原生配额拒绝 |
| 成功退出 | Pod 仍保留，自动创建的 Claim 已删除，使用量 0/1 |
| 退出码 42 | Failed Pod 仍保留，Claim 已删除，使用量 0/1 |
| 运行中删除 | Pod 和 Claim 删除后使用量 0/1 |
| 再次申请 | CUDA 成功，配额再次自动释放 |

该记录覆盖 WSL 临时驱动与 Kubernetes 的资源申请和回收。官方 NVIDIA DRA 驱动、平台生成的 DeviceClass 和应用发布仍需单独验收。
