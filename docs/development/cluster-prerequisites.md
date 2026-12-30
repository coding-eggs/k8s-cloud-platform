# 纳管集群的集群侧前提（标准）

> 适用范围：**任何被平台纳管的 K8s 集群**。实施方：交付/运维（不是平台代码）。
> 起因：平台的**功能能不能跑**不只看代码 —— 集群里那些**不在仓库里**的配置（Tekton 的 feature flag、
> 命名空间的配额、存储的能力）会直接决定 CI、构建缓存等功能是否可用。换集群、重建集群就会重来一遍，
> 而症状往往长得像平台 bug（2026-10-15 的两次真跑就是这么被误判的）。
> 本文是**纳管时的核对清单**：能探测的（Tekton 在不在、有没有可动态供应的 StorageClass）
> 平台已经探测并在页面上给原因（`/pipeline/capability` 那条横幅）；**探测不了的以本文为准**。

---

## 1. 清单

### 1.1 Tekton `coschedule` = `pipelineruns`（构建缓存的**硬前提**）

**为什么**：构建缓存要给同一个 TaskRun 再挂一块长期 PVC（`platform-pipeline-cache`）。
而 `coschedule: workspaces`（Tekton 默认）下，**一个 TaskRun 不允许挂两个 PVC 类 workspace** ——
`pkg/reconciler/taskrun/taskrun.go` 会直接 `MarkResourceFailed`（判据函数 `ValidateOnlyOnePVCIsUsed`，
只在 `AffinityAssistantPerWorkspace` 下检查）。症状是运行一秒内失败、Pod 都没起来。

```bash
kubectl -n tekton-pipelines patch configmap feature-flags --type merge -p '{"data":{"coschedule":"pipelineruns"}}'
```

**⚠️ 值名**：Tekton 1.15.3 的合法值是 `workspaces` / **`pipelineruns`** / `isolate-pipelinerun` / `disabled`。
老文档里的 `pipeline` **已经改名**，填错会被 `config.webhook.pipeline.tekton.dev` 直接拒。

**✅ 2026-10-19 起由平台安装的 Tekton 自动带上**：组件 recipe 的 TektonConfig 已固定
`coschedule: pipelineruns`（`ComponentRecipeCatalog.TEKTON_CONFIG`）。上面的手工 patch 只用于
**旧 recipe 装过的集群**或**平台外安装的 Tekton**；平台新装无需再补。

**代价**：亲和助手从「每个 workspace 一个」变成「每条 PipelineRun 一个」——
一次运行的所有 task 被钉到**同一个节点**。对共享 workspace 的 CI 来说正是想要的；
但同一集群上别的 Tekton 用法会一起受影响，纳管前要与集群属主确认。

### 1.2 配额要求 requests/limits 时，Tekton 要有默认容器资源

**为什么**：命名空间的 ResourceQuota 若含 `requests.cpu`/`limits.cpu`（或 memory），K8s 要求**每个容器**
都写 requests/limits。而 Tekton **自己的 init 容器**（`place-scripts`、`prepare`、
`working-dir-initializer`）平台侧设不了 → Pod 直接被拒：`forbidden: failed quota: ... must specify
limits.cpu for: place-scripts,prepare,step-xxx`。**光给用户的 step 加资源没用。**

```bash
kubectl -n tekton-pipelines patch configmap config-defaults --type merge -p \
  '{"data":{"default-container-resource-requirements":"default:\n  requests:\n    cpu: 100m\n    memory: 128Mi\n  limits:\n    cpu: \"1\"\n    memory: 1Gi\n"}}'
```

**数值别拍大**：命名空间配额按"所有 Pod 的容器求和"算，一个 Pod 有 5 个左右容器，
`limits.cpu` 拍 2 就会让两条并发运行反过来撞 `exceeded quota`。上面这组（5 容器 ≈ 5 CPU 上限）
在 8 CPU 配额的命名空间里能跑两条并发。

**单个节点想要更多，不用改这里**：预设构建节点的「高级 → 内存上限」（**只填数字，单位固定 Mi**，如 `2048`）
会渲染成**一整组**
容器资源 —— `requests {cpu: 100m, memory: 128Mi}` + `limits {cpu: 1, memory: <填的>}`。

- ⚠️ **四个字段必须一起写**：Tekton 的默认资源**只在容器完全没写 resources 时才填**，
  所以一旦写了 `limits.memory`，Tekton 一个字都不补 —— 缺 `requests.cpu`/`limits.cpu`
  就被配额拒（`must specify limits.cpu for: step-xxx`）。那三个兜底值抄的就是上面这组。
- ⚠️ 改这里那份默认**不会**同步到平台侧那三个兜底值（各写各的），别把它们当成同一个真相。
- ⚠️ 典型场景：1Gi 的容器里 Node 的默认堆约 512MB，`vue-tsc` 会 `Reached heap limit`
  （2026-10-16 真撞到）。只加 `NODE_OPTIONS=--max-old-space-size` 没用 —— 会从"撞 Node 的堆上限"
  变成"被 cgroup 杀掉"（exit 137），**必须同时把容器上限提上去**。
- ⚠️ 提之前看配额还剩多少：`kubectl -n <ns> get resourcequota`（按"所有容器求和"算，一个构建 Pod 约 3 个容器）。

### 1.3 存储：可动态供应的 StorageClass；构建缓存另需 **RWX**

- **CI 能跑** 需要至少一个能动态供应的 StorageClass（共享 workspace 是现开的 PVC）——
  这一条**已被平台能力探测覆盖**，不可用时页面上会直说。
- **构建缓存能开** 还需要**共享卷（ReadWriteMany）**：缓存要给多条运行同时挂。
  平台一律按 RWX 建缓存卷；集群只支持 RWO 时那块卷会一直 Pending →
  **平台自动关掉缓存**（退化成每次运行自己的空目录，照样能跑、只是每次重下依赖），不会让运行卡住。

### 1.4 出网：Pod 需要能到"要用的地方"

构建发生在 Pod 里，而不是在节点上 —— **节点能拉镜像不等于 Pod 能下载依赖**（这台集群上就是：
节点经 docker 的 aliyun 镜像拉得到 docker.io，Pod 里却解析到被污染的地址）。2026-10-15 实测：

| 目标 | Pod 里 | 说明 |
|---|---|---|
| Maven Central / npm / PyPI | ✅ 通 | Java / Node / Python 构建的依赖没问题 |
| `proxy.golang.org` | ❌ 不通 | Go 构建必须换 `GOPROXY`（如 `https://goproxy.cn,direct`） |
| `registry-1.docker.io` / `auth.docker.io` | ❌ 不通 | 镜像节点的 base image 拉取、push 到 Docker Hub 都受影响 |
| GitHub 大文件 | ⚠️ 会在 ~10MiB 处卡死 | `git clone` 小仓库能过，大仓库要代理 |

对策：节点 schema 里带**代理**字段（git 克隆 / 构建并推送镜像两个节点的高级区），
或集群级给 Tekton 注入 `default-pod-template` 的 `HTTPS_PROXY`；目标仓库优先用**集群内可达的 Harbor**。
（Harbor 可由平台在「集群组件」里直接安装，并在该组件的「镜像项目」面板按租户自动建 project
与 robot 账号 —— 见 `charts/components/harbor/README.md`。装之前先确认访问域名三边可解析。）

### 1.5 构建镜像**不需要** fuse / privileged（平台侧已在脚本里绕开）

2026-10-16 真跑撞到：镜像节点在 `FROM` 之后立刻挂掉，日志是

```
using mount program /usr/bin/fuse-overlayfs: unknown argument ignored: lazytime
fuse: device not found, try 'modprobe fuse' first
fuse-overlayfs: cannot mount: No such file or directory
Error: mounting new container: … exit status 1
```

原因两条，都在容器本身、与集群配置无关：

- **容器里没有 `/dev/fuse`**。k8s 给每个容器的是最小 `/dev`，只有
  `null / zero / full / tty / random / urandom`（本集群里 `ls /dev` 实测过）。
  而 buildah 镜像默认就是**照无根（rootless）用法做的** —— overlay 存储驱动挂
  `fuse-overlayfs`，于是哪怕进程是 root 也照样去要 `/dev/fuse`。
- **容器没有 `CAP_SYS_ADMIN`**（默认能力集 14 个里没有它），所以换成内核 overlay 驱动
  也一样 `mount(2)` EPERM。

平台的对策是**改脚本里的两个环境变量**，不动集群：

| 变量 | 值 | 换来什么 |
|---|---|---|
| `STORAGE_DRIVER` | `vfs` | vfs 驱动的"挂载"是空操作（返回目录本身），不需要 fuse、也不需要 `mount(2)` |
| `BUILDAH_ISOLATION` | `chroot` | 不起 runc → 不建命名空间 → 不需要 `CAP_SYS_ADMIN`；`CAP_SYS_CHROOT` 在默认能力集里 |

- 代价：vfs **每一层都是整棵树的拷贝**（overlay 是写时复制）。构建会慢一些、临时盘吃得多一些，
  所以**别把构建 Pod 的 1.2 那档资源/配额卡得太死**（节点上有 40G+ 富余就够）。
- 有意**不做**"加 privileged + hostPath 挂 /dev/fuse"那条路：那要同时把 Tekton 的
  `set-security-context` 从 `false` 打开（否则 Tekton 会把 step 的 `securityContext` 整个丢掉）、
  给到 privileged、还得给 Pod 塞 `podTemplate` —— 为一个构建节点把整个集群的隔离打开，不划算。

### 1.6 Dockerfile 里的**短名**按 Docker 的规矩解析（平台侧已钉死）

2026-10-16 真跑撞到：同一个 Dockerfile，`FROM node:20-alpine` 过、`FROM maven:3.9-eclipse-temurin-21` 挂：

```
Error: creating build container: short-name resolution enforced but cannot prompt without a TTY
```

短名解析是**两段**：先查 alias 表（命中且只有一个候选就直接用），查不到才退到
`unqualified-search-registries`。差别就在日志里 —— 命中 alias 的会多一行
`Resolved "node" as an alias (/etc/containers/registries.conf.d/000-shortnames.conf)`。

buildah 镜像（Fedora 底）那张表里有**不止一个**候选源（fedora / redhat / docker.io …），
所以没命中 alias 的名字会去**交互式问人选哪个** —— 构建里没有 TTY，直接报错。

平台的对策：把候选源**钉死成 `docker.io`**（主文件 + 编号最大的 drop-in 两处都写，
不管合并顺序如何都生效），也就是

| 你写的 | 解析成 |
|---|---|
| `maven:3.9-eclipse-temurin-21` | `docker.io/library/maven:3.9-eclipse-temurin-21` |
| `me/app` | `docker.io/me/app` |
| `harbor.example.com/proj/app` | 原样（写全了就不经过这一步） |

**要别的仓库就把名字写全** —— 这与 Docker / docker-compose 的规矩一致，写 Dockerfile 的人本来就是这么预期的。

<a id="mesh-metrics"></a>

### 1.7 服务网格指标采集

Istio **不会**自动把指标送进你的 Prometheus：代理各自暴露 `/metrics`，但没人去抓就没有。
2026-10-17 实测：`kube-prometheus-stack` 的 14 个 ServiceMonitor **全是标准组件**（apiserver /
coredns / kubelet / node-exporter…），网格一条都没有 → Thanos 的 2279 个指标名里，
`istio`/`ztunnel`/`waypoint`/`envoy` 命中 **全是 0**。

通过平台安装或升级 Istio 时，`k8s-server` 会在 `istio-system` 创建或更新下列五个采集对象。先装 Istio 的集群会在平台安装或升级 Prometheus 时补齐。新建规则默认每 30 秒抓取一次，统一带有 `platform.coding/component=istio` 标签。

| 对象 | kind | selector（matchLabels） | 端口名 | 路径 |
|---|---|---|---|---|
| `istio-istiod` | ServiceMonitor | `app: istiod` | `http-monitoring` | `/metrics` |
| `istio-ztunnel` | PodMonitor | `app: ztunnel` | `ztunnel-stats` | `/metrics` |
| `istio-cni` | PodMonitor | `k8s-app: istio-cni-node` | `metrics` | `/metrics` |
| `istio-external-gateway` | PodMonitor | `app.kubernetes.io/instance: external-gateway` | `http-envoy-prom` | `/stats/prometheus` |
| `istio-waypoint` | PodMonitor | `gateway.istio.io/managed: istio.io-mesh-controller` | `metrics` | `/stats/prometheus` |

四个 PodMonitor 均使用 `spec.podMetricsEndpoints`。waypoint 分布在业务命名空间，使用 `namespaceSelector: { any: true }`。平台的网关 Chart 1.31.3 安装在 `istio-system`，其 Pod 暴露的具名指标端口为 `http-envoy-prom`（15090）。

网关规则随网关 Deployment 回收，CNI 和 ztunnel 规则随各自的 DaemonSet 回收，istiod 和跨命名空间的 waypoint 规则随 istiod Service 回收。兼容的同名手工规则会原地更新，保留抓取间隔和监控发现标签。归属冲突会在安装结果中提示。

测试环境先更新 `k8s-server`，再从平台组件页对 Istio 执行一次安装或升级。用 `kubectl -n istio-system get podmonitor,servicemonitor -l platform.coding/component=istio` 核对上述五项，然后到 Prometheus 的 Targets 查看抓取状态。集群没有部署 waypoint 时，其规则存在但没有目标。以下是网关规则的采集配置。

```yaml
apiVersion: monitoring.coreos.com/v1
kind: PodMonitor
metadata:
  name: istio-external-gateway
  namespace: istio-system
spec:
  namespaceSelector:
    matchNames: [istio-system]
  selector:
    matchLabels:
      app.kubernetes.io/instance: external-gateway
  podMetricsEndpoints:
    - port: http-envoy-prom
      path: /stats/prometheus
      interval: 30s
```

在 Prometheus 的 Targets 页面确认 `podMonitor/istio-system/istio-external-gateway/0` 有 `UP` 目标。通过网关访问应用，等至少两个抓取周期后，在 Thanos 查询 `sum by (destination_workload_namespace, destination_workload) (rate(istio_requests_total{cluster_name="coding-cluster", reporter="source", source_workload_namespace="istio-system", source_workload="external-gateway"}[5m]))`。在其他集群替换 `cluster_name`。

⚠️ **三个坑，都踩过**：

1. **`namespaceSelector: {}` 不是"所有命名空间"，是"本命名空间"**。给 waypoint 那条这么写，
   operator 会生成 `names: [istio-system]`，而 waypoint 的 pod 在 `default` → **0 个目标**，
   而且不报错。要写 `any: true`（prometheus-operator ≥ v0.64；本集群是 v0.93.1）。
2. Prometheus 的 `podMonitorSelector` 和 `podMonitorNamespaceSelector` 决定哪些 PodMonitor 生效。测试集群的 `platform-kps` 两者都是 `{}`，允许发现各命名空间里的 PodMonitor。如果安装使用了特定标签选择器，请给上面的对象补上对应标签。
3. **抓到了 ≠ 有数据**。网格基础设施自己只吐 xDS / 进程指标；**L7（`istio_requests_total`）
   只有 Envoy 类代理产出** —— 即**外部网关**（南北向）和 **waypoint**（东西向）。
   2026-10-17 实测：抓取配好后 ztunnel/waypoint 全 up，但业务一条都没有 ——
   因为**没有任何负载被纳入网格**（所有 ns/pod 都是 `dataplane-mode: none`）。

**把负载纳入网格**（会影响流量路径，改前先想清楚动谁）：

```bash
# ① 进 ambient：给 **pod 模板** 打标记（会触发滚动重启，标记必须建 pod 时就带上）
kubectl -n <ns> patch deploy <name> --type merge \
  -p '{"spec":{"template":{"metadata":{"labels":{"istio.io/dataplane-mode":"ambient"}}}}}'
# ② 让入向流量走 waypoint（**不加这步只有 L4**，没有 istio_requests_total）
kubectl -n <ns> label svc <svc> istio.io/use-waypoint=<waypoint 名>
```

**验证**（做完应当看到边，而不只是指标名）：

```bash
curl -sG "$THANOS/api/v1/query" --data-urlencode \
  'query=sum by (source_workload,destination_service_name) (istio_requests_total)'
```

本集群做完之后：Thanos 里 `istio_*` 指标名 **0 → 76**，可查到的边 5 条
（外部网关 → minio / movie-web / thanos-query / prometheus，以及 movie-web → movie-service）。
被纳入网格的是 `default` 里的 movie 前后端，**mysql / es / redis 有意没动**。

---

### 1.8 告警链路：Alertmanager 要指到平台（S2.2 的前置）

**为什么**：平台有 `PrometheusRule` CRUD 和告警列表，但**告警事件是 Alertmanager 推过来的** ——
集群侧的 receiver 不指过来，列表永远空的，而这件事**不会报错**。基线配置里
`route.receiver: "null"`（所有告警进这里、全丢）是 operator 的默认兜底，不改就一直丢。

对象：Helm release `ps`（kube-prometheus-stack 88.6.2，`monitor` 命名空间）/ Alertmanager v0.34.0 /
Prometheus Operator v0.93.1。

**① 先改 Helm values（否则第 ② 步会"看起来能用"）**

```yaml
alertmanager:
  alertmanagerSpec:
    alertmanagerConfigMatcherStrategy:
      type: OnNamespaceExceptForAlertmanagerNamespace
```

理由：默认 `OnNamespace` 会让 operator 往 AMC 的一级路由**注入 `namespace="monitor"` 的 matcher**。
`monitor` 恰好是集群自带规则与 Watchdog 所在的命名空间，所以**收得到一部分告警、看起来是通的**，
而别的命名空间全丢 —— 这是最容易漏的一条。别用 `None`（那会把集群里**所有人**的 AMC 语义一起放宽）。

```bash
helm upgrade ps prometheus-community/kube-prometheus-stack -n monitor -f values.yaml --version 88.6.2
```

**② 建 Secret + AlertmanagerConfig（都在 `monitor`）**

```yaml
apiVersion: v1
kind: Secret
metadata:
  name: platform-alert-token
  namespace: monitor
type: Opaque
stringData:
  # 必须与 platform-api 的 ALERT_WEBHOOK_TOKEN 是同一个值
  token: <平台共享密钥>
---
apiVersion: monitoring.coreos.com/v1alpha1
kind: AlertmanagerConfig
metadata:
  name: platform-webhook
  namespace: monitor          # 必须在这里 —— ① 的策略只对 Alertmanager 自己所在命名空间开口子
spec:
  route:
    receiver: platform
    groupBy: ['namespace', 'alertname']
    groupWait: 30s
    groupInterval: 5m
    repeatInterval: 12h
  receivers:
    - name: platform
      webhookConfigs:
        # ⚠️ clusterId 是**必填查询参数**（平台纳管多集群，不能靠默认值）——
        #    缺少 clusterId 时平台回 400。告警写入数据库失败时回 503，请求重试。
        - url: http://<平台地址>/alert/webhook?clusterId=<集群 id>
          sendResolved: true      # 发送真实恢复时间和恢复通知。历史核对只补状态，不补发通知。
          timeout: 10s
          httpConfig:
            authorization:
              type: Bearer        # CRD 里 "Basic" 不支持
              credentials:
                name: platform-alert-token
                key: token
```

字段名按 CRD 核对过：AMC 里是 **`sendResolved`**（不是原生配置的 `send_resolved`）；
`httpConfig.authorization.credentials` 是 SecretKeySelector；`url` 与 `urlSecret` 二选一。

**③ 平台侧**

- `ALERT_WEBHOOK_TOKEN` 必须配 —— **不配 platform-api 直接拒启**（fail-closed，有意为之）。
- 放行有三处、缺一不可：`spring.security.ignore-urls`（跳过 JWT 认证）、`ExemptPaths`（跳过权限表）、
  `ResourceServerConfig` 的 `bearerTokenResolver` 对该路径不解析 Bearer。**只加 ExemptPaths 是不够的**
  —— 认证层会先把带 `Authorization: Bearer <共享密钥>` 的请求当 JWT 解、解不开就 401。

**④ 验证（每步独立可判）**

```bash
# 1. operator 接受了 AMC
kubectl get secret alertmanager-ps-kube-prometheus-stack-alertmanager-generated -n monitor \
  -o jsonpath='{.data.alertmanager\.yaml}' | base64 -d | grep -A3 platform
#    期望：platform 那条路由**不应**出现 namespace="monitor" 的 matcher

# 2. 网络与配置通了（平台端点此时 404 也算通 —— 能收到 404 就说明请求到得了）
kubectl logs -n monitor alertmanager-ps-kube-prometheus-stack-alertmanager-0 -c alertmanager --tail=50 | grep -i webhook

# 3. 平台这一侧：调 POST /alert/self-test?clusterId=<id> → status=200、rowCount≥1

# 4. sendResolved 生效：让一条告警 firing 再恢复，列表里那行应从 firing **原地**变 resolved
```

> `Watchdog`（永远 firing 的心跳）**不在集群侧排除** —— 平台默认过滤并给了开关（§1.8 的 AMC 里不要加排除路由）。
> 回退：删掉 `AlertmanagerConfig/platform-webhook` 即可（基线那条 `null` receiver 一直没动过）。

---

## 2. 一条命令核对

```bash
kubectl -n tekton-pipelines get cm feature-flags -o jsonpath='{.data.coschedule}{"\n"}' \
  && kubectl -n tekton-pipelines get cm config-defaults -o jsonpath='{.data.default-container-resource-requirements}{"\n"}' \
  && kubectl get sc \
  && kubectl -n istio-system get servicemonitors,podmonitors -l platform.coding/component=istio -o name
```

期望：第一行 `pipelineruns`（或一条明确的例外说明）；第二行有内容（**当且仅当**目标命名空间有
1.2 那类配额）；第三行有能动态供应的 SC；最后一条命令列出 §1.7 的四个 PodMonitor 和一个 ServiceMonitor。

## 3. 变更记录

| 日期 | 集群 | 改动 | 为什么 |
|---|---|---|---|
| 2026-10-15 | coding-cluster（研发） | `config-defaults` 加 `default-container-resource-requirements` | 配额逼的：Tekton init 容器平台侧设不了，CI 一秒内失败且没有日志 |
| 2026-10-15 | coding-cluster（研发） | `feature-flags` 的 `coschedule`: `workspaces` → `pipelineruns` | 构建缓存要两个 PVC workspace |
| 2026-10-17 | coding-cluster（研发） | 加 5 个 ServiceMonitor/PodMonitor（istiod / ztunnel / istio-cni / waypoint / external-gateway），全部 `release: ps` | 网格指标以前**一条都没人抓**（Thanos 里 `istio_*` = 0），S2.4 拓扑图没米下锅 |
| 2026-10-17 | coding-cluster（研发） | `default`：movie 前后端 pod 模板打 `istio.io/dataplane-mode: ambient`，`movie-service` 打 `istio.io/use-waypoint: waypoint-all` | 光抓不够 —— 没有负载在网格里，抓到的只有基础设施自身的 xDS 指标，**没有 L7**。mysql/es/redis 有意没动 |

重建集群时核对现网配置。平台安装或升级会维护 §1.7 的五个采集对象，另需核对业务负载的网格标签和流量。

## 4. 网格接入与链路追踪

### 4.1 命名空间和工作负载

- Calico 地址池绑定写入命名空间的 `cni.projectcalico.org/ipv4pools` 和 `cni.projectcalico.org/ipv6pools` 对应注解。指定工作负载固定 IP 前核对地址池与命名空间绑定。
- `istio.io/dataplane-mode`、`istio.io/use-waypoint` 由专用控件维护。通用标签编辑器隐藏并保留这两个键。请求字段为 `null` 时维持原值，空字符串删除覆盖以恢复继承，显式 `none` 表示排除。只改普通标签时要检查网格配置没有丢失。
- 平台侧通过 `/mesh/status` 检查 ztunnel，通过 `/mesh/gateways` 获取候选。租户工作负载按集群能力显示入口，通过 `/gateways/list` 获取同命名空间候选。允许多个 waypoint，Pod 级只选 `waypoint-for` 为 `workload` 或 `all` 的对象。
- 行操作调用 `POST /workloads/{name}/mesh-toggle`，使用 `tenant:workload:update`，只更新网格标签，不重写工作负载规格。指定具体名称时检查 waypoint 存在并实际接管流量。查询候选失败时需复查日志和转发路径，标签写入成功不足以证明 L7 策略已生效。

### 4.2 追踪验收

核对目标集群的 OpenTelemetry 采集链和 Tempo 查询端点。用一条可识别的请求跨两个服务，确认应用沿途透传 `traceparent`。在链路追踪页按集群、命名空间和时间范围回查同一 Trace ID，核对上下游跨度和耗时。若只有拓扑指标，分别检查采样、导出、追踪后端和业务透传。参见[指标、日志、链路和告警](observability.md)。

## 5. 运维功能验收

以下步骤用于核对节点、配额和卷快照。变更类验证使用隔离的测试资源。

| 入口 | 验收重点 |
|---|---|
| 节点维护 | 预览不改变节点状态。核对受影响 Pod、就绪副本和共享 PDB，重点看同一预算被多个 Pod 竞争的情况。预览后对象变化时重新核对 UID。 |
| 配额扩容 | 比较近七天 CPU、内存和工作负载差异。跨集群同名空间必须隔离，切换申请后丢弃过期响应，缺样与真实零值分别显示。 |
| 定时卷快照 | 检查计划时区、暂停和补跑，同一时刻只生成一次。新快照就绪后才能轮转旧快照，保留手动和验证中的快照。核对 UID、失败通知和重试记录。 |
| 恢复验证 | 隔离使用临时 PVC 和 Pod，确认只读挂载实际可读并核对清理结果。验证业务一致性还需应用层检查。 |
| 工作节点扩容 | 在运维端核对原 Kubespray inventory 与集群身份。仅合并新增 worker，保留控制面和既有变量。按新注册节点、名称、InternalIP、Ready 核验，刷新后检查重复登记、部分成功与超时重查。 |

<a id="wsl-worker-registration"></a>

### 工作节点扩容中的 WSL 识别

[扩容脚本](../../platform-web/src/utils/clusterInstall/worker_inventory.py)在预览和 `--apply` 时都通过 Ansible 探测本批新增主机。内核 `uname -sr` 包含不区分大小写的 WSL 标识，或存在 `/proc/sys/fs/binfmt_misc/WSLInterop` 时，将该主机识别为 WSL。Linux 节点仍沿用集群安装策略。

仅对 WSL 节点，脚本合并 `kubelet_custom_flags`，保留其他注册标签，使以下两个标签在 [kubelet 首次注册](https://kubernetes.io/docs/concepts/architecture/nodes/#self-registration-of-nodes)时生效。

- `nvidia.com/gpu.deploy.driver=false`
- `nvidia.com/gpu.deploy.container-toolkit=false`

写入前核对 [Kubespray kubelet 模板](https://github.com/kubernetes-sigs/kubespray/blob/v2.32.0/roles/kubernetes/node/templates/kubelet.env.v1beta1.j2#L14)和最终变量。无法识别内核、已有标签冲突或更高优先级变量覆盖保护时停止写入。直接执行 `kubeadm join` 不经过此步骤。

上述标签控制 Operator 的部署范围。标准 WSL2 内核存在 /dev/dxg 且 nvidia-smi 确认恰好一张 NVIDIA GPU 时，扩容包还会设置 platform.coding.com/gpu-discovery=wsl-dxg，供兼容插件选点。扩容包不发布设备容量，也不安装宿主机 Toolkit。WSL2 节点需提前准备[宿主机 Toolkit 和 CDI 配置](../../k8s-server/src/main/resources/charts/components/gpu-operator/README.md#cdi-与宿主机-toolkit)。入群后分别检查节点就绪、设备注册与整卡验收。

混合集群扩容前按[镜像同步手册](image-registry.md#同步-nvidia-gpu-operator)为原生 Linux 节点准备所需的驱动镜像。容器运行时需启用 CDI。官方 DRA 驱动默认自带 CDI hook，无需为此单独安装完整的 Toolkit。

### 5.1 从快照恢复新卷

先核对源快照与目标 PVC 在同一命名空间、快照已就绪、快照类 driver 与目标存储类 provisioner 匹配。未明确指定快照类时先检查默认类，再检查是否只有一个候选。多个候选且无默认值时显式选择。申请容量不得小于已知的 restoreSize。删除快照前核对快照类的后端删除策略。

## 6. 组件安装与集群生成

**集群角色**　`MANAGEMENT` 表示承载平台及共享底座的管理集群，`BUSINESS` 表示业务集群。选择安装项前先确认角色和已有共享组件，业务集群的指标写入地址应指向可达的 Receive 入口。

**组件生命周期**　区分 CRD 存在、控制器就绪和功能可用。探测失败或能力快照缺失时显示未知，不能判成未安装。先查集群连接、API 权限和探测结果，再决定是否安装。已有外部 release 应先核对资源归属，不自动接管。

安装或升级前记录目标集群、组件版本、依赖、镜像来源和当前配置。检查渲染清单中的集群级对象、CRD、命名空间及已有资源归属。升级后核对 Helm release、控制器就绪、能力刷新和实际功能。安装顺序、版本及上游差异见[组件说明](../../k8s-server/src/main/resources/charts/components/README.md)。涉及集群网络和共享入口的变更先评估业务依赖。

**集群向导**　向导生成 Kubespray inventory 和操作说明，实际执行由运维端负责。导入后复核主机名、地址、SSH 参数、控制面、etcd 与 worker 角色，避免空角色主机或隐藏的旧角色。切换 etcd 模式后重新核对分组。对照拓扑检查压缩包中的 hosts.yaml、group_vars 和说明文件，避免覆盖已有集群的 inventory。改动生成器后在 platform-web 运行 `npm run test:install-plan`。

### 6.1 租户控制面调度

平台尊重集群的[污点和容忍配置](https://kubernetes.io/zh-cn/docs/concepts/scheduling-eviction/taint-and-toleration/)。集群表单不再提供控制面调度开关。普通工作负载、应用、灰度副本和初始化 Job 都不再自动追加排除控制面的节点亲和性。

- **管理员决定控制面是否接收普通 Pod。** 如果希望保留控制面资源，请在升级前核对节点是否有 `node-role.kubernetes.io/control-plane:NoSchedule` 或旧版 `node-role.kubernetes.io/master:NoSchedule` 污点。仅有角色标签不会阻止普通 Pod 调度。没有这些污点的单节点测试集群，在资源和其他条件满足时可以运行业务 Pod。
- **租户可以使用节点选择器和亲和性。** 调度器仍会检查污点。需要按主机名调度时可以指定 `kubernetes.io/hostname`。平台保留用户配置的节点偏好、GPU 约束与 Pod 亲和性。
- **普通租户成员和租户管理员**不能显式容忍控制面污点，也不能用空键 `Exists` 匹配所有污点。普通业务和 GPU 污点容忍不受影响。`nodeName` 会绕过调度器，普通租户只能直绑能确认角色的非控制面节点。
- **平台管理员**在平台视图代管或切入租户后均可配置上述容忍和直绑控制面节点。切入后仍校验节点是否存在，使用当前租户 SA，GPU 限制保持不变。直接通过 Kubernetes API 或外部控制器写入的对象不经过平台入口。
- 扩容时检查现有模板中的容忍和直绑，不要求存在旧版排除规则。旧模板若带有禁止的配置，先改正再扩容，仍可缩容、停机。

### 6.2 升级及存量模板核验

1. 先发布新版 `k8s-server`，再发布 `platform-api` 和 `platform-web`。全部旧版后端退出且不再需要直接回滚旧版本后，已执行过 [V2026_12_16_1](../../platform-data/src/main/resources/db/migration/V2026_12_16_1__tenant_control_plane_scheduling.sql) 的旧库再执行 [V2026_12_23_1](../../platform-data/src/main/resources/db/migration/V2026_12_23_1__remove_tenant_control_plane_switch.sql) 删除废弃列。新版运行不依赖删列，按新版 `install.sql` 新装的库无需执行这条迁移。
2. 升级不会自动改动运行中的 Pod。应用使用新版渲染器从原始配置重新发布，未勾选的服务可能仍保留旧模板。重试历史发布或回滚到旧的工作负载版本也可能带回旧条件，操作后重新核验。
3. 对照应用的调度配置和实际 Pod 模板。旧版在必选节点亲和性的每个分支追加了两个 `DoesNotExist` 条件，键分别为 `node-role.kubernetes.io/control-plane` 和 `node-role.kubernetes.io/master`。旧模板未标记来源，用户明确填写的条件必须保留。独立工作负载或混合条件应逐项对照原始配置，保留其他表达式、选择器和分支，不能把必选分支改成空条件。
4. 对已确认没有手写排除条件的应用 Deployment，可使用 [迁移工具](../../scripts/migrate_control_plane_affinity.py)。先确认 kubectl 当前上下文，逐个指定 Deployment 名称。以下为示例，实际应用 ID、命名空间和名称以目标环境为准。

```bash
kubectl config current-context
python3 scripts/migrate_control_plane_affinity.py -n my-namespace --app-id app_example my-app-web my-app-api
```

默认只读，退出码 `0` 表示所列对象就绪且没有旧的排除条件，`2` 表示发现待核对项，`1` 表示核验失败。工具只处理指定应用下使用滚动更新、已就绪、必选规则恰好是上述一对条件的 Deployment。混合条件、其他控制器托管或归属不符的对象会中止操作。

在维护窗口确认发布已结束、没有并发变更且集群有滚动余量后，按提示在原命令后追加 `--apply <本次摘要>`。工具校验对象 UID、版本和归属，保留软亲和及其他调度配置。每次只改一个 Deployment，等待就绪后再处理下一个。失败时停止，已完成的对象不会自动回滚。排除原因后重新只读检查，已处理的对象会跳过。最后再次运行不带 `--apply` 的命令，确认退出码为 `0`。

## 7. 网络资源核对

- Calico 地址池、保留地址和 BGP 配置属于集群资源。IPAM 使用情况从块及分配信息派生，核对地址池 CIDR、块归属、已分配地址和保留范围。派生视图只能作为查询依据，不能把瞬时空闲地址当成预留结果。
- Gateway API 按资源种类检查已安装的 CRD 和[版本支持](../resource-version-handling.md)。某一类型缺失时仍应能浏览其他类型。编辑时保留多条父引用，区分省略 kind 的 Gateway、空 group 的 Service 和跨集群 ServiceImport。
- `sectionName` 对 Gateway 表示监听器名，对 Service 表示端口名，`port` 单独记录。保存后回读 YAML，核对引用、匹配条件、后端及未建模的过滤器。用实际转发和未匹配请求分别验证，详情见[前端回归指南](frontend-regression.md)。

### 7.1 验证 Istio 入口的来源 IP

从两个已知地址向同一入口发送带不同标记的普通 GET 请求，客户端记录本地源地址，不预设转发头。对照网关访问日志与后端日志中的请求标记、对端地址和 `X-Forwarded-For`。若两个客户端均显示为同一个入口地址，该链路不能靠这个地址区分来源。按实际业务入口和路由重复验证。即使能看到客户端 IP，也不能仅凭地址确定发起请求的进程。

检查入口 Service 的 `externalTrafficPolicy` 和网关 Pod 的分布。[Kubernetes NodePort](https://kubernetes.io/docs/tutorials/services/source-ip/#source-ip-for-services-with-type-nodeport) 使用 `Cluster` 时可能改写源地址。若需验证 `Local`，优先在单独的测试 Service 上验证。没有本地网关端点的节点无法通过该入口转发。涉及上游代理时，按 [Istio 入口来源地址说明](https://istio.io/latest/docs/tasks/security/authorization/authz-ingress/) 核对信任的代理链。
