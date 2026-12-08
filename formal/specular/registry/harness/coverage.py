"""Count real trace coverage of spec/Registry.tla's actions from the validation results validate_traces.py wrote.

Usage: python3 harness/coverage.py <results dir>

The rules are harness-generation's (references/trace-coverage.md). An action is covered when a complete trace that
spec/Trace.cfg accepts takes it, from an event of the code: a probe point, or what a test read at a call's return (a
refusal's typed error, the registry's map, the client a lookup returned; RegistryRecording.environment). A label the
labeler infers covers nothing: one that carries `inferred` (an Evict placed with no record of the eviction). An action
that writes no variable (UNCHANGED vars) is covered by its event alone: `event only`. Excluded actions have no code
counterpart and are outside the denominator. Rejected runs and runs with an invariant violation cover nothing; they are
counted apart, since a violation is a finding, not coverage.

Only fresh runs count: those recorded at the checked-out commit (out/traces/raw/registry/, labels
out/traces/<run>.labels.ndjson). The supplied fixtures (out/traces/supplied-*.labels.ndjson, from
formal/registry/traces/accept/) were recorded at an earlier commit; they are listed in a column of their own and
not counted.

Prints the first line of harness/trace-coverage.md, then a tab-separated table, one row per action:
action, status, fresh accepted runs taking it, supplied accepted runs taking it, fresh runs not accepted taking it,
an accepted fresh run that takes it (scenario runs first), and the reason for an action that is not covered.
"""
import glob
import json
import os
import sys

# Registry.tla's actions, in the order of its Next (SdkShutOld, ApiReuse and StaleClose since Round 1).
ACTIONS = ["Lookup", "Check", "Create", "CreateRefused", "Complete", "BuildFail", "BuildTimeout", "Evict",
           "ReleaseReplaced", "SwapStart", "SwapRefused", "SwapDone", "SwapOldShut", "SwapFailMark", "SwapFail",
           "SwapTimeout", "InitSettle", "SdkShutOld", "UserBind", "FailMark", "FailDecide", "CloseInstance",
           "OwnerClose", "RegistryClose", "ApiReuse", "StaleClose"]

OUT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

EXCLUDED = {
    "UserBind": "the user's own api.setProvider: behaviour of the environment, no library code runs (a test records "
                "it with RegistryRecording.environment)",
}

# Actions that write no variable: their real event alone covers them.
EVENT_ONLY = {"Lookup", "SwapRefused"}

# Why an action no accepted fresh run takes is not covered (none since Round 1; kept for a rerun that loses one).
NOT_LABELLED = {}


def load(results):
    runs = []
    for path in sorted(glob.glob(os.path.join(results, "*.json"))):
        with open(path) as f:
            r = json.load(f)
        if "verdict" in r:
            runs.append(r)
    return runs


def observed(run):
    """The actions a run's labels take from an event of the code: all but the labels the labeler inferred."""
    with open(os.path.join(OUT, run["labels_file"])) as f:
        return {a["action"] for a in map(json.loads, filter(str.strip, f)) if not a.get("inferred")}


def table(runs):
    fresh = [r for r in runs if not r["run"].startswith("supplied-")]
    supplied = [r for r in runs if r["run"].startswith("supplied-")]
    for r in runs:
        r["observed"] = observed(r)
    rows = []
    for a in ACTIONS:
        fa = [r for r in fresh if r["verdict"] == "ACCEPTED" and a in r["observed"]]
        inferred = [r for r in fresh if r["verdict"] == "ACCEPTED" and a in r["actions"] and a not in r["observed"]]
        sa = [r for r in supplied if r["verdict"] == "ACCEPTED" and a in r["actions"]]
        fn = [r for r in fresh if r["verdict"] != "ACCEPTED" and a in r["actions"]]
        example = sorted(fa, key=lambda r: (not r["run"].startswith("scenario-"), r["run"]))
        reason = ""
        if a in EXCLUDED:
            status, reason = "excluded", EXCLUDED[a]
        elif fa:
            status = "event only" if a in EVENT_ONLY else "covered"
        else:
            status = "not covered"
            reason = NOT_LABELLED.get(a, "no fresh accepted run takes it from an event of the code" +
                                      (f" ({len(inferred)} take it inferred)" if inferred else ""))
        rows.append((a, status, len(fa), len(sa), len(fn), example[0]["labels_file"] if example else "", reason))
    return fresh, supplied, rows


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    runs = load(sys.argv[1])
    fresh, supplied, rows = table(runs)
    denominator = sum(1 for r in rows if r[1] != "excluded")
    covered = sum(1 for r in rows if r[1] == "covered")
    event_only = sum(1 for r in rows if r[1] == "event only")
    pct = 100.0 * (covered + event_only) / denominator
    line = f"Real coverage: {covered + event_only}/{denominator} ({pct:.1f}%)"
    if event_only:
        line += f"; {covered}/{denominator} without event-only actions"
    if pct < 90.0:
        line += " - below the 90% target"
    print(line)
    verdicts = {}
    for r in fresh:
        verdicts[r["verdict"]] = verdicts.get(r["verdict"], 0) + 1
    sv = {}
    for r in supplied:
        sv[r["verdict"]] = sv.get(r["verdict"], 0) + 1
    print("fresh runs: " + ", ".join(f"{k} {v}" for k, v in sorted(verdicts.items())) + f" (of {len(fresh)}); "
          "supplied fixtures: " + ", ".join(f"{k} {v}" for k, v in sorted(sv.items())) + f" (of {len(supplied)})")
    print("action\tstatus\tfresh accepted (observed)\tsupplied accepted\tfresh not accepted\texample\treason")
    for row in rows:
        print("\t".join(str(x) for x in row))


if __name__ == "__main__":
    main()
