import type { NativeSpec } from '../types'

export interface NativeForm {
  group: string
  version: string
  resource: string
  operations: string[]
  expression: string
  message: string
  failurePolicy: string
  policyName: string
  actions: string[]
  namespace: string
}

export function formSpec(form: NativeForm, binding: boolean): NativeSpec {
  if (binding) {
    // namespaceSelector 单独使用时无法排除集群级资源。
    return {
      policyName: form.policyName,
      validationActions: [...form.actions],
      matchResources: {
        namespaceSelector: { matchLabels: { 'kubernetes.io/metadata.name': form.namespace.trim() } },
        resourceRules: [{ apiGroups: ['*'], apiVersions: ['*'], resources: ['*/*'], operations: ['*'], scope: 'Namespaced' }],
      },
    }
  }
  return {
    failurePolicy: form.failurePolicy,
    matchConstraints: { resourceRules: [{
      apiGroups: [form.group.trim()], apiVersions: [form.version.trim()], resources: [form.resource.trim()],
      operations: [...form.operations], scope: 'Namespaced',
    }] },
    validations: [{ expression: form.expression.trim(), ...(form.message.trim() ? { message: form.message.trim() } : {}) }],
  }
}

export function validateSpec(spec: NativeSpec, binding: boolean) {
  if (!spec || Array.isArray(spec) || typeof spec !== 'object') return '请填写 spec JSON 对象'
  if (binding) {
    if (!spec.policyName) return '请选择关联策略'
    const actions = spec.validationActions
    if (!Array.isArray(actions) || !actions.length) return '请至少选择一个校验失败动作'
    if (actions.includes('Deny') && actions.includes('Warn')) return 'Deny 和 Warn 不能同时启用'
  }
  return ''
}
