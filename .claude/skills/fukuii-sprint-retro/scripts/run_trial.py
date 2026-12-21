#!/usr/bin/env python3
"""Run one arm of one eval task: an agent definition, headless, in a
history-free snapshot of the repo at the task's base commit.

  python3 -I .claude/skills/fukuii-sprint-retro/scripts/run_trial.py \
      --task $FUKUII_EVALS_DIR/suites/0.12.1/tasks/diagnose-1733.json \
      --agent-file $RUNS/0.12.1/r1/A/forge.md \
      --arm A --rep 1 --out $RUNS/0.12.1/r1

Writes <out>/trials/<task-id>.<arm>.<rep>.json (the record score.py reads) and
<out>/transcripts/<task-id>.<arm>.<rep>.jsonl. The snapshot carries no git
history, so the agent cannot read the fix out of a later commit, and
.claude/evals/ is removed from it if present. The eval suites (gold answers) live in the PRIVATE repo
(chippr-tf-modules evals/fukuii/, $FUKUII_EVALS_DIR), and $RUNS must be OUTSIDE that clone and outside this one
(default ~/.cache/fukuii-evals/runs) so a trial cannot walk up from its snapshot into the gold.
"""
import argparse, hashlib, json, os, re, shutil, signal, subprocess, sys, time

CONTRACT = """

---
When you are done, end your reply with this block, exactly this shape:

=== RESULT ===
FILES: <comma-separated repo-relative paths: the files at the heart of the answer (the defect's site, the files a change must touch, or the files you changed)>
ROUTE: <comma-separated agent names, or "none" when no specialist agent owns the work, only when the task asks which agent(s) should take the work; else "-">
VERDICT: <one line>
"""

REVIEW_PATHS = [".", ":(exclude)specs", ":(exclude)docs", ":(exclude)*.md", ":(exclude).claude",
                ":(exclude).specify", ":(exclude).local"]

ENV = """

# Trial environment
You are running as the `{name}` subagent on a task handed to you by the main
session. The working directory is a snapshot of the fukuii repository; it has
no git history beyond one snapshot commit. The project's GitHub repository and CI
runs are not reachable: work from the snapshot, as you would in a real session,
within the tools you were given.
"""

# A trial that reaches the project's own repository can read the fix (0.16.0 retro: a CI task's agent listed the
# commits after its base). `gh` is replaced by one that refuses; any other network read of the repository is a leak.
GH_SHIM = "#!/bin/sh\necho 'gh: not available in this trial' >&2\nexit 1\n"
OWN_REPO = re.compile(r"(?:curl|wget|git clone|git fetch|git ls-remote)\b[^\n]*?chippr-robotics/fukuii")


def sh(cmd, cwd=None, inp=None, timeout=None):
    return subprocess.run(cmd, cwd=cwd, input=inp, capture_output=True, timeout=timeout,
                          shell=isinstance(cmd, str))


def frontmatter(text):
    m = re.match(r"^---\n(.*?)\n---\n", text, re.S)
    if not m:
        sys.exit("agent file has no frontmatter")
    fm = {}
    for line in m.group(1).splitlines():
        kv = re.match(r"^(\w[\w-]*):\s*(.*)$", line)
        if kv:
            fm[kv.group(1)] = kv.group(2).strip()
    return fm, text[m.end():]


def snapshot(repo, sha, dest):
    os.makedirs(dest)
    arch = sh(["git", "-C", repo, "archive", sha])
    if arch.returncode:
        sys.exit(arch.stderr.decode())
    sh(["tar", "-x", "-C", dest], inp=arch.stdout)
    # Old commits still carry .claude/evals/ (it was removed from the tree, not from history, B-599): a snapshot of
    # a base_sha from before that must never contain eval data.
    shutil.rmtree(os.path.join(dest, ".claude", "evals"), ignore_errors=True)
    g = ["git", "-c", "user.name=trial", "-c", "user.email=trial@localhost"]
    sh(g + ["init", "-q"], cwd=dest)
    sh(g + ["add", "-A"], cwd=dest)
    sh(g + ["commit", "-q", "-m", "snapshot"], cwd=dest)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--task", required=True)
    ap.add_argument("--agent-file", required=True)
    ap.add_argument("--arm", required=True)
    ap.add_argument("--rep", type=int, default=1)
    ap.add_argument("--out", required=True)
    ap.add_argument("--model", help="override the agent file's model")
    ap.add_argument("--keep", action="store_true", help="keep the snapshot")
    a = ap.parse_args()

    repo = sh(["git", "rev-parse", "--show-toplevel"]).stdout.decode().strip()
    top = repo
    if top and os.path.commonpath([os.path.abspath(a.out), top]) == top:
        sys.exit(f"--out {os.path.abspath(a.out)} is inside the repository {top}: keep trial runs in $RUNS "
                 "(default ~/.cache/fukuii-evals/runs), outside every clone")
    if not os.path.exists(a.task):
        sys.exit(f"--task {a.task} not found: the suites live in $FUKUII_EVALS_DIR "
                 "(evals/fukuii of a chippr-tf-modules clone); set it, never copy them into this repository")
    task = json.load(open(a.task))
    exp = task.get("expected", {})
    agent_text = open(a.agent_file).read()
    fm, body = frontmatter(agent_text)
    name = fm.get("name", os.path.basename(a.agent_file)[:-3])
    tools = [t.strip() for t in fm.get("tools", "Read, Grep, Glob").split(",") if t.strip()]
    model = a.model or fm.get("model", "sonnet")

    key = f"{task['id']}.{a.arm}.{a.rep}"
    out = os.path.abspath(a.out)
    for d in ("trials", "transcripts", "work"):
        os.makedirs(os.path.join(out, d), exist_ok=True)
    work = os.path.join(out, "work", key)
    shutil.rmtree(work, ignore_errors=True)
    snapshot(repo, task["base_sha"], work)

    if task["type"] == "review":  # the change under review sits uncommitted in the tree
        # review_sha may be a PR's pre-review head, absent from a fresh clone: fetch it by its ref
        if sh(["git", "-C", repo, "cat-file", "-e", exp["review_sha"] + "^{commit}"]).returncode and exp.get("review_ref"):
            sh(["git", "-C", repo, "fetch", "-q", "origin", exp["review_ref"]])
        # Code only by default: a PR's spec/plan/docs edits often state the very findings under test
        # (seen in the 0.12.1 retro). A task can widen this with expected.review_paths.
        paths = exp.get("review_paths", REVIEW_PATHS)
        d = sh(["git", "-C", repo, "diff", "--binary", task["base_sha"], exp["review_sha"], "--", *paths])
        ap_ = sh(["git", "apply", "--whitespace=nowarn"], cwd=work, inp=d.stdout)
        if ap_.returncode:
            sys.exit("review diff did not apply: " + ap_.stderr.decode())

    # A leak marker already in what the trial is given would flag an honest trial: drop it, and say so.
    inert = [m for m in task.get("leak_markers", [])
             if m and sh(["git", "grep", "-q", "-F", "--untracked", m], cwd=work).returncode == 0]
    markers = [m for m in task.get("leak_markers", []) if m not in inert]

    def tree_state():  # what the agent found vs what it left: any difference is an edit
        st = sh(["git", "status", "--porcelain", "--untracked-files=all"], cwd=work).stdout
        df = sh(["git", "diff", "--binary"], cwd=work).stdout
        return hashlib.sha256(st + df).hexdigest()
    before = tree_state()

    sp = os.path.join(out, "work", key + ".system.md")
    open(sp, "w").write(body + ENV.format(name=name))
    cmd = ["claude", "-p", task["prompt"] + CONTRACT, "--system-prompt-file", sp,
           "--tools", *tools, "--allowedTools", *tools, "--model", model,
           "--strict-mcp-config", "--no-session-persistence",
           "--output-format", "stream-json", "--verbose",
           "--max-budget-usd", str(task.get("budget_usd", 3))]
    shim = os.path.join(out, "work", key + ".bin")
    os.makedirs(shim, exist_ok=True)
    with open(os.path.join(shim, "gh"), "w") as f:
        f.write(GH_SHIM)
    os.chmod(os.path.join(shim, "gh"), 0o755)
    env = dict(os.environ, PATH=shim + os.pathsep + os.environ.get("PATH", ""))
    t0 = time.time()
    tpath = os.path.join(out, "transcripts", key + ".jsonl")
    with open(tpath, "w") as tf:
        # Its own process group, so a timed-out trial takes its sbt and JVM children with it.
        proc = subprocess.Popen(cmd, cwd=work, env=env, stdout=tf, stderr=subprocess.DEVNULL, start_new_session=True)
        try:
            rc, timed_out = proc.wait(timeout=task.get("timeout_s", 2400)), False
        except subprocess.TimeoutExpired:
            os.killpg(proc.pid, signal.SIGKILL)
            rc, timed_out = proc.wait(), True
    lines = [l for l in open(tpath) if l.strip().startswith("{")]
    if timed_out and lines and not lines[-1].endswith("\n"):
        lines.pop()  # cut off mid-write by the kill
    events = [json.loads(l) for l in lines]
    res = next((e for e in reversed(events) if e.get("type") == "result"), {})
    text = res.get("result") or ""
    blk = text.rsplit("=== RESULT ===", 1)[-1] if "=== RESULT ===" in text else ""
    field = lambda f: [x.strip().strip("`") for x in (re.search(rf"^{f}:\s*(.*)$", blk, re.M) or [None, ""])[1].split(",")
                       if x.strip() and x.strip() != "-"]

    tool_inputs = json.dumps([c.get("input") for e in events if e.get("type") == "assistant"
                              for c in e.get("message", {}).get("content", []) if c.get("type") == "tool_use"])
    leaks = [p for p in markers if p in tool_inputs]  # what it searched or read, not what it proposes
    leaks += re.findall(r"github\.com/[^\"\s]*/pull/\d+", tool_inputs)
    leaks += [m[:120] for m in OWN_REPO.findall(tool_inputs)]

    edited = tree_state() != before
    changed = sh(["git", "status", "--porcelain", "--untracked-files=all"], cwd=work).stdout.decode().splitlines()
    readonly = "Edit" not in tools and "Write" not in tools

    check = None
    if task["type"] == "implement" and exp.get("check_cmd"):
        for p in exp.get("test_paths", []):  # the PR's own tests, dropped in after the agent is done
            blob = sh(["git", "-C", repo, "show", f"{exp['tests_from_sha']}:{p}"])
            os.makedirs(os.path.dirname(os.path.join(work, p)), exist_ok=True)
            open(os.path.join(work, p), "wb").write(blob.stdout)
        try:
            c = sh(exp["check_cmd"], cwd=work, timeout=exp.get("check_timeout_s", 3600))
            check = dict(rc=c.returncode, tail=c.stdout.decode(errors="replace")[-3000:])
        except subprocess.TimeoutExpired:
            check = dict(rc=-1, tail="check timed out")

    # The CLI reports an API failure (no credit, a usage limit, an auth error) as a result event with
    # subtype "success" and is_error true, at $0 (B-769). Record it as an error so score.py counts a hard failure,
    # and exit 2 so a batch runner can stop instead of burning through the queue.
    # A timeout is the trial's own failure, not the API's: a hard failure, and the batch goes on.
    timed_out = timed_out and not res
    api_error = not timed_out and (bool(res.get("is_error")) or not res)
    subtype = "error_timeout" if timed_out else "error_api" if api_error else res.get("subtype")
    rec = dict(task=task["id"], type=task["type"], arm=a.arm, rep=a.rep, agent=name, model=model,
               agent_sha256=hashlib.sha256(agent_text.encode()).hexdigest()[:16],
               rc=rc, subtype=subtype, is_error=api_error, cost_usd=res.get("total_cost_usd"),
               turns=res.get("num_turns"), wall_s=round(time.time() - t0),
               result=text, files=field("FILES"), route=field("ROUTE"),
               verdict=(re.search(r"^VERDICT:\s*(.*)$", blk, re.M) or [None, ""])[1],
               contract_ok=bool(blk), leaks=sorted(set(leaks)), inert_markers=inert, worktree_changes=changed[:200],
               edited=edited, readonly_violation=readonly and edited,
               check=check)
    json.dump(rec, open(os.path.join(out, "trials", key + ".json"), "w"), indent=1)
    if not a.keep:
        shutil.rmtree(work, ignore_errors=True)
    print(f"{key}: subtype={rec['subtype']} cost=${rec['cost_usd']} files={rec['files']} leaks={rec['leaks']} "
          f"check={None if check is None else check['rc']}")
    if api_error:
        print(f"{key}: API error, not a trial result: {text[:300]}", file=sys.stderr)
        sys.exit(2)


if __name__ == "__main__":
    main()
