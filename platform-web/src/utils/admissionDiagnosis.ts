import type { AdmissionWebhook } from '../types'

export interface AdmissionScope {
  clusterId?: string | null
  namespace?: string | null
}
export interface AdmissionIssue {
  kind: 'webhook' | 'policy' | 'quota' | 'limits' | 'security'
  title: string
  advice: string
  name?: string
  binding?: string
  service?: string
  resource?: string
  gpu?: { spec: string; requested: string; used: string; hard: string }
}

function gpuQuotaUsage(message: string) {
  // 事件可能列出多个资源。只组合同一规格、同一次拒绝的三个数值。
  const parts = message.split(/,\s*(?:requested|used|limited):\s*/i)
  if (parts.length < 4) return
  const read = (part: string) => new Map([...part.matchAll(
    /(?:^|[,\s])(?:requests\.)?deviceclass\.resource\.kubernetes\.io\/([a-z0-9.-]{1,253})=(\d+)(?=,|\s|$)/gi
  )].map(m => [m[1]!, m[2]!]))
  const used = read(parts[2]!), hard = read(parts[3]!)
  for (const [id, requested] of read(parts[1]!)) {
    if (!used.has(id) || !hard.has(id)) continue
    const spec = id.replace(/-(\d+)gb$/, ' · $1 GB').replace(/-/g, ' ').toUpperCase()
    return { spec, requested, used: used.get(id)!, hard: hard.get(id)! }
  }
}

// 仅提取诊断需要的标识。原始错误可能含有回调 URL、请求参数甚至请求体，不用于拼接链接。
function callbackService(text: string) {
  const host = text.match(/https:\/\/([a-z0-9-]+)\.([a-z0-9-]+)\.svc(?:[.:/"]|$)/i)
  return host ? host[2] + '/' + host[1] : undefined
}

function webhookProblem(text: string): [string, string] {
  if (/service ["'][\w.-]+["'] not found/i.test(text))
    return ['Webhook 回调 Service 缺失', '检查回调服务名称、命名空间及组件安装状态。组件已卸载时，请管理员核对残留的 Webhook 配置。']
  if (/no endpoints available for service|no ready endpoints/i.test(text))
    return ['Webhook 无可用端点', '检查 Service 选择器、EndpointSlice 和后端 Pod 的就绪状态。']
  if (/x509:|tls:|certificate (?:has expired|signed by|is not valid)/i.test(text))
    return ['Webhook 证书或 TLS 校验失败', '核对服务证书的有效期、回调主机名与证书 SAN，并确认 Webhook 的 caBundle 信任签发方。']
  if (/context deadline exceeded|timed? out|timeout/i.test(text))
    return ['Webhook 回调超时', '核对 API Server 到回调后端的网络路径、后端处理耗时和超时设置。']
  if (/connection refused|connection reset|no route to host|no such host/i.test(text))
    return ['Webhook 回调连接失败', '核对 DNS、监听端口、Service 转发及网络策略。']
  return ['Webhook 调用失败', '检查回调目标、网络连通性和后端日志。']
}

export function diagnoseAdmission(message?: string | null): AdmissionIssue | undefined {
  if (!message) return
  const text = message.slice(0, 16384).replace(/\\"/g, '"')
  const object = text.match(/\b(pods|deployments(?:\.apps)?|statefulsets(?:\.apps)?|daemonsets(?:\.apps)?|jobs(?:\.batch)?|persistentvolumeclaims|services)(?: "[^"]{1,253}")? is forbidden\b/i)
  const resource = object?.[1] ?? (/创建 Pod 失败/.test(text) ? 'pods' : undefined)
  const hook = text.match(/(?:failed calling webhook|admission webhook)\s+["']([a-z0-9.-]{1,253})["'](\s+denied (?:the )?request)?/i)
  if (hook) {
    const denied = !!hook[2]
    if (!denied && !/^failed calling/i.test(hook[0])) return
    const detail = text.slice((hook.index ?? 0) + hook[0].length)
    const [title, advice] = denied
      ? ['Webhook 拒绝请求', '回调已返回拒绝结果。根据原始错误核对资源配置和该 Webhook 的校验规则。']
      : webhookProblem(detail.replace(/https:\/\/[^\s"']+/gi, ''))
    return { kind: 'webhook', name: hook[1], resource, title, advice, service: denied ? undefined : callbackService(detail) }
  }
  const policy = text.match(/ValidatingAdmissionPolicy\s+['"]([a-z0-9.-]{1,253})['"](?:\s+with binding\s+['"]([a-z0-9.-]{1,253})['"])?\s+denied (?:the )?request/i)
  if (policy) return {
    kind: 'policy', title: '原生准入策略拒绝请求', name: policy[1], binding: policy[2], resource,
    advice: '核对策略的 CEL 条件、绑定范围和失败提示，检查本次提交的字段是否满足要求。',
  }
  const quota = text.match(/\b(exceeded quota|failed quota):\s*([a-z0-9.-]{1,253})/i)
  if (quota) {
    const missing = /must specify/i.test(text)
    const gpu = quota[2] === 'platform-gpu-spec-quota' ? gpuQuotaUsage(text.slice(quota.index).split('\n')[0]!) : undefined
    if (gpu) return {
      kind: 'quota', name: quota[2], resource, gpu, title: 'GPU 配额不足',
      advice: '更新期间旧 Pod 退出前仍占用 GPU。若释放后仍超额，请减少副本或单个 Pod 的用卡数量，或申请提高配额。',
    }
    return { kind: 'quota', name: quota[2], resource,
      title: missing ? '缺少配额要求的资源声明' : /^exceeded/i.test(quota[1]!) ? '命名空间配额不足' : '资源配额校验失败',
      advice: missing ? '按原始错误补齐各容器的 requests 或 limits，并检查命名空间的默认资源配置。'
        : '对照配额上限、已用量和本次申请量。滚动更新时还要计入新旧副本同时运行的用量。',
    }
  }
  const security = text.match(/\bviolates PodSecurity\s+["']([a-z0-9:.-]+)["']/i)
  if (security && !/would violate/i.test(text)) return {
    kind: 'security', title: 'Pod 安全准入拒绝请求', name: security[1], resource: resource ?? 'pods',
    advice: '根据违规字段调整 Pod 模板的安全上下文、权限和挂载。命名空间的强制级别会影响新建 Pod。',
  }
  if (/\b(?:minimum|maximum) [\w./-]+ (?:usage|request|limit)(?: per [\w-]+)? is |\bmax limit to request ratio per |\bmaximum [\w./-]+ limit to request ratio per |\bLimitRange\b.{0,80}(?:denied|exceeded|violation)/i.test(text))
    return { kind: 'limits', title: '资源限制范围不符合要求', resource,
      advice: '核对 LimitRange 对容器、Pod 或存储卷的最小值、最大值及 limits 与 requests 的比例要求。' }
}

// 同名 Webhook 可存在于多份配置中。只在回调 Service 也吻合时缩小候选范围。
export function matchingHooks(issue: AdmissionIssue, rows: AdmissionWebhook[]) {
  if (issue.kind !== 'webhook') return []
  return rows.filter(row => row.name === issue.name && (!issue.service || row.target.split(':')[0] === issue.service))
}

export function admissionError(error: unknown) {
  const response = (error as { response?: { data?: { msg?: unknown } } } | null)?.response?.data?.msg
  return typeof response === 'string' ? response : error instanceof Error ? error.message : ''
}
