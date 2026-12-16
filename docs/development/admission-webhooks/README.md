# Kubernetes 准入 Webhook 实战

如果用户提交一个 Pod，没写环境标签时希望自动补成 `test`，写了 `prod` 时希望直接拒绝，该在哪里处理？

本教程用这一个需求演示两类 Webhook，然后沿着仓库里的 GPU 配额代码追踪一次真实的准入请求。**练习不需要 GPU，也不需要启用平台的 GPU 准入。**

| 想学什么 | 从哪里开始 |
|---|---|
| 什么时候用 Mutating 和 Validating | 第 1 节，看一次 Pod 创建经过哪些环节 |
| 看懂请求、返回值和 JSON Patch | 第 2 节，离线运行 [webhook.py](webhook.py)，只需 Python 3.10+ |
| 注册、验证、清理两类 Webhook | 第 3 节，在带 cert-manager 的测试集群做实验 |
| 同集群、跨集群怎么选地址，为什么还需要证书 | 第 4 节，对比 Service 回调、集中式 URL 和集群自治 |
| 读项目源码、理解 GPU 配额预占和报错 | 第 5、6 节，从“启用 GPU 准入”追到数据库 |

## 1. 先分清两类工作

请求通过身份认证和授权后，API Server 执行准入检查。以下流程省略了其他内置准入插件和资源校验。

```mermaid
flowchart TD
    A["kubectl、平台或控制器请求创建 Pod"] --> B["API Server 认证、授权"]
    B --> C["变更阶段 · Mutating"]
    C -->|允许，可带补丁| D["验证阶段 · Validating"]
    C -->|拒绝| E["返回错误"]
    D -->|有任一项拒绝| E
    D -->|全部通过| F{"是否为服务端 dry-run"}
    F -->|是| G["返回处理后的对象，跳过持久化"]
    F -->|否| H["持久化 Pod，之后由调度器选节点"]
```

| 问题 | MutatingWebhookConfiguration | ValidatingWebhookConfiguration |
|---|---|---|
| 它能做什么 | 放行、拒绝、返回修改补丁 | 放行、拒绝并说明原因 |
| 常见用途 | 补充缺失的默认值、注入 Sidecar、添加调度门 | 限制镜像来源、校验 GPU 授权、检查字段组合 |
| 多个回调一起用 | 串行，可能再次调用，要保证幂等 | 匹配的验证回调并行执行，任何一个拒绝都能阻止请求 |
| 本实验 | 缺少环境标签时补 `test`，保留用户输入 | 只接受 `test` 和 `dev` |

**为什么要分两步？** 另一个变更回调可能在你之后修改对象。必须始终成立的规则，应在验证阶段检查最终结果。不能依赖多个变更回调的固定执行顺序，也不能假设验证回调知道某个标签是谁添加的。

只有简单的字段约束时，可以先看 [ValidatingAdmissionPolicy](https://kubernetes.io/docs/reference/access-authn-authz/validating-admission-policy/)，用 CEL 表达式在 API Server 内完成验证。需要查询外部数据库或执行项目的配额事务时，再考虑自定义 Webhook。

参考 [Kubernetes 准入控制器](https://kubernetes.io/docs/reference/access-authn-authz/admission-controllers/) 和 [Webhook 设计实践](https://kubernetes.io/docs/concepts/cluster-administration/admission-webhooks-good-practices/)。

## 2. 离线练习，亲眼看一次补丁

从仓库根目录执行。Windows 也可以用 `py -3` 替代 `python`。

```bash
cd docs/development/admission-webhooks
python webhook.py
```

默认模式只运行四个内存示例，不监听端口，不读 kubeconfig。先猜结果，再看每组输出的 `decoded patch` 和 `validate`。

| 初始标签 | 第一次变更 | 再变更一次 | 最终验证 |
|---|---|---|---|
| 完全没有 labels | 创建 labels 并填入 test | 无补丁 | 允许 |
| 只有 app=demo | 保留 app，追加 test | 无补丁 | 允许 |
| 环境为 dev | 无补丁 | 无补丁 | 允许 |
| 环境为 prod | 无补丁 | 无补丁 | 拒绝 |

### 2.1 API Server 发来的请求

服务端收到 HTTPS POST，正文为 `AdmissionReview`。下面省略了与示例无关的字段。

```json
{
  "apiVersion": "admission.k8s.io/v1",
  "kind": "AdmissionReview",
  "request": {
    "uid": "demo-01",
    "operation": "CREATE",
    "namespace": "admission-lab",
    "kind": {"group": "", "version": "v1", "kind": "Pod"},
    "resource": {"group": "", "version": "v1", "resource": "pods"},
    "dryRun": true,
    "object": {
      "metadata": {"name": "demo", "labels": {"app": "demo"}},
      "spec": {"containers": [{"name": "app", "image": "registry.k8s.io/pause:3.10"}]}
    }
  }
}
```

- `request.uid` 用来关联这次回调与响应。Pod 的长期身份看 `metadata.uid`，同名 Pod 重建后 UID 会变化。
- `object` 是本次提交的对象。UPDATE 时结合 `oldObject` 检查变更，DELETE 时主要看旧对象。实验只注册 Pod CREATE。
- `userInfo` 是发起该 Kubernetes 请求的身份。Deployment 创建的 Pod 往往由控制器提交，不能拿它推断最初点击发布按钮的人。
- `dryRun` 为 true 时，可以校验，但不能产生真实扣额、发消息等持久副作用。

### 2.2 Mutating 如何补标签

在 [webhook.py](webhook.py) 的 `review()` 中看 `/mutate` 分支。已有其他标签时，解码后的补丁如下。

```json
[
  {"op":"add","path":"/metadata/labels/lab.example.com~1environment","value":"test"}
]
```

这里有三个容易踩的坑。

1. 标签名是 `lab.example.com/environment`。JSON Pointer 中的斜杠编码为 `~1`，波浪号编码为 `~0`。
2. 如果父路径 `/metadata/labels` 不存在，先添加整个 labels 对象。已有其他标签时只增补目标键，避免覆盖用户数据。
3. 先判断目标键是否存在。重复调用仍然得到相同对象，这叫幂等。遇到用户明确写入的 `prod`，保留原值交给验证阶段处理。

回调把补丁数组序列化为 UTF-8 JSON，再 Base64 编码到 `response.patch`，并设置 `response.patchType = "JSONPatch"`。没有改动时省略这两个字段。API Server 负责应用补丁，服务端无需再调用 Kubernetes API 修改正在创建的 Pod。

### 2.3 Validating 如何拒绝

输入环境为 `prod` 时，`/validate` 返回 HTTP 200 和下面的响应体。这里用 `demo-02` 代表这次验证请求自己的 UID。

```json
{
  "apiVersion": "admission.k8s.io/v1",
  "kind": "AdmissionReview",
  "response": {
    "uid": "demo-02",
    "allowed": false,
    "status": {"code": 403, "message": "lab.example.com/environment must be test or dev"}
  }
}
```

**HTTP 200 表示成功交换了准入决定，业务结果看 `allowed`。** 放行时返回相同版本的 AdmissionReview，响应里带原请求 UID 和 `allowed: true` 即可。回调自身认证失败返回 HTTP 403、TLS 握手失败或超时则属于调用失败，由 `failurePolicy` 决定下一步。详见 [AdmissionReview 协议](https://kubernetes.io/docs/reference/access-authn-authz/extensible-admission-controllers/#webhook-request-and-response)。

## 3. 集群练习，部署一个服务和两个回调

以下命令在本目录的 Bash 中执行，Windows 可用 WSL。只在独立测试集群练习。需要能创建命名空间、部署工作负载和注册集群级 Webhook，且已安装 cert-manager 及 cainjector。API Server 要能访问目标 Service 的后端。没有这些条件时，完成离线练习和第 5 节源码阅读即可。

**实验的写入范围**包括两个专用命名空间和两项集群级 Webhook 配置。匹配范围仅为 `admission-lab` 中新建的 Pod。示例服务只处理标签、无数据写入、未认证调用方，适用于短期教学。不要把它接到生产配额接口。

### 3.1 确认目标并启动 HTTPS 服务

```bash
kubectl config current-context
kubectl get namespace admission-lab admission-lab-system --ignore-not-found
kubectl get mutatingwebhookconfiguration admission-lab-mutate --ignore-not-found
kubectl get validatingwebhookconfiguration admission-lab-validate --ignore-not-found
kubectl get crd certificates.cert-manager.io issuers.cert-manager.io
```

先确认上下文正确、中间三条查询无同名资源、最后一条能看到两个 CRD。若存在同名对象，停止实验，避免接管其他人的资源。后续每一步成功后再继续。

```bash
kubectl create namespace admission-lab-system
kubectl create namespace admission-lab
kubectl -n admission-lab-system create configmap admission-lab-script --from-file=webhook.py
kubectl apply -f server.yaml
kubectl -n admission-lab-system wait --for=condition=Ready certificate/lab-serving --timeout=120s
kubectl -n admission-lab-system rollout status deployment/admission-lab --timeout=120s
kubectl -n admission-lab-system get endpointslices -l kubernetes.io/service-name=admission-lab
```

打开 [server.yaml](server.yaml)，沿着以下顺序看资源。

1. 命名空间内的临时自签 Issuer 引导生成实验根证书。CA Issuer 再给服务签发证书，DNS SAN 包含 `admission-lab.admission-lab-system.svc`。
2. Deployment 用 `python:3.12-alpine` 运行同一个 `webhook.py --serve`，挂载脚本与服务端证书，不挂载 ServiceAccount Token。离线环境可先换成 Harbor 中可拉取的对应镜像。
3. Service 将 443 转到容器 8443。确认 EndpointSlice 中有就绪的后端地址。服务自身位于 `admission-lab-system`，不受练习的规则约束。

参考 [cert-manager 引导 CA](https://cert-manager.io/docs/configuration/selfsigned/) 和 [CA 注入机制](https://cert-manager.io/docs/concepts/ca-injector/)。本例进程只在启动时加载证书，修改脚本或更换服务证书后需要重启实验 Deployment。长期运行的服务应支持证书重载，并单独规划根证书轮换。

### 3.2 阅读并注册两份配置

打开 [webhooks.yaml](webhooks.yaml)，逐项对照。两个配置指向同一个 Service 的不同路径。

| 字段 | 本实验的取值和含义 |
|---|---|
| `rules` | 核心 API 组 `""`、版本 `v1`、`CREATE`、`pods`。不会直接拦截 Deployment、UPDATE 或 `pods/binding` |
| `namespaceSelector` | 匹配命名空间内置名称标签，仅实验空间生效。配置资源自身是集群级对象 |
| `clientConfig.service` | API Server 调用哪个命名空间的哪个 Service、端口和路径 |
| `admissionReviewVersions` | 双方约定使用 v1 版回调协议 |
| `cert-manager.io/inject-ca-from` | cainjector 从服务证书关联的 CA 填充 `caBundle` |
| `sideEffects: None` | 两条练习路径均无外部写操作。真实预占服务须按实际行为声明 |
| `timeoutSeconds: 3` | 单次回调最多等待 3 秒。短超时有助于控制 API 请求延迟 |
| `failurePolicy: Fail` | 回调不可用时拒绝匹配请求，便于观察故障。改为 Ignore 也不会绕过明确的业务拒绝 |
| `reinvocationPolicy: IfNeeded` | 仅变更回调使用。其他插件改了对象后可能重入，不保证恰好两次 |

```bash
kubectl apply -f webhooks.yaml
kubectl wait --for=jsonpath='{.webhooks[0].clientConfig.caBundle}' mutatingwebhookconfiguration/admission-lab-mutate --timeout=90s
kubectl wait --for=jsonpath='{.webhooks[0].clientConfig.caBundle}' validatingwebhookconfiguration/admission-lab-validate --timeout=90s
```

等待 CA 写入后再验证。Webhook 配置可能还需要几秒钟才能传播到所有 API Server。CA 字段非空只能说明已注入数据，下一步才验证实际回调。

### 3.3 发出三次请求

以下命令使用 [服务端 dry-run](https://kubernetes.io/docs/reference/using-api/api-concepts/#dry-run)。仅模拟创建 Pod，不会拉取这个 Pod 的镜像或占用 GPU。前面部署的 Webhook 服务本身是真实运行的。

```bash
try_pod() {
  kubectl -n admission-lab create --dry-run=server -o yaml -f - <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: lab-client
  labels:
    app: demo
    $1
spec:
  securityContext:
    runAsNonRoot: true
    seccompProfile:
      type: RuntimeDefault
  containers:
    - name: app
      image: registry.k8s.io/pause:3.10
      securityContext:
        allowPrivilegeEscalation: false
        capabilities:
          drop: ["ALL"]
EOF
}
try_pod ''
try_pod 'lab.example.com/environment: dev'
try_pod 'lab.example.com/environment: prod'
```

| 请求 | 检查输出 | 证明了什么 |
|---|---|---|
| 第一次 | 输出同时有 `app: demo` 和 `lab.example.com/environment: test` | 补丁生效，验证阶段看到了补齐后的对象 |
| 第二次 | 输出仍为 `dev` | 没有覆盖用户的合法值 |
| 第三次 | 命令预期失败，错误包含 `validate.lab.example.com` 和 `must be test or dev` | 验证回调明确拒绝。只有超时或 TLS 报错不能算通过 |

```bash
kubectl -n admission-lab-system logs deployment/admission-lab --tail=40
kubectl -n admission-lab get pod lab-client --ignore-not-found
```

日志中查找 `POST /mutate` 和 `POST /validate`，包括第三次的 HTTP 200。最后一条查询应无输出。改用 `--dry-run=client` 就不会触发服务端准入。

**思考题** 如果只留验证回调，第一次会怎样？规则要求环境值属于 test 或 dev，缺少标签会被拒绝。只留变更回调时，第三次的 prod 会保留且无法由本实验阻止。

### 3.4 实验结束或中途失败时清理

仅清理本次创建的资源。确认仍在原测试集群，两个命名空间内没有他人资源。先移除回调配置，确认成功后再删除服务及证书。即使练习失败，也按照这个顺序清理。

```bash
kubectl config current-context
kubectl delete -f webhooks.yaml --ignore-not-found
kubectl delete namespace admission-lab admission-lab-system --ignore-not-found
```

## 4. 另一组选择，回调服务应部署在哪里

**Mutating / Validating 决定回调能做什么，Service / URL 决定 API Server 怎么找到它。** 一个 Operator 可以同时承载两种 Webhook，也可以另起控制器持续处理已经保存的对象。单纯把回调地址换成 Service 不会自动实现集群自治。

| 场景 | 请求路径 | 适合条件 | 需要承担的依赖 |
|---|---|---|---|
| 管理集群，当前 GPU 实现 | 本地 API Server → HTTPS 入口 Service → k8s-server → 中心账本 | `service-cluster-id` 指定本集群，Service 指向 TLS 入口 | 依赖本地网络、平台和数据库 |
| GPU 自动管理入口 | API Server → 管理集群 Calico 和 Istio → k8s-server | 全部集群共用应用已发布的 HTTPS 端口，按随机路径区分集群 | 要求入口收到可信控制面地址，且所有节点已覆盖自动主机端点 |
| 外部集群，显式指定入口 | 外部 API Server → HTTPS 入口 → k8s-server → 中心账本 | 各控制面能访问统一的 `base-url`，且可区分各集群的来源 IP | 还依赖跨集群回调链路 |
| 每集群一个转发组件，讨论方案 | 本地 Service → 平台配额服务 | 需要本地入口，但愿意保留中心账本 | 业务集群仍需实时访问平台 |
| 每集群自治，讨论方案 | 本地 Service → 本地控制器及配额资源 | 跨集群链路不稳定，要求在平台离线时继续执行已有配额 | 需额外设计配额一致性、故障恢复、控制器升级和状态同步 |

### 怎样选 clientConfig

同一个 Webhook 的 `clientConfig` 只能选 `service` 或 `url` 其中之一。下列是对照用的字段片段，完整的实验配置见 [webhooks.yaml](webhooks.yaml)。

```yaml
# 回调服务位于发起请求的 API Server 所属集群
clientConfig:
  service:
    namespace: admission-lab-system
    name: admission-lab
    port: 443
    path: /validate
  # caBundle 由 cainjector 注入
```

```yaml
# 集中式示意，实际项目按平台登记的集群 ID 生成路径
clientConfig:
  url: https://gpu-admission.example.org/admission/gpu/cluster-a
  # 使用私有 CA 时还要填写 caBundle
```

业务集群 B 中的 `service.name` 查找 B 自己的 Service，无法直接引用管理集群 A 的 Service。使用 URL 时，应从每台 API Server 所在网络检查域名解析、路由和证书，开发机浏览器能打开平台页面无法证明回调可达。

### 项目怎样保护 GPU 配额回调

使用默认的[自动管理入口](../calico-gpu-admission.md)时，平台会识别 k8s-server 已发布的网关 HTTPS 端口、合并各集群白名单并创建精确 POST 路由。入口按路径区分集群，后端同时检查网关就绪端点、随机回调路径及独立的网关标记。原服务的 HTTPS 端口变化后，GPU 配额维护任务会更新共享策略、路由及托管 Webhook，并重新核验回调。回调标识不应出现在截图和日志中。

#### 显式指定入口时的配置

部署方维护 HTTPS 入口，限制访问来源，只将 `POST /admission/gpu/{clusterId}` 转发到 `k8s-server` 的 HTTP 端口（默认 8080）。普通业务网关应禁止对外开放该路径。API Server 校验入口的服务端证书。以下属性位于 `platform.gpu.admission` 下。

| 检查项 | 配置与行为 |
|---|---|
| 入口证书 | [Kubernetes 对 Service 回调的要求](https://kubernetes.io/docs/reference/access-authn-authz/extensible-admission-controllers/)是 SAN 包含 `<service>.<namespace>.svc`。使用 URL 时证书还须覆盖对应的域名或 IP。私有 CA 可通过 `ca-bundle` 或 `ca-file` 提供，平台注册时写入 `caBundle` |
| 管理集群的请求来源 | 优先按集群 ID 配置 `source-ips`。未显式指定时，读取 `default` 命名空间下 `kubernetes` Service 的 [EndpointSlice](https://kubernetes.io/docs/concepts/services-networking/endpoint-slices/)，使用就绪的控制面地址。仅在入口保留这些源地址时适用 |
| 外部集群的请求来源 | 在 `source-ips.<集群ID>` 登记后端实际看到的该集群独占出口 IP，多地址用英文逗号分隔，覆盖所有 API Server。平台按请求对应的集群核对实际 TCP 对端，不采信转发头 |

**来源 IP 校验依赖可信网络隔离，无法像客户端证书一样提供密码学身份证明。** 入口若改写源地址，须为每个集群提供独占且受限的出口。共享 NAT、共享代理或能让普通工作负载使用同一出口的网络都不适用。不要把共享出口加入允许列表。路径中的集群 ID 和请求里的 `userInfo` 也不能证明请求来源。

## 5. 沿源码走一遍平台的 GPU 准入

以下描述对应本分支。**当前 GPU 使用集中式 Validating Webhook 和数据库预占。** 工作负载页面在提交前生成规格标签和硬调度约束。实验中演示的 Mutating 回调、自研 GPU Quota Operator、集群本地配额 CRD 和调度门都没有接入当前 GPU 流程。

### 5.1 点击“启用 GPU 准入”时发生什么

| 顺序 | 去哪里读 | 重点 |
|---|---|---|
| 1 | [NamespaceGpuQuota.vue](../../../platform-web/src/components/namespace/NamespaceGpuQuota.vue) 的 `change` | 启用和设置额度是两个动作。启用不会自动赠送一张卡 |
| 2 | [GpuQuotaManagement.java](../../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuQuotaManagement.java) 的 `enableAdmission` | 核对命名空间身份和变更版本，调用注册逻辑 |
| 3 | [GpuQuotaWebhookRegistration.java](../../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuQuotaWebhookRegistration.java) 的 `desired`、`install` | 为每个受管 NS 构建 `platform-gpu-quota.<namespaceUid>`，写入并回读比对 |
| 4 | 同文件的 `probe`、`confirmsProbe` | 首次启用先只匹配探针，核验后才切换到正式规则并复验。探针用随机名称模拟申请 1 张卡，要求目标回调拒绝并原样返回随机挑战 |
| 5 | [GpuQuotaWebhookController.java](../../../k8s-server/src/main/java/com/coding/k8sserver/controllers/cluster/GpuQuotaWebhookController.java) 的 `validate` | 通过 [GpuQuotaWebhookSources](../../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuQuotaWebhookSources.java) 核对实际对端 IP，再处理探针或普通请求，回写请求 UID |

**为什么探针收到 403 反而算成功？** 控制器专门识别 dry-run 的探针请求。注册端核对拒绝码、目标 Webhook 名和这次随机生成的挑战。RBAC 拒绝、证书错误或其他准入控制器拒绝均不能代替这个结果。探针不启动容器、不预占卡，也不能证明 CUDA 能跑通。CUDA 验收另有实际计算测试。

### 5.2 有人要在一个副本里申请 1 张 RTX 5090 D

1. [workloadGpu.ts](../../../platform-web/src/utils/workloadGpu.ts) 的 `applyGpuPlacement` 把所选规格和节点硬约束写入模板。通用资源键 `nvidia.com/gpu: 1` 只表达张数，还需 `platform.io/gpu-spec` 及能限定该规格的选择条件。规格 ID 取平台返回值，不能用显示名称猜。
2. 项目配置对目标命名空间生效，使用 CEL `matchConditions` 缩小回调范围。它还关注初始化容器、其他扩展资源、设备声明、旧对象和非默认调度器的绑定请求。普通只申请 CPU、内存的 Pod 创建通常在 API Server 本地跳过回调。
3. [GpuQuotaAdmissionService.java](../../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuQuotaAdmissionService.java) 区分创建、更新和绑定。[GpuQuotaRules.java](../../../k8s-core/src/main/java/com/coding/k8score/operations/core/GpuQuotaRules.java) 校验数量、资源键、规格、选择器和强制亲和性，拦截用 `nodeName` 直接绑定的 GPU Pod。
4. [GpuQuotaLedger.java](../../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuQuotaLedger.java) 的 `reserve` 按集群、命名空间加锁，核对 NS UID，合并已观测用量和预占。只剩 1 张时，两个并发申请不能都通过。相同请求重试也不能重复扣额。
5. 正常请求通过时先提交预占。dry-run 只校验，不写预占，所以项目声明 `NoneOnDryRun`。即使本回调允许，其他验证器仍可能拒绝，API Server 也可能写入失败。后台需要对账，不能凭一次 LIST 没看到 Pod 就立即释放。详见 [GPU 账本运维说明](../../superpowers/plans/gpu-quota-ledger-operations.md)。

**放行、调度、运行是三个结果。** 额度足够时，仍可能没有空闲设备，或因污点、亲和性而无法调度。Deployment 自身创建成功也不保证实际 Pod 创建成功。若副本为零或一直起不来，先查 ReplicaSet 的 `FailedCreate` 事件。若 Pod 已存在且 Pending，再查 Pod 的 `FailedScheduling` 事件。

### 5.3 在已有集群只读观察

下面使用 Bash。把 `NS` 换成实际业务命名空间。先确认上下文和读取权限，这些命令不会注册、更新或删除任何配置。

```bash
kubectl config current-context
NS=your-namespace
kubectl get validatingwebhookconfigurations -l app.kubernetes.io/managed-by=platform-gpu-quota
NS_UID=$(kubectl get namespace "$NS" -o jsonpath='{.metadata.uid}')
kubectl get validatingwebhookconfiguration "platform-gpu-quota.$NS_UID" -o custom-columns='NAME:.metadata.name,FAILURE:.webhooks[0].failurePolicy'
kubectl -n "$NS" get events --field-selector reason=FailedCreate
kubectl -n "$NS" get events --field-selector reason=FailedScheduling
```

阅读输出时依次核对目标 Namespace、`clientConfig`、`rules`、`matchConditions`、`failurePolicy` 和超时。当前项目使用 `Fail` 和 10 秒超时。没有对应配置时先核对集群、NS UID 和注册步骤。

## 6. 遇到报错，先判断请求走到了哪一步

| 现象 | 优先判断 | 下一步 |
|---|---|---|
| 没有可用的 GPU 准入来源 | 无法确定允许回调的控制面来源 | 核对管理集群 ID、就绪 EndpointSlice 或外部集群的独占出口配置 |
| `no endpoints available for service` | Service 找不到就绪实例 | 看服务命名空间、selector、就绪探针和 EndpointSlice |
| `x509: certificate signed by unknown authority` | 证书链未获信任 | 检查 Webhook 的 caBundle 或系统受信根是否能验证实际服务端证书链 |
| `certificate is valid for ...` | 服务名与证书 SAN 不匹配 | Service 模式核对 `<service>.<namespace>.svc`，URL 模式核对主机名 |
| `context deadline exceeded` | 网络受阻或处理超时 | 查控制面到回调端口、网络策略、服务日志和数据库耗时 |
| `failed calling webhook` 且 HTTP 403 | 服务拒绝了回调本身 | 核对实际 TCP 对端、集群 ID 和允许的源地址，检查是否经过共享代理或 SNAT |
| `denied the request` 并带规格或额度提示 | 回调给出了有效业务拒绝 | 查模板、授权规格、使用量和预占。把 Fail 改为 Ignore 也不会放行 |
| 预期回调却直接通过 | 规则未命中或故障被忽略 | 检查上下文、命名空间、操作、子资源、CEL 条件、failurePolicy，确认使用 server dry-run |

### 检查 GPU 回调链路

1. 对照 [项目部署说明](../../../k8s-server/README.md#gpu-分规格准入部署)，确认 `clientConfig` 指向实际终止 TLS 的入口，核对其到 k8s-server 的 HTTP 回调路径和端口。
2. 管理集群自动发现来源时，可用下列只读命令查看候选地址，核对就绪条件、实际对端和网络隔离。限制非受信用户修改 `default` 下的 EndpointSlice。外部集群则核对 `platform.gpu.admission.source-ips.<集群ID>`。不要用 `X-Forwarded-For` 补齐被代理改写的地址。

   ```bash
   kubectl -n default get endpointslices -l kubernetes.io/service-name=kubernetes -o yaml
   ```

3. 轮换入口证书后确认入口已加载新证书。若签发 CA 也变化，先让各受管命名空间的 Webhook 信任新旧 CA，再切换证书。逐台控制面验证第 5 节的 dry-run 挑战，通过后再撤下旧 CA。

### 上线前自查

- **边界**　明确要匹配的操作和子资源。不要让 Webhook 故障阻塞它自身、证书组件或系统组件恢复。用户可改的标签不能单独承担强制授权。
- **故障策略**　变更回调失效时，只有最终验证仍能守住约束才考虑 Ignore。强制配额验证采用 Fail 时，要准备高可用副本、故障告警和受控恢复步骤。
- **一致性**　变更要幂等，校验覆盖实际写入路径。涉及预占时要处理并发、重试、dry-run、写入失败、删除和命名空间重建。
- **发布顺序**　先服务和证书，再小范围注册，验证允许、拒绝、非目标请求和故障恢复，最后扩大范围。卸载时先处理仍在执行的策略和注册配置，再移除服务，避免留下指向空地址的回调。
