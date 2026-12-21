# GPU 整卡管理设计

## 产品边界

平台只提供 Kubernetes 动态资源分配（DRA）。租户按具体型号、单卡显存档位和张数申请配额。每个 Pod 选择一种获批规格，可以申请多张，同一个 Pod 的卡必须能在同一节点分配。不同副本可以落到不同节点，显存不会自动合并。节点池仅用于复用同配置的验收结论。

原生 Linux 使用 NVIDIA 官方 DRA 驱动，平台 Harbor 模式的单卡 WSL2 使用同版本源码的兼容构建。两者都通过 gpu.nvidia.com、ResourceSlice、DeviceClass、ResourceQuota 和容器 limits 工作。当前只纳管节点本地独占整卡，排除共享设备、MIG、跨节点设备和按显存切分的请求。

## 一个规格如何生效

1. NVIDIA DRA 驱动发布 resource.k8s.io/v1 ResourceSlice。平台按驱动和设备池读取最新完整代次，按设备名去重。只发现 PCI 硬件或产品标签时显示待上报，不能据此申请整卡。
2. 平台从设备 productName 和 memory 容量生成规格。容量按 GiB 向上取整用于归档，同时保留测得的 MiB。型号归一化后的名称加显存后缀构成规格 ID。同型号不同档位分列，同一节点可供给多种规格。
3. 审批或代表节点验收时，平台按 ID 创建集群级 DeviceClass。CEL 匹配驱动、整卡类型、原始产品名称和显存区间。例如 32 档要求大于 31 GiB 且不超过 32 GiB。已有同名对象必须由平台管理且选择条件一致。冲突时停止写入。
4. 平台按当前命名空间 UID 和配额修订号更新专用 ResourceQuota。一个对象管理该空间下所有已批规格。Kubernetes 确认 status.hard 和 status.used 后，页面显示生效、已用和剩余。供给暂时消失则保留授权并标记不可用。添加节点不改配额。
5. 工作负载和应用读取生效规格。平台校验所选规格、正整数张数以及显式 request 与 limit 是否相等。工作负载按普通容器和初始化容器的有效需求计算每个 Pod 的张数，再乘以副本数核对配额上限。应用按同一命名空间与规格合计声明的副本需求。租户自己的亲和性和选择器继续生效。平台添加 GPU 污点容忍，并禁止直接指定 nodeName 绕过调度。
6. Kubernetes 根据容器请求自动创建 ResourceClaim，由调度器匹配节点和设备，kubelet 通过 DRA 驱动和 CDI 注入设备。Pod 结束或删除后由 Kubernetes 回收，用量和物理设备释放可有短暂延迟。

## 同一个 DeviceClass 的两个键

以下以 nvidia-geforce-rtx-5090-d-32gb 为例。实际 ID 从规格目录读取。

```yaml
# ResourceQuota.spec
hard:
  requests.deviceclass.resource.kubernetes.io/nvidia-geforce-rtx-5090-d-32gb: "2"
```

```yaml
# Pod.spec.containers[] 中的主容器
resources:
  limits:
    deviceclass.resource.kubernetes.io/nvidia-geforce-rtx-5090-d-32gb: "1"
```

两个副本最多占两张。额度允许创建 Pod 时，若没有符合用户亲和性的空闲节点，Pod 仍可能 Pending。若配额不足，直接创建 Pod 会收到拒绝，控制器创建副本的失败原因在事件中查看。单卡满额发布需要考虑滚动升级时新旧副本的并发需求。

## 职责与可观测性

| 位置 | 负责的内容 |
| --- | --- |
| 集群组件 | 检查 API、运行时、所有权和冲突。按固定 GPUCluster 配方安装或升级，或记录外部 DRA 能力 |
| 节点管理 | 展示硬件、上报规格、供给节点、实测显存、可调度总量和估算剩余。CUDA 验收与厂商支持矩阵分开展示 |
| 命名空间与审批 | 复用命名空间申请、扩容和审批流程，允许同时申请多个规格。每行独立设置张数 |
| 工作负载与应用 | 读取授权、生成资源键、保留调度要求、预览节点和提示发布失败原因 |
| Kubernetes | 负责并发配额判定、设备申请、分配和释放 |

调度预览根据节点状态、用户选择器、亲和性、污点与已观察到的请求估算。预览不会锁定设备。申请或提高配额时，单个命名空间的单项上限不能超过集群该规格的可分配总量。不同命名空间获批额度的总和可以超过物理库存。实际用量以目标集群 ResourceQuota 为准。

平台只为已批准的规格生成请求。ResourceQuota 只限制列出的键，不能阻止具有集群直写权限的人使用未列出的键或直接创建 Claim。当前设计依赖租户使用平台发布入口。若开放直接写入 Kubernetes 的权限，需要另行设计权限边界。

## 相关文档

- [组件安装与节点准备](../../../k8s-server/src/main/resources/charts/components/gpu-operator/README.md)
- [实施与验收](../plans/2026-12-10-nvidia-gpu-management.md)
- [Kubernetes DRA](https://kubernetes.io/docs/concepts/scheduling-eviction/dynamic-resource-allocation/)
- [NVIDIA GPU Operator 26.7 DRA](https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/26.7/dra-intro-install.html)
