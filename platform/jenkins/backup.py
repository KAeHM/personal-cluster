"""Archive completed run records. Configuration and credentials live in GitOps."""
import tarfile
from pathlib import Path

jobs = Path('/jobs')
count = 0
with tarfile.open('/snapshot/history.tgz', 'w:gz', compresslevel=3) as tar:
    for path in sorted(jobs.rglob('*')):
        if path.is_symlink() or not path.is_file() or not path.resolve().is_relative_to(jobs):
            continue
        if path.name == 'nextBuildNumber':
            pass
        elif path.name == 'build.xml' and path.parent.name.isdigit() and path.parent.parent.name == 'builds':
            if b'<result>' not in path.read_bytes():
                continue
        else:
            continue
        tar.add(path, arcname='jobs/' + str(path.relative_to(jobs)), recursive=False)
        count += 1
if count == 0:
    raise RuntimeError('no build records')
print('Archived records:', count)
