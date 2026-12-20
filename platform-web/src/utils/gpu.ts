import type { GpuValidation, GpuValidationStatus } from '../types'

const states: Record<string, string> = {
  PENDING: '等待识别 GPU', DISCOVERED: '已发现，等待 DRA 驱动上报', REPORTED: '资源已上报',
  WHOLE: '整卡', UNKNOWN: '未知',
  OPERATOR: 'GPU Operator', EXTERNAL: '宿主机或云厂商', CONFLICT: '维护方信息不一致',
  NOT_DEPLOYED: '未由 Operator 安装', NOT_RUN: '未执行', PASSED: '通过', FAILED: '失败',
  NO_SAMPLE: '暂无显存监控数据', UNAVAILABLE: '监控暂不可用', SAMPLED: '已采样',
}
export function gpuState(value: string): string {
  return states[value] ?? value
}

// 验收记录和发布选项使用两套状态码，页面统一显示同一含义。
const support: Record<string, string> = {
  SUPPORTED: '已列入支持列表', NOT_LISTED: '未列入支持列表', UNKNOWN: '暂无法确认',
  LISTED: '已列入支持列表', UNLISTED: '未列入支持列表',
}
const validationLabels: Record<GpuValidationStatus, string> = {
  PENDING: '等待验收', WAITING: '等待空闲 GPU', RUNNING: '验收中',
  PASSED: '通过', FAILED: '计算未通过', BLOCKED: '未能完成验收',
}
export function gpuSupportLabel(value: string): string {
  return support[value] ?? '暂无法确认'
}
export function gpuValidationLabel(value: string): string {
  return validationLabels[value as GpuValidationStatus] ?? '未知'
}

type Scope = Pick<GpuValidation, 'scope' | 'nodes'>
export function validationScope(row: Scope): string {
  if (row.scope === 'POOL' && row.nodes.length > 1) {
    return '同池 ' + row.nodes.length + ' 台配置相同，抽测 1 台'
  }
  return '单节点验收'
}

export function validationMessage(row: Pick<GpuValidation, 'message'>): string {
  // 兼容历史记录，保留附加的故障原因和清理提示。
  return (row.message || '')
    .replace('代表节点的实际设备已完成 CUDA 运算并通过数值校验', 'GPU 已完成 CUDA 计算，结果正确。')
    .replace('已选择代表节点，等待调度验收 Job', '已选定测试节点，等待调度验收任务。')
    .replace('代表节点不再可用，等待重新选点', '原测试节点已不可用，正在重新选择节点。')
    .replace('代表节点配置变化或计算证据不完整', '测试节点的配置发生变化，或缺少完整的计算结果。')
    .replace('代表节点', '测试节点')
    .replace('。；', '。')
}
