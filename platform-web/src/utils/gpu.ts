const states: Record<string, string> = {
  PENDING: '硬件待发现', DISCOVERED: '已发现，等待设备插件上报', REPORTED: '资源已上报',
  WHOLE: '整卡', TIME_SLICING: '时间片共享', MPS: 'MPS 共享', MIG: 'MIG 分区',
  SHARED: '共享', VGPU: '虚拟 GPU', UNKNOWN: '未知',
  OPERATOR: 'GPU Operator', EXTERNAL: '宿主机或云厂商', CONFLICT: '维护来源冲突',
  NOT_DEPLOYED: '未启用 Operator 部署', NOT_RUN: '未执行', PASSED: '通过', FAILED: '失败',
  NO_SAMPLE: '暂无设备样本', UNAVAILABLE: '监控暂不可用', SAMPLED: '已采样',
}
export function gpuState(value: string): string {
  return states[value] ?? value
}
