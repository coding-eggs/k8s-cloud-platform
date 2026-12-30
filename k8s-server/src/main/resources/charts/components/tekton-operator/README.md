# Tekton Operator（集群组件 `tekton`）

> **这是组件级 README（跨版本）**：平台怎么装、约定是什么、踩过哪些坑、加新版本要改哪里。
> 本次安装的 chart 版本与来源见版本目录：`<version>/README.md`（当前 `0.81.2/`）。

## 1. 概览

| 项 | 值 |
|---|---|
| 组件 code | `tekton` |
| 画像 | BUSINESS / MANAGEMENT |
| release / namespace | `platform-tekton-operator` / `tekton-operator`（首装分两步） |
| 探测判据 | `tekton-pipelines` Deployment `tektoncd/pipeline/controller-` |
| 平台功能 | `ci`（流水线 / 运行控制 / 构建缓存） |
| 工作负载 ns | `tekton-pipelines` |

## 2. 实锤（来自历史对话）

### 2.1 单遍安装的真实报错（用户贴的）

> `Release "platform-tekton-operator" does not exist. Installing it now. Error: unable to build
> kubernetes objects from release manifest: resource mapping not found for name: "config"
> namespace: "" from "": no matches for kind "TektonConfig" in version "operator.tekton.dev/v1alpha1"
> ensure CRDs are installed first`

在真集群上复现确认：

```
# 单遍：installCRDs=true + extraObjects(TektonConfig)
Error: unable to build kubernetes objects from release manifest ...
no matches for kind "TektonConfig" ... ensure CRDs are installed first

# 第一遍：installCRDs=true，不带 extraObjects
（渲染成功，无错误）
```

原因：Helm 在 **Build 阶段**就把整份 manifest 映射成对象（早于 apply），同一份 manifest 里
CRD 和 CR 并存时，映射 CR 那一刻 CRD 还没进集群。

### 2.2 webhook 服务名对不上（dry-run 发现）

operator 自己注册的 webhook 配置**硬编码** service `tekton-operator-webhook`（官方默认 release 名），
而平台 release 叫 `platform-tekton-operator`，chart 生成的是 `platform-tekton-operator-webhook`。
名字对不上 TektonConfig 一定过不了 admission；证书 DNS 也只签了 `platform-` 前缀的名字
（临时建同名 service 试过，TLS 直接校验失败）。修法：`fullnameOverride: tekton-operator`。

### 2.3 TektonConfig 没有资源默认值字段

0.81.2 的 TektonConfig CRD **没有** `spec.pipeline.default-container-resource-requirements`；
写到直属会被 SSA 严格校验拒绝。默认资源走
`spec.pipeline.options.configMaps['config-defaults'].data`。

### 2.4 构建缓存的 coschedule 前提

集群侧实测（`docs/development/cluster-prerequisites.md` §1.1）：`coschedule: workspaces` 下
一个 TaskRun 不允许挂两个 PVC workspace，构建缓存会一秒内失败。**2026-10-19 起 recipe 固定
`pipelineruns`**（此前误写 workspaces，已由单测钉住）。

## 3. 为什么是「一个 release 跑两遍」

| 遍 | release | 内容 | values |
|---|---|---|---|
| 1 | `platform-tekton-operator` | CRD + operator | `installCRDs=true`，**不含** `extraObjects` |
| 2 | `platform-tekton-operator` | CRD + operator + `TektonConfig` | `installCRDs=true` + `extraObjects` |

k8s-server 首装时顺序执行，第一步失败就停止。第二次启动 Helm 时已经能识别 TektonConfig。
已有成功版本时，编辑和升级都直接提交完整配置。重复执行第一步会让 Helm 移除现有的 TektonConfig。

## 4. 契约 values（🔒 不可改）

```yaml
installCRDs: true
fullnameOverride: tekton-operator
operator:
  autoInstallComponents: false
extraObjects: [ <TektonConfig> ]   # 仅第二遍
```

| 值 | 为什么 |
|---|---|
| `installCRDs: true` | 不开就没有 TektonConfig CRD |
| `fullnameOverride: tekton-operator` | 对齐 operator 硬编码的 webhook service 名（§2.2） |
| `operator.autoInstallComponents: false` | TektonConfig 由平台下发；不关会两边抢同一个 config |

`TektonConfig`：

```yaml
apiVersion: operator.tekton.dev/v1alpha1
kind: TektonConfig
metadata: { name: config }
spec:
  profile: "${tekton.profile}"          # 表单：lite / basic / all，默认 all
  targetNamespace: tekton-pipelines
  pipeline:
    coschedule: pipelineruns            # 构建缓存硬前提（2026-10-19 修正）
    options:
      configMaps:
        config-defaults:
          data:
            default-container-resource-requirements: |
              default: { requests: {cpu: 100m, memory: 128Mi}, limits: {cpu: 500m, memory: 512Mi} }
              prepare: ...
              place-scripts: ...
```

## 5. 安装表单

| 字段 | 可选值 | 默认 |
|---|---|---|
| profile | `lite` / `basic` / `all` | `all` |
| 镜像来源 | 平台 Harbor / 官方 | 以安装表单为准 |

空 = 上次成功值 → 再空 = `all`；其他值直接拒绝。`profile` 占位符不能解析为空，
否则装出的 Tekton 缺组件而 helm 显示成功。

### 使用平台 Harbor

先在仓库根目录执行同步，再发布包含新 Chart 的 k8s-server。打开 Tekton 组件，保持当前 profile，选择「平台 Harbor」并保存。已有安装无需卸载。切换影响之后新建的任务，已创建 Pod 的镜像地址保持原样。

在 PowerShell 中设置 `HARBOR_URL` 和 `HARBOR_ADMIN_PASSWORD`。以下命令适用于 Linux 节点和 `lite`。将 `lite` 换成安装表单的 `basic` 或 `all` 即可同步扩展组件。

```powershell
python .\scripts\harbor-replication.py --tekton --tekton-profile lite --trigger
python .\scripts\harbor-replication.py --tekton --tekton-profile lite --verify
```

有 Windows 容器任务时，两条命令都加 `--include-windows`。平台仓库配置了独立项目前缀时，两条命令都加 `--tekton-project 项目名`。

- 脚本只补缺失镜像。GHCR 标签由 Harbor 复制。BusyBox、Results PostgreSQL 和 Windows PowerShell 需要按摘要复制，缺失时脚本调用本机 Skopeo 或 Docker Buildx。仅跑通用 `--all` 不会复制这几项。
- [清单](0.81.2/chart/harbor-images.json)覆盖 Operator 管理的运行时镜像，包括流水线控制器传给 TaskRun 的 entrypoint、nop 和脚本辅助镜像。业务步骤自己指定的镜像仍由流水线配置决定。
- [Operator 通过环境变量改写组件镜像](https://github.com/tektoncd/operator/blob/v0.81.2/docs/AirGapImageConfiguration.md)。`TEKTON_REGISTRY_OVERRIDE` 仅传主机和可选端口，`IMAGE_*` 传完整地址。仓库主机变更会[触发已有 InstallerSet 更新](https://github.com/tektoncd/operator/blob/v0.81.2/pkg/reconciler/kubernetes/tektoninstallerset/client/check.go#L137-L172)。同一主机仅更换项目或标签时需核对实际下发的镜像。

## 6. 验证

```bash
helm -n tekton-operator list
kubectl -n tekton-operator get deploy
kubectl -n tekton-pipelines get deploy
kubectl -n tekton-pipelines get deploy tekton-pipelines-controller -o jsonpath='{.spec.template.spec.containers[0].args}'
kubectl get tektonconfig config -o yaml | grep -E 'profile|targetNamespace|coschedule'
kubectl -n tekton-pipelines get cm config-defaults -o jsonpath='{.data.default-container-resource-requirements}'
```

新运行一次带脚本的流水线，在任务 Pod 详情里核对初始化容器和结束步骤的镜像地址。使用平台 Harbor 时，控制器的 `-entrypoint-image`、`-nop-image`、`-shell-image` 也应包含对应的 Harbor 前缀。

## 7. 已知坑

1. **`no matches for kind TektonConfig`** —— 少了两阶段，或第一遍带了 `extraObjects`（§2.1）。
2. **webhook 拒绝 / service not found / TLS 校验失败** —— `fullnameOverride` 丢失（§2.2）。
3. **TektonConfig 反复被改回** —— `operator.autoInstallComponents=true`。
4. **TaskRun 秒失败、无 Pod** —— 命名空间有配额且缺 `default-container-resource-requirements`。
5. **SSA 拒绝未知字段** —— 资源默认值写到了 `spec.pipeline` 直属（§2.3）。
6. **带缓存的运行一秒内失败** —— `coschedule` 不是 `pipelineruns`（§2.4）。
7. **升级后 TektonConfig 不生效** —— 两遍版本不一致；两处 `ReleaseSpec` 必须同版本。

## 8. 新增版本

1. 从 Tekton Operator release 资产拉新 chart；
2. 入库 + `provenance.yaml` + 复制本 README；
3. `TEKTON_RELEASES` 里 **两条 ReleaseSpec 一起换版本**；
4. 检查新版本 TektonConfig CRD 的字段路径与 profile 取值；
5. 检查 `coschedule` 合法值（每个版本可能不同）；
6. 非生产集群装一遍，跑一次带缓存的流水线；
7. 重建 k8s-server + platform-api。

## 9. 卸载

业务集群和管理集群均可在组件页预检。先核对所有租户的流水线、任务、运行记录和触发器。平台孤立删除受管的 `TektonConfig/config`，保留 `tekton-pipelines` 命名空间，等 Operator 处理完成再卸载发布。两遍模板的 13 项 Operator CRD 均须保留。Operator 0.81.2 子组件的终结器仍可能删除空的流水线、触发器等业务 CRD。整个维护窗口需暂停新增任务和触发器。

旧发布必须先通过更新后的平台按原配置升级，确认 Helm 当前清单和线上 CRD 均有 `helm.sh/resource-policy: keep`。只给线上对象补注解无法防止旧发布删除 CRD。操作边界和失败处理见[组件卸载专项](../../../../../../../docs/development/backend-review-r17.md#r17-06-其他组件逐项评估)。
