import assert from 'node:assert/strict'
import test from 'node:test'
import { formatUsage, latestUsage } from '../expansionUsage.ts'

test('renders signed differences, binary units, missing observations and true zero', () => {
  assert.equal(formatUsage('cpu', null), '无数据')
  assert.equal(formatUsage('cpu', 0), '0 核')
  assert.equal(formatUsage('cpu', -0.25, true), '-0.25 核')
  assert.equal(formatUsage('memory', 1024 ** 3, true), '+1 GiB')
})

test('switching the request discards its stale success and stale failure', async () => {
  const load = latestUsage<string>()
  let finish!: (v: string) => void
  const published: string[] = []
  const apply = (v: string) => published.push(v)
  const old = load(() => new Promise(resolve => { finish = resolve }), apply, () => apply('old error'))
  let fail!: () => void
  const staleError = load(() => new Promise((_resolve, reject) => { fail = reject }), apply, () => apply('old error'))
  await load(async () => 'new', apply, () => apply('new error'))
  finish('old')
  fail()
  await Promise.all([old, staleError])
  assert.deepEqual(published, ['new'])
})
