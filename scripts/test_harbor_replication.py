"""Offline tests for the opt-in worker image set. No Docker, Harbor or cluster required."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('harbor_replication', Path(__file__).with_name('harbor-replication.py'))
sync = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sync)


class LonghornImagesTest(unittest.TestCase):
    def test_chart_images_and_probe_are_covered(self):
        import re
        chart = Path(__file__).resolve().parents[1] / 'k8s-server/src/main/resources/charts/components/longhorn/1.12.2/chart'
        pairs = re.findall(r'^\s+repository: (longhornio/\S+)\s+(?:#.*\n\s*)?tag: (\S+)',
                           (chart / 'values.yaml').read_text(encoding='utf-8'), re.M)
        self.assertEqual(len(pairs), 13)
        self.assertCountEqual(sync.LONGHORN_IMAGES, [repo + ':' + tag for repo, tag in pairs] + ['library/busybox:1.37.0'])

    def test_longhorn_only_triggers_the_missing_tag(self):
        with patch.dict(os.environ, {'HARBOR_ADMIN_PASSWORD': 'test'}, clear=True), \
                patch.object(sys, 'argv', ['sync', '--longhorn', '--trigger']), \
                patch.object(sync.Harbor, 'call', side_effect=[None] + [{'digest':'present'}]*14), \
                patch.object(sync.Harbor, 'ensure_project'), \
                patch.object(sync.Harbor, 'ensure_registry', return_value=(5, 'ok')), \
                patch.object(sync.Harbor, 'ensure_policies', return_value=[]) as ensure, \
                patch.object(sync.Harbor, 'trigger_one', return_value=True) as trigger, \
                contextlib.redirect_stdout(io.StringIO()):
            sync.main()
        self.assertEqual(len(ensure.call_args.args[1]), 1)
        self.assertEqual(trigger.call_count, 1)


class MonitoringImagesTest(unittest.TestCase):
    def test_otel_collectors_and_prometheus_crd_job_can_be_synced_separately(self):
        refs = ['ghcr.io/open-telemetry/opentelemetry-collector-releases/opentelemetry-collector-contrib:0.161.0',
                'registry.k8s.io/kubectl:v1.37.4']
        self.assertEqual([image.ref for image in sync.selected_images(refs)], refs)


class TektonImagesTest(unittest.TestCase):
    def run_cli(self, *args):
        env = {'HARBOR_URL': 'https://harbor.example:8443', 'HARBOR_ADMIN_PASSWORD': 'test'}
        with patch.dict(os.environ, env, clear=True), patch.object(sys, 'argv', ['sync', '--tekton', *args]), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            sync.main()
        return out.getvalue()

    def test_plan_matches_chart_pins_and_regular_rules(self):
        manifest = json.loads(sync.TEKTON_MANIFEST.read_text(encoding='utf-8'))
        with patch.object(sync.Harbor, 'call', side_effect=AssertionError('network')), \
                patch('subprocess.run', side_effect=AssertionError('subprocess')):
            rows = [row.split() for row in self.run_cli(
                '--tekton-profile', 'all', '--include-windows', '--dry-run').splitlines()]
        self.assertEqual(26, len(rows))
        operators = [ref for ref, _, _ in rows if '/operator/' in ref]
        self.assertEqual(3, len(operators))
        self.assertTrue(all(ref.endswith(':v0.81.2') for ref in operators))
        runtime = {ref if '@' in ref else ref + '@' + digest for ref, _, digest in rows if ref not in operators}
        self.assertEqual({s.replace(':nanoserver@', '@') for s in manifest.values()}, runtime)
        for name in ('entrypoint', 'nop', 'controller', 'webhook'):
            self.assertTrue(any('/pipeline/' + name + '-' in ref for ref in runtime), name)
        self.assertNotIn('plumbing/tkn', str(rows))
        policies = [p for p in sync.build_policies('ghcr.io') if p['filters'][0]['value'].startswith('tektoncd/')]
        self.assertEqual(len(policies), len({p['name'] for p in policies}))
        self.assertCountEqual([ref for ref, _, _ in rows if ref.startswith('ghcr.io/')],
                              ['ghcr.io/' + ':'.join(f['value'] for f in p['filters']) for p in policies])
        for ref, target, _ in rows:
            self.assertEqual('harbor.example:8443/' + ref.replace('@sha256:', ':sha256-'), target)

    def test_profiles_and_custom_project(self):
        for profile, count in [('lite', 12), ('basic', 21), ('all', 25)]:
            with self.subTest(profile=profile):
                opts = ['--tekton-profile', profile, '--tekton-project', 'platform', '--dry-run']
                rows = [row.split() for row in self.run_cli(*opts).splitlines()]
                self.assertEqual(count, len(rows))
                self.assertFalse(any('mcr.microsoft.com' in ref for ref, _, _ in rows))
                self.assertTrue(all(target.startswith('harbor.example:8443/platform/') for _, target, _ in rows))
                self.assertEqual(profile != 'lite', any('postgresql' in ref for ref, _, _ in rows))
                self.assertEqual(profile == 'all', any('dashboard' in ref for ref, _, _ in rows))

    def test_digest_only_copy_uses_temporary_target_credentials_and_no_replication_policy(self):
        rows = [row.split() for row in self.run_cli('--dry-run').splitlines()]
        source, target, digest = next(row for row in rows if row[0].startswith('cgr.dev/'))
        self.assertTrue(source.startswith('cgr.dev/chainguard/busybox@sha256:'))
        responses = [None if ref == source else {'digest': d} for ref, _, d in rows] + [{'digest': digest}]
        for tool in ('docker', 'skopeo'):
            with self.subTest(tool=tool), patch.object(sync.Harbor, 'call', side_effect=responses), \
                    patch.object(sync.Harbor, 'ensure_project') as project, \
                    patch.object(sync.Harbor, 'ensure_registry', side_effect=AssertionError('policy')), \
                    patch('shutil.which', return_value='skopeo' if tool == 'skopeo' else None), \
                    patch('subprocess.run') as copy:
                self.run_cli('--trigger')
                project.assert_called_once_with('cgr.dev', keep_visibility=True)
                cmd, = copy.call_args.args
                self.assertEqual(tool, cmd[0])
                self.assertNotIn('test', ' '.join(cmd))
                self.assertNotIn('HARBOR_ADMIN_PASSWORD', copy.call_args.kwargs['env'])
                if tool == 'skopeo':
                    self.assertIn('--preserve-digests', cmd)
                    self.assertEqual(['docker://' + source, 'docker://' + target], cmd[-2:])
                    self.assertFalse(Path(cmd[cmd.index('--dest-authfile') + 1]).exists())
                else:
                    self.assertIn('--prefer-index=false', cmd)
                    self.assertEqual([target, source], cmd[-2:])
                    self.assertFalse(Path(cmd[cmd.index('--config') + 1]).exists())

    def test_direct_transfer_error_is_reported_and_no_implicit_success(self):
        rows = [row.split() for row in self.run_cli('--dry-run').splitlines()]
        responses = [None if ref.startswith('cgr.dev/') else {'digest': d} for ref, _, d in rows]
        with patch.object(sync.Harbor, 'call', side_effect=responses), \
                patch.object(sync.Harbor, 'ensure_project'), patch('subprocess.run', side_effect=FileNotFoundError), \
                contextlib.redirect_stderr(io.StringIO()) as err, self.assertRaisesRegex(SystemExit, 'busybox'):
            self.run_cli('--trigger')
        self.assertIn('Docker Buildx', err.getvalue())

    def test_conflicting_digest_fails_before_writing(self):
        with patch.object(sync.Harbor, 'call', return_value={'digest': 'sha256:' + '0' * 64}) as api, \
                self.assertRaisesRegex(SystemExit, '摘要冲突'):
            self.run_cli('--trigger')
        self.assertTrue(all(call.args[0] == 'GET' for call in api.call_args_list))

    def test_only_missing_images_are_copied_and_rechecked(self):
        rows = [row.split() for row in self.run_cli('--dry-run').splitlines()]
        existing = [{'digest': digest} for _, _, digest in rows]
        i = next(i for i, (ref, _, _) in enumerate(rows) if '/entrypoint' in ref)
        replies = existing.copy()
        replies[i] = None
        with patch.object(sync.Harbor, 'call', side_effect=replies + [existing[i]] + existing), \
                patch.object(sync.Harbor, 'ensure_project') as project, \
                patch.object(sync.Harbor, 'ensure_registry', return_value=(5, 'ok')), \
                patch.object(sync.Harbor, 'ensure_policies', return_value=[]) as ensure, \
                patch.object(sync.Harbor, 'trigger_one', return_value=True) as trigger:
            self.run_cli('--trigger', '--tekton-project', 'platform')
            self.run_cli('--verify', '--tekton-project', 'platform')
        project.assert_called_once_with('platform', keep_visibility=True)
        rule, = ensure.call_args.args[1]
        self.assertEqual('platform/ghcr.io', rule['dest_namespace'])
        self.assertEqual(0, rule['dest_namespace_replace_count'])
        self.assertFalse(rule['override'])
        self.assertEqual(rows[i][0], 'ghcr.io/' + ':'.join(f['value'] for f in rule['filters']))
        trigger.assert_called_once_with(rule['name'])

    def test_rejects_mixed_modes_and_invalid_projects_offline(self):
        with patch.object(sync.Harbor, 'call', side_effect=AssertionError('network')), \
                contextlib.redirect_stderr(io.StringIO()):
            for args in (('--all',), ('--only', 'ghcr.io'), ('--longhorn',), ('--verify', '--trigger'),
                         ('--tekton-project', 'bad/path'), ('--longhorn-project', 'platform')):
                with self.subTest(args=args), self.assertRaises(SystemExit):
                    self.run_cli(*args)


class ImageSelectionTest(unittest.TestCase):
    def test_current_cluster_prometheus_crd_job(self):
        ref = 'registry.k8s.io/kubectl:v1.37.4'
        self.assertEqual(ref, sync.selected_images([ref])[0].ref)

    def test_selection_is_exact_and_checks_for_missing_tags_before_triggering(self):
        refs = ['quay.io/strimzi/kafka:1.3.0-kafka-4.2.0', 'quay.io/strimzi/kafka:1.3.0-kafka-4.3.1',
                'docker.elastic.co/kibana/kibana:9.5.0']
        with patch.dict(os.environ, {'HARBOR_ADMIN_PASSWORD': 'test'}, clear=True), \
                patch.object(sys, 'argv', ['sync', '--images', *refs, refs[0], '--trigger']), \
                patch.object(sync.Harbor, 'call', side_effect=[
                    None, None, {'digest': 'existing'}, {'digest': 'one'}, {'digest': 'two'}]), \
                patch.object(sync.Harbor, 'ensure_project'), \
                patch.object(sync.Harbor, 'ensure_registry', return_value=(5, 'ok')), \
                patch.object(sync.Harbor, 'ensure_policies', return_value=[]) as ensure, \
                patch.object(sync.Harbor, 'trigger_one', return_value=True) as trigger, \
                contextlib.redirect_stdout(io.StringIO()):
            sync.main()
        policies = ensure.call_args.args[1]
        self.assertEqual([p['filters'][1]['value'] for p in policies], [ref.split(':')[1] for ref in refs[:2]])
        self.assertEqual(len(set(p['name'] for p in policies)), 2)
        self.assertTrue(all(not p['override'] for p in policies))
        self.assertEqual(trigger.call_count, 2)

    def test_rejects_unknown_or_unpinned_references_before_network_access(self):
        for ref in ('quay.io/strimzi/kafka', 'quay.io/strimzi/kafka:missing'):
            with self.assertRaises(ValueError):
                sync.selected_images([ref])


class CalicoTest(unittest.TestCase):
    def run_cli(self, *args, password=''):
        env = {'HARBOR_URL': 'https://harbor.example/', 'HARBOR_ADMIN_PASSWORD': password}
        with patch.dict(os.environ, env, clear=True), patch.object(sys, 'argv', ['sync', '--calico', *args]):
            with contextlib.redirect_stdout(io.StringIO()) as output:
                sync.main()
            return output.getvalue()

    def test_offline_plan_and_scope(self):
        with patch.object(sync.Harbor, 'call', side_effect=AssertionError('unexpected network')):
            rows = self.run_cli('--dry-run').splitlines()
        self.assertEqual(5, len(rows))
        self.assertEqual({r.split()[0].split('/')[-1].split(':')[0] for r in rows},
                         {'node', 'cni', 'csi', 'pod2daemon-flexvol', 'node-driver-registrar'})
        for row in rows:
            src, dst, digest = row.split()
            self.assertTrue(src.startswith('docker.io/calico/') and src.endswith(':v3.30.3'))
            self.assertEqual(dst, 'harbor.example/' + src)
            self.assertRegex(digest, r'^sha256:[0-9a-f]{64}$')
        for upstream in sync.IMAGES:
            self.assertFalse(any(p['filters'][0]['value'].startswith('calico/')
                                 for p in sync.build_policies(upstream)))

    def test_verify_anonymously_and_fail_on_missing_or_mismatch(self):
        with patch.object(sync.Harbor, 'call', return_value=None) as api:
            with self.assertRaises(SystemExit) as error:
                self.run_cli('--verify')
            self.assertNotEqual(0, error.exception.code)
            self.assertEqual(5, api.call_count)
            for call in api.call_args_list:
                self.assertEqual('GET', call.args[0])
                self.assertIn('/projects/docker.io/repositories/calico%252F', call.args[1])
                self.assertTrue(call.args[1].endswith('/artifacts/v3.30.3'))

    def test_fallback_copies_by_digest_and_keeps_docker_io_paths(self):
        copied = {}

        def lookup(method, path, **kwargs):
            self.assertEqual('GET', method)
            if path == '/api/v2.0/projects/docker.io':
                return {'project_id': 8}
            self.assertIn('/artifacts/', path)
            repo = path.split('/repositories/')[1].split('/artifacts/')[0].replace('%252F', '/')
            return {'digest': copied[repo]} if repo in copied else None

        def copy(command, **kwargs):
            self.assertEqual(['skopeo', 'copy'], command[:2])
            for flag in ('--all', '--preserve-digests', '--src-no-creds'):
                self.assertIn(flag, command)
            src, dest = command[-2:]
            repo, digest = src.split('mirror.example/')[1].split('@')
            self.assertEqual(sync.CALICO_WORKER_IMAGES[repo], digest)
            self.assertEqual(f'docker://harbor.example/docker.io/{repo}:v3.30.3', dest)
            copied[repo] = digest

        with patch.object(sync.Harbor, 'call', side_effect=lookup), patch('subprocess.run', side_effect=copy) as cmd:
            self.run_cli('--trigger', '--copy-from', 'mirror.example')
            self.run_cli('--trigger', '--copy-from', 'mirror.example')
            self.assertEqual(cmd.call_count, 5)

    def test_bad_combinations_never_write(self):
        with patch.object(sync.Harbor, 'call', side_effect=AssertionError('unexpected network')), \
                patch('subprocess.run', side_effect=AssertionError('unexpected command')), \
                contextlib.redirect_stderr(io.StringIO()):
            for args in (('--all',), ('--verify', '--trigger'), ('--delete-repo', 'docker.io/calico/node'),
                         ('--copy-from', 'mirror.example'), ('--trigger', '--copy-from', 'invalid/path')):
                with self.subTest(args=args), self.assertRaises(SystemExit):
                    self.run_cli(*args, password='test')

    def test_trigger_waits_for_its_own_execution(self):
        harbor = sync.Harbor('https://harbor.example', 'admin', 'test')
        for status, ok in [('Succeed', True), ('Failed', False), ('Stopped', False)]:
            with self.subTest(status=status), patch.object(harbor, 'call', side_effect=[
                [{'id': 9, 'name': 'worker'}], [{'id': 3, 'policy_id': 9}],
                '/api/v2.0/replication/executions/4', {'status': status},
            ]) as api, contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(ok, harbor.trigger_one('worker'))
                self.assertEqual(api.call_args_list[-1].args[1], '/api/v2.0/replication/executions/4')

    def test_fallback_ignores_old_and_concurrent_executions(self):
        harbor = sync.Harbor('https://harbor.example', 'admin', 'test')
        previous = [{'id': 3, 'policy_id': 9}]
        new = [{'id': 4, 'policy_id': 9}]
        for extra, ok in [([], False), (new, True), (new + [{'id': 5, 'policy_id': 9}], False)]:
            with self.subTest(extra=extra), patch.object(harbor, 'call', side_effect=[
                [{'id': 9, 'name': 'worker'}], previous, None, previous + extra, {'status': 'Succeed'},
            ]) as api, contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(ok, bool(harbor.trigger_one('worker', timeout=1, interval=1)))
                self.assertEqual(api.call_count, 5 if ok else 4)

    def test_sync_uses_only_missing_images_then_rechecks(self):
        images = {}
        policies = []
        triggers = []

        def api(method, path, body=None, **kw):
            if path == '/api/v2.0/projects/docker.io':
                return {'project_id': 8, 'metadata': {'public': 'false'}}
            if path == '/api/v2.0/registries':
                return [{'id': 9, 'url': 'https://registry-1.docker.io'}]
            if '/artifacts/' in path:
                repo = path.split('/repositories/')[1].split('/artifacts/')[0].replace('%252F', '/')
                return {'digest': images[repo]} if repo in images else None
            if path.startswith('/api/v2.0/replication/policies'):
                if method == 'GET':
                    return policies.copy()
                self.assertEqual('POST', method)
                self.assertEqual(9, body['src_registry']['id'])
                self.assertEqual('docker.io', body['dest_namespace'])
                self.assertEqual(0, body['dest_namespace_replace_count'])
                self.assertTrue(body['copy_by_chunk'])
                self.assertFalse(body['override'])
                self.assertEqual({'type': 'tag', 'value': 'v3.30.3'}, body['filters'][1])
                policies.append(dict(body, id=len(policies) + 1))
                return None
            self.fail((method, path))

        def replicate(name, **kwargs):
            repo = next(p for p in policies if p['name'] == name)['filters'][0]['value']
            triggers.append(repo)
            images[repo] = sync.CALICO_WORKER_IMAGES[repo]
            return True

        with patch.object(sync.Harbor, 'call', side_effect=api), patch.object(
                sync.Harbor, 'trigger_one', side_effect=replicate):
            self.run_cli('--trigger', password='test')
            self.run_cli('--trigger', password='test')
            self.run_cli('--verify')
            self.assertEqual(5, len(policies))
            self.assertCountEqual(sync.CALICO_WORKER_IMAGES, triggers)
            images['calico/node'] = 'sha256:' + '0' * 64
            with self.assertRaises(SystemExit):
                self.run_cli('--trigger', password='test')
            self.assertEqual(5, len(triggers))
            del images['calico/node']
            with patch.object(sync.Harbor, 'trigger_one', return_value=True):
                with self.assertRaises(SystemExit):
                    self.run_cli('--trigger', password='test')


class GpuOperatorTest(unittest.TestCase):
    def run_cli(self, *args, password=''):
        env = {'HARBOR_URL': 'https://harbor.example:8443', 'HARBOR_ADMIN_PASSWORD': password}
        with patch.dict(os.environ, env, clear=True), patch.object(sys, 'argv', ['sync', '--gpu-operator', *args]), \
                contextlib.redirect_stdout(io.StringIO()) as out:
            sync.main()
        return out.getvalue()

    def test_cluster_independent_plan(self):
        with patch.object(sync.Harbor, 'call', side_effect=AssertionError('network')), \
                patch('subprocess.run', side_effect=AssertionError('subprocess')):
            rows = [line.split() for line in self.run_cli('--dry-run').splitlines()]
            self.assertCountEqual([r[0] for r in rows], [
                'docker.io/nvidia/cuda:12.4.1-devel-ubuntu22.04',
                'nvcr.io/nvidia/gpu-operator:v26.7.3', 'nvcr.io/nvidia/dra-driver-nvidia-gpu:v0.5.1',
                'nvcr.io/nvidia/k8s/dcgm-exporter:4.7.0-4.9.0-distroless',
                'registry.k8s.io/nfd/node-feature-discovery:v0.20.1'])
            for src, target, digest in rows:
                self.assertEqual(target, 'harbor.example:8443/' + src)
                self.assertRegex(digest, r'^sha256:[0-9a-f]{64}$')
            extra = self.run_cli('--dry-run', '--gpu-external-nfd',
                                 '--gpu-driver-os', 'ubuntu24.04', '--gpu-driver-os', 'ubuntu22.04',
                                 '--gpu-driver-os', 'ubuntu24.04')
            self.assertEqual(len(extra.splitlines()), 7)
            self.assertNotIn('/nfd/', extra)
            self.assertNotIn('container-toolkit', extra)
            self.assertIn('cloud-native/k8s-driver-manager:v0.12.1', extra)
            self.assertIn('driver:595.91.07-ubuntu24.04', extra)
            self.assertNotIn('*', extra)
            self.assertNotIn('nvcr.io', sync.IMAGES)

    def test_full_plan_matches_manifest_with_optional_external_nfd(self):
        groups = json.loads(sync.GPU_MANIFEST.read_text(encoding='utf-8'))
        expected = {ref: digest for group in groups.values() for ref, digest in group.items()}
        self.assertEqual(9, len(expected))
        with patch.object(sync.Harbor, 'call', side_effect=AssertionError('network')), \
                patch('subprocess.run', side_effect=AssertionError('subprocess')):
            rows = [line.split() for line in self.run_cli('--gpu-full', '--dry-run').splitlines()]
            self.assertCountEqual(rows, [[ref, 'harbor.example:8443/' + ref, digest]
                                         for ref, digest in expected.items()])
            external = self.run_cli('--gpu-full', '--gpu-external-nfd', '--gpu-project', 'platform', '--dry-run')
            self.assertCountEqual([line.split() for line in external.splitlines()],
                                  [[ref, 'harbor.example:8443/platform/' + ref, digest]
                                   for ref, digest in expected.items() if ref not in groups['nfd']])

    def test_full_scope_requires_each_image_group_before_contacting_harbor(self):
        groups = json.loads(sync.GPU_MANIFEST.read_text(encoding='utf-8'))
        with patch.object(sync.Harbor, 'call', side_effect=AssertionError('network')):
            for name in ('drivers', 'driverManager', 'base', 'nfd'):
                with self.subTest(group=name), patch('json.load', return_value={**groups, name: {}}), \
                        self.assertRaisesRegex(SystemExit, name):
                    self.run_cli('--gpu-full', '--trigger', password='test')

    def test_bad_options_fail_before_writes(self):
        with patch.object(sync.Harbor, 'call', side_effect=AssertionError('network')), \
                patch('subprocess.run', side_effect=AssertionError('subprocess')), \
                contextlib.redirect_stderr(io.StringIO()):
            for opt in (('--all',), ('--calico',), ('--only', 'nvcr.io'), ('--verify', '--trigger'),
                        ('--trigger', '--copy-from', 'x.local'), ('--gpu-driver-os', '*'),
                        ('--gpu-full', '--gpu-driver-os', 'ubuntu24.04'),
                        ('--gpu-full', '--all'), ('--gpu-full', '--calico'),
                        ('--delete-policy', 'x'), ('--skopeo',), ('--gpu-project', 'invalid/path')):
                with self.subTest(opt=opt), self.assertRaises(SystemExit):
                    self.run_cli(*opt, password='test')
            for option in ('--gpu-full',):
                with patch.object(sys, 'argv', ['sync', option]), self.assertRaises(SystemExit):
                    sync.main()

    def test_full_scope_supports_existing_basic_images_and_missing_only_skopeo(self):
        options = ['--gpu-full', '--gpu-project', 'platform']
        rows = [line.split() for line in self.run_cli('--dry-run', *options).splitlines()]
        basic = {r.split()[0] for r in self.run_cli('--dry-run').splitlines()}
        initial = [{'digest': d} if src in basic else None for src, _, d in rows]
        missing = [(src, target, d) for src, target, d in rows if src not in basic]
        self.assertEqual(4, len(missing))
        replies = initial + [{'project_id': 3}] + [{'digest': d} for _, _, d in missing]
        with patch.object(sync.Harbor, 'call', side_effect=replies) as api, patch('subprocess.run') as copy:
            self.run_cli('--trigger', '--skopeo', *options)
        self.assertTrue(all(c.args[0] == 'GET' for c in api.call_args_list))
        self.assertEqual([['docker://' + src.rsplit(':', 1)[0] + '@' + digest, 'docker://' + target]
                          for src, target, digest in missing],
                         [c.args[0][-2:] for c in copy.call_args_list])

    def test_custom_project_matches_platform_project_prefix(self):
        opts = ['--gpu-project', 'platform']
        rows = [line.split() for line in self.run_cli('--dry-run', *opts).splitlines()]
        for src, target, digest in rows:
            self.assertEqual('harbor.example:8443/platform/' + src, target)
        with patch.object(sync.Harbor, 'call', side_effect=[{'digest': d} for _, _, d in rows]) as api:
            self.run_cli('--verify', *opts)
            self.assertIn('/projects/platform/repositories/nvcr.io%252Fnvidia%252Fgpu-operator/', api.call_args_list[0].args[1])
            self.assertIn('/projects/platform/repositories/registry.k8s.io%252Fnfd%252F', api.call_args_list[-1].args[1])

    def test_custom_project_keeps_upstream_in_replication_namespace(self):
        rows = [line.split() for line in self.run_cli('--dry-run', '--gpu-project', 'platform').splitlines()]
        registry_ids = {'nvcr.io': 1, 'registry.k8s.io': 2, 'docker.io': 3}
        with patch.object(sync.Harbor, 'call', return_value=None), \
                patch.object(sync.Harbor, 'ensure_project') as project, \
                patch.object(sync.Harbor, 'ensure_registry', side_effect=lambda u: (registry_ids[u], 'ok')), \
                patch.object(sync.Harbor, 'ensure_policies', return_value=[]) as policies:
            self.run_cli('--gpu-project', 'platform', password='test')
        project.assert_called_once_with('platform', keep_visibility=True)
        targets = set()
        for call in policies.call_args_list:
            registry_id, rules = call.args
            for rule in rules:
                repo, tag = rule['filters']
                namespace = rule['dest_namespace']
                self.assertEqual('platform', namespace.split('/')[0])
                self.assertEqual(registry_id, registry_ids[namespace.split('/')[1]])
                self.assertEqual(0, rule['dest_namespace_replace_count'])
                targets.add('harbor.example:8443/' + namespace + '/' + repo['value'] + ':' + tag['value'])
        self.assertEqual({target for _, target, _ in rows}, targets)

    def test_existing_conflicting_or_failed_lookup_never_writes(self):
        rows = self.run_cli('--gpu-full', '--dry-run').splitlines()
        ok = [{'digest': r.split()[-1]} for r in rows]
        with patch.object(sync.Harbor, 'call', side_effect=ok + ok) as api:
            self.run_cli('--gpu-full', '--trigger', password='test')
            self.run_cli('--gpu-full', '--verify')
            self.assertTrue(all(c.args[0] == 'GET' for c in api.call_args_list))
        for bad in ({'digest': 'sha256:' + '0' * 64}, {}, RuntimeError('403')):
            with self.subTest(bad=bad), patch.object(sync.Harbor, 'call', side_effect=[None] + ok[1:-1] + [bad]) as api:
                with self.assertRaises(SystemExit):
                    self.run_cli('--gpu-full', '--trigger', password='test')
                self.assertTrue(all(c.args[0] == 'GET' for c in api.call_args_list))

    def test_missing_only_multi_registry_and_recheck(self):
        def plan_for(*opts):
            return {src: digest for src, dst, digest in
                    (r.split() for r in self.run_cli('--dry-run', *opts).splitlines())}

        options = ['--gpu-full']
        plan = plan_for(*options)
        found = plan_for('--gpu-external-nfd')
        missing = plan.keys() - found.keys()
        rules = {}
        triggers = []

        def api(method, path, body=None, **kw):
            if '/artifacts/' in path:
                self.assertEqual(method, 'GET')
                registry, tail = path.split('/projects/')[1].split('/repositories/')
                repo, tag = tail.split('/artifacts/')
                ref = registry + '/' + repo.replace('%252F', '/') + ':' + tag
                self.assertIn(ref, plan)
                return {'digest': found[ref]} if ref in found else None
            if path.startswith('/api/v2.0/projects/') and method == 'GET':
                return {'project_id': 1, 'metadata': {'public': 'false'}}
            if path == '/api/v2.0/registries' and method == 'GET':
                return [{'id': 1, 'url': 'https://nvcr.io'}, {'id': 2, 'url': 'https://registry.k8s.io'}]
            if path.startswith('/api/v2.0/replication/policies'):
                if method == 'GET':
                    return list(rules.values())
                self.assertEqual('POST', method)
                self.assertNotIn(body['name'], rules)
                self.assertFalse(body['override'])
                self.assertEqual(0, body['dest_namespace_replace_count'])
                self.assertEqual(1 if body['dest_namespace'] == 'nvcr.io' else 2, body['src_registry']['id'])
                rules[body['name']] = dict(body, id=len(rules)+1)
                return None
            self.fail((method, path))

        def replicate(name):
            rule = rules[name]
            repo, tag = rule['filters']
            ref = rule['dest_namespace'] + '/' + repo['value'] + ':' + tag['value']
            self.assertNotIn(ref, found)
            found[ref] = plan[ref]
            triggers.append(ref)
            return True

        with patch.object(sync.Harbor, 'call', side_effect=api), \
                patch.object(sync.Harbor, 'trigger_one', side_effect=replicate):
            preview = self.run_cli('--trigger', '--dry-run', *options)
            self.assertCountEqual([line.split()[0] for line in preview.splitlines()], missing)
            with self.assertRaises(SystemExit):
                self.run_cli('--verify', *options)
            self.run_cli('--trigger', *options, password='test')
            self.run_cli('--trigger', *options, password='test')
            self.assertEqual(found, plan)
            self.run_cli('--verify', *options)
            self.assertEqual(len(rules), len(missing))
            self.assertCountEqual(triggers, missing)
            del found[triggers[0]]
            with patch.object(sync.Harbor, 'trigger_one', return_value=True), self.assertRaises(SystemExit):
                self.run_cli('--trigger', *options, password='test')

    def test_skopeo_uses_upstream_digest_and_original_target_tag(self):
        rows = [line.split() for line in self.run_cli('--dry-run').splitlines()]
        src, target, digest = rows[0]
        responses = [None] + [{'digest': d} for _, _, d in rows[1:]] + [{'project_id': 5}, {'digest': digest}]
        with patch.object(sync.Harbor, 'call', side_effect=responses), patch('subprocess.run') as copy:
            self.run_cli('--trigger', '--skopeo')
        cmd = copy.call_args.args[0]
        self.assertIn('--preserve-digests', cmd)
        self.assertIn('--all', cmd)
        self.assertEqual(['docker://' + src.rsplit(':', 1)[0] + '@' + digest, 'docker://' + target], cmd[-2:])


if __name__ == '__main__':
    unittest.main()
