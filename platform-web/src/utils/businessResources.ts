/** 第三个参数仅供应用表单传入，独立工作负载继续使用平台视图的代管权限。 */
export function restrictedVolumeMessage(type: string, canManage: boolean, canUseAppHostPath?: boolean): string {
  if (type === 'hostPath' && canUseAppHostPath !== undefined) {
    return canUseAppHostPath ? '' : '仅平台管理员可在应用中挂载宿主机目录。请改用 PVC，或移除该卷及对应挂载点。'
  }
  if (canManage || !['hostPath', 'nfs', 'csi'].includes(type)) return ''
  const name = type === 'nfs' ? '直接挂载 NFS' : type === 'csi' ? 'CSI 内联卷' : '宿主机目录'
  return `${name}仅限平台管理员代管。请改用 PVC，或移除该卷及对应挂载点。`
}

export function nodePortError(port: number | null | undefined, original?: number | null): string {
  if (port == null || port === original) return ''
  return Number.isInteger(port) && port >= 30000 && port <= 32767
    ? '' : '新增或更换的 NodePort 必须在 30000～32767 之间，也可留空由平台分配。'
}
