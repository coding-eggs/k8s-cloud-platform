#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把组件/中间件用到的镜像同步进平台 Harbor（项目 / 上游 endpoint / 复制规则一条龙）。

背景（细节见 docs/development/image-registry.md）：
  * 平台只改写镜像地址，镜像本身靠 Harbor 的复制规则搬进来；
  * 落点约定是 ``<harbor>/<上游主机>/<仓库>``，也就是「一个上游一个项目」，
    所以规则的 ``dest_namespace`` = 上游主机名，``dest_namespace_replace_count`` = 0
    （默认的 -1 会把源路径第一段替换掉）；
  * Harbor 的资源过滤器是 **AND** 语义：一条规则里放两个 name（或两个 tag）过滤器
    = 什么都匹配不到，因此本脚本**一个仓库 + 一个 tag 一条规则**。

用法（在能访问 Harbor 的机器上跑，Python 3.8+；Tekton 缺少仅按摘要发布的镜像时需 Skopeo 或 Docker Buildx）：
    export HARBOR_URL=https://harbor.ackcp.cloud
    export HARBOR_ADMIN_PASSWORD='...'          # 平台生成的，存在 Secret harbor/platform-harbor-secrets
    python3 scripts/harbor-replication.py --all
    python3 scripts/harbor-replication.py --images docker.io/nacos/nacos-peer-finder-plugin:1.1 quay.io/strimzi/buildah:1.3.0 --trigger
    python3 scripts/harbor-replication.py --tekton --dry-run  # 离线列出 Operator 和流水线运行时镜像
    python3 scripts/harbor-replication.py --tekton --trigger  # 只补齐缺失镜像并逐个校验
    python3 scripts/harbor-replication.py --tekton --verify   # 只读核对
    python3 scripts/harbor-replication.py --tekton --tekton-profile all --trigger  # 含扩展组件
    python3 scripts/harbor-replication.py --gpu-operator --dry-run  # 整卡基础镜像与 NFD
    python3 scripts/harbor-replication.py --gpu-operator --trigger  # 只补缺失标签，校验摘要
    python3 scripts/harbor-replication.py --gpu-operator --gpu-full --trigger  # 含全部已锁定的 Linux 驱动
    python3 scripts/harbor-replication.py --gpu-operator --gpu-full --verify
    python3 scripts/harbor-replication.py --gpu-operator --gpu-driver-os ubuntu24.04 --trigger
    python3 scripts/harbor-replication.py --calico --dry-run  # 仅列出扩容用的五个镜像和摘要
    python3 scripts/harbor-replication.py --calico --trigger  # 串行补齐并校验
    python3 scripts/harbor-replication.py --calico --verify   # 只核对目标摘要
    python3 scripts/harbor-replication.py --calico --trigger --copy-from docker.m.daocloud.io  # 需 skopeo
    python3 scripts/harbor-replication.py --dry-run            # 只看会做什么
    python3 scripts/harbor-replication.py --only quay.io --trigger
    python3 scripts/harbor-replication.py --status             # 看最近的执行结果
    python3 scripts/harbor-replication.py --stop               # 停掉正在跑的复制执行
    python3 scripts/harbor-replication.py --delete-policy NAME # 删规则（删 IMAGES 条目**不会**删 Harbor 里的规则）
    python3 scripts/harbor-replication.py --delete-repo P/R    # 删仓库及其全部 tag

维护：常规镜像更新 ``IMAGES`` 后重跑 ``--all``。Tekton 运行时与 Chart 共用 ``TEKTON_MANIFEST``。
GPU 和扩容用的 Calico 分别维护
``GPU_MANIFEST`` 和 ``CALICO_WORKER_IMAGES``，使用各自的定向同步命令。
已存在的项目/endpoint/规则会被跳过或更新，不会重复创建。
"""

import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter
from pathlib import Path
from typing import NamedTuple, Optional

# ---------------------------------------------------------------------------
# 平台支持的集群 patch 版本（与 platform-web/src/utils/clusterInstall/kubespray.ts 的
# KUBE_VERSIONS 同源，kubespray 升级时两边一起看）。
#
# 为什么需要它：kube-prometheus-stack 的 CRD 升级 Job 把**集群的 K8s 版本**当 kubectl
# 镜像的 tag（chart 的 crds/templates/upgrade/job.yaml：`tag | default
# .Capabilities.KubeVersion.Version`）。同一份 chart 装到不同版本的集群要不同的镜像。
#
# ⚠️ 这里**逐 tag 枚举**，不用 `v1.35.*` 这种通配：2026-11-17 实测，加了三条通配规则后
#    同步完 Harbor 里仍然只有一个 tag —— registry.k8s.io 是 redirector（307 到
#    europe-west3-docker.pkg.dev），复制规则的通配枚举拿不到完整 tag 列表。
# ---------------------------------------------------------------------------
KUBE_VERSIONS = [
    '1.37.4',  # 现有集群升级后的 Prometheus CRD Job
    '1.36.4', '1.36.3', '1.36.2', '1.36.1', '1.36.0',
    '1.35.8', '1.35.7', '1.35.6', '1.35.5', '1.35.4', '1.35.3', '1.35.2', '1.35.1', '1.35.0',
    '1.34.11', '1.34.10', '1.34.9', '1.34.8', '1.34.7', '1.34.6', '1.34.5',
    '1.34.4', '1.34.3', '1.34.2', '1.34.1', '1.34.0',
]

# ---------------------------------------------------------------------------
# 需要维护的表：上游 → 仓库:tag。
# 不带 tag 会复制该仓库的**全部** tag（几百个、几十 GB），除非确实要全量，否则请写死 tag；
# 中间件允许创建新版本时（ES / Milvus），把新 tag 加一行再重跑。
# 镜像来自内置 chart 的 values + 中间件适配器里写死的常量；chart 升级后记得跟着改。
#
# ⚠️ 选镜像**优先挑体积小的**（alpine / slim / distroless）。复制规则没有平台过滤，
#    多平台 index 会把 Windows 等用不上的平台一起搬进 Harbor —— eclipse-temurin:21-jre
#    就这样占了 5GB，而构建实际只用其中 linux/amd64 的 110MB。
#    量法见 docs/development/image-registry.md §3.7。
# ---------------------------------------------------------------------------
# Longhorn V1 内置 Chart，包括运行时创建的 CSI 组件、引擎和节点预检工具。
LONGHORN_IMAGES = [
    'longhornio/longhorn-engine:v1.12.2',
    'longhornio/longhorn-manager:v1.12.2',
    'longhornio/longhorn-ui:v1.12.2',
    'longhornio/longhorn-instance-manager:v1.12.2',
    'longhornio/longhorn-share-manager:v1.12.2',
    'longhornio/backing-image-manager:v1.12.2',
    'longhornio/support-bundle-kit:v1.0.5',
    'longhornio/csi-attacher:v4.13.0-20261028',
    'longhornio/csi-provisioner:v5.3.0-20261028',
    'longhornio/csi-node-driver-registrar:v2.18.0-20261028',
    'longhornio/csi-resizer:v2.3.0-20261028',
    'longhornio/csi-snapshotter:v8.7.0-20261028',
    'longhornio/livenessprobe:v2.20.0-20261028',
    'library/busybox:1.37.0',
]

IMAGES = {
    'docker.io': [
        *LONGHORN_IMAGES,
        'bats/bats:1.14.0',
        'bitnamilegacy/etcd:3.5.21-debian-12-r6',   # Milvus 内置 etcd（适配器显式钉版本）
        'bitnamilegacy/rabbitmq-cluster-operator:2.16.1-debian-12-r0',
        'bitnamilegacy/rmq-default-credential-updater:1.0.8-debian-12-r0',
        'chrislusf/seaweedfs:4.48',
        'grafana/grafana:13.2.4-distroless',
        'grafana/tempo:3.1.0',
        'istio/install-cni:1.31.3',
        'istio/pilot:1.31.3',
        # proxyv2：istio-gateway 的 Deployment 写的是 `image: auto`，由 istiod 注入时
        # 按 global.hub 拼成 <hub>/proxyv2:<tag> —— 不搬这个，网关 Pod 拉不到镜像
        'istio/proxyv2:1.31.3',
        'istio/ztunnel:1.31.3',
        'library/busybox:latest',
        # 平台自身四个镜像的**基础镜像**：platform-api / platform-auth / k8s-server 用
        # eclipse-temurin，platform-web 用 nginx。它们的 Dockerfile 里 FROM 直接写 Harbor 地址，
        # 不搬这两个的话构建就得回 docker.io —— 内网构建机直接失败。
        'library/eclipse-temurin:21-jre',
        'library/nginx:1.27-alpine',
        # 流水线预设节点的默认镜像（BuildStep / BuildPreset / GitCloneNode / ImagePushNode 里写死的那几个）
        'alpine/git:2.45.2',
        # go 只有这一个：预设与节点默认统一用 alpine（1.22 那个又大又慢，已弃用）
        'library/golang:1.23-alpine',
        'library/maven:3.9-eclipse-temurin-21',
        'library/node:20',            # BuildPreset 用（node-build / node-test）
        'library/node:20-alpine',     # NodeBuildNode 的默认
        'library/python:3.12-slim',
        'library/rabbitmq:4.1.3',
        'milvusdb/milvus:v2.6.25',   # 中间件默认版本；建别的版本时把 tag 加到这里
        'milvusdb/milvus-operator:v1.3.15',
        'nacos/nacos-server:v3.2.4',
        'nacos/nacos-peer-finder-plugin:1.1',
        'percona/percona-server:8.4',
        'percona/percona-server-mysql-operator:1.2.0',
        'percona/percona-xtradb-cluster-operator:1.14.1-haproxy',
        'prom/mysqld-exporter:v0.15.1',
    ],
    'quay.io': [
        # 流水线「构建并推送」节点的默认镜像（ImagePushNode 里写死）
        'buildah/stable:v1.35',
        # calico **不纳管**：它必须能先于镜像仓库可用（换 CNI 镜像得先有 CNI），固定走上游 quay.io。
        # 原因见 ChartImagePins 里那段注释；`quay.io` 项目下残留的 calico/* 仓库可以随手清掉。
        # ACME HTTP01 的 solver Pod 由 controller 用 --acme-http01-solver-image 拉起
        'jetstack/cert-manager-acmesolver:v1.21.2',
        'jetstack/cert-manager-cainjector:v1.21.2',
        'jetstack/cert-manager-controller:v1.21.2',
        'jetstack/cert-manager-startupapicheck:v1.21.2',
        'jetstack/cert-manager-webhook:v1.21.2',
        'kiwigrid/k8s-sidecar:2.14.1',
        'opstree/redis:v7.0.15',
        'opstree/redis-exporter:v1.44.0',
        'opstree/redis-operator:v0.27.0',
        'opstree/redis-sentinel:v7.0.15',
        'prometheus-operator/prometheus-operator:v0.94.1',
        # operator 用 --prometheus-config-reloader 传进来，运行时注入 Prometheus（init-config-reloader
        # + config-reloader）和 Alertmanager（config-reloader）两个 STS —— chart 的 image: 字段里
        # 看不到，渲染护栏也扫不到。**最容易漏**，2026-11-17 就是它导致 kps 升级卡住。
        'prometheus-operator/prometheus-config-reloader:v0.94.1',
        'prometheus/alertmanager:v0.34.1',
        'prometheus/node-exporter:v1.12.1-distroless',
        'prometheus/prometheus:v3.15.0-distroless',
        'prometheuscommunity/elasticsearch-exporter:v1.7.0',
        'strimzi/buildah:1.3.0',
        'strimzi/kafka-bridge:1.2.0',
        'strimzi/kafka:1.3.0-kafka-4.2.0',
        'strimzi/kafka:1.3.0-kafka-4.2.1',
        'strimzi/kafka:1.3.0-kafka-4.2.2',
        'strimzi/kafka:1.3.0-kafka-4.3.0',
        'strimzi/kafka:1.3.0-kafka-4.3.1',
        'strimzi/maven-builder:1.3.0',
        'strimzi/operator:1.3.0',
        'thanos/thanos:v0.42.4',
        'tigera/operator:v1.44.0',
    ],
    'ghcr.io': [
        'cloudnative-pg/cloudnative-pg:1.30.1',
        'cloudnative-pg/postgresql:18.2',   # PG 实例镜像（适配器写 spec.imageName）
        'jkroepke/kube-webhook-certgen:1.11.0',
        'open-telemetry/opentelemetry-operator/opentelemetry-operator:0.161.0',
        # operator 的 --collector-image / --target-allocator-image：建 collector CR 时才拉
        'open-telemetry/opentelemetry-collector-releases/opentelemetry-collector-k8s:0.161.0',
        # 平台下发的 OTel 网关和日志 Sidecar 使用含 Elasticsearch exporter 的 contrib 发行版。
        'open-telemetry/opentelemetry-collector-releases/opentelemetry-collector-contrib:0.161.0',
        'open-telemetry/opentelemetry-operator/target-allocator:0.161.0',
        'tektoncd/operator/operator-303303c315a48490ba6517859ef65b77:v0.81.2',
        # operator 的 IMAGE_PIPELINES_PROXY
        'tektoncd/operator/proxy-webhook-f6167da7bc41b96a27c5529f850e63d1:v0.81.2',
        # ⚠️ IMAGE_JOB_PRUNER_TKN 不搬：chart 里 tag 字段写的是 digest（sha256:…），Harbor 的
        #    复制规则只能按 tag 过滤，digest 搬不过来（2026-11-17 把该仓库全量 tag 拉下来也没有
        #    那一版）。平台在 TektonConfig 里把 pruner 关掉了，见 TektonRecipes.TEKTON_CONFIG。
        'tektoncd/operator/webhook-f2bb711aa8f0c0892856a4cbf6d9ddd8:v0.81.2',
    ],
    'registry.k8s.io': [
        'kube-state-metrics/kube-state-metrics:v2.20.0',
        'metrics-server/metrics-server:v0.9.0',
        # kube-prometheus-stack 的 CRD 升级 Job —— recipe 强制 crds.upgradeJob.enabled=true，
        # 每次装/升级都会跑。它的 kubectl 镜像 tag = 集群的 K8s 版本，逐个 patch 枚举
        # （为什么不用通配见上面的 KUBE_VERSIONS 注释）。
        *[f'kubectl:v{v}' for v in KUBE_VERSIONS],
        # csi-driver-nfs（含 snapshot-controller）
        'sig-storage/csi-node-driver-registrar:v2.17.0',
        'sig-storage/csi-provisioner:v6.3.0',
        'sig-storage/csi-resizer:v2.2.1',
        'sig-storage/csi-snapshotter:v8.6.0',
        'sig-storage/livenessprobe:v2.19.0',
        'sig-storage/nfsplugin:v4.13.6',
        'sig-storage/snapshot-controller:v8.6.0',
    ],
    'docker.elastic.co': [
        'eck/eck-operator:3.5.0',
        'kibana/kibana:9.5.0',
        'elasticsearch/elasticsearch:9.5.0',   # 中间件默认版本；建别的版本时把 tag 加到这里
    ],
    # registry.istio.io 已移除：Istio 1.31.3 起 chart 的 hub 改成 docker.io/istio
    # （registry.istio.io 只有 1.30.x），内置 chart 里的 1.30.6 目录已无 recipe 引用。
    # 真要支持 1.30.6 再把这行加回来，并先给上游建 endpoint（Harbor 得能连上 registry.istio.io）。
}

# 现有集群扩容时预热节点镜像，不改 tigera-operator 的 Installation 或 DaemonSet。
# 保持独立于 IMAGES：内置 Chart 用的是另一版 Calico。升级时重新核对上游多架构索引摘要。
CALICO_WORKER_TAG = 'v3.30.3'
CALICO_WORKER_IMAGES = {
    'calico/node': 'sha256:92d8bcca3280cd27b9c98cb6e70c3af10ad6ff8accd288919b04ae0cd6021c2e',
    'calico/cni': 'sha256:b32ac832411b188a8adc9e31b3e23cbbecd6d63c182a3802e947303f97c2f700',
    'calico/pod2daemon-flexvol': 'sha256:39fc2b85c1a98987fdf784d7b3c0403f1646d4ef51f6d990c96da882923f13fd',
    'calico/csi': 'sha256:e14f5f7c46b3393459293dfffdd579d9214cb77516f735d2719fdda8b1e6c62f',
    'calico/node-driver-registrar': 'sha256:d2ae39ae320b9cba7aafec124d7c415b0d4be14100e231d90bfae4d0102057ab',
}

# 上游 endpoint 的类型（Harbor 对 docker.io / quay / ghcr 有专门适配器）
REGISTRY_TYPES = {
    'nvcr.io': ('docker-registry', 'https://nvcr.io'),
    'docker.io': ('docker-hub', 'https://registry-1.docker.io'),
    'quay.io': ('quay', 'https://quay.io'),
    'ghcr.io': ('ghcr', 'https://ghcr.io'),
    'registry.k8s.io': ('docker-registry', 'https://registry.k8s.io'),
    'docker.elastic.co': ('docker-registry', 'https://docker.elastic.co'),
    'registry.istio.io': ('docker-registry', 'https://registry.istio.io'),
}

# ⚠️ Harbor 的过滤器是 **AND** 语义，tag 也一样：一条策略里放两个 tag 过滤器 = 什么都匹配不到
#    （2026-10-29 实测：library/golang 带 1.22 + 1.23-alpine 两个 tag → 任务里 0 item；
#      只留 1.22 → 1 item 正常复制）。所以**一个 tag 一条规则**。


class Harbor:
    def __init__(self, url, user, password, dry_run=False):
        self.url = url.rstrip('/')
        token = base64.b64encode(f'{user}:{password}'.encode()).decode()
        self.auth = 'Basic ' + token if password else None
        self.dry_run = dry_run

    def call(self, method, path, body=None, allow=(200, 201, 204), return_location=False):
        if self.dry_run and method != 'GET':
            print(f'    [dry-run] {method} {path} {json.dumps(body, ensure_ascii=False) if body else ""}')
            return None
        data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
        req = urllib.request.Request(self.url + path, data=data, method=method)
        if self.auth:
            req.add_header('Authorization', self.auth)
        if data is not None:
            req.add_header('Content-Type', 'application/json')
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                if return_location:
                    return resp.headers.get('Location')
                raw = resp.read().decode() or 'null'
                payload = json.loads(raw) if raw.strip() else None
                if method == 'GET' and 404 in allow and payload is None:
                    raise RuntimeError(f'Harbor 查询返回空响应，{path}')
                return payload
        except urllib.error.HTTPError as e:
            detail = e.read().decode(errors='replace')
            if e.code in allow:
                return None
            if e.code == 401 and not self.auth:
                raise RuntimeError('Harbor 不允许匿名访问，请先设置 HARBOR_ADMIN_PASSWORD 后重试') from None
            raise RuntimeError(f'{method} {path} -> {e.code} {detail}') from None
        except urllib.error.URLError as e:
            # 最常见的第一次失败：HARBOR_URL 没设，脚本回落到默认的 127.0.0.1:30002 → 10061 连接被拒。
            raise SystemExit(
                f'连不上 Harbor：{self.url}（{e.reason}）\n'
                f'  确认 HARBOR_URL，例如：export HARBOR_URL=https://harbor.ackcp.cloud') from None

    def paged(self, path):
        """翻页取全量。⚠️ Harbor 默认 page_size=10：列表接口不带分页就会只拿到前 10 条，
        于是「规则已存在」被判成「不存在」→ POST 409 CONFLICT（2026-10-29 撞到）。"""
        out, page = [], 1
        while True:
            sep = '&' if '?' in path else '?'
            chunk = self.call('GET', f'{path}{sep}page={page}&page_size=100') or []
            out.extend(chunk)
            if len(chunk) < 100:
                return out
            page += 1

    def policies(self):
        return self.paged('/api/v2.0/replication/policies')

    # -- 项目 ---------------------------------------------------------------
    def ensure_project(self, name, keep_visibility=False):
        cur = self.call('GET', f'/api/v2.0/projects/{urllib.parse.quote(name)}', allow=(200, 404))
        if isinstance(cur, dict) and cur.get('project_id'):
            if not keep_visibility and (cur.get('metadata') or {}).get('public') != 'true':
                self.call('PUT', f'/api/v2.0/projects/{urllib.parse.quote(name)}',
                          {'metadata': {'public': 'true'}})
                return 'public'
            return 'ok'
        self.call('POST', '/api/v2.0/projects', {'project_name': name, 'public': True})
        return 'created'

    # -- 上游 endpoint ------------------------------------------------------
    def ensure_registry(self, upstream):
        kind, url = REGISTRY_TYPES[upstream]
        credential = credential_of(upstream)
        registries = self.call('GET', '/api/v2.0/registries') or []
        for r in registries:
            # 同名，或同一地址但早先手工起过别的名字（如 mirror-elastic）都算已有，免得出现两个
            if r.get('name') == endpoint_name(upstream)                     or (r.get('url') or '').rstrip('/') == url.rstrip('/'):
                if credential and not (r.get('credential') or {}).get('access_key'):
                    # 已存在的匿名 endpoint：补上凭据（Docker Hub 匿名限额按出口 IP，一打就满）
                    self.call('PUT', f'/api/v2.0/registries/{r["id"]}', {
                        'name': r['name'], 'type': r.get('type') or kind,
                        'url': r.get('url') or url, 'insecure': False,
                        'credential': credential,
                    })
                    return r['id'], 'credential-set'
                return r['id'], 'ok'

        body = {'name': endpoint_name(upstream), 'type': kind, 'url': url, 'insecure': False}
        if credential:
            body['credential'] = credential
        self.call('POST', '/api/v2.0/registries', body)
        if self.dry_run:
            return -1, 'created'
        registries = self.call('GET', '/api/v2.0/registries') or []
        for r in registries:
            if r.get('name') == endpoint_name(upstream):
                return r['id'], 'created'
        raise RuntimeError(f'endpoint 建完却查不到：{endpoint_name(upstream)}')

    # -- 复制规则 ------------------------------------------------------------
    def ensure_policies(self, registry_id, policies):
        existing = {p['name']: p for p in self.policies()}
        out = []
        for policy in policies:
            cur = existing.get(policy['name'])
            if cur is None:
                self.call('POST', '/api/v2.0/replication/policies', policy)
                out.append((policy['name'], 'created'))
                continue
            if same_policy(cur, policy) and (cur.get('src_registry') or {}).get('id') == registry_id:
                out.append((policy['name'], 'ok'))
                continue
            self.call('PUT', f'/api/v2.0/replication/policies/{cur["id"]}', policy)
            out.append((policy['name'], 'updated'))
        return out

    def trigger_one(self, name, wait=True, timeout=1800, interval=5):
        """串行复制时只等待本次执行，避免误用同一规则的历史记录。"""
        policy_id = self.policy_id(name)
        if policy_id < 0:
            print(f'  {name}: 找不到规则，跳过')
            return False

        path = '/api/v2.0/replication/executions'

        def execution_ids():
            return {e['id'] for e in self.paged(f'{path}?policy_id={policy_id}') if e['policy_id'] == policy_id}

        previous = execution_ids() if wait and not self.dry_run else set()
        location = self.call('POST', path, {'policy_id': policy_id}, return_location=True)
        if not wait or self.dry_run:
            return True

        # 有些版本或反向代理没有返回 Location。仅在能唯一识别新执行时回退到列表。
        match = re.search(r'/executions/([0-9]+)/?$', urllib.parse.urlsplit(location or '').path)
        if match:
            execution_id = int(match[1])
        else:
            created = execution_ids() - previous
            if len(created) != 1:
                print(f'  {name}: 无法唯一确定新执行，请在 Harbor 核对')
                return False
            execution_id = created.pop()

        import time
        waited = 0
        while waited < timeout:
            current = self.call('GET', f'{path}/{execution_id}')
            status = (current or {}).get('status', '?')
            if status in ('Succeed', 'Failed', 'Stopped'):
                print(f'  {name}: {status} ok={current.get("succeed")} failed={current.get("failed")}')
                return status == 'Succeed'
            time.sleep(interval)
            waited += interval
        print(f'  {name}: 等待超时（仍在 {status}）')

    def policy_id(self, name):
        for p in self.policies():
            if p['name'] == name:
                return p['id']
        return -1

    def recent_executions(self, limit=15):
        executions = self.paged('/api/v2.0/replication/executions')
        executions.sort(key=lambda e: e['id'], reverse=True)
        return executions[:limit]

    def stop_running(self):
        """停掉所有正在执行的复制（Harbor 只能按 execution 停，不能按规则停）。

        状态名两种都认：Harbor 2.x 的 API 里是 {@code InProgress}，早期文档写的是 running。
        """
        running = [e for e in self.paged('/api/v2.0/replication/executions')
                   if str(e.get('status', '')).lower() in ('inprogress', 'running')]
        for e in running:
            self.call('PATCH', f'/api/v2.0/replication/executions/{e["id"]}', {'status': 'Stopped'})
        return running

    def delete_policy(self, name):
        """按名字删一条复制规则（删 IMAGES 条目不会删 Harbor 里已有的规则，得显式删）。"""
        for p in self.policies():
            if p['name'] == name:
                self.call('DELETE', f'/api/v2.0/replication/policies/{p["id"]}')
                return p['id']
        return None

    def delete_repository(self, project, repo):
        """删 Harbor 里的一个仓库及其全部 artifact（blob 要等 GC 才回收）。"""
        enc = urllib.parse.quote(urllib.parse.quote(repo, safe=''), safe='')
        self.call('DELETE', f'/api/v2.0/projects/{urllib.parse.quote(project, safe="")}/repositories/{enc}',
                  allow=(200, 202, 204, 404))


def credential_of(upstream):
    """Docker Hub 的凭据来自环境变量（PAT 不进脚本、不进仓库）。"""
    user = os.environ.get('DOCKERHUB_USER', '').strip()
    token = os.environ.get('DOCKERHUB_PAT', '').strip()
    if upstream == 'docker.io' and user and token:
        return {'type': 'basic', 'access_key': user, 'access_secret': token}
    return None


def endpoint_name(upstream):
    return 'mirror-' + upstream.replace('.', '-').replace(':', '-')


def policy_name(upstream, repo, index):
    base = 'mirror-{}-{}'.format(upstream.replace('.', '-'), repo.replace('/', '-').replace('.', '-'))
    if index:
        base += f'-t{index}'
    return base[:60]


def build_policies(upstream):
    """按仓库和标签生成复制规则，未固定标签的仓库使用通配符。"""
    pinned = {}
    dynamic = []
    for item in upstream_images(upstream):
        if ':' in item.rsplit('/', 1)[-1]:
            repo, tag = item.rsplit(':', 1)
            pinned.setdefault(repo, []).append(tag)
        else:
            dynamic.append(item)

    policies = []
    for repo, tags in sorted(pinned.items()):
        tags = sorted(set(tags))
        # ⚠️ 一个 tag 一条规则：过滤器是 AND，两个 tag 放一起匹配不到任何东西
        for i, tag in enumerate(tags):
            policies.append(make_policy(upstream, repo,
                                        [{'type': 'tag', 'value': tag}],
                                        index=i))
    for repo in sorted(set(dynamic)):
        # 版本在创建时才定：复制全部 tag
        policies.append(make_policy(upstream, repo, [{'type': 'tag', 'value': '*'}], index=0))
    # Pipelines as Code 的三个规则名截断后相同。只给重名规则加后缀，保留已有规则名。
    counts = Counter(p['name'] for p in policies)
    for policy in policies:
        if counts[policy['name']] > 1:
            key = ':'.join(f['value'] for f in policy['filters'])
            policy['name'] = policy['name'][:46] + '-' + hashlib.sha256(key.encode()).hexdigest()[:12]
    return policies


def make_policy(upstream, repo, tag_filters, index):
    return {
        'name': policy_name(upstream, repo, index),
        'description': f'{upstream}/{repo} -> {upstream} 项目',
        'dest_namespace': upstream,
        'dest_namespace_replace_count': 0,   # 0 = 保留完整源路径；-1 会把第一段替换掉
        'trigger': {'type': 'manual', 'trigger_settings': {'cron': ''}},
        'filters': [{'type': 'name', 'value': repo}] + tag_filters,
        'enabled': True,
        'override': True,
        'speed': -1,
        # 分块复制：大镜像经代理/跨境链路传输时整块拉容易断，分块能重试续传
        # （2026-10-28 实测：percona-server / nacos / milvus 这类整块复制反复失败，开分块就过了）
        'copy_by_chunk': True,
    }


def same_policy(current, desired):
    def filters(p):
        return sorted((f['type'], str(f['value'])) for f in (p.get('filters') or []))
    return (current.get('dest_namespace') == desired['dest_namespace']
            and current.get('dest_namespace_replace_count') == 0
            and filters(current) == filters(desired)
            and bool(current.get('enabled')) == desired['enabled']
            and bool(current.get('override')) == desired['override']
            # copy_by_chunk 也要比：早先建的规则是 false，不比对就永远更新不到，
            # 大镜像（elasticsearch）重触发时会照样整块失败
            and bool(current.get('copy_by_chunk')) == desired['copy_by_chunk'])


# 与组件的镜像清单共用一份锁定文件。没有 kubeconfig 依赖，不在 --all 中拉取可选的驱动。
GPU_MANIFEST = (Path(__file__).resolve().parents[1] / 'k8s-server/src/main/resources/charts'
                / 'components/gpu-operator/v26.7.3/harbor-images.json')
TEKTON_MANIFEST = (Path(__file__).resolve().parents[1] / 'k8s-server/src/main/resources/charts'
                   / 'components/tekton-operator/0.81.2/chart/harbor-images.json')


def upstream_images(upstream):
    """常规同步包含 Tekton 固定标签，只有摘要的镜像通过 --tekton 补齐。"""
    items = dict.fromkeys(IMAGES.get(upstream, ()))
    if upstream == 'ghcr.io':
        for img in tekton_images('all'):
            if not img.copy_by_digest:
                items[f'{img.repo}:{img.tag}'] = img.digest
    return items


class PinnedImage(NamedTuple):
    upstream: str
    repo: str
    tag: str
    digest: Optional[str]  # 普通清单仅锁定标签，Tekton 运行时、GPU 和 Calico 还锁定摘要
    project: str = ''
    copy_by_digest: bool = False

    @property
    def ref(self):
        return f'{self.upstream}/{self.repo}:{self.tag}'

    @property
    def namespace(self):
        return f'{self.project}/{self.upstream}' if self.project else self.upstream

    @property
    def destination(self):
        return f'{self.namespace}/{self.repo}:{self.tag}'


def gpu_operator_images(args):
    if args.gpu_project and not re.fullmatch(r'[a-z0-9]+(?:[._-][a-z0-9]+)*', args.gpu_project):
        raise RuntimeError('--gpu-project 只接受单个 Harbor 项目名')
    with GPU_MANIFEST.open(encoding='utf-8') as f:
        manifest = json.load(f)
    groups = ['base', 'validation']
    if not args.gpu_external_nfd:
        groups.append('nfd')
    if args.gpu_full or args.gpu_driver_os:
        groups.extend(['driverManager', 'drivers'])

    selected = {}
    for name in groups:
        entries = manifest[name]
        if not isinstance(entries, dict) or not entries:
            raise RuntimeError(f'GPU 镜像清单的 {name} 分组为空或格式错误')
        if name != 'drivers' or args.gpu_full:
            selected.update(entries)
            continue
        drivers = {ref.rsplit('-', 1)[1]: ref for ref in entries}
        for os_name in args.gpu_driver_os:
            if os_name not in drivers:
                raise RuntimeError(f'未锁定此系统的驱动镜像 {os_name}，可选 {", ".join(drivers)}')
            ref = drivers[os_name]
            selected[ref] = entries[ref]

    images = []
    for ref, digest in selected.items():
        match = re.fullmatch(r'(nvcr\.io|registry\.k8s\.io|docker\.io)/([a-z0-9._/-]+):([a-zA-Z0-9_][a-zA-Z0-9._-]*)', ref)
        if not match or not re.fullmatch(r'sha256:[0-9a-f]{64}', digest):
            raise RuntimeError(f'GPU 镜像清单格式有误 {ref}')
        images.append(PinnedImage(*match.groups(), digest, args.gpu_project))
    return images


def selected_images(refs):
    images = []
    catalogs = {}
    for ref in dict.fromkeys(refs):
        upstream, _, item = ref.partition('/')
        repo, sep, tag = item.rpartition(':')
        if upstream not in catalogs:
            catalogs[upstream] = upstream_images(upstream)
        if not sep or not tag or item not in catalogs[upstream]:
            raise ValueError(f'常规清单中没有这个镜像和标签 {ref}')
        images.append(PinnedImage(upstream, repo, tag, catalogs[upstream][item]))
    return images


def tekton_images(profile, include_windows=False):
    with TEKTON_MANIFEST.open(encoding='utf-8') as f:
        manifest = json.load(f)
    if not isinstance(manifest, dict) or not manifest:
        raise ValueError('Tekton 运行时镜像清单为空或格式错误')
    prefixes = ('IMAGE_PIPELINES_',)
    if profile != 'lite':
        prefixes += ('IMAGE_TRIGGERS_', 'IMAGE_CHAINS_', 'IMAGE_RESULTS_')
    images = [PinnedImage('ghcr.io', *item.rsplit(':', 1), None)
              for item in IMAGES['ghcr.io'] if item.startswith('tektoncd/operator/')]
    runtime = {}
    for name, ref in manifest.items():
        if profile != 'all' and not name.startswith(prefixes):
            continue
        match = re.fullmatch(r'(ghcr\.io|cgr\.dev|mcr\.microsoft\.com|docker\.io)/([a-z0-9._/-]+)'
                             r'(?::([a-zA-Z0-9_.-]+))?@(sha256:[0-9a-f]{64})', str(ref))
        if not match:
            raise ValueError(f'Tekton 运行时镜像格式有误 {ref}')
        upstream, repo, tag, digest = match.groups()
        if upstream == 'mcr.microsoft.com' and not include_windows:
            continue
        # BusyBox 和 PostgreSQL 只有摘要，PowerShell 的 nanoserver 浮动标签已指向别的版本。
        # Harbor 复制规则只能筛选标签。按摘要复制到独立的固定标签，Chart 继续用原始摘要拉取。
        direct = not tag or upstream != 'ghcr.io'
        if direct:
            tag = digest.replace(':', '-')
        img = PinnedImage(upstream, repo, tag, digest, copy_by_digest=direct)
        if img.ref in runtime and runtime[img.ref] != img:
            raise ValueError(f'Tekton 镜像清单中同一标签的摘要冲突 {img.ref}')
        runtime[img.ref] = img
    if not runtime:
        raise ValueError(f'Tekton 运行时镜像清单缺少 {profile} 镜像')
    return images + list(runtime.values())


def copy_tekton_digest(harbor, source, target):
    """仅为本次直传提供目标认证。不要向命令行传密码，也不要改动用户的 Docker 登录状态。"""
    host = target.split('/', 1)[0]
    with tempfile.TemporaryDirectory() as config:
        auth_file = Path(config) / 'config.json'
        auth_file.write_text(json.dumps({'auths': {host: {'auth': harbor.auth.split(' ', 1)[1]}}}), encoding='utf-8')
        if shutil.which('skopeo'):
            cmd = ['skopeo', 'copy', '--src-no-creds', '--dest-authfile', str(auth_file), '--all',
                   '--preserve-digests', '--retry-times', '3', 'docker://' + source, 'docker://' + target]
        else:
            cmd = ['docker', '--config', config, 'buildx', 'imagetools', 'create',
                   '--prefer-index=false', '--tag', target, source]
        env = {k: v for k, v in os.environ.items() if k not in ('HARBOR_ADMIN_PASSWORD', 'DOCKERHUB_PAT')}
        try:
            subprocess.run(cmd, check=True, env=env)
            return True
        except (FileNotFoundError, subprocess.CalledProcessError):
            print(f'按摘要复制失败 {source} → {target}。请检查本机到上游和 Harbor 的连接及推送权限，'
                  '确认已安装 Skopeo 或 Docker Buildx 后重试。', file=sys.stderr)
            return False


def artifact_digest(harbor, image):
    project, repo = image.destination.rsplit(':', 1)[0].split('/', 1)
    encoded = urllib.parse.quote(urllib.parse.quote(repo, safe=''), safe='')
    path = f'/api/v2.0/projects/{project}/repositories/{encoded}/artifacts/{image.tag}'
    artifact = harbor.call('GET', path, allow=(200, 404))
    if artifact is None:
        return None
    if not isinstance(artifact, dict) or not artifact.get('digest'):
        raise RuntimeError(f'{image.ref} 未返回镜像摘要')
    actual = artifact['digest']
    if image.digest is not None and actual != image.digest:
        raise RuntimeError(f'{image.ref} 摘要冲突，预期 {image.digest}，实际 {actual}，不会覆盖')
    return actual


def pinned_policies(harbor, missing, use_tag_suffix):
    names = {}
    for project in sorted({img.project or img.upstream for img in missing}):
        harbor.ensure_project(project, keep_visibility=True)
    missing = [img for img in missing if not img.copy_by_digest]
    for upstream in sorted({img.upstream for img in missing}):
        registry_id, _ = harbor.ensure_registry(upstream)
        policies = []
        for img in missing:
            if img.upstream != upstream:
                continue
            policy = make_policy(upstream, img.repo, [{'type': 'tag', 'value': img.tag}], index=0)
            if use_tag_suffix:
                # 同一仓库可选多个标签，规则名必须与所选子集和清单顺序无关。
                suffix = hashlib.sha256(img.destination.encode()).hexdigest()[:12]
                policy['dest_namespace'] = img.namespace
                policy['description'] = f'{img.ref} -> {img.destination}'
                policy['name'] = policy['name'][:46] + '-' + suffix
            policy['src_registry'] = {'id': registry_id}
            policy['override'] = False
            names[img] = policy['name']
            policies.append(policy)
        for name, state in harbor.ensure_policies(registry_id, policies):
            print(f'  {name}: {state}')
    return names


def sync_pinned_images(harbor, args):
    """先核对完整批次，只有明确返回 404 的标签才进入同步。"""
    registry = urllib.parse.urlsplit(harbor.url)
    if (registry.scheme not in ('http', 'https') or not registry.hostname or registry.username is not None
            or registry.path or registry.query or registry.fragment):
        sys.exit('HARBOR_URL 应为 Harbor 根地址，例如 https://harbor.ackcp.cloud')
    if args.copy_from is not None and not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9.-]*(?::[0-9]{1,5})?', args.copy_from):
        sys.exit('--copy-from 只接受镜像站域名和可选端口')
    if args.tekton:
        images = tekton_images(args.tekton_profile or 'lite', args.include_windows)
        if args.tekton_project:
            images = [img._replace(project=args.tekton_project) for img in images]
    elif args.longhorn:
        images = selected_images(['docker.io/' + image for image in LONGHORN_IMAGES])
        if args.longhorn_project:
            images = [img._replace(project=args.longhorn_project) for img in images]
    elif args.images:
        images = selected_images(args.images)
    elif args.gpu_operator:
        images = gpu_operator_images(args)
    else:
        images = [PinnedImage('docker.io', repo, CALICO_WORKER_TAG, digest)
                  for repo, digest in CALICO_WORKER_IMAGES.items()]
    direct = bool(args.copy_from or args.skopeo)

    def source(img):
        if direct or img.copy_by_digest:
            return f'{args.copy_from or img.upstream}/{img.repo}@{img.digest}'
        return img.ref

    def target(img):
        return f'{registry.netloc}/{img.destination}'

    def show_plan(img):
        print(source(img), target(img), img.digest or '按标签', sep='\t')

    if args.dry_run and not args.trigger:
        for img in images:
            show_plan(img)
        return

    existing = {img: artifact_digest(harbor, img) for img in images}
    missing = [img for img in images if existing[img] is None]
    if args.dry_run:
        for img in missing:
            show_plan(img)
        return

    for img in images:
        if img not in missing:
            print(f'  [已存在] {target(img)} {existing[img]}')
    if not missing:
        return
    if args.verify:
        sys.exit('Harbor 缺少镜像 ' + ', '.join(target(img) for img in missing))

    if direct:
        for name in sorted({img.project or img.upstream for img in missing}):
            project = harbor.call('GET', f'/api/v2.0/projects/{name}', allow=(200, 404))
            if not project or not project.get('project_id'):
                sys.exit(f'请先确认 Harbor 的 {name} 项目存在且当前账号可读')
    else:
        if not harbor.auth:
            sys.exit('配置复制规则需要 HARBOR_ADMIN_PASSWORD')
        names = pinned_policies(harbor, missing, not args.calico)
        if not args.trigger:
            print('规则已就绪。加 --trigger 执行同步并校验。')
            return

    failures = []
    for img in missing:
        if img.copy_by_digest:
            ok = copy_tekton_digest(harbor, source(img), target(img))
        elif direct:
            try:
                subprocess.run(['skopeo', 'copy', '--src-no-creds', '--all', '--preserve-digests',
                                '--retry-times', '3', 'docker://' + source(img), 'docker://' + target(img)],
                               check=True)
                ok = True
            except FileNotFoundError:
                sys.exit('本机复制需要安装 skopeo')
            except subprocess.CalledProcessError:
                ok = False
        else:
            ok = harbor.trigger_one(names[img])
        digest = artifact_digest(harbor, img) if ok else None
        if digest:
            print(f'  [通过] {target(img)} {digest}')
        else:
            failures.append(target(img))
    if failures:
        sys.exit(f'有 {len(failures)} 个镜像未通过校验，{", ".join(failures)}')


def main():
    parser = argparse.ArgumentParser(description='把上游镜像同步进平台 Harbor')
    parser.add_argument('--all', action='store_true', help='项目 + endpoint + 规则')
    parser.add_argument('--ensure-projects', action='store_true')
    parser.add_argument('--ensure-registries', action='store_true')
    parser.add_argument('--ensure-policies', action='store_true')
    parser.add_argument('--trigger', action='store_true', help='建完规则后立刻触发一次复制')
    parser.add_argument('--sequential', action='store_true',
                        help='配合 --trigger：一条跑完再触发下一条（Docker Hub 限额紧张时用）')
    parser.add_argument('--status', action='store_true', help='只看最近的执行结果')
    parser.add_argument('--stop', action='store_true', help='停掉正在跑的复制执行')
    parser.add_argument('--delete-policy', metavar='NAME', help='删除指定名字的复制规则')
    parser.add_argument('--delete-repo', metavar='PROJECT/REPO', help='删除 Harbor 里的仓库（含全部 tag）')
    parser.add_argument('--only', metavar='UPSTREAM', help='只处理某个上游，如 quay.io')
    parser.add_argument('--images', nargs='+', metavar='REF', help='仅补齐常规清单中指定的完整镜像标签，逐个同步')
    parser.add_argument('--calico', action='store_true',
                        help=f'仅准备扩容所需的 Calico {CALICO_WORKER_TAG} 规则，--trigger 时串行同步并校验')
    parser.add_argument('--longhorn-project', default='', help='Longhorn 的平台 Harbor 项目前缀，默认 docker.io 作为项目')
    parser.add_argument('--longhorn', action='store_true', help='只准备 Longhorn 1.12.2 与预检镜像，--trigger 时仅同步缺失标签')
    parser.add_argument('--tekton', action='store_true', help='只准备 Tekton Operator 0.81.2 和流水线运行时镜像，--trigger 时仅同步缺失标签')
    parser.add_argument('--tekton-project', default='', help='Tekton 的平台 Harbor 项目前缀，默认使用上游主机名作为项目')
    parser.add_argument('--tekton-profile', choices=('lite', 'basic', 'all'), help='Tekton 组件范围，默认 lite，仅 Operator 和 Pipelines')
    parser.add_argument('--include-windows', action='store_true', help='在 --tekton 中包含 Windows PowerShell 镜像')
    parser.add_argument('--gpu-operator', action='store_true', help='只准备 GPU Operator v26.7.3 整卡镜像，含 CUDA 验收镜像，默认含 NFD')
    parser.add_argument('--gpu-project', default='', help='与集群的 Harbor 项目前缀一致，留空使用上游主机名作为项目')
    parser.add_argument('--gpu-external-nfd', action='store_true', help='复用集群已有 NFD，跳过随附的 NFD 镜像')
    parser.add_argument('--gpu-full', action='store_true',
                        help='准备整卡基础镜像、Toolkit、驱动管理器和清单中全部系统的驱动，默认含 NFD')
    parser.add_argument('--gpu-driver-os', action='append', metavar='OS',
                        help='额外准备容器驱动及管理器，按目标系统重复传入，如 ubuntu24.04')
    parser.add_argument('--skopeo', action='store_true', help='配合 --gpu-operator --trigger 从官方按摘要直接复制')
    parser.add_argument('--verify', action='store_true', help='配合 --tekton、--longhorn、--images、--calico 或 --gpu-operator，只读核对目标标签及清单指定的摘要')
    parser.add_argument('--copy-from', metavar='REGISTRY',
                        help='配合 --calico --trigger，用本机 skopeo 从指定镜像站按摘要复制')
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args()

    url = os.environ.get('HARBOR_URL', 'http://127.0.0.1:30002')
    user = os.environ.get('HARBOR_ADMIN_USER', 'admin')
    password = os.environ.get('HARBOR_ADMIN_PASSWORD')
    if args.copy_from is not None and not (args.calico and args.trigger):
        parser.error('--copy-from 需要与 --calico --trigger 一起使用')
    scopes = sum((args.calico, args.gpu_operator, args.longhorn, args.tekton, bool(args.images)))
    if scopes > 1:
        parser.error('--tekton、--longhorn、--images、--gpu-operator 与 --calico 请分开运行')
    if (args.tekton_profile or args.include_windows) and not args.tekton:
        parser.error('--tekton-profile、--include-windows 需与 --tekton 同用')
    for scope, enabled, project in (('longhorn', args.longhorn, args.longhorn_project),
                                    ('tekton', args.tekton, args.tekton_project)):
        if project and (not enabled or not re.fullmatch(r'[a-z0-9]+(?:[._-][a-z0-9]+)*', project)):
            parser.error(f'--{scope}-project 需与 --{scope} 同用，只接受单个 Harbor 项目名')
    if not args.gpu_operator and (args.gpu_full or args.gpu_project or args.gpu_driver_os
                                  or args.gpu_external_nfd or args.skopeo):
        parser.error('GPU 镜像选项需要与 --gpu-operator 一起使用')
    if args.gpu_full and (args.gpu_driver_os):
        parser.error('--gpu-full 已包含全部已锁定驱动，请勿与 或 --gpu-driver-os 同用')
    if args.skopeo and not args.trigger:
        parser.error('--skopeo 需要与 --trigger 一起使用')
    if args.verify and not scopes:
        parser.error('--verify 需要与 --tekton、--longhorn、--images、--calico 或 --gpu-operator 一起使用')
    if scopes:
        if (args.all or args.only or args.status or args.stop or args.delete_policy or args.delete_repo
                or args.ensure_projects or args.ensure_registries or args.ensure_policies):
            parser.error('定向同步不能与 --all、上游筛选、管理命令或分步配置选项一起使用')
        if args.verify and (args.trigger or args.dry_run or args.sequential):
            parser.error('--verify 是独立的只读操作')
        try:
            return sync_pinned_images(Harbor(url, user, password, args.dry_run), args)
        except (RuntimeError, OSError, ValueError, KeyError) as exc:
            sys.exit(str(exc))

    if not password and not (args.status or args.stop):
        sys.exit('缺少 HARBOR_ADMIN_PASSWORD（平台生成，见 Secret harbor/platform-harbor-secrets）')

    harbor = Harbor(url, user, password or '', args.dry_run)
    if not args.status:
        print(f'Harbor: {url}（用户 {user}）')
    upstreams = [args.only] if args.only else sorted(IMAGES)
    for up in upstreams:
        if up not in IMAGES:
            sys.exit(f'未知上游：{up}（可选：{", ".join(sorted(IMAGES))}）')

    if args.status:
        print(f'{url} 最近的复制执行：')
        for e in harbor.recent_executions():
            print(f'  exec {e["id"]} policy {e["policy_id"]} {e["status"]} '
                  f'ok={e.get("succeed")} failed={e.get("failed")}')
        return

    if args.stop:
        stopped = harbor.stop_running()
        for e in stopped:
            print(f'  已停止 exec {e["id"]}（policy {e["policy_id"]}）')
        print(f'共停止 {len(stopped)} 条正在执行的复制')
        return

    if args.delete_policy:
        pid = harbor.delete_policy(args.delete_policy)
        print(f'规则 {args.delete_policy}：' + (f'已删除（id={pid}）' if pid else '不存在'))
        return

    if args.delete_repo:
        project, _, repo = args.delete_repo.partition('/')
        if not repo:
            sys.exit('--delete-repo 要写成 PROJECT/REPO，如 ghcr.io/tektoncd/plumbing/tkn')
        harbor.delete_repository(project.strip(), repo.strip())
        print(f'已删除仓库 {project}/{repo}（blob 等 Harbor 的 GC 回收）')
        return

    do_all = args.all or not (args.ensure_projects or args.ensure_registries or args.ensure_policies)
    if do_all or args.ensure_projects:
        print('== 项目（公开读）==')
        for up in upstreams:
            print(f'  {up}: {harbor.ensure_project(up)}')

    for up in upstreams:
        registry_id = None
        if do_all or args.ensure_registries:
            print(f'== 上游 endpoint：{up} ==')
            try:
                registry_id, state = harbor.ensure_registry(up)
            except RuntimeError as e:
                # 最常见：Harbor 够不到上游（内网没代理）→ 建 endpoint 直接被拒。
                # 一个上游失败不该中断其余的，跳过并说清楚。
                print(f'  跳过 {up}：{e}')
                continue
            print(f'  {endpoint_name(up)}: {state} (id={registry_id})')
        if not (do_all or args.ensure_policies):
            continue
        if registry_id is None:
            registries = harbor.call('GET', '/api/v2.0/registries') or []
            kind, url = REGISTRY_TYPES[up]
            registry_id = next((r['id'] for r in registries
                                if (r.get('url') or '').rstrip('/') == url.rstrip('/')), None)
        if registry_id is None:
            print(f'  跳过 {up}：没有可用的 endpoint（多半是 Harbor 够不到上游，先配出网代理）')
            continue
        if up == 'ghcr.io':
            print('  Tekton 仅按摘要锁定的镜像需要另行执行 --tekton --tekton-profile <安装范围> --trigger。')
        policies = build_policies(up)
        for p in policies:
            p['src_registry'] = {'id': registry_id}
        print(f'== 复制规则：{up}（{len(policies)} 条）==')
        for name, state in harbor.ensure_policies(registry_id, policies):
            print(f'  {name}: {state}')
        if args.trigger:
            if args.sequential:
                for p in policies:
                    harbor.trigger_one(p['name'], wait=True)
                print(f'  已串行跑完 {len(policies)} 条复制')
            else:
                for p in policies:
                    harbor.trigger_one(p['name'], wait=False)
                print(f'  已触发 {len(policies)} 条复制')

    print('\n完成。核对：Harbor 的 Projects 里看各上游项目的仓库数，或用 --status 看执行结果。')


if __name__ == '__main__':
    main()
