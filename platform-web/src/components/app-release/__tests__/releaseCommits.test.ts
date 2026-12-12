import assert from 'node:assert/strict'
import test from 'node:test'
import { releaseCommits } from '../releaseUtil.ts'

test('没有可核实的提交时使用普通说明，兼容旧预览响应', () => {
  assert.deepEqual(releaseCommits(null), [])
  assert.deepEqual(releaseCommits({}), [])
  assert.deepEqual(releaseCommits({ commitMessages: [
    { sha: '', message: '无来源' },
    { sha: 'a'.repeat(40), message: '   \n  ' },
  ] }), [])
})

test('预览仅缩短界面 SHA，长正文、空行、缩进和特殊字符保留原文', () => {
  const first = { sha: 'abcdef0123'.repeat(4), message: '调整部署\n\n  <task> & "config"\n' + '说明'.repeat(600) }
  const second = { sha: 'b'.repeat(40), message: '第二条提交' }
  assert.deepEqual(releaseCommits({ commitMessages: [first, second] }), [
    { ...first, shortSha: 'abcdef0' }, { ...second, shortSha: 'bbbbbbb' },
  ])
})
