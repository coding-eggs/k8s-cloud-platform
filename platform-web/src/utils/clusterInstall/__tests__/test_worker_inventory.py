import copy
import shlex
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

    def test_wsl_detection_is_per_new_worker_and_does_not_claim_hardware(self):
        kernels = {"wk": "Linux 6.18.58.1-microsoft-standard-WSL2", "custom": "Linux 6.8.0 WSLInterop",
                   "native": "Linux 6.8.0-50-generic", "wsl-name-only": "Linux 6.8.0-azure"}
        kernels = {n: inventory.WorkerProbe(value) for n, value in kernels.items()}
        variables = {n: {} for n in kernels}
        flags = inventory.registration_flags(kernels, variables, kernels)
        expected = "--node-labels=nvidia.com/gpu.deploy.driver=false,nvidia.com/gpu.deploy.container-toolkit=false"
        self.assertEqual(flags, {"wk": [expected], "custom": [expected]})
        self.assertEqual(inventory.registration_flags({"wk": inventory.WorkerProbe("Linux microsoft-wsl2")}, variables, ["wk"]),
                         {"wk": [expected]})
        for failed in [{}, {"wk": ""}, {"wk": "Linux"}, {"wk": "Linux 6.0\nWSL"}, {"wk": "Darwin x86_64"}]:
            with self.subTest(failed=failed), self.assertRaisesRegex(ValueError, "wk"):
                inventory.registration_flags({n: inventory.WorkerProbe(v) for n,v in failed.items()}, variables, ["wk"])

    def test_cdi_check_distinguishes_a_missing_hook_from_a_new_wsl_host(self):
        wsl = "Linux 6.18-microsoft-WSL2"
        native = "Linux 6.8-generic"
        with patch("builtins.print") as report:
            self.assertEqual(inventory.read_kernel_probe("native", native), inventory.WorkerProbe(native))
            self.assertEqual(inventory.read_kernel_probe("wsl", wsl), inventory.WorkerProbe(wsl))
            self.assertEqual(inventory.read_kernel_probe("native", native + "\nCDI_DXG_CHECK"), inventory.WorkerProbe(native))
            report.assert_not_called()
            self.assertEqual(inventory.read_kernel_probe("wsl", wsl + "\nCDI_DXG_CHECK"), inventory.WorkerProbe(wsl))
            self.assertIn("未在 PATH", report.call_args.args[-1])
            inventory.read_kernel_probe("wsl", wsl + "\nCDI_DXG_CHECK\nCDI_HOST_HOOK_FOUND")
            self.assertIn("已发现 nvidia-cdi-hook", report.call_args.args[-1])
            with self.assertRaises(ValueError):
                inventory.read_kernel_probe("wsl", wsl + "\nunexpected")

    def test_only_confirmed_single_wsl_gpu_registers_a_discovery_hint(self):
        kernel = "Linux 6.18-microsoft-standard-WSL2"
        single = inventory.read_kernel_probe("wk", kernel + "\nCDI_DXG_CHECK\nWSL_SINGLE_NVIDIA")
        flags = inventory.registration_flags({"wk": single}, {"wk": {}}, ["wk"])["wk"]
        self.assertIn("platform.coding.com/gpu-discovery=wsl-dxg", flags[0])
        self.assertNotIn("nvidia.com/gpu.present", flags[0])
        self.assertEqual(inventory.wsl_flags("wk", {"kubelet_custom_flags": flags}, True), flags)
        without = inventory.read_kernel_probe("wk", kernel + "\nCDI_DXG_CHECK")
        self.assertFalse(without.wsl_gpu)
        with self.assertRaises(ValueError):
            inventory.read_kernel_probe("wk", "Linux 6.18\nCDI_DXG_CHECK\nWSL_SINGLE_NVIDIA")
        with self.assertRaises(ValueError):
            inventory.wsl_flags("wk", {"node_labels": {"platform.coding.com/gpu-discovery": "other"}}, True)

    def test_wsl_registration_preserves_existing_flags_without_duplicating_labels(self):
        driver, toolkit = inventory.WSL_GPU_LABELS
        original = ["--max-pods=42", "--node-labels=pool=dev," + driver + "=false"]
        result = inventory.wsl_flags("wk", {"kubelet_custom_flags": original, "node_labels": {"rack": "a"}})
        self.assertEqual(result, original + ["--node-labels=" + toolkit + "=false"])
        self.assertEqual(inventory.wsl_flags("wk", {"kubelet_custom_flags": result}), result)
        self.assertEqual(inventory.wsl_flags("wk", {"kubelet_custom_flags": ["--node-labels", "pool=a"]}),
                         ["--node-labels", "pool=a", inventory.WSL_LABEL_FLAG])
        for conflict in [{"node_labels": {driver: "true"}}, {"node_labels": {toolkit: False}},
                         {"kubelet_custom_flags": ["--node-labels=" + toolkit + "=true"]},
                         {"kubelet_custom_flags": ["--node-labels", driver + "=pre-installed"]},
                         {"kubelet_custom_flags": ["--node-labels={{ dynamic }}"]},
                         {"kubelet_custom_flags": "{{ flags }}"}, {"kubelet_custom_flags": ["--"]}]:
            with self.subTest(conflict=conflict), self.assertRaisesRegex(ValueError, "wk"):
                inventory.wsl_flags("wk", conflict)

    def test_only_wsl_receives_first_registration_flags_in_both_inventory_formats(self):
        workers = [self.worker, dict(self.worker, name="native", ip="10.0.0.3")]
        flags = {"wk": ["--node-labels=pool=test", inventory.WSL_LABEL_FLAG]}
        for doc in [self.hosts, {"kube_node": {"hosts": {"cp": None}}}]:
            updated = yaml.safe_load(inventory.render(yaml.safe_dump(doc), workers, flags))
            hosts = (updated["all"] if "all" in updated else updated["kube_node"])["hosts"]
            self.assertEqual(hosts["wk"]["kubelet_custom_flags"], flags["wk"])
            self.assertNotIn("kubelet_custom_flags", hosts["native"])
            self.assertNotIn("node_labels", hosts["wk"])
        lines = inventory.render_ini("[kube_node]\ncp\n", workers, flags).splitlines()
        ini_flags = shlex.split(lines[-2])[-1]
        self.assertEqual(json.loads(ini_flags.split("=", 1)[1]), flags["wk"])
        self.assertNotIn("kubelet_custom_flags", lines[-1])

    def test_preview_and_apply_probe_only_new_hosts_and_refuse_ineffective_flags(self):
        import os
        with tempfile.TemporaryDirectory() as temp:
            previous = os.getcwd()
            os.chdir(temp)
            try:
                Path("scale.yml").touch()
                path = Path("hosts.ini")
                original = "[kube_control_plane]\ncp\n"
                path.write_text(original)
                control = {"_meta": {"hostvars": {"cp": {"ip": "10.0.0.1"}}},
                           "kube_control_plane": {"hosts": ["cp"]}}
                candidate = copy.deepcopy(control)
                candidate["kube_node"] = {"hosts": ["wk"]}
                candidate["_meta"]["hostvars"]["wk"] = inventory.host_vars(self.worker)
                plan = {"clusterUid": "uid", "workers": [self.worker]}
                with patch.object(inventory, "probe_controls", return_value={"cp": {"uid": "uid", "nodes": {"items": []}}}), \
                     patch.object(inventory, "probe_worker_kernels", side_effect=[{}, {"wk": inventory.WorkerProbe("Linux 6-WSL2")},
                                                                                 {"wk": inventory.WorkerProbe("Linux 6-WSL2")}]) as probe, \
                     patch.object(inventory, "run", side_effect=list(map(json.dumps, [
                         control, candidate, control, candidate, control, candidate, candidate]))):
                    with self.assertRaisesRegex(ValueError, "Linux"):
                        inventory.apply(path, plan, False)
                    with self.assertRaisesRegex(ValueError, "模板"):
                        inventory.apply(path, plan, True)
                    template = Path("roles/kubernetes/node/templates/kubelet.env.v1beta1.j2")
                    template.parent.mkdir(parents=True)
                    template.write_text("{{ kubelet_custom_flags | join(' ') }}")
                    with self.assertRaisesRegex(ValueError, "被覆盖"):
                        inventory.apply(path, plan, True)
                self.assertEqual([call.args[1] for call in probe.call_args_list], [["wk"]] * 3)
                self.assertFalse(list(Path(".").glob(".worker-preview-*")))
                self.assertEqual(path.read_text(), original)
            finally:
                os.chdir(previous)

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
