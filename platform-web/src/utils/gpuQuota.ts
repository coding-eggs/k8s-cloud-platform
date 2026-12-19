import type { GpuOption } from '../api/namespaceGpu'

type Spec = Pick<GpuOption, 'mode' | 'hard' | 'allocatable'>

export function canRequest(row?: Spec) {
  return row?.mode === 'DRA' && row.allocatable != null && row.allocatable > (row.hard ?? 0)
}

export function gpuLimitError(target: number | null | undefined, total: number | null | undefined) {
  if (target == null || !Number.isSafeInteger(target) || target < 0) return '请填写非负整数'
  if (target === 0) return ''
  if (total == null) return '无法确认集群可分配总量，请刷新后重试'
  return target > total ? `该规格最多可设置 ${total} 张` : ''
}

export function gpuRequestError(row: Spec | undefined, target: number | null | undefined, retry = false) {
  if (row?.mode !== 'DRA') return '该规格当前不可用，请检查设备和 DeviceClass 状态'
  // 执行重试可能只需确认已写入的配额，无需再次申请。
  if (retry && target != null && target === row.hard) return ''
  if (row.allocatable == null) return '无法确认集群可分配总量，请刷新后重试'
  const current = row.hard ?? 0
  if (current >= row.allocatable) return '当前上限已达到或超过集群可分配总量，无法扩容'
  if (target == null || !Number.isSafeInteger(target) || target <= current)
    return `请填写大于 ${current} 的整数`
  return gpuLimitError(target, row.allocatable)
}
