# 集群准入与自定义资源

平台管理员从「集群 → 集群管理 → 集群详情」进入。集群组件负责安装和升级，准入控制负责查看与维护准入 Webhook，自定义资源页只读。原生准入策略页维护集群内的 CEL 策略及绑定。三个标签页的查询权限为 `platform:cluster:manage`。Webhook 和原生策略变更分别要求 `platform:cluster:webhook:manage` 和 `platform:cluster:policy:manage`，并且仅限平台管理员。打开标签页时加载，支持手动刷新，无后台巡检或自动清理。

## 发布与验证

更新 `k8s-server`、`platform-api`、`platform-web`。后端构建包含本次更新的 `platform-common`、`k8s-core`。已有环境按顺序应用缺少的权限迁移，全新安装已包含在 `platform-data/src/main/resources/db/install.sql`。

| 阶段 | 权限 SQL | 接口（POST） |
|---|---|---|
| 1 准入控制 | `V2026_12_16_5__cluster_admission_webhooks.sql` | `/cluster/admission-webhooks` |
| 2 自定义资源 | `V2026_12_16_6__cluster_custom_resources.sql` | `/cluster/crds`、`/cluster/crds/instances`、`/cluster/crds/yaml` |
| 3 Webhook 运维 | `V2026_12_16_7__admission_webhook_maintenance.sql` | `/cluster/admission-webhooks/preview`、`/cluster/admission-webhooks/change` |
| 4 关联资源 | 复用前三阶段权限 | 复用既有接口 |
| 5 原生准入策略 | `V2026_12_17_1__native_admission_policies.sql` | `/cluster/admission-policies`、`/cluster/admission-policies/preview`、`/cluster/admission-policies/change` |

### 第四阶段 · 组件、准入 Webhook 与 CRD 的关联

本阶段复用前三阶段的接口与权限，新增字段随既有响应返回，无新增 SQL。发布后同步更新 `k8s-server`、`platform-api` 和 `platform-web`，后端重新构建 `platform-common` 和 `k8s-core`。

- 集群组件行的「关联资源」可查看相关 Webhook 和 CRD，需核查的条目优先展示。点击名称可打开对应标签页的详情。Webhooks 和 CRD 两页也能反查组件并查看彼此的关联。
- 当前集群详情内复用清单，手动刷新或组件安装、升级成功后更新已加载的数据。切换集群会清空原数据。仅打开具体 CRD 才读取实例，未读取或读取失败不能按零实例处理。
- 平台托管的 GPU 准入仍从专用流程维护。若 Namespace 属主 UID 与平台配置名称一致，且有命名空间详情权限，可从 Webhook 详情进入该命名空间的配额页。GPU 准入与 NVIDIA GPU Operator 各自维护，不按显卡名称推断归属。

| 依据 | 如何解读 |
|---|---|
| 资源上的 Helm 发布名和发布命名空间 | 两项与一个组件的发布配方唯一匹配时标记为发布匹配。不能证明 Helm 发布仍在运行。 |
| 控制器引用、Operator 管理标记 | 提示手动修改可能被覆盖。Tekton 的 operand 标签可能随旧资源保留下来。 |
| 回调 Service 的 Helm 发布或控制器 | 表示后端关联。不会替代资源自己的归属信息。 |
| API 组、规则中的资源与作用域 | 表示该组件可能涉及这些资源。忽略没有具体指向的全局通配规则。规则版本为 Exact 时还需要匹配服务版本。 |
| Webhook 和 CRD 转换使用同一 Service 与端口 | 提示共用后端。脱敏后相同的 URL 不作为关联依据。 |

复验时可选择 Tekton 等组件，核对发布匹配与 API 组线索分开展示。经关联入口依次打开 Webhook、CRD 和实例，再返回组件。模拟一类清单不可读时，另一类结果仍应可见并提示结果不完整。组件未探测到或 Service 缺失只能作为核查线索。变更前要核实 Fail 策略、转换依赖和所有命名空间中的实例。本阶段不自动清理或卸载组件。

### Webhook 运维

在「集群详情 → 准入控制」打开一条 Webhook 的详情。维护单元是这条 Webhook，配置可以包含多个条目。平台托管的 GPU 准入在这里保持只读。

1. 先核对配置名、回调目标、操作和资源。详情按规则的 scope 和 namespaceSelector 估算候选命名空间，不能据此断定具体请求一定会触发。对象标签、附加条件、资源本身的作用域和请求内容都可能影响结果。命名空间列表读取受阻时显示未知。
2. 查看 YAML 时只展示选中条目，过滤路径、URL 参数、CA、注解和条件表达式。该视图不能作为恢复清单。
3. 选择操作并输入完整 Webhook 名称。提交时检查 UID、资源版本和条目名，资源在确认期间发生变化时应刷新后重新核对。组件更新证书也可能改变资源版本。
4. 在操作审计按 `cluster:webhook:change` 查询。成功记录包含变更类型、原状态和新状态摘要或移除方式。审计目标最长 253 字符。出现网络异常时先刷新实况再决定是否重试。

| 操作 | 行为与风险 |
|---|---|
| 修改策略 | 限 Fail、Ignore 和 1 至 30 秒。Ignore 仅影响调用出错时的处理。Webhook 明确拒绝的请求仍然会被拒绝。 |
| 临时停用 | 在原有 matchConditions 后追加 `platform.coding.com/paused`，表达式为 `false`。原条件保持不动。不支持此字段、已有同名条件或条目已有 64 个条件时不能执行。 |
| 恢复 | 只删除平台停用条件。没有定时恢复，处理故障后需手动恢复。先确认回调端可用，尤其要检查 Fail 策略。 |
| 清理残留 | 仅对 Service 缺失的条目开放。提交时重新查询 Service，查不到权限、Service 已恢复或 URL 类回调均不能清理。多条配置移除选中条目，最后一条会删除整份配置。Service 查询与配置写入不是跨对象事务，仍需人工确认组件确已卸载。 |

操作可能被 Helm 或 Operator 覆盖。验收时使用独立的临时测试配置，核对同配置的其他条目保持不变，再复核权限、并发冲突及审计记录。匹配条件和失败策略的详细语义见 [Kubernetes 官方说明](https://kubernetes.io/docs/reference/access-authn-authz/extensible-admission-controllers/#matching-requests-matchconditions)。

### 准入控制

1. 按配置中的每条 Webhook 查看校验、变更、规则、选择器和失败策略。按资源和 API 组核对影响范围。附加匹配条件仅显示名称。
2. 先检查目标 Service、TCP 端口及同名端口的 EndpointSlice。有就绪端点仍需确认实际回调及 TLS。URL 类回调只展示协议、主机和端口，不访问目标。两页均不主动发测试请求。
3. 例如 `validation.pipelinesascode.tekton.dev` 引用的服务缺失时，先看规则是否只覆盖 `pipelinesascode.tekton.dev` 的 Repository 资源。若只匹配该组，普通 Pod 和 PipelineRun 不受该条规则影响。核实旧安装记录后再决定如何处理。
4. GPU 配额准入仍由原有流程注册和维护。管理集群共享应用开放的 HTTPS 入口，Istio 终止 TLS，Calico 维护来源策略。端口变化由准入定时任务处理。详见 [GPU 准入网络配置](calico-gpu-admission.md)。

### 准入失败诊断

- 工作负载提交、镜像更新、扩缩容和回滚失败时，在原操作处查看「准入诊断」。异步创建 Pod 失败时，检查工作负载状态和对象事件。应用发布可从预检、执行记录、日志和集群事件进入。
- 诊断只解析已有错误。可识别 Webhook 拒绝、回调失败、原生策略及绑定、配额、LimitRange 和 Pod 安全准入。单独出现 FailedCreate、网络超时、调度失败或镜像拉取失败时不推断准入原因。事件过期或错误被截断时，可能没有可用诊断。
- 租户可查看原因和处理建议。有权限的平台用户展开 Webhook 诊断后，按集群、名称及报错中可识别的回调 Service 查询当前配置。同名候选会分别列出。组件归属和后端状态反映查询时的情况，历史报错请结合发生时间核对。诊断不会重新提交请求或改变策略。
- 联调建议在隔离命名空间验证配额超限和 CEL 拒绝，检查策略、绑定和命名空间跳转。用模拟回调错误验证 Service 缺失、证书校验失败和超时，无需停用现有组件。

### 自定义资源（CRD）

1. 按名称、Kind、API 组、组件或作用域查找定义。服务版本是当前可访问的版本，存储版本记录可能保留多个历史版本。定义已建立不代表控制器或转换服务可用。
2. 优先按 Helm 发布命名空间和发布名匹配集群组件。匹配组件显示未安装时，提示核实是否残留。未标注来源或缺少 ownerReferences 不能证明资源已废弃。组件状态来自集群组件探测结果，必要时先重新探测。
3. 点名称按需查看实例，默认跨命名空间，每次最多读取 50 项。命名空间级定义可按命名空间全名过滤，集群级定义不可指定命名空间。读取失败或翻页令牌过期时重新加载，不把错误当成零实例。
4. 定义及实例 YAML 只读，过滤注解、托管字段和常见敏感值。任意自定义字段无法保证全部脱敏。脱敏后的 YAML 仅用于排障，不能用于备份恢复。
5. 验收时检查无权限用户无法查询，未点开 CRD 时不扫描实例，命名空间筛选及翻页无串页。确认转换服务缺失时仍可查看定义，实例访问报错时单独提示。

### 中间件 Operator 关联

在平台视图中，具有集群管理和中间件查看权限的平台管理员可从「中间件 → Operator → 关联资源」查看当前集群的 CRD 和准入 Webhook。仅 Chart 安装的中间件没有此入口。点击资源名称进入集群详情，按集群重新读取资源并核对标识。反向从 CRD 或 Webhook 的「关联资源」点击 Operator 名称，跳回对应集群的 Operator 关联清单。切换顶栏上下文或返回商店后，结束临时定位。

- 资源的 Helm 发布名和发布命名空间同时匹配，且在 Operator 目录中唯一，才显示发布匹配。必需 CRD 名称、同组资源、回调 Service 的发布和规则涉及的 API 组用于说明关联。目录仅列出安装必需的 CRD，未标注来源的其他扩展可能无法识别。
- 平台发布明确不存在时，仍声明该发布的资源提示核查卸载残留。无归属标注的必需 CRD 也可能来自外部安装。只有回调后端命中时，提示核查后端。仅规则或 API 组相同不会触发残留提示。
- 发布查询失败显示状态未知。发布存在但必需 CRD 缺失时，清单提示缺失名称。状态复用商店现有的 30 秒缓存，安装或卸载后可稍后刷新。平台不自动清理、接管或重装资源。

本次复用现有权限和接口，无新增 SQL。发布时重新构建含 platform-common 的 k8s-server 和 platform-api，并更新 platform-web。验收时覆盖已安装、外部安装、卸载残留、查询失败，以及顶栏和目标集群不同的往返跳转。

### 第五阶段 · 原生准入策略

进入「集群详情 → 原生准入策略」。页面按需查询集群提供的 `admissionregistration.k8s.io/v1`。缺少策略或绑定 API 时提示不支持，权限不足或连接失败时显示读取失败。平台不安装控制器、不改 API Server 配置，也不会自动创建绑定。原有 GPU 配额 Webhook 保持独立。

- **策略**（ValidatingAdmissionPolicy）定义匹配规则、CEL 表达式和失败提示。点击名称查看完整 spec 和 API Server 返回的类型检查警告。类型检查可能滞后，未报告警告也需要验证实际请求。
- **绑定**（ValidatingAdmissionPolicyBinding）将一条策略应用到指定范围。一条策略可以有多个绑定。绑定引用的策略缺失时，创建同名策略可能使旧绑定重新执行。创建前核对预检结果中的绑定列表。
- **执行失败**与**校验不通过**分别配置。表达式执行出错时，Ignore 忽略该错误，Fail 按绑定指定的动作处理。表达式返回 false 时，Warn 提醒调用方，Audit 写入审计事件的注解，Deny 拒绝请求。Warn 和 Deny 不能同时启用。审计事件的保存取决于集群审计配置。详见 [Kubernetes 原生准入策略](https://kubernetes.io/docs/reference/access-authn-authz/validating-admission-policy/)。
- **权限**。查看沿用 `platform:cluster:manage`。预检和写入要求平台管理员角色及 `platform:cluster:policy:manage`。平台访问集群的身份需要对应资源的 list、get 和所执行操作的 create、update 或 delete 权限。dry-run 也需要对应写权限。平台变更审计使用 `cluster:policy:change`，目标包含操作、类型和名称。
- **只读边界**。识别到 Helm 发行标注、管理方标签、属主引用或正在删除的资源时，禁止修改和删除该对象。未标注来源的资源也可能由组件维护，操作前核对安装清单。修改绑定也会改变策略的实际适用范围。

#### 使用隔离的测试命名空间验证

1. 新建策略，例如 `require-app-label.example.com`。API 组留空，版本 `v1`，资源 `pods`，仅选创建。CEL 填写 `has(object.metadata.labels) && 'app' in object.metadata.labels`，失败提示填写「请填写 app 标签」。确认当前没有同名策略或引用该名称的遗留绑定。
2. 点击「预检变更」，核对 API Server 返回的 YAML 和关联绑定，再输入完整名称确认。仅创建没有绑定的策略不会拦截请求。刷新查看类型检查结果。
3. 点击策略行的「绑定」，输入新名称和一个已有的测试命名空间，先保留 Warn 和 Audit。简易表单同时限制命名空间名称和 Namespaced 作用域。多条规则、参数引用、排除条件及集群级资源使用完整 spec JSON。维护已有资源时保留原 spec 中仍需使用的字段。
4. 在该命名空间分别使用带和不带 app 标签的测试 Pod 做服务端 dry-run，再在另一个隔离命名空间对照。确认仅目标请求触发本规则的告警。需要验证拒绝时，在绑定「维护」中将 `validationActions` 改为 `["Deny", "Audit"]`，预检并确认，重复测试。其他策略也可能影响结果，核对响应中的策略名称和消息。
5. 回退时先把绑定改回 Warn 或通过「维护 → 预检删除」删除测试绑定，再删除没有关联绑定的测试策略。删除引用缺失策略的绑定前，也要核对其来源。

平台预检使用 [Kubernetes 服务端 dry-run](https://kubernetes.io/docs/reference/using-api/api-concepts/#dry-run)，只验证配置操作本身。确认时再次预检并比对提交内容、目标身份和关联资源版本。更新和删除带资源版本约束。跨资源读写没有原子事务，遇到并发修改应刷新核对。若集群内既有准入 Webhook 故障导致预检失败，先在「准入控制」中检查后端。

CRD 与 CR 实例保持只读。后续如开放 CRD 删除，需单独核实所有命名空间中的实例和组件依赖，不能用当前页或筛选后的结果判定可删除。
