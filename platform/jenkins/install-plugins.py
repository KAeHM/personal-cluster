"""Resolve only the reviewed lock, never a floating update center at boot."""
import concurrent.futures
import hashlib
import pathlib
import re
import shutil
import time
import urllib.request

cache = pathlib.Path('/cache/jenkins-plugins')
cache.mkdir(parents=True, exist_ok=True)
destination = pathlib.Path('/plugins')


def install(entry):
    name, version, digest = entry.split()
    if not re.fullmatch(r'[A-Za-z0-9_.+-]+', name + version):
        raise ValueError(name)
    artifact = cache / (digest + '.jpi')
    for attempt in range(5):
        if artifact.is_file() and hashlib.sha256(artifact.read_bytes()).hexdigest() == digest:
            shutil.copyfile(artifact, destination / (name + '.jpi'))
            return
        host = ['updates.jenkins.io/download', 'get.jenkins.io'][attempt % 2]
        url = f'https://{host}/plugins/{name}/{version}/{name}.hpi'
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                data = response.read()
            if hashlib.sha256(data).hexdigest() != digest:
                raise ValueError('unverified plugin ' + name)
            tmp = cache / (name + '.part')
            tmp.write_bytes(data)
            tmp.replace(artifact)
        except (OSError, ValueError) as exc:
            print(name, str(exc), flush=True)
            time.sleep(2 ** attempt)
    if artifact.is_file() and hashlib.sha256(artifact.read_bytes()).hexdigest() == digest:
        shutil.copyfile(artifact, destination / (name + '.jpi'))
        return
    raise RuntimeError(name)


entries = pathlib.Path('/opt/jenkins-config/plugins.lock').read_text().splitlines()
with concurrent.futures.ThreadPoolExecutor(5) as pool:
    list(pool.map(install, entries))
print('Verified plugins:', len(entries))
