<script setup lang="ts">
import { ref } from 'vue'
import { CopyDocument, Reading } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { writeClipboard } from '@/utils/clipboard'

const visible = ref(false)
const exampleIndex = ref('0')
const examples = [
  {
    title: '要求 Pod 带有 app 标签',
    target: 'API 组留空，版本 v1，资源 pods，操作选「创建」。',
    expression: "has(object.metadata.labels) && 'app' in object.metadata.labels && object.metadata.labels['app'] != ''",
    explanation: '先用 has 检查标签字段是否存在，再用 in 检查 app 这个键，最后用 != 排除空值。&& 要求这三个条件都成立。',
    pass: '标签为 app=movie',
    fail: '没有 app 标签，或标签值为空',
    message: '请为 Pod 设置非空的 app 标签',
  },
  {
    title: '限制 Pod 的镜像仓库',
    target: 'API 组留空，版本 v1，资源 pods，操作选「创建」。',
    expression: "object.spec.containers.all(c, c.image.startsWith('harbor.example.com/'))",
    explanation: 'all 逐个检查普通容器，c 是当前容器。把示例地址替换为实际仓库并保留末尾的斜杠。这条规则不检查初始化容器和临时容器。',
    pass: '所有普通容器都使用 harbor.example.com/ 下的镜像',
    fail: '任一普通容器使用 docker.io 下的镜像',
    message: '请使用指定仓库中的镜像',
  },
  {
    title: '限制 Deployment 副本数',
    target: 'API 组 apps，版本 v1，资源 deployments，操作选「创建」和「更新」。',
    expression: '!has(object.spec.replicas) || object.spec.replicas <= 5',
    explanation: '表示未指定副本数或副本数不超过 5。! 表示取反，|| 表示满足任一条件即可。单独请求 deployments/scale 子资源时不匹配这条规则。',
    pass: '副本数为 3',
    fail: '副本数为 6',
    message: 'Deployment 副本数不能超过 5',
  },
]

async function copy(expression: string) {
  if (await writeClipboard(expression)) ElMessage.success('已复制 CEL 表达式')
  else ElMessage.warning('复制失败，请选中表达式手动复制')
}
</script>

<template>
  <el-button link type="primary" :icon="Reading" @click="visible = true">CEL 表达式教程</el-button>
  <el-drawer v-model="visible" title="原生准入策略与 CEL 表达式" size="min(720px, 96vw)"
    append-to-body destroy-on-close>
    <article class="cel-guide">
      <h3>原生准入策略能做什么？</h3>
      <p>在 Kubernetes 保存资源前，API Server 会检查匹配的请求。通过平台、kubectl 或控制器提交的请求都受这些规则约束。你可以要求新 Pod 带上应用标签，也可以限制 Deployment 的副本数。</p>
      <p><strong>策略</strong>指定要检查的资源、操作和条件。<strong>绑定</strong>可以进一步限定命名空间，并决定校验失败时如何处理。策略需要绑定才会生效，已有资源不会被自动修改。</p>
      <p>CEL 是通用表达式语言。API Server 直接计算表达式，无需回调外部服务。创建和更新时，<code>object</code> 表示待保存的资源，更新时还可以用 <code>oldObject</code> 读取修改前的值。</p>

      <h3>怎么写校验条件？</h3>
      <p>写出允许通过的条件。返回 <code>true</code> 表示通过，返回 <code>false</code> 时执行绑定指定的动作。</p>
      <el-collapse v-model="exampleIndex" accordion>
        <el-collapse-item v-for="(example, i) in examples" :key="example.title" :title="example.title" :name="String(i)">
          <p>{{ example.target }}</p>
          <div class="snippet">
            <pre><code>{{ example.expression }}</code></pre>
            <el-button link type="primary" :icon="CopyDocument" @click="copy(example.expression)">复制表达式</el-button>
          </div>
          <p>{{ example.explanation }}</p>
          <div class="outcome"><el-tag type="success" size="small">通过</el-tag>{{ example.pass }}</div>
          <div class="outcome"><el-tag type="warning" size="small">不通过</el-tag>{{ example.fail }}</div>
          <p>建议的失败提示为「{{ example.message }}」。</p>
        </el-collapse-item>
      </el-collapse>

      <h3>如何在一个测试命名空间里验证？</h3>
      <ol>
        <li>点击「新建策略」，取一个未使用的名称，按第一个示例填写 Pod 规则和失败提示。点击「预检变更」，核对没有同名策略的遗留绑定，再确认创建。</li>
        <li>点击该策略行的「绑定」，填写绑定名称和已有的测试命名空间，保留 <strong>Warn</strong> 和 <strong>Audit</strong>，预检后确认创建。</li>
        <li>预检只检查配置能否提交。用下面两条命令测试实际请求，把 <code>demo</code> 替换为测试命名空间。服务端试运行不会保存 Pod。
          <pre class="commands">kubectl run cel-check -n demo --image=nginx --dry-run=server

kubectl run cel-check -n demo --image=nginx --labels=app=movie --dry-run=server</pre>
          第一条缺少标签，应收到本规则的告警。第二条带有标签，应通过本规则。其他策略仍可能影响请求。
        </li>
        <li>确认影响范围后，如需拦截，进入「绑定 → 维护」，将 <code>validationActions</code> 改为 <code>["Deny", "Audit"]</code>。结束测试时先删除测试绑定，再删除测试策略。</li>
      </ol>

      <h3>告警、审计和拒绝有什么区别？</h3>
      <p><strong>Warn</strong> 向调用方发出警告。<strong>Audit</strong> 给审计事件添加注解，是否保存取决于集群审计配置。<strong>Deny</strong> 拒绝请求。Warn 和 Deny 不能同时使用。</p>
      <p>表达式执行出错时，<strong>Fail</strong> 按绑定动作处理，<strong>Ignore</strong> 忽略执行错误。正常返回 false 仍会触发绑定动作。</p>
      <div class="references">
        <el-link type="primary" target="_blank" rel="noopener noreferrer"
          href="https://kubernetes.io/docs/reference/using-api/cel/">Kubernetes CEL 语法</el-link>
        <el-link type="primary" target="_blank" rel="noopener noreferrer"
          href="https://kubernetes.io/docs/reference/access-authn-authz/validating-admission-policy/">原生准入策略文档</el-link>
      </div>
    </article>
  </el-drawer>
</template>

<style scoped>
.cel-guide { color: var(--text-2); font-size: 14px; line-height: 1.75; overflow-wrap: anywhere; }
h3, strong { color: var(--text-1); }
h3 { margin: 24px 0 8px; font-size: 16px; }
h3:first-child { margin-top: 0; }
p, li { margin: 0 0 10px; }
ol { padding-left: 1.5em; }
li { list-style: decimal; }
code, pre { font-family: var(--el-font-family-monospace, monospace); color: var(--text-1); }
.snippet, .commands { padding: 12px 14px; margin: 10px 0; border-radius: 6px; background: var(--el-fill-color-light); }
pre { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 13px; line-height: 1.65; }
.snippet .el-button { margin-top: 8px; }
.references, .outcome { display: flex; gap: 10px; align-items: baseline; margin-bottom: 8px; }
.references { flex-wrap: wrap; gap: 16px; margin-top: 18px; }
</style>
