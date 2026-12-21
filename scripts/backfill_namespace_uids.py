#!/usr/bin/env python3
"""核对历史命名空间分配。默认只读，写入必须提供已复核的批次摘要。"""
import argparse
import collections
import datetime as dt
import hashlib
import json
import os
import re
import subprocess
import sys

# 只读取已知应用资源的元数据。不读取 Secret，遇到这类台账转人工核对。
KINDS = {
    "ConfigMap": "v1", "Service": "v1", "PersistentVolumeClaim": "v1",
    "Deployment": "apps/v1", "StatefulSet": "apps/v1",
    "HorizontalPodAutoscaler": "autoscaling/v2", "ServiceMonitor": "monitoring.coreos.com/v1",
    "HTTPRoute": "gateway.networking.k8s.io/v1", "TCPRoute": "gateway.networking.k8s.io/v1",
}
SA_NS = "platform-system"


def inventory(cur, cluster, lock=False):
    def select(sql):
        cur.execute(sql + (" FOR UPDATE" if lock else ""), (cluster,))
        return list(cur.fetchall())

    rows = select("""
        SELECT n.id,n.cluster_id,n.namespace,n.tenant_id,n.role_template_id,n.namespace_uid,
               n.lifecycle,n.lifecycle_error,n.expires_at,UNIX_TIMESTAMP(n.create_time) AS assigned,
               t.name AS tenant,t.service_account,r.name AS role_name,c.cluster_name
        FROM platform_tenant_namespace n
        JOIN k8s_cluster c ON c.cluster_id=n.cluster_id AND c.enabled=1 AND c.deleted_at IS NULL
        LEFT JOIN platform_tenant t ON t.id=n.tenant_id AND t.status=1 AND t.deleted_at IS NULL
        LEFT JOIN platform_rbac_template r ON r.id=n.role_template_id AND r.deleted_at IS NULL
        WHERE n.cluster_id=%s ORDER BY n.namespace,n.id""")
    if not rows or any(r["cluster_id"] != cluster for r in rows):
        raise ValueError("集群不存在、未启用或没有分配记录")
    cur.execute("""SELECT column_name FROM information_schema.columns
                   WHERE table_schema=DATABASE() AND table_name='platform_application'
                   AND column_name IN ('allocation_id','namespace_uid')""")
    binding = "a.allocation_id,a.namespace_uid," if cur.fetchall() else ""
    apps = select(f"""
        SELECT a.id,a.tenant_id,a.namespace,a.live_release_no,a.status,{binding}
               UNIX_TIMESTAMP(a.created_at) AS created,
               ar.api_version,ar.kind,ar.namespace AS resource_ns,ar.name,ar.object_uid
        FROM platform_application a LEFT JOIN platform_application_resource ar
          ON ar.app_id=a.id AND ar.revision=a.live_release_no
        WHERE a.cluster_id=%s AND a.deleted_at IS NULL ORDER BY a.id,ar.id""")
    middleware = select("""SELECT id,tenant_id,namespace FROM platform_middleware_instance
                           WHERE cluster_id=%s AND deleted_at IS NULL ORDER BY id""")
    history = select("""
        SELECT s.allocation_id,s.namespace_uid AS uid FROM platform_snapshot_run s
        JOIN platform_tenant_namespace n ON n.id=s.allocation_id
        WHERE n.cluster_id=%s AND s.namespace_uid IS NOT NULL ORDER BY s.id""")
    history += select("""
        SELECT q.allocation_id,q.gpu_namespace_uid AS uid FROM platform_namespace_request q
        JOIN platform_tenant_namespace n ON n.id=q.allocation_id
        WHERE n.cluster_id=%s AND q.gpu_namespace_uid IS NOT NULL ORDER BY q.id""")
    return rows, apps, middleware, history


def kubectl(context, *args):
    cmd = ["kubectl", "--context", context, "--request-timeout=12s", "get", *args]
    return subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                          check=True, timeout=30).stdout


def resource_key(app):
    return app["namespace"], app["kind"], app["name"]


def resource_ref(app):
    kind = app["kind"]
    if (kind not in KINDS or app["api_version"] != KINDS[kind]
            or app["resource_ns"] != app["namespace"]
            or not re.fullmatch(r"[a-z0-9][a-z0-9.-]*", app["name"] or "")):
        return None
    group, _, _ = KINDS[kind].rpartition("/")
    return kind.lower() + ("." + group if group else "") + "/" + app["name"]


def live_inventory(context, data):
    rows, apps, _, _ = data

    def items(*args):
        return json.loads(kubectl(context, *args, "-o", "json"))["items"]

    bindings = collections.defaultdict(list)
    for b in items("rolebindings.rbac.authorization.k8s.io", "-A"):
        meta = b["metadata"]
        if meta["name"].startswith("tn-") or any(
                s.get("namespace") == SA_NS and s.get("name", "").startswith("tn-")
                for s in b.get("subjects") or []):
            bindings[meta["namespace"]].append(b)
    accounts = {s["metadata"]["name"]: s["metadata"] for s in
                items("serviceaccounts", "-n", SA_NS) if not s["metadata"].get("deletionTimestamp")}
    spaces = {row["namespace"] for row in rows}
    refs = collections.defaultdict(set)
    for app in apps:
        ns = app["namespace"]
        ref = resource_ref(app)
        if ref and ns in spaces and re.fullmatch(r"[a-z0-9][a-z0-9-]*", ns):
            refs[ns].add(ref)
    resources = {}
    columns = (r"custom-columns=NS:.metadata.namespace,K:.kind,N:.metadata.name,U:.metadata.uid,"
               r"A:.metadata.labels.platform\.coding/app,D:.metadata.deletionTimestamp")
    for ns, targets in refs.items():
        output = kubectl(context, "-n", ns, *sorted(targets), "--ignore-not-found",
                         "--no-headers", "-o", columns)
        for line in output.splitlines():
            space, kind, name, uid, owner, deleting = line.split()
            resources[space, kind, name] = (uid, owner, deleting)
    # 最后读空间，避免查询其子资源期间出现同名重建而仍使用旧的 UID。
    namespaces = {n["metadata"]["name"]: n for n in items("namespaces")}
    return namespaces, bindings, accounts, resources


def verify_binding(row, bindings, accounts, evidence, reasons):
    sa = "tn-" + (row["service_account"] or "")
    if not row["service_account"] or not row["role_name"] or sa not in accounts:
        reasons.append("租户、SA 或角色模板无效")
        return
    evidence["sa"] = accounts[sa]["uid"]
    expected_role = {"apiGroup": "rbac.authorization.k8s.io", "kind": "ClusterRole",
                     "name": "tn-tpl-" + row["role_name"]}
    expected_subject = {"kind": "ServiceAccount", "name": sa, "namespace": SA_NS}
    if len(bindings) != 1:
        reasons.append(f"租户 RoleBinding 有 {len(bindings)} 个，应为 1 个")
        return
    b = bindings[0]
    meta = b["metadata"]
    evidence["binding"] = meta["uid"]
    if (meta["name"] != sa or meta.get("deletionTimestamp") or b["roleRef"] != expected_role
            or b.get("subjects") != [expected_subject]):
        reasons.append(f"RoleBinding 与 {sa} / {expected_role['name']} 不符")


def verify_apps(row, apps, resources, evidence, reasons):
    for app in apps:
        if (app["tenant_id"] != row["tenant_id"] or not app["created"]
                or not row["assigned"] or app["created"] < row["assigned"]
                or app.get("allocation_id") not in (None, row["id"])
                or app.get("namespace_uid") not in (None, evidence["uid"])):
            reasons.append(f"应用 {app['id']} 归属或创建时间冲突")
            continue
        if app["status"] in ("DEPLOYING", "DELETING") or not resource_ref(app):
            reasons.append(f"应用 {app['id']} 正在变更、缺少台账或资源无法核验")
            continue
        obj = resources.get(resource_key(app))
        if (not obj or obj[0] == "<none>" or obj[1] != app["id"] or obj[2] != "<none>"
                or (app["object_uid"] is not None and app["object_uid"] != obj[0])):
            reasons.append(f"{app['kind']}/{app['name']} 缺失、删除中或归属不符")
            continue
        evidence["objects"].append(obj[0])


def review(data, live, cluster_uid=None):
    rows, apps, middleware, history = data
    namespaces, bindings, accounts, resources = live
    system_uid = namespaces["kube-system"]["metadata"]["uid"]
    if cluster_uid is not None and system_uid != cluster_uid:
        raise ValueError("kube-system UID 与指定值不符，请核对集群")
    counts = collections.Counter(r["namespace"] for r in rows)
    results, anchors = [], []
    for row in rows:
        ns = row["namespace"]
        obj = namespaces.get(ns, {})
        meta = obj.get("metadata", {})
        uid = meta.get("uid")
        reasons = []
        label = meta.get("labels", {}).get("platform.ackcp.cloud/allocation-id")
        proof = dict(uid=uid, created=meta.get("creationTimestamp"), allocation=label, objects=[])
        if row["namespace_uid"]:
            if row["namespace_uid"] != uid:
                raise ValueError(f"{ns} 已记录的 UID 与集群不符或空间缺失，整批停止")
            anchors.append(ns)
            results.append(("EXISTING", row, proof, []))
            continue
        if label is not None and label != row["id"]:
            reasons.append("空间上的分配 ID 不符")
        if (counts[ns] != 1 or row["lifecycle"] != "ACTIVE" or row["expires_at"] is not None
                or row["lifecycle_error"]):
            reasons.append("非独占、非正常使用或非永久分配")
        if (not uid or len(uid) > 64 or not proof["created"] or meta.get("deletionTimestamp")
                or obj.get("status", {}).get("phase") != "Active"):
            reasons.append("空间缺失、正在删除或状态异常")
        else:
            created = dt.datetime.fromisoformat(proof["created"].replace("Z", "+00:00"))
            if not row["assigned"] or created.timestamp() > row["assigned"]:
                assigned = (dt.datetime.fromtimestamp(row["assigned"], dt.timezone.utc).isoformat()
                            if row["assigned"] else "未知")
                reasons.append(f"空间创建晚于分配或缺少分配时间（创建 {proof['created']}，分配 {assigned}）")
        if any(h["allocation_id"] == row["id"] and h["uid"] and h["uid"] != uid for h in history):
            reasons.append("历史快照或 GPU 申请记录的 UID 冲突")
        if any(m["namespace"] == ns and m["tenant_id"] != row["tenant_id"] for m in middleware):
            reasons.append("中间件租户冲突")
        verify_binding(row, bindings.get(ns, []), accounts, proof, reasons)
        verify_apps(row, [a for a in apps if a["namespace"] == ns], resources, proof, reasons)
        results.append(("REVIEW" if reasons else "READY", row, proof, list(dict.fromkeys(reasons))))
    if not anchors and not cluster_uid:
        raise ValueError("没有已记录 UID 可核对集群，请指定可信的 --kube-system-uid")
    payload = json.dumps([system_uid, data, results], sort_keys=True, default=str)
    return results, hashlib.sha256(payload.encode()).hexdigest()


UPDATE = """UPDATE platform_tenant_namespace SET namespace_uid=%s
            WHERE id=%s AND cluster_id=%s AND tenant_id=%s AND namespace=%s
              AND lifecycle='ACTIVE' AND expires_at IS NULL
              AND (namespace_uid IS NULL OR OCTET_LENGTH(namespace_uid)=0)"""


def run(db, context, cluster, cluster_uid=None, apply=None):
    try:
        cur = db.cursor()
        cur.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
        data = inventory(cur, cluster)
        results, digest = review(data, live_inventory(context, data), cluster_uid)
        db.rollback()
        print(f"{data[0][0]['cluster_name']} ({cluster})  context={context}")
        ready = []
        for state, row, proof, reasons in results:
            ns = row["namespace"]
            apps = [a for a in data[1] if a["namespace"] == ns]
            extra = ""
            if apps:
                extra = (f" 应用资源匹配 {len(proof['objects'])}/{len(apps)}"
                         f"（有历史 UID {sum(bool(a['object_uid']) for a in apps)}）")
            if state == "READY":
                ready.append((proof["uid"], row["id"], cluster, row["tenant_id"], ns))
            if reasons:
                extra += " " + "，".join(reasons)
            print(f"{state:8} {row['tenant']}/{ns} 分配={row['id']} UID={proof['uid']}{extra}")
        print(dict(collections.Counter(r[0] for r in results)))
        if apply is None:
            print("只读预检，未写库。")
            if ready:
                print("批次摘要", digest)
            return
        if not ready or apply != digest:
            raise ValueError("没有可补齐记录或批次摘要已变化，请重新预检")

        # 先复查集群，再短事务内锁定并比对数据库证据。遇到任意冲突整批回滚。
        fresh = live_inventory(context, data)
        cur.execute("START TRANSACTION")
        locked = inventory(cur, cluster, lock=True)
        if locked != data or review(locked, fresh, cluster_uid)[1] != digest:
            raise ValueError("复核时分配或资源信息发生变化，请重新预检")
        for args in ready:
            if cur.execute(UPDATE, args) != 1:
                raise ValueError(f"{args[-1]} 分配已变化，整批回滚")
        db.commit()
        print(f"已补齐 {len(ready)} 条分配，未修改应用或集群资源。")
    finally:
        db.rollback()


def main():
    import pymysql

    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--cluster-id", required=True)
    parser.add_argument("--context", required=True, help="目标集群的 kubectl context")
    parser.add_argument("--kube-system-uid", help="无已知分配 UID 时，须从可信记录提供")
    parser.add_argument("--apply", metavar="DIGEST", help="仅写入已复核批次中 READY 的记录")
    args = parser.parse_args()
    try:
        db = pymysql.connect(host=os.environ["MYSQL_HOST"], port=int(os.getenv("MYSQL_PORT", "3306")),
                             user=os.environ["MYSQL_USER"], password=os.environ["MYSQL_PASSWORD"],
                             database=os.environ["MYSQL_DATABASE"], charset="utf8mb4",
                             cursorclass=pymysql.cursors.DictCursor, autocommit=False,
                             connect_timeout=5, read_timeout=20, write_timeout=10)
        try:
            run(db, args.context, args.cluster_id, args.kube_system_uid, args.apply)
        finally:
            db.close()
    except pymysql.MySQLError as exc:
        sys.exit(f"MySQL 操作失败，错误码 {exc.args[0]}，请核对连接、权限与表结构")
    except (OSError, subprocess.SubprocessError) as exc:
        sys.exit(f"kubectl 查询失败（{type(exc).__name__}），请核对 context、连接和读取权限")
    except (ValueError, KeyError) as exc:
        sys.exit(f"停止执行，请检查输入和核对结果。{exc}")


if __name__ == "__main__":
    main()
