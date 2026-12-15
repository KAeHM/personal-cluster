"""Seal the reviewed main branch as a read-only Git snapshot for the local Jenkins pod."""
import argparse
import base64
import json
from pathlib import Path
import re
import subprocess
import tempfile

parser = argparse.ArgumentParser()
parser.add_argument("checkout", type=Path)
parser.add_argument("commit", help="Reviewed full Git SHA on origin/main")
parser.add_argument("--cert", type=Path, required=True, help="Sealed Secrets public certificate")
args = parser.parse_args()
platform = Path(__file__).resolve().parents[1] / "platform/jenkins"


def git(*params, cwd=args.checkout):
    return subprocess.check_output(["git", *params], cwd=cwd).decode().strip()


if git("remote", "get-url", "origin") not in (
    "https://github.com/KAeHM/jenkins-shared-library.git",
    "git@github.com:KAeHM/jenkins-shared-library.git",
):
    raise SystemExit("Unexpected shared library origin")
if not re.fullmatch("[a-f0-9]{40}", args.commit) or git("rev-parse", "origin/main") != args.commit:
    raise SystemExit("Fetch the reviewed revision first")
if git("rev-parse", "main") != args.commit:
    raise SystemExit("Local main differs from the requested revision")

with tempfile.TemporaryDirectory() as tmp:
    repo = Path(tmp) / "snapshot"
    git("clone", "--bare", "--no-local", "--single-branch", "--branch", "main", "--no-tags", ".", str(repo))
    if git("rev-parse", "HEAD", cwd=repo) != args.commit:
        raise SystemExit("Snapshot does not match")
    git("repack", "-ad", cwd=repo)
    git("update-server-info", cwd=repo)
    pack, = (repo / "objects/pack").glob("pack-*.pack")
    files = {"HEAD": repo / "HEAD", "refs": repo / "info/refs", "packs": repo / "objects/info/packs",
             "pack": pack, "idx": pack.with_suffix(".idx")}
    data = {k: base64.b64encode(p.read_bytes()).decode() for k, p in files.items()}
    if sum(map(len, data.values())) > 750000:
        raise SystemExit("Library is too large for a snapshot")
    secret = dict(apiVersion="v1", kind="Secret", type="Opaque",
                  metadata=dict(name="jenkins-library", namespace="ci-system"), data=data)
    sealed = json.loads(subprocess.check_output(
        ["kubeseal", "--cert", str(args.cert), "--format", "json"], input=json.dumps(secret).encode()))
    assert set(sealed["spec"]["encryptedData"]) == set(data)
    manifest = platform / "controller.yaml"
    content, count = re.subn("objects/pack/pack-[a-f0-9]{40}", "objects/pack/" + pack.stem, manifest.read_text())
    if count != 2:
        raise SystemExit("Unexpected number of Git pack files in controller deployment")
    settings = platform / "controller.yml"
    config, count = re.subn('defaultVersion: "[a-f0-9]{40}"', f'defaultVersion: "{args.commit}"', settings.read_text())
    if count != 1:
        raise SystemExit("Expected a single pinned library")
    manifest.write_text(content)
    settings.write_text(config)
    (platform / "jenkins-library-sealed.json").write_text(json.dumps(sealed, indent=2) + "\n")
    print("Sealed shared library at", args.commit)
