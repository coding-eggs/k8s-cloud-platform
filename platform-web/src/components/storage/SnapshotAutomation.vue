<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { snapshotAutomation, type SnapshotScope, type SnapshotHistory, type SnapshotPlan } from '@/api/snapshotAutomation'
import { usePermission } from '@/stores/permission'
import { apiCodes } from '@/apiCodes'
import type { K8sPvc, K8sVolumeSnapshot, VolumeSnapshotCapability } from '@/types'
import { fmtDate } from '@/utils/format'
import { defaultRestoreStorage, deletionPolicyText, snapshotState, snapshotGate, snapshotProblem, snapshotStorageWarning, restoreProblem } from '@/utils/volumeSnapshot'

const props = defineProps<{ scope: SnapshotScope; pvcs: K8sPvc[]; snapshots: K8sVolumeSnapshot[]; capability: VolumeSnapshotCapability }>()
const emit = defineEmits<{ close: [] }>()
const perm = usePermission()
const data = ref<SnapshotHistory>()
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const tab = ref('history')
const plan = reactive({ pvcName: '', className: '', localTime: '02:00', zoneId: Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC',
  retainCount: 7, channel: '' })
const verification = reactive({ snapshotName: '', storageClassName: '', sizeGi: 1, accessMode: 'ReadWriteOnce' })
const selectedPvc = computed(() => props.pvcs.find(p => p.name === plan.pvcName))
const classNames = computed(() => {
  const pvc = selectedPvc.value
  if (!pvc || snapshotProblem(props.capability, pvc)) return []
  return props.capability.storageClasses.find(c => c.name === pvc.storageClassName)?.snapshotClasses ?? []
})
const selectedClass = computed(() => props.capability.classes.find(c => c.name === plan.className))
watch(classNames, (names) => { plan.className = names.includes(plan.className) ? plan.className : names[0] ?? '' })
const readySnapshots = computed(() => props.snapshots.filter(s => snapshotState(s) === 'ready'))
const selected = computed(() => readySnapshots.value.find(s => s.name === verification.snapshotName))
const verifyClasses = computed(() => {
  if (!props.capability.available) return []
  const driver = props.capability.classes.find(c => c.name === selected.value?.volumeSnapshotClassName)?.driver
  return props.capability.storageClasses.filter(c => driver && c.provisioner === driver && !c.unavailableReason)
})
const verifyTarget = computed(() => verifyClasses.value.find(c => c.name === verification.storageClassName))
const notice = computed(() => {
  const name = tab.value === 'plan' ? selectedPvc.value?.storageClassName : tab.value === 'verify' ? verification.storageClassName : ''
  return snapshotGate(props.capability) || (name ? snapshotStorageWarning(props.capability, name) : props.capability.warning)
})
watch(selected, (s) => {
  const source = props.pvcs.find(p => p.name === s?.sourcePvcName)
  verification.storageClassName = verifyClasses.value.find(c => c.name === source?.storageClassName)?.name ?? verifyClasses.value[0]?.name ?? ''
  verification.sizeGi = Math.ceil((defaultRestoreStorage(source?.storage, s?.restoreSize) ?? 2 ** 30) / 2 ** 30)
  verification.accessMode = source?.accessModes?.[0] ?? 'ReadWriteOnce'
})
const noticeNames: Record<string, string> = { PENDING: '待发送', SENDING: '已交付发送器，结果待确认', SENT: '已发送', FAILED: '发送失败' }
const stateNames = { PENDING: '执行中', SUCCEEDED: '成功', FAILED: '失败', SKIPPED: '跳过' }
let serial = 0
let timer: ReturnType<typeof setTimeout> | undefined
let disposed = false
async function refresh() {
  if (disposed) return
  clearTimeout(timer)
  const current = ++serial
  loading.value = true
  error.value = ''
  try {
    const response = await snapshotAutomation.overview(props.scope)
    if (current === serial) data.value = response
  } catch (e) {
    if (current === serial) error.value = e instanceof Error ? e.message : '读取历史失败'
  } finally {
    if (current === serial) {
      loading.value = false
      timer = setTimeout(refresh, 15_000)
    }
  }
}
onMounted(refresh)
onBeforeUnmount(() => { disposed = true; ++serial; clearTimeout(timer) })
async function perform(action: () => Promise<void>, message: string) {
  if (saving.value) return
  saving.value = true
  try {
    await action()
    if (disposed) return
    ElMessage.success(message)
    tab.value = 'history'
    await refresh()
  } catch { /* 接口拦截器展示原因，表单保留以便重试。 */ }
  finally { saving.value = false }
}
function createPlan() {
  if (!props.capability.available || !classNames.value.includes(plan.className)) return
  return perform(() => snapshotAutomation.plan(props.scope, { ...plan, channel: plan.channel || undefined }), '快照计划已创建')
}
function resumeIssue(row: SnapshotPlan): string {
  if (!row.paused) return ''
  const pvc = props.pvcs.find(p => p.name === row.pvcName)
  if (!pvc) return snapshotGate(props.capability) || '未找到源 PVC 或无权读取'
  const issue = snapshotProblem(props.capability, pvc)
  if (issue) return issue
  const source = props.capability.storageClasses.find(sc => sc.name === pvc.storageClassName)
  return source?.snapshotClasses.includes(row.className) ? '' : '计划的快照类已不可用，请检查快照类'
}
function pause(row: SnapshotPlan) {
  if (resumeIssue(row)) return
  return perform(() => snapshotAutomation.pause(props.scope, row.id, !row.paused), row.paused ? '计划已恢复' : '计划已暂停')
}
function verify() {
  if (!selected.value || !verifyTarget.value) return
  return perform(() => snapshotAutomation.verify(props.scope, {
    snapshotName: verification.snapshotName, storageClassName: verification.storageClassName,
    accessMode: verification.accessMode, size: verification.sizeGi + 'Gi',
  }), '已提交恢复验证')
}
</script>

<template>
  <el-drawer :model-value="true" title="定时快照与恢复验证" size="min(760px, 95vw)" @close="emit('close')">
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-alert v-if="notice" :title="notice" type="warning" :closable="false" show-icon />
    <el-tabs v-model="tab">
      <el-tab-pane name="history" label="计划与运行记录">
        <el-button :loading="loading" @click="refresh">刷新</el-button>
        <h3 class="mt-6">快照计划</h3>
        <el-table :data="data?.plans ?? []" empty-text="暂无计划">
          <el-table-column prop="pvcName" label="来源 PVC" min-width="110" />
          <el-table-column label="时间 / 保留" min-width="140">
            <template #default="{ row }">每天 {{ row.localTime }} · {{ row.zoneId }}<br />保留 {{ row.retainCount }} 份</template>
          </el-table-column>
          <el-table-column label="下次执行" min-width="150"><template #default="{ row }">{{ row.paused ? '已暂停' : fmtDate(row.nextAt) }}</template></el-table-column>
          <el-table-column v-if="perm.has(apiCodes.volumeSnapshotPlan)" label="操作" width="75"><template #default="{ row }">
            <el-button link :disabled="saving || !!resumeIssue(row)" :title="resumeIssue(row)" @click="pause(row)">{{ row.paused ? '恢复' : '暂停' }}</el-button>
          </template></el-table-column>
        </el-table>
        <h3>运行记录</h3>
        <el-table :data="data?.runs ?? []" empty-text="暂无执行记录">
          <el-table-column label="类型 / 快照" min-width="160"><template #default="{ row }">{{ row.kind === 'VERIFY' ? '恢复验证' : '定时快照' }}<br />{{ row.snapshotName }}</template></el-table-column>
          <el-table-column label="执行 / 完成时间" min-width="145"><template #default="{ row }">{{ fmtDate(row.dueAt) }}<br />{{ fmtDate(row.finishedAt) }}</template></el-table-column>
          <el-table-column label="结果" min-width="155"><template #default="{ row }">
            {{ stateNames[row.state as keyof typeof stateNames] ?? row.state }} {{ row.message }}
            <span v-if="row.cleanupPending"> · 等待清理</span>
            <span v-if="row.noticeState"> · 通知 {{ noticeNames[row.noticeState] ?? row.noticeState }} {{ row.noticeError }}</span>
          </template></el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane v-if="perm.has(apiCodes.volumeSnapshotPlan)" name="plan" label="新建计划" :disabled="!capability.available">
        <el-form label-position="top" @submit.prevent="createPlan">
          <el-form-item label="来源 PVC"><el-select v-model="plan.pvcName" filterable>
            <el-option v-for="p in pvcs" :key="p.name" :value="p.name" :disabled="!!snapshotProblem(capability, p)">
              {{ p.name }} {{ snapshotProblem(capability, p) || snapshotStorageWarning(capability, p.storageClassName) }}
            </el-option>
          </el-select></el-form-item>
          <el-form-item label="快照类"><el-select v-model="plan.className"><el-option v-for="name in classNames" :key="name" :value="name" /></el-select></el-form-item>
          <p v-if="selectedClass">{{ deletionPolicyText(selectedClass.deletionPolicy) }}</p>
          <el-form-item label="每日执行时间"><el-time-picker v-model="plan.localTime" format="HH:mm" value-format="HH:mm" :clearable="false" /></el-form-item>
          <el-form-item label="时区"><el-input v-model.trim="plan.zoneId" placeholder="Asia/Shanghai" /></el-form-item>
          <el-form-item label="保留成功份数"><el-input-number v-model="plan.retainCount" :min="1" :max="100" :precision="0" /></el-form-item>
          <el-form-item label="失败通知渠道"><el-select v-model="plan.channel" clearable placeholder="可选"><el-option v-for="c in data?.channels" :key="c.code" :label="c.name" :value="c.code" /></el-select></el-form-item>
          <el-button native-type="submit" type="primary" :disabled="!plan.className || !plan.zoneId || !plan.localTime" :loading="saving">创建计划</el-button>
        </el-form>
      </el-tab-pane>
      <el-tab-pane v-if="perm.has(apiCodes.volumeSnapshotVerify)" name="verify" label="验证恢复" :disabled="!capability.available">
        <p>验证任务从所选快照创建临时卷，只读挂载并读取目录，结果记入运行记录。</p>
        <el-form label-position="top" @submit.prevent="verify">
          <el-form-item label="可用快照"><el-select v-model="verification.snapshotName" filterable>
            <el-option v-for="s in readySnapshots" :key="s.name" :value="s.name" :disabled="!!restoreProblem(capability, s)">
              {{ s.name }} {{ restoreProblem(capability, s) }}
            </el-option>
          </el-select></el-form-item>
          <el-form-item label="存储类"><el-select v-model="verification.storageClassName">
            <el-option v-for="s in verifyClasses" :key="s.name" :value="s.name">{{ s.name }} {{ s.warning }}</el-option>
          </el-select></el-form-item>
          <el-form-item label="临时卷容量（GiB）"><el-input-number v-model="verification.sizeGi" :min="Math.max(1, Math.ceil((selected?.restoreSize ?? 0) / 2**30))" :precision="0" /></el-form-item>
          <el-form-item label="访问模式"><el-select v-model="verification.accessMode"><el-option v-for="m in ['ReadWriteOnce','ReadOnlyMany','ReadWriteMany','ReadWriteOncePod']" :key="m" :value="m" /></el-select></el-form-item>
          <el-button native-type="submit" type="primary" :loading="saving" :disabled="!selected || !verifyTarget || !verification.sizeGi">开始验证</el-button>
        </el-form>
      </el-tab-pane>
    </el-tabs>
  </el-drawer>
</template>
