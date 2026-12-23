import { computed, ref, shallowRef, watch, type Ref } from 'vue'

/** 列表、编辑回填和控制器候选都要等当前集群确认提供 Gateway API。 */
export function useGatewayClassQuery<T>(
  clusterId: Ref<string | null | undefined>,
  enabled: Ref<boolean>,
  read: (id: string) => Promise<T>,
) {
  const activeId = computed(() => enabled.value ? clusterId.value : null)
  const data = shallowRef<T>()
  const state = ref<'idle' | 'loading' | 'loaded' | 'error'>('idle')
  let generation = 0

  async function load() {
    const id = activeId.value
    const request = ++generation
    if (!id) {
      data.value = undefined
      state.value = 'idle'
      return
    }
    state.value = 'loading'
    // 同一轮切换会先后清空组件旗标和 API 快照，等它们同步完再发请求。
    await Promise.resolve()
    if (request !== generation) return
    try {
      const result = await read(id)
      if (request !== generation) return
      data.value = result
      state.value = 'loaded'
    } catch {
      if (request !== generation) return
      data.value = undefined
      state.value = 'error'
    }
  }

  watch(activeId, (_, __, onCleanup) => {
    onCleanup(() => { generation++ })
    data.value = undefined
    void load()
  }, { immediate: true, flush: 'sync' })
  return { data, state, load }
}
