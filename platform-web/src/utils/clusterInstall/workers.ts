import { validateHostConnections } from './validate.ts'
import type { InstallFile } from './types'

export interface WorkerHost {
  name: string
  ip: string
  sshUser: string
  sshPort: number
}
export interface WorkerStatus {
  jobId: string
  clusterId: string
  clusterUid: string
  startedAt: number
  checkedAt: number
  error: string | null
  host: WorkerHost
  phase: 'WAITING' | 'REGISTERED' | 'READY' | 'TIMEOUT' | 'CANCELLED'
  nodeUid: string | null
}

export function validateWorkers(workers: WorkerHost[]): string[] {
  const errors = validateHostConnections(workers.map(w => ({ ...w, hostname: w.name })))
  if (!workers.length || workers.length > 100) errors.push('请登记 1 至 100 个节点')
  const label = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/
  for (const w of workers) {
    if (w.name.length > 253 || !w.name.split('.').every(part => label.test(part)) ||
        ['all', 'ungrouped', 'localhost'].includes(w.name) || /^(?:\d+\.){3}\d+$/.test(w.name))
      errors.push('请输入 Kubernetes 节点名称，如 worker-03')
    if (!/^[a-zA-Z_][a-zA-Z0-9_.-]{0,63}$/.test(w.sshUser)) errors.push('请输入有效的 SSH 用户名')
  }
  return errors
}

export function makeWorkerPlan(clusterId: string, clusterUid: string, workers: WorkerHost[], script: string): InstallFile[] {
  const errors = validateWorkers(workers)
  if (!clusterUid || errors.length) throw new Error(errors[0] || '缺少目标集群 UID')
  const manifest = JSON.stringify({ clusterId, clusterUid, workers }, null, 2)
  const instructions = [
    '# 向已有 Kubespray 集群添加工作节点', '',
    '目标集群 ' + clusterId + '，kube-system UID 为 ' + clusterUid + '。', '',
    '## 变更预览', '', ...workers.map(w => '- ' + w.name + ' · ' + w.ip + ' · SSH ' + w.sshUser + ' / ' + w.sshPort),
    '', '这些主机将加入原 inventory 的 kube_node 组。原 group_vars、host_vars、控制面、etcd 和离线资源继续沿用。',
    '', '## WSL 节点的 GPU 配置', '',
    '预览和执行 `--apply` 时，脚本都会通过原控制机的 Ansible 和 SSH 逐台识别本批新主机。普通 Linux 节点沿用原配置。探测失败或配置冲突时，脚本停止并保留原 inventory。',
    '', '仅对 WSL 节点，脚本将以下两个标签合并到 kubelet 的 `--node-labels` 参数。节点首次注册时就带有这些标签，GPU Operator 会跳过该节点的 Linux 驱动和 Toolkit 部署。', '',
    '- `nvidia.com/gpu.deploy.driver=false`',
    '- `nvidia.com/gpu.deploy.container-toolkit=false`',
    '', '脚本不会声明节点有 GPU，也不会安装 Toolkit。若要在 WSL 中使用 GPU，请先核对 Windows 驱动及 WSL 内的 Toolkit 和容器运行时配置。绕过扩容包直接执行 `kubeadm join` 不会自动添加这些标签。',
    '', '在 WSL2 中使用 GPU 时，请配置 Toolkit 和 CDI。仅当 /dev/dxg 存在且 nvidia-smi 检测到一张 NVIDIA GPU 时，脚本才会添加 platform.coding.com/gpu-discovery=wsl-dxg 标签。使用平台 Harbor 时，DRA 兼容插件会根据该标签选择节点，检查设备后上报 GPU 数量。',
    '', '## 原控制机上的执行步骤', '',
    '1. 准备原 Linux 控制机、Kubespray checkout（含 facts.yml 和 scale.yml）、原 Ansible/PyYAML 环境及 SSH 密钥。确认新主机操作系统受该版本支持，具备 sudo、集群网络和镜像/软件源访问。保留原离线资源、SSH 跳板及 Vault 配置。',
    '2. 脚本支持静态 INI inventory 和 YAML inventory（all.hosts 与 all.children.kube_node.hosts，或顶层 kube_node.hosts）。使用独立目录解压此包，切换到原 checkout。使用原文件的实际路径执行以下预览命令。',
    '', '    python3 /path/to/bundle/worker_inventory.py inventory/原集群/hosts.yaml', '',
    '3. 核对新增节点名称、IP 和 WSL 识别结果。在预览命令后追加 `--apply`，脚本会再次检查所有控制面身份、有效 inventory 地址和主机名，校验通过后备份原文件并原子写入。',
    '4. 按脚本打印的命令运行 facts.yml 收集全体节点事实，再用 scale.yml --limit 仅扩容本批工作节点。中途中断时先核对原 inventory 和已加入的机器，再重跑打印的 playbook。',
    '5. 在平台的节点管理页查看登记状态。平台以新节点 UID、名称、InternalIP 和 Ready 条件核对结果。超时后可以重新检查。',
  ].join('\n')
  return [{ path: 'workers.json', content: manifest }, { path: 'worker_inventory.py', content: script },
    { path: 'README.md', content: instructions }]
}
