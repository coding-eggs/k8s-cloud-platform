# tekton-operator chart 0.81.2（app v0.81.2，Tekton Pipelines 1.15.x）

- 来源：Tekton Operator 0.81.2 release 资产里的 Helm chart（`tekton-operator-0.81.2.tgz`）
- 拉取日期为 2026-10-17。平台在官方 Chart 上增加了运行时镜像前缀和[镜像清单](chart/harbor-images.json)。
- 选择平台 Harbor 时，Operator 和运行时组件都走平台仓库。选择官方源时保留上游默认行为。同步和验证步骤见[组件说明](../README.md#5-安装表单)。
- 本版本注意：
  - profile 值只有 `lite` / `basic` / `all`，通过占位符 `${tekton.profile}` 落进平台下发的 `TektonConfig`；
  - 首装时第一遍装 CRD 和 Operator，第二遍带上 `extraObjects: [TektonConfig]`。已有成功版本时直接应用完整配置，保留现有 TektonConfig。
  - `operator.autoInstallComponents: false`：TektonConfig 由平台下发，不让 operator 自己装（否则两边抢）；
  - **`fullnameOverride: tekton-operator` 必须写**：operator 注册的 webhook 配置硬编码 service
    `tekton-operator-webhook`，release 名带 `platform-` 前缀时不覆盖会 `service not found`，
    TektonConfig 被 webhook 拒（2026-10-18 实装踩到）；
  - 1.15.x 的 values 名是 `pipelineruns`（不是 `pipeline`），改调度/缓存时要对。

组件级约定、坑与加版本流程见上一级 `../README.md`。
