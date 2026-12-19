<script setup lang="ts">
import { computed, ref } from 'vue'
import type { ContainerDef } from '@/types/workload'
import EnvEditor from './EnvEditor.vue'
import EnvFromEditor from './EnvFromEditor.vue'
import PortEditor from './PortEditor.vue'
import ResourcesEditor from './ResourcesEditor.vue'
import ContainerGpuEditor from './ContainerGpuEditor.vue'
import LifecycleEditor from './LifecycleEditor.vue'
import ProbeEditor from './ProbeEditor.vue'
import VolumeMountEditor from './VolumeMountEditor.vue'
import StringListEditor from '@/components/StringListEditor.vue'
import FieldHelp from './FieldHelp.vue'
import { useImageSuggest } from '@/composables/useImageSuggest'

const props = defineProps<{ isInit: boolean; volumeNames: string[] }>()

const model = defineModel<ContainerDef>()

/** 镜像候选补全（S3.1） */
const { fetchImageSuggestions } = useImageSuggest()

/**
 * ContainerDef 各子字段的空安全可写访问器：
 * get 在 model 缺失时返回 undefined；set 仅在 model 存在时写回，避免 v-model 直接绑 model.xxx 的类型/崩溃问题。
 */
const name = computed<string>({
  get: () => model.value?.name ?? '',
  set: (v) => { if (model.value) model.value.name = v },
})
const image = computed({
  get: () => model.value?.image ?? undefined,
  set: (v) => { if (model.value) model.value.image = v },
})
const workingDir = computed({
  get: () => model.value?.workingDir ?? undefined,
  set: (v) => { if (model.value) model.value.workingDir = v },
})
const imagePullPolicy = computed({
  get: () => model.value?.imagePullPolicy ?? undefined,
  set: (v) => { if (model.value) model.value.imagePullPolicy = v },
})
const envs = computed({
  get: () => model.value?.envs ?? undefined,
  set: (v) => { if (model.value) model.value.envs = v },
})
const envFrom = computed({
  get: () => model.value?.envFrom ?? undefined,
  set: (v) => { if (model.value) model.value.envFrom = v },
})
const ports = computed({
  get: () => model.value?.ports ?? undefined,
  set: (v) => { if (model.value) model.value.ports = v },
})
const resources = computed({
  get: () => model.value?.resources ?? undefined,
  set: (v) => { if (model.value) model.value.resources = v },
})
const lifecycle = computed({
  get: () => model.value?.lifecycle ?? undefined,
  set: (v) => { if (model.value) model.value.lifecycle = v },
})
const livenessProbe = computed({
  get: () => model.value?.livenessProbe ?? undefined,
  set: (v) => { if (model.value) model.value.livenessProbe = v },
})
const readinessProbe = computed({
  get: () => model.value?.readinessProbe ?? undefined,
  set: (v) => { if (model.value) model.value.readinessProbe = v },
})
const startupProbe = computed({
  get: () => model.value?.startupProbe ?? undefined,
  set: (v) => { if (model.value) model.value.startupProbe = v },
})
const volumeMounts = computed({
  get: () => model.value?.volumeMounts ?? undefined,
  set: (v) => { if (model.value) model.value.volumeMounts = v },
})

const command = computed({
  get: () => model.value?.command ?? [],
  set: (v: string[]) => { if (model.value) model.value.command = v },
})
const args = computed({
  get: () => model.value?.args ?? [],
  set: (v: string[]) => { if (model.value) model.value.args = v },
})

/** D2：image 含 :latest 且未设置 imagePullPolicy → 提示默认按 Always 拉取 */
const latestHint = computed(() => (model.value?.image ?? '').includes(':latest') && !model.value?.imagePullPolicy)

const PULL_POLICIES = ['IfNotPresent', 'Always', 'Never']

/** 默认全部分区展开（init 容器无 lifecycle / probes，自动排除这几项） */
const activeSections = ref<string[]>(
  props.isInit
    ? ['base', 'envs', 'envFrom', 'ports', 'resources', 'mounts']
    : ['base', 'envs', 'envFrom', 'ports', 'resources', 'lifecycle', 'liveness', 'readiness', 'startup', 'mounts'],
)

/** B4：向父页面暴露 isValid()，委托给 ResourcesEditor（ref 缺失时默认 true） */
const resourcesRef = ref<InstanceType<typeof ResourcesEditor> | null>(null)
function isValid(): boolean {
  return resourcesRef.value?.isValid() ?? true
}
defineExpose({ isValid })
</script>

<template>
  <div class="container-editor">
    <el-collapse v-model="activeSections">
      <!-- 基础信息 -->
      <el-collapse-item title="基础信息" name="base">
        <div class="ce-row">
          <span class="ce-label">容器名称 <FieldHelp tip="主容器的名字，须为 DNS_LABEL（小写字母/数字/连字符，≤63 位）。同一 Pod 内所有容器名必须唯一。" /></span>
          <el-input v-model="name" placeholder="容器名（DNS_LABEL）" style="width: 200px" />
        </div>
        <div class="ce-row">
          <span class="ce-label">镜像 <FieldHelp tip="容器运行的镜像地址及 tag，如 nginx:1.27。Pod 启动时按拉取策略从镜像仓库拉取该镜像。" /></span>
          <el-autocomplete v-model="image" :fetch-suggestions="fetchImageSuggestions"
                           placeholder="镜像（如 nginx:1.27）" style="width: 320px">
            <!-- 候选项由 el-autocomplete 自己渲染（它按 index 建 key），
                 所以「两条连接返回同一个串」不会重复 key、也不会丢行。
                 这里只负责把 value 与来源连接名摆出来。 -->
            <template #default="{ item }">
              <div class="suggest-row">
                <span class="suggest-value">{{ item.value }}</span>
                <span class="suggest-source">{{ item.connectionName }}</span>
              </div>
            </template>
          </el-autocomplete>
        </div>
        <div class="ce-row">
          <span class="ce-label">镜像拉取策略 <FieldHelp tip="imagePullPolicy：Always=每次启动都拉取 / IfNotPresent=本地已有则用、否则拉取 / Never=仅用本地镜像。留空由 K8s 按 tag 决定（:latest 视为 Always）。" /></span>
          <el-select v-model="imagePullPolicy" clearable placeholder="默认" style="width: 160px">
            <el-option v-for="p in PULL_POLICIES" :key="p" :label="p" :value="p" />
          </el-select>
        </div>
        <div v-if="latestHint" class="d2-hint">镜像 tag 为 :latest 且未设置 imagePullPolicy，将默认按 Always 拉取</div>
        <div class="ce-row ce-row--list">
          <span class="ce-label">Command <FieldHelp tip="覆盖镜像默认的启动命令。可执行文件和选项分别添加，例如 /bin/bash 和 -ec。" /></span>
          <StringListEditor v-model="command" placeholder="如 /bin/bash 或 -ec" style="flex: 1 1 260px; min-width: 0" />
        </div>
        <div class="ce-row ce-row--list">
          <span class="ce-label">Args <FieldHelp tip="传给启动命令的参数。使用 shell 的 -c 选项时，整段脚本放在同一项中。" /></span>
          <StringListEditor v-model="args" placeholder="单个参数或完整的多行脚本" style="flex: 1 1 260px; min-width: 0" />
        </div>
        <div class="ce-row">
          <span class="ce-label">工作目录 <FieldHelp tip="workingDir：容器内进程的工作目录（可选），须为容器镜像中已存在的路径。" /></span>
          <el-input v-model="workingDir" placeholder="工作目录（可选）" style="width: 240px" />
        </div>

      </el-collapse-item>

      <!-- 环境变量 -->
      <el-collapse-item title="环境变量 envs" name="envs">
        <EnvEditor v-model="envs" />
      </el-collapse-item>

      <el-collapse-item title="环境来源 envFrom" name="envFrom">
        <EnvFromEditor v-model="envFrom" />
      </el-collapse-item>

      <!-- 端口 -->
      <el-collapse-item title="端口 ports" name="ports">
        <PortEditor v-model="ports" />
      </el-collapse-item>

      <!-- 资源 -->
      <el-collapse-item title="资源 resources" name="resources">
        <ResourcesEditor ref="resourcesRef" v-model="resources" />
        <div v-if="model" class="ce-row ce-row--list ce-gpu">
          <span class="ce-label">GPU 整卡规格 <FieldHelp tip="仅为当前容器申请 GPU。选择规格后默认申请 1 张，清空规格即可取消。" /></span>
          <ContainerGpuEditor :container="model" />
        </div>
      </el-collapse-item>

      <!-- A1：init 容器不支持生命周期钩子与探针 -->
      <template v-if="!props.isInit">
        <el-collapse-item title="生命周期 lifecycle" name="lifecycle">
          <LifecycleEditor v-model="lifecycle" />
        </el-collapse-item>
        <el-collapse-item title="存活探针 livenessProbe" name="liveness">
          <ProbeEditor kind="liveness" v-model="livenessProbe" />
        </el-collapse-item>
        <el-collapse-item title="就绪探针 readinessProbe" name="readiness">
          <ProbeEditor kind="readiness" v-model="readinessProbe" />
        </el-collapse-item>
        <el-collapse-item title="启动探针 startupProbe" name="startup">
          <ProbeEditor kind="startup" v-model="startupProbe" />
        </el-collapse-item>
      </template>

      <!-- 卷挂载 -->
      <el-collapse-item title="卷挂载 volumeMounts" name="mounts">
        <VolumeMountEditor :volume-names="props.volumeNames" v-model="volumeMounts" />
      </el-collapse-item>
    </el-collapse>
  </div>
</template>

<style scoped>
.container-editor { width: 100% }
.ce-row { display: flex; gap: 8px; margin-bottom: 8px; align-items: center; flex-wrap: wrap }
.ce-gpu .ce-label { width: 160px; }
.ce-row--list { align-items: flex-start }
.ce-row--list .ce-label { line-height: 32px }
.ce-label { width: 150px; flex-shrink: 0; font-size: 12px; color: var(--el-text-color-secondary); white-space: nowrap }
.d2-hint { margin: -4px 0 8px; padding-left: 158px; font-size: 12px; color: var(--el-color-warning) }

/* 镜像补全下拉：左侧完整镜像串（长了省略号截断），右侧来源连接名 */
.suggest-row {
  display: flex;
  align-items: center;
  gap: 16px;
  min-width: 0;
}

.suggest-value {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.suggest-source {
  flex: none;
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
