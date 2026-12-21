export interface SecretRow { key: string; value: string; keep?: boolean; existing?: boolean }

/** 只提交用户输入的值。删除已有键需显式列出，不根据请求中缺少的键推断。 */
export function secretChanges(rows: SecretRow[], originalKeys: string[], required: string[], withoutKeys: boolean) {
  const data: Record<string, string> = Object.create(null)
  const retained = new Set<string>()
  for (const row of rows) {
    const key = row.key.trim()
    if (!key) throw new Error('存在空的 Key')
    if (retained.has(key)) throw new Error('键「' + key + '」重复')
    retained.add(key)
    if (row.keep) continue
    if ((row.existing || withoutKeys) && !row.value) throw new Error('请输入新值，或取消替换')
    data[key] = row.value
  }
  if (!withoutKeys) {
    const missing = required.filter(k => !retained.has(k) || data[k] === '')
    if (missing.length) throw new Error('请填写必需的键 ' + missing.join('、'))
  }
  const removedKeys = withoutKeys ? [] : originalKeys.filter(k => !retained.has(k))
  return { data, removedKeys }
}
