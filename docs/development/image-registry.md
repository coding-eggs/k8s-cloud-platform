# 镜像来源纳管 · 运维手册

连接与凭据管理见[第 9 节](#registry-connections)，证书轮换见[第 10 节](#registry-tls)。

**平台安装的 Harbor**　安装前从平台服务、目标集群节点和浏览器分别核对 Harbor 域名解析与证书信任。安装后同步一个测试租户，核对项目、机器人账号和平台凭据的归属，再用该租户完成推送和拉取。重复同步应复用已有项目。多副本部署还要核对[分布式锁](distributed-lock.md)和 Redis 配置。回退平台代码不会自动删除 Harbor 内的项目和镜像，处理自动凭据前先核对仍在使用它的流水线与工作负载。

## 1. 这套东西是什么

支持切换镜像来源的组件和中间件默认从平台 Harbor 拉取镜像。Harbor 默认以各上游主机名作为项目名。仅当集群配置了额外的项目前缀时，才在上游主机名前加上该前缀。表单选择「官方」可直接使用上游地址。

## 2. 涉及的地址与凭据

| 项 | 值 |
|---|---|
| Harbor 入口 | `https://harbor.ackcp.cloud`（DigiCert 证书，2027-01-25 到期） |
| 镜像前缀 | `harbor.ackcp.cloud/<上游主机>/<仓库路径>:<tag>`（**一个上游一个项目**，项目名就是上游主机） |
| 拉取 | 公开读项目可匿名拉取，私有项目需给节点或工作负载配置拉取凭据 |
| 推送 | Harbor 的复制规则（用管理凭据）；租户项目仍是私有 + 各自 robot |

## 3. 选择镜像同步方式

先确认组件实际使用的镜像地址，再选[同步脚本](../../scripts/harbor-replication.py)的运行模式。平台切换镜像来源只会改写引用，镜像需要提前同步到目标仓库。

| 目标 | 参数与清单 | 目标路径与校验 |
|---|---|---|
| 常规组件、中间件、流水线基础镜像 | `--all` 读取 `IMAGES`，用 `--only` 限定上游 | 按上游分项目，按标签配置复制规则。触发后检查执行结果和目标标签。 |
| [GPU Operator](#同步-nvidia-gpu-operator) | `--gpu-operator` 读取版本目录中的 `harbor-images.json` | 默认按上游分项目。指定 `--gpu-project` 可多加一层项目前缀，按清单校验摘要。 |
| [Calico v3.30.3 扩容预拉](#扩容前同步-calico-v3303) | `--calico` 读取 `CALICO_WORKER_IMAGES` | 目标项目固定为 `docker.io`，校验五个镜像摘要。 |
| [CUDA 验收 Job](#可选的-cuda-验收镜像) | 单独按 CPU 架构准备 | 不在以上批次内，保留验收 Job 引用的原始摘要。 |

**分开执行三种模式。** `--all` 不含两个定向清单。`--gpu-operator` 与 `--calico` 互斥，均不能和 `--all`、`--only` 或管理命令混用。定向同步使用相同的镜像选择参数完成以下步骤。

| 操作 | 是否访问 Harbor | 结果 |
|---|---|---|
| `--dry-run` | 否 | 离线列出来源、目标、摘要三列。 |
| `--trigger --dry-run` | 只读 | 只列出缺失的标签。摘要冲突或读取失败时停止。 |
| 不加操作参数 | 读写 | 仅为缺失项准备项目、上游和手动规则，不触发复制。 |
| `--trigger` | 读写 | 先核对整个批次，再串行补缺并回读摘要。 |
| `--verify` | 只读 | 独立核验，缺失、摘要冲突或访问失败均返回非零。不可同时加 `--trigger`、`--dry-run` 或 `--sequential`。 |

原生定向同步保留已有项目的可见性，新建项目默认公开读。若需要私有仓库，请先创建私有项目并配置拉取权限。运维机中转时，GPU 用 `--trigger --skopeo`，Calico 用 `--trigger --copy-from <镜像站>`。两者都需要目标项目已存在，源端匿名按摘要读取，目标端使用本机 Skopeo 的登录凭据，Harbor API 另需项目读取权限。

### 3.0 常规同步

**执行前核对项目权限。** 常规模式会把选中的上游同名项目设为公开读，包括已有的私有项目。若这些项目必须保持私有，请勿运行该模式的项目配置步骤。常规 `--dry-run` 仍会向 Harbor 发送 GET 请求，需要配置凭据。预览可能打印拟提交的请求体，避免在设置了 Docker Hub PAT 时共享输出。

在仓库根目录运行，`HARBOR_URL` 使用 Harbor 根地址。通过运维环境注入 `HARBOR_ADMIN_PASSWORD`，`HARBOR_ADMIN_USER` 默认是 `admin`。

```bash
export HARBOR_URL=https://harbor.ackcp.cloud
python3 scripts/harbor-replication.py --dry-run
python3 scripts/harbor-replication.py --all            # 配置项目、上游和手动规则
python3 scripts/harbor-replication.py --only quay.io --trigger
python3 scripts/harbor-replication.py --status         # 查看最近的复制执行
```

**Docker Hub 限流**：匿名拉取按**出口 IP** 限流（实测 `x-ratelimit-limit: 100;w=3600`），
一批把十几条规则全触发会瞬间打满，表现是执行 `Failed` 但**零任务**（枚举 tag 那步就被挡）。
两种对策，通常一起用：

```bash
# 1) 给 docker.io 的 endpoint 配账号（PAT 只走环境变量，不进脚本）
export DOCKERHUB_USER=xxx DOCKERHUB_PAT=xxx
# 2) 串行触发：一条跑完再下一条
python3 scripts/harbor-replication.py --only docker.io --all --trigger --sequential
```

`--sequential` 会轮询每条直到 `Succeed/Failed/Stopped` 再继续，适合限额紧张时慢跑。

**偶发 EOF 也会让整条失败**：经出网代理连上游时，Harbor 偶尔拿到
`failed to list artifacts ... : EOF` 或者复制到一半断掉（执行记录里是 `Failed`、
任务数是 0，或者只有部分 platform 的 manifest 落了但没打 tag）。**直接重触发一次**即可，
不用改配置（2026-10-29 `calico/third-party-cni-plugins` 前两次都这样，第三次成功）。

常规清单目前包含 5 个上游，脚本按同名或同 URL 复用 endpoint。每组仓库和标签生成一条手动规则。仅配置规则不会搬运镜像，须另加 `--trigger`。

### 同步 NVIDIA GPU Operator

先按[节点安装策略](../../k8s-server/src/main/resources/charts/components/gpu-operator/README.md#选择安装策略)确认驱动、Toolkit 和 NFD 由谁维护，再在能访问 Harbor 的运维机上准备镜像，再到集群组件表单选择「平台 Harbor」。不需要 kubeconfig，也不读取节点和工作负载。脚本和组件镜像清单共用 [v26.7.3 镜像及多架构摘要](../../k8s-server/src/main/resources/charts/components/gpu-operator/v26.7.3/harbor-images.json)。这份清单独立于 `--all`，版本随内置 Chart 一起维护。

| 场景 | 参数 | 同步内容 |
|---|---|---|
| 基础镜像和所有已锁定的驱动系统 | `--gpu-operator --gpu-full` | 8 个镜像，含 Driver Manager 和 3 个 Ubuntu 驱动 |
| 已预装宿主驱动 | `--gpu-operator` | Operator、NVIDIA DRA Driver、DCGM Exporter、NFD 共 4 个镜像 |
| 集群已有外部 NFD | 追加 `--gpu-external-nfd` | 跳过随附 NFD。若 NFD 由当前 Operator release 安装，仍需保留其镜像 |
| 由 Operator 部署 Linux 驱动 | 追加 `--gpu-driver-os ubuntu24.04` | 增加 Driver Manager 和该系统的驱动。当前锁定 `ubuntu22.04`、`ubuntu24.04`、`ubuntu26.04`，混合节点池可重复传入 |
| 集群设置了额外的项目路径 | 追加 `--gpu-project platform` | 仅当平台项目配置为 `platform` 时使用。默认保留按上游分项目的约定 |

**WSL2 单卡兼容镜像** 使用 `<Harbor 主机>/platform/dra-driver-nvidia-gpu:v0.5.1-wsl.1`。摘要为 `sha256:565ecc839e8f56b796b4a0bf2df1f95f1e5cf1a1cff03d8f7fe63d50d30a562b`。这是平台自行构建的镜像，独立于上游镜像的同步清单。部署到其他 Harbor 前需复制此镜像并保留摘要，目标节点需具有拉取权限。参见[构建和验证记录](../../tools/wsl-dra/official/README.md)。

**准备后续扩容**。先按下方示例核验并补齐镜像，再开启集群级自动部署。脚本不修改节点标签或集群配置。WSL 使用宿主机驱动和 Toolkit 时，请确认该节点的 `nvidia.com/gpu.deploy.driver` 和 `nvidia.com/gpu.deploy.container-toolkit` 都为 `false`。若由 Operator 安装容器驱动，请核对新节点的操作系统在驱动清单内，并确认容器运行时通过平台预检。

`--gpu-full` 与 `--gpu-driver-os` 互斥。只需准备某个系统的驱动 时，把示例中的 `--gpu-full` 替换为 `--gpu-driver-os ubuntu24.04`。核验与同步须使用相同的镜像选择参数。`--gpu-project` 只接受单个项目名。例如配置 `--gpu-project platform` 后，Operator 的目标为 `harbor.ackcp.cloud/platform/nvcr.io/nvidia/gpu-operator:v26.7.3`。仅为 WSL 跳过驱动和 Toolkit 时仍需为同集群的 Linux 节点准备相应镜像，见[新增工作节点](cluster-prerequisites.md#wsl-worker-registration)。

在仓库根目录用 Bash 执行。脚本从环境变量读取 `HARBOR_ADMIN_USER`（默认 `admin`）和 `HARBOR_ADMIN_PASSWORD`。只读检查需要目标项目的读取权限。原生复制需要配置项目、上游和复制规则的权限。

```bash
export HARBOR_URL=https://harbor.ackcp.cloud
gpu=(python3 scripts/harbor-replication.py --gpu-operator --gpu-full)

# 离线列出来源、目标和固定摘要
"${gpu[@]}" --dry-run
# 只读列出缺失项
"${gpu[@]}" --trigger --dry-run
# 串行同步缺失项并回读摘要
"${gpu[@]}" --trigger
# 独立核验，全部通过才返回 0
"${gpu[@]}" --verify
```

省略 `--trigger` 只准备缺失项的复制规则。脚本先核对所有目标，再按准确的仓库和标签配置手动规则。已存在且摘要一致时跳过。预检时遇到 HTTP 401、403、网络异常或同名标签的摘要冲突会停止本次操作。默认落点为 `harbor.ackcp.cloud/nvcr.io/nvidia/gpu-operator:v26.7.3` 和 `harbor.ackcp.cloud/registry.k8s.io/nfd/node-feature-discovery:v0.20.1` 等。新建项目默认公开读，已有项目保留原可见性。私有项目需另行配置节点拉取凭据。

**上游访问受限时**，若 Harbor 无法访问 NGC 或 Kubernetes 的镜像重定向地址，可在能访问上游和目标 Harbor 的运维机使用 Skopeo。先创建好目标项目，使用可推送账号登录。脚本从官方按摘要复制全部架构，仍需 Harbor API 的读取权限。

```bash
skopeo login harbor.ackcp.cloud
"${gpu[@]}" --trigger --skopeo
"${gpu[@]}" --verify
```

表单选「平台 Harbor」时，平台在 Helm 渲染前改写仓库前缀，涵盖 NFD 子 Chart、安装升级及卸载钩子、`ClusterPolicy` 的仓库字段。驱动版本仍是 `595.91.07`，由 Operator 根据目标系统拼接实际标签。选择「官方」或未配置平台仓库时使用原始上游。已配置的仓库缺少镜像时，节点不会自动切回上游。切源前应先核验镜像，已有集群的组件可能因修改镜像地址发生滚动更新。

宿主机驱动、Linux 驱动安装时需要的 OS 软件包、独立的 CUDA 验收 Job 和用户工作负载镜像由各自的流程准备。WSL 节点跳过驱动和 Toolkit 部署后，仍需验证节点运行时和设备注册。

#### 可选的 CUDA 验收镜像

`--gpu-full` 仅同步 Operator 整卡组件。平台自动验收 Job 使用 [GpuValidationJobs.java](../../k8s-server/src/main/java/com/coding/k8sserver/services/GpuValidationJobs.java) 中的 `docker.io/nvidia/cuda@sha256:…`，按 CPU 架构锁定摘要。选择平台 Harbor 不会改变这个引用。若测试节点无法访问 Docker Hub，可单独将需要的架构复制到 Harbor，随后在验收节点预拉并补上原始引用。

以下示例适用于 Linux/amd64 和默认 containerd 套接字。先在已登录 Harbor 的运维机核对目标项目 `docker.io` 和标签。目标已存在且摘要匹配时跳过复制，同名标签有冲突时请停止并核对版本。

```bash
digest=sha256:5645fec64549cc35930eee9d85aafd2b0006c0c3f22632be5a1d85e2604e9749
repo=harbor.ackcp.cloud/docker.io/nvidia/cuda
skopeo copy --preserve-digests "docker://docker.io/nvidia/cuda@$digest" \
  "docker://$repo:12.4.1-devel-ubuntu22.04-amd64"
```

在目标节点设置相同的 `digest` 和 `repo` 后执行。预拉命令按摘要读取镜像，检查本地引用后再添加别名。

```bash
set -euo pipefail
original="docker.io/nvidia/cuda@$digest"
if ! sudo ctr -n k8s.io images ls -q | grep -Fx "$original"; then
  sudo crictl --runtime-endpoint unix:///run/containerd/containerd.sock --timeout 20m pull "$repo@$digest"
  sudo ctr -n k8s.io images tag "$repo@$digest" "$original"
fi
```

### 扩容前同步 Calico v3.30.3

`coding-cluster` 当前的工作节点需要 `docker.io/calico/` 下的 `node`、`cni`、`pod2daemon-flexvol`、`csi` 和 `node-driver-registrar`。脚本用 `CALICO_WORKER_TAG` 和 `CALICO_WORKER_IMAGES` 固定这五个镜像的版本和多架构索引摘要。更换版本时要重新核对现有节点的容器、初始化容器及摘要。内置 Calico v3.33.0 的清单不同，不能直接套用。

这个清单只在指定 `--calico` 时使用。原有 `--all` 范围不变。先在能访问 Harbor 的运维机执行离线预览或只读检查，公开项目允许匿名核验。

```bash
export HARBOR_URL=https://harbor.ackcp.cloud
python3 scripts/harbor-replication.py --calico --dry-run
python3 scripts/harbor-replication.py --calico --verify
```

**Harbor 可访问 Docker Hub 时**，按上文设置 `HARBOR_ADMIN_PASSWORD`，运行以下命令。省略 `--trigger` 只配置项目、上游和复制规则。沿用已有项目的可见性，缺少 `docker.io` 项目时会创建公开读项目。

```bash
python3 scripts/harbor-replication.py --calico --trigger
```

**Harbor 无法直连 Docker Hub 时**，也可以用装有 [Skopeo](https://github.com/containers/skopeo/blob/main/docs/skopeo-copy.1.md) 的运维机中转。目标 `docker.io` 项目须已存在。用有推送权限的账号登录目标 Harbor，来源镜像站只用匿名访问。若目标项目为私有，另设 `HARBOR_ADMIN_USER` 和 `HARBOR_ADMIN_PASSWORD` 供脚本读取项目和摘要，该账号只需读取权限。脚本按固定摘要复制全部架构，保留目标路径，例如 `harbor.ackcp.cloud/docker.io/calico/node:v3.30.3`。这个方式不创建 Harbor 复制规则。

```bash
skopeo login harbor.ackcp.cloud
python3 scripts/harbor-replication.py --calico --trigger --copy-from docker.m.daocloud.io
```

两种同步方式都按顺序只补缺失的标签，并在复制后重新读取 Harbor 摘要。预检发现已有标签摘要冲突时，整批停止，不会覆盖该标签。只读核验或同步返回非零退出码时，请排查缺失、权限、网络及版本冲突，确认五项都通过再扩容。

**新节点预拉**。同步镜像不会修改 Tigera Operator、Installation 或现有 DaemonSet，也不会让 kubelet 自动切换仓库。对使用默认 containerd 套接字、镜像策略为 `IfNotPresent` 的新节点，可在入群前用以下 Bash 命令从 Harbor 拉取，并补上工作负载引用的原始名称。节点需能解析 Harbor 域名并信任其证书。只在新节点执行，已有同名本地镜像时检查摘要，避免覆盖。

```bash
set -euo pipefail
export HARBOR_URL=https://harbor.ackcp.cloud
python3 scripts/harbor-replication.py --calico --verify
python3 scripts/harbor-replication.py --calico --dry-run |
while read -r original target digest; do
  local_digest=$(sudo ctr -n k8s.io images ls | awk -v ref="$original" '$1 == ref {print $3}')
  if [[ -n "$local_digest" ]]; then
    [[ "$local_digest" == "$digest" ]] || { echo "本地镜像冲突 $original" >&2; exit 1; }
    continue
  fi
  pinned="${target%:*}@$digest"
  sudo crictl --runtime-endpoint unix:///run/containerd/containerd.sock --timeout 10m pull "$pinned"
  sudo ctr -n k8s.io images tag "$pinned" "$original"
done
```

### 维护常规镜像清单

加版本或组件时，在脚本顶部的 `IMAGES` 表新增一行 `仓库:tag`，
或给已有仓库补一个 tag，然后重跑 `--all` 并核对新增和更新的规则。

```python
IMAGES = {
    'quay.io': [
        'opstree/redis:v7.0.15',
        'strimzi/operator:1.3.0',
        # 新版本 → 加一行（或改成新 tag，旧规则会被更新）
        'strimzi/operator:1.4.0',
    ],
    ...
}
```

写 tag 的几条规矩：

- **必须写 tag**：不写就复制该仓库的全部 tag（几百个、几十 GB）；
- 中间件允许创建新版本（ES / Milvus）时，把新版本加一行 —— 脚本按 tag 精确复制；
- **一个 tag 一条规则**：tag 过滤器也是 AND，两个 tag 放同一条策略里匹配不到任何东西
  （2026-10-29 实测：`library/golang` 带 `1.22` + `1.23-alpine` → 任务 0 item；只留一个就正常）。
- 常规模式按仓库内去重排序后的标签生成规则名，首条无后缀，后续为 `-t1`、`-t2` 等。标签调整可能更新原有规则。从 `IMAGES` 移除条目不会自动删除 Harbor 旧规则。需要手动清理时先核对规则名、目标路径和执行状态。
- **删规则前先停掉没结束的执行**，否则 Harbor 报 `contains executions that aren't in final status`。
  接口是 `PUT /api/v2.0/replication/executions/<id>` + `{"status":"Stopped"}`（**PATCH 会 405**）。
- **优先挑体积小的镜像**：多平台 index 会把 Windows 等用不上的平台一起搬进 Harbor，
  单这一项就能差出几十倍（`eclipse-temurin:21-jre` → 5GB，其中 4.5GB 是 Windows）。见 §3.7。

### 3.1 规则怎么配（手工等价操作）

Harbor → `Administration → Replications → New Replication Rule`：

| 字段 | 值 |
|---|---|
| Name | 例如 `mirror-docker-io-alpine-git`，用仓库和标签区分规则 |
| Replication mode | **Pull-based**（Harbor 主动去上游拉） |
| Source registry | 该上游的 endpoint（下表） |
| Destination namespace | 常规模式填写上游主机名，例如 `quay.io`。GPU 指定项目前缀时为 `<项目>/<上游主机>`。 |
| `dest_namespace_replace_count` | 设为 0，保留完整的上游仓库路径。 |
| Source resource filter | Name 填仓库路径，Tag 填该条目的精确标签。多个 tag 过滤器按 AND 组合。 |
| Trigger mode | Manual。脚本不会配置每日定时任务。 |
| Override | 常规规则开启，GPU 和 Calico 定向规则关闭。定向同步发现标签冲突时停止，先核对摘要。 |

Endpoint 地址：

| 上游 | Endpoint URL |
|---|---|
| docker.io | `https://registry-1.docker.io` |
| quay.io | `https://quay.io` |
| ghcr.io | `https://ghcr.io` |
| registry.k8s.io | `https://registry.k8s.io` |
| nvcr.io（仅 GPU 定向同步） | `https://nvcr.io` |
| docker.elastic.co | `https://docker.elastic.co` |

> `registry.istio.io` 不在列表里：Istio 1.31.3 起 chart 的 `hub` 改成 `docker.io/istio`
> （registry.istio.io 只有 1.30.x）。内置 chart 里的 1.30.6 目录**已于 2026-10-29 删除**
> （没有 recipe 引用，留着只会让渲染护栏报一堆指向不存在仓库的镜像）。
> 真要支持 1.30.6，先把 chart 目录加回来，再给上游建 endpoint（Harbor 得能连上）并补规则。

> **落点必须与改写规则一致**：平台把 `quay.io/opstree/redis` 改写成
> `harbor.ackcp.cloud/quay.io/opstree/redis`，所以目标项目就是 `quay.io`，且
> `replace_count=0` 才能保留完整的 `opstree/redis`（2026-10-28 在真 Harbor 上验过：`-1` 会得到
> `quay.io/redis-operator`，`0` 才是 `quay.io/opstree/redis-operator`）。
> 私有上游（docker.io 的 library 镜像）需要 Harbor 管理员为 docker.io 配一个只读 robot 或允许匿名
> —— 匿名拉 Docker Hub 有速率限制，正式环境建议配账号。

### 3.2 常规镜像清单与用途

下表按用途列出常规镜像示例。具体仓库、版本与规则以脚本的 `IMAGES` 和 `build_policies` 为准。GPU Operator 和指定版本的 Calico 扩容镜像使用第 3 节的独立清单。

**Kubernetes / Istio / 监控栈**

| 上游仓库 | 用途 |
|---|---|
| `registry.k8s.io/metrics-server/metrics-server` | metrics-server |
| `registry.k8s.io/kube-state-metrics/kube-state-metrics` | kube-state-metrics |
| `registry.k8s.io/kubectl` | kube-prometheus-stack 的 CRD 升级 Job。tag = **集群的 K8s 版本**，按脚本里的 `KUBE_VERSIONS`（= 安装向导的版本列表）**逐 tag 枚举**；不能用 `v1.3x.*` 通配——registry.k8s.io 是 redirector，复制规则的通配枚举拿不到完整 tag 列表 |
| `quay.io/prometheus-operator/prometheus-operator` | Prometheus Operator |
| `quay.io/prometheus-operator/prometheus-config-reloader` | Prometheus / Alertmanager 的 config-reloader 容器。operator 用 `--prometheus-config-reloader` 传进去、运行时才注入 STS，**chart 和渲染护栏都看不到**，最容易漏 |
| `quay.io/prometheus/prometheus` | Prometheus |
| `quay.io/prometheus/alertmanager` | Alertmanager |
| `quay.io/prometheus/node-exporter` | node-exporter |
| `quay.io/kiwigrid/k8s-sidecar` | Grafana 面板 sidecar |
| `docker.io/grafana/grafana` | Grafana |
| `docker.io/bats/bats` | Grafana 测试钩子（可留） |
| `quay.io/thanos/thanos` | Thanos |
| `docker.io/library/busybox` | 各处 init 容器 |

**组件**

| 上游仓库 | 用途 |
|---|---|
| `docker.io/istio/pilot`、`docker.io/istio/install-cni`、`docker.io/istio/ztunnel`、`docker.io/istio/proxyv2` | istiod / CNI / ztunnel / 网关与注入的 sidecar（1.31.x）。**proxyv2 容易漏**：gateway 的 Deployment 写的是 `image: auto`，由 istiod 按 `global.hub` 拼成 `<hub>/proxyv2:<tag>` |
| `quay.io/jetstack/cert-manager-controller`、`-cainjector`、`-webhook`、`-startupapicheck`、**`-acmesolver`** | cert-manager（acmesolver 由 controller 的 `--acme-http01-solver-image` 拉起，只在 ACME HTTP01 时用） |
| `quay.io/tigera/operator` | Calico operator —— **也不改写，走官方**（整份 chart 跳过，见下方） |
| `quay.io/calico/calico`、`quay.io/calico/node`、`quay.io/calico/third-party-cni-plugins` | Calico **工作负载** —— **有意不纳管，固定走上游**（见下方） |
| `quay.io/strimzi/operator` + `quay.io/strimzi/kafka` | Strimzi（operator 与 broker） |
| `docker.io/chrislusf/seaweedfs` | 对象存储 |
| `registry.k8s.io/sig-storage/nfsplugin`、`csi-provisioner`、`csi-resizer`、`csi-snapshotter`、`livenessprobe`、`csi-node-driver-registrar`、`snapshot-controller` | NFS CSI 驱动（卷快照）。**snapshot-controller 容易漏**：chart 默认不渲染它，渲染护栏看不到 |
| `ghcr.io/open-telemetry/opentelemetry-operator/opentelemetry-operator`、`ghcr.io/open-telemetry/opentelemetry-collector-releases/opentelemetry-collector-k8s`、`ghcr.io/open-telemetry/opentelemetry-operator/target-allocator` | otel operator + collector + target allocator（后两个是 operator 的 `--collector-image` / `--target-allocator-image`，建 collector CR 时才拉） |
| `docker.io/grafana/tempo` | Tempo |
| `ghcr.io/tektoncd/operator/operator-303303c315a48490ba6517859ef65b77`、`.../webhook-f2bb711aa8f0c0892856a4cbf6d9ddd8`、`.../proxy-webhook-f6167da7bc41b96a27c5529f850e63d1` | Tekton（名字带内容哈希，随 chart 版本变）。**pruner 的 `tkn` 不搬**：chart 里 tag 字段写的是 digest，Harbor 复制规则只能按 tag 过滤 → 搬不过来；平台在 TektonConfig 里关掉了 pruner |
| `ghcr.io/jkroepke/kube-webhook-certgen` | Prometheus Operator 的证书 Job |

**中间件（Operator + 实例）**

| 上游仓库 | 用途 |
|---|---|
| `quay.io/opstree/redis-operator`、`quay.io/opstree/redis`、`-redis-sentinel`、`-redis-exporter` | Redis |
| `percona/percona-server-mysql-operator`、`percona/percona-server:8.4`、`percona/percona-xtradb-cluster-operator:1.14.1-haproxy`、`prom/mysqld-exporter` | MySQL |
| `docker.elastic.co/eck/eck-operator`、`docker.elastic.co/elasticsearch/elasticsearch`、`quay.io/prometheuscommunity/elasticsearch-exporter` | Elasticsearch（含 IK 的 init 容器） |
| `ghcr.io/cloudnative-pg/cloudnative-pg` | PostgreSQL Operator |
| `milvusdb/milvus-operator`、`milvusdb/milvus` | Milvus |
| `docker.io/bitnamilegacy/rabbitmq-cluster-operator`、`docker.io/bitnamilegacy/rmq-default-credential-updater`、`docker.io/library/rabbitmq` | RabbitMQ（见下方注意） |
| `docker.io/nacos/nacos-server` | Nacos，当前常规清单使用 `v3.2.4` |

> **RabbitMQ 用的是 `bitnamilegacy`**：Bitnami 2025 起把历史 tag 挪到了 `bitnamilegacy/*`，
> 原来的 `bitnami/*` 已 `manifest unknown`。这条覆盖写在
> `MiddlewareOperatorCatalog` 里，复制规则要照着它配。

> **内置 Calico v3.33.0 的部署地址固定走上游 quay.io。** 现有 v3.30.3 集群扩容可按 [扩容预拉步骤](#扩容前同步-calico-v3303) 单独同步 Docker Hub 镜像。
>
> 它们的镜像由 tigera-operator **运行时**决定（chart 里没有，`helm template` 看不到，
> `kubectl get imagesets` 也是空的；v3.33.0 实际只有 `calico/calico`、`calico/node`、
> `calico/third-party-cni-plugins` 三个，cni/typha/csi/kube-controllers 并进了 `calico` 镜像）。
> 要整体换前缀只能写 `Installation.spec.registry`。
>
> **2026-10-29 试过，结论是不要**：改 Installation → operator 把 calico-node / typha /
> kube-controllers 一次性滚动重建 → calico-node 一停 CNI 就断，其余 Pod 的沙箱全卡住
> （kubelet 反复重试 CNI DEL）→ 新来的 tigera-operator Pod 自己也要 CNI，起不来 →
> `helm --wait` 900s 超时 → 平台按既有行为 `--rollback-on-failure` 回滚，改动被原样撤回。
>
> 本质是**自举问题**：换 CNI 的镜像，得先有 CNI。跟 Harbor 组件本身永远走官方是同一个道理。
> 所以 **tigera-operator 整份 chart 被直接跳过**（`ChartImagePins.skipRewrite`）：`Installation.spec.registry`
> 不注入，Operator 的 Deployment 也保持官方地址。`IMAGES` 虽含 `quay.io/tigera/operator:v1.44.0`，同步这条镜像并不会让集群改用 Harbor。
> **安装表单里也不再给「平台 Harbor」这个选项**（`ComponentStatusDTO.imageMirroring=false`）——
> 判据只有一处：`platform-common` 的 `ImageMirroring`，三边（k8s-server 改写 / platform-api 传参 /
> 前端表单）都读它。
> v3.30.3 扩容预拉只在新节点补齐原始引用，不更改集群部署策略。

> **流水线预设节点的默认镜像也指向 Harbor**（`k8score.pipeline.PipelineBaseImages`）。
> 涉及：git 克隆（`alpine/git`）、构建并推送（`quay.io/buildah/stable`）、四个构建节点的默认
> （maven / golang / node / python）以及 Java/Go/Node 的预设 —— node 的预设与节点默认 tag 不同
> （`node:20` vs `node:20-alpine`），两个都得搬；go 已经统一到 `golang:1.23-alpine`。
>
> 这些是**写死的 Harbor 地址**，渲染期不做任何改写：用户改了镜像就用他填的那个（镜像框带候选补全，
> 候选来自**镜像仓库连接**，与工作负载的镜像框是同一套 `useImageSuggest`），不会被强行改回 Harbor。
> 换镜像仓库地址只需改 `PipelineBaseImages` 一处。

### 3.3 不受这层改写管的地方

| 位置 | 原因 | 处理 |
|---|---|---|
| **平台自身镜像** | 由平台构建流程生成 | 见 §7 |
| **Harbor 自己**（`docker.io/goharbor/*`） | 它就是仓库本身，自举拉不到自己 | 永远走官方 |
| **calico 的运行期镜像**（`Installation` → `ImageSet`） | chart 里没有这些镜像，operator 运行时才拼出来；改前缀会让 calico-node/typha 滚动，单节点集群 CNI 一断就装不完 | 固定走上游 quay.io；离线交付另做方案 |

> **CNPG 的 PG 实例镜像、Milvus 的内置 etcd 曾经也在这张表里**（用 operator 自带的默认值）。
> 2026-11-17 起两者都在适配器里**显式钉版本**：`PostgresqlMiddlewareAdapter.POSTGRES_IMAGE`
> （`ghcr.io/cloudnative-pg/postgresql:18.2`）、`MilvusMiddlewareAdapter.ETCD_REPOSITORY/ETCD_TAG`
> （`docker.io/bitnamilegacy/etcd:3.5.21-debian-12-r6`）。改这两个常量要同步 `IMAGES` 表。

### 3.4 首次同步与核对

1. 确认常规项目允许公开读后，执行 `python3 scripts/harbor-replication.py --all --trigger`。可加 `--sequential` 等待每条规则结束。
2. 用 `--status` 检查执行结果，再到各上游同名项目核对仓库路径与标签。提交复制任务成功不代表所有镜像已可拉取。
3. 对照组件页的镜像清单与实际渲染结果。GPU Operator 和扩容预拉的 Calico 另用对应模式的 `--verify` 检查。

### 3.5 不想用复制规则

也可以 `docker pull` → `docker tag` → `docker push` 到 `harbor.ackcp.cloud/<上游主机>/<仓库>`，
脚本化时注意路径里**保留上游主机名**（`docker.io` 也要带上，`library/` 单段仓库要补全）。

### 3.6 出网代理（节点够不到上游时必配）

复制和漏洞扫描都是 **Harbor 在集群里**发起的。内网通常够不到 docker.io，表现是创建
registry endpoint 时直接报 `the registry is unhealthy`。

在组件页重放 Harbor 时填「出网代理」（`http://<代理地址>:<端口>`），平台会把它写进 chart 的
`proxy.httpProxy / httpsProxy / noProxy`，作用于 `core`、`jobservice`、`trivy` 三个组件。
`noProxy` 留空时平台自动补一份「集群内 + 内网」，否则 Harbor 连自己的 DB/Redis 也会走代理。

> 代理挂在你自己的工作站上时：工作站关机/休眠，复制就会失败；正式环境建议放到常开的机器上。
> 另外注意 —— 配了代理之后 Harbor 拉上游不再依赖节点直连，但**节点拉 Harbor 本身**仍然走内网，
> 不受影响。

### 3.7 磁盘：优先挑小的镜像（2026-11-05）

Harbor 的复制规则**没有平台过滤**：一个 tag 对应多平台 index 时，它会把**所有平台**的 manifest
和 blob 一起搬过来 —— **包括 Windows**。所以「这镜像多大」不能只看你拉的那一份。

实测 `eclipse-temurin:21-jre`（逐平台累加 `/v2/.../manifests/21-jre` 的层大小）：

| 平台 | 压缩后 |
|---|---|
| **linux/amd64** | **110 MB** ← 构建实际只拉这一份 |
| linux/arm64 | 108 MB |
| linux/ppc64le | 117 MB |
| linux/s390x | 107 MB |
| **windows/amd64 × 2** | **2362 MB + 2204 MB** |
| **Harbor 里合计** | **约 5.0 GB** |

构建只用到 110MB，Harbor 却存了 5GB —— **96% 是那份用不上的 Windows 镜像**。

#### 选镜像的三条规矩

1. **能选 alpine / slim / distroless 就选**。这类变体通常只发 Linux 平台，Harbor 的占用直接掉一个数量级。
   对**平台自身镜像的基础镜像**（见 §7）和内置 chart 里的镜像同样适用。
2. **复制前先量一下**，别等搬完 5GB 才发现。下面这段只读、等价于 `docker pull` 的第一步：
   ```bash
   python3 - <<'PY'
   import json, urllib.request
   REG = 'https://harbor.ackcp.cloud/v2/docker.io/library/eclipse-temurin'   # 换成目标
   TAG = '21-jre'
   def m(p, a):
       return json.load(urllib.request.urlopen(
           urllib.request.Request(REG + p, headers={'Accept': a}), timeout=60))
   idx = m('/manifests/' + TAG, 'application/vnd.oci.image.index.v1+json')
   tot = 0
   for x in idx['manifests']:
       pf = x.get('platform') or {}
       if pf.get('architecture') in (None, 'unknown'):
           continue                                    # attestation，忽略
       layers = m('/manifests/' + x['digest'],
                  'application/vnd.oci.image.manifest.v1+json,'
                  'application/vnd.docker.distribution.manifest.v2+json')['layers']
       s = sum(l['size'] for l in layers); tot += s
       print(f"{pf.get('os')}/{pf.get('architecture')}: {s/1048576:.0f} MB")
   print(f"合计 {tot/1048576:.0f} MB")
   PY
   ```
   私有仓库需要先取 token（`GET /service/token?service=harbor-registry&scope=repository:<repo>:pull`）。
3. **别为了省空间去删 index 的子 manifest**。删掉 Windows 那两份会让 index 指向不存在的 manifest，
   `docker pull` 反而可能出错。真要回收就删整个 repository，改用一个更小的 tag 重新复制。


## 4. 平台配置

| 配置 | 位置 | 说明 |
|---|---|---|
| `platform.image-registry.host` | platform-api `application.yaml` / 环境变量 | 默认镜像仓库（一般留空：平台先取本集群、再取管理集群的 Harbor 安装记录） |
| `platform.image-registry.project` | 同上 | **默认留空** = 一上游一项目；填了会多一层前缀（`<harbor>/<project>/<上游主机>/…`），GPU 定向同步用相同的 `--gpu-project`。常规模式与 Calico 定向模式不读取此配置，使用额外前缀时需自行对齐路径 |
| `platform.image-registry.enabled` | 同上 | `false` = 全局关闭改写（回退开关） |
| `k8s_cluster.image_registry_host/project` | 集群设置 | 按集群覆盖（业务集群连不到平台 Harbor 时用） |

地址解析顺序：**集群列 → 本集群 Harbor 安装记录 → 管理集群（MANAGEMENT）上的 Harbor 安装记录 →
平台默认**；都没有 → 视为未配置，不改写。

第三项是给业务集群的：**业务集群装不了 Harbor**（Harbor 组件只在 MANAGEMENT 画像里有），
所以它的地址自动取管理集群那一个，不用手工填。手工填只在要指向**别的**仓库时才用。

## 5. 切换与回退

- 组件安装 / 中间件创建表单里的「镜像来源」：`PLATFORM`（默认）/ `OFFICIAL`。
- 切回官方：表单选 OFFICIAL 重放一次即可（**不需要**回滚代码）。
- 全局回退：`platform.image-registry.enabled=false`。
- Harbor 本身的镜像**永远走官方**（先有鸡还是先有蛋）：装 Harbor 组件时即使选了平台 Harbor 也不改写。

## 6. 常见问题

| 现象 | 原因 | 处理 |
|---|---|---|
| Pod `ImagePullBackOff` + `manifest unknown` | 镜像还没被复制到 Harbor | 按 §3 触发复制 |
| 建 registry endpoint 报 `the registry is unhealthy` | Harbor 自己够不到上游（典型是 docker.io） | 给 Harbor 配出网代理，见 §3.6 |
| Pod `x509: certificate signed by unknown authority` | Harbor 证书链不完整（缺中间证书） | 重新下发完整 PEM（`tls.crt` 含中间证书） |
| Pod `x509: certificate has expired` | Harbor 证书到期 | 按[证书轮换步骤](#registry-tls)核对线上证书和节点拉取 |
| `no such host: harbor.ackcp.cloud` | 节点解析不到该域名 | 内网 DNS / 节点 hosts 加记录（**containerd 用节点解析器，不是 CoreDNS**） |
| 装了组件但镜像仍走公网 | 该 chart 的 image 字段不在识别口径里 | 跑 `ChartImageRenderGuardTest`（本机有 helm 才会执行），它会渲染出具体是哪一份 chart 的哪个镜像还指向上游 |
| Harbor 里一个镜像占了好几 GB，是不是复制错了 | 不是。多平台 index 会**全量**搬，含 Windows | 构建只拉当前平台那一份（通常一两百 MB）。选镜像时优先小体积，见 §3.7 |
| 复制执行一直 `InProgress`、artifact 有子 manifest 但没有 tag | 同一个策略被并发触发了两次，两条执行互相抢推送锁 | 两条都 `Stopped` 后**重新触发一次**。停止执行的注意事项见 §3.0 |

## 7. 平台自身镜像

platform-api / k8s-server / platform-web / platform-auth 的 Deployment 不在本仓库里，平台只提供清单。
**顺序很重要**：先把这 4 个镜像推到 `platform/...`（平台自己的构建产物放 `platform` 项目），再改部署清单的 image 与
`imagePullSecrets`（若项目仍是私有）——否则 k8s-server 起不来，连"下发 Secret"的机会都没有。

**这四个镜像的 `FROM` 全部指向平台 Harbor**（`harbor.ackcp.cloud/docker.io/library/…`，2026-11-05 改），
构建期不再访问 Docker Hub。用到的两个基础镜像：

| 镜像 | 用在哪 | Harbor 里的体积 |
|---|---|---|
| `eclipse-temurin:21-jre` | platform-api / platform-auth / k8s-server | 约 5.0 GB（其中 4.5 GB 是 Windows，构建只拉 linux/amd64 的 110 MB） |
| `nginx:1.27-alpine` | platform-web | 161 MB（alpine 只发 Linux，没有这个问题） |

**换基础镜像时按 §3.7 先量体积**，并同步改 `scripts/harbor-replication.py` 的 `IMAGES` 表和 Dockerfile。
这两个镜像必须先复制进 Harbor 才能构建，否则 `FROM` 会直接拉取失败。

## 8. 改写覆盖到哪一层

镜像在 chart 里的写法并不统一，`ImageRewriter` 认这几种：

| 写法 | 例子 | 改写结果 |
|---|---|---|
| 整串 | `image: quay.io/opstree/redis:v7.0.15` | `image` 换成 Harbor 地址 |
| `registry + repository + tag` | `image: {registry: docker.io, repository: grafana/grafana}` | `registry = <harbor>/<project>`、`repository = docker.io/grafana/grafana` |
| `registry + image`（兄弟键） | tigera 的 `{registry: quay.io, image: tigera/operator}` | 两个键一起改，拼出来才是 Harbor 地址 |
| `imageRegistry + imageNamespace` | cert-manager | `imageRegistry = <harbor>/<project>`、`imageNamespace = quay.io/jetstack` |
| `defaultImageRegistry + defaultImageRepository` | Strimzi（operator 与 broker 都走它） | 同上 |
| `hub` | Istio 的 `global.hub` | **只加前缀**（见下），`hub` 后面 chart 还会拼 `/pilot:tag` |
| 模板里拼死的 | tekton 的 operator/webhook 镜像名 | 靠 `ChartImagePins` 的兜底表 |

另外几处容易遗漏的改写：

- **子 chart 也要改**：helm 只用父 values 覆盖子 chart 的默认值，父 values 里没写的镜像仍然来自
  `chart/charts/<sub>/values.yaml`。`ChartImageOverlay` 会遍历所有子 chart，按父 `Chart.yaml`
  依赖里的 `alias` 挂载（grafana / kube-state-metrics / node-exporter 就在这里）。
- **bitnami 系的镜像校验**：替换镜像后 chart 会拒绝渲染（`allowInsecureImages`），
  overlay 里会自动关掉这个开关。
- **`hub` 是路径前缀，不是完整镜像**：`docker.io/istio` 后面 chart 还要拼 `/pilot:1.31.3`。
  按完整镜像解析会把 `istio` 当成单段仓库、补出 `library/`，拼成
  `…/docker.io/library/istio/pilot:1.31.3` —— 这个路径 Harbor 里没有（2026-10-29 重建 Istio
  时真撞到，Pod `ImagePullBackOff`）。所以 `hub` 走 `ImageReference.parsePrefix`，不做 library 补全。

护栏是 `ChartImageRenderGuardTest`：对每份内置 chart 真跑一次 `helm template`（叠上 overlay），
断言渲染出来的每个 `image:` 都在 Harbor 上。它需要本机有 helm，没有则跳过——所以它在开发机/流水线
里跑才有意义，在容器里跑会静默跳过。

> **前缀通过 ≠ 路径存在。** 护栏只能证明「以 `harbor.ackcp.cloud/` 开头」，证明不了那个仓库真的
> 搬进来了 —— `docker.io/library/istio/pilot`（hub 被当完整镜像）和 seaweedfs 的双前缀都是这么漏的。
> 要真核对，把渲染清单落盘再跟 Harbor 比：
>
> ```bash
> IMAGE_GUARD_DUMP=D:/tmp/rendered-images.txt mvn -pl k8s-server -am test -Dtest=ChartImageRenderGuardTest
> ```
>
> 然后对文件里每一行取 `<项目>/<仓库>`（项目 = 第一段），逐个查 Harbor 的
> `/api/v2.0/projects/{项目}/repositories` 里有没有。

<a id="registry-connections"></a>

## 9. 凭据、仓库连接与租户拉取

### 9.1 保存和使用

| 环节 | 契约 | 回归检查 |
|---|---|---|
| 新建 | 手工凭据来源为 MANUAL，归属按调用身份确定。平台自动创建的 Harbor 凭据关联租户项目和机器人账号。 | 用平台和两个租户的账号分别回查列表。确认租户不能编辑其他租户或平台的连接。 |
| 编辑 | 认证字段由后端加密保存。修改描述时保留未提交的认证字段和授权开关。只有内部消费方能取到明文。 | 列表、详情、测试结果、错误和审计均不得回显口令。认证内容的指纹用于区分改密和改描述，随机密文本身不能用来比较。 |
| 使用 | 区分管理连接与在流水线使用连接的权限。使用平台连接需要显式授权。服务端按调用者身份复核连接可见性，不能根据请求中的目标租户直接放行。 | 对同一个连接分别验证候选、保存、预览与运行。停用或撤销授权后重新触发，应重新校验。 |
| 测试 | Git 探测使用仓库的 `info/refs?service=git-upload-pack`，检查智能协议响应，普通登录页返回 200 不代表仓库可用。仓库探测按连接类型选择协议和认证方式。 | 分别测试有效凭据、错误口令、匿名连接和不可达地址。将连通性错误与没有匹配仓库分开显示。 |

### 9.2 镜像补全和浏览

[RegistryTargetResolver](../../platform-api/src/main/java/com/coding/platformapi/registry/RegistryTargetResolver.java)解析输入。外部请求只能使用已配置连接的 endpoint。输入中的 host 用于筛选连接，不能用来拼接任意目标 URL。

- 有 host 时按完整边界匹配，带端口等更具体的 endpoint 优先。没有匹配时不向未知地址发请求。区分 `harbor.example/team/app` 和不含 host 的 `team/app`。
- 无 host 时并发查询可见连接，在总等待上限内合并结果，并显示来源连接名。单个连接超时或失败时仍保留其他候选，用户可以手动输入。主动浏览指定连接时则应显示错误。
- Harbor 按项目浏览仓库。Docker Hub 有独立的名称解析、认证和探测规则。增加仓库类型时，成套实现 `RegistryDialect` 的探测、补全、浏览和支持的认证方式，核对类型注册、分页、超时及跨租户缓存隔离。

### 9.3 项目同步与拉取凭据

[RegistryPullSecretService](../../platform-api/src/main/java/com/coding/platformapi/services/RegistryPullSecretService.java)按集群和租户汇总可用的 registry 凭据。同一 host 优先使用平台管理的机器人账号。平台只维护专用的 `platform-registry-pull` Secret，将其关联到业务命名空间的 default ServiceAccount。租户管理用的 ServiceAccount 位于另一个命名空间，不能直接赋给业务 Pod。

分配命名空间、轮换机器人或重新启用租户后，检查每个目标空间的同步结果。失败时按空间重试，核对项目归属、host、Secret 引用和新 Pod 拉取事件。使用自定义 ServiceAccount 的工作负载还要核查它自己的拉取配置。已有 Pod 或节点镜像缓存不能证明新凭据可用。

<a id="registry-tls"></a>

## 10. Harbor 证书轮换

续期由集群运维安排。平台安装时沿用既有 Secret 的场景，先确认名称、命名空间和证书覆盖的主机名。证书私钥不可进入操作快照、工单或日志。

1. 根据 DNS 服务商能力选择 cert-manager 的 DNS-01 签发，或由既有 ACME 客户端在续期钩子中更新 TLS Secret。确定由谁维护该 Secret，避免两个签发流程相互覆盖。
2. 核查新证书有效期、证书链和 SAN。使用相同域名与 SNI 访问实际入口，比较线上证书和 Secret 中证书的 SHA-256 指纹。只核对 Secret 会漏掉入口仍在提供旧证书的情况。
3. 若指纹不同，先确认 TLS 终止位置及挂载更新。入口不能热加载时，在维护窗口按实际部署滚动更新对应代理。外部负载均衡器终止 TLS 时应在该处换证。
4. 分别从平台验证 API、从新节点验证私有镜像拉取，并用测试项目验证推送。出现 `x509` 错误时先区分过期、主机名不匹配和信任链缺失。建议提前 14 天告警，在测试环境演练一次轮换。
