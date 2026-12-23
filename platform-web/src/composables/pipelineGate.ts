import type { PipelineCapability } from '@/types'

/** 列表与运行弹窗共用。只有服务端明确允许时，才把组件降级信息作为可继续执行的提示。 */
export function pipelineGate(capability?: PipelineCapability | null) {
  if (capability?.available === true) {
    return { issue: '', warning: capability.warning?.trim() || '' }
  }
  return { issue: capability?.reason || '无法确认流水线运行条件，请重新探测', warning: '' }
}
