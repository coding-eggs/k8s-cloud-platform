import type { VolumeDef, VolumeMount } from '../types/workload'
import type { MountableCertificate } from '../api/certificates'

export interface TlsMountTarget {
  label: string
  mounts?: VolumeMount[] | null
  /** 应用自动生成的持久化卷、配置文件及文件日志挂载。 */
  reservedPaths?: string[]
}

export interface TlsMountChange {
  index: number
  /** 复用已有整卷时不重复添加卷定义。 */
  volume?: VolumeDef
  mount: VolumeMount
}

export function usableCertificate(cert: Pick<MountableCertificate, 'ready' | 'secretName'>): boolean {
  return cert.ready && !!cert.secretName?.trim()
}

function pathError(path: string, target: TlsMountTarget): string {
  if (!path.startsWith('/') || path === '/' || path.length > 255) return '请填写容器内的绝对目录，不能为根目录，最多 255 个字符'
  if (path.slice(1).split('/').some(p => p === '.' || p === '..' || !/^[A-Za-z0-9._@+=,-]+$/.test(p))) {
    return '目录各段仅允许字母、数字和 . _ - @ + = ,，不能包含空段、. 或 ..'
  }
  const occupied = [...(target.mounts ?? []).map(m => m.mountPath), ...(target.reservedPaths ?? [])]
  for (const original of occupied) {
    if (!original?.trim()) continue
    const other = original.trim().replace(/\/+$/, '')
    if (other === path || other.startsWith(path + '/') || path.startsWith(other + '/')) {
      return '与已有挂载路径「' + original + '」冲突，请选择其他目录'
    }
  }
  return ''
}

function uniqueName(secretName: string, used: Set<string>): string {
  const base = 'tls-' + secretName.replace(/\./g, '-')
  for (let i = 1; ; i++) {
    const suffix = i === 1 ? '' : '-' + i
    const name = base.slice(0, 63 - suffix.length).replace(/-+$/, '') + suffix
    if (!used.has(name)) return name
  }
}

/** 生成预览时不修改表单。只读挂载完整目录，允许 Secret 更新。 */
export function planTlsMount(
  cert: Pick<MountableCertificate, 'ready' | 'secretName'>,
  path: string,
  index: number,
  targets: TlsMountTarget[],
  volumes: VolumeDef[] = [],
  reservedNames: string[] = [],
): TlsMountChange | string {
  const target = targets[index]
  if (!target) return '请选择目标容器'
  if (!usableCertificate(cert)) return '证书尚未就绪或缺少 Secret 名称'
  const mountPath = path.trim()
  const problem = pathError(mountPath, target)
  if (problem) return problem

  const reserved = new Set(reservedNames.map(n => (n ?? '').trim()))
  const names = volumes.map(v => (v.name ?? '').trim())
  const existing = volumes.find(v => v.type === 'secret' && v.secret?.secretName === cert.secretName
    && !v.secret.items?.length && /^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$/.test(v.name)
    && !reserved.has(v.name) && names.indexOf(v.name) === names.lastIndexOf(v.name))
  if (existing) return { index, mount: { name: existing.name, mountPath, readOnly: true } }

  // 其他容器可能已手填挂载引用但还没建卷，不能让这些引用意外挂到新证书。
  const references = targets.flatMap(t => (t.mounts ?? []).map(m => (m.name ?? '').trim()))
  const name = uniqueName(cert.secretName, new Set([...names, ...reserved, ...references]))
  return {
    index,
    volume: { name, type: 'secret', secret: { secretName: cert.secretName } },
    mount: { name, mountPath, readOnly: true },
  }
}
