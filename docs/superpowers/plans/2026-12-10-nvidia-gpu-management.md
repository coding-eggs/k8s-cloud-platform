# DRA 整卡实施与验收

## 1. 发布准备

- 核对 Kubernetes 1.36+，控制面与 GPU 节点 kubelet 支持 DRAExtendedResource，resource.k8s.io/v1 提供 deviceclasses、resourceslices 和 resourceclaims。确认节点运行时开启 CDI。参见[组件安装说明](../../../k8s-server/src/main/resources/charts/components/gpu-operator/README.md)。
- 同步[锁定的 GPU 镜像](../../development/image-registry.md#同步-nvidia-gpu-operator)。准备 CUDA 验收镜像并确认节点可拉取。单卡 WSL2 使用[平台 Harbor 兼容镜像](../../../tools/wsl-dra/official/README.md)，通过 NFD 区分插件。
- 平台 API、k8s-server、platform-web 一起发布，重新构建依赖的 common、core 及数据模块。新环境应用仓库的权限、命名空间申请字段和 CUDA 验收脚本。DRA 配额和用量存在目标集群，不建平台用量表。

### 已部署过测试版本的环境

发布前只读检查各集群遗留的专用回调，尤其检查原测试命名空间。确认归属并备份后，在维护窗口撤掉专用注册，再下线对应服务路径。残留的失败关闭规则可能阻断 Pod 创建。共享网关、证书、通用网络策略和其他组件的 Webhook 保持原状。代码更新不会清理线上对象或删除已有数据库表。

```bash
kubectl get validatingwebhookconfigurations -l app.kubernetes.io/managed-by=platform-gpu-quota
kubectl get clusterpolicies.nvidia.com
kubectl get gpuclusters.nvidia.com
kubectl api-resources --api-group=resource.k8s.io
```

未安装相应 CRD 时对应的查询会报告找不到资源类型。若存在 ClusterPolicy，按 NVIDIA 的限制选择全新集群安装 GPUCluster。不要在同一张卡上同时发布两个分配入口。

## 2. 发布设备与确认目录

1. 在集群组件选择 NVIDIA GPU Operator，先探测，再确认驱动、NFD 和镜像来源。已有外部 DRA 驱动时记录复用。
2. 查看节点的 ResourceSlice，核对 driver、nodeName、pool.generation、resourceSliceCount 和设备的 productName、memory。节点管理中核对型号、显存、可用张数。
3. 查看节点池 CUDA 验收的代表节点、镜像、输出与结论。信息不足时按单节点验收。厂商未列出的消费卡只有通过实测才能作为已验证样本。

```bash
kubectl get resourceslices -o custom-columns='NAME:.metadata.name,DRIVER:.spec.driver,NODE:.spec.nodeName,GEN:.spec.pool.generation'
kubectl get deviceclasses
kubectl get jobs,pods -n platform-gpu-validation -o wide
```

## 3. 额度与发布

1. 租户按规格提交申请。管理员审批后核对 DeviceClass 及目标空间 platform-gpu-spec-quota。使用量由集群返回。批准两种规格时检查两行各自的上限、已用和剩余。
2. 从工作负载、应用各发布一个申请 1 张的单副本服务。检查容器 limits 与所选规格一致。检查带有自定义亲和性的 Pod 模板和主、灰度版本。如果 Pod 始终 Pending，查看 DeviceClass、设备供给和调度事件。
3. 在隔离空间把一个规格额度设为 1。保持第一个 Pod 运行，申请第二个同规格 Pod，确认收到 exceeded quota。待第一个成功退出、异常退出或运行中删除后，分别确认自动 Claim 消失、用量回到 0，并可再次申请。
4. 用不匹配的节点选择器验证预览和 FailedScheduling 事件。再加入相同规格的节点，确认原审批仍有效。移除最后一个供给节点时额度应保留，重新发现设备后再次核对。
5. 回收测试应用和验收对象前确认所有者和命名空间。修改配额只改变后续可申请额度，不驱逐已运行的业务。

```bash
NS=demo
kubectl -n "$NS" describe resourcequota platform-gpu-spec-quota
kubectl -n "$NS" get resourceclaims,pods -o wide
kubectl -n "$NS" get events --sort-by=.metadata.creationTimestamp
```

[设计与字段示例](../specs/2026-12-10-nvidia-gpu-management-design.md) · [验收范围](2026-12-17-gpu-architecture-remediation.md)
