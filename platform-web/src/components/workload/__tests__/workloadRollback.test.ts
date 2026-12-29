import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { setImmediate } from 'node:timers/promises'
import { runInNewContext } from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'
import type { WorkloadRevision } from '../../../types/workload.ts'

// 执行弹窗 setup 和真实 API 封装，只替换 HTTP、消息提示和展示组件。
function compile(path: string) {
  const text = readFileSync(new URL(path, import.meta.url), 'utf8')
  const source = path.endsWith('.vue') ? compileScript(parse(text).descriptor, { id: 'rollback' }).content : text
  return ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
}
const api = compile('../../../api/index.ts')
const component = compile('../WorkloadRollbackDialog.vue')

type Call = { url: string; body: Record<string, unknown> }
const row = (kind: string, uid: string) => ({ name: 'web', namespace: 'team', kind, uid })
const history = (revision: number) => [{ revision: revision + 1, current: true }, { revision, current: false }]

async function open(kind: string, uid = 'live') {
  const reads: Call[] = []
  const writes: Call[] = []
  const events: string[] = []
  const requests: Array<(data: Partial<WorkloadRevision>[]) => void> = []
  const pending: Array<() => void> = []
  const http = {
    get(url: string, options: { params: Record<string, unknown> }) {
      reads.push({ url, body: { ...options.params } })
      return new Promise<Partial<WorkloadRevision>[]>((resolve) => requests.push(resolve))
    },
    post(url: string, body: Record<string, unknown>) {
      writes.push({ url, body: { ...body } })
      return new Promise<void>((resolve) => pending.push(resolve))
    },
  }
  const imports: Record<string, unknown> = {
    vue, './http': { __esModule: true, default: http },
    'element-plus': { ElMessage: { success: () => events.push('success'), warning: () => {} } },
    '@/utils/admissionDiagnosis': { admissionError: () => 'rejected' },
  }
  function load(script: string) {
    const exports: Record<string, any> = {}
    runInNewContext(script, { exports, require: (name: string) => imports[name] ?? {} })
    return exports
  }
  imports['@/api'] = load(api)
  const props = vue.reactive({
    row: row(kind, uid), modelValue: false, ctx: { tenantId: 't', clusterId: 'c', namespace: 'team' },
  })
  const scope = vue.effectScope()
  const dialog = scope.run(() => load(component).default.setup(props, {
    expose() {}, emit(name: string) { events.push(name) },
  }))
  props.modelValue = true
  await vue.nextTick()
  return { props, scope, dialog, reads, writes, events, requests, pending }
}

for (const kind of ['deployment', 'statefulset', 'daemonset']) {
  test(kind + ' 的列表查询和回滚保留同一身份，默认跳过当前版本', async (t) => {
    const ui = await open(kind)
    t.after(() => ui.scope.stop())
    const target = { ...ui.props.ctx, kind, uid: 'live' }
    assert.deepEqual(ui.reads, [{ url: '/workloads/web/revisions', body: target }])
    ui.requests[0]!(history(2))
    await setImmediate()
    assert.equal(ui.dialog.selected.value, 2)
    const saving = ui.dialog.submit()
    assert.deepEqual(ui.writes, [{ url: '/workloads/web/rollback', body: { ...target, revision: 2 } }])
    ui.pending[0]!()
    await saving
    assert.ok(ui.events.includes('done'))
  })
}

test('缺少 UID、类型或命名空间不符时不能发起历史查询和回滚', async (t) => {
  const ui = await open('deployment', '')
  t.after(() => ui.scope.stop())
  ui.props.row = row('', 'live')
  await vue.nextTick()
  ui.props.row = { ...row('statefulset', 'live'), namespace: 'other' }
  await vue.nextTick()
  await ui.dialog.submit()
  assert.equal(ui.reads.length, 0)
  assert.equal(ui.writes.length, 0)
})

test('同名切换类型、重建或切换租户时丢弃迟到的版本列表', async (t) => {
  const ui = await open('statefulset')
  t.after(() => ui.scope.stop())
  ui.props.row = row('daemonset', 'live')
  await vue.nextTick()
  ui.props.row = row('daemonset', 'rebuilt')
  await vue.nextTick()
  ui.props.ctx.tenantId = 't2'
  await vue.nextTick()
  assert.equal(ui.requests.length, 4)
  ui.requests[3]!(history(8))
  await setImmediate()
  for (const earlier of ui.requests.slice(0, 3)) earlier(history(1))
  await setImmediate()
  assert.equal(ui.dialog.selected.value, 8)
  const saving = ui.dialog.submit()
  assert.deepEqual(ui.writes[0]?.body, { ...ui.props.ctx, kind: 'daemonset', uid: 'rebuilt', revision: 8 })
  ui.pending[0]!()
  await saving
})

test('重新打开后旧响应不能覆盖新弹窗，也不能关闭新一次操作', async (t) => {
  const ui = await open('deployment')
  t.after(() => ui.scope.stop())
  ui.requests[0]!(history(2))
  await setImmediate()
  const saving = ui.dialog.submit()
  ui.props.modelValue = false
  await vue.nextTick()
  ui.props.modelValue = true
  await vue.nextTick()
  assert.equal(ui.dialog.selected.value, null)
  ui.pending[0]!()
  await saving
  assert.deepEqual(ui.events, [])
  ui.requests[1]!(history(9))
  await setImmediate()
  assert.equal(ui.dialog.selected.value, 9)
})
