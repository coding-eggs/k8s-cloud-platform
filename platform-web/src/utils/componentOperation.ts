import type { K8sComponentOperation } from '../types.ts'

/** 请求发出前的本地校验失败，需要由组件页提示。 */
export class ComponentInputError extends Error {}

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
  if (op.status === 'SUCCESS') {
    return { type: 'success', message: note ? `操作完成。${note}` : '操作完成，正在刷新探测…' }
  }
  return {
    type: op.status === 'FAILED' ? 'error' : 'warning',
    message: `${note || (op.status === 'FAILED' ? '操作失败' : '操作未完成')}（可在组件列表的「上次操作」查看详情）`,
  }
}
