# GPU 整卡管理设计与运行流程

> **新建集群建议**　Kubernetes **1.37.x**，GPU 工作节点使用 **Linux + containerd 2.4.x**，搭配支持目标显卡的 **NVIDIA 580 或更高版本驱动**。平台托管 NVIDIA GPU Operator，通过 DRA（动态资源分配）按型号和单卡显存档位申请整卡。原生 Linux 和单卡 WSL2 的准备方式分别见下文。

## 部署前置要求

以下检查以**每个实际承载 GPU 工作负载的目标集群**为单位。先核对控制面，再逐台核对计划使用 GPU 的节点。纯 CPU 节点无需安装 NVIDIA 驱动。平台可以先在无卡集群安装组件，待设备完成上报后才有可供申请的规格。

### 集群与组件版本

| 检查项 | 必须满足的条件 | 选型与现场记录 |
| --- | --- | --- |
| Kubernetes | 平台托管安装要求服务端 **1.36+**，且控制面与 GPU 节点 kubelet 均具备按扩展资源申请 DRA 设备的能力 | 建议 1.37.x。现场控制面和 kubelet 均为 1.37.4。仅升级 kubectl 或 API Server 无法证明节点已具备能力 |
| DRA API | `resource.k8s.io/v1` 必须同时提供 `deviceclasses`、`resourceslices` 和 `resourceclaims` | 版本达标但缺资源类型时，平台仍会阻止安装。安装前允许对象列表为空 |
| 直接申请设备 | `DRAExtendedResource` 可用，调度器支持 DRA，API Server 及 GPU 节点 kubelet 未关闭该能力 | 1.36 默认开启，处于 Beta。1.37 起为稳定特性。现有 1.36 集群需核对实际开关 |
| 配额执行 | 目标集群启用原生 ResourceQuota 准入与配额控制器，平台能读写目标空间的配额 | 验收时核对 `status.hard`、`status.used` 和超额拒绝。仅成功写入对象不足以证明配额生效 |
| NVIDIA 驱动 | 原生 Linux DRA 路径要求驱动 **580+**，版本还须支持实际 GPU、内核及业务 CUDA 镜像 | 可预装或通过 NVIDIADriver 部署。WSL2 使用 Windows 驱动，现场为 621.47 |
| 内置组件 | 本项目固定 GPU Operator `v26.7.3`、NVIDIA DRA Driver `v0.5.1`、随附 NFD `v0.20.1` | 对应当前 Chart 配方。外部 NFD 需核对发现能力和维护归属。升级版本应重新核对厂商矩阵和镜像摘要 |

**为何平台要求 1.36+**　[NVIDIA 26.7 的 DRA 安装说明](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/dra-intro-install.html)给出的基础起点为 Kubernetes 1.34.2。平台还要支持容器直接在 `limits` 声明 DeviceClass 扩展资源，统一将托管安装起点设为 1.36。即使 1.34 或 1.35 集群手动开启相关开关，也不满足平台版本检查。特性阶段参见 [Kubernetes 特性门控表](https://kubernetes.io/docs/reference/command-line-tools-reference/feature-gates/)。

### GPU 节点的容器运行时

kubelet 必须通过可用的 CRI v1 接口连接运行时，运行时必须支持并启用 CDI（容器设备接口）。CDI 负责将 DRA 准备好的设备与库注入容器。版本检查只能推断能力，最终还需验证设备声明、hook 和真实计算。

| 节点实际运行时 | 平台的 CDI 判断 | 部署处理 |
| --- | --- | --- |
| containerd 1.6 及更早的 1.x | 不支持，目标 GPU 节点会阻止托管安装 | 先升级运行时并确认 kubelet 已切换到新端点 |
| containerd 1.7 | 默认关闭，可配置 | 已有环境核实 `enable_cdi = true` 并做注入测试。此系列未列入下述 NVIDIA 26.7 验证范围 |
| containerd 2.0 至 2.3 | 默认开启，可被本机配置关闭 | 检查生效配置未禁用 CDI。现场 WSL2 GPU 节点为 2.2.1 |
| containerd 2.4 | CDI 始终开启，已移除 `enable_cdi` | 新建节点推荐使用此系列，无需添加旧开关。现场三台 Linux CPU 节点为 2.4.3 |
| containerd 后续 2.x | 当前平台按始终开启判断 | 超出已列出的验证范围时，另行核实目标版本与操作系统 |
| CRI-O | 平台允许探测，无法仅凭版本确认 CDI | 核对对应的操作系统支持、运行时配置和设备注入 |
| Docker / cri-dockerd | 目标 GPU 节点无法通过平台托管安装检查 | 将对应节点迁移到符合要求的运行时，核对 Node 上报的实际运行时 |
| 预发布或无法识别的版本 | CDI 能力未知 | 核实实际运行时与配置。无法识别运行时类型时还会触发类型检查 |

[NVIDIA 26.7 平台支持矩阵](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/platform-support.html)列出 **containerd 2.0 至 2.4**，需结合操作系统逐项核对。平台允许继续预检的范围可能更宽。2.4 的配置变化见 [containerd 发布与弃用说明](https://github.com/containerd/containerd/blob/main/RELEASES.md)。

### 硬件、权限与镜像

- **原生 Linux 节点**　选用与 GPU、驱动和内核兼容的系统。需要由 Operator 部署驱动的目标节点应统一 OS 镜像版本。当前 Harbor 清单预置 Ubuntu 22.04、24.04、26.04 的驱动镜像，其他系统需要另行核对镜像和支持矩阵。默认 DRA 路径由节点插件准备 CDI hook 和设备声明，无需仅为此预装整套 Toolkit。
- **WSL2 单卡实验**　使用 Linux amd64、Windows NVIDIA 驱动、WSL 内的 Toolkit 和可用的 CDI。要求存在 `/dev/dxg`、`/usr/lib/wsl/lib` 和 `/var/run/cdi/nvidia.yaml`，并且仅有一张可见 GPU。选择平台 Harbor，准备独立的兼容镜像。具体选择条件见第 03 节。
- **组件归属**　集群不得同时存在 ClusterPolicy 和 GPUCluster。已由外部 Operator 或独立 DRA 驱动管理的集群，应核实复用条件。平台不执行原地转换。复用外部 NFD 时，WSL 分流还需要支持 NodeFeatureRule，并允许发布所需的 NVIDIA 标签。
- **安装身份与准入**　平台需要跨命名空间读取组件和节点信息。安装预检通过 SelfSubjectAccessReview 核对创建和修改 Secret、Deployment、DeviceClass、CRD、ClusterRole 与 ClusterRoleBinding 的权限。若 `gpu-operator` 尚不存在，还需能创建命名空间。该空间需允许组件运行特权 Pod。权限预检只覆盖关键操作，实际安装仍受目标集群策略约束。
- **验收与发布**　平台需可在 `platform-gpu-validation` 执行并清理 Job、读取 Pod 与日志，在业务空间管理专用 ResourceQuota。目标节点需能分别取得组件、CUDA 验收和业务镜像。使用离线仓库时按[镜像准备手册](image-registry.md#同步-nvidia-gpu-operator)逐项核验。CUDA 验收镜像随 GPU Operator 同步。WSL 兼容镜像单独准备。

### 安装前只读自查

在指向目标集群的管理终端执行。确认服务端版本、三种 v1 资源和各节点实际使用的 kubelet 与运行时版本。指标检查沿用当前身份，查询失败或没有匹配行时记为未验证，无需为此单独放宽权限。

```bash
kubectl config current-context
kubectl version -o yaml
kubectl get nodes -o custom-columns='NODE:.metadata.name,KUBELET:.status.nodeInfo.kubeletVersion,RUNTIME:.status.nodeInfo.containerRuntimeVersion,OS:.status.nodeInfo.osImage,KERNEL:.status.nodeInfo.kernelVersion'
kubectl get --raw /apis/resource.k8s.io/v1 | python3 -c '
import json, sys
required = {"deviceclasses", "resourceslices", "resourceclaims"}
found = {r["name"] for r in json.load(sys.stdin)["resources"]}
print("Missing DRA APIs:", sorted(required - found))
sys.exit(0 if required <= found else 1)
'
kubectl get --raw /metrics | grep '^kubernetes_feature_enabled{.*name="DRAExtendedResource"'
```

应看到 `Missing DRA APIs: []`。指标值为 1 表示当前观测到的组件已开启，0 表示已关闭。上述请求仅查询 API Server，目标 GPU 节点的 kubelet 需另行核对。再在使用 containerd 的 GPU 节点上运行下列命令，按实际 kubelet 配置替换套接字路径。

```bash
sudo crictl --runtime-endpoint unix:///run/containerd/containerd.sock version
sudo containerd config dump | grep -E 'enable_cdi|cdi_spec_dirs|disabled_plugins'
```

确认 CRI 返回 `RuntimeName: containerd` 和 `RuntimeApiVersion: v1`。如果服务使用自定义配置文件，执行 `containerd config dump` 时也要指定该文件。2.4 没有 `enable_cdi` 输出符合预期。使用预装驱动的节点再执行 `nvidia-smi -L` 核对显卡，WSL2 还需运行 `nvidia-ctk cdi list` 核对 `nvidia.com/gpu=all`。等待 Operator 安装驱动的节点在驱动就绪后再查显卡。

## 01　架构与职责

平台把用户选中的 **型号、单卡显存档位和张数** 转成目标集群的资源声明。Kubernetes 在 Pod 创建时执行配额检查，在调度时选择具体设备，任务结束后回收申请。平台保留申请、审批、配置与验收记录，实际用量从目标集群读取。

> **贯穿全文的例子**　租户在 `movie` 命名空间申请 1 张 RTX 5090 D 32 GB，发布单副本工作负载 `testgpu`，在 `gpu-node1` 执行 CUDA。管理员可以沿着相同的规格 ID，核对目录、额度、Pod 和设备分配结果。

### 从设备上报到任务结束

| 环节 | 谁执行 | 产生的结果 |
| --- | --- | --- |
| ① 接入设备 | 管理员安装 GPU Operator，节点插件注册到 kubelet | 驱动通过 ResourceSlice 报告设备属性和容量 |
| ② 整理规格 | 平台读取目标集群设备，归并相同规格 | 节点管理页展示型号、单卡显存、供给节点和估算余量 |
| ③ 验证可用性 | 平台选择代表节点执行 CUDA Job | 记录实测配置、设备信息、计算结果和失败原因 |
| ④ 批准额度 | 管理员审批，平台向目标集群写入配置 | 集群级 DeviceClass 和命名空间级 ResourceQuota |
| ⑤ 提交需求 | 租户在应用或工作负载选择规格并填写张数 | Pod 模板包含规格标签、容器资源键和调度约束 |
| ⑥ 分配与运行 | Kubernetes 执行配额检查、生成 Claim、调度设备，kubelet 调用插件 | 容器运行时按 CDI 声明注入设备，应用执行 CUDA |
| ⑦ 回收与核对 | Kubernetes 回收自动申请，平台读取最新状态 | Claim 清理、配额用量更新、设备可再次分配 |

第 ③ 和第 ④ 步都可能触发创建 DeviceClass。验收与授权可以分别进行。**验收成功不会自动批准额度，审批成功也不代表设备已经通过 CUDA 验收。**

### 管理平台与目标集群的分工

| 位置 | 负责什么 | 判断结果时看哪里 |
| --- | --- | --- |
| platform-web | 组件表单、节点目录、申请和审批、发布配置、调度预览 | 用户选择的集群、命名空间、规格与张数 |
| platform-api | 校验平台权限，编排组件操作、命名空间申请和审批 | 申请单、审批记录、组件操作结果 |
| k8s-server 和 k8s-core | 读取节点和 DRA 对象，生成类别、写配额、校验发布、执行验收 | 目标集群的资源与事件、验收记录 |
| GPU Operator 与 NVIDIA DRA 驱动 | 维护 GPU 组件，发布设备，准备和释放设备 | GPUCluster、驱动 Pod、ResourceSlice、插件日志 |
| Kubernetes 与容器运行时 | 执行原生配额、设备调度、自动申请与容器注入 | ResourceQuota、ResourceClaim、Pod、控制器事件 |

每个业务集群独立维护设备、类别、额度和申请。两套集群里同名的 `movie` 分别审批、分别计量。管理平台通过已有集群连接操作目标集群。**业务 Pod 由所在集群的 API Server 执行配额检查，由该集群的调度器分配设备。** 管理平台短时不可用会影响新的平台操作和状态展示，已写入集群的规则继续由集群执行。

### 使用范围

- 仅支持 NVIDIA 节点本地独占整卡。单个 Pod 选一个规格，可以申请多张，同一 Pod 的卡须在同一节点满足。不同副本可分散到不同节点。
- 显存用于识别规格。两张 32 GB 卡不会自动合成一张 64 GB 卡。多卡程序自行处理计算和数据分布。
- 不提供按显存切分、时间共享、MIG、跨节点拼卡。WSL2 兼容构建只用于单卡实验。
- 租户通过平台受控发布入口使用 GPU。原生配额约束其中列出的资源键。若向租户开放任意 Pod、DeviceClass 或独立 Claim 写权限，需要另行核对授权边界。

## 02　管理员接入集群

### 平台自动预检如何判定

打开「集群组件 → NVIDIA GPU Operator」读取目标集群状态，提交安装和执行 Helm 前再次核对。第一个检查点是平台能否完整读取集群对象和确认安装权限，随后检查以下条件。

| 预检结果 | 平台行为 |
| --- | --- |
| 集群版本或 API 不满足、组件归属冲突、安装权限未通过 | 阻止安装，按预检说明处理后重新探测 |
| API Server 或目标 kubelet 明确关闭 DRAExtendedResource | 阻止按规格直接申请的安装流程 |
| 候选 GPU 节点运行时不支持 CDI 或驱动归属冲突 | 展示目标节点和原因。无卡节点不因缺少 GPU 能力单独阻塞 |
| 特权 Pod 被明确拒绝 | 阻止安装。在已存在的 gpu-operator 空间使用服务端 dry-run，不拉取镜像或启动容器 |
| 命名空间尚未创建、可选指标无权限或无数据 | 对相应项目显示待验证或未知。结合部署前自查和安装后验收确认 |

特性指标每次按节点名最多检查 8 个目标 kubelet，单次请求超时 2 秒。运行时版本判断覆盖全部节点。预检不登录主机，也不对实际硬件运行 CUDA，完整的现场检查见第 05 节。

### 安装与维护

当前平台托管配方为 GPU Operator `v26.7.3`、NVIDIA DRA Driver `v0.5.1`、随附 NFD `v0.20.1`。Helm release 为 `gpu-operator/platform-gpu-operator`。安装生成 `GPUCluster/gpu-cluster`，关闭 ComputeDomains。GPUCluster 是 Operator 读取的集群级配置对象。[当前内置 Chart](../../k8s-server/src/main/resources/charts/components/gpu-operator/v26.7.3/chart/values.yaml) 将此模式标为实验性，生产推广前应按目标硬件单独验收。

1. **选择镜像源。** 本次测试使用平台 Harbor。原生 Linux 节点使用官方驱动构建，WSL 兼容镜像按摘要从 Harbor 的 `platform` 项目拉取。
2. **确认驱动归属。** 原生 Linux 可由 Operator 通过 NVIDIADriver 部署。全部预装时可关闭部署。混合集群保持需要的全局能力，对外部维护的节点单独排除。
3. **确认 NFD 归属。** NFD 负责节点特征发现。已有外部实例时复用，并检查 NodeFeatureRule 和所需标签发布能力。无卡节点可运行 NFD 或控制组件，目录中不会产生虚假卡数。
4. **执行并检查。** 安装完成后依次看控制器就绪、GPUCluster 状态、目标节点插件注册、设备上报与 CUDA 结果。已有同模式平台 release 可编辑保存更新。同名外部 release 或冲突管理对象交由原维护方处理。
5. **更新前核对在用设备。** 涉及驱动、插件归属或节点维护时，先确认在用 Claim 与业务副本，安排释放或维护窗口。更新后核对设备重新上报，并按新配置复验。

## 03　节点如何选择插件

| 场景 | 驱动与运行时 | DRA 节点插件 |
| --- | --- | --- |
| 原生 Linux 有卡 | Linux 驱动按归属安装或复用。默认 DRA 路径由驱动提供 CDI hook 和设备配置 | GPUCluster 管理官方 NVIDIA DRA 插件 |
| 单卡 WSL2 测试 | 使用 Windows 驱动，WSL 内保留 Toolkit，复用宿主 CDI 声明 | 平台 Chart 创建独立的 WSL 兼容 DaemonSet |
| 无 GPU 的节点 | 可保留特征发现 | 不因检测到 Linux 或 WSL 内核而获得 GPU 容量 |

### 单卡 WSL2 的判定顺序

1. 使用平台扩容包时，探测脚本先识别 WSL 内核，在 kubelet 首次注册时写入跳过 Linux 驱动和 Toolkit 部署的标签。确认存在 `/dev/dxg` 且 `nvidia-smi` 只返回一个有效 GPU UUID 时，写入 `platform.coding.com/gpu-discovery=wsl-dxg` 作为发现线索。
2. NFD 依据 `kernel.version.full` 匹配 WSL2 内核。NodeFeatureRule 写入 `feature.node.kubernetes.io/platform-wsl2=true` 和 `nvidia.com/gpu.deploy.dra-driver=false`。官方插件要求后者为 true，因而不会选择该节点。
3. WSL DaemonSet 还要求 Linux、amd64 及 GPU 线索。可接受已有 GPU present、NVIDIA PCI 标签，或经核实的 WSL 发现标签。现场 `gpu-node1` 已有 `wsl-dxg-manual` 线索，实测覆盖了 NFD 分流，未单独证明新节点从零入群的全部步骤。
4. 插件启动及准备设备时核验内核、设备数量和宿主 CDI。文件 `/var/run/cdi/nvidia.yaml` 应包含唯一的 `all` 设备及 `/dev/dxg`。准备时复核 GPU UUID，通过 `nvidia.com/gpu=all` 注入设备。
5. 两种插件都注册为 `gpu.nvidia.com`。同一节点只应有一个插件提供此驱动。平台依据实际 ResourceSlice 计数，发现标签本身不给租户增加库存。

**[兼容构建的范围](../../tools/wsl-dra/official/README.md)**　平台 Harbor 模式下默认启用。镜像为 `harbor.ackcp.cloud/platform/dra-driver-nvidia-gpu:v0.5.1-wsl.1`，Chart 固定清单摘要。仅选官方源且未提供兼容仓库时不会创建这些 WSL 资源。多卡 WSL、Windows 进程与容器之间的显卡隔离、运行中热插拔恢复均不在本次验证范围内。

## 04　从 ResourceSlice 生成规格目录

### 怎样把一张卡归到正确的规格

1. **读取完整设备清单。** 按驱动和 DRA 设备池分组，选取最新代次。实际分片数必须与声明的 `resourceSliceCount` 相符，忽略正在删除的分片。同一设备池内按设备名去重。更新中清单不完整时不把零散设备计入新供给。
2. **筛选节点本地整卡。** 读取设备归属节点、类型、原始产品名及显存容量。跳过共享分配、计数器切分或属性不足的设备。仅有硬件发现线索时，节点可显示待上报。
3. **生成规格 ID。** 把产品名规范化，显存按 GiB 向上取整分档，保留实际容量。同型号同档跨节点汇总。同一节点可供给多个规格，分别展示。规范化后 ID 冲突时停止使用歧义映射。
4. **计算页面库存。** 目录按规格汇总供给节点。预估剩余结合已绑定、非终态 Pod 的资源申请计算。它是调度参考，无法替代调度器的实时设备分配结果。

以现场样本为例，DRA 报告 `32607 MiB`，高于 31 GiB 且不超过 32 GiB。平台显示 **32 GB 档**，规格 ID 为 `nvidia-geforce-rtx-5090-d-32gb`。CUDA 进程实际看到 `32579 MiB`，两者是不同位置报告的容量。用户按张申请，不能拆出其中 8 GB 单独申请。

### DeviceClass 如何只选中目标显卡

集群级 DeviceClass 描述可匹配的设备。平台在代表节点验收或配额落地时按需创建。同名对象须由 `platform-gpu` 管理且选择条件一致，发现冲突停止写入。下面是该规格的选择条件，格式为便于阅读的等价展开。

```yaml
apiVersion: resource.k8s.io/v1
kind: DeviceClass
metadata:
  name: nvidia-geforce-rtx-5090-d-32gb
  labels:
    app.kubernetes.io/managed-by: platform-gpu
spec:
  selectors:
    - cel:
        expression: >-
          device.driver == 'gpu.nvidia.com' &&
          device.attributes['gpu.nvidia.com'].type == 'gpu' &&
          device.attributes['gpu.nvidia.com'].productName == 'NVIDIA GeForce RTX 5090 D' &&
          device.capacity['gpu.nvidia.com'].memory.compareTo(quantity('31Gi')) > 0 &&
          device.capacity['gpu.nvidia.com'].memory.compareTo(quantity('32Gi')) <= 0
```

这里匹配设备本身，未写死节点名或平台节点池。后续有相同规格的健康设备加入，已有类别即可匹配。最终还需满足业务设置的节点条件。

### 从整卡规格目录核对 DeviceClass

在平台视图进入 **集群 → 节点管理 → 整卡规格目录**。目录合并节点上报的 GPU 和平台管理的 DeviceClass。最后一张卡移除后，已有的 DeviceClass 仍可查看详情和 YAML，无关的外部 DeviceClass 不会单独列出。节点离线不会触发自动删除，暂时缺卡也不会撤销已有配额。

| 类别状态 | 处理方式 |
| --- | --- |
| 正常 | 同名对象属于平台，且选择器与期望一致。是否有空闲卡还需查看节点和配额。 |
| 暂无对应设备 | 没有节点提供该规格，可分配数量为 0。先排查临时离线或驱动故障，只有永久退役时才需要手动清理。 |
| 设备状态未知 | 无法完整读取设备清单。检查 ResourceSlice 读取权限后刷新，此时不提供删除入口。 |
| 未创建 | 首次验收或授权前可能出现。点击「修复」可按当前规格补建该集群共享的 DeviceClass。 |
| 冲突 | 归属或配置不符，或对象正在删除。对照实际和期望 YAML 核实，平台不会覆盖。 |
| 未知 | 检查目标集群的连接和 DeviceClass 读取权限。无法确认缺失时不提供修复。 |

- **详情** 展示供给节点、命名空间配额、已绑定节点的非终态 Pod 及容器、期望 CEL 表达式。供给节点表示上报该规格的节点，可能已停止调度。关联命名空间取配额引用和容器请求的并集。一个空间可有多份配额，分别列出，不能直接相加。容器绑定按请求统计，不能据此判断 CUDA 实际利用率。
- **YAML** 按需查询实时对象，省略 managedFields。缺失时只显示期望清单。清单只读。节点和配额关联来自最近一次页面盘点，需要时刷新节点列表。
- **修复** 重新核对集群和规格，按实时设备生成选择器。只创建缺失对象，不修改 ResourceQuota、工作负载或现有同名对象。已存在且配置一致时安全返回。集群中其他命名空间也会使用同一对象。
- 已有环境执行 [DeviceClass 权限增量 SQL](../../platform-data/src/main/resources/db/migration/V2026_12_19_1__gpu_device_class.sql)，再更新 k8s-server、platform-api 和 platform-web。详情和补建均沿用 `platform:cluster:manage`。

### 手动清理已退役的 DeviceClass

在「整卡规格目录」找到「暂无对应设备」的规格，点击「清理」。平台按需查询目标集群，不在后台持续扫描。弹窗列出资源类型、命名空间、名称和阻止删除的原因。可以从命名空间进入配额页，也可以跳到已调度的 Pod 或上报设备的节点。

| 检查内容 | 阻止删除的情况 |
| --- | --- |
| 归属与配置 | 缺少平台管理标签、存在其他所有者、对象正在删除，或名称、型号、显存档位与平台生成的完整选择条件不符。 |
| ResourceSlice | 仍有对应设备上报，即使节点已不可调度。设备池最新一代切片未收齐时也需等待。 |
| ResourceQuota | 任何命名空间仍保留该规格的配额项，包括上限为 0 的项。检查包含扩展资源配额和按 DeviceClass 计数的[原生设备配额](https://kubernetes.io/docs/concepts/policy/resource-quotas/)。 |
| 工作负载 | 未结束的 Pod、PodTemplate、Deployment、StatefulSet、DaemonSet、ReplicaSet、ReplicationController、Job 或 CronJob 的模板仍引用该规格。副本数为 0 时也检查模板。 |
| 设备申领 | ResourceClaim 或 ResourceClaimTemplate 的设备请求引用该规格，包括备选请求。 |

「撤销配额」会把上限改成 0，保留禁止申请的约束。仍需这一限制时请保留 DeviceClass。平台不会为清理规格自动改动任何配额。若另行退役平台专用 ResourceQuota 中的条目，需同步维护受管键注解 `platform.coding.com/gpu-quota-keys` 和版本，不能只改 `spec.hard`。

解除依赖后点击「重新检查」。全部通过后才可点击「删除 DeviceClass」并确认。后端重新读取依赖，并以预检时的 UID 和 resourceVersion 为删除条件。同名对象被重建、发生修改或检查不完整时，请重新检查。删除操作记入审计日志。多种资源的读取与删除无法组成一个原子事务，退役期间请避免并发发布。集群外未发布的清单、草稿和第三方自定义控制器模板需要另行核对。

已有环境需执行[清理权限增量 SQL](../../platform-data/src/main/resources/db/migration/V2026_12_19_3__gpu_device_class_cleanup.sql)，并依次更新 `k8s-server`、`platform-api`、`platform-web`。检查和删除均使用 `platform:cluster:manage`。平台访问目标集群的凭据需能跨命名空间列出表内资源，并能读取和删除 DeviceClass。无需增加租户权限。

### 相关 Kubernetes 对象

| 类型 | 作用 |
| --- | --- |
| NVIDIA 自定义资源 `GPUCluster`、`NVIDIADriver` | 前者声明 DRA 组件配置。启用由 Operator 安装驱动时使用后者。WSL 节点沿用宿主机驱动。 |
| NFD 自定义资源 `NodeFeature`、`NodeFeatureRule` | 参与节点硬件发现与标签匹配，规则对象取决于 NFD 配置。 |
| 原生 DRA 资源 `ResourceSlice`、`DeviceClass`、`ResourceClaim` | 驱动上报设备、平台声明规格、调度器为 Pod 的 DRA 扩展资源申请生成设备申领。此流程无需用户创建 ResourceClaimTemplate。 |
| 其他原生资源 `ResourceQuota`、`Job`、`Pod` | 命名空间按规格限额，验收任务与业务 Pod 直接按张数申请。 |

## 05　自动执行 CUDA 验收

节点管理页同时显示厂商支持状态和平台实测状态。厂商矩阵未列出的消费卡仍可取得实测结果。当前发布选项按生效配额和已发现规格筛选，验收状态作为独立信息展示。

### 执行与归档

同一集群串行执行验收。某规格的 DeviceClass 同名冲突会将该次验收标为受阻，其他规格继续排队执行。已归档的任务若删除失败，平台继续按原 UID 重试清理。终止日志暂不可读时，平台保存判定证据，并在后续轮次按原 Job 和 Pod 身份补读。只有确认原 Job 已结束或消失、所属 Pod 均已结束或消失后才放行下一个任务。无法确认释放时继续等待。

1. k8s-server 的 `GpuValidationWorker` 默认启动 30 秒后调度，之后约每 60 秒触发一次。上一轮仍在运行就跳过重叠执行。各启用集群分别处理，某个集群失败可在后续轮次重试。这个任务管理验收，业务额度回收由 Kubernetes 处理。
2. 平台按节点池、规格、GPU 与 CPU 架构、驱动、Toolkit、插件、Operator、容器运行时、系统镜像、内核和集群版本等生成配置指纹。关键项不足时缩小到节点级。相同配置可复用代表节点结论，关键配置变化后按新指纹评估。
3. 从符合条件且有空闲卡的节点中选择代表节点。检查 Ready、可调度状态、架构、运行时、污点和整卡供给。卡正忙时等待，不抢占业务。调度器明确报告目标规格缺卡，或 DRA 分配失败且本轮确认原节点该规格已用满时，清理后可自动重选，最多重试三次。其他资源不足或多种限制并存时，先排查调度条件。
4. 在 `platform-gpu-validation` 创建临时 Job，按 CPU 架构固定 CUDA 镜像摘要，申请一张目标规格的卡。Job 会临时使用物理设备，验收用量属于验收命名空间。
5. 容器编译运行 `probe.cu`。检查可见设备数，读取 UUID、型号、显存和 CUDA 版本，分配显存并执行 256 个元素的计算。逐项验证 `3 × i + 1`，预期校验和为 `98176`。
6. 平台检查 Job 和 Pod 归属、实际节点、镜像摘要、退出状态及设备证据。归档结果、日志与时间，提交后再按原 UID 和资源版本清理临时对象。手动复测时重新核对配置与代表节点。

| 页面现象 | 含义 | 优先检查 |
| --- | --- | --- |
| 待验收、等待空闲卡 | 新配置尚无结果、暂无空闲卡、等待容器启动或等待 Job 确认结果 | 当前配置、Pod 状态、下轮盘点 |
| 验收中 | 探针容器已在目标节点开始运行 | 容器状态、开始时间 |
| 日志暂时无法归档 | 仍在补读原 Pod 的日志，本组暂不能复测 | 检查对原 Pod 和日志的读取权限及日志是否仍可用。原日志长期缺失时会保留记录，不会自动删除原任务或采信同名替换对象 |
| 验收受阻 | 环境或证据不足，暂时无法下计算结论 | Pod 事件、准入、镜像、CDI、hook、节点及对象身份 |
| 验收失败 | 已核验的探针以 41 退出，或目标设备返回的有效校验和不符 | 容器退出信息、驱动、计算日志和硬件 |
| 验收通过 | 当前代表样本完成计算并返回有效证据 | 核对时间、配置指纹及结论适用范围 |

## 06　命名空间申请与审批

### 每种规格最多能申请多少张

单个命名空间的目标上限不能超过整卡规格目录中该规格的集群可分配总量。只统计运行时受支持、已就绪且未暂停调度的节点，已在使用的卡也计入总量。不同规格分别计算，其他命名空间的配额不占用该上限。

例如集群有 2 张同规格显卡，命名空间 A 和 B 可各获批 2 张，任一空间申请 3 张都会被拒绝。若 A 正在使用两张，B 仍可获批，但其 Pod 需要等有空闲卡才能运行。

提交、审批、执行和管理员写入都会核对总量。容量下降后保留已有配额，页面提示超出当前总量。修改上限时需符合新总量，仍可撤销配额或按原上限修复 DeviceClass。

### 从申请单到集群生效

1. **租户选择规格。** 在命名空间新建或扩容申请中选择一个或多个不同规格，每行填写目标总张数。已有 1 张、希望增加 1 张，应填 2。重复规格、非正整数和未增加上限的扩容请求会被拒绝。
2. **平台保存申请。** 保存规格标识、型号、显存档、资源键、原上限、目标值、修订号和已有命名空间的身份。新空间在实际创建后获取 UID。
3. **审批时重新读取。** 核对目标集群、命名空间 UID、规格和资源键。空间已重建、原上限或修订号发生冲突时要求刷新。若实际上限已等于目标，则复核结果，避免重试时重复加额。
4. **写入集群。** 对涉及的规格确认 DeviceClass，合并更新目标空间的 `platform-gpu-spec-quota`。一个命名空间使用一个 GPU 专用配额对象管理多个规格。保留其他规格和独立 CPU、内存配额。
5. **确认生效。** 回读对象归属、UID、声明上限和状态。所有受管键的 `status.hard` 与目标一致且 `status.used` 已返回，才标记生效。等待期间不把未知用量显示为零。
6. **发布时再检查。** 页面只提供有正额度、已生效且当前能发现设备的规格。剩余额度可以为零，是否允许实际创建由目标集群判定。

### 配额生效后如何检查规格

资源额度和规格可用性单独判断。查询已授权规格、预览、渲染与发布时，平台会核对 DeviceClass 归属、删除状态和选择条件。只有供给匹配、类别有效且配额已生效的规格可用于新发布。查询异常、类别缺失或冲突不会抹掉原额度和已用量。

在命名空间的「GPU 分规格配额」中，管理员可点击「修复 DeviceClass」重建缺失的类别，原配额上限保持不变。遇到同名冲突时先核对对象归属和配置，平台不会覆盖其他对象。尚未首次授权的规格允许在写入额度时创建类别。

### 一份配额怎样约束一张卡

下例只展示配额关键字段。平台实际写入时还会附加 Namespace 所有者引用、UID、托管键清单和修订号。示例供对照，直接手工创建同名对象会造成归属冲突。

```yaml
apiVersion: v1
kind: ResourceQuota
metadata:
  name: platform-gpu-spec-quota
  namespace: movie
spec:
  hard:
    requests.deviceclass.resource.kubernetes.io/nvidia-geforce-rtx-5090-d-32gb: "1"
```

| 状态 | 平台如何解释 |
| --- | --- |
| NEW / UNMANAGED | 申请新空间，或已有空间尚无平台 GPU 配额 |
| PENDING | 配额已写入或发生变化，仍在等待集群状态确认 |
| EFFECTIVE | 已确认生效。剩余授权量按 max(0, hard − used) 计算 |
| UNAVAILABLE | 单条规格当前无对应供给。可同时存在已获批额度，保留原上限 |

减少上限只约束后续申请。管理员显式撤销已批规格时把对应键的上限设为 0，避免删除键后失去该项约束。新增节点、临时断连、驱动重启或设备移除不会自动修改已批上限。

### 三个数怎样一起读

| 示例 | 授权与用量 | 供给 | 预期结果 |
| --- | --- | --- | --- |
| A | 上限 1，已用 1 | 另有 2 张空闲 | 当前空间不能再申请第 2 张 |
| B | 上限 1，已用 0 | 唯一一张由其他空间使用 | 当前空间有额度，Pod 仍可能等待设备 |
| C | 上限 2，已用 0 | 两个节点各空闲 1 张 | 单 Pod 要 2 张无法满足。两个各需 1 张的副本有机会分散运行 |
| D | 上限 1，已用 0 | 最后一个供给节点下线 | 授权保留。恢复上报后重新核对可用性 |

## 07　工作负载与应用发布

### 两个入口共用同一个规格 ID

| 入口 | 表单操作 | 服务端核对 |
| --- | --- | --- |
| 工作负载 | 在「Pod 容器」或「初始化容器」的「资源」中为需要用卡的容器选择规格和张数 | 检查所有设备键、每副本需求、直接绑定和配额上限 |
| 应用发布 | 在服务资源配置选择规格和张数，核对主版本、灰度及副本计划 | 在本次渲染清单中，按命名空间和规格合计 Deployment、StatefulSet 的稳定副本需求 |
| 不使用 GPU | 不选规格，不声明 GPU 资源键 | 无需为 CPU 容器附加 GPU 设备 |

「基础信息」中的「主容器 GPU」与第一个 Pod 容器双向同步。选择规格后默认申请 1 张。清空只取消当前容器的申请，删除最后一个用卡容器后不再生成 GPU 规格标签。仅初始化容器用卡时，主容器留空即可。

每个 Pod 使用一种获批规格。每个申请 GPU 的容器填写正整数 limit，显式填写 request 时应与 limit 相等。工作负载按初始化阶段和常驻容器的并发峰值计算单副本需求。应用发布计算副本需求时优先使用清单中的 replicas，缺失时参考 HPA 最小副本数，再回退到 1。运行期扩缩容、滚动更新及多次并发发布仍由 Kubernetes 对实际 Pod 执行配额检查。

### 平台生成的 Pod 模板

下面截取 Deployment 的 `spec.template`。示例使用的 CUDA 开发镜像和命令可以用来核对参数边界。脚本是便于复测的精简版本，申请 1 张，计算成功后保持容器运行。

```yaml
metadata:
  labels:
    platform.io/gpu-spec: nvidia-geforce-rtx-5090-d-32gb
spec:
  tolerations:
    - key: nvidia.com/gpu
      operator: Exists
      effect: NoSchedule
  containers:
    - name: cc
      image: docker.io/nvidia/cuda:12.4.1-devel-ubuntu22.04
      imagePullPolicy: IfNotPresent
      resources:
        limits:
          deviceclass.resource.kubernetes.io/nvidia-geforce-rtx-5090-d-32gb: 1
      command: ["/bin/bash", "-ec"]
      args:
        - |
          cat > /tmp/test.cu <<'EOF'
          #include <cuda_runtime.h>
          #include <cstdio>
          __global__ void add(int *p) { *p = 100 + 200; }
          int main() {
            int *d = nullptr, result = 0;
            cudaDeviceProp gpu{};
            if (cudaGetDeviceProperties(&gpu, 0) != cudaSuccess) return 1;
            if (cudaMalloc(&d, sizeof(int)) != cudaSuccess) return 2;
            add<<<1, 1>>>(d);
            if (cudaDeviceSynchronize() != cudaSuccess) return 3;
            if (cudaMemcpy(&result,d,sizeof(int),cudaMemcpyDeviceToHost) != cudaSuccess) return 4;
            cudaFree(d);
            printf("GPU: %s\n100 + 200 = %d\n", gpu.name, result);
            if (result != 300) return 5;
            puts("CUDA TEST PASSED");
            return 0;
          }
          EOF
          nvcc -arch=compute_52 -code=compute_52 /tmp/test.cu -o /tmp/test
          /tmp/test
          exec sleep infinity
```

**表单填法**　Command 添加两项，分别输入 `/bin/bash` 和 `-ec`。Args 只添加一项，把从 `cat` 到 `exec sleep infinity` 的脚本完整粘贴进去，保持结束行 `EOF` 顶格。表单保留换行和标点。测试结束将副本数缩到 0 来释放设备。

### 页面数据何时刷新

| 入口 | 数据来源与时效 |
| --- | --- |
| 工作负载规格选择和调度预览 | 同一 k8s-server 实例按集群和连接复用节点与 ResourceSlice 目录，最长 10 秒。切换连接后重新读取。命名空间获批额度与实际用量单独查询，不进入共享目录。 |
| 调度预览 | 最长 3 秒复用各节点按资源键汇总的 Pod 申请量。读取不完整时将余量视为未知。预览不预占设备。 |
| 规格选择器中的验收 | 读取最近盘点的验收分组和数据库中对应的最新记录。后台默认每 60 秒触发盘点。实例刚启动、连接变化或超过 2 分钟没有分组快照时显示未知，打开选择器不会触发全群扫描。 |
| 管理员验收列表和手动复测 | 重新采集节点、GPU 组件和 Pod 运行证据。安装权限和命名空间策略检查仅在安装预检流程执行。 |
| 命名空间配额查询、申请、审批、写入和工作负载提交 | 重新读取目标集群状态。即使预览刚通过，配额或设备变化也可能使提交失败或 Pod 等待调度。 |

### 调度预览怎么读

平台按一次快照评估一个副本。首先排除未就绪、禁止调度、没有目标规格的节点，再检查 nodeSelector、必需节点亲和性、未容忍的硬污点和单节点余量。偏好亲和性只影响排序。平台按需补充 GPU 污点容忍，用户已有约束继续生效。

- 指定 `nodeName` 会绕过调度器，平台拦截此类 GPU 发布。希望限制范围时使用节点选择器或必需亲和性。
- 用户约束仅命中无卡节点时，预览给出排除原因。正常调度下 Pod 会等待满足要求的节点，不会分配给缺少目标设备的节点。
- 预览不锁卡，也不模拟所有调度插件、卷拓扑、CPU 和内存竞争。实际结果以控制器和 Pod 事件为准。

## 08　Pod 创建、分配与释放

### 从点击发布到第一个 CUDA 调用

| 顺序 | 集群发生的动作 | 可观察证据 |
| --- | --- | --- |
| 1 | 平台提交工作负载，控制器依据副本目标创建 Pod | Deployment、ReplicaSet 或 StatefulSet 及其事件 |
| 2 | API Server 对实际 Pod 请求执行原生资源配额检查 | 超额时控制器可能出现 FailedCreate 和 exceeded quota，甚至看不到新 Pod |
| 3 | DRA 扩展资源路径自动生成与 Pod 相关的 ResourceClaim，调度器匹配 DeviceClass 与设备清单 | Claim 的分配结果、设备池、设备名和目标节点 |
| 4 | 目标 kubelet 调用对应 DRA 节点插件准备设备，运行时按 CDI 信息创建容器 | 插件日志、Pod 事件、容器状态 |
| 5 | 业务进程加载 CUDA 运行库，执行 Kernel 并读取计算结果 | 业务日志和计算校验值 |
| 6 | Pod 结束或删除，集群执行设备清理、回收自动 Claim 并更新额度 | 自动 Claim 消失，配额用量回落，同规格可重新申请 |

Pod 在等待调度期间也可能已计入额度。配额状态、Claim 清理与设备重新可用的更新时刻可能不同。排查时要同时查看这三处。

### 单张卡的完整生命周期

假设本命名空间只有一个该规格的测试任务，配额上限为 1。

| 时点 | 配额已用 / 上限 | 设备与申请 |
| --- | --- | --- |
| 发布前 | 0 / 1 | 还要确认目标节点有空闲卡 |
| 第一个 Pod 运行 | 1 / 1 | 自动 Claim 已分配 |
| 同规格第二个 Pod 尝试创建 | 1 / 1 | 配额拒绝新增申请 |
| 计算结束，进程执行 sleep | 1 / 1 | 容器仍在运行，设备继续保留 |
| 副本缩到 0，等待清理完成 | 0 / 1 | 该工作负载对应的自动 Claim 消失 |
| 再次扩到 1 | 1 / 1 | 新 Pod 重新申请设备 |

**不同控制器的差异**　一次性任务成功或失败进入终态后，可以保留 Pod 记录而释放其申请。Deployment 会维持期望副本数，单独删除 Pod 或让进程退出可能触发重建或重启。需要稳定观察用量回到零时，先停止补建，并注意 HPA 的副本目标。

### GPU 工作负载与应用更新策略

Deployment 的更新策略作用于整个 Pod。工作负载中只要普通容器或初始化容器申请了 GPU，就可以在「更新策略」选择更新方式。应用发布在「资源与命令」中选择，主版本和灰度版本分别设置，并存期间各自占用卡和配额。

| 选择 | Deployment 行为 | 适用情况 |
|---|---|---|
| 默认滚动更新 | 最大超出和最大不可用均为 25%。1 至 3 个副本时必须先启动一个新 Pod | 能为新副本预留 GPU 和配额 |
| 先释放再更新 | 最大超出为 0 个副本，最大不可用为 1 个副本。先停一个旧副本，再启动新副本 | 卡或额度已用满，允许短暂减少可用副本。单副本服务会中断 |
| 自定义（仅工作负载） | 选择 RollingUpdate 并分别按副本数或百分比设置两个参数，或选择 Recreate 先停掉所有旧副本 | 需要自定义并发度或停机范围 |

工作负载编辑器在本次编辑中暂存自定义参数，切换快捷选项再切回时可恢复。只保存当前生效的策略。最大超出按百分比向上取整，最大不可用向下取整。两项不能同时显式设置为零。

**保存前检查**

- 工作负载按单个 Pod 的 GPU 并发峰值乘以目标副本数检查该规格的命名空间配额上限。Deployment 和 StatefulSet 扩容时也检查，单独缩容不受这项检查影响。DaemonSet 按单个 Pod 检查。
- 对同规格、同副本数且旧副本全部可用的 Deployment，更换 Pod 模板时如果必须先启动一个新副本，平台检查剩余配额能否容纳它，以及集群该规格的可分配总量能否容纳所有旧副本和一个新副本。工作负载完整编辑、列表改镜像和回滚都执行检查。应用发布会检查镜像、命令、参数、配置摘要和每副本 GPU 张数的变化。
- 首次创建、单纯扩缩容和同模板重复保存不额外计算新副本。检查不会预留设备。其他工作负载占用、节点约束、旧 Pod 退出耗时和并发发布仍可能让新 Pod 等待，以 Kubernetes 实际配额和调度结果为准。

**管理型 Claim**　现场 NVIDIA Validator 和 DCGM Exporter 可能保留 `adminAccess=true` 的申请。检查指定命名空间和 Pod 的业务 Claim，不能只按全群 Claim 总条数推断业务占用。

## 09　运维核对与故障定位

### 在详情页核对设备上报与分配

1. 打开「节点管理 → 节点详情 → GPU 设备」，查看 NVIDIA 驱动绑定到该节点的 ResourceSlice。每个设备池只展示最新代次。若上报进度为 1 / 2，说明这一代还缺一片，平台暂不将该池计入整卡容量。已纳入目录的设备也可能正在被其他 Pod 使用。
2. 打开「工作负载 → Pod 详情 → 设备申领」，或从节点的 Pod 列表进入同一详情。按容器核对申请规格、数量与分配结果。直接按规格申请时，平台读取 Pod 的 `status.extendedResourceClaimStatus` 找到自动生成的 ResourceClaim。尚未生成时显示等待状态，未申请设备的 Pod 隐藏此区域。
3. 用分配结果的「驱动、设备池、设备名」在目标节点的切片中查找对应设备，再核对型号、驱动上报显存和 UUID。不同设备池可能有同名设备。平台会核对申领的 `status.reservedFor` 与当前 Pod 的名称和 UID，归属存疑时隐藏设备分配。两个页面均为只读，刷新可查看最新结果。

租户通过当前命名空间的凭据按名称读取申领。升级环境执行 `V2026_12_19_2__gpu_resource_claim_read.sql` 后，在 RBAC 模板页检查变更并「重下发全部模板」。此操作会用数据库规则覆盖所有启用集群的 `tn-tpl-*` ClusterRole。增量 SQL 只给内置租户命名空间管理员模板增加 `resource.k8s.io` 组下 `resourceclaims` 的 `get` 权限。自定义模板按需授权，缺少权限时仍可查看 Pod 其他信息。

### 先选对集群，再查对应对象

以下命令均为只读。将变量改成实际对象名，在目标集群的 kubectl 上下文执行。命令中的示例工作负载类型为 Deployment。

```bash
NS=movie
APP=testgpu
SPEC=nvidia-geforce-rtx-5090-d-32gb
NODE=gpu-node1

# 1. 检查版本、组件归属和插件是否落到目标节点
kubectl config current-context
kubectl get nodes -o wide
kubectl api-resources --api-group=resource.k8s.io
kubectl get gpuclusters.nvidia.com
kubectl -n gpu-operator get ds,pods -o wide
kubectl get node "$NODE" -L feature.node.kubernetes.io/platform-wsl2,nvidia.com/gpu.deploy.dra-driver

# 2. 检查设备清单、规格选择条件和验收
kubectl get resourceslices -o custom-columns='NAME:.metadata.name,NODE:.spec.nodeName,DRIVER:.spec.driver,GEN:.spec.pool.generation,COUNT:.spec.pool.resourceSliceCount'
kubectl get deviceclass "$SPEC" -o yaml
kubectl -n platform-gpu-validation get jobs,pods -o wide

# 3. 检查授权、业务模板、设备申请和调度事件
kubectl -n "$NS" describe resourcequota platform-gpu-spec-quota
kubectl -n "$NS" get deployment "$APP" -o yaml
kubectl -n "$NS" get resourceclaims,pods -o wide
kubectl -n "$NS" get events --sort-by=.metadata.creationTimestamp
kubectl -n "$NS" logs "deployment/$APP" -c cc --tail=30
```

验收 Job 归档后可能已清理，历史结果从节点管理的验收详情查看。业务缩容后重复第 3 组中的配额和 Claim 查询，观察目标规格的用量变化。

### 按症状选择第一处检查点

| 页面或事件 | 首先看 | 处理方向 |
| --- | --- | --- |
| Helm 操作受限 | 控制器、已有 GPU 管理对象和 release 归属 | 确认维护方与当前模式，排除重复设备入口 |
| 节点有 GPU 线索，规格为空 | 节点插件注册和 ResourceSlice | 核对节点名、驱动、分片代次、产品名、容量与设备类型 |
| WSL 插件未启动 | NFD 标签、GPU 线索、Harbor 和 DaemonSet 选择条件 | 确认内核、UUID、单卡数量和宿主 CDI，再核对插件互斥 |
| 目录有卡，发布页没有规格 | 目标命名空间、配额状态和当前供给 | 检查是否生效、上限是否大于零及规格是否可用 |
| 已发布却没有新 Pod | ReplicaSet 或 StatefulSet 事件 | 优先查 FailedCreate 和 exceeded quota，核对总副本与滚动更新需求 |
| Pod Pending | Pod 的 FailedScheduling 和 Claim 分配结果 | 核对单节点余量、亲和性、污点、可用设备与其他调度约束 |
| ImagePullBackOff | 事件中的完整镜像引用、仓库与网络错误 | 在实际调度节点核对 CRI 拉取、凭据、证书、代理和标签解析 |
| 容器创建失败 | kubelet、DRA 和 containerd 事件 | 核对设备准备、CDI 声明、hook 和宿主文件 |
| 显卡可见但计算失败 | CUDA 容器退出码和计算输出 | 区分驱动加载、显存分配、Kernel 执行及计算结果错误 |
| 额度未释放 | 期望副本、实际 Pod、Claim、配额状态 | 查仍在运行的进程、重建副本及清理延迟，避免直接改额度掩盖问题 |

### 镜像的三个独立来源

1. Operator 及其组件遵循集群组件表单的镜像源设置。WSL 兼容镜像需要对应 Harbor 项目与摘要。
2. 平台 CUDA 验收使用按节点架构固定摘要的 NVIDIA CUDA 镜像。平台管理的 Operator 走 Harbor 时沿用同一主机和项目路径。详见 [CUDA 验收镜像](image-registry.md#cuda-验收镜像)。
3. 工作负载使用用户填写的标签或摘要。节点已有同一镜像的摘要缓存时，标签仍可能需要联网解析。现场 `testgpu` 使用版本标签，配置目标节点 containerd 服务代理后自动恢复。集群域名、内网和 Harbor 保持直连，代理地址随部署环境配置。

## 10　现场证据与验证边界

### coding-cluster 的测试样本

| 项目 | 本次记录 |
| --- | --- |
| Kubernetes | v1.37.4，3 台 Linux CPU 节点与 1 台 WSL2 GPU 节点 |
| 运行时 | Linux 节点 containerd 2.4.3，gpu-node1 使用 containerd 2.2.1 |
| GPU | NVIDIA GeForce RTX 5090 D，Blackwell，Windows 驱动 621.47 |
| 组件 | GPU Operator v26.7.3，NFD v0.20.1，WSL 兼容构建 v0.5.1-wsl.1 |
| 设备上报 | gpu-node1 上 1 个整卡设备，ResourceSlice 为 32607 MiB，规格归入 32 GB 档 |
| 正式组件更新后 | GPUCluster ready，WSL 插件 1/1，原生 Linux 无 GPU，官方节点插件期望数为 0 |
| 正式业务测试 | movie/testgpu 的 cc 容器运行，CUDA 读取显存 32579 MiB，计算值为 300 |

```text
GPU: NVIDIA GeForce RTX 5090 D
Memory: 32579 MiB
100 + 200 = 300
CUDA TEST PASSED
```

### 证据适用范围

| 验证环境 | 已观察到的结果 | 不能据此推断 |
| --- | --- | --- |
| 隔离命名空间与临时 DRA 测试驱动 | 单卡并发超额被拒，成功退出、失败退出、运行中删除均自动释放，重新申请成功 | 所有正式硬件和驱动均已完成相同回归 |
| NVIDIA 源码兼容构建与 Chart 验证 | NVIDIA 设备上报，探针校验和 98176，成功退出后 Claim 消失且用量从 1/1 降至 0/1，验证器与验收 Job 成功 | 全部监控指标、异常退出路径和多卡隔离均已验证 |
| 正式组件与工作负载页面 | Helm 托管兼容插件就绪，真实工作负载申请显卡并完成计算 | 当前业务样本缩容释放、完整审批过程及应用灰度全流程均已完成验证 |

**后续验收清单**　建议在隔离命名空间核对每一项并记录时间、集群、对象名、事件与用量变化。

- 经平台申请、审批和扩容两个不同规格，核对每一行的目标总量与集群回读。
- 正式兼容版本下验证超额、正常结束、失败、删除、缩容至零和再次申请。
- 应用主版本、灰度与滚动更新验证额度和设备同时不足时的失败提示。
- 原生 Linux 实卡验证官方驱动、重启后 CDI、同规格跨节点、多卡同节点与异构型号。
- 新增 WSL 节点验证首次注册、自动分流、无卡节点排除和更换设备后的重新验收。

## 11　实现索引

| 维护位置 | 关键入口 |
| --- | --- |
| 组件管理 | platform-api 的 GpuComponent，k8s-core 的 GpuOperatorPreflight、GpuInstallationChecks |
| Operator Chart | k8s-server/src/main/resources/charts/components/gpu-operator/v26.7.3/chart，含 templates/platform-wsl-dra.yaml |
| 扩容与 WSL | platform-web/src/utils/clusterInstall/worker_inventory.py，tools/wsl-dra/official |
| 设备与规格 | DraInventory、GpuQuotaRules、GpuCatalog、NodeGpuInventory |
| 自动验收 | GpuValidationGroups、GpuValidationWorker、GpuValidationJobs，k8s-server/src/main/resources/gpu-validation/probe.cu |
| 申请与配额 | NamespaceGpuRequests、GpuQuotaManagement、GpuNativeQuota |
| 发布与预览 | WorkloadGpuService、AppGpuRelease、AppGpuPlacement、GpuScheduling、GpuPodInventory |
| 平台持久化 | platform_namespace_request 中的 gpu_items_json 和 gpu_namespace_uid，platform_gpu_validation_run 中的验收记录 |
| 目标集群状态 | DeviceClass、ResourceSlice、ResourceQuota、ResourceClaim 和 Pod 事件 |

参阅[组件安装说明](../../k8s-server/src/main/resources/charts/components/gpu-operator/README.md)、[规格与配额设计](../superpowers/specs/2026-12-10-nvidia-gpu-management-design.md)和[实施验收步骤](../superpowers/plans/2026-12-10-nvidia-gpu-management.md)。第 10 节的现场记录对应提交 `3b8b2e5b`，部署时以目标集群的实际版本与资源状态为准。
