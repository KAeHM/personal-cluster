"""Validate rendered Jenkins resources, including the YAML embedded in JCasC.

Run with Python 3, PyYAML and kubectl. No cluster credentials are used.
"""
import json
from pathlib import Path
import re
import subprocess
import yaml

root = Path(__file__).resolve().parents[1]
docs = list(yaml.safe_load_all(subprocess.check_output(
    ["kubectl", "kustomize", str(root / "platform/jenkins")])))


def resource(kind, name):
    item, = [r for r in docs if r["kind"] == kind and r["metadata"]["name"] == name]
    return item


def check(condition, message):
    if not condition:
        raise ValueError(message)


for doc in docs:
    check(doc["kind"] != "Secret", "Plaintext Secret")
    if doc["kind"] not in ("Namespace", "PriorityClass"):
        check(doc["metadata"].get("namespace") in ("ci-system", "ci-build", "ci-release"), "Unexpected namespace")
    if doc["kind"] == "Namespace":
        check(doc["metadata"]["labels"]["pod-security.kubernetes.io/enforce"] == "restricted", "Pod security")

deployment = resource("Deployment", "jenkins")["spec"]["template"]["spec"]
volume = next(v for v in deployment["volumes"] if v["name"] == "config")
files = resource("ConfigMap", volume["configMap"]["name"])["data"]
jc = yaml.safe_load(files["controller.yml"])
config = jc["jenkins"]
check(config["numExecutors"] == 0 and config["slaveAgentPort"] == -1, "Controller executors or agent TCP enabled")
check(config["authorizationStrategy"]["globalMatrix"]["entries"] == [
    {"user": {"name": "KAeHM", "permissions": ["Overall/Administer"]}}
], "Unexpected Jenkins access")
plugins = set()
for line in files["plugins.lock"].splitlines():
    name, version, digest = line.split()
    check(name not in plugins and re.fullmatch(r"[a-f0-9]{64}", digest), name)
    plugins.add(name)

check("github-checks" not in plugins, "Read-only GitHub App cannot publish check runs")

quota = resource("ResourceQuota", "agent-cap")["spec"]["hard"]
check(quota["pods"] == "2" and quota["persistentvolumeclaims"] == "1" and quota["requests.storage"] == "1Gi", "Agent quota")
check(quota["limits.cpu"] == "5" and quota["limits.memory"] == "8Gi" and
      quota["limits.ephemeral-storage"] == "30Gi", "Agent limits")
priority = resource("PriorityClass", "jenkins-disposable")
check(priority["preemptionPolicy"] == "Never" and priority["value"] < 0, "Agent priority")
cloud, private = config["clouds"]
cloud = cloud["kubernetes"]
check(cloud["containerCapStr"] == "2" and cloud["namespace"] == "ci-build" and cloud["webSocket"], "Cloud scope")
check(deployment["nodeSelector"]["kubernetes.io/hostname"] == "cp-1", "Controller location")
for job, host in (("jenkins-backup", "cp-1"), ("orblivio-ecr-refresh", "worker-1")):
    spec = resource("CronJob", job)["spec"]["jobTemplate"]["spec"]["template"]["spec"]
    check(spec["nodeSelector"]["kubernetes.io/hostname"] == host, job)
for name, ns in (("orblivio-transfer", "ci-build"), ("npm-cache", "ci-system")):
    claim = resource("PersistentVolumeClaim", name)
    check(claim["metadata"]["namespace"] == ns and claim["spec"]["storageClassName"] == "local-path", name)
    check(claim["spec"]["accessModes"] == ["ReadWriteOnce"], name)
cache = resource("Deployment", "npm-cache")["spec"]["template"]["spec"]
check(cache["nodeSelector"]["kubernetes.io/hostname"] == "worker-1" and
      cache["automountServiceAccountToken"] is False, "Cache location and isolation")
config_map = next(v["configMap"]["name"] for v in cache["volumes"] if "configMap" in v)
nginx = resource("ConfigMap", config_map)["data"]["nginx.conf"]
for text in ("proxy_ssl_verify on;", "proxy_pass_request_headers off;", "max_size=3g", "set $registry registry.npmjs.org;"):
    check(text in nginx, "Registry cache " + text)
profiles = set()
for template in cloud["templates"]:
    key = template["label"]
    check(key not in profiles and template["serviceAccount"] == "ci-agent", key)
    profiles.add(key)
    text = template["yaml"]
    check(not any(isinstance(e, yaml.events.AliasEvent) for e in yaml.parse(text)), "Unsupported Kubernetes plugin YAML alias")
    pod = yaml.safe_load(text)["spec"]
    check(pod["automountServiceAccountToken"] is False and pod["priorityClassName"] == priority["metadata"]["name"], key)
    check(pod["nodeSelector"]["kubernetes.io/hostname"] == "worker-1", key)
    check(not any("hostPath" in v for v in pod.get("volumes", [])), key)
    check({c["name"] for c in pod["containers"]} >= {"jnlp", "tools"}, key)
    volumes = pod.get("volumes", [])
    claims = [v["persistentVolumeClaim"] for v in volumes if "persistentVolumeClaim" in v]
    if key in ("orblivio-publisher", "orblivio-builder"):
        claim, = claims
        readonly = key == "orblivio-publisher"
        check(claim["claimName"] == "orblivio-transfer" and claim.get("readOnly", False) == readonly, key)
        mounts = [(c["name"], m["mountPath"], m.get("readOnly", False)) for c in pod["containers"]
                  for m in c.get("volumeMounts", []) if m["name"] == "transfer"]
        check(mounts == [("tools", "/transfer", readonly)], key)
    else:
        check(not volumes, "Unexpected shared storage for " + key)
    if key == "orblivio-publisher":
        check([v["secret"]["secretName"] for v in volumes if "secret" in v] == ["orblivio-publisher"], "Publisher credential")
        check([c["name"] for c in pod["containers"] if c.get("volumeMounts")] == ["tools"], "Isolate publisher")
    else:
        check("orblivio-publisher" not in text and "secretName" not in text, "No credentials on build agents")
    if key in ("node", "orblivio-builder"):
        requests = {c["name"]: c["resources"]["requests"]["cpu"] for c in pod["containers"]}
        limits = {c["name"]: c["resources"]["limits"]["cpu"] for c in pod["containers"]}
        check(requests == {"jnlp": "100m", "tools": "1400m"}, "Node CPU requests")
        check(limits == {"jnlp": "250m", "tools": "2250m"}, "Node CPU limits")
    for container in pod["containers"]:
        security = container["securityContext"]
        check(security["runAsUser"] != 0 and security["allowPrivilegeEscalation"] is False, key)
        check("ALL" in security["capabilities"]["drop"], key)
        check(re.search(r"@sha256:[a-f0-9]{64}$", container["image"]), key)
        check({"cpu", "memory", "ephemeral-storage"} <= container["resources"]["limits"].keys(), key)

check(profiles == {"node", "node-pg16", "node-postgres", "python", "playwright", "kubernetes", "android", "orblivio-builder", "orblivio-publisher"}, "Profiles")
for name in ("platform-smoke", "library-smoke", "library-source", "orblivio-verify", "orblivio-image", "orblivio-release"):
    check(f"pipelineJob('{name}')" in files["jobs.groovy"], name)
library, = jc["unclassified"]["globalUntrustedLibraries"]["libraries"]
check(re.fullmatch("[a-f0-9]{40}", library["defaultVersion"]) and not library["allowVersionOverride"], "Library pin")
check(resource("Ingress", "jenkins")["metadata"]["annotations"]["traefik.ingress.kubernetes.io/router.entrypoints"] == "qaprivate", "Public UI")
hook, = resource("Ingress", "jenkins-hook")["spec"]["rules"][0]["http"]["paths"]
check(hook["path"] == "/github-webhook/" and hook["pathType"] == "Exact" and
      hook["backend"]["service"]["port"]["name"] == "hook", "Unexpected public route")
check("github" in config["securityRealm"] and "local" not in config["securityRealm"], "GitHub sign-in")
check(library["retriever"]["modernSCM"]["scm"]["gitSource"]["credentialsId"] == "kaehm-library", "App authentication")
apps = {item["gitHubApp"]["id"]: item["gitHubApp"] for item in
        jc["credentials"]["system"]["domainCredentials"][0]["credentials"] if "gitHubApp" in item}
app = apps["orblivio-source"]
check(app["scope"] == "GLOBAL" and app["defaultPermissionsStrategy"] == "CONTENTS_READ", "Read-only source")
check(app["repositoryAccessStrategy"] == {"specificRepositories": {
    "owner": "KAeHM", "repositories": ["comunidades"]}}, "Application repository scope")
check("orblivio-checks" not in apps and "orblivio.groovy" not in files, "Legacy polling enabled")
check("orblivioVerify(params.REVISION)" in files["jobs.groovy"], "Verifier")
release = files["jobs.groovy"].split("pipelineJob('orblivio-release')")[1]
check("disableConcurrentBuilds()" in release and "triggers" not in release and
      "['validar', 'compilar', 'preparar', 'publicar']" in release and
      "orblivioRelease(params.REVISION, params.MODE, params.DOCKER_RECEIPT)" in release, "Manual release")
check(not config.get("nodes"), "Remove permanent Windows executors")
check("location = /wsagents/" not in files["nginx.conf"] and "cli|wsagents|" in files["nginx.conf"],
      "Do not expose inbound agents")
check("cpsScm" not in files["jobs.groovy"], "No mutable pipeline definitions")
cloud = private["kubernetes"]
check(cloud["namespace"] == "ci-release" and cloud["containerCapStr"] == "2" and cloud["webSocket"], "Release cloud")
claim = resource("PersistentVolumeClaim", "orblivio-releases")
check(claim["metadata"]["namespace"] == "ci-release" and claim["spec"]["accessModes"] == ["ReadWriteOnce"], "Release state")
access = {"validar": {"git-read", "kube"}, "android": {"android"}}
access["preparar"] = access["validar"] | {"state", "desktop", "actions", "registry"}
access["publicar"] = access["preparar"] | {"git-write", "argo", "downloads", "play"}
for tmpl in cloud["templates"]:
    key = tmpl["label"]
    mode = key.removeprefix("orblivio-")
    expected = access.pop(mode)
    check(key not in profiles and tmpl["nodeUsageMode"] == "EXCLUSIVE", key)
    profiles.add(key)
    identity = {"android": "android", "publicar": "promotion"}.get(mode, "coordinator")
    check(tmpl["serviceAccount"] == "orblivio-" + identity, key)
    sa = resource("ServiceAccount", tmpl["serviceAccount"])
    check(sa["automountServiceAccountToken"] is False and sa["metadata"]["namespace"] == "ci-release", key)
    pod = yaml.safe_load(tmpl["yaml"])
    check(pod["metadata"]["labels"]["ci.kaehm.dev/role"] == ("android" if mode == "android" else "coordinator"), key)
    spec = pod["spec"]
    check(spec["automountServiceAccountToken"] is False and spec["securityContext"]["runAsNonRoot"], key)
    check(spec["nodeSelector"] == {"kubernetes.io/hostname": "worker-1"}, key)
    volumes = {v["name"]: v for v in spec["volumes"]}
    check(set(volumes) == expected, key + " volumes")
    for name, volume in volumes.items():
        if name == "state":
            check(volume["persistentVolumeClaim"] == {"claimName": "orblivio-releases"}, key)
        elif name in ("kube", "play"):
            token = volume["projected"]["sources"][0]["serviceAccountToken"]
            check(token.get("audience") == ("orblivio-play" if name == "play" else None) and
                  token["expirationSeconds"] <= 3600, key + " projection")
        else:
            check(volume["secret"] == {"secretName": "orblivio-" + name, "defaultMode": 288}, key)
    inbound, tools = spec["containers"]
    check(inbound["name"] == "jnlp" and not inbound.get("volumeMounts") and tools["name"] == "tools", key)
    for c in (inbound, tools):
        sec = c["securityContext"]
        check(sec["runAsUser"] == 1000 and not sec["allowPrivilegeEscalation"] and
              sec["capabilities"]["drop"] == ["ALL"] and re.search(r"@sha256:[a-f0-9]{64}$", c["image"]), key)
    check({v["name"] for v in tools["volumeMounts"]} == expected, key + " mounts")
    for mount in tools["volumeMounts"]:
        check(mount.get("readOnly", False) == (mount["name"] != "state"), key + " access")
check(not access, "Missing release profiles")
# Check both the producer and the largest coordinator concurrently, including jnlp.
def quantity(v, suffix):
    return int(v.removesuffix(suffix))

limits = {}
for tmpl in cloud["templates"]:
    containers = yaml.safe_load(tmpl["yaml"])["spec"]["containers"]
    entries = [c["resources"]["limits"] for c in containers]
    limits[tmpl["label"]] = (
        sum(quantity(c["cpu"], "m") for c in entries),
        sum(quantity(c["memory"], "Gi") * 1024 if c["memory"].endswith("Gi")
            else quantity(c["memory"], "Mi") for c in entries),
        sum(quantity(c["ephemeral-storage"], "Gi") for c in entries))
android = limits.pop("orblivio-android")
quota = resource("ResourceQuota", "release-cap")["spec"]["hard"]
ceiling = (int(quota["limits.cpu"]) * 1000, quantity(quota["limits.memory"], "Gi") * 1024,
           quantity(quota["limits.ephemeral-storage"], "Gi"))
check(quota["pods"] == "2" and all(a + b <= cap for coordinator in limits.values()
      for a, b, cap in zip(coordinator, android, ceiling)), "Release quota too small")
reader = list(yaml.safe_load_all((root / "ops/orblivio-release-read.yaml").read_text(encoding="utf8")))
check(len(reader) == 6, "Unexpected release RBAC")
for obj in reader:
    check(obj["metadata"]["namespace"] in {"kube-system", "argocd", "comunidades-prod"}, "Release boundary")
    if obj["kind"] == "Role":
        check(all(rule["verbs"] == (["list"] if rule["resources"] == ["pods"] else ["get"])
                  and rule["resources"][0] in {"pods","deployments","services","applications"}
                  for rule in obj["rules"]), "Only allow release observations")
    else:
        check(obj["kind"] == "RoleBinding" and obj["roleRef"]["name"] == "orblivio-release-read"
              and obj["subjects"] == [{"kind": "ServiceAccount", "name": "orblivio-" + name,
                  "namespace": "ci-release"} for name in ("coordinator", "promotion")], "Release identities")
check(set(resource("SealedSecret", "jenkins-ci-app")["spec"]["encryptedData"]) == {"CI_APP_ID", "CI_APP_KEY"}, "CI keys")
json.loads(resource("ConfigMap", "jenkins-dashboard")["data"]["jenkins.json"])
print(f"Verified {len(docs)} resources, {len(plugins)} plugin pins and {len(profiles)} agent profiles.")
