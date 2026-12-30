import type { AppCopyItem, K8sSecret } from '../types'

type SecretUse = 'env' | 'workloadEnvKey' | 'file' | 'pull' | 'gateway'

/** 自建凭据可用于环境变量和挂载。托管凭据只保留各自用途，不能按 Kubernetes 类型推断归属。 */
export function canUseSecret({ purpose }: Pick<K8sSecret, 'purpose'>, use: SecretUse): boolean {
  if (use === 'pull') return purpose === 'PULL' || purpose === 'USER_PULL'
  if (use === 'gateway') return purpose === 'TLS' || purpose === 'USER_TLS'
  if (purpose === 'TLS') return use === 'file'
  if (purpose === 'DEPENDENCY') return use === 'workloadEnvKey'
  return purpose === 'GENERAL' || purpose === 'REFERENCE' || purpose === 'USER_TLS' || purpose === 'USER_PULL'
}

/** 整组环境变量、指定键、文件挂载和镜像拉取共用同一份命名空间列表。 */
export function workloadSecretOptions(rows: Pick<K8sSecret, 'name' | 'purpose'>[]) {
  const names = (use: SecretUse) => rows.filter(s => canUseSecret(s, use)).map(s => s.name)
  return { secrets: names('env'), keySecrets: names('workloadEnvKey'), fileSecrets: names('file'), pullSecrets: names('pull').sort() }
}

/** 复制清单中环境变量和卷的 kind 都是 SECRET，按原字段路径区分引用方式。 */
export function copySecretUse(item: Pick<AppCopyItem, 'kind' | 'path'>): SecretUse {
  if (item.kind === 'IMAGE_PULL_SECRET') return 'pull'
  return item.path.startsWith('env[') ? 'env' : 'file'
}

export function protectedSecret({ name, purpose }: Pick<K8sSecret, 'purpose' | 'name'>): boolean {
  return name === 'platform-registry-pull'
    || (purpose !== 'GENERAL' && purpose !== 'USER_TLS' && purpose !== 'USER_PULL')
}
