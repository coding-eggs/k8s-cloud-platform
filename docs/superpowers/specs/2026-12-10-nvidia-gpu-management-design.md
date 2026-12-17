# Kubernetes 云平台 NVIDIA GPU 整卡管理设计

2026-12-10 · 设计稿 · 配套文档见[实施与验收计划](../plans/2026-12-10-nvidia-gpu-management.md)。

## 一、交付目标与范围

管理员查看节点、驱动维护方和验收结果。租户为命名空间一次申请一种或多种 GPU 规格的整卡配额，部署时选择已获批规格和每副本卡数，平台按规格生成调度条件，Kubernetes 在符合条件的节点中自动调度。

本次为 GPU 新功能首次上线，平台没有历史 GPU 配额、节点池或 GPU 作业需要迁移。首批节点可以带有预装驱动或 Toolkit，接入时识别其来源及维护方。

首版面向 Linux、containerd 和 NVIDIA GPU，以 Kubernetes Device Plugin 暴露的整卡扩展资源为分配单位。自建集群可通过现有组件中心安装 GPU Operator；云厂商或运维已提供等价能力的集群可复用已有设备能力；分规格配额按第五节选择执行方式。裸机和能看到直通 GPU 的虚机采用相同的容器申请方式。物理设备绑定、分配和释放由 kubelet、设备插件和运行时完成。

**首版支持通过 GPU Operator 纳管 GeForce 消费级显卡。** RTX 3090、4090、5090 等型号沿用整卡分配路径。节点确认采用整卡模式、上报资源且命名空间已获批该规格后，工作负载即可按张申请，GPU 配额和节点选择规则与数据中心卡相同。官方矩阵未列出型号时仍允许纳管和申请；平台在该节点池完成 CUDA 计算验收后，再将对应配置标为「整卡可用」。

对于长时间独占设备的训练或推理，整卡提供最简单的数量、配额与隔离语义。对显存小、长期低利用率且持续排队的业务，后续可另行评估 MIG 硬件分区或时间片共享。虚拟机 vGPU、共享调度和跨节点分布式训练编排留待相应业务立项。已启用共享的外部集群仍应准确显示其分配模式。[Kubernetes GPU 调度](https://kubernetes.io/docs/tasks/manage-gpus/scheduling-gpus/) · [NVIDIA Device Plugin 共享模式](https://github.com/NVIDIA/k8s-device-plugin#shared-access-to-gpus)

## 二、现状与接入点

| 现有能力 | 本次扩展 |
|---|---|
| 组件面板经 platform-api 发起异步操作，k8s-server 使用内置 Helm Chart。已有版本、日志、重试和外部安装保护。[组件安装约定](../../../k8s-server/src/main/resources/charts/components/README.md) | 注册可选组件 `gpu-operator`。分别展示安装来源、控制器健康和 GPU 节点就绪情况。 |
| 节点转换器提取 CPU、内存等固定键，节点操作按绑定的 Pod 汇总资源。[节点转换器](../../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverter.java) | 增加 GPU 型号、模式、容量和已分配量，供节点页和工作负载预览共用。 |
| 工作负载转换器可读写资源映射，资源编辑器默认展示 CPU 和内存；编辑页已有节点目录、选择器、亲和性及固定节点入口。[资源编辑器](../../../platform-web/src/components/workload/ResourcesEditor.vue) · [工作负载编辑页](../../../platform-web/src/views/resource/WorkloadEditorView.vue) | 复用原生资源键与原有调度字段，新增整卡输入、提交校验、节点匹配提示。 |
| 配额转换器按已建模键编辑，对线上其他配额键有合并保护。[配额转换器](../../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1ResourceQuotaConverter.java) | 按 GPU 规格展示批准上限、已用和剩余配额，复用命名空间开通与扩容审批，保留现有键和旧客户端的更新语义。 |

## 三、安装与管理责任

**混合节点池以集群开关决定新增节点的默认行为，以节点标签表达例外。** 整卡方案保持 Device Plugin 开启，MIG 策略为 `none`，关闭 MIG Manager。需要接管后续 Linux GPU 节点时，集群保留 `driver.enabled=true` 和 `toolkit.enabled=true`。个别节点复用宿主机组件时，只跳过对应组件，继续保留设备注册、特征发现和监控。详见[节点与运行时处理表](../../../k8s-server/src/main/resources/charts/components/gpu-operator/README.md#选择安装策略)。

集群安装一次 Operator。Node Feature Discovery（NFD）发现硬件后，Operator 按 NVIDIA PCI 标签选择节点；驱动让内核识别 GPU，Toolkit 让 containerd 能向容器注入设备，Device Plugin 向 kubelet 注册可分配资源。纯 CPU 节点可以运行硬件发现 Pod，驱动、Toolkit 和 GPU 插件只部署到符合条件的 GPU 节点。以后加入符合条件的 GPU 节点，已有策略自动生效。[NVIDIA 26.7 安装与节点选择](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/getting-started.html)

| 节点或集群现状 | 安装选择 | 安装后责任 |
|---|---|---|
| 新 GPU 节点，containerd 已可供 kubelet 使用 | 启用 driver、toolkit 和 Device Plugin | Operator 维护 GPU 驱动、Toolkit、插件及 GPU 注入配置；节点运维维护 containerd 服务和版本。 |
| Linux 已有可用驱动，新旧节点混合 | 保留驱动检测，驱动 Pod 初始化时可识别预装驱动。确定由宿主机长期维护时，提前给该节点设置 `nvidia.com/gpu.deploy.driver=false` | 预装驱动由节点维护方升级，其余符合条件的节点由 Operator 部署。 |
| 部分 Linux 节点已配置宿主机 Toolkit | 保持集群 Toolkit 自动配置开启，在预装节点设置 `nvidia.com/gpu.deploy.container-toolkit=false` | 运维核实预装节点的运行时注入。平台发现外部 Toolkit 且未设置跳过标签时阻止自动配置。 |
| GeForce 节点池已有可用驱动 | 优先复用宿主机驱动，Operator 维护 Device Plugin。按节点镜像是否已配置 GPU 注入选择 Toolkit 维护方 | 节点运维负责预装驱动升级。与其他 GPU 池共用 Operator 时沿用逐节点策略，集群级开关的影响范围须在安装页显示。 |
| WSL2 测试节点与普通 Linux GPU 池共存 | 保持集群级驱动、Toolkit 开关开启。新增工作节点扩容包识别 WSL，仅给 WSL 的 kubelet 首次注册参数添加 `nvidia.com/gpu.deploy.driver=false` 和 `nvidia.com/gpu.deploy.container-toolkit=false` | Windows 负责驱动，WSL 维护本机 Toolkit 和运行时。Operator 继续管理设备插件，并接管后续符合基线的新 Linux GPU 节点。 |
| 所有目标节点及未来新增节点统一预装驱动 | `driver.enabled=false`，按实际情况选择 Toolkit | 该开关对整套安装生效。新增节点也要按同一约定提供驱动。 |
| 当前及新增节点的驱动、Toolkit 和 GPU 运行时配置均由镜像提供 | 验证版本对应的运行时注入前提后，设置 `driver.enabled=false`、`toolkit.enabled=false` | 继续复用节点侧软件，Operator 负责启用的集群组件。 |
| 云厂商或外部团队已部署 Operator 或独立 Device Plugin | 探测并显示来源。确认分规格计量能力后开放租户申请；拟迁移时先处理重复插件和资源注册冲突 | 组件中心沿用外部安装保护；管理员可分别查看现有设备能力和组件归属。 |

Toolkit 运行时预检优先使用具有 GPU 证据的节点，剔除无卡节点和明确跳过 Toolkit 的节点。若当前 GPU 节点都已跳过，允许保持开启并沿用 Chart 默认配置。若 Operator 会为 CRI-O 目标选错 containerd 运行时，则保留宿主机维护策略。组件页分别展示跳过范围与实际就绪状态。

安装页分别选择驱动与 Toolkit 的管理方式，展示作用范围、实际会写入的配置和自定义路径。Toolkit 可读取 containerd 的有效配置或配置文件，使用指定的 `CONTAINERD_CONFIG` 与 `CONTAINERD_SOCKET` 写入 GPU 配置并请求重载。预装 Toolkit 路径还需按所选版本核对默认 runtime handler 或 CDI 设备注入。单凭 Node 报告的 containerd 版本，平台只能确定运行时种类和版本。混合节点上 Toolkit 策略差异须在安装前识别，并按该 Chart 实际支持的节点策略或统一节点镜像处理。[预装与 containerd 配置](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/getting-started.html#pre-installed-nvidia-gpu-drivers-and-nvidia-container-toolkit)

**来源与健康独立展示。** 集群记录 Operator 来源（平台安装、外部安装、未发现、未知）；每个 GPU 节点分别展示驱动和 Toolkit 维护方（Operator、宿主机或云厂商、未知）、版本、判断依据和观测时间。启用开关表示期望策略，节点上实际运行的组件、上游标签及已知镜像基线提供来源证据。某些上游版本会写入 `nvidia.com/gpu.deploy.driver=pre-installed`，单凭标签缺失或 API 无权读取不能推断来源。确认 GPU 容器通过验证也不能证明宿主机软件归 Operator 管理。[NVIDIA 预装驱动标识](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/24.6.2/release-notes.html)

**首次接入时确定节点池的维护方式。** 需要 Operator 统一维护时，优先使用标准镜像新建试点节点，由 Operator 部署驱动和 Toolkit。镜像预装了可用组件时可选择复用，并记录宿主机维护方。若改由 Operator 维护，先由节点维护方处理重叠组件，再验证设备注册、普通容器启动和 CUDA 计算。保留接入前的镜像与运行时配置供回退。

安装前的 Kubernetes 只读查询通常看不到主机的有效配置、socket 路径和 CDI 配置。页面可引用运维提供的节点镜像基线，或要求管理员填入现场确认的路径，并将结果标为「待容器验证」。启用 Toolkit 后，Operator 维护它部署的组件；已有系统软件包的升级责任仍需在迁移时明确交接。

## 四、安装前检查、兼容性与状态

组件版本页随内置 Chart 声明 Operator、驱动分支、Toolkit、Device Plugin 版本及官方支持矩阵。组件页、节点池详情和工作负载的 GPU 选择处并列展示以下两栏。业务镜像使用的 CUDA 版本还需满足实际驱动要求。平台内置 Chart 和 Operator 固定为 `v26.7.3`。官方支持取自 26.7 系列矩阵，每个节点池的实测结果单独记录。[内置版本与验证记录](../../../k8s-server/src/main/resources/charts/components/gpu-operator/v26.7.3/README.md) [Operator 平台支持矩阵](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/platform-support.html) · [GPU 架构、驱动与 CUDA 矩阵](https://docs.nvidia.com/datacenter/tesla/drivers/latest/cuda-toolkit-driver-and-architecture-matrix.html)

| 栏目 | 判定依据 | RTX 4090 节点池的展示示例 |
|---|---|---|
| 官方支持 | 按发布版本对照 Operator 硬件与平台矩阵，显示「官方支持」「官方矩阵未列出」「已知不兼容」或「资料不足」。已知不兼容须给出具体冲突；驱动产品表可作驱动兼容依据。 | 官方矩阵未列出 · 查看 NVIDIA 26.7 矩阵 |
| 平台实测 | 读取本集群、本池、当前配置的自动验收记录，给出结果、范围和时间。新配置初始显示「待验收」。 | 整卡可用 · 代表节点验证通过 · 可查看节点、版本和 Job 记录 |

消费级卡已有公开依据。NVIDIA 的部署示例展示了 Pod 内的 RTX 4090；社区的 Operator 26.3.3 混合集群记录了 RTX 3090、5090 上报资源及 5090 的单卡 Pod。它们可供选型参考；页面的「平台实测」只采用本平台实际执行的结果。[NVIDIA 的 4090 示例](https://docs.nvidia.com/ucf/2.10.0/text/UCS_Prerequisites.html#validating-the-gpu-operator) · [混合集群记录](https://labhub.hopto.org/blog/kubernetes/gpu-operator-containerd-runtime-toolkit)

一个集群可用一套兼容的 Operator 管理多种卡。若同一驱动分支覆盖所有型号，使用统一配置；若不同池确需不同驱动，优先在安装前确定是否使用当前版本支持的 `NVIDIADriver` CR，给不同驱动设置互不重叠的节点选择器。默认 ClusterPolicy 驱动容器方案还需满足目标 GPU 工作节点的 OS 版本条件。已运行的集群切换驱动管理模式时，按具体版本的迁移支持单独处理。[驱动 CR 与节点选择](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/gpu-driver-configuration.html)

安装前只读检查 NFD、已有 Operator/Device Plugin、节点标签、运行时版本及权限。已确认外部 NFD 时复用。随平台安装的 NFD 继续由原 release 维护，两种来源并存时先处理冲突。未安装 NFD 或缺少权限时，硬件发现结果显示「待发现」或「未知」。集群页并列报告控制器健康、发现的 GPU 节点数、已上报整卡的节点数和 CUDA 验证结果。例如「Operator 正常，发现 0 个 GPU 节点」是可接受状态；「发现 2 个 GPU 节点，仅 1 个上报资源」应定位到另一个节点并列出驱动、Toolkit、插件状态。安装记录、调度能力和验证时间各自保留。

外部安装可能使用自定义命名空间。存在性检查覆盖管理员获授权查询的命名空间；范围不完整时展示探测范围和未知项，避免以默认命名空间内没有 Deployment 为由重复安装。

### 节点池自动验收

控制器就绪、节点上报整卡、Operator CUDA 验证器成功、平台独立验收 Job 通过分别记录。前三项不能替代最后一项。即使 Operator 管理的驱动和 Toolkit 就绪节点数都为零，全部按标签跳过的宿主机仍可能正常上报设备。管理员按[现场记录](../../../k8s-server/src/main/resources/charts/components/gpu-operator/v26.7.3/README.md#测试集群现场记录)核对各项证据。

1. **触发与范围。** 节点池首次上报整卡，或驱动、Operator 升级后自动验收。每个集群内按节点池、GPU 型号与架构、实际驱动版本、Operator 版本、Toolkit／Device Plugin 版本及运行时配置基线分组。不同配置各选一个代表节点；同配置新增节点可引用本池记录，并显示「代表节点验证」及其范围。关键配置未知时只记录已测节点。单节点混装多种卡时，样本仅覆盖测试容器实际获得的型号。
2. **执行。** 从组内选择 Ready、可调度且有空闲整卡的节点。测试 Job 通过硬节点选择条件限定代表节点，经默认调度器在平台验收命名空间申请一张该规格的实际设备资源。它运行与目标架构和驱动兼容的固定摘要镜像，执行一次小规模 CUDA 运算并核对结果。测试用卡计入占用；池内无空卡时显示「等待空闲 GPU」，资源释放后再试，禁止抢占业务。
3. **判定与证据。** Job 完成、计算结果正确、实际节点和设备型号符合验证范围时记为通过。记录池、节点、设备 UUID、版本组合、镜像摘要、Job UID、完成时间及结果摘要。计算失败显示原因，镜像拉取、权限或调度问题显示「验收受阻」和事件。上报卡数或运行 `nvidia-smi` 仅证明设备可见。
4. **变化与重试。** 配置变化时保留历史结果，当前组合重新进入「待验收」。重复事件合并；空卡等待和服务重启均可继续。测试完成或超时后释放资源、留存证据，修复后可重试。代表节点通过只覆盖该池该配置的整卡计算，MIG、vGPU、特定业务镜像各自保留独立的能力状态。

验收调度由 k8s-server 后台执行。平台重启后按已持久化的尝试和 Job UID 恢复观察，新的配置单独排队。判定通过时会核对固定摘要镜像、实际节点、设备 UUID、型号、显存档位及 CUDA 数值结果；读取失败或证据缺失会显示受阻原因。管理员可以查看历次检查与日志。[阶段三实施与现场验收](../plans/2026-12-10-nvidia-gpu-management.md)

## 五、节点容量与命名空间配额

节点页以 `status.capacity` 和 `status.allocatable` 表示上报容量与可调度总量。已分配量统计绑定本节点、尚未终止的 Pod 的有效 GPU 请求，包含仍占资源的终止中 Pod。按 Kubernetes 初始化阶段峰值和并发运行的容器计算；原生 sidecar 纳入与其并发的各阶段。普通整卡模式下，预估剩余为可调度总量减去已分配量。列表或权限不足时显示未知。GPU 利用率和显存使用量仅在有对应遥测时展示，并标明采样时间。[Kubernetes 初始化与 sidecar 资源语义](https://kubernetes.io/docs/concepts/workloads/pods/sidecar-containers/#resource-sharing-within-containers)

只有确认整卡模式时才把计数标为「张」。共享策略可能沿用 `nvidia.com/gpu` 资源名，节点页应根据插件配置、发现标签或管理员确认的节点池基线识别模式。MIG、时间片、MPS 和模式未知的资源分别标明，整卡选择器只使用能确认语义的同类节点。整卡池与共享池复用同一资源键时，必须用实际节点标签表达整卡池的硬约束；单靠 Pod 的 GPU 数量无法区分两者。

若同名资源来自整卡池和共享／未知池，又缺少能唯一选中整卡池的可信标签，整卡表单阻止提交，提示「请补齐整卡模式和规格标签」。更新已有工作负载时复核原硬约束，保留用户输入，不凭页面预览结果推定实际调度范围。

### 租户按规格申请与使用

GPU 规格由具体产品型号和单卡显存档位共同确定，例如 GeForce RTX 4090 · 24 GB、A100 · 40 GB、A100 · 80 GB。平台为规格分配稳定 ID，标称容量与驱动实测 MiB 分开记录。同一集群多个池提供相同规格时，租户看到一个申请项。申请页并列显示规格、单卡显存、NS 当前配额与用量、申请后的目标张数；节点池用于运维和 CUDA 验收分组，租户按规格共享跨池额度。显存可用于筛选已获批规格，部署时仍选定一个具体规格，卡数按整数提交。

复用「开通空间」和「申请配额扩容」。已有 NS 首次申请 GPU 或新增一种规格时，从零新增申请行。管理员在同一申请单中逐项核对，按现有审批流程批准或驳回。获批且配额已生效后，租户可在发布页看到该项。配额授予并发申请上限，空闲卡数随集群变化。[现有申请入口](../../../platform-web/src/components/tenant/NamespaceRequests.vue)

| 算法研发 NS 的申请单 | 当前上限 | 申请后上限 | 按目标值批准后的使用示例 |
|---|---:|---:|---|
| GeForce RTX 4090 · 24 GB | 2 张 | 4 张 | 3 个副本各申请 1 张，均获准创建后，已用 3 张、剩余 1 张。 |
| A100 · 80 GB | 0 张 | 2 张 | 同一时刻已用 0 张、剩余 2 张。4090 耗尽时，用户可修改部署，明确改选此规格。 |

准入和扣额以「集群、NS、规格 ID」为单位，按非终态 Pod 的有效请求计量。相同规格跨池共用余额，不同规格分别限额。Pod 创建获准后即占额度，Pending 也计入；终态或删除后释放。扩缩容、滚动更新和灰度产生的新 Pod 均走同一规则。超额时在工作负载页面显示被拒规格、请求数、已用及上限，并关联控制器创建失败事件。

### 分项配额怎样执行

| 集群设备能力 | 实施口径 |
|---|---|
| 已为每种规格上报独立的扩展资源键 | 规格目录绑定节点实际发布的键，容器使用该键，ResourceQuota 用对应的 `requests.<资源键>` 分项限制，读取同键的 `status.used`。准入要求 GPU 请求匹配 NS 获批规格，封住未批准或通用键旁路。每张物理卡只对外计量一次。 |
| 自管 Operator 或外部集群仅上报 `nvidia.com/gpu` | 保留原生卡数请求。集群侧准入解析具体规格，校验能唯一确定整卡规格的硬约束，并按 NS／规格原子预占额度。通过 API 直建、控制器和平台页面创建的 Pod 全部覆盖。原生通用键的 ResourceQuota 仅能提供额外总上限。 |
| 外部集群仅有通用键且平台无法部署或验证分规格准入 | 保留设备发现、监控和现有外部管理能力，页面说明「仅支持总量配额」。分规格申请在具备执行能力前不可开通。 |

内置 Operator 的 Device Plugin v0.20.2 在启动时禁用用户配置中的自定义资源命名，因此自管默认安装按通用键方案设计。型号标签仅约束节点，独立配额需有独立计量机制。规格或硬约束无法唯一识别卡型和显存的混装节点，暂不向租户发布该规格。[设备插件启动源码](https://github.com/NVIDIA/k8s-device-plugin/blob/v0.20.2/cmd/nvidia-device-plugin/main.go) · [Kubernetes 扩展资源配额](https://kubernetes.io/docs/concepts/policy/resource-quotas/#quota-for-extended-resources)

分项更新按稳定规格 ID 合并，省略的行保留。显式设零停止新增申请，显式撤销收回该规格授权；删除原生 quota 键须与拒绝未授权规格的准入规则衔接。旧客户端只改 CPU 或内存时保留所有 GPU 行。首次授权按具体规格记录上限和实际用量；外部集群只提供通用总量时，页面单列该能力。

**节点变化与配额。** 平台已取消强制节点池绑定、审批快照与实时选择器的全等校验，以及映射异常触发的配额自动归零。同一命名空间 UID 的原生上限按审批时的资源键和张数汇总。额度与当前库存分开计算。发布和准入按当前整卡规格、资源键、执行方式及节点硬约束判断。新增同规格多卡节点可增加一组可用条件，已有授权和仍满足约束的模板继续有效。旧模板的调度条件不足以唯一限定规格时，须重新发布或修正条件。

例如 4090 获批 3 张、5090 获批 1 张，两者共用 `nvidia.com/gpu`。移除全部 4090 或将它们换为 5090 后，原生上限仍为 4 张，5090 上限仍为 1 张。4090 显示「当前无匹配供给」，恢复匹配后继续使用。资源键发生变化时需复核原授权，禁止自动转移。显式调零、撤销和未批准的独立资源键仍按授权限制。

已有预占按命名空间 UID、Pod UID、名称、规格、设备键和实际请求张数核对。节点移除后继续计入原规格，终态或删除按原结算规则处理。没有对应记录的存量 Pod 仍须通过完整识别，身份或用量无法核实时提示核对，禁止推断归属。

管理员可在命名空间详情查看执行方式与实际生效状态。原生分项从平台专用 ResourceQuota 的 `status.used` 读取，通用键分项合计已观察到的非终态 Pod 和尚待确认的创建预占。页面用「已用」「上限」「剩余额度」表示张数，未确认生效时剩余额度显示为未知。查看或修改的身份和版本均以实际 Namespace UID 为准，命名空间同名重建后需重新授权。

直接提交 YAML 的通用键 Pod 使用 `metadata.labels["platform.io/gpu-spec"]` 指定规格 ID，并从接口返回的 `selectors` 中选一组完整条件用于 `spec.nodeSelector`，也可使用等效的 required nodeAffinity。控制器在 Pod 模板上设置同样的字段。每条必选亲和分支都须约束到同一规格；额外约束与所有候选节点冲突时拒绝。多卡节点须具备管理员验证的 `platform.node-restriction.kubernetes.io/gpu-single-spec=true`。阶段四负责校验最终创建的 Pod，阶段六的工作负载表单负责生成选择条件。

申请单保存服务端读取的具体型号、单卡显存档位、原上限、提交时已用量及目标总张数。未获批规格的原上限为空，已获批但暂停新增的规格原上限为零。等待审批时如果有人改变了所申请规格的上限，申请保持待审批，可由管理员驳回。目标空间尚未启用通用键准入时，租户可在具备注册条件的集群申请「审批时启用并核验准入」的规格；实际回调和额度均需在目标空间验证。审批重试会先核对原空间的 UID 和当前限额，已经写入的目标只需回读。租户在已分配空间的 GPU 配额详情查看每个规格的上限、已用和剩余额度。

## 六、Pod 申请、调度与页面反馈

工作负载表单列出当前 NS 已获批的 GPU 规格，选择一项并输入每容器卡数。型号和单卡显存来自规格目录。默认设备插件使用通用 GPU limit，并对选中规格施加可信的硬调度约束；独立键模式使用该规格的资源键。limit 为正整数，显式 request 与 limit 相等。切换规格需用户确认并重新计算余额。关闭申请仅删除本次 GPU 字段，保留其他扩展资源和用户调度条件。

应用服务发布通过独立的期望配置生成 Helm values。主容器的每副本卡数、已选规格 ID 和派生的调度约束须随期望配置保存，正常发布、灰度发布与重发使用相同语义。已有应用缺省 GPU 字段时延续其原有资源配置。[应用资源表单](../../../platform-web/src/components/app-release/AppResourcesForm.vue) · [应用工作负载 values](../../../k8s-server/src/main/java/com/coding/k8sserver/app/AppWorkloadValues.java)

以下为发布配置中的 PodSpec 片段，准入同时核对 Pod 上的规格标识和硬约束。

```yaml
# PodSpec 片段：默认设备插件，平台从已获批的 A100 40 GB 规格生成硬约束
nodeSelector:
  nvidia.com/gpu.product: NVIDIA-A100-SXM4-40GB
  nvidia.com/gpu.sharing-strategy: "none"
containers:
  - name: inference
    image: registry.example.com/inference:1.0
    resources:
      limits:
        nvidia.com/gpu: 1
```

| 输入或观测 | 页面处理与 Kubernetes 结果 |
|---|---|
| 只选型号，GPU 模式已启用但数量为空、非整数，或 request 与 limit 不符 | 字段报错并阻止提交。普通工作负载仍可仅使用节点标签选择位置。 |
| 申请 GPU 且 nodeSelector／required 节点亲和性只匹配 CPU 节点 | 预览显示「符合调度条件的节点均未上报 GPU」，提供修改条件入口。默认调度器等待合格节点，Pod 保持 Pending。 |
| preferred 亲和性偏向 CPU 节点 | 预览提示偏好可能无法满足；调度器仅在满足 GPU 请求和其他硬条件的节点中评分。 |
| 直接设置 `nodeName` | 该字段绕过调度器。目标已证实为 CPU 节点，或与明确的整卡模式、型号要求冲突时阻止提交；受管 GPU 请求须能核实目标节点符合获批规格，资料缺失时提示改用调度器匹配。 |
| 匹配节点存在，但卡占满、单节点容量不足、节点被 cordon 或有未容忍的硬污点 | 显示匹配节点数、单节点最大剩余和排除原因，允许等待释放或扩容。一个 Pod 的多张卡必须在同一节点满足。 |
| 配额拒绝、FailedScheduling、容器设备注入或 CUDA 启动失败 | 分别展示控制器创建事件、Pod 调度事件、kubelet／容器事件或验证日志，保留原文、对象和时间。 |

工作负载和应用默认按规格跨池调度。平台根据型号、显存档位、整卡模式及多卡节点的单一规格证明生成硬约束，相同条件合并为一个分支。各分支与用户的 required 条件取交集，保留原有 nodeSelector 和 preferred 条件。用户仍可通过调度配置显式选择节点池。缺少能区分整卡与共享模式的条件时，先补齐标签，不能仅凭池名放行。

`platform.node-restriction.kubernetes.io/gpu-pool` 可继续用于 CUDA 验收分组。平台生成的业务选择器省略该标签。授权中的历史选择器仅作快照，实际准入检查 Pod 每个必选分支能否匹配当前可信规格。已发布的 Pod 模板不自动改写。重新编辑并发布时，工作负载编辑器仅在能识别原自动生成条件时替换它们。外部 YAML 和用户显式指定的限制继续生效。

同一个 Pod 申请的整卡必须由一个节点提供。例如两个节点各剩两张，单个 Pod 申请四张时仍无法调度。不同副本可分布在不同节点。多卡显存使用方式由应用框架决定。

发布表单按当前 NS 读取额度。平台受管整卡沿用准入策略，通过默认调度器绑定，显式 `nodeName` 会收到具体原因和清除建议。应用普通发布、灰度发布和执行重试均复核所选规格。

工作负载详情用集群、命名空间、类型、名称和 UID 定位对象，按控制器所有者 UID 追踪子对象。在「创建、调度与运行事件」中，ReplicaSet 或 Job 的 `FailedCreate` 展示创建被拒的原文，Pod 的 `FailedScheduling` 展示调度器原因，容器启动失败保留 kubelet 事件。对象同名重建时要求重新加载；读取权限受限时显示缺失的范围。

预览沿用项目现有的节点目录和授权范围，展示观测时间及未评估的约束。状态随集群变化，最终以准入结果、调度器事件和容器运行结果为准。示例文案为「每副本需要 2 张 A100；匹配 3 台节点；单节点当前最多空闲 1 张」。部署三个副本时同时显示目标总需求，但各副本分别调度。[Kubernetes GPU 申请](https://kubernetes.io/docs/tasks/manage-gpus/scheduling-gpus/) · [节点选择、亲和性与 nodeName](https://kubernetes.io/docs/concepts/scheduling-eviction/assign-pod-node/)
