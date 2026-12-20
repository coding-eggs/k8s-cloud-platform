const labels: Record<string, string> = {
  CREATE: '控制器创建失败',
  SCHEDULING: '调度',
  RUNTIME: 'Pod 启动与运行',
  OBJECT: '对象事件',
}
export function eventStage(stage?: string) {
  return labels[stage ?? ''] ?? '对象事件'
}
