#!/usr/bin/env bash
# Checks every reference between the workflows, so a rename or a deleted file cannot leave a dangling one:
#   - each `uses: ./.github/workflows/X.yaml` and `uses: ./.github/actions/X` exists;
#   - each `needs:` entry names a job of the same file;
#   - each `needs.<job>.outputs.<name>` / `needs.<job>.result` in a job names a job in that job's OWN `needs:` (the
#     needs context holds direct dependencies only, not transitive ones), and <name> is an output of <job> (its `outputs:` or, for a reusable-workflow call, the
#     callee's `on.workflow_call.outputs`);
#   - the modules validate-artifacts.yaml checks are exactly the modules that publish (the ones with the
#     com.vanniktech.maven.publish plugin): the probes, benches and footprint modules are never published.
# Plain python3 (no PyYAML): the workflows keep a regular two-space layout.
set -eu
root="$(cd "$(dirname "$0")/../../.." && pwd)"
exec python3 -I - "$root" <<'PY'
import os, re, sys, glob

root = sys.argv[1]
errors = []


def err(msg):
    errors.append(msg)


def indent(line):
    return len(line) - len(line.lstrip(" "))


def strip(line):
    return re.sub(r"\s+#.*$", "", line.rstrip("\n"))


def parse(path):
    """-> (jobs, call_outputs). jobs: name -> {needs, uses, outputs, body}."""
    lines = open(path).read().split("\n")
    jobs, call_outputs = {}, set()
    i = 0
    n = len(lines)
    in_jobs = False
    cur = None
    # workflow_call outputs
    for idx, l in enumerate(lines):
        if re.match(r"^  workflow_call:\s*$", l):
            j = idx + 1
            while j < n and (not lines[j].strip() or indent(lines[j]) > 2):
                if re.match(r"^    outputs:\s*$", lines[j]):
                    k = j + 1
                    while k < n and (not lines[k].strip() or indent(lines[k]) > 4):
                        m = re.match(r"^      ([A-Za-z0-9_-]+):\s*$", lines[k])
                        if m:
                            call_outputs.add(m.group(1))
                        k += 1
                j += 1
    for idx, l in enumerate(lines):
        if re.match(r"^jobs:\s*$", l):
            in_jobs = True
            continue
        if not in_jobs:
            continue
        if l.strip() and indent(l) == 0 and not l.startswith("#"):
            in_jobs = False
            continue
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", l)
        if m:
            cur = m.group(1)
            jobs[cur] = {"needs": [], "uses": None, "outputs": set(), "body": []}
            continue
        if cur is None:
            continue
        jobs[cur]["body"].append(l)
    for name, job in jobs.items():
        body = job["body"]
        for idx, l in enumerate(body):
            s = strip(l)
            m = re.match(r"^    needs:\s*(.*)$", s)
            if m:
                v = m.group(1).strip()
                if v.startswith("["):
                    job["needs"] += [x.strip() for x in v.strip("[]").split(",") if x.strip()]
                elif v:
                    job["needs"].append(v)
                else:
                    k = idx + 1
                    while k < len(body) and re.match(r"^      - ", body[k]):
                        job["needs"].append(strip(body[k])[8:].strip())
                        k += 1
            m = re.match(r"^    uses:\s*(\S+)", s)
            if m:
                job["uses"] = m.group(1)
            if re.match(r"^    outputs:\s*$", s):
                k = idx + 1
                while k < len(body) and (not body[k].strip() or indent(body[k]) > 4):
                    mm = re.match(r"^      ([A-Za-z0-9_-]+):", body[k])
                    if mm:
                        job["outputs"].add(mm.group(1))
                    k += 1
    return jobs, call_outputs


wf_dir = os.path.join(root, ".github", "workflows")
parsed = {}
for path in sorted(glob.glob(os.path.join(wf_dir, "*.y*ml"))):
    parsed[os.path.basename(path)] = parse(path)

# every `uses: ./...` anywhere (job level or step level)
for fname in parsed:
    text = open(os.path.join(wf_dir, fname)).read()
    for m in re.finditer(r"^\s*(?:- )?uses:\s*(\./\S+)", text, re.M):
        ref = m.group(1)
        target = os.path.join(root, ref)
        if ref.startswith("./.github/workflows/"):
            ok = os.path.isfile(target)
        else:
            ok = os.path.isfile(os.path.join(target, "action.yml")) or os.path.isfile(os.path.join(target, "action.yaml"))
        if not ok:
            err(f"{fname}: uses {ref}, which does not exist")


for fname, (jobs, _) in parsed.items():
    for name, job in jobs.items():
        for p in job["needs"]:
            if p not in jobs:
                err(f"{fname}: job {name} needs {p}, which is not a job of this file")
        anc = set(job["needs"])
        text = "\n".join(job["body"])
        for m in re.finditer(r"needs\.([A-Za-z0-9_-]+)\.(outputs\.([A-Za-z0-9_-]+)|result)", text):
            dep, _, out = m.group(1), m.group(2), m.group(3)
            if dep not in jobs:
                err(f"{fname}: job {name} reads needs.{dep}, which is not a job of this file")
                continue
            if dep not in anc:
                err(f"{fname}: job {name} reads needs.{dep} but does not depend on it")
                continue
            if out:
                dj = jobs[dep]
                if dj["uses"] and dj["uses"].startswith("./.github/workflows/"):
                    callee = parsed.get(os.path.basename(dj["uses"]))
                    avail = callee[1] if callee else set()
                else:
                    avail = dj["outputs"]
                if out not in avail:
                    err(f"{fname}: job {name} reads needs.{dep}.outputs.{out}, which {dep} does not declare")

# published modules == modules the artifact validation checks
published = set()
for path in glob.glob(os.path.join(root, "*", "build.gradle.kts")):
    if "com.vanniktech.maven.publish" in open(path).read():
        published.add(os.path.basename(os.path.dirname(path)))
validate = open(os.path.join(wf_dir, "validate-artifacts.yaml")).read()
loops = re.findall(r"for module in ([^;\n]+);", validate)
if not loops:
    err("validate-artifacts.yaml: no `for module in ...` loop found")
for lst in loops:
    mods = set(lst.split())
    if mods != published:
        err(f"validate-artifacts.yaml: module loop {sorted(mods)} differs from the published modules {sorted(published)}")
for m in re.findall(r"com/ditchoom/(mqtt-[a-z0-9-]+)/", validate):
    if m not in published:
        err(f"validate-artifacts.yaml: reads com/ditchoom/{m}, which is not a published module")
for m in sorted(published):
    if re.search(r"bench|footprint|probe", m):
        err(f"{m} publishes, but probes/benches/footprint modules must not")

if errors:
    for e in errors:
        print("FAIL", e)
    sys.exit(1)
print(f"ok   {len(parsed)} workflows, published modules: {' '.join(sorted(published))}")
PY
