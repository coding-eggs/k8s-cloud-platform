"""AdmissionReview v1 lab. Run without arguments for offline examples."""
import argparse
import base64
import json
import ssl
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

KEY = "lab.example.com/environment"
API = "admission.k8s.io/v1"


def review(path, request):
    """These two handlers never read cluster credentials or persist data."""
    labels = request["object"]["metadata"].get("labels") or {}
    response = {"uid": request["uid"], "allowed": True}
    if path == "/mutate":
        if KEY not in labels:
            if not labels:
                op = {"op": "add", "path": "/metadata/labels", "value": {KEY: "test"}}
            else:
                token = KEY.replace("~", "~0").replace("/", "~1")
                op = {"op": "add", "path": "/metadata/labels/" + token, "value": "test"}
            patch = json.dumps([op], separators=(",", ":")).encode()
            response.update(patchType="JSONPatch", patch=base64.b64encode(patch).decode())
    elif path == "/validate":
        if labels.get(KEY) not in ("test", "dev"):
            response.update(allowed=False, status={
                "code": 403, "message": f"{KEY} must be test or dev"
            })
    else:
        raise ValueError("unknown route")
    return {"apiVersion": API, "kind": "AdmissionReview", "response": response}


def demo():
    # Short input objects contain only the fields used by review().
    for index, labels in enumerate([None, {"app": "demo"}, {KEY: "dev"}, {KEY: "prod"}]):
        meta = {} if labels is None else {"labels": labels}
        req = {"uid": f"case-{index}", "object": {"metadata": meta}, "dryRun": True}
        print("\ninput:", json.dumps(req))
        mutated = review("/mutate", req)["response"]
        print("mutate:", json.dumps(mutated))
        # Simulate only the two add operations this lab can generate.
        if "patch" in mutated:
            op, = json.loads(base64.b64decode(mutated["patch"]))
            print("decoded patch:", op)
            if op["path"] == "/metadata/labels":
                meta["labels"] = op["value"]
            else:
                assert op["path"] == "/metadata/labels/lab.example.com~1environment"
                meta["labels"][KEY] = op["value"]
        assert "patch" not in review("/mutate", req)["response"]
        result = review("/validate", req)["response"]
        print("validate:", json.dumps(result))
        assert result["allowed"] == (index != 3)
        assert result["uid"] == req["uid"]


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200 if self.path == "/ready" else 404)
        self.end_headers()

    def do_POST(self):
        if self.path not in ("/mutate", "/validate"):
            self.send_error(404)
            return
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 1048576:
                raise ValueError("invalid body length")
            body = json.loads(self.rfile.read(size))
            if body["apiVersion"] != API or body["kind"] != "AdmissionReview":
                raise ValueError("expected AdmissionReview v1")
            data = json.dumps(review(self.path, body["request"])).encode()
        except (ValueError, KeyError, TypeError, AttributeError):
            self.send_error(400)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--serve", action="store_true")
    args = parser.parse_args()
    if args.serve:
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain("/tls/tls.crt", "/tls/tls.key")
        with ThreadingHTTPServer(("0.0.0.0", 8443), Handler) as server:
            server.socket = tls.wrap_socket(server.socket, server_side=True)
            server.serve_forever()
    else:
        demo()
