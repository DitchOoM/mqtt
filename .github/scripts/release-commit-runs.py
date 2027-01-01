#!/usr/bin/env python3
"""Every workflow run on the commit that is about to be published: green, or named with a reason.

    release-commit-runs.py --repo OWNER/NAME --sha SHA [--self RUN_ID] [--accept 'RUN_ID: reason'] [--runs FILE]

A release publishes what one dry run built and tested, and that run says nothing of the others on the same commit: the
Android emulator's was red on a commit whose publish run was already going, and nobody had looked. This lists all of them and
refuses (exit 1) when one is not green, is still running, or a workflow of EXPECTED never ran there.

--accept takes one entry a line (or several, separated by `;`): the run's id, or for a workflow that never ran its file name,
then a colon and why the release goes out all the same. The reason is printed with the run, in the log and the job summary.
--self is the asking run, which is still running. --runs reads the API's answer from a file (the tests).

By hand, before a publish run is started:
    python3 .github/scripts/release-commit-runs.py --repo DitchOoM/mqtt --sha "$(git rev-parse HEAD)"
"""
import argparse
import json
import os
import re
import subprocess
import sys

# Workflows that run on every release commit by themselves, beside the publish workflow's own dry run.
EXPECTED = ()
GREEN = "success"


def fetch(repo, sha):
    """Every run on [sha], over all pages; a lookup that fails is an answer nobody has, so it ends the check."""
    out = subprocess.run(
        ["gh", "api", "--paginate", f"repos/{repo}/actions/runs?head_sha={sha}&per_page=100", "--jq", ".workflow_runs[]"],
        capture_output=True, text=True,
    )
    if out.returncode != 0:
        sys.exit(f"::error title=RUNS_UNKNOWN::the runs on {sha} could not be read: {out.stderr.strip()[:300]}")
    return [json.loads(line) for line in out.stdout.splitlines() if line.strip()]


def accepted(text):
    """`{name: reason}`; an entry without a reason is refused, because the reason is the point."""
    entries = {}
    for entry in re.split(r"[;\n]", text):
        if not entry.strip():
            continue
        name, colon, reason = entry.partition(":")
        if not colon or not name.strip() or not reason.strip():
            sys.exit(f"::error title=ACCEPT_WITHOUT_REASON::'{entry.strip()}' must be '<run id>: <reason>'")
        entries[name.strip()] = reason.strip()
    return entries


def judge(runs, own, accept):
    """`(lines, refusals)`: one line for each run, and the names of what keeps the release from going out."""
    lines, refusals, used = [], [], set()

    def refuse(name, what):
        if name in accept:
            used.add(name)
            lines.append(f"ACCEPTED  {what}: {accept[name]}")
        else:
            refusals.append(name)
            lines.append(f"REFUSED   {what}")

    others = sorted((r for r in runs if str(r["id"]) != own), key=lambda r: (r["created_at"], r["id"]))
    for run in others:
        name = str(run["id"])
        state = run["conclusion"] if run["status"] == "completed" else run["status"]
        what = f"{name} {run['name']} ({run['event']}, attempt {run['run_attempt']}): {state}"
        if state == GREEN:
            lines.append(f"green     {what}")
        else:
            refuse(name, what)
    ran = {os.path.basename(r["path"].partition("@")[0]) for r in others}
    for workflow in EXPECTED:
        if workflow not in ran:
            refuse(workflow, f"{workflow}: never ran on this commit")
    for name in accept:
        if name in used:
            continue
        if any(str(r["id"]) == name for r in others) or name in ran:
            lines.append(f"note      {name} was named, and is green")
        else:
            refusals.append(name)
            lines.append(f"REFUSED   {name} was named, and is no run on this commit")
    return lines, refusals


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""))
    parser.add_argument("--sha", required=True)
    parser.add_argument("--self", dest="own", default="")
    parser.add_argument("--accept", default="")
    parser.add_argument("--runs")
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9a-f]{40}", args.sha):
        sys.exit(f"::error title=NOT_A_COMMIT::'{args.sha}' is not a full commit id; the API answers a short one with no runs")
    accept = accepted(args.accept)
    if args.runs:
        with open(args.runs) as f:
            runs = json.load(f)["workflow_runs"]
    else:
        runs = fetch(args.repo, args.sha)
    lines, refusals = judge(runs, args.own, accept)
    print("\n".join(lines))
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a") as f:
            f.write(f"### Every run on `{args.sha[:10]}`\n\n```\n" + "\n".join(lines) + "\n```\n")
    if refusals:
        print(f"::error title=COMMIT_NOT_GREEN::not green on {args.sha[:10]}: {', '.join(refusals)}. "
              "Read each; to publish all the same, name it with a reason (the input accept_runs, '<run id>: <reason>').")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
