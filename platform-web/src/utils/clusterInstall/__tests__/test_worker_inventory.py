import copy
import sys
import unittest
from unittest.mock import patch
import tempfile
import json
import yaml
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import worker_inventory as inventory


class WorkerInventoryTest(unittest.TestCase):
    def setUp(self):
        self.hosts = {"all": {"vars": {"custom": True}, "hosts": {"cp": {"ip": "10.0.0.1", "custom": "keep"}},
                              "children": {"kube_control_plane": {"hosts": {"cp": None}},
                                           "kube_node": {"hosts": {"cp": None}}, "etcd": {"hosts": {"cp": None}}}}}
        self.worker = {"name": "wk", "ip": "10.0.0.2", "sshUser": "ops", "sshPort": 2222}

    def test_merge_preserves_old_hosts_groups_and_variables(self):
        before = copy.deepcopy(self.hosts)
        inventory.merge(self.hosts, [self.worker])
        self.assertEqual({"ansible_host": "10.0.0.2", "ip": "10.0.0.2", "access_ip": "10.0.0.2",
                          "ansible_user": "ops", "ansible_port": 2222}, self.hosts["all"]["hosts"].pop("wk"))
        self.assertIn("wk", self.hosts["all"]["children"]["kube_node"]["hosts"])
        del self.hosts["all"]["children"]["kube_node"]["hosts"]["wk"]
        self.assertEqual(before, self.hosts)

    def test_expanded_hostvars_catch_address_and_name_conflicts(self):
        for name, ip in [("remote", "10.0.0.3"), ("wk", "10.0.0.2")]:
            with self.subTest(name=name), self.assertRaises(ValueError):
                inventory.check_conflicts({"_meta": {"hostvars": {"remote": {"access_ip": "10.0.0.2"}}}},
                                          [dict(self.worker, name=name, ip=ip)])

    def test_ssh_hostname_resolving_to_new_address_conflicts(self):
        records = [(None, None, None, "", ("10.0.0.2", 0))]
        with patch("socket.getaddrinfo", return_value=records), self.assertRaises(ValueError):
            inventory.check_conflicts({"_meta": {"hostvars": {"dedicated-etcd": {"ansible_host": "etcd.lan"}}}},
                                      [self.worker])

    def test_each_inventory_control_plane_must_prove_cluster_identity(self):
        with self.assertRaises(ValueError):
            inventory.check_identity(["cp", "cp2"], {"cp": "expected", "cp2": "wrong"}, "expected")
        with self.assertRaises(ValueError):
            inventory.check_identity(["cp"], {}, "expected")
        inventory.check_identity(["cp"], {"cp": "expected"}, "expected")

    def test_existing_host_vars_cannot_redirect_new_worker_or_assign_control_role(self):
        content = {"_meta": {"hostvars": {"wk": inventory.host_vars(self.worker)}},
                   "kube_node": {"hosts": ["wk"]}, "kube_control_plane": {"hosts": ["cp"]}}
        inventory.check_merged(content, [self.worker])
        bad = copy.deepcopy(content)
        bad["_meta"]["hostvars"]["wk"]["ansible_host"] = "10.0.0.1"
        with self.assertRaises(ValueError):
            inventory.check_merged(bad, [self.worker])
        content["kube_control_plane"]["hosts"].append("wk")
        with self.assertRaises(ValueError):
            inventory.check_merged(content, [self.worker])

    def test_render_keeps_original_text_and_handles_empty_worker_group(self):
        original = ("all:\n  hosts:\n    cp: {ip: 10.0.0.1}  # existing host\n"
                    "  children:\n    kube_control_plane:\n      hosts: {cp: null}\n"
                    "    kube_node:\n      hosts: {} # empty\n")
        updated = inventory.render(original, [self.worker])
        self.assertIn("cp: {ip: 10.0.0.1}  # existing host", updated)
        self.assertIn("# empty", updated)
        group = yaml.safe_load(updated)["all"]["children"]["kube_node"]["hosts"]
        self.assertIn("wk", group)

    def test_supports_top_level_yaml_groups_and_original_ini(self):
        original = "kube_control_plane:\n  hosts:\n    cp:\nkube_node:\n  hosts:\n    cp:\n"
        self.assertEqual("10.0.0.2", yaml.safe_load(inventory.render(original, [self.worker]))["kube_node"]["hosts"]["wk"]["ip"])
        ini = "[kube_control_plane]\ncp ansible_host=10.0.0.1\n[all:vars]\ncustom=kept\n"
        output = inventory.render_ini(ini, [self.worker])
        self.assertTrue(output.startswith(ini))
        self.assertIn("[kube_node]\nwk ansible_host=10.0.0.2", output)

    def test_live_conflict_prevents_original_file_write(self):
        import os
        with tempfile.TemporaryDirectory() as temp:
            previous = os.getcwd()
            os.chdir(temp)
            try:
                Path("scale.yml").touch()
                path = Path("hosts.ini")
                path.write_text("[kube_control_plane]\ncp\n")
                effective = {"_meta": {"hostvars": {"cp": {"ip": "10.0.0.1"}}}, "kube_control_plane": {"hosts": ["cp"]}}
                live = {"items": [{"metadata": {"name": "wk"}, "status": {}}]}
                with patch.object(inventory, "run", return_value=json.dumps(effective)), patch.object(
                        inventory, "probe_controls", return_value={"cp": {"uid": "uid", "nodes": live}}):
                    with self.assertRaisesRegex(ValueError, "冲突"):
                        inventory.apply(path, {"clusterUid": "uid", "workers": [self.worker]}, True)
                self.assertEqual(path.read_text(), "[kube_control_plane]\ncp\n")
            finally:
                os.chdir(previous)


if __name__ == "__main__":
    unittest.main()
