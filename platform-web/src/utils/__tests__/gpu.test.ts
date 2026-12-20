import test from 'node:test'
import assert from 'node:assert/strict'
import { gpuSupportLabel, gpuValidationLabel, validationScope, validationMessage } from '../gpu.ts'

test('验收和规格选择页使用相同的 NVIDIA 支持状态，独立展示实测结果', () => {
  assert.equal(gpuSupportLabel('NOT_LISTED'), '未列入支持列表')
  assert.equal(gpuSupportLabel('UNLISTED'), gpuSupportLabel('NOT_LISTED'))
  assert.equal(gpuSupportLabel('SUPPORTED'), '已列入支持列表')
  assert.equal(gpuSupportLabel('LISTED'), gpuSupportLabel('SUPPORTED'))
  assert.equal(gpuSupportLabel('UNKNOWN'), '暂无法确认')
  assert.equal(gpuValidationLabel('PASSED'), '通过')
  assert.notEqual(gpuValidationLabel('BLOCKED'), gpuValidationLabel('FAILED'))
})

test('单节点验收与同池抽测按实际分组区分', () => {
  const nodes = ['gpu-node1']
  assert.equal(validationScope({ scope: 'NODE', nodes }), '单节点验收')
  assert.equal(validationScope({ scope: 'POOL', nodes }), '单节点验收')
  assert.match(validationScope({ scope: 'POOL', nodes: [...nodes, 'gpu-node2'] }), /同池 2 台配置相同，抽测 1 台/)
})

test('历史验收文案保留额外的诊断信息', () => {
  const message = '代表节点的实际设备已完成 CUDA 运算并通过数值校验；Job 清理失败'
  assert.equal(validationMessage({ message }), 'GPU 已完成 CUDA 计算，结果正确。Job 清理失败')
  assert.equal(validationMessage({ message: 'ErrImagePull' }), 'ErrImagePull')
})
