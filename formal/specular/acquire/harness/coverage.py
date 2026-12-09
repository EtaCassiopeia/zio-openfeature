"""Count real trace coverage of base.tla's actions (harness-generation references/trace-coverage.md).

Usage: python3 harness/coverage.py <tla2tools.jar> <CommunityModules-deps.jar> [<traces dir>]

Checks every run in <traces dir> (default out/traces/) against spec/Trace.tla, as spec/trace_selftest.py does (the same
converter, driver and per-run constants), and counts an action as covered when an accepted run takes it. Only runs
accepted in full count: a rejected, undecided or skipped run covers nothing. The denominator is every labelled action
of base.tla; ExtDone, the model's stutter once the release is over, has no code counterpart and is left out. The
supplied fixtures under formal/acquire/traces are normalized copies (synthetic ids and sequence numbers), so they
are regression fixtures, run by `trace_selftest.py --selftest`, and never counted here.

Writes out/coverage.json (per action: the runs that cover it; per Scenario and ledger row: the runs that reach its
trigger path) and prints the first line of harness/trace-coverage.md.
"""
import json
import os
import re
import sys

sys.dont_write_bytecode = True
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.normpath(os.path.join(HERE, ".."))
SPEC = os.path.join(OUT, "spec")
FORMAL = os.path.normpath(os.path.join(OUT, "..", ".."))  # the repository's formal/
sys.path.insert(0, FORMAL)
sys.path.insert(0, os.path.join(FORMAL, "acquire"))
sys.path.insert(0, SPEC)

import tracecheck  # noqa: E402
import trace_selftest  # noqa: E402  (its cfg_for: the per-run constants)
from trace_labels_ext import labels, read  # noqa: E402

# Every labelled action of base.tla (Trace.tla's TraceStep), in the order of instrumentation-spec.md §3.
ACTIONS = [
    "AttemptOk", "VerifyFails", "Timeout", "AcquireFails", "LateArrive", "LateFail", "Compose", "InitOk", "InitFails",
    "SwitchOk", "SwitchRefused", "FixRelease1", "FixRelease2", "FixRelease3",
    "VerifyRejects", "RejectReleased", "TimeoutDuringRelease", "InterruptDuringRelease", "RejectReleasedLate",
    "ComposeThrows", "ReleaseBegins", "ApiShutdownElapsed", "UserSwapAway", "SdkShutDownRuns", "UserShutdown",
    "OwnerTearsDown",
]
EXCLUDED = {"ExtDone": "model bookkeeping: the stutter once the release is over; no code counterpart"}
# Actions every field of whose writes is unobservable (trace-coverage.md): none here. Every action writes something the
# code has, read either from a step's field, from End, or from the point the code emits it at (instrumentation-spec.md
# §2-§3; harness/trace-coverage.md lists the fields).
EVENT_ONLY = set()

RUN_NAME = re.compile(r"^(?P<scenario>.+)-[0-9a-f]{8}$")


def scenario_of(path):
    name = os.path.basename(path)[:-len(".ndjson")]
    m = RUN_NAME.match(name)
    return m.group("scenario") if m else name


def seq(actions):
    return [a["action"] for a in actions]


def before(actions, first, then):
    s = seq(actions)
    return first in s and then in s and s.index(first) < s.index(then)


def end(actions):
    return actions[-1]


# The trigger path of each Scenario of modeling-brief.md and each MC row of defect-ledger.json, as a property of an
# accepted run's labels. D-4 and D-5 are code-review rows; D-4's refusal path is listed too.
PATHS = {
    "S1 / D-1 (a): an owning release of a live stack runs the fresh fallback's finalizers first, and the API shutdown "
    "then shuts the fresh fallback down":
        lambda a: end(a)["owning"] and before(a, "SwitchOk", "ReleaseBegins") and end(a).get("fbShutAfterClose") == 1,
    "S1 / D-1 (b): a release that begins while the fiber composes or initializes; the acquisition finalizer or the "
    "discard shuts the fresh fallback down after its Scope closed":
        lambda a: before(a, "Compose", "ReleaseBegins") and "SwitchOk" not in seq(a)
        and end(a).get("fbShutAfterClose") == 1,
    "S1 / D-1 (c): the uninterruptible switch lands after the release began":
        lambda a: before(a, "ReleaseBegins", "SwitchOk"),
    "S2 / D-2: verify rejects, and the attempt's timeout or the layer's release lands during the rejected candidate's "
    "release":
        lambda a: ("TimeoutDuringRelease" in seq(a) or "InterruptDuringRelease" in seq(a))
        and "RejectReleasedLate" in seq(a),
    "S3 / D-3: a shared-API instance swapped off its live stack is released while the SDK still shuts the stack down":
        lambda a: not end(a)["owning"] and before(a, "SwitchOk", "UserSwapAway")
        and any(x["action"] == "SdkShutDownRuns" and x.get("stack") == 1 for x in a)
        and before(a, "FixRelease3", "SdkShutDownRuns"),
    "S3 / D-6: an owning release whose API shutdown returns after the SDK's 3 s wait, the stack's shutdown still "
    "running":
        lambda a: "ApiShutdownElapsed" in seq(a) and before(a, "FixRelease3", "SdkShutDownRuns"),
    "S4: shutdown() or the owner's teardown before the switch, which is refused (D-4's refusal path)":
        lambda a: ("UserShutdown" in seq(a) or "OwnerTearsDown" in seq(a))
        and (before(a, "UserShutdown", "SwitchRefused") or before(a, "OwnerTearsDown", "SwitchRefused")),
    "S4: shutdown() or the owner's teardown of a live instance":
        lambda a: before(a, "SwitchOk", "UserShutdown") or before(a, "SwitchOk", "OwnerTearsDown"),
    "S4: the owner's teardown after this layer's release (the documented late owner shutdown)":
        lambda a: before(a, "FixRelease3", "OwnerTearsDown"),
}


def main():
    tla_jar, cm_jar = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    traces = sys.argv[3] if len(sys.argv) > 3 else os.path.join(OUT, "out", "traces")

    def label(path):
        return labels(read(path))

    def checked(actions):
        return tracecheck.tlc(tla_jar, cm_jar, trace_selftest.modules, ("Acquire.tla", "base.tla", "Trace.tla"), "Trace",
                              trace_selftest.cfg_for(actions), actions)

    results = tracecheck.run(tracecheck.collect([traces]), label, checked)
    verdicts = {}
    for path, _, verdict, why, _ in results:
        verdicts.setdefault(verdict or "skipped", []).append(os.path.basename(path))
    accepted = [(path, actions) for path, actions, verdict, _, _ in results if verdict == tracecheck.ACCEPTED]

    per_action = {}
    for name in ACTIONS:
        runs = sorted({os.path.basename(p) for p, acts in accepted if name in seq(acts)})
        status = ("event only" if name in EVENT_ONLY else "covered") if runs else "not covered"
        per_action[name] = {"status": status, "runs": len(runs),
                            "scenarios": sorted({scenario_of(r) for r in runs})}
    covered = sum(1 for v in per_action.values() if v["status"] in ("covered", "event only"))
    event_only = sum(1 for v in per_action.values() if v["status"] == "event only")
    denominator = len(ACTIONS)
    pct = 100.0 * covered / denominator
    headline = f"Real coverage: {covered}/{denominator} ({pct:.1f}%)"
    if event_only:
        headline += f"; {covered - event_only}/{denominator} without event-only actions"
    if pct < 90.0:
        headline += " - below the 90% target"

    paths = {}
    for what, reaches in PATHS.items():
        runs = sorted(os.path.basename(p) for p, acts in accepted if reaches(acts))
        paths[what] = {"runs": len(runs), "scenarios": sorted({scenario_of(r) for r in runs}), "first": runs[:1]}

    skipped = {}
    for path, _, verdict, why, _ in results:
        if verdict is None:
            skipped.setdefault(why, []).append(os.path.basename(path))

    report = {
        "headline": headline,
        "traces": len(results),
        "verdicts": {k: len(v) for k, v in verdicts.items()},
        "not_accepted": {k: v for k, v in verdicts.items() if k not in (tracecheck.ACCEPTED, "skipped")},
        "skipped": skipped,
        "denominator": ACTIONS,
        "excluded": EXCLUDED,
        "actions": per_action,
        "paths": paths,
    }
    with open(os.path.join(OUT, "out", "coverage.json"), "w") as f:
        json.dump(report, f, indent=2, sort_keys=True)

    print(headline)
    print(f"{len(results)} traces: " + ", ".join(f"{len(v)} {k}" for k, v in sorted(verdicts.items())))
    for reason, runs in sorted(skipped.items()):
        print(f"  skipped ({reason}): {len(runs)}")
    for name in ACTIONS:
        v = per_action[name]
        print(f"  {name:24} {v['status']:12} {v['runs']:4} runs  {', '.join(v['scenarios'][:4])}"
              + (" ..." if len(v["scenarios"]) > 4 else ""))
    for what, v in paths.items():
        print(f"  [{v['runs']:3} runs] {what.split(':')[0]}: {', '.join(v['scenarios'][:3]) or 'NONE'}")
    bad = sum(len(v) for k, v in verdicts.items() if k in (tracecheck.REJECTED, tracecheck.TOOL))
    sys.exit(1 if bad or not accepted else 0)


if __name__ == "__main__":
    main()
