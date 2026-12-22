import unittest

from platform_ingress import PORTS, render


class IngressPolicyTest(unittest.TestCase):
    def test_istio_only_reaches_gateway(self):
        nodes = {key: key for key in ["web", *PORTS]}
        direct = render("system", "app1", nodes, "monitor")["items"]
        routed = render("system", "app1", nodes, "monitor", istio_namespace="ingress",
                        istio_gateway="edge")["items"]
        for before, after in zip(direct, routed):
            if after["metadata"]["name"] != "platform-gateway-ingress":
                self.assertEqual(before, after)
                continue
            rule = after["spec"]["ingress"][0]
            self.assertEqual(rule["ports"], [{"protocol": "TCP", "port": 8090}])
            self.assertEqual(rule["from"][:-1], before["spec"]["ingress"][0]["from"])
            self.assertEqual(rule["from"][-1], {
                "namespaceSelector": {"matchLabels": {"kubernetes.io/metadata.name": "ingress"}},
                "podSelector": {"matchLabels": {"app": "edge", "istio": "edge"}}
            })
        with self.assertRaises(ValueError):
            render("system", "app1", nodes, "monitor", istio_namespace="ingress")
