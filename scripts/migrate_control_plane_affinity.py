#!/usr/bin/env python3
"""核对已确认原始配置中没有控制面排除规则的应用 Deployment。默认只读。"""
import argparse
import hashlib
import json
import subprocess
import sys

REQUIRED = "requiredDuringSchedulingIgnoredDuringExecution"
KEYS = ("node-role.kubernetes.io/control-plane", "node-role.kubernetes.io/master")
BASE = "/spec/template/spec/affinity"


def removal_path(affinity):
    """只识别旧平台单独生成的那一组硬约束，不猜测混合规则或手写条件。"""
    node = affinity.get("nodeAffinity") or {}
    required = node.get(REQUIRED) or {}
    terms = required.get("nodeSelectorTerms") or []
    if not any(expr.get("key") in KEYS and expr.get("operator") == "DoesNotExist"
               for term in terms for expr in term.get("matchExpressions", [])):
        return None
    original = {"nodeSelectorTerms": [{"matchExpressions": [
        {"key": key, "operator": "DoesNotExist"} for key in KEYS]}]}
    if required != original:
        raise ValueError("存在其他硬约束或部分角色匹配，请人工核对原始模板")
    if len(node) > 1:
        return BASE + "/nodeAffinity/" + REQUIRED
    if len(affinity) > 1:
        return BASE + "/nodeAffinity"
    return BASE


def inspect(obj, namespace, app_id, name):
    meta, spec, status = obj["metadata"], obj["spec"], obj.get("status", {})
    labels = meta.get("labels", {})
    if (obj.get("kind") != "Deployment" or meta["namespace"] != namespace or meta["name"] != name
            or not meta.get("uid") or not meta.get("resourceVersion") or meta.get("ownerReferences")
            or meta.get("deletionTimestamp") or labels.get("platform.coding/app") != app_id
            or not labels.get("platform.coding/app-node") or labels.get("platform.coding/managed") != "true"
            or labels.get("app.kubernetes.io/managed-by") != "k8s-cloud-platform"):
        raise ValueError(f"{name} 归属不符、正在删除或由其他控制器管理")
    count = spec.get("replicas", 1)
    if (spec.get("paused") or status.get("observedGeneration") != meta["generation"]
            or any(status.get(k, 0) != count for k in
                   ("replicas", "updatedReplicas", "availableReplicas", "readyReplicas"))):
        raise ValueError(f"{name} 暂停中、尚未完成发布或副本未就绪，请稍后重试")
    path = removal_path(spec["template"]["spec"].get("affinity") or {})
    if path and spec.get("strategy", {}).get("type") != "RollingUpdate":
        raise ValueError(f"{name} 不是滚动更新，请单独安排维护")
    # generation 覆盖模板修改，UID 防同名重建。状态刷新不影响计划摘要。
    return name, meta["uid"], meta["generation"], path


def kubectl(*args):
    result = subprocess.run(["kubectl", *args], capture_output=True, text=True, encoding="utf-8", timeout=210)
    if result.returncode:
        # 不回显可能包含工作负载配置的 kubectl 错误正文。
        raise RuntimeError(f"kubectl 执行失败，退出码 {result.returncode}。请核对上下文、权限和发布状态")
    return result.stdout.strip()


def migrate(opts):
    context = opts.context or kubectl("config", "current-context")
    if not context or not opts.app_id.strip():
        raise ValueError("缺少集群上下文或应用 ID")
    prefix = ["--context", context, "-n", opts.namespace]
    print(f"上下文 {context}，命名空间 {opts.namespace}，应用 {opts.app_id}")

    def load(name):
        obj = json.loads(kubectl(*prefix, "get", "deployment", name, "-o", "json"))
        return inspect(obj, opts.namespace, opts.app_id, name), obj["metadata"]["resourceVersion"]

    plan = []
    for name in dict.fromkeys(opts.deployments):
        if not name or name.startswith("-") or "/" in name:
            raise ValueError("请逐个指定 Deployment 名称")
        entry, _ = load(name)
        print(name, "待核对旧规则" if entry[-1] else "已就绪，无旧规则")
        if entry[-1]:
            plan.append(entry)
    if not plan:
        return 0
    digest = hashlib.sha256(json.dumps([prefix, opts.app_id, plan]).encode()).hexdigest()[:16]
    if not opts.apply:
        print(f"请核对上述服务的原始应用配置。确认旧规则由平台注入后，用相同参数追加 --apply {digest}")
        return 2
    if opts.apply != digest:
        raise ValueError("对象或计划已变化，请重新只读核对")

    for entry in plan:
        name, uid, generation, path = entry
        current, version = load(name)
        if current != entry:
            raise ValueError(f"{name} 已变化，停止后续操作")
        patch = [{"op": "test", "path": "/metadata/uid", "value": uid},
                 {"op": "test", "path": "/metadata/resourceVersion", "value": version},
                 {"op": "remove", "path": path}]
        print(f"正在清理 {name} 并等待滚动更新", flush=True)
        kubectl(*prefix, "patch", "deployment", name, "--type=json", "-p", json.dumps(patch), "-o", "name")
        kubectl(*prefix, "rollout", "status", f"deployment/{name}", "--timeout=180s")
        after, _ = load(name)
        if after != (name, uid, generation + 1, None):
            raise ValueError(f"{name} 版本或规则与预期不一致，停止后续操作")
        print(f"{name} 已就绪，无旧规则")
    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--context", help="默认使用 kubectl 当前上下文")
    parser.add_argument("-n", "--namespace", required=True)
    parser.add_argument("--app-id", required=True)
    parser.add_argument("--apply", metavar="摘要", help="指定本轮只读检查给出的摘要，逐个滚动更新")
    parser.add_argument("deployments", nargs="+")
    try:
        sys.exit(migrate(parser.parse_args()))
    except (ValueError, RuntimeError, OSError, KeyError, subprocess.TimeoutExpired) as error:
        print(f"停止。{error}", file=sys.stderr)
        sys.exit(1)
