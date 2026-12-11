# NVIDIA GPU 整卡管理分阶段任务计划

依据[整卡管理设计](../specs/2026-12-10-nvidia-gpu-management-design.md)。按用户能够实际使用的功能拆成七个阶段；编号复选框可直接用于任务跟踪。范围为 Linux、containerd、NVIDIA 数据中心及 GeForce 消费级整卡。沿用 Java 21、Fabric8、Helm、Vue 3，以及现有集群授权、租户审批与应用发布流程。

## 交付顺序

| 阶段 | 主要使用者 | 可以验收的结果 | 依赖 |
|---|---|---|---|
| 1　资源与规格 | 集群管理员 | 看清卡型、单卡显存、空卡数和维护来源 | 现有节点读取 |
| 2　组件接入 | 集群管理员 | 新集群可安装，已有 GPU 栈可复用 | 现有 Helm 引擎，可与 1 并行 |
| 3　自动验收 | 集群运维 | 每种节点池配置有自己的 CUDA 验收记录 | 1，加已有插件或 2 |
| 4　配额执行 | 集群管理员 | 同一 NS 的不同规格可独立限额和释放 | 1，可与 3 并行 |
| 5　申请审批 | 租户、审批人 | 一张单开通多种规格，逐项显示生效额度 | 1、4 |
| 6　发布诊断 | 应用开发者 | 在已批规格中选卡、发布，并能解释失败原因 | 1、4、5；接入 3 的验收状态 |
| 7　迁移试点 | 平台运维 | 存量节点和配额分批迁移，可验证和恢复 | 2 至 6 的对应能力 |

**建议先交付管理员可见的节点盘点和组件接入。** 节点池验收和配额执行随后并行推进。租户分规格申请在集群能实际执行对应限额后开放。阶段 1 至 2 可用 CPU 集群或快照覆盖多数分支；CUDA 计算与设备独占留给有代表性硬件的环境验收。

## 阶段 1　节点盘点与 GPU 规格目录

**前置条件**　已有集群只读连接和节点、Pod 查询入口。开发阶段可使用节点与 Pod 快照。

**交付物**　节点 GPU 详情、集群规格目录和供后续模块使用的只读接口。

- [x] **1.1 读取节点资源**　扩展 [NodeDTO](../../../platform-common/src/main/java/com/coding/common/models/k8s/dto/NodeDTO.java)、[CoreV1NodeConverter](../../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1NodeConverter.java) 和 [CoreV1NodeOperations](../../../k8s-core/src/main/java/com/coding/k8score/operations/core/CoreV1NodeOperations.java)。新增可选 GPU 信息，输出资源键、型号、分配模式、capacity、allocatable、有效已申请量、预估剩余量、观测时间，以及字段未知的原因。缺少遥测样本用空值，保留旧节点 DTO 的 CPU/内存行为。
- [x] **1.2 计算整卡占用并识别维护方**　在集群维度批量读取节点、绑定的非终态 Pod 和可见组件状态，按节点关联。分别记录驱动、Toolkit 期望维护方与观测维护方，采用节点级证据，避免仅凭 Helm 开关归类。区分「硬件待发现」「发现但尚未上报」「已上报」「CUDA 验证通过／失败／未执行」。CPU 节点发现完成且无 GPU 时，省略 GPU 资源卡片。
- [x] **1.3 建立型号与显存规格目录**　建立集群 GPU 规格目录，以稳定 ID 对应产品型号、标称单卡显存、可核验的实测显存、整卡模式、设备资源键和可信节点集合。相同规格跨池合并供给，A100 40 GB 与 A100 80 GB 分行。核实每个目录项的配额执行方式；仅有通用键且缺少集群准入控制时标为「仅支持总量配额」。
- [x] **1.4 展示空卡与单卡显存**　扩展 [节点列表](../../../platform-web/src/views/NodeView.vue)、[节点详情](../../../platform-web/src/views/NodeDetailView.vue) 与[节点目录](../../../platform-web/src/stores/nodeCatalog.ts)。以同一读模型提供稳定规格 ID、型号、单卡显存档位、驱动实测容量（MiB）、可信整卡池标签和卡数，调度预览按当前集群与用户权限查询。已有 DCGM Exporter 且平台监控能取得数据时，按实际分配的设备 UUID 在详情中展示单卡总显存、已用／可用显存及采样时间；无数据时显示采样状态。
- [x] **1.5 验证计量边界**　扩展 `CoreV1NodeConverterTest`、`CoreV1NodeOperationsTest`。断言双卡节点已绑定一张时显示 2／1／1（可调度总量／已分配／剩余）；覆盖终态与终止中 Pod、init 阶段峰值、可重启 init sidecar、limits 默认请求、无权列 Pod、共享模式复用原键。只读或 CPU 集群测试不得依赖安装 Operator。

**阶段验收**　同一集群两个池的 RTX 4090 24 GB 在目录中合为一行；A100 40 GB 和 80 GB 各占一行。双卡节点绑定一张时显示剩余一张。共享模式或显存未知时能看出原因，结果可供阶段 3 和阶段 4 使用。

**实施记录（2026-12-10）**　管理员通过节点管理查看目录，接口为 `POST /nodes/gpu-inventory?clusterId=…`，沿用 `platform:cluster:manage`。返回同次盘点的 `nodes` 和 `specs`。目录的可调度总量和预估剩余只汇总 Ready 且未封锁的 Linux/containerd 节点。任一参与汇总的节点缺少用量时，该规格剩余显示未知。通用资源键显示「仅支持总量配额」。

外部设备插件可沿用 GFD 的型号、显存与共享策略标签。需要管理员补充基线时，使用 `platform.node-restriction.kubernetes.io/` 前缀下的 `gpu-pool`、`gpu-mode=whole`、`gpu-memory-gb`；独立资源键通过 `gpu-resource-domain` 与 `gpu-resource` 对应节点真正上报的域名和资源名称。NFD 安装在自定义命名空间时可用 `gpu-nfd-namespace` 指向其盘点来源。这些标签应由集群管理员维护。目录会核对整卡选择条件和资源键在全体节点的使用情况。

已通过节点与 Pod 快照回归、Vue 类型检查、生产构建和 Chrome 页面验证。浏览器用例覆盖整卡剩余量、规格目录、节点详情、设备 UUID 与工作负载关联，以及纯 CPU 节点。真实集群的 DCGM 采样和硬件 CUDA 实测尚待现场验证，CUDA 验收任务归入阶段 3。

## 阶段 2　Operator 安装、升级与已有组件复用

**前置条件**　复用现有 Helm 安装引擎。本阶段的 Chart、配方和预检可与阶段 1 并行。

**交付物**　组件中心的安装、升级、外部安装探测、所有权说明和操作记录。

- [x] **2.1 固定版本并登记兼容范围**　已锁定 `v26.7.3`，目标集群按该版本的官方矩阵核对。按[仓库目录约定](../../../k8s-server/src/main/resources/charts/components/README.md)将官方 Chart、依赖、来源与摘要入库到 `k8s-server/src/main/resources/charts/components/gpu-operator/<版本>/`。组件级 README 写安装策略、特殊路径、升级与迁移；版本 README 列硬件／OS／内核／Kubernetes／containerd 支持条件、默认驱动及实测组合。发布页展示该版本的说明和来源链接。[NVIDIA 26.7 支持矩阵](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/platform-support.html)
- [x] **2.2 注册组件及健康探测**　在 [ComponentRecipeCatalog](../../../platform-api/src/main/java/com/coding/platformapi/components/ComponentRecipeCatalog.java) 注册固定 release、命名空间 `gpu-operator`、主 release 与 Chart 应用版本。在 [ClusterComponentCatalog](../../../platform-api/src/main/java/com/coding/platformapi/components/ClusterComponentCatalog.java) 注册 `gpu-operator`。以实际渲染得到的控制器 Deployment 名称／镜像判定安装存在性；区分存在、就绪和版本。分别探测节点上报的 GPU 能力。
- [x] **2.3 预检安装冲突和权限**　扩展 [ComponentInstallService](../../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java) 的只读预检。识别外部 Operator（含自定义命名空间）、独立插件和 NFD，检查节点运行时种类与版本、命名空间特权 Pod 策略等安装前提。探测范围不足返回未知与缺失权限；遇到同节点同资源的重复注册，提示复用已有能力或先迁移。沿用平台已有外部安装保护。
- [x] **2.4 提供驱动及 Toolkit 安装选项**　在 [ClusterComponentsPanel](../../../platform-web/src/components/cluster/ClusterComponentsPanel.vue) 通过现有可编辑字段接入 driver、Toolkit、NFD 和运行时路径。已运行 NFD 时写入 `nfd.enabled=false`。明确每项是集群配置或节点现状，显示 Toolkit 可能写配置和触发重载。运行时非标准路径使用管理员确认的 config/socket 值。升级和重试沿用上次成功的显式策略，避免默认值重新开启外部维护项。
- [ ] **2.5 验证消费级与预装节点策略**　在安装预检中允许 GeForce 消费级显卡接入同一套 Operator。已装可用驱动的消费级节点默认建议复用宿主机驱动，Device Plugin 交给 Operator；Toolkit 按镜像基线选择。用 4090 与 A100 共存的集群测试，确认「官方矩阵未列出」允许继续，且复用策略不会意外关闭其他池的驱动管理。
- [ ] **2.6 验证重试及无卡集群**　扩展 `ComponentRecipeCatalogTest`、`ClusterComponentCatalogTest`、`ComponentInstallServiceTest` 与 `ChartBundleTest`。覆盖新装、外部安装、只有独立插件、自定义命名空间、无权限、安装失败重试和保留显式关闭项。核对 `helm template` 渲染及 dry-run 结果；纯 CPU 测试集群能展示控制器状态和零个已发现 GPU 节点。

**阶段验收**　在非生产集群留下两份操作记录：一份展示首次安装及节点组件就绪情况，一份展示对已有插件或 Operator 的复用判断。验收覆盖外部命名空间、预装驱动以及 CPU 节点。兼容性信息附版本和来源，Helm 成功与节点验收结果分别记录。

**实施记录（2026-12-10）**　集群管理员在「集群详情 → 集群组件 → NVIDIA GPU Operator」可查看预检、安装、编辑、升级与操作记录。平台 release 为 `platform-gpu-operator`，命名空间为 `gpu-operator`。安装会复查外部 Operator、独立设备插件和 NFD 的归属。点击「记录复用」只保存观测证据，外部发布继续由原维护方升级。已确认预装的驱动和 Toolkit 可按节点基线复用，混合池保留其他节点的部署策略。内置版本的镜像使用上游仓库。[组件安装与迁移](../../../k8s-server/src/main/resources/charts/components/gpu-operator/README.md) · [版本与兼容性](../../../k8s-server/src/main/resources/charts/components/gpu-operator/v26.7.3/README.md)

2.5 和 2.6 已完成本地验证。节点快照覆盖混合 RTX 4090/A100、全池预装、混合 Toolkit、纯 CPU 和读取权限不足。实际 Helm CLI 已验证安装渲染、客户端 dry-run 与升级钩子。仍需在指定非生产集群取得首次安装、已有组件复用两份现场操作记录，并核对节点实际就绪情况。节点池 CUDA 计算验收在阶段 3 执行。

## 阶段 3　节点池 CUDA 自动验收

**前置条件**　阶段 1 的节点与规格信息，以及已经运行的设备插件。新建 GPU 栈使用阶段 2；存量集群可直接使用已识别的外部栈。

**交付物**　代表节点 CUDA Job、可恢复的验收记录、官方支持与本平台实测两栏。

- [x] **3.1 按节点池和实际配置取样**　在 platform-api 观测新池首次上报整卡、首次纳管和升级后的**实际**组件版本。以集群 ID、可信的池标识、型号、单卡显存档位与架构、实际驱动、Operator、Toolkit、Device Plugin 及运行时配置基线生成验收分组。同池两种架构或同型号两种驱动各产生两组；相同配置合并。池归属或关键配置缺失时只保留节点级结果。记录代表节点和实际 GPU，防止单节点混装时把另一型号也标成通过。
- [x] **3.2 创建可恢复的验收任务**　在 platform-data 持久化分组、尝试次数、状态和证据。对相同组的进行中尝试去重；在 k8s-server 按集群、平台验收命名空间和稳定 Job 名称创建或恢复 `batch/v1 Job`。重试前核对已有 Job 的身份，平台重启后能恢复观察。把组件操作成功和 CUDA Job 结果分别记录，升级过程中旧版本任务的迟到回报只更新旧记录。
- [x] **3.3 申请空闲卡并验证 CUDA 计算**　挑选 Ready、可调度、有空闲整卡的代表节点，用硬节点选择条件定位目标，保留默认调度器。测试容器申请一张目标规格对应的实际设备资源，沿用该池的硬约束，使用经目标架构验证的固定摘要镜像运行 CUDA 运算并校验数值。设置运行时限和非抢占策略。没有空闲卡或选点后卡被业务占用时，展示「等待空闲 GPU」并在容量变化时重新选点，限制并发及重试频率。
- [x] **3.4 归档证据、释放设备与复测**　验证 Job 完成状态、运算结果、实际节点和卡型；持久化设备 UUID、镜像摘要、版本、Job UID、时间和错误摘要。区分「待验收」「等待空闲 GPU」「验收中」「通过」「计算失败」「验收受阻」，超时也要留存原因。先归档证据再清理 Job／Pod，确认终态释放测试卡。修复后支持重新验收，完整日志按集群管理权限读取。
- [x] **3.5 展示验证结果及适用范围**　在组件页与节点池详情展示两个独立字段，并向阶段 6 的工作负载选择器提供相同字段。官方栏保存当前版本的矩阵出处及匹配结果；平台栏只读本集群、本池、当前配置的验收记录。测试两种交叉状态：「官方矩阵未列出／整卡可用」和「官方支持／验收受阻」。社区案例、其他集群或升级前的通过记录均不得填入当前实测栏。同组其他节点注明代表节点及完成时间。

**阶段验收**　在一个有空卡的代表节点完成实际计算并留下 Job UID、设备 UUID 和镜像摘要。卡忙时等待，释放后自动继续；升级仅使涉及的配置重新待验收。没有现场覆盖的卡型明确列为未实测。

**阶段三功能实现（2026-12-10）**　后台默认启动 30 秒后开始盘点，此后每轮间隔 60 秒。可通过 `platform.gpu.validation.initial-delay-ms` 和 `platform.gpu.validation.interval-ms` 调整。尚未上报整卡的集群展示空状态，后台不会为它创建验收命名空间或 Job。已上报但空闲数为零的配置保留等待记录。已有外部设备插件的集群也可参加验收。

每个集群同时执行一个验收 Job。默认调度器按规格标签和代表节点名称调度，申请一张实际资源键对应的设备，使用专用低优先级、非抢占的 PriorityClass。探针使用按 Linux amd64/arm64 清单摘要固定的 NVIDIA CUDA 开发镜像，在容器中编译代码、运行 GPU 计算并逐项比对 256 个输出。节点需要能拉取 `docker.io/nvidia/cuda:12.4.1-devel-ubuntu22.04` 对应架构的固定摘要镜像。Job 的 900 秒时限包含调度和镜像拉取时间。某次选点后资源被抢先占用时，归档原尝试并清理 Job，容量允许后最多重选三次，此后支持手动重测。

管理员在「集群组件 → CUDA 验收」、节点管理的节点池列表和节点详情查看官方矩阵、当前结果、代表节点、设备 UUID、镜像、版本和历史日志。当前状态通过 `POST /cluster/gpu-validations` 查询；传 `groupKey` 查询该配置的历史，`/retest` 重测，`/log` 按集群与记录 ID 读取归档日志。存量数据库应用 [GPU 验收迁移](../../../platform-data/src/main/resources/db/migration/V2026_12_10_6__gpu_validation.sql)。新装数据库已包含相同的表和管理员权限行。

需要跨节点复用结果时，运维在 `platform.node-restriction.kubernetes.io/` 前缀下维护 `gpu-pool` 和已核实的 `gpu-runtime-baseline`；使用专门 RuntimeClass 时再填 `gpu-runtime-class`。宿主机维护 Toolkit 时可提供 `gpu-toolkit-owner=host` 与 `gpu-toolkit-version`。多卡节点通过已核实的 `gpu-single-spec=true` 表示所有设备属于同一规格。缺少关键版本或同规格证据时，结果仅归属于受测节点。已有业务节点的配置或驱动变化会生成新的验收分组。

现场验收仍待接入目标 GPU 集群；模拟测试结果不会写入业务集群的验收历史。

## 阶段 4　命名空间分规格配额执行

**前置条件**　阶段 1 的规格 ID、资源键、整卡模式和可信节点集合。可与阶段 3 并行，用隔离的测试 NS 和测试额度验证。

**交付物**　按集群、NS、规格计算额度的后端接口，准入执行和用量对账，以及集群是否具备分项执行能力的结论。

- [x] **4.1 定义三种执行能力**　按集群与规格记录独立资源键、通用键并具备准入、仅总量三种能力。对前两种提供分项上限、用量来源和生效状态；对仅总量的外部集群保留只读展示。
- [x] **4.2 落实独立资源键配额**　对已实际暴露独立规格键的设备插件，以 Kubernetes 原生 ResourceQuota 写入各规格的 `requests.<资源键>`，防止未获批的键或通用键绕过。检查规格映射对整卡唯一，逐项核对 Node 上报和配额生效。未批准的规格即使不存在 quota 键，准入也应拒绝。
- [x] **4.3 落实通用资源键的准入和对账**　默认 Operator 及仅有通用键的外部集群：为受管 NS 实现覆盖直接 YAML 和各控制器的 Pod 准入。将已获批规格解析为硬约束与有效卡数，拒绝缺失或矛盾的规格、无法辨别设备的混装节点和越权直接绑定。对多行额度在同一事务内校验并预占，按实际 Pod 身份关联；覆盖并发创建、重复回调、dry-run、准入后创建失败、终态／删除及服务重启，通过集群对象对账回收孤立记录。验收时同一剩余额度只能被一个并发 Pod 获得。准入服务不可用时受管 GPU 请求不得越过分项限额。
- [ ] **4.4 验证并发与故障恢复**　测试 NS 设置 4090 配额 1 张，同时创建两个各需 1 张的 Pod，仅一个获得额度；其 Pending 时继续占额，终态或删除后可重新使用。再测试 dry-run、控制器创建、准入后落库失败或 Pod 未创建、重启重试、权限不足。核对额度和实际对象收敛，在阶段 5 开放审批前保存测试结果。

**阶段验收**　两条支持的执行路径分别通过超额与释放测试；无法部署准入的通用键集群返回「仅支持总量配额」。同 NS 多规格用量独立，界面、直接 YAML 和控制器遵守相同约束。

**阶段四功能实现（2026-12-10）**　管理员从「命名空间详情 → 资源配额 → GPU 分规格配额」读取或设置整卡上限。查看需要 `platform:cluster:manage`。首次授予通用键额度前，先在目标命名空间点「启用 GPU 准入」并通过回调探针。启用后，缺少获批规格的新增 GPU Pod 会被拒绝，迁移现有业务时应预先盘点存量 Pod。单卡显存档位由规格 ID 标识，剩余额度以张显示，实际可调度空卡由节点目录提供。

| 管理接口（POST） | 请求与执行结果 |
|---|---|
| `/cluster/gpu-quotas` | 提交 `clusterId`、`namespace`，读取命名空间 UID、版本、规格、执行能力、已用、剩余额度及已有通用键总量上限。 |
| `/cluster/gpu-quotas/enable-admission` | 携带查询返回的 `namespaceUid`、`revision`，注册该命名空间的验证回调。验证失败时保留错误供排查。 |
| `/cluster/gpu-quotas/apply` | 同时提交身份与版本、`limits`（规格 ID 到目标张数）、`revoke`（显式撤销的规格 ID）。支持一次更新多行。已获批规格可在使用中设零或撤销，存量 Pod 继续占用至释放。其他正数目标低于存量占用、规格证据变化、身份或版本过期会拒绝写入。 |

独立资源键使用专有 ResourceQuota 和本地 ValidatingAdmissionPolicy 及 Binding，需要目标集群提供 `admissionregistration.k8s.io/v1` 对应资源和管理权限。仅使用通用键时，通过实际 dry-run 验证的外部 webhook 执行分项限额，原生 ResourceQuota 执行总量。两种路径均保留现有 `default` 和第三方配额。读取原生额度需核对 `status.hard` 与 `status.used`；回调路径另行核对准入账本。刚提交或集群暂未确认的版本显示「等待生效」，后台按 `platform.gpu.quota.policy-retry-ms` 重试，默认 60 秒。无法归集既有 GPU Pod 时先处理其规格与节点证据。

后台也会定期复核已生效的版本。节点规格映射变化或所需回调验证失败时，控制面可写的情况下会把平台专用 GPU 配额收紧至零；恢复验证后重新应用目标额度。对于 FPGA、网络设备等其他扩展资源，所有发布该键的节点都须有管理员维护的非 GPU 证据。例如 `network.example/rdma` 使用 `non-gpu.network.example.node-restriction.kubernetes.io/rdma=true`。集群应启用 NodeRestriction 并限制节点标签管理权限，才能信任此类标记。

存量数据库依次应用 [额度账本迁移](../../../platform-data/src/main/resources/db/migration/V2026_12_10_7__gpu_quota.sql) 和 [期望版本及管理员权限迁移](../../../platform-data/src/main/resources/db/migration/V2026_12_10_8__gpu_quota_policy.sql)。首次部署时按 [回调证书与 apiserver 配置](../../../k8s-server/README.md) 建立双向认证。对已获准但未写入 Kubernetes 的请求，自动回收需要运维核实整个控制面的最长创建时限，详见 [预占回收说明](gpu-quota-ledger-operations.md)。

**本地验收记录（2026-12-10）**　Maven 定向回归共 89 项通过，无失败和跳过。H2/MyBatis 使用两个账本服务实例争用同一额度，验证仅一个成功，并覆盖 dry-run、存量归集、使用中冻结与撤销、终态释放、失败创建及命名空间重建。Fabric8 模型和客户端替身验证了直接创建和控制器 Pod、独立资源键及原生配额回读、通用键降级、旧版本拒写及回调身份校验。前端类型检查与生产构建通过。4.4 的真实 API Server 现场记录待补。

**现场验收**　在隔离 NS 先授予一种规格 1 张，分别用直接 YAML 和控制器提交同规格 Pod，记录抢占最后额度的结果、终态或删除后的回收，以及另一规格的独立余额。再验证准入回调失联、两种执行路径的 Kubernetes 事件、原生配额状态和权限拒绝。现场联调结果独立归档。

## 阶段 5　NS 多规格申请、审批与生效

**前置条件**　阶段 4 已提供写入及核验接口，阶段 1 已提供规格目录。

**交付物**　租户多行申请表、管理员审批、NS 配额详情，以及申请执行失败后的重试入口。

- [x] **5.1 扩展申请与审批**　在 [NamespaceRequests](../../../platform-web/src/components/tenant/NamespaceRequests.vue) 的开通、首次 GPU 申请和扩容入口提供可增删的规格行。每行填写目标总张数，展示原上限和当前已用量。沿用 [NamespaceRequestService](../../../platform-api/src/main/java/com/coding/platformapi/services/NamespaceRequestService.java) 的申请项、审批记录和执行重试，在 [NamespaceRequest](../../../platform-data/src/main/java/com/coding/data/models/auth/NamespaceRequest.java) 中保存规格 ID 与展示快照。新增规格允许从零申请，拒绝重复规格和非整数张数。审批时复核目标集群、目录、现行配额及执行能力；执行失败显示原因，全部请求项生效后标记完成，重试幂等。
- [x] **5.2 按规格更新与回读**　扩展 [ResourceQuotaDTO](../../../platform-common/src/main/java/com/coding/common/models/k8s/dto/ResourceQuotaDTO.java)、[CoreV1ResourceQuotaConverter](../../../k8s-core/src/main/java/com/coding/k8score/converter/impl/core/CoreV1ResourceQuotaConverter.java) 和 [QuotaSection](../../../platform-web/src/components/namespace/QuotaSection.vue)，为每行返回规格 ID、上限、已用、剩余、来源和生效状态。用量按执行方式读取；缺样返回未知。更新按规格 ID 合并，跳过缺省行，区分设零、撤销和原有标量配额。保留其他命名空间资源键。
- [ ] **5.3 验证多行申请**　扩展 `NamespaceRequestServiceTest`、`CoreV1ResourceQuotaConverterTest` 和 `CoreV1ResourceQuotaOperationsTest`。用 RTX 4090 24 GB 目标 4 张、A100 80 GB 目标 2 张演练一单多行和失败重试；用测试控制器创建 3 个各申请 1 张 4090 的副本，预期 4090 已用 3／剩余 1，A100 已用 0／剩余 2。再并发申请最后一张，只允许一个通过；终态后可复用。补验 CPU-only 更新、显式设零、撤销、未授权 YAML、同规格跨池扣额及不同显存档位隔离。

**阶段验收**　同一张申请单将 4090 的目标总量从 2 调到 4、首次开通 A100 2 张。生效后按规格展示用量和余额；中途失败可定位、重试不会叠加额度。旧客户端只改 CPU 时 GPU 额度仍保留。

**阶段五功能实现（2026-12-11）**　租户在「已分配命名空间」中打开「申请命名空间」或「申请配额扩容」，逐行选择型号与单卡显存、填写目标总张数。申请中可以同时包含常规配额和 GPU，也可只申请 GPU。租户点击「GPU 配额」查看本空间已授权规格的上限、已用、剩余与来源，以及现有通用键总上限。平台管理员在「租户申请审批」核对提交快照和当前额度，再批准整单或填写驳回原因。

| 操作 | 执行与核验 |
|---|---|
| 读取可申请规格 | `POST /namespace-requests/gpu-options`。开通时提交启用集群 ID，扩容时只提交分配 ID；服务端按登录租户解析实际集群和命名空间。审批人通过 `POST /namespace-requests/review-gpu?requestId=…` 核对申请对象。 |
| 提交申请 | 现有 `/namespace-requests/submit` 新增可选 `gpuItems` 数组。每行提交 `specId`、`targetValue` 和 `baseline`。从未授权的规格使用 `baseline: null`，已授权且上限为零时传 `0`。型号、显存、来源、已用与命名空间身份由服务端记录。 |
| 首次启用通用键 | 已配置回调且集群接受注册 dry-run 时，目录显示「审批时启用并核验准入」。批准后在实际目标空间完成双向认证的回调挑战，成功才写入分项额度。仅总量和不可识别的规格无法选择。新空间在 GPU 配额生效后发放租户 RoleBinding。 |
| 执行与重试 | 审批前复核所选行基线、型号、资源键、显存档位和执行能力。执行按命名空间 UID、版本及绝对目标提交，重试先读取实际状态。GPU 与常规配额混单还需核对常规 ResourceQuota 的 `status.hard`。等待集群确认时在原审批身份下每 5 秒再检查一次，最多 12 次，重启或超时后可人工重试。 |
| 处理失败 | 页面保留原审批人与意见，显示执行人、失败原因。管理员可重试或对已失败的 GPU 申请填写原因并结束执行。已创建空间及已写入的额度保留在命名空间管理中，结束操作不会回滚 Kubernetes 对象。 |

存量数据库执行 [GPU 申请及权限迁移](../../../platform-data/src/main/resources/db/migration/V2026_12_11_1__namespace_gpu_requests.sql)，为申请快照、开通重试所需的 Namespace UID 和两个只读接口授权。新装库已包含相同结构。现有申请、审批、执行重试继续使用原权限。

**阶段五验证记录（2026-12-11）**　后端相关测试 142 项通过，覆盖多规格申请、审批前额度变更、执行重试、并发扣额和命名空间隔离。前端通过类型检查与生产构建。Edge 使用模拟 API 跑通了租户提交 RTX 4090 24 GB 从 2 张扩到 4 张、首次申请 A100 80 GB 共 2 张，以及管理员核对两行后批准。真实 MySQL 迁移、真实集群准入与 GPU Pod 运行仍待现场验收，5.3 保留待验状态。

## 阶段 6　工作负载发布、应用发布与调度诊断

**前置条件**　阶段 5 的已获批规格与生效额度、阶段 4 的准入、阶段 1 的节点快照。展示阶段 3 提供的实测状态，待验收状态照实呈现。

**交付物**　两条发布入口、GPU 调度预览和部署后按原因展示的诊断信息。

- [x] **6.1 在工作负载编辑器选择规格**　在 [ResourcesEditor](../../../platform-web/src/components/workload/ResourcesEditor.vue) 增加整卡数量输入；在 [WorkloadEditorView](../../../platform-web/src/views/resource/WorkloadEditorView.vue) 列出当前 NS 已获批的具体型号与单卡显存，允许按最低单卡显存筛选，保存明确的规格 ID 和数量。相同规格自动匹配多个合格节点池。沿用 `ResourcesDTO.limits/requests` 的资源映射和原生调度字段。新增或删除平台生成的标签约束时保留用户已有选择器、亲和性与其他扩展资源；同键已有冲突值时提示用户处理。
- [x] **6.2 校验容器申请**　在 [WorkloadValidator](../../../platform-api/src/main/java/com/coding/platformapi/services/validation/WorkloadValidator.java) 校验主容器与 init 容器的 GPU 请求。整卡表单写入正整数 limit；显式 request 必须带有同值 limit。旧对象中用于表达无申请的零值在回读时按无申请处理。编辑其他资源后验证往返转换，无损保留用户原有的自定义资源。
- [x] **6.3 接入应用服务与灰度发布**　将主容器的每副本卡数和已选规格 ID 接入 [AppResourcesForm](../../../platform-web/src/components/app-release/AppResourcesForm.vue)、[AppServiceDesired](../../../platform-api/src/main/java/com/coding/platformapi/app/AppServiceDesired.java) 和 [AppWorkloadValues](../../../k8s-server/src/main/java/com/coding/k8sserver/app/AppWorkloadValues.java)。正常及灰度发布共用字段规范、节点约束和校验。每个新 Pod 只计入实际选中规格，变更规格时重新校验。用 `AppServiceDesiredTest` 和 `AppWorkloadValuesTest` 覆盖旧配置、重发、灰度、清除 GPU 和保留原有 CPU/内存配置，核对最终渲染的 Pod 模板。
- [x] **6.4 回归资源往返编辑与混合池选择**　通过表单和直接 API 分别提交非法小数、只有 request、request 与 limit 不同的配置，检查错误对应到具体容器。仅使用节点标签的普通 CPU 工作负载仍可保存。启用整卡时若同名共享／未知资源可能被选中，必须落实可区分整卡池的硬约束；无法限定时给出补标签提示。外部共享工作负载继续按原生资源读写。
- [x] **6.5 核对消费级与数据中心卡的发布结果**　在资源编辑和应用发布两条路径验证消费级卡与数据中心卡使用相同的获批规格选择器。默认设备插件写入通用键、规格标识和可信硬约束；独立键模式写入对应规格键。覆盖卡型未列入官方矩阵、当前配置实测状态、配额用尽且其他规格有余额，校验无隐式换卡。
- [x] **6.6 计算可调度节点**　用节点快照和最终 PodSpec 生成只读预览。先算单副本有效请求，按 Ready、cordon、资源模式、nodeSelector、required 节点亲和性、不可容忍的硬污点与单节点剩余量给出候选数及排除原因。required 的多个 term 按 OR，term 内表达式按 AND，与 nodeSelector 同时满足。preferred 仅参与偏好说明。其他调度插件、存储拓扑、Pod 间亲和与调度瞬时变化标为未覆盖。
- [x] **6.7 校验直接绑定节点**　在原有 `nodeName` 输入处同步检查。目标节点确认为 CPU 或与明确的整卡／型号要求冲突时，前后端均提示并拒绝经平台提交；指定目标无法核验获批规格时拒绝该直接绑定并提示改用调度器。对普通选择器当前无候选、余量不足等可随时间恢复的情况给警告，允许等待或扩容。预览一次使用一份带时间的快照，不承诺预留容量。
- [x] **6.8 区分准入、调度和运行错误**　把工作负载详情与 [Pod 详情](../../../platform-web/src/views/resource/PodDetailView.vue) 的诊断关联到具体对象。Pod 存在时展示 `FailedScheduling`、kubelet 与启动事件；若配额导致 Pod 创建失败，从 ReplicaSet、Job 等实际创建 Pod 的控制器读取 `FailedCreate`。按目标集群、命名空间与对象 UID 查找，保留原文、原因和发生时间。没有事件或读取受限时明确显示状态。
- [ ] **6.9 验证多卡必须同节点满足**　用 2 台各剩 1 卡的 GPU 节点和 1 台 CPU 节点测试：单副本申请 2 卡应报告单节点不足；两个各申请 1 卡的副本可以分别匹配。依次加入 CPU-only 选择器、软／硬亲和、硬污点和直接指定 CPU 节点，逐项核对预览和提交策略。部署后比较真实事件，确认不会把配额拒绝显示成资源不足。

**阶段验收**　从租户申请到普通发布、灰度各走一遍。4090 用满、A100 仍有余额时，界面提示 4090 配额不足且保持原规格。单副本需两卡但每台仅空一张时，预览报告单节点不足，Pod 详情可查看真实调度事件。

**阶段六实现（2026-12-11）**　工作负载编辑器在「基础信息 → GPU 整卡规格」选择型号和显存，在主容器及初始化容器的资源栏填写张数。应用服务和灰度发布在「资源与命令」选择同一份获批规格，填写主容器每副本的张数。发布时按当前命名空间重新核对额度与节点约束。已有应用无需补填 GPU 字段。

| 查看位置 | 可核对的内容 |
|---|---|
| 发布表单 | 当前 NS 的生效额度、具体型号和单卡显存、官方矩阵记录、当前配置的验收状态。切换规格会重新计算预览。 |
| 调度预览 | 单个 Pod 的整卡需求、硬条件匹配数、单节点最大剩余、当前候选数和排除原因。不同节点的卡不能拼给同一个 Pod。候选数与命名空间余额独立计算。 |
| 工作负载、Pod 详情 | 查看当前对象 UID 及控制器所拥有子对象的事件。Pod 尚未创建时检查 ReplicaSet、Job 等创建者的 `FailedCreate`。Pod 创建后查看 `FailedScheduling` 或容器启动、设备挂载等原始事件。 |
| 应用详情的事件页签 | 按应用对象 UID 筛选 Kubernetes 事件，按服务、阶段、原因、发生时间显示。权限不足、集群读取失败与当前无事件分别提示。 |

存量数据库需执行[发布与诊断权限迁移](../../../platform-data/src/main/resources/db/migration/V2026_12_11_2__gpu_publication.sql)。发布权限对应两个只读接口 `POST /workloads/gpu-options` 和 `POST /workloads/gpu-preview`。对象诊断沿用现有工作负载、Pod 详情权限。自定义 Kubernetes Role 还需具备相应命名空间事件和子控制器的读取权限。

**阶段六验证记录（2026-12-11）**　后端 clean 构建通过本阶段及相关回归 346 项，前端规格与资源往返测试 7 项通过，Vue 类型检查和生产构建通过。Helm 4.2.0 渲染并解析了灰度 Deployment 的 4090 通用键和 StatefulSet 的 A100 独立键。Edge 使用模拟 API 验证了工作负载保存时保留自定义资源、应用每副本两卡、灰度对话框提交获批型号、预览失败原文，以及创建失败、调度失败和权限不足的展示。本地 Kubernetes API 夹具覆盖了同名对象重建、滚动更新期间同清单重试及另一规格灰度。扩大回归时，两项旧的工作负载可观测性权限测试因基线已缺少其引用的历史 SQL 文件而失败，未计入上述 346 项。

**待现场验收（6.9）**　在试点集群部署两个各空闲一张卡的合格节点，比较单 Pod 两卡和双副本各一卡的预览与调度结果。再分别触发配额拒绝、硬污点和容器启动失败，核对事件对象、发生时间与原文。当前记录仅涵盖本地模拟与模板渲染，尚未在真实集群运行 GPU Pod 或执行存量 MySQL 迁移。

## 阶段 7　存量迁移、试点与恢复

**前置条件**　阶段 2 的管理策略、阶段 3 的实机验证，以及阶段 4 至 6 的租户使用链路可在试点环境运行。

**交付物**　旧配额迁移清单、节点池分批接管与恢复记录、非生产端到端验收报告。

- [ ] **7.1 盘点存量并对账**　迁移已有通用配额的 NS：保留原总上限和运行中 Pod，按可核实的规格盘点占用；无法归类的存量任务列出供核对。管理员批准拆分后再切换，切换前完成基线用量对账。外部集群缺少准入权限且没有独立键时仅展示总量能力并说明开通条件。
- [ ] **7.2 试点接管并演练恢复**　按下表先验证一批代表节点，保存原节点镜像、运行时配置、插件策略和业务验证结果。演练回退后重新核对卡数、作业和规格余额。
- [ ] **7.3 完成发布验收**　执行下方回归命令和场景矩阵，记录实际版本、已通过的测试及因环境缺失而未验证的项，再决定试点推广范围。

**阶段验收**　试点业务镜像成功运行，原有任务与配额可对账，回退后设备重新注册且可申请。报告分别标明自动化测试、Helm 部署、真实硬件和恢复演练的结果。

### 节点池迁移与恢复步骤

| 步骤 | 运维动作 | 放行或恢复依据 |
|---|---|---|
| 盘点 | 按节点池记录卡型、实际驱动、Toolkit、containerd 配置和 socket、已有插件、共享状态、镜像来源、在跑 GPU 作业及基线版本。 | 标明来源未知项。留存现有配置、组件版本和可恢复镜像。 |
| 试点 | 优先新建一个标准节点，启用目标策略。原地迁移时先 cordon，等待或迁出 GPU 作业，遵守 PDB 和任务可恢复条件；由节点维护方按原安装方式移除冲突项，复核跳过部署的标签。 | 跨池检查配置作用范围。确认无第二套插件竞争同一设备；旧池继续承担业务。 |
| 验证 | 在目标节点运行指定版本的 CUDA 测试镜像和一项实际业务镜像，记录设备 UUID、节点、镜像、驱动和结果。完成后释放测试卡。 | Node 上报数量符合预期，测试进程完成计算，业务镜像成功执行；按批推进。 |
| 恢复 | 失败时暂停后续批次，使新提交业务回到已验证池。原地节点恢复原镜像或驱动、Toolkit、containerd 配置和原管理策略，再复核设备注册。 | 复测通过后恢复调度。Helm 值回滚只处理组件配置；宿主机软件与配置按留存的基线恢复。 |

### 端到端验证与交付证据

以下命令供功能实现后运行。Maven 命令在仓库根目录执行；前端命令在 `platform-web` 执行。

```powershell
mvn -pl k8s-core,k8s-server,platform-api -am test
npm run type-check
npm run build
```

| 非生产环境验收 | 可观察结果 |
|---|---|
| 纯 CPU 集群安装，再加入兼容 GPU 节点 | 初始显示发现 0 台；CPU 节点仅可能有发现／控制组件。新节点自动注册 GPU，无需重装 Operator。 |
| 存量驱动、存量 Toolkit、非标准 containerd 路径 | 每种维护方式均能展示来源与生效配置。未核实时显示未知，验证失败能定位到节点，普通容器仍能启动。 |
| 同集群两种卡型、不同管理来源 | 型号列表和版本说明能对应到节点。型号硬约束只选合格池，冲突的驱动池选择器应被发现。 |
| GeForce 代表节点首次纳管 | 原有驱动来源可见。平台自动申请 1 张卡、执行并校验 CUDA 计算。通过后页面同时显示「官方矩阵未列出」「整卡可用」，该 NS 获批对应规格后可经常规发布路径按张申请。 |
| 同池两种架构，或同型号分别使用新旧驱动 | 每种配置分别取样。只升级其中一组时，该组旧结果保留为历史，另一组仍显示原结果。可用模拟节点覆盖型号组合，实机在现场已有的代表配置上取样。 |
| 全部卡繁忙、控制器重启、测试镜像拉取失败 | 忙时等待并保留业务；恢复后同一尝试最多一个活动 Job。拉取失败显示受阻原因；重试成功后能看到新证据，测试 Pod 结束后卡可重新分配。 |
| 独立 Device Plugin 或第三方安装的 Operator | 组件来源和节点能力分别可见；具备分规格执行能力时可发布获批规格，仅支持总量时展示该边界。 |
| 同一 NS 使用两种 GPU 规格 | 申请与审批按规格逐行展示。不同池的同规格共扣一项；4090 用尽时保留 A100 余额。拒绝直接提交超额 Pod，切换规格须显式选择。 |
| 同一双卡节点、足够配额、两个独立单卡 Pod | 两个 Pod 均运行并看到不同 GPU UUID。第三个同条件 Pod 等待；删除前两个中的一个后可调度。对运行中的测试容器执行 CUDA 计算，记录结果。 |
| 整卡池和共享池同名上报、节点标签缺失、指标缺样 | 整卡表单能硬约束到正确池或明确阻止无法保证语义的申请。设备计数单位与监控未知值显示正确。 |
| 租户越权或集群状态变化 | 预览只返回授权范围内的信息；禁止访问的集群与命名空间不泄露节点或事件。过期预览仍以实际调度结果为准。 |

交付时记录实际 Chart 摘要、版本组合、部署日志、Node 资源快照、配额和事件、CUDA 验证结果，以及已覆盖和未覆盖的卡型。开发测试通过、Helm 成功和真实 GPU 验收分别记录。
