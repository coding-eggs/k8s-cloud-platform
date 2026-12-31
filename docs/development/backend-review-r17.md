# R17 集群组件卸载专项

[返回后端复审总表](backend-review-c05dd292.md#r17-集群组件卸载) · [组件安装与健康检查](../standards/api.md#组件安装与健康检查) · [Longhorn 操作说明](longhorn.md#卸载)

基线为 `8c1059e4`。[组件目录](../../platform-api/src/main/java/com/coding/platformapi/components/ClusterComponentCatalog.java)与[安装配方](../../platform-api/src/main/java/com/coding/platformapi/components/ComponentRecipeCatalog.java#L36)各有 12 个组件。业务集群有 7 个组件支持条件卸载，管理集群有 5 个。适用范围见[配方能力](#r17-02-操作类型与配方能力)，新增的五个组件见 [R17-06](#r17-06-其他组件逐项评估)。R17-03 已接入公共卸载流程并处理五项安装历史与归属风险。R17-04 已完成 Longhorn 存储保护和失败补偿复核。[配方目录与构造方式](#配方目录与构造方式)已按组件拆分。

| 编号 | 工作内容 | 状态 |
|---|---|---|
| [R17-01](#r17-01-修复现有操作风险) | 拒绝非法动作，区分卸载、清理和补偿的结果 | 已修复并回归 |
| [R17-02](#r17-02-操作类型与配方能力) | 统一操作类型，按组件和集群画像声明能力 | 已完成，五项关联风险已在 R17-03 处理 |
| [R17-03](#r17-03-公共卸载流程) | 增加卸载预检、二次确认、执行和结果反馈 | 已完成，首先接入 Longhorn |
| [R17-04](#r17-04-longhorn-接入) | 逐项复核 Longhorn 存储保护、补偿、清理和重装 | 已完成，修复六个直接问题及一个安装补偿问题 |
| [R17-05](#r17-05-metrics-server-试点) | 验证 metrics-server 的卸载与重装 | 已接入公共流程，检查资源归属和 HPA 依赖 |
| [R17-06](#r17-06-其他组件逐项评估) | 按业务依赖和集群画像逐项决定是否开放 | 五项已接入公共流程，按画像和实时使用情况限制卸载 |
| [R17 真实集群验收](#真实集群验收待办) | 在隔离环境验证卸载、资源保留和重装 | 待执行，尚未连接真实集群演练 |

## R17-01 修复现有操作风险

| 风险 | 触发条件与影响 | 验收条件 |
|---|---|---|
| P1 非法动作误入安装 | [API](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java) 对普通组件只排除精确的 `UNINSTALL`，拼错的动作可能继续准备表单并下发。[执行面](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java) 也可能按普通发布处理 | API 在组件预检、表单准备及写入前拒绝非法动作。执行面在发布准备前独立拒绝，Helm 和清单路径都不能写入 |
| P1 卸载成功被记为失败 | Helm 已成功，[清理节点标记](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java)时列举或修改节点抛错，导致整次卸载被记为失败 | 记录卸载成功，在摘要和明细中提示核查标记。单个节点失败时继续检查其余节点，不重复执行 Helm |
| P2 补偿覆盖原失败 | 第二次占用检查或 Helm 失败后，恢复删除确认开关又抛错，原来的拒绝原因或失败结果丢失 | 保留原失败和安全提示，另行提示核查开关。只补偿本次打开的开关，脱敏记录技术故障 |

### 处理结果

- [API 动作校验](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L328)保留省略动作或传入 `null` 时默认安装的行为。显式动作按原值精确匹配，空白和错误大小写直接拒绝。各组件均支持 `INSTALL` 和 `UPGRADE`，普通组件兼容 `EDIT`，只有 GPU 支持 `REUSE`。R17-01 当时仅支持 Longhorn 卸载，[R17-05](#r17-05-metrics-server-试点) 新增 metrics-server，[R17-06](#r17-06-其他组件逐项评估) 再增加五个组件。
- [执行面](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseInstaller.java#L92)要求 API 明确传入动作。缺失、未知动作及仅在 API 记账的 `REUSE` 均不执行。保留管理员校验、逐条授权、发布归属、两次占用检查和原有操作记录状态流转。
- [节点清理](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L713)失败时继续处理其他节点。[写入前](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L292)重读节点，已消失或归属标记已变的节点跳过写入。使用刚核对过的资源版本提交标记变更。
- [开关恢复](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L638)失败时单独记录脱敏日志。[卸载结果](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentUninstaller.java#L179)以原始检查或 Helm 的结果为准，清理和补偿提示同时写入操作摘要和发布明细。管理员处理步骤见[卸载](longhorn.md#卸载)。

### 验证记录

- 先补充 [API 动作与记账](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4542)、[执行面动作](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1056)、[节点清理](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1269)和[开关补偿](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java#L1316)回归。原实现执行 43 例，35 例断言失败，复现三项风险。修复后全部通过。
- 相对基线新增 40 个用例，API 26 个、执行面 14 个。组件相关 15 个测试类共 627 例通过。根目录执行 `mvn -o -fae test`，七个后端模块共 5,646 例通过，失败、错误、跳过均为 0。
- 另用本地夹具串联 API 异步任务、请求和响应 JSON 序列化、执行面及模拟 Kubernetes API，核对 11 个场景的最终记账与刷新。涵盖节点归属和资源版本变化、外部发布、检查后出现新备份、开关写入失败以及 Helm 失败叠加补偿异常。Helm、数据库及权限服务使用测试替身，未连接真实集群或执行实际卸载。

## R17-02 操作类型与配方能力

[ComponentAction](../../platform-common/src/main/java/com/coding/common/models/k8s/dto/ComponentAction.java) 定义五种操作编码。接口和操作记录继续用原字符串，API 只对缺省或 `null` 补 `INSTALL`，再检查所选配方。执行面要求显式动作，独立校验操作和发布身份，拒绝 `REUSE`。空白、大小写错误和未知操作均拒绝。

[ComponentRecipe](../../platform-api/src/main/java/com/coding/platformapi/components/ComponentRecipe.java) 的 `supportedActions` 按[组件编码和集群画像](../../platform-api/src/main/java/com/coding/platformapi/components/ComponentRecipeCatalog.java#L36)声明。管理集群 12 份配方，业务集群 11 份，Harbor 仅管理集群可用。

| 组件 | 配方允许的动作 | 约束 |
|---|---|---|
| Istio、Calico、Harbor、SeaweedFS | `INSTALL`、`UPGRADE`、`EDIT` | 不开放复用或卸载 |
| cert-manager、Tekton、NFS CSI | `INSTALL`、`UPGRADE`、`EDIT`、`UNINSTALL` | 两种画像均须通过各组件的占用与归属检查 |
| OTel、Prometheus | `INSTALL`、`UPGRADE`、`EDIT`，仅业务集群增加 `UNINSTALL` | 管理集群含共享后端，执行面独立复核集群画像 |
| metrics-server | `INSTALL`、`UPGRADE`、`EDIT`、`UNINSTALL` | R17-05 新增卸载，要求平台管理员、固定发布、归属与 HPA 检查 |
| GPU Operator | `INSTALL`、`UPGRADE`、`REUSE` | 复用需通过实时预检，仅在 API 记账 |
| Longhorn | `INSTALL`、`UPGRADE`、`UNINSTALL` | 保留平台管理员、固定发布、卸载确认和占用检查 |

- [提交校验](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L328)和管理页的 [`POST /cluster/components`](../../platform-api/src/main/java/com/coding/platformapi/models/ComponentStatusDTO.java#L87) 共用配方。返回的操作范围不代表用户已获授权。租户功能开关接口不增加此字段。
- [组件面板](../../platform-web/src/components/cluster/ClusterComponentsPanel.vue#L132)按操作范围、版本、权限、归属和实时探测结果决定展示入口。页面编辑仍提交 `UPGRADE`，无需配方支持兼容编码 `EDIT`。没有配方或旧缓存缺少操作范围时不开放这些入口，重新探测可刷新状态。
- R17-02 只调整操作类型及其配方声明。下方验证数据记录当时的能力范围，上表按当前配方更新。

### R17-02 验证记录

- 先在旧实现上验证，后端 5 例、前端 2 例未通过新增的能力断言。整改后覆盖[配方隔离](../../platform-api/src/test/java/com/coding/platformapi/components/ComponentRecipeCatalogTest.java#L117)、[状态与缓存](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L1650)、[未声明操作的拒绝](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4585)、[接口与文档](../../platform-api/src/test/java/com/coding/platformapi/controllers/ClusterComponentEndpointsTest.java#L85)和[操作按钮及表单](../../platform-web/src/components/__tests__/componentInstallForm.test.ts#L68)。
- 本地调用实际配方和 API 动作校验，23 份配方与 5 种操作共 115 个组合，其中允许 69 个、拒绝 46 个。另验证 23 个缺省输入和 230 个非法输入。可下发的 90 个请求样本（含缺省动作）通过 JSON 往返校验，未新增执行请求字段。以上只验证操作范围与传输，不代表通过权限、归属或资源检查。
- 根目录执行 `mvn -o -fae test`，七个后端模块共 5,656 项通过，与 536 份 Surefire XML 的用例总数一致。前端执行 `node --experimental-strip-types --test` 覆盖 65 个测试文件，389 项通过。前后端均无失败、错误或跳过。前端类型检查与生产构建通过，Vite 提示部分资源包超过 500 kB。验证使用测试替身和本地渲染，未对真实集群执行安装或卸载。

### 五项关联风险处理结果

五项均已在 R17-03 处理。先按原有规则找到最近一次成功操作，再判断它能否提供当前安装配置。若先排除所有卸载记录，查询会错误选中卸载前的版本。

| 编号 | 风险 | 处理结果 |
|---|---|---|
| 1 | 重装继承卸载前的镜像来源 | [安装历史](../../platform-api/src/main/java/com/coding/platformapi/components/install/InstallHistory.java)以成功卸载为分界。未指定来源时采用新安装规则，重装失败只恢复本轮尝试。[回归](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4605) |
| 2 | 升级资格包含卸载及更早的记录 | [尝试查询和计数](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml#L123)只取当前安装周期内的安装、升级与编辑。取消记录只供回填。首次安装失败或结果未知时仍可按原规则重试 |
| 3 | 首次安装和卸载连续失败后丢失计划 | [卸载预检](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentUninstallService.java)可从本轮安装尝试核对发布，失败卸载不会覆盖安装参数。执行面仍须确认实际归属和占用。[回归](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4890) |
| 4 | 直传 `EDIT` 绕过升级资格 | [编辑与升级](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L383)均须有本轮平台安装依据。没有安装记录的旧调用会被拒绝。管理页编辑仍提交 `UPGRADE`。[回归](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4644) |
| 5 | 把已卸载的历史配置当成当前配置 | [组件状态](../../platform-api/src/main/java/com/coding/platformapi/services/ClusterComponentService.java)、[Harbor 地址](../../platform-api/src/main/java/com/coding/platformapi/registry/HarborInstallLocator.java)、[Istio 端口池](../../platform-api/src/main/java/com/coding/platformapi/services/IngressPortService.java)和 [OTel 采样率](../../platform-api/src/main/java/com/coding/platformapi/components/install/InstallTelemetry.java)只读有效安装。保留操作历史和清理用的历史资源定位，外部 GPU 复用不提供卸载资格 |

### 配方目录与构造方式

- [x] [ComponentRecipeCatalog](../../platform-api/src/main/java/com/coding/platformapi/components/ComponentRecipeCatalog.java) 统一按编码注册和查询。[各组件配方](../../platform-api/src/main/java/com/coding/platformapi/components/recipe)各占一个文件，从 `definition()` 查看支持的操作、前置依赖、专用表单和展示字段，再按发布顺序查看 Chart 版本、固定参数和默认值。
- [ComponentRecipe](../../platform-api/src/main/java/com/coding/platformapi/components/ComponentRecipe.java) 使用具名设置代替多组布尔参数重载。发布步骤和前置依赖在构造时复制，操作按枚举顺序返回。相同配置的画像各自生成配方，只有管理集群有 Harbor。
- [Prometheus](../../platform-api/src/main/java/com/coding/platformapi/components/recipe/PrometheusRecipes.java) 在管理集群的主发布后追加 Thanos。[OTel](../../platform-api/src/main/java/com/coding/platformapi/components/recipe/OtelOperatorRecipes.java) 在管理集群的两次 Operator 发布之间部署 Tempo。两种组件都只在业务集群声明卸载。
- [表单回归](../../platform-api/src/test/java/com/coding/platformapi/components/ComponentRecipeCatalogTest.java)覆盖画像隔离、专项开关、字段注册、选项顺序和未知键回退。拆分前后按相同输入比较两种画像下的 23 份配方和 43 个发布步骤，主版本、发布顺序、执行方式、固定值、默认值、依赖与操作集合一致。57 个不同字段的展示名、分组、选项和表单顺序一致。此处为本地配方核对，真实集群演练仍见 [R17-06 验证记录](#r17-06-验证记录)。

- 本次优化以 `8d5a7730` 为基线。9 个相关测试类共 585 项通过，根目录执行 `mvn -o -fae test`，7 个后端模块共 6,243 项通过，与 548 份 Surefire XML 报告核对一致，失败、错误和跳过均为 0。配方相关方法的控制结构最多两层。`MonitoringStorage` 只调整了 `addFields` 的可见性和注释，原有重试清理和存储校验未改动。

## R17-03 公共卸载流程

R17-03 首先接入 Longhorn，R17-05 接入 metrics-server，R17-06 继续接入五个组件。API 复用按组件编码注册的 [ComponentInstallHandler](../../platform-api/src/main/java/com/coding/platformapi/components/install/ComponentInstallHandler.java)，执行面复用 [ComponentLifecycle](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentLifecycle.java)。组件需要在两侧明确声明固定发布和检查逻辑，任一侧缺失时拒绝操作。

### 预检与确认

1. 在平台视图使用具有集群管理权限的管理员账号，从[组件面板](../../platform-web/src/components/cluster/ClusterComponentsPanel.vue#L137)发起 `POST /cluster/components/uninstall/preflight`，只传 `clusterId`、`componentCode`。[接口](../../platform-api/src/main/java/com/coding/platformapi/controllers/ClusterController.java#L267)返回[确认范围](../../platform-api/src/main/java/com/coding/platformapi/models/ComponentUninstallPreview.java)或阻断原因。预检只读，不创建操作、获取 Helm 配置、设置删除开关或清理资源。
2. [API](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentUninstallService.java)按当前集群画像、安装历史和反向依赖复核。[卸载计划](../../platform-api/src/main/java/com/coding/platformapi/components/install/UninstallPlan.java)按处理器声明的顺序核对全部发布。同一发布分阶段安装只卸载一次。漏项、重复项、跨命名空间同名发布及未单独确认归属的清单均阻断。[执行面](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentUninstaller.java)独立核对固定目标、实时归属与占用，结果不完整时拒绝确认。
3. [集群详情](../../platform-web/src/views/ClusterDetailView.vue#L143)显示集群名称和 ID、命名空间、发布顺序、配方版本、影响范围和保留数据。必须精确输入首个目标的发布名。切换集群、离开页面或失去管理权限后原确认失效。阻断时在组件行说明原因，处理后可重新预检。
4. 继续使用 `POST /cluster/components/apply` 和 `action=UNINSTALL`。[提交请求](../../platform-api/src/main/java/com/coding/platformapi/models/ComponentApplyRequest.java)的 `editableValues` 只接受 `confirmRelease` 和 `uninstallRevision`。后者原样使用预检返回的 `revision`。旧客户端只传发布名会被拒绝。版本绑定集群、名称、画像、发布清单、相关操作 ID 和现场资源版本，只用于比较变化。提交时重新预检，不能凭版本绕过权限或归属检查。

### 执行与结果

- [操作登记](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentOperationGuard.java)在事务外探测依赖，卸载要求反向依赖明确未安装。安装依赖该组件的其他组件时，也要核对前置条件。两端在短事务内复用集群行锁，比较操作版本及画像后登记 `PENDING`，提交后才投递任务。同一组件仍受原有唯一键约束。事务内不调用集群或 Helm。
- [异步卸载](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L745)沿用组件审计、操作记录和终态保存重试，绕过安装表单、建桶、凭据准备和安装后联动。工作线程复核管理员、依赖和操作状态。执行面核对集群连接版本和整批资源版本，逐项复核并按序下发，遇到失败或撤权停止。仅重试记账，不自动重放 Helm。
- [操作结果](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentInstallService.java#L793)须覆盖原定目标并保持顺序。执行可能改变集群后重新探测组件和集群能力。管理员手动中止仍只释放平台操作锁，不能终止已经启动的 Helm 进程。

| 结果 | 含义与处理 |
|---|---|
| 预检阻断或提交被拒 | 尚未登记，处理阻断原因后重新预检 |
| `CANCELED` | 下发前复核未通过或执行面全部跳过。若为人工中止，先核查在途进程 |
| `FAILED` | 占用复核、写入或 Helm 明确失败，查看原始业务原因及补偿提示 |
| `PARTIAL` | 部分发布已经卸载，核对明细并恢复或核清现场后重新预检。缺失目标不自动跳过 |
| `UNKNOWN` | 调用超时、无法取得退出结果或回包不完整，先核对实际发布及资源，再决定下一步 |
| `SUCCESS` | 卸载已完成。若有残留标记，按[操作说明](longhorn.md#卸载)核查，不重复卸载 |

### R17-03 验证记录

- 先补回归测试。最后一轮边界复测覆盖 40 项，修复前 6 项失败，修复后全部通过。根目录执行 `mvn -o -fae test`，七个后端模块共 5,747 项通过，比 R17-02 增加 91 项。与 540 份 Surefire XML 的用例数一致，失败、错误和跳过均为 0。
- [操作历史与并发登记](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentOperationHistoryTest.java)使用真实 Mapper XML、Spring 事务和 H2 的 MySQL 兼容模式。并发提交覆盖同组件互斥、依赖两端互斥。[权限脚本](../../platform-api/src/test/java/com/coding/platformapi/security/OverviewPermissionMigrationTest.java)在内存库连续执行两次，只新增一条管理员绑定。
- [依赖检查](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentOperationGuardTest.java)、[多发布处理](../../k8s-server/src/test/java/com/coding/k8sserver/components/install/ComponentUninstallerTest.java)和[执行面接口](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/ComponentInstallControllerTest.java)覆盖探测失败、并发中止、版本变化、撤权、重复提交、部分完成、结果未知及清理警告。多发布与反向依赖使用测试配方，不扩大生产开放范围。
- 本地串联 API 异步任务、JSON 请求与响应、执行面和模拟 Kubernetes API，17 个场景通过。覆盖外部归属、确认后变更、排队后撤权、开关冲突、占用变化、补偿和清理失败、超时、空结果及响应丢失。未连接真实业务数据库或集群，未对现场执行卸载。
- 前端执行 `node --experimental-strip-types --test`，66 个测试文件共 403 项通过，失败和跳过均为 0。`npm run build` 的类型检查和生产构建通过，Vite 提示部分资源包超过 500 kB。使用 Chrome 打开本地构建并模拟接口，验证阻断与重检、文本展示、错误输入、取消、正确确认只提交一次，以及清理提示保留到操作详情。

## R17-04 Longhorn 接入

R17-04 已完成。沿用[公共卸载流程](#r17-03-公共卸载流程)、平台管理员复核、固定发布及输入 `platform-longhorn` 的二次确认。只对 Longhorn 增加以下保护，其他组件的可用操作保持不变。

| 复核项 | 修复前的风险 | 处理结果 |
|---|---|---|
| 01 重装验盘 | 卸载留下的节点标记能让非空盘跳过检查 | [单独预检](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornPreflight.java#L134)和实际安装都核对当前集群的发布、节点标记及 [Longhorn 磁盘配置](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L223)。首次安装、只剩卸载历史或新增磁盘按新盘检查。正常升级和失败安装重试可复用已确认的原盘 |
| 02 删除确认开关 | 无效取值被覆盖，写入后开关变化仍可能执行，失败时可能关闭他人打开的开关 | [开关写入](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L621)只接受明确的 `true` 或 `false`。写后核对服务端回执，交给 Helm 前重读。仅当 UID、资源版本和值与本次打开的回执一致时才回退。回执不明或补偿失败时提示核查 |
| 03 节点清理 | 可能清理同名新节点、已改路径或卸载期间新增节点的标记 | [卸载前记录](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L701)节点名、UID 和挂载点，成功后逐个重读并按最新资源版本更新。归属变化或标记不完整时跳过写入并告警。单个节点失败不影响其他节点及卸载成功状态 |
| 04 存储占用 | 仅检查快照内容会漏掉未绑定快照，卷或基础镜像消失后仍可能有数据相关资源 | [复查占用](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L411)覆盖各命名空间，新增 `engines`、`sharemanagers` 和 `backingimagedatasources`。[CSI 快照](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L465)结合快照类、内容及同命名空间的源 PVC 判断归属。明确属于其他驱动的快照不阻断，归属无法核实、读取失败或列表不完整时停止 |
| 05 发布归属 | 同标签普通 Secret 或同名外部管理工作负载可能被误认 | [逐个核对发布历史](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L174)的 Secret 类型、固定命名规则、修订号、命名空间及平台标签。管理 DaemonSet 存在时校验 Helm 管理者、发布名与发布命名空间。仍允许清理已有合法发布记录但未创建管理工作负载的失败安装 |
| 06 卸载钩子 | Helm 默认等待时间短于 Job 时限，进程退出时任务可能仍在删除资源 | [Chart 钩子](../../k8s-server/src/main/resources/charts/components/longhorn/1.12.2/chart/templates/uninstall-job.yaml)上限为 900 秒。Longhorn 指定 Helm 等待 16 分钟，[本地进程](../../k8s-server/src/main/java/com/coding/k8sserver/helm/HelmRunner.java#L490)至少等待 17 分钟。旧 Job 未结束或无法核实时阻止重复操作。超时、未取得退出结果或失败后无法确认钩子结束时返回 `UNKNOWN`，保留开关和标记 |
| 关联项 安装失败补偿 | 查询发布或撤销标记再次失败时覆盖原业务原因 | [安装补偿](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/LonghornManagedRelease.java#L252)只撤销本次新增且身份未变的标记。无法核实是否留下发布时保留现场，逐节点记录脱敏诊断，保留原异常或 Helm 退出码 |

### R17-04 验证记录

- [新增回归用例](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/LonghornProtectionTest.java)先复现风险，再验证修复。专项运行 Longhorn、公共卸载、组件控制器及 Helm 的 6 个测试类，共 233 项通过，其中新增保护用例 75 项。
- 本地用回环 HTTP 串联 API 异步任务、`K8sComponentClient`、`K8sServerGateway` 和执行面，检查 21 个场景。7 个预检阻断场景未下发，4 个成功、6 个明确失败、4 个结果未知。逐项核对 Helm 调用次数和操作记录的提示。Mapper、授权依赖、Kubernetes API 和 Helm 均使用测试替身。
- 本地另测 25 个存储场景。14 类 Longhorn 数据资源、默认与自定义存储类 PVC、保留 PV 和挂载记录均能阻断卸载。4 类常驻管理资源及已确认属于其他驱动的 PVC、PV 和挂载记录不阻断。
- 用 Helm 4.2.0 按 Kubernetes 1.32、1.34、1.35 离线渲染 Longhorn 1.12.2，核对卸载钩子、Job 时限、节点选择器、管理工作负载和 5 个相关 CRD。模拟进程验证专用等待时间与普通 Chart 参数。另将探测脚本的空盘检查指向本地临时目录，6 个用例通过，覆盖空目录、`lost+found`、隐藏文件、相似目录名及新旧盘上的副本目录。
- 根目录执行 `mvn -o -fae test`，七个后端模块共 5,845 项通过，与本轮 542 份 Surefire XML 核对一致，失败、错误和跳过均为 0。JDK 21 语法树复核本次涉及的 10 个 Java 文件，控制结构最多两层。未连接真实业务数据库或 Kubernetes 集群，未实际卸载或改动主机磁盘。

## R17-05 metrics-server 试点

[业务集群和管理集群](../../platform-api/src/main/java/com/coding/platformapi/components/recipe/MetricsServerRecipes.java#L18)均开放卸载。安装、升级和编辑沿用原有的标准 Chart 流程。[API 处理器](../../platform-api/src/main/java/com/coding/platformapi/components/install/MetricsServerInstallHandler.java)和[执行面生命周期](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/MetricsServerLifecycle.java)分别按组件编码注册，共用[固定发布标识](../../platform-common/src/main/java/com/coding/common/models/k8s/dto/MetricsServerPlan.java)。其他组件的开放条件见 [R17-06](#r17-06-其他组件逐项评估)。

### 卸载前检查

1. 使用平台管理员身份进入集群组件页，重新探测组件后点击卸载。目标只有 `kube-system/platform-metrics-server`，Chart 版本为 `3.14.0`。核对集群、发布名和影响提示，输入完整发布名 `platform-metrics-server` 确认。即使探测到正在运行的工作负载，缺少可核实的平台安装记录时仍禁止卸载。
2. [共用归属检查](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ComponentReleaseGuard.java)核对每个 Helm 修订的 Secret 类型、名称、命名空间、平台标签、组件和集群。[当前发布](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/MetricsServerUninstall.java#L103)按修订号判断，允许已部署或安装失败的发布继续检查。缺失、重复、仍在变更、归属不符、未读完的列表和无法确认的状态都阻断。
3. [执行面](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/MetricsServerUninstall.java#L80)逐项核对下表 9 个对象的 Helm 管理标签、发布注解、名称、作用域、UID 和资源版本。缺失、正在删除、归属不符或无法读取的对象均阻断。[后端核对](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/MetricsServerUninstall.java#L127)还要确认 Service 的选择器、Pod 标签、服务账号和端口，以及 APIService 的组、版本和目标服务。

| 资源范围 | 固定名称 |
|---|---|
| `kube-system` 的 Deployment、Service、ServiceAccount | 三者均为 `metrics-server` |
| `kube-system` 的 RoleBinding | `metrics-server-auth-reader` |
| 集群级 APIService | `v1beta1.metrics.k8s.io`，指向 `kube-system/metrics-server:443` |
| ClusterRole | `system:metrics-server`、`system:metrics-server-aggregated-reader` |
| ClusterRoleBinding | `system:metrics-server`、`metrics-server:system:auth-delegator` |

### HPA 依赖和重装

- [跨命名空间读取 HPA](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/MetricsServerUninstall.java#L187)使用 `autoscaling/v2`，与[创建和更新 HPA 时的来源判断](../../platform-api/src/main/java/com/coding/platformapi/services/HpaService.java#L110)一致。未声明指标、空指标列表、`Resource` 和 `ContainerResource` 依赖资源指标服务。混合指标中出现任何一项依赖都会阻断。仅使用来源明确的 `Pods`、`Object` 和 `External` 指标可以通过此项检查。
- Fabric8 列表模型会给缺失的 `items` 补空集合。预检通过现有管理客户端读取并校验原始列表，拒绝缺字段、错误类型、未读分页、分片、未知来源及读取失败。检查失败时不返回可提交的确认版本。
- 提交和排队后重新预检，调用 Helm 前再读发布、受管对象和 HPA。确认后若发布或对象版本变化，须重新预检。独立指标 HPA 的变化不影响确认。集群读取和 Helm 删除之间没有跨系统事务，卸载期间请暂停相关发布变更及依赖资源指标的 HPA 创建、更新。
- 卸载后 `kubectl top` 无法再通过该服务获取节点和 Pod 资源指标。保留业务工作负载、HPA、自定义和外部指标服务，不删除命名空间或被绑定的系统内置角色。沿用公共流程重新探测组件和集群能力，`hpa-resource-metrics` 按探测结果更新。重新安装使用当前配方，成功卸载之前的配置不作为默认值或升级依据。重装后检查组件健康和指标能力，再恢复相关 HPA。

### R17-05 验证记录

- 先补[API 回归](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentInstallServiceTest.java#L4680)、[能力刷新](../../platform-api/src/test/java/com/coding/platformapi/services/ClusterComponentServiceTest.java#L1028)和[执行面回归](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/MetricsServerUninstallTest.java)。原实现缺少卸载能力。追加边界测试复现了不完整列表被当作空结果、指标来源残缺、同名 Service 改指向和 Pod 模板不匹配等问题。
- Helm 离线渲染覆盖 Kubernetes 1.32、1.34、1.35，每个版本分别使用 1 和 3 个副本。6 组均核对了上述 9 个对象及指标服务的选择器、账号和 APIService 目标。
- 编译本轮工作开始前的配方目录，与新实现逐项比较。23 份配方的 276 个非操作字段一致。对 115 个“画像配方与动作”组合调用实际动作校验，允许 71 个、拒绝 44 个，仅有两种画像下的 metrics-server 新增 `UNINSTALL`。另验证 23 个缺省动作和 230 个非法输入。
- 在本机串联 API 异步任务、HTTP 和 JSON 传输、执行面及模拟 Kubernetes API，使用 Chart 渲染结果模拟受管对象，33 个卸载场景通过。覆盖两种画像、指标类型、发布变化、检查不完整、提交后新增依赖、明确失败和结果未知。未通过检查时 Helm 调用为零，执行结果不明时没有自动重试。
- 两种画像分别连续运行安装、编辑、升级、卸载、重装。副本数从 2 调整到 3，升级保留 3，成功卸载后资源指标能力关闭，重装回到默认 1 副本且能力恢复。数据库、鉴权、集群探测响应及 Helm 写入使用测试替身，未对真实集群安装或卸载。
- 根目录执行 `mvn -o -fae test`，七个后端模块共 5,939 项通过，与 543 份 Surefire XML 相符，失败、错误、跳过均为 0。包含 metrics-server 执行面 79 项。发布历史、完整列表及资源身份检查由两个组件共用，另复测 Longhorn 21 个本地串联场景，覆盖存储占用、开关补偿、清理失败及结果未知。
- 前端 `node --experimental-strip-types --test` 覆盖 67 个文件共 413 项，无失败或跳过。[操作入口](../../platform-web/src/components/__tests__/componentInstallForm.test.ts)和[二次确认](../../platform-web/src/components/__tests__/componentUninstall.test.ts)覆盖实际组件渲染、权限、提交参数及刷新。`npm run type-check` 和 `npm run build-only` 通过，Vite 提示部分资源包超过 500 kB。

## R17-06 其他组件逐项评估

以下五项已按顺序接入。共用 [R17-03](#r17-03-公共卸载流程) 的平台管理员校验、二次确认、操作互斥、状态刷新和重装分界。只能卸载当前平台在目标集群管理的固定 Helm 发布。预检覆盖所有租户和命名空间，包括尚未运行的配置。读取不完整、归属不清、已确认的发布变化或仍有使用者时拒绝卸载，不提供强制删除入口。

| 子项 | 组件 | 适用画像 | 必须核对的范围 |
|---|---|---|---|
| R17-06-01 | cert-manager | 业务、管理 | OTel 依赖，证书、签发机构、签发请求、ACME 资源、自动签发与 CA 注入 |
| R17-06-02 | Tekton | 业务、管理 | 流水线定义和运行、各命名空间内的自定义资源、Operator 管理关系和 CRD 保留 |
| R17-06-03 | NFS CSI | 业务、管理 | 存储类、卷及挂载、工作负载模板、快照、其他驱动使用的共享快照控制器 |
| R17-06-04 | OTel | 仅业务 | 注入、采集和追踪配置、Operator 自定义资源、CRD 保留及关联凭据 |
| R17-06-05 | Prometheus | 仅业务 | 采集目标、规则、告警、远程写入、平台联动和持久化数据 |

管理集群的 OTel 和 Prometheus 配方分别包含 Tempo 和 Thanos。共享后端、存储和其他集群的使用情况需要另行核实，本轮不开放。Istio、Calico 禁止卸载。GPU Operator、Harbor、SeaweedFS 继续关闭，分别涉及节点驱动和外部复用、跨集群镜像、存储桶与业务数据。

### 共同的判定和操作顺序

1. 在维护窗口暂停新增使用者，核对平台外的调用方、直接 IP 连接和外部存储。由平台管理员打开集群组件页，先预检，再输入本次显示的完整发布名。能力由画像配方决定，按钮可见只说明有预检入口。
2. [API](../../platform-api/src/main/java/com/coding/platformapi/services/ComponentUninstallService.java) 在预检、提交和工作线程下发前检查平台可见的配置。[占用查询](../../platform-data/src/main/resources/mapper/system/PlatformComponentOperationMapper.xml)按集群覆盖所有租户，包含还未创建 Kubernetes 对象的配置。未通过权限、安装历史、前置或反向依赖校验时不下发。控制器释放的资源、集群外的服务和平台数据库之间没有分布式事务，无法靠一次扫描阻止检查后从集群外新增引用。
3. [执行面](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/ConditionalUninstall.java)按[固定发布](../../platform-common/src/main/java/com/coding/common/models/k8s/dto/ComponentReleases.java)检查连接、所有 Helm 修订的归属、当前修订的 Chart 和真实清单。[逐项核实](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/UninstallResources.java)对象名、作用域、Helm 归属、UID 和资源版本，跨命名空间检查使用者。预检不写资源。执行时重新读取并对照确认摘要，拒绝未知发布、额外卸载钩子、权限不足、未完成的分页或版本变化。
4. 对 Tekton、OTel、Prometheus，先在 Operator 在线时按[固定顺序](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/OperatorRemoval.java)逐个清理已核实的控制器配置。每次删除带 UID 和资源版本前提。Tekton 根配置使用孤立删除，其他配置使用前台删除，均等待对象消失。每步重查剩余对象和集群引用，随后才执行一次 Helm 卸载。超时或复核失败就停止，不强删终结器，不自动重试。若已经开始清理，先查操作记录和现场，必要时由平台升级恢复缺失配置。成功卸载后重装从当前表单开始，沿用原来的安装阶段数。

### CRD 保护和旧发布

- [删除 CRD 会删除该类型的所有实例](https://kubernetes.io/docs/tasks/extend-kubernetes/custom-resources/custom-resource-definitions/#delete-a-customresourcedefinition)。平台不直接删除 CRD。Tekton 子组件终结器的额外行为见下文。除了核对 [Helm 保留标记](https://helm.sh/docs/howto/charts_tips_and_tricks/#tell-helm-not-to-uninstall-a-resource)，还要检查属主引用，防止[垃圾回收](https://kubernetes.io/docs/concepts/architecture/garbage-collection/)随控制器删除定义。
- [Helm 4.2 卸载实现](https://github.com/helm/helm/blob/v4.2.0/pkg/action/uninstall.go)按发布中保存的清单过滤保留对象。[预检](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/HelmUninstallManifest.java)读取当前修订实际保存的清单，逐项核对其中的 CRD 和线上对象都有 `helm.sh/resource-policy: keep`。单独重发平台、修改本地 Chart 或仅给集群对象补注解，都不能改变旧发布的清单。
- 旧版 Tekton 和 OTel 缺少保护时，先核实归属和在用配置，再通过新版本平台按现有参数完成一次组件升级或编辑，确认最终修订已生效，再重新预检。只有引导阶段、升级失败后资源不全、归属不明时须先核对现场。禁止手工改写 Helm Secret 或删除 CRD 来绕过预检。

### R17-06-01 cert-manager

- [检查规则](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/CertManagerUninstall.java)适用于两种画像的 `cert-manager/platform-cert-manager`。OTel 必须明确未安装。检查证书、签发请求、Issuer、ClusterIssuer、Order、Challenge 以及扩展类型，另查 Ingress、Gateway、原生 CSR 和 CA 注入引用。
- 六项 CRD 保留。仅对已经卸载 OTel 后仍带 CA 注入注解的固定转换定义做专门核实，要求四项保留定义的身份和注解符合预期、实例为空、发布记录及相应控制器和服务消失。其余外部注入依赖仍阻断。

### R17-06-02 Tekton

- [检查规则](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/TektonUninstall.java)适用于两种画像的 `tekton-operator/platform-tekton-operator`。平台流水线定义、未结束的运行或待部署任务，以及集群中其他 Task、Pipeline、Run、Trigger 等实例都会阻断。按现场注册的 API 检查各命名空间和集群级类型。
- `lite`、`basic`、`all` 均按两遍安装、一个发布处理。[两遍使用的模板](../../k8s-server/src/main/resources/charts/components/tekton-operator/0.81.2/chart/templates/kubernetes-crds.yaml)标记保留 13 项 Operator CRD。子配置须按属主 UID 追溯到本发布 `TektonConfig/config`。仅对 [Triggers 0.37.1 的五个内置拦截器](https://github.com/tektoncd/triggers/blob/v0.37.1/config/interceptors/core-interceptors.yaml)核实固定服务、端口、路径和 InstallerSet、Trigger 两级属主后放行。
- [Operator 0.81.2 的终结器](https://github.com/tektoncd/operator/blob/v0.81.2/pkg/reconciler/shared/tektonconfig/tektonconfig.go#L65-L112)会清理子组件。[Pipeline](https://github.com/tektoncd/operator/blob/v0.81.2/pkg/reconciler/kubernetes/tektonpipeline/finalize.go#L32-L48) 和 [Trigger](https://github.com/tektoncd/operator/blob/v0.81.2/pkg/reconciler/kubernetes/tektontrigger/finalize.go#L32-L48) 可直接删除各自的业务 CRD，独立于 Helm 的保留标记。**空的业务 CRD 可能随控制器清理**。任何业务实例、外部归属或无法读取的类型都会阻断。操作期间必须停止创建流水线、触发器和相关资源。
- [默认目标命名空间](https://github.com/tektoncd/operator/blob/v0.81.2/pkg/reconciler/common/targetnamespace.go)可能由根配置直接持有。平台仅请求[孤立删除](https://kubernetes.io/docs/tasks/administer-cluster/use-cascading-deletion/#delete-owner-objects-and-orphan-dependents)该配置，保留 `tekton-pipelines`。若命名空间跟随其他子组件、另有命名空间或无关 CRD 会被连带删除，[禁止执行](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/TektonDependents.java)。根配置退出后，仅对确认过且正在删除的子组件和业务定义再等待最多 90 秒。删除后要求原命名空间 UID 未变化、属主已解除且没有进入删除状态。

### R17-06-03 NFS CSI

- [检查规则](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/CsiNfsUninstall.java)适用于两种画像的 `kube-system/platform-csi-driver-nfs`。检查中间件、应用的持久化和内联驱动配置，集群内检查额外存储类、PV、PVC、卷挂载、临时卷、工作负载模板和内联 CSI。原生 NFS 卷按独立路径处理。
- 发布会移除 `nfs-csi`、`nfs-csi-snapclass` 和共享快照控制器，两个类都不能是默认类。其他驱动创建的快照类、快照、组快照和快照内容同样会阻断。保留三项快照 CRD，平台不删除业务卷或 NFS 服务器上的文件。

### R17-06-04 OTel

- [检查规则](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/OtelUninstall.java)仅适用于业务集群的 `opentelemetry-operator-system/platform-otel-operator`。网关自身引用按 Collector、Deployment、ReplicaSet 到 Pod 的控制器 UID 识别。检查应用和服务的采集、日志配置，命名空间、Pod 和模板注入，已知网关引用、Istio Telemetry、网格默认追踪规则、采集规则和其他 OTel 实例。
- [两遍配方](../../platform-api/src/main/java/com/coding/platformapi/components/recipe/OtelOperatorRecipes.java)都给四项 CRD 加保留标记。只清理当前发布在 `monitor` 的三项 Instrumentation、两个 Collector，以及存在且与平台生成规格一致的网关 ServiceMonitor。保留外部追踪后端和平台单独管理的 ES 凭据。管理集群含 Tempo，不开放卸载。

### R17-06-05 Prometheus

- [检查规则](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/PrometheusUninstall.java)仅适用于业务集群的 `monitor/platform-kps`。检查应用和中间件监控配置、监控与告警资源、远程读写、网格和 OTel 规则，以及[直接数据源引用和卷保留策略](../../k8s-server/src/main/java/com/coding/k8sserver/components/install/PrometheusConsumers.java)。自监控和默认规则必须能与本次发布对应，额外或被改写的采集规则、告警路由、自动删卷策略等均阻断。
- 监控 CRD 由 Chart 单独安装，十项约定类型必须可核实且不能出现在 Helm 待删清单。先清理受管 Prometheus、Alertmanager 实例和经核实的可选 `monitor/platform-webhook`。保留独立的 PVC 和平台告警凭据 `platform-alert-token`，不清理远端 Thanos 数据。管理集群含 Thanos，不开放卸载。

### R17-06 验证记录

在仓库根目录执行 `mvn -o -fae test`，7 个后端模块共 6,239 项测试通过，与 548 份 Surefire XML 报告相符，失败、错误和跳过均为 0。执行 `git diff --check` 并单独检查新增文件，未发现本轮新增的空白错误。

- 按五项顺序先加失败用例，再实现检查。执行面专项覆盖 [cert-manager 54 项](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/CertManagerUninstallTest.java)、[Tekton 58 项](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/TektonUninstallTest.java)、[NFS CSI 38 项](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/CsiNfsUninstallTest.java)、[OTel 50 项](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/OtelUninstallTest.java)、[Prometheus 64 项](../../k8s-server/src/test/java/com/coding/k8sserver/controllers/cluster/PrometheusUninstallTest.java)，合计 264 项。覆盖无人使用、跨租户使用、读取失败、子资源归属、延迟清理、权限或集群变化与执行中新增依赖。[Mapper 测试](../../platform-api/src/test/java/com/coding/platformapi/services/ComponentOperationHistoryTest.java)用 H2 的 MySQL 模式核对实际 XML 查询。
- 用本轮开始前的配方目录和当前实现比较 23 份配方。115 种画像配方与动作组合中允许 79 种、拒绝 36 种，只新增表中 8 个 `UNINSTALL` 组合。276 个非动作字段除 OTel 的 CRD 保留注解外一致，23 个缺省动作和 230 个非法输入符合预期。12 种表单的重装参数与首次安装一致。
- 对 Kubernetes 1.32、1.34、1.35 分别执行 `helm template`，每个版本分别按安装和 `--is-upgrade` 方式各渲染 21 次，包含全部两阶段发布。两种方式最终清单的资源类型、名称、命名空间以及 CRD 内容一致。用本机 Helm 4.2.0 和隔离的模拟 Kubernetes API 执行 36 次卸载，Helm 发出的 CRD 删除请求均为 0。两组反向验证只从模拟的历史清单中移除保留标记，线上对象保留注解，Helm 仍分别对 Tekton 的 13 项和 OTel 的 4 项 CRD 发出删除请求。此处观察的是 Helm 客户端发出的请求，Operator 终结器另行模拟。
- 把 12 种表单的最终清单以 Helm 历史格式送入本地测试，串联 API 异步任务、HTTP、执行面和模拟 Kubernetes API。三个版本共 84 个场景通过，覆盖成功、执行前无权读取、连接变化、明确失败和结果未知。权限和连接复核不通过时 Helm 调用为 0，失败或结果未知时不重试。另复测 Longhorn 21 个和 metrics-server 33 个场景。
- 前端通过 `node --experimental-strip-types --test` 运行 67 个测试文件，423 项通过。类型检查和生产构建通过，Vite 提示部分产物压缩后超过 500 kB。使用 `npm.cmd run type-check` 和 `npm.cmd run build-only`，构建输出写入本轮验证目录。
- 本地验证未连接真实业务或管理集群，未实测真实 Operator 终结器、垃圾回收和存储后端。后续按[真实集群验收待办](#真实集群验收待办)逐项演练。

## 真实集群验收待办

**管理集群已完成一轮只读预检，完整验收待执行。** 使用隔离的业务集群和管理集群及专用测试数据。仅在隔离环境验证旧清单、失败补偿和删除行为。两种画像分别验收，保留每个组件的实际结果。

- [ ] **权限与范围**　核对[预检权限](../../platform-data/src/main/resources/db/migration/V2026_12_29_1__component_uninstall_preflight.sql)和管理员身份。按[配方能力](#r17-02-操作类型与配方能力)核对业务集群 7 个、管理集群 5 个可卸载组件。无权限或画像不支持时，确认没有下发卸载。
- [ ] **公共流程**　按[预检与确认](#预检与确认)验证预检只读、在用阻断、确认后新增引用、版本变化及撤权。对允许卸载的组件，移除测试占用后重新预检，再验证卸载、状态刷新、重装和恢复可用。核对[操作结果](#执行与结果)与现场一致，结果未知时先查现场。
- [ ] **[Longhorn](#r17-04-longhorn-接入)**　验证卷和快照占用阻断、删除开关补偿、卸载 Job 结束状态、节点标记清理和重装时的非空盘保护。
- [ ] **[metrics-server](#r17-05-metrics-server-试点)**　验证资源指标 HPA 阻断，卸载后保留业务工作负载和独立指标 HPA，重装后确认节点及 Pod 指标恢复。
- [ ] **[cert-manager](#r17-06-01-cert-manager)**　验证 OTel 和证书引用阻断，卸载后核对六项 CRD 保留，重装后验证签发。
- [ ] **[Tekton](#r17-06-02-tekton)**　按[旧发布保护规则](#crd-保护和旧发布)检查缺少保留标记时阻断。有业务实例时拒绝卸载。验证真实终结器和垃圾回收，核对目标命名空间 UID 不变、13 项 Operator CRD 保留，单独记录空业务 CRD 的去留。
- [ ] **[NFS CSI](#r17-06-03-nfs-csi)**　验证挂载、默认类及其他驱动对共享快照控制器的依赖会阻断卸载。核对三项快照 CRD 和 NFS 服务端文件保留。
- [ ] **[OTel](#r17-06-04-otel)**　仅在业务集群演练。验证旧清单、注入和采集引用阻断，核对四项 CRD、外部后端和独立凭据保留。检查转换 Webhook 在卸载期间的行为及重装后能否正常转换。
- [ ] **[Prometheus](#r17-06-05-prometheus)**　仅在业务集群演练。验证外部采集、告警和自动删卷策略阻断，核对监控 CRD、PVC、告警凭据及远端数据保留，重装后检查采集和告警。

完成每项后在此记录日期、集群画像、平台与组件版本、操作记录 ID、预期与实际结果及脱敏证据。失败或未覆盖的场景保留未勾选状态，注明原因和复验结果。

### 2026-12-31 管理集群只读预检

北京时间 17:02–17:17，测试管理集群 `coding-cluster`，Kubernetes v1.37.4。平台五个服务的应用修订均为 133，镜像标签均为 `20261231163038`。使用已登录的管理员会话从租户视图进入平台视图，检查后切回原租户。业务集群当时已禁用，未启用或测试。

平台入口日志中，4 次管理员预检均返回 HTTP 200，页面分别显示下列阻断原因。另一次匿名预检返回 HTTP 401、业务码 4003。此次验证没有调用 `/cluster/components/apply`，没有卸载操作 ID。

| 组件及现场 Chart 版本 | 预期 | 实际结果 |
|---|---|---|
| metrics-server 3.14.0 | 有资源指标 HPA 时阻断 | 预检提示先迁移 HPA。现场 4 个 HPA 使用 CPU 资源指标 |
| Tekton 0.81.2 | 平台流水线在用时阻断 | 命中已有流水线。未进入旧发布清单校验 |
| cert-manager v1.21.2 | 存在 OTel 依赖时阻断 | 提示 OTel 仍存在或状态未知。现场 OTel 已安装，另有 3 张就绪证书 |
| NFS CSI 4.13.6 | 中间件使用存储时阻断 | 命中 Milvus 实例。现场另有默认存储类和 18 个 NFS PV，未单独触发这两项检查 |
| Longhorn 未安装 | 没有可管理的发布时不提供卸载入口 | 仅显示安装入口，未验证卷占用和开关补偿 |
| OTel 0.126.0、Prometheus 92.10.1 | 管理集群不开放卸载 | 均无卸载按钮，未验证业务集群或直接调用时的画像限制 |

只读比对当时的 Helm 修订清单和集群 CRD，两边的名称集合相同。cert-manager 的 6 项和 NFS CSI 的 3 项均有 `helm.sh/resource-policy: keep`。Tekton Operator 的 13 项和 OTel 的 4 项在两边均缺少该标记，后续修复记录见下节。此次没有移除现有占用，未验证实际卸载、终结器、重装、失败补偿和数据保留，以上清单继续保留未勾选状态。

### 2026-12-31 管理集群 CRD 保留策略修复

为避免重放整套 OTel 配方时重新处理 Tempo 和存储凭据，本次只更新两个 Operator 的 Helm 发布。使用项目内同版本 Chart，复用现有参数，跳过钩子。先在服务端预演，逐对象比较新增保留标记后的预期清单，再依次升级。没有发起平台卸载或安装任务，没有对应的平台操作 ID。

| 发布 | Chart 版本 | Helm 修订 | 实测结果 |
|---|---|---|---|
| `platform-tekton-operator` | 0.81.2 | 12 → 13 | 28 个对象中仅 13 个 CRD 增加保留标记，发布状态为 deployed |
| `platform-otel-operator` | 0.126.0 | 34 → 35 | 24 个对象中仅 4 个 CRD 增加保留标记，发布状态为 deployed |

复核最新 Helm 清单和现场对象，17 个 CRD 均有 `keep` 且 UID 不变。TektonConfig 保持 lite。OTel 网关采集器的现场对象发生更新，两套采集器的清单声明字段均保留且就绪，相关 Pod 没有重启。Tempo 仍为修订 21，PVC UID 不变。采样期间 OTel 发出的 span 和 Tempo 接收的 span 均增加 199。该结果仅验证修复后的运行状态，隔离环境仍需按[旧发布保护规则](#crd-保护和旧发布)验证缺少标记时的阻断及实际卸载后的资源保留。
