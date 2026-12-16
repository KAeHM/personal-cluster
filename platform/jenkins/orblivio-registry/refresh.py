"""Copy regional ECR tokens only into pre-created, named docker pull secrets."""
import base64
import datetime
import json
import ssl
import urllib.request
from pathlib import Path

REGISTRY = "756917284699.dkr.ecr.eu-central-1.amazonaws.com"
DESTINATIONS = (("read", "comunidades-qa", "orblivio-ecr"),
                ("read", "comunidades-prod", "orblivio-ecr"),
                ("publish", "ci-build", "orblivio-publisher"))

def payload(token):
    raw = base64.b64decode(token, validate=True)
    if not raw.startswith(b"AWS:") or len(raw) < 20:
        raise ValueError("Invalid ECR credential")
    config = json.dumps({"auths": {REGISTRY: {"auth": token}}}).encode()
    now = datetime.datetime.now(datetime.timezone.utc).isoformat()
    return json.dumps({"metadata": {"annotations": {"ci.kaehm.dev/refreshed-at": now}},
                       "data": {".dockerconfigjson": base64.b64encode(config).decode()}}).encode()

def refresh():
    api = Path("/apiserver")
    context = ssl.create_default_context(cafile=str(api / "ca.crt"))
    token = (api / "token").read_text().strip()
    for role, ns, name in DESTINATIONS:
        data = payload(Path("/tokens", role).read_text().strip())
        req = urllib.request.Request("https://kubernetes.default.svc/api/v1/namespaces/"+ns+"/secrets/"+name,
            method="PATCH", data=data, headers={"Content-Type":"application/merge-patch+json",
            "Authorization":"Bearer "+token})
        with urllib.request.urlopen(req, context=context, timeout=20) as response:
            if response.status != 200:
                raise RuntimeError("Unexpected Kubernetes status")
        print("Refreshed", ns, name)
if __name__ == "__main__":
    refresh()
