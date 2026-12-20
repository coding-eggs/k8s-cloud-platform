<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { K8sIstioHttps, SecretRefOption } from '@/types'
import {
  canImportIstioPem, ISTIO_HTTPS_DEFAULTS, istioHttpsRequest, type IstioHttpsMode, type PemField,
} from '@/utils/istioHttps'

const props = defineProps<{ current?: K8sIstioHttps; options: SecretRefOption[] }>()
const tlsOptions = computed(() => props.options.filter(s =>
  s.namespace === 'istio-system' && s.keys?.includes('tls.crt') && s.keys.includes('tls.key')))
const mode = ref<IstioHttpsMode>(props.current ? 'existing' : 'unchanged')
const hostname = ref(props.current?.hostname ?? ISTIO_HTTPS_DEFAULTS.hostname)
const secretName = ref(props.current?.secretName ?? ISTIO_HTTPS_DEFAULTS.secretName)
const secure = canImportIstioPem(window.isSecureContext, window.location.href)
const entries = [
  { key: 'tlsCert', label: '证书链 PEM', accept: '.pem,.crt,.cer' },
  { key: 'tlsKey', label: '私钥 PEM', accept: '.key,.pem' },
] as const

// 明文仅存在于本次弹窗的局部变量，模板只显示是否已读入，不回显文件内容。
const pem: Partial<Record<PemField, string>> = {}
const revision = { tlsCert: 0, tlsKey: 0 }
const state = ref<Record<PemField, 'empty' | 'loading' | 'ready'>>({ tlsCert: 'empty', tlsKey: 'empty' })
function clear(key: PemField) {
  revision[key]++
  delete pem[key]
  state.value[key] = 'empty'
}
function clearAll() {
  clear('tlsCert')
  clear('tlsKey')
}
watch(mode, clearAll, { flush: 'sync' })
onBeforeUnmount(clearAll)

async function loadPem(key: PemField, source: File | string) {
  clear(key)
  if (!secure || mode.value !== 'import') return
  const id = revision[key]
  state.value[key] = 'loading'
  try {
    const text = (typeof source === 'string' ? source : await source.text()).trim()
    if (revision[key] !== id) return
    if (!text) throw new Error()
    pem[key] = text
    state.value[key] = 'ready'
  } catch {
    if (revision[key] !== id) return
    clear(key)
    ElMessage.error('无法读取 PEM 内容，请重新选择文件或粘贴文本')
  }
}

function choose(key: PemField, event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (file) void loadPem(key, file)
}

function request() {
  if (entries.some(e => state.value[e.key] === 'loading')) return '请等 PEM 文件读取完成'
  return istioHttpsRequest(mode.value, { hostname: hostname.value, secretName: secretName.value }, props.current, pem, secure)
}
defineExpose({ request })
</script>

<template>
  <div class="cc-section-title">应用网关 HTTPS 证书</div>
  <div class="cc-form-row">
    <span class="cc-form-label">证书来源</span>
    <div class="cc-form-control">
      <el-radio-group v-model="mode">
        <el-radio v-if="!current" value="unchanged">暂不配置</el-radio>
        <el-radio value="existing">引用已有 Secret</el-radio>
        <el-radio value="import" :disabled="!secure">导入 / 更新证书</el-radio>
      </el-radio-group>
      <div class="cc-form-hint">
        应用端口池的 HTTPS 入口共用该证书。未配置时仍可使用 HTTP 和 TCP，不影响上方独立端口的证书。
      </div>
      <div v-if="!secure" class="cc-form-hint istio-warning">
        当前连接不支持私钥导入。请使用 HTTPS 打开管理端，或引用 istio-system 中已有的 TLS Secret。
      </div>
    </div>
  </div>
  <template v-if="mode !== 'unchanged'">
    <div class="cc-form-row">
      <span class="cc-form-label">统一访问域名</span>
      <div class="cc-form-control">
        <el-input v-model="hostname" class="istio-field" :placeholder="ISTIO_HTTPS_DEFAULTS.hostname" />
        <div class="cc-form-hint">将域名解析到网关入口，确认证书覆盖该域名。不同应用通过分配的端口访问。</div>
      </div>
    </div>
    <div class="cc-form-row">
      <span class="cc-form-label">TLS Secret</span>
      <div class="cc-form-control">
        <template v-if="mode === 'existing'">
          <el-select v-model="secretName" class="istio-field" filterable allow-create clearable :value-on-clear="''" default-first-option
                     placeholder="选择或输入 Secret 名称后按回车">
            <el-option v-for="s in tlsOptions" :key="s.name" :value="s.name" :label="s.name" />
          </el-select>
          <div class="cc-form-hint">候选仅列出 istio-system 中同时含 tls.crt 和 tls.key 的 Secret，也可手动输入名称。证书由原维护方更新。</div>
        </template>
        <template v-else>
          <code class="istio-secret">istio-system/{{ ISTIO_HTTPS_DEFAULTS.secretName }}</code>
          <div class="cc-form-hint">仅创建或更新组件导入的专用 Secret。若已有同名外部证书，请选择「引用已有 Secret」。</div>
        </template>
      </div>
    </div>
  </template>
  <template v-if="mode === 'import' && secure">
    <div v-for="entry in entries" :key="entry.key" class="cc-form-row">
      <span class="cc-form-label">{{ entry.label }}</span>
      <div class="cc-form-control">
        <div class="istio-file">
          <label class="istio-picker">选择文件
            <input type="file" :accept="entry.accept" :aria-label="'选择' + entry.label" @change="choose(entry.key, $event)" />
          </label>
          <input v-if="state[entry.key] === 'empty'" class="istio-paste" autocomplete="off" spellcheck="false"
                 :aria-label="'粘贴' + entry.label" placeholder="或在此粘贴 PEM 内容" @beforeinput.prevent @drop.prevent
                 @paste.prevent="loadPem(entry.key, $event.clipboardData?.getData('text/plain') ?? '')" />
          <span v-else-if="state[entry.key] === 'loading'">正在读取…</span>
          <template v-else>
            <span>已载入</span>
            <el-button link @click="clear(entry.key)">清除</el-button>
          </template>
        </div>
        <div class="cc-form-hint">{{ entry.key === 'tlsCert'
          ? '服务端证书放在最前面，后接中间证书。'
          : '使用匹配的未加密私钥。证书和私钥仅用于本次导入，关闭后需重新选择。' }}</div>
      </div>
    </div>
  </template>
</template>

<style scoped>
.istio-field { width: min(100%, 400px); }
.istio-warning { color: var(--el-color-warning); }
.istio-secret { line-height: 32px; }
.istio-file { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
.istio-picker, .istio-paste { display: inline-block; border: 1px solid var(--el-border-color); border-radius: 6px; padding: 0 12px; line-height: 30px; }
.istio-picker { position: relative; overflow: hidden; color: var(--el-color-primary); cursor: pointer; }
.istio-picker input { position: absolute; inset: 0; opacity: 0; width: 100%; cursor: pointer; }
.istio-paste { background: var(--el-fill-color-blank); min-width: 230px; }
.istio-picker:focus-within, .istio-picker:hover, .istio-paste:focus { outline: 1px solid var(--el-color-primary); }
</style>
