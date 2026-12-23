import argparse
import contextlib
import io
import json
import re
import unittest
from unittest.mock import patch

import migrate_control_plane_affinity as migration


def legacy():
    return {"nodeAffinity": {migration.REQUIRED: {"nodeSelectorTerms": [{
        "matchExpressions": [{"key": k, "operator": "DoesNotExist"} for k in migration.KEYS]
    }]}}}


def deployment(name):
    return {
        "kind": "Deployment",
        "metadata": {"namespace": "team", "name": name, "generation": 7, "resourceVersion": "123",
                     "uid": "uid-" + name, "labels": {"platform.coding/app": "demo",
                     "platform.coding/app-node": name, "platform.coding/managed": "true",
                     "app.kubernetes.io/managed-by": "k8s-cloud-platform"}},
        "spec": {"replicas": 1, "strategy": {"type": "RollingUpdate"},
                 "template": {"spec": {"affinity": legacy()}}},
        "status": {"observedGeneration": 7, "replicas": 1, "updatedReplicas": 1,
                   "availableReplicas": 1, "readyReplicas": 1}
    }


class MigrationTest(unittest.TestCase):
    def setUp(self):
        self.items = {k: deployment(k) for k in ("a", "b")}
        self.opts = argparse.Namespace(context="dev", namespace="team", app_id="demo",
                                       deployments=["a", "b"], apply=None)
        self.actions = []
        self.stop = False

    def kube(self, *args):
        self.assertEqual(args[:4], ("--context", "dev", "-n", "team"))
        action = args[4]
        if action == "get":
            return json.dumps(self.items[args[6]])
        self.actions.append(action)
        if action == "patch":
            obj = self.items[args[6]]
            ops = json.loads(args[args.index("-p") + 1])
            self.assertEqual(ops, [
                {"op": "test", "path": "/metadata/uid", "value": obj["metadata"]["uid"]},
                {"op": "test", "path": "/metadata/resourceVersion", "value": "123"},
                {"op": "remove", "path": migration.BASE}])
            obj["spec"]["template"]["spec"].pop("affinity")
            obj["metadata"]["generation"] += 1
            obj["status"]["observedGeneration"] += 1
        elif action == "rollout":
            if self.stop:
                raise RuntimeError("timeout")
        else:
            self.fail(action)

    def execute(self):
        with patch.object(migration, "kubectl", self.kube), contextlib.redirect_stdout(io.StringIO()) as log:
            code = migration.migrate(self.opts)
            return code, log.getvalue()

    def preview(self):
        code, log = self.execute()
        self.assertEqual(code, 2)
        self.assertEqual(self.actions, [])
        self.opts.apply = re.search(r"--apply ([0-9a-f]+)", log).group(1)

    def test_sequential_guarded_cleanup_and_idempotent_verification(self):
        self.preview()
        self.assertEqual(self.execute()[0], 0)
        self.opts.apply = None
        self.assertEqual(self.execute()[0], 0)
        self.assertEqual(self.actions, ["patch", "rollout", "patch", "rollout"])

    def test_skip_services_already_released_with_new_template(self):
        self.items["a"]["spec"]["template"]["spec"].pop("affinity")
        self.preview()
        self.assertEqual(self.execute()[0], 0)
        self.assertEqual(self.actions, ["patch", "rollout"])

    def test_stale_plan_unrelated_or_unready_object_never_written(self):
        self.preview()
        self.items["b"]["metadata"]["uid"] = "replacement"
        with self.assertRaises(ValueError):
            self.execute()
        self.items["b"]["metadata"]["labels"]["platform.coding/app"] = "another"
        with self.assertRaises(ValueError):
            self.execute()
        self.items["b"] = deployment("b")
        self.items["b"]["status"]["readyReplicas"] = 0
        with self.assertRaises(ValueError):
            self.execute()
        self.assertEqual(self.actions, [])

    def test_rollout_failure_stops_before_next_service(self):
        self.preview()
        self.stop = True
        with self.assertRaises(RuntimeError):
            self.execute()
        self.assertEqual(self.actions, ["patch", "rollout"])

    def test_mixed_and_partial_terms_require_review(self):
        for additional in ([], [{"key": "region", "operator": "Exists"}]):
            af = legacy()
            term = af["nodeAffinity"][migration.REQUIRED]["nodeSelectorTerms"][0]
            term["matchExpressions"][1:] = additional
            with self.assertRaises(ValueError):
                migration.removal_path(af)

    def test_keep_other_affinity_fields(self):
        af = legacy()
        af["podAntiAffinity"] = {"preferredDuringSchedulingIgnoredDuringExecution": []}
        self.assertEqual(migration.removal_path(af), migration.BASE + "/nodeAffinity")
        af["nodeAffinity"]["preferredDuringSchedulingIgnoredDuringExecution"] = [{"weight": 1}]
        self.assertEqual(migration.removal_path(af), migration.BASE + "/nodeAffinity/" + migration.REQUIRED)
        del af["nodeAffinity"][migration.REQUIRED]
        self.assertIsNone(migration.removal_path(af))


if __name__ == "__main__":
    unittest.main()
