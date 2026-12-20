import type { K8sComponentStatus } from '../types.ts'

/** 只改变管理页文案，沿用后端的安装状态与功能门控。 */
export function replicaStatus(row: K8sComponentStatus): string {
  if (row.healthIssues?.some(i => i.category === 'STALE')) return '待重新探测'
  if (row.desired === 0) return '无就绪副本'
  if (row.desired != null && row.ready != null && row.ready >= row.desired) return '等待可用'
  if (row.ready != null && row.ready > 0 && row.desired != null && row.ready < row.desired) return '部分可用'
  return '未就绪'
}

export function healthSummary(row: K8sComponentStatus): string {
  const issues = row.healthIssues ?? []
  const labels = {
    OFFLINE: '节点离线', NODE: '节点未就绪', WORKLOAD: '组件异常', SCHEDULING: '调度失败',
    CONFIG: '部署配置', PENDING: '等待就绪', UNKNOWN: '原因待确认', STALE: '',
  }
  const reasons = new Set(issues.map(issue => labels[issue.category]).filter(Boolean))
  return [replicaStatus(row), ...reasons].join(' · ')
}
