import { ref, shallowRef, watch, type Ref } from 'vue'
import type { clusterApi, volumeSnapshotClusterApi } from '@/api'
import type { ClusterCrd, K8sVolumeSnapshotClass, K8sVolumeSnapshotContent } from '@/types'
import { GATE_TEXT } from '../utils/volumeSnapshot.ts'

type SnapshotApi = Pick<typeof clusterApi, 'crds'> & typeof volumeSnapshotClusterApi

/** 只读页按实际提供的 v1 资源逐项加载，允许其他 CSI 驱动以及保留的历史快照。 */
function snapshotResources(crds: ClusterCrd[]) {
  const supports = (name: string) => crds.some(crd =>
    crd.name === name + '.snapshot.storage.k8s.io' && crd.servedVersions.includes('v1'),
  )
  const classes = supports('volumesnapshotclasses')
  const contents = supports('volumesnapshotcontents')
  const snapshots = supports('volumesnapshots')
  const missing = [
    !classes && 'VolumeSnapshotClass',
    !contents && 'VolumeSnapshotContent',
    !snapshots && 'VolumeSnapshot',
  ].filter(Boolean)
  let warning = ''
  if (missing.length === 3) {
    warning = GATE_TEXT.NO_CRD
  } else if (missing.length) {
    warning = `当前集群未提供 ${missing.join('、')} 的 v1 API，请检查卷快照 CRD 是否已安装并启用 v1 版本。`
    if (!snapshots && contents) warning += '无法判断快照内容是否为孤儿。'
  }
  return { classes, contents, snapshots, warning }
}

export function useVolumeSnapshotCluster(clusterId: Ref<string | null>, api: SnapshotApi) {
  const classes = shallowRef<K8sVolumeSnapshotClass[]>([])
  const contents = shallowRef<K8sVolumeSnapshotContent[]>([])
  const loading = ref(false)
  const warning = ref('')
  const classEmpty = ref('')
  const contentEmpty = ref('')
  const revision = ref(0)

  function refresh() {
    if (clusterId.value && !loading.value) revision.value++
  }

  watch([clusterId, revision], async ([id], _, onCleanup) => {
    let active = true
    onCleanup(() => { active = false })
    classes.value = []
    contents.value = []
    warning.value = ''
    classEmpty.value = contentEmpty.value = id ? '正在检查卷快照 API…' : '请先选择集群'
    loading.value = !!id
    if (!id) return

    // 上下文初始化时可能还要校验并替换上次选择的集群，等本轮选择完成后再探测。
    await Promise.resolve()
    if (!active) return
    try {
      const crds = await api.crds(id)
      if (!active) return
      const available = snapshotResources(crds)
      warning.value = available.warning
      const ctx = { clusterId: id }
      const [c, s] = await Promise.allSettled([
        available.classes ? api.listClasses(ctx) : [],
        available.contents ? api.listContents(ctx) : [],
      ])
      if (!active) return
      if (!available.classes) classEmpty.value = '快照类 API 未启用'
      else if (c.status === 'rejected') classEmpty.value = '快照类加载失败，请刷新重试'
      else {
        classes.value = c.value
        classEmpty.value = '该集群没有快照类'
      }
      if (!available.contents) contentEmpty.value = '快照内容 API 未启用'
      else if (s.status === 'rejected') contentEmpty.value = '快照内容加载失败，请刷新重试'
      else {
        contents.value = available.snapshots ? s.value : s.value.map(row => ({ ...row, orphan: null }))
        contentEmpty.value = '该集群没有快照内容'
      }
    } catch {
      if (!active) return
      warning.value = '暂时无法确认集群的卷快照 API 状态，请刷新重试。'
      classEmpty.value = contentEmpty.value = '卷快照 API 探测失败'
    } finally {
      if (active) loading.value = false
    }
  }, { immediate: true, flush: 'sync' })

  return { loading, classes, contents, warning, classEmpty, contentEmpty, refresh }
}
