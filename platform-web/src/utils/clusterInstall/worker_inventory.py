"""在原 Kubespray 控制机上校验并追加工作节点。依赖原环境的 Ansible 和 PyYAML。"""
import argparse
import copy
from contextlib import contextmanager
import ipaddress
import json
import os
import re
import shlex
import socket
import stat
import subprocess
import tempfile
from pathlib import Path
from typing import NamedTuple

import yaml


WSL_GPU_LABELS = ("nvidia.com/gpu.deploy.driver", "nvidia.com/gpu.deploy.container-toolkit")
WSL_LABEL_FLAG = "--node-labels=" + ",".join(key + "=false" for key in WSL_GPU_LABELS)


def check_identity(controllers, observed, expected):
    if not expected or not controllers or any(observed.get(host) != expected for host in controllers):
        raise ValueError("原 inventory 的控制面未能证明属于登记的集群")


def check_conflicts(effective, workers):
    hostvars = effective["_meta"]["hostvars"]
    aliases = set(hostvars)
    for group in effective.values():
        aliases.update(group.get("hosts", []))
    names = aliases | set(effective)
    addresses = set()
    for alias in aliases:
        variables = hostvars.get(alias, {})
        endpoints = {str(variables[k]) for k in ("ip", "access_ip", "ansible_host") if variables.get(k)}
        for value in endpoints or {alias}:
            if "{{" in value or "{%" in value:
                raise ValueError("无法核对 inventory 中的模板地址: " + alias)
            try:
                addresses.add(str(ipaddress.ip_address(value)))
            except ValueError:
                try:
                    addresses.update(item[4][0] for item in socket.getaddrinfo(value, None))
                except socket.gaierror as error:
                    raise ValueError("无法解析原主机地址: " + value) from error
        addresses.add(alias)
        names.update(str(variables.get(key, "")) for key in ("kube_override_hostname", "override_system_hostname"))
    for worker in workers:
        if worker["name"] in names or worker["ip"] in addresses:
            raise ValueError("主机名或地址冲突: " + worker["name"])
        names.add(worker["name"])
        addresses.add(worker["ip"])


def host_vars(worker, flags=None):
    values = {"ansible_host": worker["ip"], "ip": worker["ip"], "access_ip": worker["ip"],
              "ansible_user": worker["sshUser"], "ansible_port": worker["sshPort"]}
    if flags and worker["name"] in flags:
        values["kubelet_custom_flags"] = flags[worker["name"]]
    return values


def merge(doc, workers, flags=None):
    if doc["all"].get("hosts") is None:
        doc["all"]["hosts"] = {}
    hosts = doc["all"]["hosts"]
    group = doc["all"]["children"]["kube_node"]
    if group.get("hosts") is None:
        group["hosts"] = {}
    for worker in workers:
        name = worker["name"]
        if name in hosts or name in group["hosts"]:
            raise ValueError("原 inventory 中已有主机 " + name)
        hosts[name] = host_vars(worker, flags)
        group["hosts"][name] = None


def mapping_value(node, key):
    entries = [value for k, value in node.value if k.value == key]
    if len(entries) != 1:
        raise ValueError("不支持的 inventory 结构或重复的键: " + key)
    return entries[0]


def insert_entries(text, node, entries):
    if node.tag == "tag:yaml.org,2002:null" or (isinstance(node, yaml.MappingNode) and not node.value):
        return text[:node.start_mark.index] + " " + json.dumps(entries) + text[node.end_mark.index:]
    if isinstance(node, yaml.MappingNode) and node.flow_style:
        position = node.start_mark.index + 1
        return text[:position] + json.dumps(entries)[1:-1] + ", " + text[position:]
    if not isinstance(node, yaml.MappingNode) or node.flow_style or not node.value:
        raise ValueError("hosts 必须是已有的块式 YAML 映射")
    first = node.value[0][0].start_mark
    position = first.index - first.column
    addition = yaml.safe_dump(entries, sort_keys=False, allow_unicode=True)
    indent = " " * first.column
    return text[:position] + "".join(indent + line + "\n" for line in addition.splitlines()) + text[position:]


def render(original, workers, flags=None):
    # 原文仅插入两个条目块，保留注释、标签、原有标量和文件内其他配置。
    expected = copy.deepcopy(yaml.safe_load(original))
    def locate(text, *keys):
        node = yaml.compose(text)
        for key in keys:
            node = mapping_value(node, key)
        return node

    hosts = {w["name"]: host_vars(w, flags) for w in workers}
    if "kube_node" in expected:
        group = expected["kube_node"]
        if not isinstance(group, dict) or "hosts" not in group:
            raise ValueError("kube_node 缺少 hosts 映射")
        old = group.get("hosts") or {}
        if old.keys() & hosts.keys():
            raise ValueError("原 inventory 中已有目标主机")
        group["hosts"] = {**old, **hosts}
        expanded = insert_entries(original, locate(original, "kube_node", "hosts"), hosts)
    else:
        merge(expected, workers, flags)
        expanded = insert_entries(original, locate(original, "all", "hosts"), hosts)
        expanded = insert_entries(expanded, locate(expanded, "all", "children", "kube_node", "hosts"),
                                  {w["name"]: None for w in workers})
    if yaml.safe_load(expanded) != expected:
        raise ValueError("合并后原有配置发生变化，已停止")
    return expanded


def render_ini(original, workers, flags=None):
    lines = ["", "[kube_node]"]
    for w in workers:
        values = host_vars(w)
        if not all(re.fullmatch(r"[A-Za-z0-9_.-]+", str(v)) for v in [w["name"], *values.values()]):
            raise ValueError("INI 主机条目含非法字符")
        line = w["name"] + " " + " ".join(k + "=" + str(v) for k, v in values.items())
        if flags and w["name"] in flags:
            # INI host values are tokenized first, then parsed as Python literals by Ansible.
            line += " kubelet_custom_flags=" + shlex.quote(json.dumps(flags[w["name"]], separators=(",", ":")))
        lines.append(line)
    return original + "\n".join(lines) + "\n"


def run(*args):
    return subprocess.check_output(args, text=True)


def controller_hosts(effective, group="kube_control_plane"):
    node = effective[group]
    hosts = set(node.get("hosts", []))
    for child in node.get("children", []):
        hosts.update(controller_hosts(effective, child))
    return hosts


def check_merged(effective, workers):
    group = controller_hosts(effective, "kube_node")
    protected = controller_hosts(effective)
    if "etcd" in effective:
        protected.update(controller_hosts(effective, "etcd"))
    for worker in workers:
        name = worker["name"]
        variables = effective["_meta"]["hostvars"].get(name, {})
        if name not in group or name in protected or variables.get("ansible_connection") == "local":
            raise ValueError("合并后的有效主机组或连接方式不匹配: " + name)
        if any(str(variables.get(k)) != str(v) for k, v in host_vars(worker).items()):
            raise ValueError("原 inventory 变量覆盖新增主机的地址或 SSH 参数: " + name)


def probe_controls(inventory, controllers):
    # 读取结构化结果，使控制机的 Ansible 输出格式和颜色不影响判定。
    with tempfile.TemporaryDirectory(prefix="worker-probe-") as directory:
        root = Path(directory)
        destinations = {host: str(root / ("control-" + str(i) + ".json")) for i, host in enumerate(sorted(controllers))}
        command = ["{{ bin_dir | default('/usr/local/bin') }}/kubectl",
                   "--kubeconfig={{ kube_config_dir | default('/etc/kubernetes') }}/admin.conf", "get"]
        tasks = [
            {"name": "读取控制面集群身份", "ansible.builtin.command": {
                "argv": command + ["namespace", "kube-system", "-o", "jsonpath={.metadata.uid}"]},
             "register": "worker_uid", "changed_when": False},
            {"name": "读取控制面节点列表", "ansible.builtin.command": {"argv": command + ["nodes", "-o", "json"]},
             "register": "worker_nodes", "changed_when": False},
            {"name": "保存核对结果到控制机临时目录", "ansible.builtin.copy": {
                "content": "{{ {'uid': worker_uid.stdout, 'nodes': worker_nodes.stdout | from_json} | to_json }}",
                "dest": "{{ worker_probe_destinations[inventory_hostname] }}", "mode": "0600"},
             "delegate_to": "localhost", "become": False, "vars": {"ansible_connection": "local"}},
        ]
        play = {"hosts": "kube_control_plane", "gather_facts": False, "become": True,
                "vars": {"worker_probe_destinations": destinations}, "tasks": tasks}
        playbook = root / "probe.yml"
        playbook.write_text(yaml.safe_dump([play], allow_unicode=True), encoding="utf-8")
        subprocess.run(["ansible-playbook", "-i", str(inventory), str(playbook)], check=True)
        return {host: json.loads(Path(path).read_text(encoding="utf-8")) for host, path in destinations.items()}


@contextmanager
def checked_candidate(inventory, expanded, workers):
    # 在原 inventory 目录解析候选文件，共用该目录的 group_vars / host_vars。
    with tempfile.NamedTemporaryFile(prefix=".worker-preview-", suffix=inventory.suffix, dir=inventory.parent,
                                     delete=False) as candidate:
        candidate.write(expanded.encode("utf-8"))
    try:
        effective_candidate = json.loads(run("ansible-inventory", "-i", candidate.name, "--list"))
        check_merged(effective_candidate, workers)
        yield candidate.name, effective_candidate["_meta"]["hostvars"]
    finally:
        Path(candidate.name).unlink(missing_ok=True)


class WorkerProbe(NamedTuple):
    kernel: str
    wsl_gpu: bool = False


WORKER_PROBE = r"""
kernel=$(uname -sr) || exit 1
if [ -e /proc/sys/fs/binfmt_misc/WSLInterop ]; then kernel="$kernel WSLInterop"; fi
printf '%s\n' "$kernel"
if [ -e /dev/dxg ]; then
    echo CDI_DXG_CHECK
    if command -v nvidia-cdi-hook >/dev/null; then echo CDI_HOST_HOOK_FOUND; fi
    if printf '%s\n' "$kernel" | grep -qi microsoft-standard-wsl2 && [ -c /dev/dxg ] && [ -x /usr/lib/wsl/lib/nvidia-smi ]; then
        ids=$(timeout 8 /usr/lib/wsl/lib/nvidia-smi --query-gpu=uuid --format=csv,noheader 2>/dev/null) || ids=""
        if [ -n "$ids" ] && [ "$(printf '%s\n' "$ids" | wc -l)" -eq 1 ] && printf '%s\n' "$ids" | grep -Eq '^GPU-[a-fA-F0-9-]{36}$'; then
            echo WSL_SINGLE_NVIDIA
        fi
    fi
fi
"""


def read_kernel_probe(name, output):
    kernel, *signals = output.strip().splitlines() or [""]
    single = signals[-1:] == ["WSL_SINGLE_NVIDIA"]
    if single:
        if signals[0] != "CDI_DXG_CHECK" or "microsoft-standard-wsl2" not in kernel.lower():
            raise ValueError("新增节点单卡探测结果异常: " + name)
        signals.pop()
    if signals:
        if signals[0] != "CDI_DXG_CHECK" or signals[1:] not in ([], ["CDI_HOST_HOOK_FOUND"]):
            raise ValueError("新增节点探测结果异常: " + name)
        if "wsl" in kernel.lower():
            found = "已发现 nvidia-cdi-hook" if len(signals) == 2 else "未在 PATH 找到 nvidia-cdi-hook"
            print("提示", name, found + "，请验证宿主机 Toolkit、CDI 及 WSL 测试驱动。")
    return WorkerProbe(kernel, single)


def probe_worker_kernels(inventory, names):
    # 目标机可能尚未安装 Python。直接读取当前内核，避免使用控制机或缓存的 facts。
    with tempfile.TemporaryDirectory(prefix="worker-kernel-") as directory:
        root = Path(directory)
        files = {name: str(root / str(i)) for i, name in enumerate(names)}
        tasks = [
            {"name": "读取新增节点内核", "ansible.builtin.raw": WORKER_PROBE,
             "register": "worker_kernel", "changed_when": False},
            {"name": "保存本批内核信息到控制机", "ansible.builtin.copy": {
                "content": "{{ worker_kernel.stdout | trim }}",
                "dest": "{{ worker_kernel_files[inventory_hostname] }}", "mode": "0600"},
             "delegate_to": "localhost", "become": False, "vars": {"ansible_connection": "local"}},
        ]
        play = {"hosts": names, "gather_facts": False, "become": False,
                "vars": {"worker_kernel_files": files}, "tasks": tasks}
        playbook = root / "kernels.yml"
        playbook.write_text(yaml.safe_dump([play], allow_unicode=True), encoding="utf-8")
        subprocess.run(["ansible-playbook", "-i", str(inventory), str(playbook)], check=True)
        return {name: read_kernel_probe(name, Path(path).read_text(encoding="utf-8"))
                for name, path in files.items() if Path(path).is_file()}


def wsl_flags(name, variables, single=False):
    required = dict.fromkeys(WSL_GPU_LABELS, "false")
    if single:
        required["platform.coding.com/gpu-discovery"] = "wsl-dxg"
    flags = variables.get("kubelet_custom_flags", [])
    labels = variables.get("node_labels", {})
    if not isinstance(flags, list) or not all(isinstance(f, str) for f in flags) or not isinstance(labels, dict):
        raise ValueError(name + " 无法合并 kubelet_custom_flags 或 node_labels，请核对原配置")
    # node_labels 是入群后才执行的 kubectl label --overwrite，不能让它撤销注册时的保护。
    for key, value in required.items():
        if key in labels and labels[key] != value:
            raise ValueError(name + " 的 node_labels 与 WSL 跳过策略冲突: " + key)
    args = shlex.split(" ".join(flags))
    if "--" in args:
        raise ValueError(name + " 的 kubelet_custom_flags 含参数终止符，无法追加标签")
    existing = set()
    for i, arg in enumerate(args):
        if arg == "--node-labels":
            if i + 1 >= len(args) or args[i + 1].startswith("--"):
                raise ValueError(name + " 的 --node-labels 参数缺少值")
            value = args[i + 1]
        elif arg.startswith("--node-labels="):
            value = arg.split("=", 1)[1]
        else:
            continue
        for item in value.split(","):
            key, _, setting = item.partition("=")
            key = key.strip()
            if "{{" in item or "{%" in item:
                raise ValueError(name + " 的 --node-labels 无法静态核对")
            if key in required:
                if setting.strip() != required[key]:
                    raise ValueError(name + " 的 --node-labels 与 WSL 跳过策略冲突: " + key)
                existing.add(key)
    # kubelet 的 --node-labels 可重复指定，保留原有参数及其他注册标签。
    missing = [key + "=" + value for key, value in required.items() if key not in existing]
    return flags + ["--node-labels=" + ",".join(missing)] if missing else flags


def registration_flags(kernels, variables, names):
    result = {}
    for name in names:
        kernel, single = kernels.get(name, WorkerProbe(""))
        if not re.fullmatch(r"Linux \S+(?: WSLInterop)?", kernel):
            raise ValueError("未能确认新增节点的 Linux 内核，请核对 SSH 和 uname 输出: " + name)
        if "wsl" in kernel.lower():
            result[name] = wsl_flags(name, variables[name], single)
    return result


def apply(inventory, plan, commit):
    if inventory.is_symlink() or not inventory.is_file() or not Path("scale.yml").is_file():
        raise ValueError("请从原 Kubespray checkout 运行，并指定原 inventory 常规文件")
    original = inventory.read_bytes()
    workers = plan["workers"]
    if inventory.suffix.lower() in (".yaml", ".yml"):
        renderer = render
    elif inventory.suffix.lower() == ".ini":
        renderer = render_ini
    else:
        raise ValueError("请指定 .yaml、.yml 或 .ini 静态 inventory")
    expanded = renderer(original.decode("utf-8"), workers)
    effective = json.loads(run("ansible-inventory", "-i", str(inventory), "--list"))
    check_conflicts(effective, workers)
    controllers = controller_hosts(effective)
    probes = probe_controls(inventory, controllers)
    check_identity(controllers, {host: result["uid"] for host, result in probes.items()}, plan["clusterUid"])
    wanted_names = {w["name"] for w in workers}
    wanted_ips = {w["ip"] for w in workers}
    for node in (node for probe in probes.values() for node in probe["nodes"]["items"]):
        addresses = {a["address"] for a in node.get("status", {}).get("addresses", []) if a["type"] == "InternalIP"}
        if node["metadata"]["name"] in wanted_names or addresses & wanted_ips:
            raise ValueError("集群现有节点名称或地址冲突: " + node["metadata"]["name"])
    with checked_candidate(inventory, expanded, workers) as (path, variables):
        kernels = probe_worker_kernels(path, sorted(wanted_names))
        flags = registration_flags(kernels, variables, wanted_names)
    if flags:
        templates = Path("roles/kubernetes/node/templates").glob("kubelet.env*.j2")
        if not any("kubelet_custom_flags" in p.read_text(encoding="utf-8") for p in templates):
            raise ValueError("原 Kubespray 的 kubelet 模板未找到 kubelet_custom_flags，无法保证 WSL 首次注册标签")
        expanded = renderer(original.decode("utf-8"), workers, flags)
        with checked_candidate(inventory, expanded, workers) as (_, final):
            for name, expected in flags.items():
                if final[name].get("kubelet_custom_flags") != expected or wsl_flags(name, final[name], kernels[name].wsl_gpu) != expected:
                    raise ValueError(name + " 的 kubelet_custom_flags 被覆盖，请核对原 host_vars")
    for w in workers:
        name = w["name"]
        status = "WSL 首次注册 " + WSL_LABEL_FLAG if name in flags else "沿用原 kubelet 配置"
        if kernels[name].wsl_gpu:
            status += ",platform.coding.com/gpu-discovery=wsl-dxg"
        print("+", name, w["ip"], "kube_node", kernels[name].kernel, status, flush=True)
    if not commit:
        print("校验通过，使用 --apply 再次校验并写入。")
        return
    import fcntl
    # 所有扩容包共享同一路径的锁，避免两次校验同时通过后覆盖另一批节点。
    with open(inventory.with_name("." + inventory.name + ".workers.lock"), "a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if inventory.read_bytes() != original:
            raise ValueError("校验期间原 inventory 已发生变化，请重新预览")
        with tempfile.NamedTemporaryFile(prefix="." + inventory.name + ".backup-", dir=inventory.parent, delete=False) as backup:
            backup.write(original)
        print("原文件备份", backup.name)
        with tempfile.NamedTemporaryFile(dir=inventory.parent, delete=False) as candidate:
            candidate.write(expanded.encode("utf-8"))
            os.fchmod(candidate.fileno(), stat.S_IMODE(inventory.stat().st_mode))
        try:
            os.replace(candidate.name, inventory)
        finally:
            Path(candidate.name).unlink(missing_ok=True)
    target = shlex.quote(str(inventory))
    print("ansible-playbook -i", target, "-b facts.yml")
    print("ansible-playbook -i", target, "-b scale.yml --limit", shlex.quote(",".join(w["name"] for w in workers)))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("inventory", type=Path)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    plan = json.loads(Path(__file__).with_name("workers.json").read_text(encoding="utf-8"))
    apply(args.inventory, plan, args.apply)
