import type { K8sComponentOperation, K8sComponentUninstallPreview } from '../types.ts'

/** 请求发出前的本地校验失败，需要由组件页提示。 */
export class ComponentInputError extends Error {}

/** 所有展示字段和确认版本都已经核对过的预检结果。 */
export type UninstallConfirmation = K8sComponentUninstallPreview & {
  clusterName: string
  impact: string
  retained: string
  confirmRelease: string
  revision: string
}

/** 预检和弹窗都可能跨越路由或权限变化，任一时刻不再满足条件都要重新开始。 */
export async function confirmComponentUninstall(
  clusterId: string,
  code: string,
  isCurrent: () => boolean,
  inspect: (clusterId: string, code: string) => Promise<K8sComponentUninstallPreview>,
  prompt: (preview: UninstallConfirmation) => Promise<string>,
): Promise<{ confirmRelease: string; uninstallRevision: string }> {
  const checkContext = () => {
    if (!isCurrent()) throw new ComponentInputError('集群或操作权限已变化，请重新预检')
  }
  checkContext()
  const preview = await inspect(clusterId, code)
  checkContext()
  if (!preview || preview.clusterId !== clusterId || preview.componentCode !== code) {
    throw new ComponentInputError('卸载预检目标不符，请刷新后重试')
  }
  if (preview.blockReason) throw new ComponentInputError(preview.blockReason)
  const { clusterName, releases, impact, retained, confirmRelease, revision } = preview
  if (!clusterName?.trim() || !impact?.trim() || !retained?.trim() || !confirmRelease?.trim()
    || !revision || !/^[a-f0-9]{64}$/.test(revision) || !Array.isArray(releases)
    || releases[0]?.releaseName !== confirmRelease || releases.some(target =>
      !target?.releaseName || !target.namespace || !target.chartCode || !target.chartVersion)) {
    throw new ComponentInputError('卸载预检结果不完整，请刷新后重试')
  }
  const input = await prompt({ ...preview, clusterName, impact, retained, confirmRelease, revision })
  checkContext()
  if (input !== confirmRelease) throw new ComponentInputError('输入的发布名称不匹配，请重新确认')
  return { confirmRelease: input, uninstallRevision: revision }
}

// 与 ComponentInstallService 的过期阈值一致，覆盖 30 分钟的组件调用及前后置操作。
const WAIT_MINUTES = 35

/** 只控制页面等待时间。超时不代表后台操作失败，也不取消操作。 */
export async function pollComponentOperation(
  read: () => Promise<K8sComponentOperation>,
): Promise<K8sComponentOperation | null> {
  const deadline = Date.now() + WAIT_MINUTES * 60_000
  for (;;) {
    const op = await read()
    if (op && op.status !== 'PENDING' && op.status !== 'RUNNING') return op
    if (Date.now() >= deadline) return null
    await new Promise((resolve) => setTimeout(resolve, 2000))
  }
}

export function componentOperationNotice(op: K8sComponentOperation | null): {
  type: 'success' | 'warning' | 'error'
  message: string
} {
  if (!op) {
    return { type: 'warning', message: `已等待 ${WAIT_MINUTES} 分钟，尚未收到结果。请刷新组件列表，在「上次操作」中查看进度。` }
  }
  const note = op.message?.trim()
  if (op.action === 'UNINSTALL' && op.status === 'SUCCESS') {
    return note ? { type: 'warning', message: `卸载已完成，仍需核查。${note}` }
      : { type: 'success', message: '卸载完成，正在刷新探测…' }
  }
  if (op.status === 'PARTIAL') {
    return { type: 'warning', message: note || '仅部分发布已卸载，请核对操作明细后重新预检。' }
  }
  if (op.status === 'UNKNOWN') {
    return { type: 'warning', message: note || '操作结果未知，请先核对集群和发布状态。' }
  }
  if (op.status === 'SUCCESS') {
    return { type: 'success', message: note ? `操作完成。${note}` : '操作完成，正在刷新探测…' }
  }
  return {
    type: op.status === 'FAILED' ? 'error' : 'warning',
    message: `${note || (op.status === 'FAILED' ? '操作失败' : '操作未完成')}（可在组件列表的「上次操作」查看详情）`,
  }
}
