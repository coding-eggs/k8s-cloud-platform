"""Render policies for one platform application. Reads no credentials or cluster state."""
import argparse
import json
import re

PORTS = {"gateway": 8090, "api": 8081, "auth": 9527, "k8s-server": 8080}
SOURCES = {"gateway": ["web"], "api": ["gateway"], "auth": ["web", "gateway", "api", "k8s-server"],
           "k8s-server": ["api"]}


def label(value):
    if not re.fullmatch(r"[A-Za-z0-9](?:[A-Za-z0-9_.-]{0,61}[A-Za-z0-9])?", value):
        raise argparse.ArgumentTypeError("Expected a nonempty Kubernetes label value")
    return value


def namespace(value):
    if not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", value):
        raise argparse.ArgumentTypeError("Expected a namespace name")
    return value


def render(ns, app, nodes, monitor, *, istio_namespace=None, istio_gateway=None):
    if (istio_namespace is None) != (istio_gateway is None):
        raise ValueError("Specify both the Istio namespace and gateway workload label")
    if istio_gateway is not None:
        namespace(istio_namespace)
        label(istio_gateway)
    if len(set(nodes.values())) != len(nodes):
        raise ValueError("Each platform service must have a distinct workload key")

    def selector(service):
        return {"platform.coding/app": app, "platform.coding/app-node": nodes[service]}

    def peer(source_ns, labels):
        return {"namespaceSelector": {"matchLabels": {"kubernetes.io/metadata.name": source_ns}},
                "podSelector": {"matchLabels": labels}}

    policies = []
    for service, port in PORTS.items():
        sources = [peer(ns, selector(src)) for src in SOURCES[service]]
        if service == "gateway":
            sources.append(peer(monitor, {"app.kubernetes.io/name": "alertmanager"}))
            # An Istio TCPRoute establishes a new connection from the gateway Pod.
            if istio_gateway:
                sources.append(peer(istio_namespace, {"istio": istio_gateway, "app": istio_gateway}))
        policies.append({
            "apiVersion": "networking.k8s.io/v1", "kind": "NetworkPolicy",
            "metadata": {"namespace": ns, "name": "platform-" + service + "-ingress"},
            "spec": {"podSelector": {"matchLabels": selector(service)}, "policyTypes": ["Ingress"],
                     "ingress": [{"from": sources, "ports": [{"protocol": "TCP", "port": port}]}]}
        })
    return {"apiVersion": "v1", "kind": "List", "items": policies}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--namespace", type=namespace, default="platform-system")
    parser.add_argument("--monitor", type=namespace, default="monitor")
    parser.add_argument("--app-id", type=label, required=True)
    parser.add_argument("--istio-namespace", type=namespace)
    parser.add_argument("--istio-gateway", type=label, help="Shared value of the ingress Pod app and istio labels")
    services = ["web", *PORTS]
    for key in services:
        parser.add_argument("--" + key, type=label, required=True, dest=key)
    args = parser.parse_args()
    if bool(args.istio_namespace) != bool(args.istio_gateway):
        parser.error("--istio-namespace and --istio-gateway must be supplied together")
    print(json.dumps(render(args.namespace, args.app_id, {s: vars(args)[s] for s in services}, args.monitor,
                            istio_namespace=args.istio_namespace, istio_gateway=args.istio_gateway),
                     indent=2))
