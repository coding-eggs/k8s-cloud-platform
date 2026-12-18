"""Run one disposable single-GPU DRA test against the local WSL2 kubelet."""
import argparse
import json
import tempfile
from pathlib import Path
import re
import secrets
import subprocess
import time

HERE = Path(__file__).resolve().parent
PROBE = HERE.parents[1] / 'k8s-server/src/main/resources/gpu-validation/probe.cu'
IMAGE = 'docker.io/nvidia/cuda@sha256:5645fec64549cc35930eee9d85aafd2b0006c0c3f22632be5a1d85e2604e9749'
DRIVER = 'wsl.gpu.ackcp.cloud'
API = 'resource.k8s.io/v1'
RBAC = 'rbac.authorization.k8s.io/v1'


def kubectl(*args, obj=None, allow_error=False):
    p = subprocess.run(['kubectl', '--request-timeout=12s', *args],
                       input=json.dumps(obj).encode() if obj else None, capture_output=True)
    if allow_error:
        return p
    if p.returncode:
        raise RuntimeError(p.stderr.decode(errors='replace')[-650:])
    return p.stdout.decode().strip()


def get(*args):
    return json.loads(kubectl('get', *args, '-o', 'json'))


def wait(label, fn, timeout=90):
    deadline = time.monotonic() + timeout
    while True:
        if fn():
            print(label, flush=True)
            return
        if time.monotonic() > deadline:
            raise TimeoutError(label)
        time.sleep(2)


def ensure_idle():
    pods = get('pods', '-A', '--field-selector=spec.nodeName=' + node)['items']
    for p in pods:
        if p['status']['phase'] in ('Succeeded', 'Failed'):
            continue
        for c in p['spec']['containers'] + p['spec'].get('initContainers', []):
            if any(c.get('resources', {}).get(kind, {}).get('nvidia.com/gpu')
                   for kind in ('limits', 'requests')):
                raise RuntimeError('GPU in use: ' + p['metadata']['name'])


def inspect_host():
    info = get('node', node)
    if not any(x['type'] == 'Ready' and x['status'] == 'True' for x in info['status']['conditions']):
        raise RuntimeError('node not Ready')
    if info.get('spec', {}).get('unschedulable'):
        raise RuntimeError('node is cordoned')
    if not Path('/var/lib/kubelet/plugins_registry').is_dir():
        raise RuntimeError('expected a kubelet with the default root directory')
    machine = Path('/etc/machine-id').read_text().strip()
    if not machine or machine != info['status']['nodeInfo']['machineID']:
        raise RuntimeError('WSL machine-id differs from Kubernetes node')
    if int(info['status']['capacity'].get('nvidia.com/gpu','0')):
        raise RuntimeError('this node still reports legacy GPU capacity')
    if get('resourceslices', '--field-selector=spec.nodeName=' + node)['items']:
        raise RuntimeError('node already publishes DRA devices')
    ensure_idle()
    if int(info['status']['allocatable'].get('nvidia.com/gpu','0')) != 0:
        raise RuntimeError('Refusing to advertise the same GPU as the legacy plugin')
    if (PLUGINS / DRIVER).exists() or (PLUGINS.parent / 'plugins_registry' / (DRIVER+'-reg.sock')).exists():
        raise RuntimeError('WSL test plugin already installed')
    spec = json.loads(subprocess.check_output([binary, '--node', node, '--print-slice']))
    device = spec['spec']['devices'][0]
    print('Preflight:', node, device['attributes']['productName']['string'],
          device['capacity']['memory']['value'], 'old allocation limit:',
          info['status']['allocatable'].get('nvidia.com/gpu'), flush=True)
    return info, spec


def create(kind, name, api='v1', **fields):
    obj = {'apiVersion': api, 'kind': kind, 'metadata': {'name': name}, **fields}
    return kubectl('create', '-n', ns, '-f', '-', obj=obj)


def start_plugin(directory):
    create('ServiceAccount', 'reader', automountServiceAccountToken=False)
    create('Role', 'reader', RBAC, rules=[{'apiGroups': ['resource.k8s.io'],
           'resources': ['resourceclaims'], 'verbs': ['get']}])
    create('RoleBinding', 'reader', RBAC, roleRef={'apiGroup': 'rbac.authorization.k8s.io',
           'kind': 'Role', 'name': 'reader'}, subjects=[{'kind': 'ServiceAccount',
           'name': 'reader', 'namespace': ns}])
    # Only the short-lived, namespace-scoped token is passed to the WSL process.
    cluster = json.loads(kubectl('config','view','--minify','--flatten','--raw','-o',
                                 'jsonpath={.clusters[0].cluster}'))
    context = {'cluster': 'test', 'user': 'reader'}
    cfg = {'kind': 'Config', 'apiVersion': 'v1', 'current-context': 'test',
           'clusters': [{'name': 'test', 'cluster': cluster}],
           'contexts': [{'name': 'test', 'context': context}],
           'users': [{'name': 'reader', 'user': {'token': kubectl('create', 'token', 'reader',
                       '-n', ns, '--duration=30m')}}]}
    path = directory / 'config'
    path.write_text(json.dumps(cfg), encoding='utf8')
    with (directory/'plugin.log').open('w') as log:
        return subprocess.Popen([binary, '--node', node, '--namespace', ns,
                                 '--kubeconfig', str(path)], stdout=log, stderr=log)


def pod_spec(with_claim=True):
    code = PROBE.read_text(encoding='utf8')
    cmd = ("cat > /tmp/probe.cu <<'CUDA'\n" + code + "\nCUDA\n"
           "nvcc -arch=compute_52 -code=compute_52 /tmp/probe.cu -o /tmp/probe\n"
           "/tmp/probe\nsleep 15")
    spec = {'automountServiceAccountToken': False, 'restartPolicy': 'Never',
            'tolerations': [{'key': 'nvidia.com/gpu', 'operator': 'Exists'}],
            'activeDeadlineSeconds': 180, 'terminationGracePeriodSeconds': 3,
            'securityContext': {'runAsUser': 65532, 'runAsGroup': 65532, 'fsGroup': 65532,
                                'runAsNonRoot': True, 'seccompProfile': {'type': 'RuntimeDefault'}},
            'volumes': [{'name': 'scratch', 'emptyDir': {'sizeLimit': '256Mi'}}],
            'containers': [{'name': 'cuda', 'image': IMAGE, 'imagePullPolicy': 'Never',
              'command': ['/bin/sh', '-ec', cmd], 'env': [{'name': 'HOME', 'value': '/tmp'},
              {'name': 'NVIDIA_VISIBLE_DEVICES', 'value': 'void'}],
              'securityContext': {'allowPrivilegeEscalation': False, 'readOnlyRootFilesystem': True,
                                  'capabilities': {'drop': ['ALL']}},
              'volumeMounts': [{'name': 'scratch', 'mountPath': '/tmp'}]}]}
    container = spec['containers'][0]
    if not with_claim:
        spec['nodeSelector'] = {'kubernetes.io/hostname': hostname}
        container['command'] = ['/bin/sh', '-ec', 'test ! -e /dev/dxg']
    else:
        container['resources'] = {'limits': {extended_key: '1'}}
    return spec


def used():
    return get('quota', 'gpu', '-n', ns).get('status', {}).get('used', {}).get(quota_key)


def verify(spec):
    device = spec['spec']['devices'][0]
    product = device['attributes']['productName']['string']
    memory = device['capacity']['memory']['value']
    expr = (f"device.driver == '{DRIVER}' && device.attributes['{DRIVER}'].productName == "
            f"{json.dumps(product)} && device.capacity['{DRIVER}'].memory.compareTo(quantity('{memory}')) == 0")
    kubectl('create', '-f', '-', obj={'kind': 'DeviceClass', 'apiVersion': API,
            'metadata': {'name': ns, 'labels': {'wsl-dra-test': ns}},
            'spec': {'selectors': [{'cel': {'expression': expr}}]}})
    create('ResourceQuota', 'gpu', spec={'hard': {quota_key: '1'}})
    wait('ResourceQuota used=0 hard=1', lambda: used() == '0' and
         get('quota','gpu','-n',ns)['status']['hard'].get(quota_key) == '1')
    print('Direct Pod limit:', extended_key, 'quota:', quota_key, flush=True)
    create('Pod', 'no-claim', spec=pod_spec(with_claim=False))
    wait('Control Pod exited', lambda: get('pod', 'no-claim', '-n', ns)['status']['phase']
         in ('Succeeded', 'Failed'))
    if get('pod', 'no-claim', '-n', ns)['status']['phase'] != 'Succeeded' or used() != '0':
        raise RuntimeError('unclaimed Pod saw /dev/dxg or consumed quota')
    print('Control without DRA: /dev/dxg absent, used=0', flush=True)
    runs = ['cuda-first', 'cuda-fails', 'cuda-delete', 'cuda-again']
    for name in runs:
        test_pod = pod_spec()
        fail = name == 'cuda-fails'
        if fail:
            test_pod['containers'][0]['command'][-1] += '\nexit 42'
        create('Pod', name, spec=test_pod)
        def phase():
            return get('pod', name, '-n', ns)['status']['phase']
        def running():
            state = phase()
            if state in ('Failed','Succeeded'):
                raise RuntimeError(name + ' exited before measurement: ' + state)
            return state == 'Running' and used() == '1'
        wait(name + ' Running, ResourceQuota used=1', running, 115)
        claims = get('resourceclaims', '-n', ns)['items']
        if len(claims) != 1 or get('resourceclaimtemplates', '-n', ns)['items']:
            raise RuntimeError('expected one automatic claim and no template')
        claim = claims[0]
        results = claim['status']['allocation']['devices']['results']
        if len(results) != 1 or results[0]['driver'] != DRIVER or results[0]['device'] != device['name']:
            raise RuntimeError('unexpected DRA device allocation')
        print('Automatic claim:', claim['metadata']['name'], 'matched GPU, no template', flush=True)
        actual = get('pod', name, '-n', ns)['spec']['nodeName']
        if actual != node:
            raise RuntimeError('unexpected node: ' + actual)
        print('Scheduled on', actual, 'without nodeSelector, used', used(), flush=True)
        if name == 'cuda-delete':
            wait('CUDA succeeded before deletion', lambda: '98176' in kubectl('logs', '-n', ns, name), 30)
            if phase() != 'Running':
                raise RuntimeError('Pod exited before active deletion')
            kubectl('delete', 'pod', name, '-n', ns, '--wait=false')
            wait('Active Pod deleted, generated Claim gone and used=0',
                 lambda: not get('resourceclaims', '-n', ns)['items'] and used() == '0'
                 and not kubectl('get', 'pod', name, '-n', ns, '--ignore-not-found', '-o', 'name'))
            continue
        if name == 'cuda-first':
            second = {'apiVersion': 'v1',
                      'kind': 'Pod',
                      'metadata': {'name': 'over-limit'}, 'spec': pod_spec()}
            result = kubectl('create', '-n', ns, '-f', '-', obj=second, allow_error=True)
            if not (result.returncode and b'exceeded quota' in result.stderr and quota_key.encode() in result.stderr):
                raise RuntimeError('unexpected quota decision ' + result.stderr.decode()[-380:])
            print('Second real', second['kind'], 'rejected by native quota:', result.stderr.decode().strip(), flush=True)
        wait(name + ' finished', lambda: phase() in ('Succeeded', 'Failed'), 160)
        log = kubectl('logs', '-n', ns, name)
        evidence = [s.split('\t') for s in log.splitlines() if s.startswith('GPU-PROBE-V1\t')]
        expected = 'Failed' if fail else 'Succeeded'
        status = get('pod', name, '-n', ns)['status']
        exit_code = status['containerStatuses'][0]['state']['terminated']['exitCode']
        if status['phase'] != expected or exit_code != (42 if fail else 0):
            raise RuntimeError(f"Unexpected {name} outcome: {status['phase']}, exit={exit_code}")
        if len(evidence) != 1 or len(evidence[0]) != 6 or evidence[0][-1] != '98176' or evidence[0][1].lower() != device['name']:
            raise RuntimeError('invalid CUDA evidence: ' + log[-380:])
        print('UUID matches, CUDA probe:', *evidence[0][2:], flush=True)
        wait(f'Generated claim gone, used=0, {expected} Pod retained, exit={exit_code}',
             lambda: used() == '0' and not get('resourceclaims', '-n', ns)['items']
             and phase() == expected, 180)


PLUGINS = Path('/var/lib/kubelet/plugins')


def run():
    global hostname
    info, spec = inspect_host()
    if not args.run:
        return
    hostname = info['metadata']['labels']['kubernetes.io/hostname']
    print('Run:', ns, flush=True)
    with tempfile.TemporaryDirectory(prefix=ns+'-', dir='/run') as scratch:
        directory = Path(scratch)
        socket_dir = PLUGINS / DRIVER
        socket_dir.mkdir(mode=0o700)
        proc = None
        created = published = False
        try:
            kubectl('create', 'namespace', ns)
            created = True
            proc = start_plugin(directory)

            def registered():
                if proc.poll() is not None:
                    raise RuntimeError('driver exited')
                return 'registered ' + DRIVER in (directory/'plugin.log').read_text()
            wait('Kubelet registered the WSL plugin', registered, 70)
            spec['metadata']['labels'] = {'wsl-dra-test': ns}
            spec['metadata']['ownerReferences'] = [{'apiVersion':'v1', 'kind':'Node', 'name':node,
                                                    'uid':info['metadata']['uid']}]
            kubectl('create', '-f', '-', obj=spec)
            published = True
            verify(spec)
        except BaseException:
            if created:
                print(kubectl('get', 'events', '-n', ns, '--sort-by=.metadata.creationTimestamp',
                              allow_error=True).stdout.decode()[-1700:], flush=True)
                for name in ('cuda-first', 'cuda-fails', 'cuda-again'):
                    print(kubectl('logs', name, '-n', ns, allow_error=True).stdout.decode()[-550:])
            raise
        finally:
            try:
                # Wait for kubelet unprepare before stopping the driver.
                if created:
                    kubectl('delete', 'pod', '--all', '-n', ns, '--timeout=90s')
                    kubectl('delete', 'resourceclaims', '--all', '-n', ns, '--timeout=90s')
                if published:
                    kubectl('delete', 'resourceslices', '-l', 'wsl-dra-test='+ns, '--timeout=30s')
                if created:
                    kubectl('delete', 'deviceclass', '-l', 'wsl-dra-test='+ns, '--ignore-not-found')
                    kubectl('delete', 'namespace', ns, '--timeout=120s')
                    print('Cleaned up', ns, flush=True)
            finally:
                if proc:
                    proc.terminate()
                    try:
                        proc.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait()
                    print((directory/'plugin.log').read_text()[-950:], flush=True)
                socket_dir.rmdir()


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--node', required=True)
    cli.add_argument('--binary', type=Path, default=HERE / 'wsl-dra')
    cli.add_argument('--run', action='store_true', help='create disposable test resources')
    args = cli.parse_args()
    node = args.node
    if not re.fullmatch('[a-z0-9][a-z0-9.-]*', node):
        cli.error('invalid node name')
    binary = str(args.binary.resolve(strict=True))
    ns = 'wsl-dra-' + secrets.token_hex(5)
    extended_key = 'deviceclass.resource.kubernetes.io/' + ns
    quota_key = 'requests.' + extended_key
    run()
