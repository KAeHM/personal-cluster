"""Archive the records and step graphs of finished pipelines, never the entire home."""
from pathlib import Path
import re
import tarfile
import xml.etree.ElementTree as XML

jobs = Path("/jobs")
runs = 0


def include(tar, path):
    if path.is_symlink() or not path.is_file() or path.resolve() != path:
        raise RuntimeError(f"Unexpected file in Jenkins history: {path}")
    tar.add(path, arcname="jobs/" + str(path.relative_to(jobs)), recursive=False)


with tarfile.open("/snapshot/history.tgz", "w:gz", compresslevel=3) as archive:
    for counter in sorted(jobs.rglob("nextBuildNumber")):
        builds = counter.parent / "builds"
        if not builds.is_dir() or builds.resolve() != builds:
            continue
        for record in sorted(builds.glob("[0-9]*/build.xml")):
            if not record.parent.name.isdigit() or record.resolve() != record:
                continue
            root = XML.parse(record).getroot()
            if not root.findtext("result") or root.findtext("completed") == "false":
                continue
            if (root.tag == "flow-build" or "WorkflowRun" in root.tag) and root.find("execution") is not None:
                graph = record.parent / "workflow-completed/flowNodeStore.xml"
                if graph.is_file():
                    include(archive, graph)
                else:
                    nodes = [p for p in (record.parent / "workflow").glob("*.xml")
                             if re.fullmatch(r"[0-9]+(?:-actions)?\.xml", p.name)]
                    if not nodes:
                        raise RuntimeError(f"Missing flow graph for {record}")
                    for node in nodes:
                        include(archive, node)
            include(archive, record)
            runs += 1
        include(archive, counter)

if runs == 0:
    raise RuntimeError("No completed builds")
print("Archived builds:", runs)
