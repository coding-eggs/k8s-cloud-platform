# GPU 整卡管理与多集群准入整改实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**目标**　关闭分支审查发现的故障路径，使管理员能安全扩池、换址、停用和恢复，租户能按已批型号发布并解释每一张卡的占用。

**架构**　保留应用端口池、Istio 单入口、Calico 来源控制、Kubernetes 原生配额与分规格准入。平台管理授权和期望状态，执行面核对 Kubernetes 实况。GPU 准入自行核对并修复各集群回调地址。应用端口的分配、释放和冷却规则保持不变。

**技术栈**　Java 21、Spring Boot、MyBatis、MySQL、Fabric8、Helm、Vue 3、TypeScript、Python。

**依据**　[整卡管理设计](../specs/2026-12-10-nvidia-gpu-management-design.md) · [原七阶段实施计划](2026-12-10-nvidia-gpu-management.md) · [预占运维](gpu-quota-ledger-operations.md) · [共享入口](../../development/calico-gpu-admission.md) · [证书管理](../../development/cert-manager.md) · [应用发布](../../development/application-release.md) · [集群扩展资源](../../development/cluster-extensions.md)

## 基线与进度

审查基线为 `5136c8d1`。制定计划时分支已到 `43c7cafa`，已有 Webhook 运维、CRD 查询、关联资源和原生准入策略页面。复用这些页面及权限。GPU 托管规则由命名空间配额流程启停，地址同步由 GPU 准入专用流程负责。通用 Webhook 页面仅展示、诊断、跳转。原计划的试点验收归入 5.5，原记录保留。

| 阶段 | 优先级与依赖 | 可独立验收的结果 | 已完成 |
|---|---|---|---|
| [一　准入可靠性](#phase1) | 1.1 为 P0，其余 P1 | 全集群可查，端口错误可单独修复，Webhook 异常时保留原生配额 | 4/4 本地完成，待现场验收 |
| [二　规格与配额](#phase2) | P1，规格映射与 Webhook 异常分开处理 | 等价扩池不减额，异常预占可核实，目录能解释申请资格 | 0/5 |
| [三　证书与权限](#phase3) | P1，沿用 1.5 的依赖检查 | 逐集群识别控制器，CA 授权变化有保护，证书轮换可回退 | 0/5 |
| [四　性能与分层](#phase4) | P1，先固化一至三的行为用例 | 查询无写副作用，慢集群隔离，准入并发不超卖 | 0/5 |
| [五　发布与兼容](#phase5) | P2，5.5 是放量前必验项 | 离线验收和发布配置一致，完成真机、跨集群和回退演练 | 0/5 |
| [整体架构复审](#review) | 五阶段完成后单独开展 | 根据最终代码、数据库和现场证据给出合并与放量意见 | 待复审 |

历史证据仅作为起点。独立副本曾复现原故障撤销场景、2.2、2.3、2.4 的旧行为，3.1 的身份差异经 Helm 渲染确认。其余故障路径需先验证触发条件。原回归通过记录和本计划的验收分开计数。

## 全局约束

- 首版面向 Linux、containerd、NVIDIA 整卡。消费级卡可以纳管。官方支持、平台实测、可申请、当前可调度分别展示。WSL 复用 Windows 驱动和节点侧 Toolkit，首次注册前设置两项跳过标签。
- 用户按型号和单卡显存档位申请整数张数。授权绑定命名空间 UID。保持多规格审批、版本校验、已有 CPU 和内存配额、独立资源键的原生执行能力。
- 管理集群只有一个，且不可停用。沿用已发布应用的一个网关 HTTPS 端口，后台维护入口。应用后端保持 HTTP，不额外分配每集群端口，不修改 API Server 配置，不改变既有网关 Service 的流量策略。
- 单向 HTTPS 下，Calico 约束来源集合，随机路径和网关注入标识选择集群。适用前提是控制面处于同一信任域且入口可观察真实来源。不得宣称具有独立客户端证书级身份保证。日志、页面、审计和测试附件隐藏随机路径、标识、私钥与凭据。
- 不引入新的 Pod 生命周期控制器。组件刷新不执行 GPU 准入维护。cert-manager 续证，用户自行重载或滚动重启，不新增 Secret 全量监听。
- 新功能无需迁移旧业务 GPU 作业。已发布测试库的成员、配额和申请记录仍需保护。每次增量变更同时更新 `platform-data/src/main/resources/db/install.sql` 和 `db/migration/` 下的新脚本，按合入时最新版本顺延。当前已到 `V2026_12_17_1`，不得改写已执行脚本。
- 有新表或列时先扩展兼容结构，回填并校验，再启用新写入。回退时保留审计和待处理记录。权限变化同步校对 API 资源、角色授权和前端入口。

## 复审重点

| 容易漏掉的场景 | 必须观察到的结果 | 对应用例 |
|---|---|---|
| 集群离线期间连续换端口，恢复时手动和定时同步并发 | 离线行显示查询失败，恢复后直接同步到当前发布端口，串行核验 | 1.1 |
| 单个集群新增来源失败，同时另一个集群撤权 | 原策略确认安全时保留原成员，撤销优先，回调不查 Calico | 1.3 |
| 回调超时或规则缺失 | 不自动归零，记录核验异常，恢复后按最新授权同步 | 1.4 |
| 同名命名空间重建，旧请求最后才完成 | 旧 UID 的授权、预占和清理不转给新空间 | 1.4、2.3 |
| 控制器更换服务账号，管理员仍可提交证书 | 必须验证证书实际签发和续期成功 | 3.1、3.2 |
| 只有一张卡，滚动更新中重试同一发布 | 不重复扣卡，不自动停机，解释周转需求 | 5.3 |

## 文件索引与执行规则

下文用仓库唯一文件名定位现有文件。Java 类名省略 `.java`，测试与同包生产代码对应。建议新增的名称是实现接口约定，实施前先核对并发提交，优先扩展同职责代码。

| 目录 | 职责 |
|---|---|
| `platform-api/src/main/java/com/coding/platformapi/services/` | 业务权限、申请审批、端口分配、组件和集群生命周期 |
| `k8s-server/src/main/java/com/coding/k8sserver/{services,components,app,configs}/` | 观测、对账、准入、证书、发布执行和运行配置 |
| `k8s-core/src/main/java/com/coding/k8score/{operations/core,converter/impl/core}/` | Kubernetes 原生操作、节点转换、调度和配额规则 |
| `platform-common/src/main/java/com/coding/common/models/{k8s/dto,k8s/gpu,app}/` | 规格、证据、额度、放置和发布数据契约 |
| `platform-data/src/main/java/com/coding/data/{mapper,models}/`、`platform-data/src/main/resources/mapper/` | 持久化、锁、版本条件更新和恢复 |
| `platform-web/src/{views,components,utils,api}/` | 配额、发布、组件、证书、诊断入口和交互测试 |

每项按“先复现 → 实现 → 验收 → 提交”执行。首步在列出的测试类中加同名方法，固定旧行为与期望的差异。若最新分支已满足要求，保留回归用例并记录对应提交，不强行修改生产代码。下列 PowerShell 命令从仓库根目录执行，`$case` 使用各项给出的测试名。新增用例名称为计划值。

```powershell
$case = 'GpuAdmissionGatewayTest#reportsAllClustersAgainstPublishedIngress'
mvn -pl k8s-server,platform-api -am "-Dtest=$case" "-Dsurefire.failIfNoSpecifiedTests=false" test
# 每阶段回归，检查目标测试实际执行数以及 Failures / Errors
mvn -pl k8s-server,platform-api -am "-Dtest=*Gpu*Test,*Ingress*Test,*Certificate*Test,*Calico*Test,*TenantScheduling*Test,*ClusterServiceTest,*ClusterAvailability*Test,*TenantMember*Test,*Tls*Test,*Istio*Test,*ComponentInstall*Test,*NamespaceRequest*Test,*AppGateway*Test,*ControlPlane*Test,*Admission*Test" "-Dsurefire.failIfNoSpecifiedTests=false" test
npm --prefix platform-web run type-check
$files = Get-ChildItem platform-web/src/utils/__tests__/*.test.ts | Where-Object Name -match 'Gpu|Tls|Istio|Certificate|Calico|ControlPlane'
node --experimental-strip-types --test $files.FullName platform-web/src/utils/clusterInstall/__tests__/workers.test.ts
python -B -m unittest discover -s scripts -p test_harbor_replication.py
python -B -m unittest discover -s platform-web/src/utils/clusterInstall/__tests__ -p test_worker_inventory.py
git diff --check
```

每项验收需记录实际断言、测试结果和提交号。单测未执行不算通过。每阶段单独发布验证，按实际影响构建共享模块，升级 k8s-server、platform-api 和 platform-web。涉及 Kubernetes、MySQL 并发或硬件的用例标记现场结果，未运行保持未勾选。故障演练限定在隔离测试集群、专用命名空间和测试端口。

<a id="phase1"></a>
## 阶段一　准入可靠性与生命周期

原 1.2 已并入 1.1，后续任务沿用原编号。复用 GPU 配额维护任务，不增加定时全量巡检。1.3 与 1.4 完成后联合验证白名单异常及回调恢复。

### 1.1　GPU 准入总览与端口同步

**改动入口**　ClusterView.vue、GpuAdmissionOverview.vue、ClusterDetailView.vue、ClusterController、ClusterService、K8sLifecycleClient、GpuQuotaController、GpuAdmissionOverview、GpuAdmissionGateway、GpuAdmissionPorts、GpuAdmissionRoute、GpuQuotaWebhookRegistration

- [x] **复现**　在 [GpuAdmissionGatewayTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuAdmissionGatewayTest.java) 补充 `reportsAllClustersAgainstPublishedIngress` 和 `syncsLatestPortAfterReconnect`。入口从 20081 改到 20082，A、B 仍用旧端口，C 离线，D 未启用。再改到 20083，C 恢复后应从 20081 直接同步到 20083。
- [x] **先跑用例**　`$case = 'GpuAdmissionGatewayTest#reportsAllClustersAgainstPublishedIngress+syncsLatestPortAfterReconnect'`，按文首命令确认两个用例均已执行，记录未满足的断言。
- [x] **实现总览**　平台管理员打开「集群管理 → GPU 准入」或刷新时，按登记的应用和服务身份查询管理集群中 k8s-server 当前发布的 HTTPS 入口，核实监听后在顶部展示域名和端口。按权限分批读取所有可管理集群，限制并发和超时。只读查询不触发写入或 dry-run。
  - 仅列出 GPU 准入 Webhook，按集群展示规则名称、实际回调域名及端口、状态和操作，不展示数量。多个命名空间分行展示。点击名称复用集群详情关联跳转，按集群、类型、配置名、配置 UID 和规则名重读并打开详情。对象被替换时提示刷新。隐藏随机路径和标识。
  - 逐条与当前发布端口比较，显示「端口正常」或「端口错误」。无法核实入口时提示「无法确认当前 HTTPS 端口」并禁用同步。查询失败保留集群行、脱敏原因和重试入口。无登记且查实无规则才标「未启用」。应有规则缺失单独提示。无实际对象时不生成链接。
- [x] **联动同步**　端口错误时提供「重新同步地址」。仅有 Webhook 维护权限的平台管理员可操作，服务端按集群鉴权并审计。前端只提交集群 ID，手动和定时同步复用同一逻辑，同一集群串行执行。
  - 每次执行前重查当前端口、监听和路由。复用 `moveEndpoint` 核验托管归属、命名空间 UID、规则、域名和路径，仅修正目标集群中端口错误的托管规则。缺失或归属异常时提示转专用流程，不自动创建、接管或删除。
  - 按 Kubernetes 资源版本更新，回读并做 dry-run，逐项反馈结果并刷新本行。完成时复查当前入口，期间再次换端口则按最新实况重试，不将过时结果报为成功。不保存端口变更历史，不新增端口版本机制。
- [ ] **验收**　重跑两个用例。A、B 同指旧端口仍各报「端口错误」，C 显示「查询失败」，D 显示「未启用」。C 恢复后只更新 C。验证详情直达、部分命名空间失败、重复点击、手动与定时任务并发及同步中再次换址。端口正常与回调验证通过分别判断。
- [ ] **回退与提交**　可撤下总览和手动入口，保留原单集群查看及后台自动重试。确认不影响应用端口分配、释放和冷却。记录结果，单独提交 1.1。

**风险边界**　长期离线的集群不占用原端口。旧地址在恢复同步前仍可能导致准入失败或请求发往已复用的端口。总览对未核实或仍使用旧地址的集群持续提示风险，换址后应逐集群核查。总览和手动同步无法阻止这段时间内的误投。

### 1.3　定时核验 Calico 白名单与失败恢复

**问题场景**　A、B 共用一个 HTTPS 端口和一份 Calico 白名单。B 新增控制面 IP 后，如果先更新数据库、再写 Calico 失败，A 的 GPU 回调也可能因整份名单校验失败而被拒绝。将核验移出回调可减少请求受到的影响。两端写入仍可能部分成功，需要独立的恢复步骤。

**改动入口**　GpuQuotaManagement.retry、GpuQuotaWebhookRegistration.reconcileGateways、GpuAdmissionGateway、GpuAdmissionPorts、GpuAdmissionNetworkPolicy、GpuAdmissionMember

- [x] **复现**　在 [GpuAdmissionGatewayTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuAdmissionGatewayTest.java) 补充 `failedAdditionPreservesConfirmedMembers` 和 `callbackUsesFreshPolicyCheckWithoutCalicoReads`。B 新增 IP 写入失败且旧策略经回读仍有效，A 应继续可用。模拟网关缓存失效，断言回调不读取 Calico 策略或 HostEndpoint，不汇总所有成员 IP。
- [x] **先跑用例**　`$case = 'GpuAdmissionGatewayTest#failedAdditionPreservesConfirmedMembers+callbackUsesFreshPolicyCheckWithoutCalicoReads'`，按文首命令确认两个用例均执行。
- [x] **定时核验**　复用现有 GPU 配额维护任务，默认启动 30 秒后执行，每轮结束后等待 60 秒。不增加线程或独立定时器。每轮按共享入口核验，即使来源未变化也检查策略和 HostEndpoint。长轮次在任务间隙按需复核已提交的策略。单集群发现失败时保留该集群上次确认的来源，继续处理其他集群。保留控制面多网卡与补充 IP。首次启用、换端口和撤销时立即走同一核验流程。
  - 在内存合并各成员的候选 IP，取得共享入口锁后复查归属和撤销状态。先下发 Calico 并回读，确认匹配后才提交已生效 IP、核验结果和时间。提交后再触发依赖该状态的注册探针。复用现有成员数据，不维护历史版本。
  - 新增失败且回读确认原策略仍安全时，保留原有成员并重试新增项。若 Calico 写入成功但数据库提交失败，下轮重新读取两端实况，结合当前授权重算并补齐记录。禁止直接回放旧名单。撤销优先，立即停止相关路由，未确认撤销时不得沿用会放行已撤销来源的旧结果。
- [x] **回调校验**　移除 `GpuAdmissionGateway.allows` 中对整份 Calico 策略的实时查询。保留网关对端、随机路径、集群标识、路由归属及原有控制面调度限制。仅使用与当前入口匹配且未过期的核验结果，网关缓存不能延长其有效期。策略缺失、异常放宽或撤权未落实时立即使受影响结果失效并告警。无法划定影响范围时保护整个共享入口。多副本共享结果，不能因重启默认放行。
- [ ] **验收**　验证冷缓存、写前失败、写后提交失败、单集群失联、并发撤销、共享 IP、多副本重启及过期拒绝。临时读失败不得续期。按任务间隔和实测耗时确定有效期，记录策略异常到发现及阻断的最长时间。回读只确认配置，现场还需分别验证允许与拒绝来源的实际流量。
- [ ] **回退与提交**　必要时恢复回调实时核验，保留已确认来源和待重试记录。不得恢复过期白名单或跳过校验。记录结果，单独提交 1.3。

### 1.4　Webhook 异常时保留原生 GPU 配额

**决定**　取消故障期间的自动归零和专用撤销流程。Webhook 回调超时、探针失败、配置缺失或规则被改动时，保留已审批额度和当前原生 GPU 配额，记录异常并重试核验。

**改动入口**　GpuQuotaManagement.synchronize、GpuQuotaWebhookRegistration.verified、GpuQuotaWorkflowTest

- [x] **复现**　在 [GpuQuotaWorkflowTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaWorkflowTest.java) 补充 `preservesNativeQuotaWhenWebhookUnverified`。命名空间已获批 2 张卡，模拟探针超时和配置缺失。断言多轮同步后审批值和原生上限仍为 2，未发生配额或原生准入规则写入。
- [x] **先跑用例**　`$case = 'GpuQuotaWorkflowTest#preservesNativeQuotaWhenWebhookUnverified'`，按文首命令记录现有归零行为。
- [x] **实现**　将 Webhook 核验失败与规格映射异常分开处理。核验失败时记录 PENDING 和原因，结束本轮同步。不得用空授权调用 GpuNativeQuota.apply 或 GpuNativeGuard.apply，不删除 Webhook，不改动已有 Pod 或预占。规格映射变化按 2.2 单独处理。
- [x] **联动**　保留现有定时重试、命名空间 UID 校验和正常调额流程。核验恢复后按最新有效授权同步，确认生效后再标记 READY。管理员主动调额或撤销仍可按正常流程将额度设为零。正常停用前仍需先撤销依赖准入的额度。
- [ ] **验收**　覆盖超时、配置被删除、规则被改动、反复失败及恢复。核对混合资源键下原生限制未被误改，故障期间不提前应用待扩容额度。验证正常撤销、同名命名空间重建和已有 Pod 不受误操作影响。
- [ ] **回退与提交**　核对实际配额和审批记录，避免回退版本的后台任务重新触发故障归零。记录测试结果，单独提交 1.4。

**风险边界**　规则仍匹配且 `failurePolicy: Fail` 生效时，回调失败会阻止相应 Pod 创建。规则被删除或不再匹配时，原生总量上限仍在，但共享资源键的分型号限制可能失效。总览应明确标出缺失或异常，禁止把探针失败显示为已验证。

### 1.5　管理集群禁止停用与业务集群准入依赖检查

**决定**　管理集群（`MANAGEMENT`）一律不可停用。该规则独立于 GPU 功能，未安装 Operator、未启用 GPU 准入或已清空全部准入登记时同样生效。集群暂时失联只反映在连接状态上。

**改动入口**　ClusterService.toggleEnabled、ClusterService.update、ClusterView.vue、ComponentInstallService、TenantSchedulingGuard、ClusterComponentsPanel.vue

- [x] **复现**　在 [ClusterServiceTest](../../../platform-api/src/test/java/com/coding/platformapi/services/ClusterServiceTest.java) 补充 `rejectsManagementDisableWithoutGpuAdmission` 和 `blocksDisableWithActiveAdmissionDependencies`。前者验证无 GPU 依赖也不能停用管理集群，后者验证业务集群停用与新登记不能同时成功。
- [x] **先跑用例**　`$case = 'ClusterServiceTest#rejectsManagementDisableWithoutGpuAdmission+blocksDisableWithActiveAdmissionDependencies'`，按文首命令确认两个用例均执行。
- [x] **管理集群**　列表禁用停用开关，提示「管理集群不可停用」。后端以数据库当前角色为准，在更新启用状态前拒绝停用，不回收客户端连接。历史已停用的管理集群允许重新启用。已停用的业务集群须先启用才能设为管理集群，角色切换与停用并发时也不得产生已停用的管理集群。
- [x] **业务集群与组件**　业务集群停用前复用现有 GPU 准入依赖检查，列出受影响的集群和命名空间。提交时复查，避免与新登记并发。保留删除、角色变更、允许租户调度控制面、关闭自动 HostEndpoint、变更网关域名的既有检查。应用 HTTPS 变动走 1.1，不改动通用发布和端口回收流程。
- [ ] **验收**　分别走页面和接口直调。管理集群有无 GPU 依赖均拒绝停用，解除依赖后仍拒绝。业务集群无依赖时允许停用，有依赖时提示先停用相关命名空间的 GPU 准入。覆盖并发角色变更、历史禁用状态恢复及组件检查回归。
- [ ] **回退与提交**　前端回退时保留后端管理集群停用限制。核实原角色、启用状态与连接未被拒绝的操作修改。记录结果，单独提交 1.5。

<a id="phase2"></a>
## 阶段二　规格、节点池与配额

2.1 与 2.2 合并实施并联合验收，保留原编号便于追踪。2.3 至 2.5 继续验证结算和使用资格。

### 2.1　稳定规格与动态供给分层

**已确定并单独实施的范围**　取消业务调度对 `gpu-pool` 的默认绑定。工作负载和应用按合格的整卡规格生成硬约束，由 Kubernetes 跨池调度。用户显式指定的节点选择器、亲和条件和 CUDA 验收分组保留。历史选择器保留为审批快照，同规格跨池共享已批张数。单 Pod 多卡仍须由同一节点提供。

**联合实现**　原生上限按授权的资源键汇总。按当前可识别的规格、资源键和执行方式确定可用行，保留已批准额度与原有用量。新增 Pod 仍按当前节点核对硬约束。已发布模板不会自动重写。已登记 Pod 通过原预占及实际资源核对用量，节点变更不会重新分配其已占额度。详见[配额和调度设计](../specs/2026-12-10-nvidia-gpu-management-design.md)。

**改动入口**　NodeGpuInventory、GpuQuotaRules、GpuCatalog、GpuQuotaLedger、GpuNamespaceQuota、NamespaceGpuRequests

- [ ] **复现**　在 [GpuQuotaRulesTest](../../../k8s-core/src/test/java/com/coding/k8score/operations/core/GpuQuotaRulesTest.java) 补充 `keepsSpecIdentityAcrossPools`。同型号同显存的两个池分别提供 4 张和 8 张，断言规格 ID 相同，供给分列，审批仍按一种规格申请。
- [ ] **先跑用例**　`$case = 'GpuQuotaRulesTest#keepsSpecIdentityAcrossPools'`，按文首命令记录未满足的断言。
- [ ] **实现**　定义稳定规格、供给快照、授权三类契约。授权保存集群、Namespace UID、specId、资源键、上限、执行模式和版本。供给快照保存规格选择器、节点、运行时和验收基线。节点池名称只作运维与验收信息。
- [ ] **联动**　审批保留提交时的证据用于审计。执行时从当前可信供给解析硬约束。申请、扩容、撤销和 CPU 单独更新保持原有版本检查与省略字段语义。
- [ ] **验收**　重跑同一用例并确认通过。同型号跨池按张汇总，不重复计数。显存档位不同不得合并，同一规格资源键冲突单独标明。旧测试记录可读取且不自动扩权。
- [ ] **回退与提交**　保留原快照与版本。无法证明对应关系时仅冻结相关规格并要求复核。与 2.2 一起记录演练结果。

### 2.2　等价扩池不清零，异常按规格隔离

**改动入口**　GpuQuotaManagement、GpuQuotaAdmissionService、GpuQuotaRules、GpuNativeQuota、GpuNativeGuard、AppGpuPlacement

- [x] **复现**　在 [GpuQuotaWorkflowTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaWorkflowTest.java) 补充 `addingEquivalentPoolPreservesExistingQuota`。4090 批 3 张、5090 批 1 张。新增 4090 池后断言共享键总上限仍为 4，老模板可重建，两个型号的用量不丢失。
- [x] **先跑用例**　`GpuQuotaWorkflowTest#addingEquivalentPoolPreservesExistingQuota` 和移除节点用例均复现预期 4 张、实际写入 0 张。节点移除后，旧版用量核对还会因找不到原节点失败。
- [x] **实现**　移除选择器全等和故障归零。等价供给自动纳入，失去可信映射时保留原批准额度并标记对应规格不可用。节点仍上报有效资源但离线或禁止调度时，由调度预览解释。
- [ ] **联动**　卡型变化重新识别，共享模式退出整卡供给，冲突节点隔离。资源键变化冻结相关规格并提示复核。共享键下先确认逐规格限制，再更新汇总上限。无法安全区分时显示实际受限范围。
- [ ] **验收**　重跑同一用例并确认通过。覆盖同池加卡、新池、删池、离线、标签冲突、资源键变更及旧发布清单重试。非法选择器分支仍被拒，正常扩容无需重新审批。
- [ ] **回退与提交**　撤销未核验供给，保留已批上限与合法旧池。禁止因单一池变化覆盖整份授权。与 2.1 联合验证，记录演练结果。

### 2.3　预占结算、异常核实与审计

**改动入口**　GpuQuotaLedger、GpuQuotaPodInventory、GpuQuotaReconciler、GpuQuotaMapper、GpuPodClaim、GpuQuotaController（两端）、NamespaceGpuQuota.vue

- [ ] **复现**　在 [GpuQuotaLedgerTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaLedgerTest.java) 补充 `shortJobRemainsAccountedUntilProvenSettled`。预占后 Pod 在两次采样间完成并被删除。断言五轮未观测时可见待核实，有终态证据后释放一次，迟到创建不能超卖。
- [ ] **先跑用例**　`$case = 'GpuQuotaLedgerTest#shortJobRemainsAccountedUntilProvenSettled'`，按文首命令记录未满足的断言。
- [ ] **实现**　增加 RESERVED、OBSERVED、SUSPECT、RELEASED、EXCEPTION，记录请求 UID、Pod UID、空间 UID、首次预占、最后观测、结算原因及证据。已释放记录退出计量，保留审计。
- [ ] **联动**　已观测终态或确认删除可结算。未观测记录仅凭权威终态证据，或已核实的逐集群写入上界加完整一致性读取结算。默认未知上界继续保留。提供只读查询、重对账和受权限控制的凭证核销，核销前重查版本。
- [ ] **验收**　重跑同一用例并确认通过。覆盖后续准入拒绝、短 Job、并发最后一张、重复回调、dry-run、列表不完整、时间偏移、进程重启及同名空间重建。页面分列已用、预占、待核实和余额。
- [ ] **回退与提交**　停止自动核销并保留未决记录。仅凭年龄、单次空列表或 Webhook 超时不得释放。记录演练结果，单独提交 2.3。

### 2.4　统一库存、申请资格与调度预览

**改动入口**　GpuCatalog、GpuQuotaRules、GpuOperatorPolicy、WorkloadGpuService、GpuScheduling、GpuSpecPicker.vue、GpuOperatorPreflightPanel.vue

- [ ] **复现**　在 [GpuQuotaRulesTest](../../../k8s-core/src/test/java/com/coding/k8score/operations/core/GpuQuotaRulesTest.java) 补充 `explainsUnverifiedMultiCardNode`。同型号节点从一张变两张，缺 gpu-single-spec=true 时仍显示库存，审批、选择器和预览返回相同原因，补证据后恢复。
- [ ] **先跑用例**　`$case = 'GpuQuotaRulesTest#explainsUnverifiedMultiCardNode'`，按文首命令记录未满足的断言。
- [ ] **实现**　共用资格结果，分别输出硬件发现、设备注册、规格识别、可执行配额、调度容量和平台实测。明确单卡标称显存、实测显存、已申请、预计剩余及未知值。
- [ ] **联动**　保留多卡证明、选择器冲突、节点污点和硬亲和性检查。区分 CRI-O 可安装 Operator 与首版 Linux + containerd 可交付整卡，WSL 单列外部维护项。
- [ ] **验收**　重跑同一用例并确认通过。目录、命名空间申请、工作负载和应用对同一节点给出一致原因。无 GPU、NotReady、缺证据、无获批资格均有明确文案。
- [ ] **回退与提交**　保留库存展示，证据不足时暂停新申请，不删除授权。记录演练结果，单独提交 2.4。

### 2.5　非 GPU 扩展设备影响预检

**改动入口**　GpuQuotaWebhookRegistration、GpuQuotaRules、GpuNativeGuard、GpuQuotaManagement、NamespaceGpuQuota.vue

- [ ] **复现**　在 [GpuQuotaWorkflowTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaWorkflowTest.java) 补充 `reportsOtherDevicesBeforeEnablingAdmission`。同一空间有普通 CPU Pod、已确认的非 GPU 键、未知设备和 DRA。断言预检列出实际影响且未写注册。
- [ ] **先跑用例**　`$case = 'GpuQuotaWorkflowTest#reportsOtherDevicesBeforeEnablingAdmission'`，按文首命令记录未满足的断言。
- [ ] **实现**　启用前按命名空间读取已使用设备键，区分通用 GPU、独立 GPU、已证明非 GPU、未知、共享、MIG 和 DRA。报告匹配规则、受影响工作负载及处理建议。
- [ ] **联动**　将预检和实际准入共用同一分类器。未知设备无法安全计量时先解决冲突。只允许受信的非 GPU 证明，不能根据名称猜测。
- [ ] **验收**　重跑同一用例并确认通过。普通 CPU 与可证明的非 GPU 请求通过；未登记设备和不支持路径有具体原因。核对 CREATE、UPDATE、绑定和 dry-run。
- [ ] **回退与提交**　继续使用原已生效规则，首次启用失败不下发正式规则。记录演练结果，单独提交 2.5。

<a id="phase3"></a>
## 阶段三　证书体系与租户权限

以实际集群身份为准。先核对控制器，再更新策略与 CA 空间保护，最后演练证书轮换。

### 3.1　按集群发现 cert-manager 身份

**改动入口**　ComponentRecipeCatalog、ComponentInstallService、CertificateIssuers、CertificatePolicy、CertificateWorkspace.vue

- [ ] **复现**　在 [ComponentInstallServiceTest](../../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java) 补充 `resolvesControllerIdentityPerCluster`。内置 platform-cert-manager 与外部自定义账号分属两个集群。断言解析出不同账号和资源空间，全局默认值不能静默覆盖。
- [ ] **先跑用例**　`$case = 'ComponentInstallServiceTest#resolvesControllerIdentityPerCluster'`，按文首命令记录未满足的断言。
- [ ] **实现**　新增 k8s-server/services 下的 CertificateControllerIdentity，解析实际 Deployment 的 namespace、serviceAccountName、--cluster-resource-namespace 和 POD_NAMESPACE 引用，返回来源、UID、版本与歧义原因。
- [ ] **联动**　优先核对平台 release 与实况。缺失或多控制器时要求管理员明确选择，按集群持久化确认结果。安装升级或外部身份变化后再次核对，标记待同步策略。
- [ ] **验收**　重跑同一用例并确认通过。渲染内置 Chart 并对照真实 Deployment。覆盖外部命名空间、同名重建、权限不足、多个候选和两个集群交替签发。
- [ ] **回退与提交**　保留最后确认身份供排查，发现歧义时暂停新授权，不猜测控制器账号。记录演练结果，单独提交 3.1。

### 3.2　同时验证授权拒绝和合法签发

**改动入口**　CertificatePolicy、CertificateManagement、CertificateAccess、CertificatePolicyForm.vue

- [ ] **复现**　在 [CertificateManagementTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/CertificateManagementTest.java) 补充 `checksControllerAndTenantAfterIdentityChange`。管理员提交成功、普通租户原生写被拒、控制器无法更新状态。断言此时不能显示签发链路已验证。
- [ ] **先跑用例**　`$case = 'CertificateManagementTest#checksControllerAndTenantAfterIdentityChange'`，按文首命令记录未满足的断言。
- [ ] **实现**　策略和 Binding 按命名空间 UID、分配 ID 和 3.1 的身份版本生成。先预览差异，再按资源版本更新、读回并校验授权。已有策略列出待同步清单。
- [ ] **联动**　分开记录限制已生效与签发已验证。用 dry-run 证明非授权写被目标策略拒绝，在隔离空间用合法签发和一次续期确认底层请求和状态更新。
- [ ] **验收**　重跑同一用例并确认通过。覆盖无策略、策略撤销、DNS 越界、控制器变更、合法申请和续证。通用策略页对托管资源保持只读。
- [ ] **回退与提交**　恢复上一份已核验且仍有效的策略。身份不再可信时暂停新签发并保留原生写保护。记录演练结果，单独提交 3.2。

### 3.3　CA 私钥所在空间的持续权限保护

**改动入口**　CertificateCaStorage、CertificateIssuers、TenantMemberService、NamespaceAllocationService、PermissionService、CertificateReferences、TlsCertificateMount.vue

- [ ] **复现**　在 [TenantMemberServiceTest](../../../platform-api/src/test/java/com/coding/platformapi/services/TenantMemberServiceTest.java) 补充 `checksAccessChangesInCaNamespace`。平台自用 default 租户持有 CA，新增普通成员或调整角色后会获得读取 Secret 或创建 Pod 的能力。断言变更提交前被阻止。
- [ ] **先跑用例**　`$case = 'TenantMemberServiceTest#checksAccessChangesInCaNamespace'`，按文首命令记录未满足的断言。
- [ ] **实现**　按集群、命名空间 UID、分配 ID 和签发 Secret 建立保护关系。允许已确认的平台自用空间，禁止普通业务空间存放集群 CA。区分签发私钥与业务 TLS 私钥。
- [ ] **联动**　覆盖成员、角色、租户服务账号、命名空间重分配、通用 Secret 引用和工作负载挂载。检查真实 RBAC、原生 Pod 创建和已有绑定。无法证明隔离时提示先隔离 CA，不能用隐藏 UI 代替权限控制。
- [ ] **验收**　重跑同一用例并确认通过。普通业务仍可挂自己的服务证书。平台受控签发正常。能引入非可信读取者的变更被拒并审计，外部权限漂移有告警与轮换指引。
- [ ] **回退与提交**　保留原归属和访问限制，禁止自动删除密钥。已发生未授权访问风险时单独执行信任根轮换流程。记录演练结果，单独提交 3.3。

### 3.4　证书引用、到期与重载提示

**改动入口**　CertificateManagement、CertificateReferences、CertificateUsageService、CertificateUsageDialog.vue、CertificateDnsPicker.vue、CertificateView.vue

- [ ] **复现**　在 [CertificateReferencesTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/CertificateReferencesTest.java) 补充 `reportsSharedSecretAndRenewalImpact`。同一证书挂载到两个服务，其中一个已手动重载。断言仅凭 Secret 更新不能声称两项业务都已加载新证书。
- [ ] **先跑用例**　`$case = 'CertificateReferencesTest#reportsSharedSecretAndRenewalImpact'`，按文首命令记录未满足的断言。
- [ ] **实现**　查询时校对 Certificate、Issuer、目标 Secret、实际到期时间与续期时间。区分签发中、缺失、异常、不匹配、即将过期和读取失败。只返回必要元数据。
- [ ] **联动**　删除前列出可见引用、引用范围和未知项。续期后提示用户重载或滚动重启。保留应用、工作负载、Service 快填，已有手填值不被意外覆盖。
- [ ] **验收**　重跑同一用例并确认通过。多服务共用、引用查询失败、跨租户权限、私钥轮换及证书删除分别验证。没有自动滚动和后台 Secret 扫描。
- [ ] **回退与提交**　引用无法确认时保留证书并提示复核，不把未知当成零引用。记录演练结果，单独提交 3.4。

### 3.5　Istio 网关证书轮换与变更保护

**改动入口**　IstioGatewayCertificate、ComponentInstallService、IngressListenerSetObjects、AppGatewayGrant、IstioHttpsFields.vue

- [ ] **复现**　在 [IstioGatewayCertificateTest](../../../k8s-server/src/test/java/com/coding/k8sserver/components/IstioGatewayCertificateTest.java) 补充 `preservesServingCertificateOnFailedRotation`。原证书有效，新证书私钥不匹配、SAN 错误或网关拒绝更新。断言旧证书保持服务且不泄露私钥。
- [ ] **先跑用例**　`$case = 'IstioGatewayCertificateTest#preservesServingCertificateOnFailedRotation'`，按文首命令记录未满足的断言。
- [ ] **实现**　预检证书链、用途、有效期、私钥配对、SAN 及 Secret 管理归属。区分同域续签、Secret 引用切换和域名迁移。预览受影响服务及 1.5 的准入依赖。
- [ ] **联动**　沿用受控导入或已有 Secret 引用，按版本写入。逐命名空间核验 ReferenceGrant、ListenerSet、HTTPRoute、Gateway 状态和实际 TLS 握手。私钥不得进入 SQL、Helm 参数快照或日志。
- [ ] **验收**　重跑同一用例并确认通过。同域续签无需重配业务端口。部分命名空间同步失败可重试。新域名有待迁移回调时禁止直接切换。
- [ ] **回退与提交**　保留旧 Secret 引用或受保护的已有版本，核对并发变更后回切，再验证旧证书实际生效。记录演练结果，单独提交 3.5。

<a id="phase4"></a>
## 阶段四　性能优化与架构解耦

先采集相同工作负载下的基线。改造逐项对照并发正确性和耗时，避免把准入成本转移到数据库或后台。

### 4.1　缩短准入关键路径和持锁时间

**改动入口**　GpuQuotaAdmissionService、GpuQuotaLedger、GpuQuotaPodInventory、GpuAdmissionGateway、GpuQuotaRules

- [ ] **复现**　在 [GpuQuotaLedgerTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaLedgerTest.java) 补充 `serializesLastCardWithoutDuplicateInventory`。两个副本同时申请最后一张卡，模拟慢 LIST 和缓存同时失效。断言只允许一个请求，失败请求不产生额外预占。
- [ ] **先跑用例**　`$case = 'GpuQuotaLedgerTest#serializesLastCardWithoutDuplicateInventory'`，按文首命令记录未满足的断言。
- [ ] **实现**　先记录 API 调用次数、锁等待、持锁时长、回调 p50/p95/p99 和失败类型。单次请求共享节点快照，按集群合并网关端点与路由的重复读取，沿用 1.3 的白名单核验结果。授权撤销时主动失效。
- [ ] **联动**　移出与配额结算无关的远端调用。保留命名空间 UID、版本、并发预占和一致性核对。若将 Pod 读取移到锁外，必须有版本校验和冲突重试，禁止依靠过期快照释放额度。
- [ ] **验收**　重跑同一用例并确认通过。相同负载对照整改前后数据。单次正常准入不重复全量读节点，冷缓存和争用下不超卖。记录与当前 10 秒回调预算的余量，超时及未知状态安全拒绝。
- [ ] **回退与提交**　回切原串行结算路径，保留新状态与计量，禁止用放行失败请求降低延迟。记录演练结果，单独提交 4.1。

### 4.2　分开页面读取、主动探测与状态写入

**改动入口**　GpuQuotaManagement、GpuQuotaWebhookRegistration、WorkloadGpuService、NamespaceGpuQuota.vue、GpuSpecPicker.vue

- [ ] **复现**　在 [GpuQuotaWorkflowTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaWorkflowTest.java) 补充 `readDoesNotProbeOrMutate`。连续打开列表、配额和工作负载选择器。断言不创建 dry-run Pod、不修改 READY、不写预占。
- [ ] **先跑用例**　`$case = 'GpuQuotaWorkflowTest#readDoesNotProbeOrMutate'`，按文首命令记录未满足的断言。
- [ ] **实现**　拆出只读视图、手动刷新、显式准入核验、授权变更和对账命令。读接口返回最近证据、观测时间、过期原因及当前操作权限。
- [ ] **联动**　将 dry-run 放在核验及需要实际执行的流程；对账和授权命令负责持久化。页面显示信息过期或核验中，提交前仍须按权威状态校验。
- [ ] **验收**　重跑同一用例并确认通过。读路径 mock 验证零写入，点击核验才触发挑战。网络或权限异常显示未知，历史成功不作为本次准入凭据。
- [ ] **回退与提交**　禁用过期快照展示，退回实时只读查询，保留独立核验入口。记录演练结果，单独提交 4.2。

### 4.3　按集群复用一次观测结果

**改动入口**　CoreV1NodeOperations、GpuOperatorPreflight、GpuValidationInventory、GpuValidationWorker、GpuPodInventory、WorkloadGpuService

- [ ] **复现**　在 [GpuValidationWorkerTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationWorkerTest.java) 补充 `sharesObservationAndSkipsCpuOnlyCluster`。两个同轮消费者读取同一集群，另有无卡集群和读取失败集群。断言同权限范围内相同查询只执行一次，错误不污染其他集群。
- [ ] **先跑用例**　`$case = 'GpuValidationWorkerTest#sharesObservationAndSkipsCpuOnlyCluster'`，按文首命令记录未满足的断言。
- [ ] **实现**　建立仅在本轮有效的观测对象，按集群、连接版本、权限范围和观测时间隔离。节点、组件、Pod、切片按需加载，复用规格与驱动计算。
- [ ] **联动**　无设备证据时跳过验收专用的完整 Deployment、DaemonSet 和 Pod 盘点，仍可执行显式安装预检和历史任务收尾。使用量、调度预览和准入结算分别保留所需时效。
- [ ] **验收**　重跑同一用例并确认通过。对比有卡、无卡、证据未知和切换租户的请求数与输出。无卡不创建 Job，无权限不误报无卡。
- [ ] **回退与提交**　丢弃当前轮次结果，独立查询失败项，不跨租户或不同连接版本复用。记录演练结果，单独提交 4.3。

### 4.4　后台调度隔离、租约与退避

**改动入口**　ClusterAvailabilityProber、GpuQuotaManagement、GpuQuotaReconciler、GpuValidationWorker、PipelineRunTicker、k8s-server/src/main/resources/application.yml

- [ ] **复现**　在 [ClusterAvailabilityProberTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/ClusterAvailabilityProberTest.java) 补充 `unreachableClusterDoesNotStarveScheduledWork`。两个集群不可达、两个执行面副本同时启动。断言健康集群和流水线超时任务仍按期运行，验收任务不会重复创建。
- [ ] **先跑用例**　`$case = 'ClusterAvailabilityProberTest#unreachableClusterDoesNotStarveScheduledWork'`，按文首命令记录未满足的断言。
- [ ] **实现**　调度器只触发，远端调用交给有界执行器。按集群和任务类型限制并发。复用已有锁或持久化带持有者、代次及到期时间的租约。共享入口变更按入口串行。
- [ ] **联动**　配置单次超时、退避上限和恢复重试。租约丢失后旧工作者不得确认新代次。区分每副本本地缓存维护与全局唯一写任务。显示最近成功、耗时、失败计数和积压。
- [ ] **验收**　重跑同一用例并确认通过。持续慢请求、队列满、进程退出、租约过期和集群恢复均验证。启动就绪不等待远端，不为每集群启动常驻监听。
- [ ] **回退与提交**　按任务暂停新调度，等待租约释放，再恢复单实例串行执行，保留未完成任务。记录演练结果，单独提交 4.4。

### 4.5　模块边界与共享契约

**改动入口**　ClusterComponentService、IngressPortService、GpuCatalog、GpuQuotaRules、GpuAdmissionGateway、AppGpuPlacement、WorkloadGpuService

- [ ] **复现**　在 [GpuSchedulingTest](../../../k8s-core/src/test/java/com/coding/k8score/operations/core/GpuSchedulingTest.java) 补充 `sameInputProducesSamePlacementForBothEditors`。同样的配额、亲和性和运行时输入分别经工作负载与应用渲染，断言规格、设备键、数量及允许节点集合一致。
- [ ] **先跑用例**　`$case = 'GpuSchedulingTest#sameInputProducesSamePlacementForBothEditors'`，按文首命令记录未满足的断言。
- [ ] **实现**　platform-api 管审批和通用生命周期，k8s-server 管执行与对账，k8s-core 管原生操作，platform-common 管稳定模型，platform-data 管存储和锁，前端负责展示与交互。
- [ ] **联动**　抽取共用资格与放置计算，端口池保持原有职责，GPU 地址比对和同步仅在准入模块实现。组件刷新不触发准入，通用 Webhook 和原生策略维护入口不能修改平台托管规则。保留现有部署单元。
- [ ] **验收**　重跑同一用例并确认通过。按调用链检查重复实现和跨层依赖。分别测试组件刷新、发布重试、租户工作负载与管理员变更，确认只有所属流程会写同一资源。
- [ ] **回退与提交**　逐个调用方回切，保留兼容契约，不同时运行两套写入者。记录演练结果，单独提交 4.5。

<a id="phase5"></a>
## 阶段五　发布、兼容与现场验收

前三项依赖统一供给和运行时判定。清理前核实实际部署使用情况，最后做全链路复测。

### 5.1　Harbor 覆盖 CUDA 验收镜像

**改动入口**　scripts/harbor-replication.py、scripts/test_harbor_replication.py、GpuValidationJobs、GpuValidationWorker、GpuValidationJobDTO、gpu-operator/v26.7.3/harbor-images.json

- [ ] **复现**　在 [GpuValidationJobsTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuValidationJobsTest.java) 补充 `verifiesPinnedHarborImageByArchitecture`。Harbor 模式下禁用外网，断言验收 Job 镜像指向目标仓库且证据核验使用相同摘要。错误摘要必须拒绝。
- [ ] **先跑用例**　`$case = 'GpuValidationJobsTest#verifiesPinnedHarborImageByArchitecture'`，按文首命令记录未满足的断言。
- [ ] **实现**　将 amd64、arm64 的 CUDA 验收镜像、清单摘要与配置摘要纳入版本清单。同步脚本支持预览、只补缺失、摘要校验，保留 Calico 固定版本路径。
- [ ] **联动**　根据所选源生成不可变镜像引用，写入该次验收快照。创建与结果校验共用同一解析器。预检区分驱动、Toolkit、插件和 CUDA 镜像缺失。
- [ ] **验收**　重跑同一用例并确认通过。运行 Harbor 脚本测试和 --gpu-operator --dry-run，检查两架构清单、外部 Operator 配置、历史 Job 回读。离线实测不得回落官方地址。
- [ ] **回退与提交**　停止新验收，保留历史证据，恢复上一个已校验源。记录演练结果，单独提交 5.1。

### 5.2　验收和业务共享运行时约束

**改动入口**　GpuValidationGroups、GpuValidationJobs、GpuWorkloadOptions、AppGpuPlacement、WorkloadGpuService、WorkloadConverter、GpuSpecPicker.vue

- [ ] **复现**　在 [WorkloadGpuServiceTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/WorkloadGpuServiceTest.java) 补充 `honorsRuntimeClassForAllEligiblePools`。同型号的默认 CDI 池与需显式 RuntimeClass 的池同时存在。断言业务模板只选择与最终运行时兼容的池。
- [ ] **先跑用例**　`$case = 'WorkloadGpuServiceTest#honorsRuntimeClassForAllEligiblePools'`，按文首命令记录未满足的断言。
- [ ] **实现**　把运行时要求放入供给和证据。默认 CDI 不强加 RuntimeClass，指定类须验证存在并保留其调度约束。用户显式指定时先求交集。
- [ ] **联动**　应用、工作负载、灰度、重试、预览和验收共同解析。一个 Pod 只能使用一个运行时，无法唯一决定时提示选择或缩小供给范围。
- [ ] **验收**　重跑同一用例并确认通过。验证显式类、默认类、类缺失、用户冲突和 WSL。实际 Pod 的运行环境与验收基线一致，普通 CPU 模板保持原样。
- [ ] **回退与提交**　排除不兼容池，保留用户原配置和可用池，不静默改运行时。记录演练结果，单独提交 5.2。

### 5.3　单卡升级、灰度与容量预检

**改动入口**　AppGpuRelease、AppRenderService、AppApplyService、AppReleaseService、GpuScheduling、AppReleaseDialog.vue、WorkloadEditorView.vue

- [ ] **复现**　在 [AppGpuReleaseTest](../../../k8s-server/src/test/java/com/coding/k8sserver/app/AppGpuReleaseTest.java) 补充 `singleCardUpgradeRequiresExplicitDowntimeChoice`。一张卡已被单副本占用，镜像更新。断言默认滚动提醒周转不足，同清单重试不重复计量，未经用户确认不会停机。
- [ ] **先跑用例**　`$case = 'AppGpuReleaseTest#singleCardUpgradeRequiresExplicitDowntimeChoice'`，按文首命令记录未满足的断言。
- [ ] **实现**　按实际 Deployment 的 maxSurge、maxUnavailable、百分比取整和目标副本计算峰值。单列 StatefulSet、灰度并存、扩缩容、自动扩缩下限及已更新副本。
- [ ] **联动**　分别显示审批余额、物理容量、每节点可放置数量和峰值需求。提供明确确认的先停后启选项并写入真实发布策略。等旧 Pod 实际释放后再确认容量。
- [ ] **验收**　重跑同一用例并确认通过。覆盖首次发布、滚动、灰度、Recreate、StatefulSet、扩缩容、回滚和重试。测试 1、3、4 副本边界与自定义绝对值和百分比。
- [ ] **回退与提交**　失败时提示中断现状，按原策略与原模板恢复，释放未提交的预留。记录演练结果，单独提交 5.3。

### 5.4　历史路径盘点与有条件清理

**改动入口**　GpuQuotaWebhookProperties、GpuQuotaWebhookSources、GpuQuotaWebhookRegistration、GpuAdmissionPorts、K8sServerGateway、k8s-server/src/main/resources/application.yml、docs/development/calico-gpu-admission.md

- [ ] **复现**　在 [GpuQuotaWebhookSourcesTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaWebhookSourcesTest.java) 补充 `reportsEffectiveModeAndRejectsAmbiguousConfig`。模拟未配置、旧 Service、旧静态 URL 和托管网关，断言可解释实际模式，冲突配置明确报错且不自动切换。
- [ ] **先跑用例**　`$case = 'GpuQuotaWebhookSourcesTest#reportsEffectiveModeAndRejectsAmbiguousConfig'`，按文首命令记录未满足的断言。
- [ ] **实现**　逐项登记旧 HTTPS 监听、证书指纹、独立端口、静态 IP、同集群直连、GPU 专用快填、应用内 HTTPS、自动重启和组件刷新。记录代码引用、部署使用证据、保留或删除理由。
- [ ] **联动**　已移除项只加防回归检查。仍在使用的模式先提供迁移、核验和回切步骤。确认无使用后同步清理配置、DTO、权限、SQL、页面和文档，保留教学示例与历史迁移。
- [ ] **验收**　重跑同一用例并确认通过。核对现有部署参数和注册实况。默认路径仍为单入口，无额外监听、全量 Secret 监控、端口分配或组件刷新准入调用。
- [ ] **回退与提交**　有未知消费者时保留兼容路径并标注原因，拆开代码移除和不可逆字段清理。记录演练结果，单独提交 5.4。

### 5.5　完整业务闭环与回退演练

**改动入口**　原七阶段计划第七阶段、docs/development/2026-12-platform-changes.md、docs/development/cluster-extensions.md、docs/development/image-registry.md

- [ ] **复现**　在 [GpuQuotaWorkflowTest](../../../k8s-server/src/test/java/com/coding/k8sserver/services/GpuQuotaWorkflowTest.java) 补充 `approvedPublicationAndControlledWithdrawal`。先在隔离夹具走申请、批准、发布、超额拒绝、释放、撤销，断言普通工作负载与其他租户不受影响。
- [ ] **先跑用例**　`$case = 'GpuQuotaWorkflowTest#approvedPublicationAndControlledWithdrawal'`，按文首命令记录未满足的断言。
- [ ] **实现**　按下表逐行准备测试数据，记录集群版本、提交、镜像摘要、SQL 水位、前置条件和恢复基线。测试清单覆盖新装库和测试库升级。
- [ ] **联动**　执行真实场景，保留脱敏结果和异常单。清理测试资源并回读配额、端口、策略、设备和普通业务状态。在原计划第七阶段附证据链接。
- [ ] **验收**　重跑同一用例并确认通过。现场矩阵逐行确认。没有第二个集群或对应硬件时标记未验证及影响范围，不能把模拟通过记作现场通过。
- [ ] **回退与提交**　按反向依赖顺序撤销试点，先冻结与核实用量，再撤回注册和准入成员，最后还原组件及节点并复查普通业务。记录演练结果，单独提交 5.5。

## 现场验收矩阵（5.5）

每行勾选时附环境、提交、操作时间、预期与实际、脱敏证据链接、清理结果。失败需关联修复项和复测记录。

| 通过 | 场景 | 现场判据 |
|---|---|---|
| [ ] | 无 GPU 集群 | 普通 Pod、原有发布与定时任务正常，无 CUDA 作业 |
| [ ] | WSL 扩容 | YAML、INI 均验证注册前跳过标签，宿主驱动可用，单卡 CUDA 计算通过 |
| [ ] | Linux GPU | 新节点自动接管，外部驱动和 Toolkit 按声明复用，容器运行时正常 |
| [ ] | 多型号 | GeForce 与数据中心卡分列，显存和实际设备对应，矩阵与实测各自留证 |
| [ ] | 多节点池 | 默认跨池调度，显式指定节点池时仅允许目标池。同规格扩缩池不清零，移除故障池不误伤其他规格。验证两节点各剩两张时单 Pod 申请四张无法调度 |
| [ ] | 并发配额 | 多副本争最后一张仅一份成功，dry-run 不计量 |
| [ ] | 释放 | 删除、短 Job、创建失败、服务重启、同名空间重建均可解释余额 |
| [ ] | 业务发布 | 工作负载和应用的普通、滚动、灰度、重试、回滚符合策略 |
| [ ] | 多集群 | 共享 HTTPS 入口，核对真实来源、多网卡、连续换址、长时间离线、全量总览与单集群重新同步 |
| [ ] | 故障恢复 | Webhook 超时、缺失和网关重启时原生配额不变，核验恢复后按最新授权同步 |
| [ ] | 证书 | 无授权拒绝，授权签发、挂载、轮换、续期、手动重载与引用保护有效 |
| [ ] | 组件升级 | GPU Operator、Istio、Calico、cert-manager、Milvus 分别升级并核查关联资源。核对 Milvus CRD 存储版本，历史 Tekton 残留单独处理 |
| [ ] | 权限与网络 | 平台管理员、租户管理员、普通用户和控制器分别验证。检查平台外写入边界、未授权来源、原有 HTTP/HTTPS 与 Harbor 端口 |
| [ ] | 性能与回退 | 对照同规模基线，记录并发量、p95/p99、锁等待和调度延迟。回退后复测 CPU 业务、GPU 注册、准入与端口归属 |

## 阶段交付与数据变更

| 阶段 | 预计交付 | 数据和回退要点 |
|---|---|---|
| 一 | platform-api、k8s-server、platform-web | 总览和手动同步复用现有成员及权限，按需补充接口授权。核对已生效来源、最近核验结果及原生配额保留情况，不新增端口引用表 |
| 二 | 同上及 k8s-core、platform-common | 兼容旧授权快照，新增预占状态、证据及核销审计。旧未观测行不能默认释放 |
| 三 | platform-api、k8s-server、platform-web | 优先复用组件配置与分配关系，确需新增时仅存身份和引用元数据 |
| 四 | k8s-server、platform-api，状态展示涉及 platform-web | 优先复用现有任务锁。缺少跨副本协调能力时再加租约，缓存不作权威余额 |
| 五 | 发布链、脚本、镜像清单、界面与文档 | 仅在确认无消费者后清理旧结构。镜像切换不得使历史验收记录失效 |

每阶段完成后在此处追加记录，格式为“阶段 / 提交范围 / 数据库版本 / 测试结果 / 现场证据 / 回退验证 / 遗留风险”。每项单独提交前检查暂存区，不混入其他会话的工作。

### 阶段一交付记录（2026-12-17）

本地代码基线 `a360ef58`。下表记录已实现并通过本地回归的部分。各项验收与回退复选框保留，待隔离环境验证后勾选。

| 项目 | 提交 | 本地验证重点 |
|---|---|---|
| 1.1 | `ba20e095` | 与实际入口比对、离线恢复、详情关联、独立同步和接口授权 |
| 1.3 | `24858a33` | 冷缓存回调不查 Calico、纯新增失败保留已确认成员、核验过期拒绝 |
| 1.4 | `fd8bee79` | 重复探针失败期间未写原生配额，核验恢复后按审批值同步 |
| 1.5 | `a80d5df2` | 管理集群无依赖时仍拒绝停用、业务集群存在登记时拒绝停用、旧状态恢复 |
| 复审修正 | `be5c4128` | 端口写入后探针失败仍重试、过期发现结果不覆盖新名单、长轮次复核策略 |

- **发布**　按[部署和核验说明](../../development/calico-gpu-admission.md)依次执行 `V2026_12_17_2__gpu_admission_overview.sql`、`V2026_12_17_3__gpu_policy_verification.sql`。新库已更新 install.sql。重建共享模块后发布 k8s-server、platform-api 和 platform-web。首次核验前已有成员的网关回调可能被拒绝。
- **本地回归**　Maven 选定用例 563 项、Node 60 项、Python 30 项全部通过，vue-tsc 与 Vite 生产构建通过。Vite 提示部分分块超过 500 kB。数据库用例使用 H2 MySQL 兼容模式。
- **待现场验证**　真实 MySQL 多副本并发登记、停用与同步互斥，浏览器详情直达，跨集群换址与失联恢复，Calico 放行和拒绝流量，核验时长、回调故障及原生配额实况。未发布，未进行现场回退演练。
- **回退风险**　保留新增列和已确认来源。回退 k8s-server 前评估旧版探针失败归零行为。应用端口回收保持原流程，离线集群在恢复同步前仍有误投风险。规则缺失时分型号限制可能失效。规格映射变化另见 2.2。

<a id="review"></a>
## 五阶段完成后的整体架构复审

单独开展一次全平台复审，基线取复审时的主分支共同祖先和实际交付提交。下列内容是后续工作，当前不预填结论。

- [ ] 画出平台、租户、应用发布、集群执行面、控制器、网关和数据库之间的调用图，标注每类资源的唯一写入方、数据来源和失败责任方。
- [ ] 逐条跟踪申请、审批、发布、准入、结算、换址、证书轮换、停用与卸载。检查分布式事务边界、幂等键、重试、锁顺序、重启恢复和数据补偿。
- [ ] 反查引入的 GPU 专用逻辑是否进入通用组件、应用或端口分配器。核对各模块是否重复实现权限、身份、资源分类或调度计算。
- [ ] 核对平台权限、租户 RBAC、控制面调度、CA 私钥、网关信任域和日志脱敏。对不能满足身份假设的集群明确限制。
- [ ] 对照无 GPU 与大规模多集群两类基线，检查 API 请求量、锁持有时间、定时任务堆积、容量、数据库索引与告警可操作性。
- [ ] 比对全新安装和逐版本升级后的表、索引、权限、默认值与回退能力。回查通用 Webhook、CRD 和原生准入管理的实际交付版本。
- [ ] 输出按严重性排序的审查报告及放量建议。每项列触发条件、影响范围、代码位置、证据、修正建议和回归用例。对 24 项逐一标记已关闭、仍存在或待现场验证。
