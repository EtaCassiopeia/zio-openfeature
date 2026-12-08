"""Write trace-coverage.md from validate_traces.py's results.

An action is credited from a trace only when spec/Trace.cfg accepted the whole trace and the step is one the run forces
and observes (validate_traces.py, `observed`): a step taken at its label (a library step, a sibling's step in a projected
two-instance run, an evaluation step, a hung shutdown's late return), whose recorded fields ValidatePostState compares;
an SDK step only where the run pins it (InitOutcome records for SdkInitOk/SdkInitFail, ShutDownOld records for
SdkShutDownOld, the SwapRollbackUnbound label for SdkBindFail). SwapStart and OrphanResolved are credited by branch,
read from the accepting behaviour's pre-state.

Usage: coverage.py <results dir> <traces dir> <raw dir> <output .md>
"""
import collections
import json
import os
import sys

# The denominator: every base.tla action (ExtNext, Lifecycle.tla EvalNext) with a code counterpart, in model order.
DENOMINATOR = [
    "SwapStart", "SwapStartAdmitElapsed", "SwapStartReleased", "SdkBind", "SdkBindFail", "SwapRollbackUnbound",
    "SdkInitOk", "SdkInitFail", "SdkShutDownOld", "SdkShutDownOldAbsorbed", "SwapDone", "SwapTimeout",
    "SwapFailNoRollback", "SwapRollback", "SwapRollbackRefused", "SwapRollbackTimeout", "SwapReconcile", "Deliver",
    "OrphanResolved", "OrphanResolvedWaitElapsed", "ShutdownStart", "ShutdownDone", "ScopeClose",
    "ShutdownReturnsLate", "SdkShutDownSibling", "SiblingMovesOff", "SiblingOwnerTearDown",
    "EvalRead", "EvalCheck", "EvalCall", "EvalReturn",
]

EXCLUDED = {
    "Emit": "A provider reporting a state (Lifecycle.tla Emit): behaviour of the user's provider, outside the library. "
            "The library's reaction is Deliver, which is counted",
    "EmitStaleWhileStarting": "A provider reporting STALE from inside its own initialize(): behaviour of the user's "
                              "provider, outside the library",
    "Die": "A provider that stops working silently: behaviour of the user's provider; also disabled in every trace "
           "configuration (Trace.cfg AllowDeath = FALSE)",
    "CallerInterrupt": "Never enabled (Lifecycle.tla: Interruptible is empty): runSwap runs uninterruptibly "
                       "(FeatureFlagsLive.scala:772), so no code path lets a caller's interrupt take effect mid-swap",
}

# How each action is driven and what the run records for it (the first half of "Driven and observed by").
DRIVEN = {
    "SwapStart": "setProvider on an idle instance; the SwapStart point, `installed'` and `status' = NotReady` compared",
    "SwapStartAdmitElapsed": "S1: the SDK's READY write after the incoming provider's initialize() stalled (its "
                             "getMetadata() parks in FeatureProviderStateManager.setState), so shutDownOld(q0) stays "
                             "queued; the swap back waits the library's own 3 s bound and proceeds. Read: AwaitSdkShutDown, "
                             "then SwapStart with no SDK-thread ProviderShutDown of q0 (`admit: elapsed`); pre-state "
                             "`oldPending[q0] /\\ shuts[q0] = 0`",
    "SwapStartReleased": "S3/D-2: the watcher shut q0 down itself; the swap back is admitted with no wait. Read: "
                         "SwapStart with no AwaitSdkShutDown; pre-state `oldPending[q0] /\\ shuts[q0] >= 1`",
    "SdkBind": "every swap; the SdkBind point after api.setProvider; `bound'` and `sdk'[new] = NOT_READY` compared",
    "SdkBindFail": "LifecycleFaultSpec's refused bind: another API holds the wrapper, the real SDK refuses the "
                   "registration (spec 1.8.4). Enabled only at the SwapRollbackUnbound label (no SdkBind recorded)",
    "SwapRollbackUnbound": "the same run; SwapRollback with no SdkBind; `installed' = swap.prev` compared",
    "SdkInitOk": "every initialize() that returns; InitOutcome(p, true) recorded by the wrapper on the SDK's thread "
                 "(runs pin outcomes: Begin `pins=inits`)",
    "SdkInitFail": "initialize() throwing at its real call site (FaultyProvider Fault.Throw); InitOutcome(p, false)",
    "SdkShutDownOld": "the SDK's executor shutting a replaced provider down (shutDownOld); ProviderShutDown on "
                      "`openfeature-provider-thread-*` (ShutDownOld record)",
    "SwapDone": "successful swaps; ApplySignal(SwapSucceeded(state)); `swap'.settled` and `status'` compared",
    "SwapTimeout": "a registration wait timed out: ScriptedInitDeadline fired (S3/D-2) or the real initTimeout "
                   "(OrphanedProviderSpec); `status' = Error`, `pending' = swap.new` compared",
    "SwapFailNoRollback": "a failed swap onto a provider still initializing (LifecycleFaultSpec); `status' = Error`",
    "SwapRollback": "initialize() throwing, then the rollback re-registers the previous provider; SwapRollback and "
                    "RollbackSucceeded(state); `installed'`, `bound'` and the SDK state compared",
    "SwapRollbackTimeout": "S3 (owner and non-owner): the incoming initialize() throws, the restored provider's "
                           "initialize() hangs, and ScriptedInitDeadline times the rollback's own wait out. Read: "
                           "SwapRollback, RollbackBind, then OrphanRecorded (owner) or no settle before SwapReconcile "
                           "(non-owner); `installed'`, `bound'`, `pending'`, `status'`, `inits'` compared",
    "SwapReconcile": "every swap; SwapReconcile with the status the swap wrote; `lock' = free`, `~gate'` compared",
    "Deliver": "provider and SDK events reaching the bridge; DeliverEvent and the StatusWritten it causes",
    "OrphanResolved": "timed-out swaps settled by the watcher; the OrphanResolved claim and OrphanDropped; the label's "
                      "provider and watch pick the entry, and `orphans'` must lose exactly one",
    "OrphanResolvedWaitElapsed": "S3/D-2: the incoming provider's SDK thread held at InitReturned past the watcher's "
                                 "3 s wait; a library-thread ProviderShutDown of q0 between the claim and the drop "
                                 "(`selfShut`); pre-state `oldPending[q0] /\\ Released(o)`",
    "ShutdownStart": "an explicit shutdown; ShutdownStart; `status' = ShuttingDown`, `lock' = shutdown` compared",
    "ShutdownDone": "ShutdownDone with the teardown's counts (`shuts`, `threw`, `returned`); TornDownPost compared",
    "ScopeClose": "every run's scope close; ScopeClose with the teardown's counts; TornDownPost compared",
    "ShutdownReturnsLate": "S2: the previous provider's shutdown() hangs on the SDK's executor; the swap back is refused "
                           "with StillShuttingDown (the test records the refusal, `SwapRefused`, which Trace.tla checks as "
                           "`AdmitGuards(p) /\\ running[p]`), then the hang is released: ShutdownReturned of that call, "
                           "labelled ShutdownReturnsLate; `~running'[p]` compared",
    "SdkShutDownSibling": "S4/D-3, projected onto the owner A: the SDK's executor runs the shutdown B's swap queued, and "
                          "the ProviderShutDown of x reaches the provider A now serves; `~sibPending'[x]` and "
                          "`shuts'[x] = shuts[x] + 1` compared",
    "SiblingMovesOff": "S4/D-3, projected onto A: B's swap off x succeeds (B's SwapDone point) while B's SDK thread is "
                       "parked before shutDownOld(x); x not registered by A yet; `sibPending'[x]` compared",
    "SiblingOwnerTearDown": "S4 owner's teardown, projected onto the non-owner B: the owner A's scope close retires B "
                            "(RetireSiblings, B's ShutdownStart..ShutdownDone) and shuts the API down (b1's shutdown); "
                            "one label with the status B wrote last and the counts over B's providers; WroteStatus, "
                            "`shutDown'` and TornDownPost compared. B's later setProvider is refused (Closed), checked "
                            "as `shutDown \\/ closed`",
    "EvalRead": "E: the test's EvaluationProbe at StatusGate, after `gated` read the generation; "
                "`evals'[k].gen0` against the instance's record (lifecycleSnapshot.generation) and the phase compared",
    "EvalCheck": "E: past the status check (CallForked) or refused by it (the call fails with no CallForked: during a "
                 "swap, NotReady and the gate up); the phase compared",
    "EvalCall": "E: at CallForked, the provider the SDK's slot binds (sdkBound); `evals'[k].by` compared",
    "EvalReturn": "E: answered (instRet and swapRet against the record at GateRechecked) or refused by the re-check "
                  "after a whole swap ran while the evaluation was held at StatusGate (the generation moved); the "
                  "phase compared",
}

NOT_COVERED = {
    "SdkShutDownOldAbsorbed": "The code runs (the SDK's queued shutdown reaching a wrapper whose cycle is already shut "
                              "down: ManagedProvider.shutdown's `if (shutDown) None`, ManagedProvider.scala:227-240), but "
                              "the wrapper records only a cycle's first call, so an absorbed call leaves no record, and "
                              "nothing else the run can read tells the absorbed call from no call. Observing it needs a "
                              "probe point in main code, which the guidance forbids",
    "SwapRollbackRefused": "Needs the rollback's re-registration of the previous provider refused after the swap bound "
                           "(FFL.scala:386-397). Every refusal the library and SDK 1.23.0 can make there is closed off "
                           "before the rollback: StillInitializing, for one instance, by the failed-swap branch's "
                           "`oldProvider.initializing` check, which takes SwapFailNoRollback instead (FFL.scala:844-855); "
                           "ShutdownQueued by the same guard at the swap's start: S5 (`scenario-swap-off-queued`) builds "
                           "the state it needs, a sibling's timed-out swap still holding the previous provider's "
                           "shutdown, and the library refuses the swap itself: runSwap's check of the provider it swaps off "
                           "(ApiInstances.shutdownQueued, FFL.scala:782-783; no SwapStart). A sibling cannot create that state during the swap: its swap off the same "
                           "provider from another slot is refused by the swap-off claim (ApiInstances.claimSwapOff), and "
                           "from the same slot its binding wins the slot, so restoreSdkRegistration finds the slot moved "
                           "and does not re-register (FFL.scala:335-340). The SDK's refusal (ClaimedElsewhere) needs the "
                           "wrapper registered with another API, which it is not while this API holds it",
}

UNOBSERVABLE = [
    ("prevOf", "Model bookkeeping: which provider a registration replaced, kept for the model's guards"),
    ("twoInits", "Ghost flag for an invariant (a provider initialized twice)"),
    ("dead", "Set only by Die, which is excluded and disabled in traces"),
    ("swaps", "Bound on the number of swaps (MaxSwaps), model-only"),
    ("apiTornBy", "Audit of which instance tore the API down, read only by OnlyOwnerTearsDown / RetiredBeforeTearDown"),
    ("i, seen, owed, called, took", "Trace-module bookkeeping (cursor, providers named so far, pinned outcomes and "
                                    "shutdowns, last action)"),
]

NOT_COMPARED = [
    ("running", "ManagedProvider.shutDownRunning. Compared where the run reads it: a StillShuttingDown refusal "
                "(SwapRefused: `running[p]`) and the late ShutdownReturned after it (ShutdownReturnsLate: "
                "`~running'[p]`). Elsewhere a hang shows only as an unanswered ProviderShutDown"),
    ("sdk, inits, ran, events, emitted", "The SDK's state: compared only where a label records it (SdkBind "
                                         "`sdk'[new]`, SwapRollback `sdk'[prev]`, SwapRollbackTimeout `inits'[prev]`); "
                                         "otherwise pinned through InitOutcome records and the statuses the labels write"),
    ("oldPending, shuts, shutOutcome, shutBehaviour", "The SDK's queued shutdowns: pinned through ShutDownOld records "
                                                      "and the teardown labels' counts (TornDownPost)"),
]


def load(results):
    out = []
    for f in sorted(os.listdir(results)):
        if f.endswith(".json"):
            out.append(json.load(open(os.path.join(results, f))))
    return out


def rank(run):
    return (0 if run.startswith("scenario-") else 1, run)


def plural(n, noun):
    return f"{n} {noun}" + ("" if n == 1 else "s")


def main():
    results, traces, raw, md = sys.argv[1:5]
    runs = load(results)
    verdicts = collections.Counter(r["verdict"] for r in runs)
    accepted = [r for r in runs if r["verdict"] == "ACCEPTED"]
    where = collections.defaultdict(set)
    for r in accepted:
        for s in r.get("steps") or []:
            if s["observed"]:
                where[s["action"]].add(r["run"])
    covered = [a for a in DENOMINATOR if where.get(a)]
    total = len(DENOMINATOR)
    pct = 100.0 * len(covered) / total
    first = f"Real coverage: {len(covered)}/{total} ({pct:.1f}%)" + (" - below the 90% target" if pct < 90 else "")

    raw_files = sorted(f for f in os.listdir(raw) if f.endswith(".ndjson")) if os.path.isdir(raw) else []

    def instances(f):
        tags = set()
        for line in open(os.path.join(raw, f)):
            if '"instance"' in line:
                tags.add(json.loads(line).get("instance"))
        return tags

    multi = [f for f in raw_files if len(instances(f)) > 1]

    def raw_with(point):
        needle = f'"point":"{point}"'
        return [f for f in raw_files if needle in open(os.path.join(raw, f)).read()]

    refused = raw_with("RollbackRefused")
    reasons = dict(NOT_COVERED)
    reasons["SwapRollbackRefused"] += (
        f". No recorded run has a RollbackRefused point ({len(raw_files)} runs in `out/traces/raw/`)" if not refused
        else f". RollbackRefused is recorded in {', '.join(refused)}, but no accepted trace takes the step")
    rows = []
    for a in DENOMINATOR:
        if where.get(a):
            ex = sorted(where[a], key=rank)
            shown = ", ".join(f"`out/traces/{e}.labels.ndjson`" for e in ex[:2])
            rows.append(f"| {a} | covered | {DRIVEN[a]} ({shown}; {plural(len(ex), 'accepted trace')}) | |")
        else:
            rows.append(f"| {a} | not covered | | {reasons.get(a, 'Not reached by any accepted trace')} |")
    for a, why in EXCLUDED.items():
        rows.append(f"| {a} | excluded | | {why} |")

    def first_trace(prefix):
        names = sorted(r["run"] for r in accepted if r["run"].startswith(prefix))
        return names[0] if names else None

    def witness(run):
        """The verdicts of TraceCov's restricted relations for one accepted run, as table text."""
        r = next((x for x in runs if x["run"] == run), None)
        w = (r or {}).get("witness") or {}
        broken = [k for k, v in w.items() if v == "broken"]
        kept = [k for k, v in w.items() if v == "kept"]
        other = [f"{k} {v}" for k, v in w.items() if v not in ("broken", "kept")]
        parts = []
        if broken:
            parts.append(f"every accepting behaviour breaks {', '.join(broken)}")
        if kept:
            parts.append(f"some accepting behaviour keeps {', '.join(kept)}")
        if other:
            parts.append(f"witness check inconclusive: {', '.join(other)}")
        return "; ".join(parts) if parts else "no invariant witness run"

    def reached(run, note=""):
        if not run:
            return ""
        return f"`out/traces/{run}.labels.ndjson` (accepted; {witness(run)}{note})"

    s1, s2 = first_trace("scenario-admit-elapsed-"), first_trace("scenario-still-shutting-down-")
    s3n = first_trace("scenario-rollback-timeout-non-owner-")
    s3 = next((r["run"] for r in sorted(accepted, key=lambda r: r["run"])
               if r["run"].startswith("scenario-rollback-timeout-") and "non-owner" not in r["run"]), None)
    d2 = first_trace("scenario-watcher-elapsed-")
    sib, owner_td = first_trace("scenario-siblings-"), first_trace("scenario-owner-teardown-")
    queued, evals = first_trace("scenario-swap-off-queued-"), first_trace("scenario-eval-gating-")
    missing = "The scenario run was not recorded or its trace was not accepted"

    bug_rows = [
        ("Scenario 1 / MC-1 / D-1", reached(s1), "" if s1 else missing),
        ("Scenario 2 / MC-2", reached(s2), "" if s2 else missing),
        ("Scenario 3 / MC-3 (rollback timeout, owner and non-owner)",
         ", ".join(x for x in (reached(s3), reached(s3n, "; non-owner, no watcher")) if x),
         "" if s3 and s3n else missing),
        ("Scenario 3 / MC-4 / D-2 (the watcher's wait elapsed)", reached(d2), "" if d2 else missing),
        ("Scenario 4 / MC-5 / D-3", ", ".join(x for x in (reached(sib, "; two-instance run projected onto the owner A"),
                                                          reached(owner_td, "; projected onto the non-owner B, retired "
                                                                            "by its owner")) if x),
         "" if sib and owner_td else missing),
        ("Readiness gating (Evaluator.gated)", reached(evals), "" if evals else missing),
        ("SwapRollbackRefused via a sibling's queued shutdown (tried)", reached(queued, "; the swap is refused before "
                                                                                       "it starts"),
         "" if queued else missing),
        ("D-4 (verification CR)", "", "A code-review row, not an MC row: a non-owner's synchronous build retired by "
                                      "the owner mid-build is a two-instance acquire-path run, outside Trace.tla"),
    ]
    shows = [
        "Scenario 1 / D-1: the incoming provider's getMetadata() parks inside the SDK's READY write "
        "(FeatureProviderStateManager.setState), so the SDK's shutDownOld of the previous provider stays queued. The "
        "swap back waits the library's 3 s bound (AwaitSdkShutDown), proceeds (`admit: elapsed`) and binds the previous "
        "provider again. After the release, the SDK's late call shuts that provider down while the instance reports "
        "Ready. The test asserts no shutdown before the swap back and a wait of at least 2.5 s.",
        "Scenario 2: the previous provider's shutdown() hangs. A swap back after the 3 s bound is refused with "
        "StillShuttingDown and nothing changes (AwaitSdkShutDown with no SwapStart: no model step). Once the hang is "
        "released, the swap back succeeds.",
        "Scenario 3 (MC-3): the incoming initialize() throws, the rollback's re-registration hangs, and "
        "ScriptedInitDeadline times the rollback out (SwapRollback, RollbackBind, then OrphanRecorded for the owner). "
        "Once the hang is released, the SDK's executor shuts the failed provider down once (shutDownOld). The owner's "
        "watcher then settles its entry once (OrphanResolved, OrphanDropped) and shuts nothing down again. A non-owner "
        "records no entry, and the SDK's call is the only shutdown. In both runs SwapReconcile frees the lock.",
        "Scenario 3 / D-2: a timed-out swap leaves the previous provider to the watcher. The incoming provider's SDK "
        "thread is held at InitReturned past the watcher's 3 s wait, so the watcher shuts the previous provider down "
        "itself (`selfShut`). The swap back is admitted with no wait (`released`). After the release, the SDK's queued "
        "call shuts the reinstalled provider down a second time while it serves.",
        "Scenario 4 / D-3: sibling B swaps off x, and B's SDK thread parks in the READY write before shutDownOld(x). "
        "This instance's swap to x is admitted and succeeds. After the release, the SDK's late call shuts x down while "
        "this instance reports Ready (SiblingMovesOff, SwapStart, ..., SdkShutDownSibling in A's projection). The test "
        "asserts that x was not shut down before this instance's swap.",
        "Scenario 4, owner's teardown: the owner A, in a scope of its own, retires the live non-owner B (RetireSiblings, "
        "B's ShutdownStart and ShutdownDone) and then shuts the API down, b1 with it; B's next setProvider is refused. "
        "In B's projection that is one SiblingOwnerTearDown, then the refusal (Closed) and B's own scope close.",
        "Scenario 5: B's timed-out swap off the provider A shares with it leaves the SDK's shutdown of that provider "
        "queued; A's swap off it is refused before it starts (ShutdownQueued), so no rollback can be refused for "
        "this reason (SwapRollbackRefused's reason).",
        "Evaluations (E): one answered by the bound provider; one refused at the status check while a swap waits for "
        "its provider's initialize(); one held at StatusGate after reading generation 1 while a whole swap runs, then "
        "called on the new provider and refused at the re-check (the generation moved).",
    ]

    lines = [first, ""]
    lines += [f"Traces: {len(runs)} labels files validated against `spec/Trace.tla` with `spec/Trace.cfg` "
              f"({', '.join(f'{k.lower()} {v}' for k, v in sorted(verdicts.items()))}); "
              f"{len(raw_files)} raw recordings in `out/traces/raw/`, {plural(len(multi), 'two-instance run')} among them, "
              "each projected onto the instance its Begin names. Counts come from "
              "`harness/coverage.py` over "
              "`out/validation/*.json`, written by `harness/validate_traces.py` (`harness/run.sh` reruns "
              "everything). Conversion: `harness/trace_labels_ext.py` (the supplied `trace_labels.py` plus the "
              "rollback-timeout, elapsed-admit, self-shut, refusal, late-return, sibling and evaluation labels of "
              "instrumentation-spec Sec. 3.2-3.4), listed per run in "
              "`out/validation/conversion.tsv`.", ""]
    lines += ["## Actions", "", "| Action | Status | Driven and observed by | Reason if not covered |",
              "|--------|--------|------------------------|-----------------------|"] + rows + [""]
    lines += ["## Unobservable Fields", "", "| Field | Why it has no code counterpart |", "|-------|--------------------------------|"]
    lines += [f"| `{f}` | {w} |" for f, w in UNOBSERVABLE] + [""]
    lines += ["Observable but not compared field by field (remaining validation gaps, not a coverage claim):", ""]
    lines += [f"- `{f}`: {w}." for f, w in NOT_COMPARED] + [""]
    lines += ["## Bug-Relevant Paths", "", "| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |",
              "|------------------------|-------------------------------------|----------------|"]
    lines += [f"| {a} | {b} | {c} |" for a, b, c in bug_rows] + [""]
    lines += ["\"Every accepting behaviour breaks X\": `harness/coverage/TraceCov.tla` restricts the trace relation to "
              "steps whose post-state keeps X (`CovNext<X>`), and no restricted behaviour consumes every label. So no "
              "behaviour of the model explains the recorded run without breaking X. \"Some accepting behaviour keeps "
              "X\": a restricted behaviour consumes every label, which is weaker than every explanation keeping X. Run "
              "on traces of at most 30 labels.", ""]
    lines += ["What the scenario runs show (each scenario's test asserts these and prints the counts in the sbt log):", ""]
    lines += [f"- {s}" for s in shows] + [""]
    with open(md, "w") as f:
        f.write("\n".join(lines))
    print(first)


if __name__ == "__main__":
    main()
