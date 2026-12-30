/** 第三个参数仅供应用表单兼容旧版 API 单独授予的 hostPath 资格。 */
export function restrictedVolumeMessage(type: string, canManage: boolean, canUseAppHostPath?: boolean): string {
  const allowed = type === 'hostPath' ? (canUseAppHostPath ?? canManage) : canManage
  if (allowed || !['hostPath', 'nfs', 'csi'].includes(type)) return ''
  const name = type === 'nfs' ? '直接挂载 NFS' : type === 'csi' ? 'CSI 内联卷' : '宿主机目录'
  return `${name}仅限平台管理员使用。请改用 PVC，或移除该卷及对应挂载点。`
}

export function nodePortError(port: number | null | undefined, original?: number | null): string {
  if (port == null || port === original) return ''
  return Number.isInteger(port) && port >= 30000 && port <= 32767
    ? '' : '新增或更换的 NodePort 必须在 30000～32767 之间，也可留空由平台分配。'
}
