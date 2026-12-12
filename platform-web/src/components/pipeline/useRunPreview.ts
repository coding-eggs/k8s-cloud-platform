import { computed, onScopeDispose, ref, watch, type Ref } from 'vue'
import { ElMessage } from 'element-plus'
import { pipelineApi } from '@/api'
import type { PipelineCanvasNode, PipelineRunParameters, PipelineSourceRef } from '@/types'
import { previewPins } from './runParameters'

export function useRunPreview(
  props: { modelValue: boolean; pipelineId: string; tenantId?: string },
  active: Ref<PipelineCanvasNode[]>,
  masked: Ref<PipelineCanvasNode[]>,
  parameters: Ref<PipelineRunParameters>,
) {
  const sources = ref<PipelineSourceRef[]>([])
  const previewLoading = ref(false)
  const diffLoading = ref(false)
  const previewError = ref('')
  const gitNodes = computed(() => active.value.filter(n => n.type === 'git'))
  const pinnedShas = computed(() => previewPins(gitNodes.value, sources.value, parameters.value))

  // 只有本次选中的 Git 节点和引用变化才重新解析，改镜像版本等无需访问仓库。
  const previewKey = computed(() => props.modelValue && JSON.stringify([
    props.pipelineId, props.tenantId, gitNodes.value.map(n => n.id), parameters.value.revisionOverrides,
  ]))
  let request = 0
  onScopeDispose(() => { request++ })
  async function loadPreview(withDiff = false) {
    const current = ++request
    if (!withDiff) sources.value = []
    previewError.value = ''
    previewLoading.value = false
    diffLoading.value = false
    if (!props.modelValue || !props.pipelineId || !gitNodes.value.length) return
    previewLoading.value = !withDiff
    diffLoading.value = withDiff
    try {
      const result = await pipelineApi.previewSource(
        props.pipelineId, props.tenantId, masked.value.map(n => n.id), withDiff,
        { revisionOverrides: parameters.value.revisionOverrides },
      )
      if (current === request) sources.value = result ?? []
    } catch (e) {
      if (current !== request) return
      const reason = (e as Error)?.message || '无法解析仓库'
      if (withDiff) ElMessage.warning('变更清单不可用，' + reason)
      else previewError.value = reason
    } finally {
      if (current === request) previewLoading.value = diffLoading.value = false
    }
  }

  watch(previewKey, () => void loadPreview(), { immediate: true })

  function patchLoader(source: PipelineSourceRef, path: string) {
    return pipelineApi.filePatch({
      pipelineId: props.pipelineId, nodeId: source.nodeId, path,
      sha: source.sha, baseSha: source.baseSha, tenantId: props.tenantId,
    })
  }

  return { gitNodes, sources, pinnedShas, previewLoading, diffLoading, previewError, loadPreview, patchLoader }
}
