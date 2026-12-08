"""The supplied trace_labels.py, plus the Scenario supplement's labels and fields (spec/instrumentation-spec.md, Sec. 3.2).

trace_labels.py is imported unchanged from formal/lifecycle (or ZOF_TRACE_LABELS_DIR). This module wraps it:

1. Pre-pass over the raw records. Find each swap whose rollback's own wait timed out:
   - owner: SwapRollback, RollbackBind, then OrphanRecorded inside the same swap (SwapStart .. the SwapDone point);
   - non-owner (records no orphan): SwapRollback, RollbackBind, then the swap's SwapReconcile with no
     ApplySignal(RollbackSucceeded..), no RollbackRefused and no InitOutcome of the restored provider in between.
   Drop that swap's OrphanRecorded record (trace_labels.py returns None for an OrphanRecorded after a rollback) and
   remember the swap.
2. trace_labels.labels(records).
3. Post-pass over the labels:
   - the remembered swaps' SwapRollback label becomes SwapRollbackTimeout;
   - a SwapStart(p) gets "admit": "elapsed" when the setProvider call that started it waited for the SDK's shutdown of
     p (an AwaitSdkShutDown record since the previous SwapStart) and no ProviderShutDown of p's instance ran on the
     SDK's executor since the swap that moved the slot off p (the wait elapsed with the SDK's shutdown still queued);
   - an OrphanResolved gets "selfShut": true when, between the entry's claim (the OrphanResolved point) and its drop
     (OrphanDropped), its previous provider was shut down on a thread other than the SDK's executor while the watched
     provider's last InitOutcome before the claim was ok (the watcher's own wait elapsed and it shut the provider down);
   - every label's `owner` is computed from the original records (dropping an OrphanRecorded must not change it).
4. Labels trace_labels.py makes none for (instrumentation-spec.md, Sec. 3.3 and 3.4), each placed where its record falls
   (after the labels the records before it make):
   - SwapRefused, from the test's record of a setProvider it saw refused (`SwapRefusedStillShuttingDown` or
     `SwapRefusedClosed`, TraceProbe.environment), naming the provider and the refusal;
   - ShutdownReturnsLate, at a ShutdownReturned outside a teardown whose call (its ProviderShutDown, outside a teardown
     too) a StillShuttingDown refusal of the same provider waited on: the run shows that call was still running;
   - SiblingMovesOff, SdkShutDownSibling, SiblingOwnerTearDown, from the projection of a run of several instances on one
     API (`project`);
   - EvalRead, EvalCheck, EvalCall, EvalReturn, from the test's EvaluationProbe records (`Eval*`, one slot each).

A run of several instances on one API (lines tagged `instance`) is first projected onto the instance whose build binds the
Begin line's provider (`project`): its own lines, the test's, and the wrapper lines (InitOutcome, ProviderShutDown,
ShutdownReturned) of the providers it registered; a sibling's successful swap off a provider this instance registers
later becomes SiblingMovesOff, the SDK's run of that shutdown SdkShutDownSibling, and the API's owner retiring this live
instance and tearing the API down SiblingOwnerTearDown, with the teardown's counts over this instance's providers.

Usage:
  trace_labels_ext.py RUN.ndjson                      print the labels, one per line
  trace_labels_ext.py --dir RAW_DIR --out LABELS_DIR  convert every *.ndjson in RAW_DIR, print a summary
  trace_labels_ext.py --selftest                      run the converter's own checks on synthetic records
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
_CANDIDATES = [
    os.environ.get("ZOF_TRACE_LABELS_DIR", ""),
    os.path.join(HERE, "..", "..", "..", "lifecycle"),
]
for _d in _CANDIDATES:
    if _d and os.path.exists(os.path.join(_d, "trace_labels.py")):
        sys.path.insert(0, os.path.abspath(_d))
        break
import trace_labels  # noqa: E402  (the supplied converter, unchanged)

SDK_THREAD = "openfeature-provider-thread-"
ROLLBACK_FAMILY = ("SwapRollback", "SwapRollbackUnbound", "SwapRollbackRefused")


def _begin(records):
    return next((k for k, r in enumerate(records) if r["point"] == "Begin"), None)


def _owner(records, begin):
    """trace_labels.py's rule, on the original records."""
    return any(r["point"] == "OrphanRecorded" for r in records) or any(
        r["point"] == "BuildBind" and r.get("owns") == "true" for r in records[:begin])


def _names(records, begin):
    """trace_labels.py's model names: q0 the Begin line's instance, then q1, q2, ... by first appearance."""
    names = {}
    initial = records[begin].get("providerInstance")
    if initial:
        names[initial] = "q0"
    for r in records[begin + 1:]:
        for key in ("providerInstance", "watchInstance"):
            inst = r.get(key)
            if inst:
                names.setdefault(inst, f"q{len(names) + (0 if 'q0' in names.values() else 1)}")
    return names


def _sdk_shutdown(r, inst):
    return (r["point"] == "ProviderShutDown" and r.get("providerInstance") == inst
            and r.get("caller", "").startswith(SDK_THREAD))


def _scan(records, begin):
    """Walk the run as trace_labels.py does (swaps, teardown), and collect what the supplement needs.

    Returns (timeouts, drop, rollbacks, starts):
      timeouts  ordinals (0-based) of the rollback-family records whose rollback timed out
      drop      indices of the OrphanRecorded records to drop
      rollbacks number of rollback-family records seen
      starts    one entry per SwapStart record trace_labels labels: (index, admit_elapsed)
    """
    timeouts, drop, starts = set(), set(), []
    rollbacks = 0
    bound = records[begin].get("providerInstance") or ""
    moved_off = {}  # provider instance -> index of the SdkBind that moved the slot off it
    prev_start = begin
    in_swap = in_shutdown = closed = False
    swap = None
    for k in range(begin + 1, len(records)):
        r = records[k]
        point, arg = r["point"], r.get("arg", "")
        if closed:
            continue
        if point == "ScopeClose":
            closed = True
            continue
        if in_shutdown:
            if point == "ShutdownDone":
                in_shutdown = False
            continue
        if point == "ShutdownStart":
            in_shutdown = True
            continue
        if point == "SwapStart":
            p = r.get("providerInstance", "")
            waited = any(records[j]["point"] == "AwaitSdkShutDown" for j in range(prev_start + 1, k))
            since = moved_off.get(p)
            ran = since is not None and any(_sdk_shutdown(records[j], p) for j in range(since + 1, k))
            starts.append((k, bool(p) and waited and since is not None and not ran))
            prev_start = k
            in_swap = True
            swap = {"prev": bound, "new": p, "rollback": None, "bind": False, "orphan": None, "settled": False,
                    "refused": False, "restored_init": False}
            continue
        if not in_swap:
            continue
        if point == "SdkBind":
            if bound and bound != swap["new"]:
                moved_off[bound] = k
            bound = swap["new"]
        elif point == "SwapRollback" and swap["rollback"] is None:
            swap["rollback"] = rollbacks
            rollbacks += 1
            if swap["new"] and swap["new"] != swap["prev"]:
                moved_off[swap["new"]] = k
            bound = swap["prev"]
        elif point == "RollbackBind" and swap["rollback"] is not None:
            swap["bind"] = True
        elif point == "RollbackRefused" and swap["rollback"] is not None:
            swap["refused"] = True
            bound = swap["new"]
        elif point == "ApplySignal" and arg.startswith("RollbackSucceeded") and swap["rollback"] is not None:
            swap["settled"] = True
        elif point == "InitOutcome" and swap["bind"] and r.get("providerInstance") == swap["prev"]:
            swap["restored_init"] = True
        elif point == "OrphanRecorded" and swap["rollback"] is not None and swap["bind"] and swap["orphan"] is None:
            swap["orphan"] = k  # owner: the rollback's wait timed out
            timeouts.add(swap["rollback"])
            drop.add(k)
        elif point == "SwapReconcile" and swap["rollback"] is not None and swap["bind"] and swap["orphan"] is None:
            if not (swap["settled"] or swap["refused"] or swap["restored_init"]):
                timeouts.add(swap["rollback"])  # non-owner: nothing settled the restored registration in time
        elif point == "SwapDone":
            in_swap = False
    return timeouts, drop, rollbacks, starts


def _self_shut(records, begin, names):
    """(previous name, watch name, occurrence) of each entry the watcher shut down itself after its wait elapsed."""
    inst_of = {v: k for k, v in names.items()}
    out = []
    seen = {}
    for k in range(begin + 1, len(records)):
        r = records[k]
        if r["point"] != "OrphanResolved":
            continue
        a, b = r.get("providerInstance"), r.get("watchInstance")
        if not a or not b:
            continue
        pair = (names.get(a, ""), names.get(b, ""))
        occurrence = seen.get(pair, 0)
        seen[pair] = occurrence + 1
        drop = next((j for j in range(k + 1, len(records)) if records[j]["point"] == "OrphanDropped"
                     and records[j].get("providerInstance") == a and records[j].get("watchInstance") == b), None)
        if drop is None:
            continue
        shut_here = any(records[j]["point"] == "ProviderShutDown" and records[j].get("providerInstance") == a
                        and not records[j].get("caller", "").startswith(SDK_THREAD) for j in range(k + 1, drop))
        outcomes = [records[j] for j in range(begin + 1, k)
                    if records[j]["point"] == "InitOutcome" and records[j].get("providerInstance") == b]
        if shut_here and outcomes and outcomes[-1].get("arg") == "true":
            out.append((pair[0], pair[1], occurrence))
    del inst_of
    return out


WRAPPER_POINTS = {"InitEntering", "InitEntered", "InitReturned", "InitOutcome", "ProviderShutDown", "ShutdownReturned"}
# A retired instance's own points between the owner's RetireSiblings and the end of its API teardown.
RETIRED_POINTS = {"ShutdownStart", "ShutdownDone", "StatusWritten", "ApplySignal"}


def project(records):
    """A run of several instances on one API, as the instance its Begin line names sees it.

    That instance (`me`) is the last one built before Begin on the Begin line's provider. Kept: its lines, the test's
    (untagged), and the wrapper lines of the providers it registered (a wrapper records with the probe of the instance
    that first wrapped it, so these may carry another tag): an InitOutcome when the provider's latest registration is
    this instance's, a ProviderShutDown and its ShutdownReturned. Added, at the sibling's record:
      SiblingMovesOff(x)  a sibling's swap off x succeeded (its SwapDone point), x not registered by this instance yet
                          but later, and not the provider this instance binds: the SDK has x's shutdown decided;
      SiblingShutDown     (renamed ProviderShutDown) the SDK's executor running such a shutdown of x;
      SiblingTearDown     the API's owner retires this live instance (RetireSiblings): this instance's teardown points
                          and its providers' shutdowns until the owner's API teardown ends are renamed Retired*, and
                          labelled at this record as one step.
    Returns the projected records.
    """
    records = sorted(records, key=lambda r: r["seq"])
    begin = _begin(records)
    if begin is None:
        raise ValueError("the run has no Begin marker")
    initial = records[begin].get("providerInstance")
    me = None
    for r in records[:begin]:
        if r["point"] == "BuildBind" and r.get("providerInstance") == initial:
            me = r.get("instance")
    if not me:
        raise ValueError("no build before the Begin line binds its provider")
    later = {r.get("providerInstance") for r in records[begin + 1:]
             if r.get("instance") == me and r["point"] == "SwapStart"}
    registered = {initial}
    latest, bound, target, moving, succeeded, pname = {}, {}, {}, {}, {}, {}
    sib_pending, calls = {}, {}
    live, window, owner_done = True, False, False
    out = []
    for k, r in enumerate(records):
        tag, point = r.get("instance"), r["point"]
        p = r.get("providerInstance", "")
        if p:
            pname.setdefault(p, r.get("provider", ""))
        if point == "BuildBind":
            bound[tag] = p
            latest[p] = tag
        if k <= begin:
            if k == begin or tag in (None, me):
                out.append(r)
            continue
        # The owner's API teardown has ended at the first line of this instance, or of the test, after the owner's close.
        if window and owner_done and point not in WRAPPER_POINTS and tag in (None, me):
            window = False
        if point in WRAPPER_POINTS:
            if point == "InitOutcome":
                if latest.get(p) == me:
                    out.append(r)
            elif point == "ProviderShutDown":
                call = r.get("arg", "")
                if p not in registered:
                    calls[call] = "drop"
                elif window:
                    calls[call] = "retired"
                    out.append(dict(r, point="RetiredProviderShutDown"))
                elif r.get("caller", "").startswith(SDK_THREAD) and sib_pending.get(p, 0) > 0:
                    sib_pending[p] -= 1
                    calls[call] = "sibling"
                    out.append(dict(r, point="SiblingShutDown"))
                else:
                    calls[call] = "keep"
                    out.append(r)
            elif point == "ShutdownReturned":
                how = calls.get((r.get("arg", "").split() or [""])[0], "drop")
                if how == "retired":
                    out.append(dict(r, point="RetiredShutdownReturned"))
                elif how != "drop":
                    out.append(r)
            elif tag == me:
                out.append(r)
            continue
        if tag is None:
            out.append(r)
            continue
        if tag == me:
            if point == "SwapStart":
                registered.add(p)
                latest[p] = me
            if window and point in RETIRED_POINTS:
                out.append(dict(r, point="Retired" + point))
                continue
            if point in ("ScopeClose", "ShutdownDone"):
                live = False
            out.append(r)
            continue
        # A sibling's line.
        if point == "SwapStart":
            latest[p] = tag
            target[tag] = p
            succeeded[tag] = False
            moving.pop(tag, None)
        elif point == "SdkBind":
            moving[tag] = bound.get(tag)
            bound[tag] = target.get(tag)
        elif point == "ApplySignal" and r.get("arg", "").startswith("SwapSucceeded"):
            succeeded[tag] = True
        elif point == "SwapDone":
            x = moving.pop(tag, None)
            if succeeded.get(tag) and x and x in later and x not in registered and x != bound.get(me):
                sib_pending[x] = sib_pending.get(x, 0) + 1
                out.append({"seq": r["seq"], "point": "SiblingMovesOff", "arg": "", "provider": pname.get(x, ""),
                            "providerInstance": x})
        elif point == "RetireSiblings" and live and not window:
            window, owner_done = True, False
            out.append({"seq": r["seq"], "point": "SiblingTearDown", "arg": ""})
        elif point in ("ScopeClose", "ShutdownDone") and window:
            owner_done = True
    # The run records ProviderShutDown points (trace_labels.py's `recorded`), whichever of them the projection keeps.
    if any(r["point"] == "ProviderShutDown" for r in records):
        out.append({"seq": records[begin]["seq"] - 0.25, "point": "ProviderShutDown", "arg": "", "caller": ""})
    return sorted(out, key=lambda r: r["seq"])


def _teardowns(records, begin):
    """For each index, whether the record falls in a teardown: ShutdownStart..ShutdownDone, or after ScopeClose."""
    inside, closed, shutting = [False] * len(records), False, False
    for k in range(begin + 1, len(records)):
        point = records[k]["point"]
        if not closed and point == "ShutdownStart":
            shutting = True
        inside[k] = closed or shutting or point == "ScopeClose"
        if point == "ScopeClose":
            closed = True
        elif point == "ShutdownDone":
            shutting = False
    return inside


def _eval_fields(r):
    """The `domain` of an evaluation record: `eval=<slot>` and, per point, `gen=<n>` or `swap=<bool>`."""
    fields = dict(part.split("=", 1) for part in r.get("domain", "").split() if "=" in part)
    return {"eval": int(fields.get("eval", "0")), "gen": int(fields.get("gen", "0")),
            "swap": fields.get("swap") == "true"}


def _retired(records, k):
    """The SiblingOwnerTearDown fields for the SiblingTearDown record at k, or None if the retirement did not finish."""
    after = records[k + 1:]
    if not any(r["point"] == "RetiredShutdownDone" for r in after):
        return None
    shuts, threw, returned, calls, status = 0, 0, 0, set(), ""
    for r in after:
        if r["point"] == "RetiredProviderShutDown":
            shuts += 1
            calls.add(r.get("arg", ""))
        elif r["point"] == "RetiredShutdownReturned":
            parts = r.get("arg", "").split()
            if parts and parts[0] in calls:
                calls.discard(parts[0])
                returned += 1
                threw += len(parts) > 1 and parts[1] == "false"
        elif r["point"] == "RetiredStatusWritten":
            status = r.get("arg", "")
    return {"shuts": shuts, "threw": threw, "returned": returned, "status": status}


def _extra(records, begin, names):
    """The supplement's own labels: (index of the record they fall at, action, fields), in record order."""
    out, made, refusals, evals = [], {}, [], {}
    inside = _teardowns(records, begin)
    for k in range(begin + 1, len(records)):
        r = records[k]
        point, inst = r["point"], r.get("providerInstance", "")
        if point == "ProviderShutDown":
            made[r.get("arg", "")] = (k, inst, inside[k])
        elif point in ("SwapRefusedStillShuttingDown", "SwapRefusedClosed"):
            refusal = point[len("SwapRefused"):]
            out.append((k, "SwapRefused", {"provider": names.get(inst, ""), "refusal": refusal}))
            if refusal == "StillShuttingDown":
                refusals.append((k, inst))
        elif point == "ShutdownReturned" and not inside[k]:
            call = made.get((r.get("arg", "").split() or [""])[0])
            if call and not call[2] and any(call[0] < j < k and who == call[1] for j, who in refusals):
                out.append((k, "ShutdownReturnsLate", {"provider": names.get(call[1], "")}))
        elif point == "SiblingMovesOff":
            out.append((k, "SiblingMovesOff", {"provider": names.get(inst, "")}))
        elif point == "SiblingShutDown":
            out.append((k, "SdkShutDownSibling", {"provider": names.get(inst, "")}))
        elif point == "SiblingTearDown":
            fields = _retired(records, k)
            if fields is not None:
                out.append((k, "SiblingOwnerTearDown", fields))
        elif point in ("EvalRead", "EvalCallForked", "EvalRechecked", "EvalAnswered", "EvalFailed"):
            f = _eval_fields(r)
            slot = evals.setdefault(f["eval"], {"called": False, "provider": "", "swap": False})
            if point == "EvalRead":
                slot["called"] = False
                out.append((k, "EvalRead", {"eval": f["eval"], "gen": f["gen"]}))
            elif point == "EvalCallForked":
                slot["called"] = True
                out.append((k, "EvalCheck", {"eval": f["eval"], "outcome": "checked"}))
                out.append((k, "EvalCall", {"eval": f["eval"], "provider": names.get(inst, "")}))
            elif point == "EvalRechecked":
                slot["provider"], slot["swap"] = names.get(inst, ""), f["swap"]
            elif point == "EvalAnswered":
                out.append((k, "EvalReturn", {"eval": f["eval"], "outcome": "returned", "provider": slot["provider"],
                                              "swap": slot["swap"]}))
            else:  # EvalFailed: the scenario's providers answer, so after the call it is the re-check's refusal
                out.append((k, "EvalCheck" if not slot["called"] else "EvalReturn",
                            {"eval": f["eval"], "outcome": "refused"}))
    return out


def _counted(records, j):
    """How many labels trace_labels.py makes from records[:j]: where a label for record j goes."""
    begin = _begin(records)
    markers = []
    # trace_labels.py reads a run that records OrphanDropped differently (claims), wherever the first one falls.
    if any(r["point"] == "OrphanDropped" for r in records):
        markers.append({"seq": records[begin]["seq"] - 0.5, "point": "OrphanDropped", "arg": ""})
    n = len(trace_labels.labels(markers + records[:j]) or [])
    # Cut inside a shutdown, trace_labels.py drops the ShutdownDone entry it made, which the whole run keeps.
    inside = _teardowns(records[:j], begin)
    closed = any(r["point"] == "ScopeClose" for r in records[begin + 1:j])
    return n + (1 if j > begin + 1 and inside[j - 1] and not closed and records[j - 1]["point"] != "ShutdownDone"
                else 0)


def labels(records):
    """trace_labels.labels with the supplement; None when the run uses something the model does not cover."""
    records = sorted(records, key=lambda r: r["seq"])
    begin = _begin(records)
    if begin is None:
        raise ValueError("the run has no Begin marker")
    owner = _owner(records, begin)
    timeouts, drop, _, starts = _scan(records, begin)
    kept = [r for k, r in enumerate(records) if k not in drop]
    names = _names(kept, _begin(kept))
    out = trace_labels.labels(kept)
    if out is None:
        return None
    for label in out:
        label["owner"] = owner
    # SwapRollbackTimeout
    family = [label for label in out if label["action"] in ROLLBACK_FAMILY]
    for ordinal in sorted(timeouts):
        if ordinal < len(family) and family[ordinal]["action"] == "SwapRollback":
            family[ordinal]["action"] = "SwapRollbackTimeout"
        else:
            print(f"warning: rollback {ordinal} timed out but is labelled "
                  f"{family[ordinal]['action'] if ordinal < len(family) else 'nothing'}", file=sys.stderr)
    # admit
    swap_starts = [label for label in out if label["action"] == "SwapStart"]
    if len(swap_starts) == len(starts):
        for label, (_, elapsed) in zip(swap_starts, starts):
            if elapsed:
                label["admit"] = "elapsed"
    else:
        print(f"warning: {len(swap_starts)} SwapStart labels for {len(starts)} SwapStart records", file=sys.stderr)
    # selfShut
    wanted = _self_shut(records, begin, names)
    seen = {}
    for label in out:
        if label["action"] != "OrphanResolved":
            continue
        pair = (label["provider"], label["watch"])
        occurrence = seen.get(pair, 0)
        seen[pair] = occurrence + 1
        if (pair[0], pair[1], occurrence) in wanted:
            label["selfShut"] = True
    # The supplement's own labels, each after the labels the records before it make.
    extra = _extra(kept, _begin(kept), names)
    if extra:
        template = out[0] if out else {
            "owner": owner, "pending": kept[_begin(kept)].get("arg") == "pending",
            "pinInits": kept[_begin(kept)].get("pins") == "inits"}
        at = {k: _counted(kept, k) for k in {k for k, _, _ in extra}}
        merged, placed = [], 0
        for k, action, fields in extra:
            while placed < at[k]:
                merged.append(out[placed])
                placed += 1
            entry = {"action": action, "event": "", "state": "", "ok": False, "shuts": -1, "threw": 0, "returned": 0,
                     "owner": template["owner"], "provider": "", "watch": "", "pending": template["pending"],
                     "pinInits": template["pinInits"], "status": "", "seenBefore": False, "dropped": []}
            entry.update(fields)
            merged.append(entry)
        out = merged + out[placed:]
    return out


def why_uncovered(records):
    points = {r["point"] for r in records}
    if "Watchdog" in points:
        return "Watchdog (not modelled)"
    return "OrphanRecorded after a rollback that is not a recognised rollback timeout"


def convert_dir(raw_dir, out_dir):
    os.makedirs(out_dir, exist_ok=True)
    rows = []
    for name in sorted(os.listdir(raw_dir)):
        if not name.endswith(".ndjson") or name.endswith(".labels.ndjson"):
            continue
        path = os.path.join(raw_dir, name)
        records = trace_labels.read(path)
        stem = name[: -len(".ndjson")]
        instances = sorted({r["instance"] for r in records if r.get("instance")})
        try:
            # Several instances on one API: the instance the Begin line names, with its siblings' steps that reach it.
            out = labels(project(records) if len(instances) > 1 else records)
        except ValueError as e:
            rows.append((stem, len(records), None, f"broken recording: {e}"))
            continue
        if out is None:
            rows.append((stem, len(records), None, why_uncovered(records)))
            continue
        with open(os.path.join(out_dir, stem + ".labels.ndjson"), "w") as f:
            for label in out:
                f.write(json.dumps(label) + "\n")
        rows.append((stem, len(records), len(out), ""))
    return rows


# --------------------------------------------------------------------------------------------------------------------
# Self-test on synthetic records


def _rec(seq, point, arg="", **fields):
    return dict(seq=seq, point=point, arg=arg, **fields)


def _selftest():
    sdk, lib = "openfeature-provider-thread-1", "zio-default-blocking-3"
    A, B = "aaaa", "bbbb"
    begin = [_rec(0, "BuildBind", provider="a", providerInstance=A, owns="true", async_="false"),
             _rec(1, "Begin", provider="a", providerInstance=A, pins="inits")]
    failures = []

    def check(name, recs, expect):
        got = labels(recs)
        got = [(g["action"], g.get("admit", ""), g.get("selfShut", False), g["provider"], g["watch"]) for g in got]
        if got != expect:
            failures.append(f"{name}:\n  got    {got}\n  expect {expect}")

    # Scenario 1: the swap back's wait elapsed, the SDK's shutdown of A runs after it.
    s1 = begin + [
        _rec(2, "SwapStart", provider="b", providerInstance=B), _rec(3, "SdkBind"),
        _rec(4, "InitOutcome", "true", provider="b", providerInstance=B),
        _rec(5, "ApplySignal", "SwapSucceeded(Ready)"), _rec(6, "GateDown"), _rec(7, "SwapReconcile"),
        _rec(8, "SwapDone"), _rec(9, "AwaitSdkShutDown"),
        _rec(10, "SwapStart", provider="a", providerInstance=A), _rec(11, "SdkBind"),
        _rec(12, "InitOutcome", "true", provider="a", providerInstance=A),
        _rec(13, "ProviderShutDown", "1", provider="b", providerInstance=B, caller=sdk),
        _rec(14, "ApplySignal", "SwapSucceeded(Ready)"), _rec(15, "SwapReconcile"), _rec(16, "SwapDone"),
        _rec(17, "ProviderShutDown", "2", provider="a", providerInstance=A, caller=sdk)]
    check("admit elapsed", s1, [
        ("SwapStart", "", False, "q1", ""), ("SdkBind", "", False, "", ""), ("InitOutcome", "", False, "q1", ""),
        ("SwapDone", "", False, "", ""), ("SwapReconcile", "", False, "", ""),
        ("SwapStart", "elapsed", False, "q0", ""), ("SdkBind", "", False, "", ""),
        ("InitOutcome", "", False, "q0", ""), ("ShutDownOld", "", False, "q1", ""), ("SwapDone", "", False, "", ""),
        ("SwapReconcile", "", False, "", ""), ("ShutDownOld", "", False, "q0", "")])
    # Scenario 2: the SDK's shutdown of A ran (and hung) before the refused call's wait: not elapsed.
    s2 = begin + [
        _rec(2, "SwapStart", provider="b", providerInstance=B), _rec(3, "SdkBind"),
        _rec(4, "InitOutcome", "true", provider="b", providerInstance=B),
        _rec(5, "ProviderShutDown", "1", provider="a", providerInstance=A, caller=sdk),
        _rec(6, "ApplySignal", "SwapSucceeded(Ready)"), _rec(7, "SwapReconcile"), _rec(8, "SwapDone"),
        _rec(9, "AwaitSdkShutDown"), _rec(10, "ShutdownReturned", "1 true"),
        _rec(11, "SwapStart", provider="a", providerInstance=A), _rec(12, "SdkBind"),
        _rec(13, "InitOutcome", "true", provider="a", providerInstance=A),
        _rec(14, "ApplySignal", "SwapSucceeded(Ready)"), _rec(15, "SwapReconcile"), _rec(16, "SwapDone")]
    got = labels(s2)
    if any(g.get("admit") for g in got):
        failures.append(f"still shutting down: a SwapStart marked elapsed: {got}")
    # Scenario 3: the rollback's own wait timed out (owner), the watcher settles the entry.
    s3 = begin + [
        _rec(2, "SwapStart", provider="b", providerInstance=B), _rec(3, "SdkBind"),
        _rec(4, "InitOutcome", "false", provider="b", providerInstance=B),
        _rec(5, "ApplySignal", "SwapFailed(x)"), _rec(6, "SwapRollback"), _rec(7, "RollbackBind"),
        _rec(8, "OrphanRecorded"), _rec(9, "GateDown"), _rec(10, "SwapReconcile"), _rec(11, "SwapDone"),
        _rec(12, "InitOutcome", "true", provider="a", providerInstance=A),
        _rec(13, "ProviderShutDown", "1", provider="b", providerInstance=B, caller=sdk),
        _rec(14, "OrphanResolved", provider="b", providerInstance=B, watch="a", watchInstance=A),
        _rec(15, "OrphanDropped", provider="b", providerInstance=B, watch="a", watchInstance=A)]
    check("rollback timeout", s3, [
        ("SwapStart", "", False, "q1", ""), ("SdkBind", "", False, "", ""), ("InitOutcome", "", False, "q1", ""),
        ("SwapRollbackTimeout", "", False, "", ""), ("SwapReconcile", "", False, "", ""),
        ("InitOutcome", "", False, "q0", ""), ("ShutDownOld", "", False, "q1", ""),
        ("OrphanResolved", "", False, "q1", "q0")])
    if not all(g["owner"] for g in labels(s3)):
        failures.append("rollback timeout: owner lost with the dropped OrphanRecorded")
    # Non-owner rollback timeout: no OrphanRecorded, nothing settles the restored registration before the reconcile.
    s3n = [_rec(0, "BuildBind", provider="a", providerInstance=A, owns="false"),
           _rec(1, "Begin", provider="a", providerInstance=A, pins="inits")] + [
        r for r in s3 if r["seq"] >= 2 and r["point"] not in ("OrphanRecorded", "OrphanResolved", "OrphanDropped")]
    got = [g["action"] for g in labels(s3n)]
    if "SwapRollbackTimeout" not in got:
        failures.append(f"non-owner rollback timeout not recognised: {got}")
    # A rollback that settled is not a timeout.
    s3ok = [r for r in s3n if r["seq"] != 12] + [_rec(7.5, "InitOutcome", "true", provider="a", providerInstance=A),
                                                 _rec(7.6, "ApplySignal", "RollbackSucceeded(Ready)")]
    got = [g["action"] for g in labels(s3ok)]
    if "SwapRollbackTimeout" in got:
        failures.append(f"settled rollback marked as a timeout: {got}")
    # Scenario 3 / D-2: the watcher's wait elapsed and it shut A down itself; A is installed again.
    d2 = begin + [
        _rec(2, "SwapStart", provider="b", providerInstance=B), _rec(3, "SdkBind"), _rec(4, "SwapTimeout"),
        _rec(5, "OrphanRecorded"), _rec(6, "GateDown"), _rec(7, "SwapReconcile"), _rec(8, "SwapDone"),
        _rec(9, "InitOutcome", "true", provider="b", providerInstance=B),
        _rec(10, "OrphanResolved", provider="a", providerInstance=A, watch="b", watchInstance=B),
        _rec(11, "ProviderShutDown", "1", provider="a", providerInstance=A, caller=lib),
        _rec(12, "ShutdownReturned", "1 true"),
        _rec(13, "OrphanDropped", provider="a", providerInstance=A, watch="b", watchInstance=B),
        _rec(14, "SwapStart", provider="a", providerInstance=A), _rec(15, "SdkBind"),
        _rec(16, "InitOutcome", "true", provider="a", providerInstance=A),
        _rec(17, "ApplySignal", "SwapSucceeded(Ready)"), _rec(18, "SwapReconcile"), _rec(19, "SwapDone"),
        _rec(20, "ProviderShutDown", "2", provider="a", providerInstance=A, caller=sdk)]
    check("watcher elapsed", d2, [
        ("SwapStart", "", False, "q1", ""), ("SdkBind", "", False, "", ""), ("SwapTimeout", "", False, "", ""),
        ("SwapReconcile", "", False, "", ""), ("InitOutcome", "", False, "q1", ""),
        ("OrphanResolved", "", True, "q0", "q1"), ("SwapStart", "", False, "q0", ""), ("SdkBind", "", False, "", ""),
        ("InitOutcome", "", False, "q0", ""), ("SwapDone", "", False, "", ""), ("SwapReconcile", "", False, "", ""),
        ("ShutDownOld", "", False, "q0", "")])
    # Scenario 2: the refused swap back, then the hung shutdown's late return, both labelled where they fall.
    s2r = begin + [
        _rec(2, "SwapStart", provider="b", providerInstance=B), _rec(3, "SdkBind"),
        _rec(4, "InitOutcome", "true", provider="b", providerInstance=B),
        _rec(5, "ProviderShutDown", "7", provider="a", providerInstance=A, caller=sdk),
        _rec(6, "ApplySignal", "SwapSucceeded(Ready)"), _rec(7, "SwapReconcile"), _rec(8, "SwapDone"),
        _rec(9, "AwaitSdkShutDown"), _rec(10, "SwapRefusedStillShuttingDown", provider="a", providerInstance=A),
        _rec(11, "ShutdownReturned", "7 true"),
        _rec(12, "SwapStart", provider="a", providerInstance=A), _rec(13, "SdkBind")]
    got = [(g["action"], g["provider"], g.get("refusal", "")) for g in labels(s2r)]
    want = [("SwapStart", "q1", ""), ("SdkBind", "", ""), ("InitOutcome", "q1", ""), ("ShutDownOld", "q0", ""),
            ("SwapDone", "", ""), ("SwapReconcile", "", ""), ("SwapRefused", "q0", "StillShuttingDown"),
            ("ShutdownReturnsLate", "q0", ""), ("SwapStart", "q0", ""), ("SdkBind", "", "")]
    if got != want:
        failures.append(f"refusal and late return:\n  got    {got}\n  expect {want}")
    # A late return with no refusal in between stays unlabelled.
    if any(g["action"] == "ShutdownReturnsLate" for g in labels([r for r in s2r if r["seq"] != 10])):
        failures.append("late return labelled without a refusal")
    # Evaluations: answered, refused at the check, refused at the re-check.
    ev = begin + [
        _rec(2, "EvalRead", domain="eval=1 gen=0"), _rec(3, "EvalCallForked", domain="eval=1", provider="a",
                                                         providerInstance=A),
        _rec(4, "EvalRechecked", domain="eval=1 swap=false", provider="a", providerInstance=A),
        _rec(5, "EvalAnswered", domain="eval=1"),
        _rec(6, "SwapStart", provider="b", providerInstance=B), _rec(7, "SdkBind"),
        _rec(8, "EvalRead", domain="eval=2 gen=1"), _rec(9, "EvalFailed", domain="eval=2"),
        _rec(10, "EvalRead", domain="eval=3 gen=1"), _rec(11, "EvalCallForked", domain="eval=3", provider="b",
                                                          providerInstance=B),
        _rec(12, "EvalRechecked", domain="eval=3 swap=true", provider="b", providerInstance=B),
        _rec(13, "EvalFailed", domain="eval=3")]
    got = [(g["action"], g.get("eval", 0), g.get("outcome", ""), g["provider"]) for g in labels(ev)]
    want = [("EvalRead", 1, "", ""), ("EvalCheck", 1, "checked", ""), ("EvalCall", 1, "", "q0"),
            ("EvalReturn", 1, "returned", "q0"), ("SwapStart", 0, "", "q1"), ("SdkBind", 0, "", ""),
            ("EvalRead", 2, "", ""), ("EvalCheck", 2, "refused", ""), ("EvalRead", 3, "", ""),
            ("EvalCheck", 3, "checked", ""), ("EvalCall", 3, "", "q1"), ("EvalReturn", 3, "refused", "")]
    if got != want:
        failures.append(f"evaluations:\n  got    {got}\n  expect {want}")
    # Two instances: A (owner, Begin) and B; B's swap off X succeeds before A swaps to X; the SDK's shutdown of X then
    # reaches it. Then the projection onto a non-owner B retired by its owner A.
    X, Y = "xxxx", "yyyy"
    two = [_rec(0, "BuildBind", provider="a", providerInstance=A, owns="true", instance="A"),
           _rec(1, "BuildBind", provider="x", providerInstance=X, owns="false", instance="B"),
           _rec(2, "Begin", provider="a", providerInstance=A, pins="inits"),
           _rec(3, "SwapStart", provider="y", providerInstance=Y, instance="B"), _rec(4, "SdkBind", instance="B"),
           _rec(5, "InitOutcome", "true", provider="y", providerInstance=Y, instance="B"),
           _rec(6, "ApplySignal", "SwapSucceeded(Ready)", instance="B"), _rec(7, "SwapReconcile", instance="B"),
           _rec(8, "SwapDone", instance="B"),
           _rec(9, "SwapStart", provider="x", providerInstance=X, instance="A"), _rec(10, "SdkBind", instance="A"),
           _rec(11, "InitOutcome", "true", provider="x", providerInstance=X, instance="B"),
           _rec(12, "ApplySignal", "SwapSucceeded(Ready)", instance="A"), _rec(13, "SwapReconcile", instance="A"),
           _rec(14, "SwapDone", instance="A"),
           _rec(15, "ProviderShutDown", "3", provider="x", providerInstance=X, caller=sdk, instance="B"),
           _rec(16, "ScopeClose", instance="B"), _rec(17, "RetireSiblings", instance="A"),
           _rec(18, "ScopeClose", instance="A"),
           _rec(19, "ProviderShutDown", "4", provider="y", providerInstance=Y, caller=sdk, instance="B")]
    got = [(g["action"], g["provider"]) for g in labels(project(two))]
    want = [("SiblingMovesOff", "q1"), ("SwapStart", "q1"), ("SdkBind", ""), ("InitOutcome", "q1"), ("SwapDone", ""),
            ("SwapReconcile", ""), ("SdkShutDownSibling", "q1"), ("ScopeClose", "")]
    if got != want:
        failures.append(f"sibling projection:\n  got    {got}\n  expect {want}")
    retired = [_rec(0, "BuildBind", provider="y", providerInstance=Y, owns="false", instance="B"),
               _rec(1, "Begin", provider="y", providerInstance=Y, pins="inits"),
               _rec(2, "BuildBind", provider="a", providerInstance=A, owns="true", instance="A"),
               _rec(3, "RetireSiblings", instance="A"), _rec(4, "ShutdownStart", instance="B"),
               _rec(5, "StatusWritten", "ShuttingDown", instance="B"), _rec(6, "ShutdownDone", instance="B"),
               _rec(7, "StatusWritten", "NotReady", instance="B"), _rec(8, "ScopeClose", instance="A"),
               _rec(9, "ProviderShutDown", "5", provider="a", providerInstance=A, caller=sdk, instance="A"),
               _rec(10, "ProviderShutDown", "6", provider="y", providerInstance=Y, caller=sdk, instance="B"),
               _rec(11, "ShutdownReturned", "6 true", instance="B"), _rec(12, "ScopeClose", instance="B")]
    got = [(g["action"], g["shuts"], g["returned"], g["status"]) for g in labels(project(retired))]
    want = [("SiblingOwnerTearDown", 1, 1, "NotReady"), ("ScopeClose", 0, 0, "")]
    if got != want:
        failures.append(f"owner's teardown:\n  got    {got}\n  expect {want}")
    for f in failures:
        print("FAIL", f)
    print("selftest:", "ok" if not failures else f"{len(failures)} failure(s)")
    return not failures


if __name__ == "__main__":
    args = sys.argv[1:]
    if args == ["--selftest"]:
        sys.exit(0 if _selftest() else 1)
    if len(args) == 4 and args[0] == "--dir" and args[2] == "--out":
        rows = convert_dir(args[1], args[3])
        for stem, n, m, why in rows:
            print(f"{stem}\t{n} records\t" + (f"{m} labels" if m is not None else f"NOT COVERED: {why}"))
        sys.exit(0)
    if len(args) == 1:
        for label in labels(trace_labels.read(args[0])) or []:
            print(json.dumps(label))
        sys.exit(0)
    print(__doc__)
    sys.exit(2)
