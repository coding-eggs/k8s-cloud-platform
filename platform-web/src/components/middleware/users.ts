// Kafka 是否可创建或重置账号由后端检查实际的 SCRAM 监听。只有 Milvus 使用创建表单的鉴权开关。
const USER_CODES = ['mysql', 'postgresql', 'redis', 'rabbitmq', 'elasticsearch', 'kafka']

export function supportsUserManagement(code?: string, authEnabled?: boolean): boolean {
  if (code === 'milvus') return authEnabled === true
  return !!code && USER_CODES.includes(code)
}
