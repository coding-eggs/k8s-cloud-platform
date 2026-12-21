"""离线验证核对条件、只读默认值和整批写入保护。"""
import copy
import io
import unittest
from contextlib import redirect_stdout
from unittest.mock import MagicMock, patch

import backfill_namespace_uids as uid


class BackfillTest(unittest.TestCase):
    def setUp(self):
        self.row = dict(id="alloc", cluster_id="cluster", cluster_name="test",
                        namespace="movie", tenant="default", tenant_id="tenant",
                        service_account="default", role_name="admin", namespace_uid=None,
                        lifecycle="ACTIVE", lifecycle_error=None, expires_at=None, assigned=100)
        self.app = dict(id="app", namespace="movie", tenant_id="tenant", status="READY",
                        created=110, live_release_no=1, kind="Deployment", name="web",
                        resource_ns="movie", api_version="apps/v1", object_uid=None)
        self.data = ([self.row], [self.app], [], [])
        self.ns = dict(metadata=dict(uid="ns", creationTimestamp="1970-01-01T00:01:40Z"),
                       status=dict(phase="Active"))
        self.binding = dict(metadata=dict(name="tn-default", uid="rb"),
                            subjects=[dict(kind="ServiceAccount", namespace="platform-system",
                                           name="tn-default")],
                            roleRef=dict(apiGroup="rbac.authorization.k8s.io", kind="ClusterRole",
                                         name="tn-tpl-admin"))
        self.live = ({"movie": self.ns, "kube-system": {"metadata": {"uid": "system"}}},
                     {"movie": [self.binding]}, {"tn-default": {"uid": "sa"}},
                     {("movie", "Deployment", "web"): ("obj", "app", "<none>")})
        self.db = MagicMock()
        self.cur = self.db.cursor.return_value
        self.cur.execute.return_value = 1
        self.digest = uid.review(self.data, self.live, "system")[1]

    def state(self):
        return uid.review(self.data, self.live, "system")[0][0][0]

    def test_cluster_identity_required_and_existing_uid_never_overwritten(self):
        with self.assertRaisesRegex(ValueError, "没有已记录"):
            uid.review(self.data, self.live)
        with self.assertRaisesRegex(ValueError, "kube-system"):
            uid.review(self.data, self.live, "wrong")
        self.row["namespace_uid"] = "ns"
        self.assertEqual(uid.review(self.data, self.live)[0][0][0], "EXISTING")
        self.row["namespace_uid"] = "different"
        with self.assertRaisesRegex(ValueError, "整批停止"):
            uid.review(self.data, self.live)

    def test_only_active_permanent_and_unique(self):
        for change in [dict(lifecycle="STOPPED"), dict(expires_at=9999999999999),
                       dict(lifecycle_error="error"), dict(assigned=99), dict(assigned=None),
                       dict(service_account=None), dict(role_name="unexpected")]:
            with self.subTest(change=change), patch.dict(self.row, change):
                self.assertEqual(self.state(), "REVIEW")
        self.data[0].append(dict(self.row, id="another"))
        self.assertEqual(self.state(), "REVIEW")

    def test_rebuilt_missing_terminating_or_other_allocation(self):
        for change in [dict(creationTimestamp="1970-01-01T00:01:41Z"),
                       dict(deletionTimestamp="now"), dict(uid=None),
                       dict(labels={"platform.ackcp.cloud/allocation-id": "other"})]:
            with self.subTest(change=change), patch.dict(self.ns["metadata"], change):
                self.assertEqual(self.state(), "REVIEW")
        del self.live[0]["movie"]
        self.assertEqual(self.state(), "REVIEW")

    def test_binding_must_be_unambiguous_and_exact(self):
        with patch.dict(self.binding["subjects"][0], namespace="other"):
            self.assertEqual(self.state(), "REVIEW")
        with patch.dict(self.binding, subjects=self.binding["subjects"] * 2):
            self.assertEqual(self.state(), "REVIEW")
        with patch.dict(self.live[1], movie=[]):
            self.assertEqual(self.state(), "REVIEW")
        self.live[1]["movie"].append(self.binding)
        self.assertEqual(self.state(), "REVIEW")

    def test_app_ledger_and_label(self):
        self.assertEqual(self.state(), "READY")
        for change in [dict(object_uid="old"), dict(tenant_id="other"), dict(created=99),
                       dict(kind="Secret"), dict(kind=None), dict(resource_ns="other"),
                       dict(allocation_id="old"), dict(namespace_uid="old")]:
            with self.subTest(change=change), patch.dict(self.app, change):
                self.assertEqual(self.state(), "REVIEW")
        self.app["object_uid"] = "obj"
        self.assertEqual(self.state(), "READY")
        self.live[3][uid.resource_key(self.app)] = ("obj", "different", "<none>")
        self.assertEqual(self.state(), "REVIEW")
        self.live[3].clear()
        self.assertEqual(self.state(), "REVIEW")

    def test_middleware_and_history(self):
        self.data[2].append(dict(namespace="movie", tenant_id="other"))
        self.assertEqual(self.state(), "REVIEW")
        self.data[2].clear()
        self.data[3].append(dict(allocation_id="alloc", uid="old"))
        self.assertEqual(self.state(), "REVIEW")

    def run_script(self, token=None, *, fresh=None, locked=None):
        with patch.object(uid, "inventory", side_effect=[self.data, locked or self.data]), \
                patch.object(uid, "live_inventory", side_effect=[self.live, fresh or self.live]), \
                redirect_stdout(io.StringIO()):
            uid.run(self.db, "test", "cluster", "system", token)

    def test_default_transaction_only_reads(self):
        self.run_script()
        self.cur.execute.assert_called_once_with("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
        self.db.commit.assert_not_called()
        self.db.rollback.assert_called()

    def test_stale_batch_rejected(self):
        fresh = copy.deepcopy(self.live)
        fresh[0]["movie"]["metadata"]["uid"] = "new"
        locked = copy.deepcopy(self.data)
        locked[0][0]["tenant_id"] = "other"
        with self.assertRaises(ValueError):
            self.run_script("wrong")
        with self.assertRaises(ValueError):
            self.run_script(self.digest, fresh=fresh)
        with self.assertRaises(ValueError):
            self.run_script(self.digest, locked=locked)
        self.db.commit.assert_not_called()
        self.assertFalse(any(call.args[0] == uid.UPDATE for call in self.cur.execute.call_args_list))

    def test_write_only_ready(self):
        self.data[0].extend([dict(self.row, namespace="new", id="review"),
                             dict(self.row, namespace="kube-system", id="known", namespace_uid="system")])
        self.run_script(uid.review(self.data, self.live, "system")[1])
        self.cur.execute.assert_called_with(uid.UPDATE, ("ns", "alloc", "cluster", "tenant", "movie"))
        self.assertEqual(sum(c.args[0] == uid.UPDATE for c in self.cur.execute.call_args_list), 1)
        self.db.commit.assert_called_once()

    def test_concurrent_change_rolls_back(self):
        self.cur.execute.return_value = 0
        with self.assertRaisesRegex(ValueError, "整批回滚"):
            self.run_script(self.digest)
        self.db.commit.assert_not_called()
        self.db.rollback.assert_called()


if __name__ == "__main__":
    unittest.main()
