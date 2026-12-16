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
        check(doc["metadata"].get("namespace") in ("ci-system", "ci-build"), "Unexpected namespace")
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
check(quota["pods"] == "1" and quota["persistentvolumeclaims"] == "0", "Agent quota")
check(quota["limits.cpu"] == "3" and quota["limits.memory"] == "4Gi" and
      quota["limits.ephemeral-storage"] == "15Gi", "Agent limits")
priority = resource("PriorityClass", "jenkins-disposable")
check(priority["preemptionPolicy"] == "Never" and priority["value"] < 0, "Agent priority")
cloud, = config["clouds"]
cloud = cloud["kubernetes"]
check(cloud["containerCapStr"] == "1" and cloud["namespace"] == "ci-build" and cloud["webSocket"], "Cloud scope")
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
    if key == "orblivio-publisher":
        check([v["secret"]["secretName"] for v in pod["volumes"]] == ["orblivio-publisher"], "Publisher credential")
        check([c["name"] for c in pod["containers"] if c.get("volumeMounts")] == ["tools"], "Isolate publisher")
    else:
        check("orblivio-publisher" not in text and "secretName" not in text, "No credentials on build agents")
    if key == "node":
        requests = {c["name"]: c["resources"]["requests"]["cpu"] for c in pod["containers"]}
        limits = {c["name"]: c["resources"]["limits"]["cpu"] for c in pod["containers"]}
        check(requests == {"jnlp": "100m", "tools": "900m"}, "Node CPU requests")
        check(limits == {"jnlp": "500m", "tools": "2500m"}, "Node CPU limits")
    for container in pod["containers"]:
        security = container["securityContext"]
        check(security["runAsUser"] != 0 and security["allowPrivilegeEscalation"] is False, key)
        check("ALL" in security["capabilities"]["drop"], key)
        check(re.search(r"@sha256:[a-f0-9]{64}$", container["image"]), key)
        check({"cpu", "memory", "ephemeral-storage"} <= container["resources"]["limits"].keys(), key)

check(profiles == {"node", "node-pg16", "node-postgres", "python", "playwright", "kubernetes", "android", "orblivio-publisher"}, "Profiles")
for name in ("platform-smoke", "library-smoke", "library-source", "orblivio-verify", "orblivio-image"):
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
for cred, scope, mode in [("orblivio-source", "GLOBAL", "CONTENTS_READ"), ("orblivio-checks", "SYSTEM", "INHERIT_ALL")]:
    app = apps[cred]
    check(app["scope"] == scope and app["defaultPermissionsStrategy"] == mode, cred)
    check(app["repositoryAccessStrategy"] == {"specificRepositories": {
        "owner": "KAeHM", "repositories": ["comunidades"]}}, cred)
check("orblivio-checks" not in files["jobs.groovy"], "Check publishing must stay on controller")
check("orblivio.groovy" in files and "orblivioVerify(params.REVISION)" in files["jobs.groovy"], "Verifier")
check(set(resource("SealedSecret", "jenkins-ci-app")["spec"]["encryptedData"]) == {"CI_APP_ID", "CI_APP_KEY"}, "CI keys")
json.loads(resource("ConfigMap", "jenkins-dashboard")["data"]["jenkins.json"])
print(f"Verified {len(docs)} resources, {len(plugins)} plugin pins and {len(profiles)} agent profiles.")
