"""Checks every trace against spec/Trace.tla, counts the actions of spec/base.tla that they cover, and writes ../out/trace-coverage.md.

  coverage.py [TRACES]   (default: ../out/traces; environment as for tlc.py)

The actions, the variables each of them writes and the fields that
Trace.tla compares are read from the spec. ACTIONS below says for each variable that the code shows where it is compared, and
UNOBSERVABLE why the code does not show the others; if the spec has changed so that this no longer fits, the script stops.

Exit code 1: a trace was not accepted, or one that is held in place does not show what it is for.
"""
import collections
import glob
import itertools
import json
import os
import re
import sys

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import tlc  # noqa: E402

# ---- the audit ------------------------------------------------------------------------------------------------------------

EXCLUDED = {
    "ChangeFile": "The scenario replaces the application's file, as an editor would. No code of the classes or their libraries runs",
    "ChangeProperty": "The scenario sets a system property, as other code of the application would",
    "Done": "Bookkeeping of the model: lets a run whose calls have all ended stop",
}

# action: what ran, and for each variable it writes and the code shows: the fields that are compared, its own ones or those
# of the record named before the dot. An action without any is "event only".
ACTIONS = {
    "Bind": ("The SDK's `setProvider` gives the domain its state manager (PR:167-186)", {"slot": "manager"}),
    "InitCheck": ("The SDK's init task asks the manager for its state (PR:257). Decides only where the task goes on", {}),
    "InitGuard": ("The manager's `getAndSet(true)` (SM:26)", {"mInited": "was"}),
    "Claim": ("The `compareAndSet` that starts a construction (DP:67), from up to three threads at once",
              {"st": "won, SawCell.cell"}),
    "LosingRead": ("The read of a start that did not get the claim (DP:85)", {"outcome": "shutdown"}),
    "ConstructEnd": ("`construct()` returned (DP:71). Only the thread itself knows the delegate then", {}),
    "ConstructThrow": ("`construct()` threw at DP:71, by itself or because the SDK interrupted it, and the class stored `Shutdown` (DP:72)",
                       {"st": "cell", "outcome": "StoreFailed.state"}),
    "StartDelegate": ("The class called the delegate's `initialize()` (DP:75, DP:99-103)", {}),
    "DelegateUp": ("That call returned (DP:75)", {}),
    "DelegateFails": ("That call threw, by itself or because the SDK interrupted it, and the class stored `Shutdown` (DP:76-78)",
                      {"st": "cell", "outcome": "StoreFailed.state"}),
    "Publish": ("The `compareAndSet` that publishes the delegate (DP:83)", {"st": "won, SawCell.cell", "outcome": "won"}),
    "TeardownStart": ("The start that failed or was overtaken called the delegate's `shutdown()` (DP:91)", {}),
    "TeardownEnd": ("That call returned or threw (DP:91-92)", {}),
    "StoreReady": ("The SDK's manager stored how the start ended (SM:31)", {"mState": "state"}),
    "StoreFailed": ("The same for a start that threw (SM:32-37, SM:41)", {"mState": "state"}),
    "ClearInited": ("The manager took its guard back (SM:38, SM:42). Read by reflection", {"mInited": "inited"}),
    "ReadyHandlers": ("The SDK ran the domain's `onProviderReady` handler (PR:259, API:524-549)", {}),
    "ShutdownSwap": ("The `getAndSet` of `shutdown()` (DP:114)", {"st": "was, SawCell.cell"}),
    "ShutdownDelegateStart": ("`shutdown()` called the delegate's (DP:115)", {}),
    "ShutdownDelegateEnd": ("That call returned or threw (DP:115)", {"sResult": "threw"}),
    "ShutdownReturn": ("`shutdown()` returned or threw (DP:119)", {"sResult": "threw"}),
    "Interrupt": ("`api.shutdown()` waited 3 s and interrupted the SDK's threads (PR:380-382): an `InterruptedException` in the blocked call", {}),
    "EvalState": ("The SDK's client read the manager's state (CL:184-187)", {"ev.mgr": "refused"}),
    "EvalHooks": ("`getProviderHooks` read the cell (CL:192, DP:128). The delegate's hook ran if and only if it was given",
                  {"ev.hooks": "hooks"}),
    "EvalAnswer": ("The client refused (CL:205-210), or the getter read the cell (DP:137)", {"ev.answer": "answer"}),
    "EvalDirect": ("A getter called on the instance read the cell (DP:137)", {"ev.answer": "answer"}),
    "EvalDelegate": ("The delegate's getter answered (DP:138): what the caller got", {"ev.answer": "answer"}),
    "Read": ("Each of the five methods that answer from the cell (DP:57, 108, 122, 128, 137)", {"seen": "ready"}),

    "CopyProps": ("Typesafe Config copied the system properties (CI:300-314)", {"copy": "pv"}),
    "PublishProps": ("It published the copy (CI:341), read back by reflection right after", {"snap.pv": "SawPublished.pv"}),
    "EnterCache": ("A load got the lock of the library's cache and asked for `load` (CF:259-261, CI:50-64)",
                   {"cacheLoad": "found", "result": "found", "rOutcome": "ReturnFromReload.ok"}),
    "ReadFile": ("The library parsed the application's file (CF:264); broken files really fail to parse",
                 {"parsed": "v, c", "rOutcome": "ReturnFromReload.ok"}),
    "ReadOverrides": ("The load took the published properties as overrides (CF:217)", {"over": "pv"}),
    "LastCheck": ("The last access to the cache before the result (CI:434-442): whether a newer copy had emptied it",
                  {"cacheLoad": "adopted"}),
    "PutAndLeave": ("The load put its result into the cache and returned it (CI:74-77)",
                    {"cacheLoad": "put", "result": "SawLoaded.cfg", "rOutcome": "ReturnFromReload.ok"}),
    "Install": ("`configRef.set` (HP:221)", {"cfg": "cfg, SawConfig.cfg"}),
    "StoreStateReady": ("`state.set(READY)` (HP:221)", {"pstate": "state, SawState.state"}),
    "StoreStateError": ("`state.set(ERROR)` after a load that threw (HP:220)", {"pstate": "state, SawState.state"}),
    "ReturnFromReload": ("The caller of `reload()` has its result (HP:222-223)", {}),
    "AbandonReload": ("The fiber of a `reload()` was interrupted during the load (HP:218-222), and its caller got the interruption", {}),
    "EvalPresent": ("The first read of `configRef` and `hasPath` (HP:98-100)", {"hev.answer": "present, SawAnswer.code"}),
    "EvalRead": ("The second read of `configRef` and the typed read of the flag (HP:65, 124)", {"hev.answer": "code, v"}),

    "AttachTake": ("The channel looked at its flag, and the delegate's `attach` did its `compareAndSet` or refused (DC:27-29, EP:57-64)",
                   {"attachment.ch": "result, SawAttachment.holder", "aLast": "result"}),
    "AttachMark": ("The channel set its flag (DC:30). Read by reflection right after", {"attached": "flag, SawFlag.flag", "aLast": "flag"}),
    "DetachClear": ("The channel's `getAndSet(false)` (DC:38-39): it went on to the delegate or not", {"attached": "was, SawFlag.flag"}),
    "DetachRelease": ("The delegate's `detach` (EP:69-71). Read by reflection before the channel's monitor is left",
                      {"attachment.ch": "holder"}),
    "DetachReturn": ("`detach()` returned (DC:40-42)", {}),
    "EmitRead": ("The SDK's `emit` read the attachment (EP:97-109)", {"em.to": "to"}),
    "CallbackStart": ("The emitter's thread called the channel's `onEvent` (EP:109-118)", {}),
}

# An observable variable that an "event only" action writes all the same, and why no field compares it.
BY_THE_EVENT = {("AbandonReload", "rOutcome"): "The record is written only if the fiber's exit is an interruption: its name is the value"}

# What an "event only" record compares although nothing that its action writes can be read.
STILL_COMPARED = {
    "InitCheck": "`state`, what the check read",
    "TeardownStart": "`calls`, but that is the test delegate's own count",
    "TeardownEnd": "`threw`",
    "ReadyHandlers": "`state` and `serves`, what the handler met",
    "ShutdownDelegateStart": "`calls`, but that is the test delegate's own count",
    "StartDelegate": "`mode`, but that is how the test's delegate was set",
    "Interrupt": "`thread`, whose call it ended",
    "ReturnFromReload": "`ok`, how the load of an earlier step ended",
    "CallbackStart": "`ch`, whose callback ran",
}

UNOBSERVABLE = [
    ("cPc sPc ev.pc rPc hev.pc aPc xPc em.pc", "Where a thread is. The classes keep no such field; the record that comes next shows it"),
    ("dPhase dStop", "How far the calls into the delegate are. The same"),
    ("dStartMode dStopMode", "How the test's delegate is set to behave: an input"),
    ("dShutdowns", "No code counts these calls. `calls` is compared, but the test's delegate does that counting"),
    ("interrupted", "The SDK interrupts its threads and keeps no note of it"),
    ("claimer overtaken startedLate readyRan ev.late since installers newestInstalled lastStore lastReturn hev.allowed detachedUpTo em.late",
     "History that an invariant needs. `base.tla` derives it from the steps"),
    ("attachNo aCalls xCalls attachment.n", "Numbers that tell the calls and attachments of one channel apart"),
    ("cacheLock monitor", "Who is inside a `synchronized` block: the JVM has no field for it"),
    ("snap.by cacheTok", "The identity of an object inside Typesafe Config (CI:58). `adopted` shows when two of them differed"),
]

FREE = re.compile(r"deferred-(hand-over|claims|contended)-|hocon-(reloads|contended)-|channel-(race|contended)-")

# What a trace that is held in place has to break in every accepted order. Those not named here break nothing.
BREAKS = {
    "hocon-key-removed-between-reads": {"NoMissingAsGeneral", "AnswerFromOneConfig"},
    "hocon-key-null-between-reads": {"NoMissingAsGeneral", "AnswerFromOneConfig"},
    "hocon-parent-scalar-between-reads": {"AnswerFromOneConfig"},
    "hocon-older-installed-last": {"ConfigNeverOlder"},
    "hocon-joins-running-load": {"ReloadSeesFileChange", "ReloadSeesPropertyChange"},
    "hocon-older-properties-last": {"ReloadSeesPropertyChange"},
    "hocon-error-after-success": {"LastReturnedSuccessIsReady"},
    "hocon-failure-stored-last": {"NoOlderFailureOverSuccess"},
    "deferred-second-registration-start-returns": {"ReadyImpliesServing", "ReadyHandlersOnlyWhenServing", "HooksMatchAnswer"},
    "deferred-second-registration-start-fails": {"ReadyImpliesServing", "ReadyHandlersOnlyWhenServing", "SettledReadyServes"},
    "deferred-flags-two-chains-start-returns": {"ReadyImpliesServing", "ReadyHandlersOnlyWhenServing"},
    "deferred-flags-two-chains-start-fails": {"ReadyImpliesServing", "ReadyHandlersOnlyWhenServing"},
    "deferred-shutdown-during-construct": {"NoInitAfterShutdown"},
    "deferred-shutdown-during-construct-start-fails": {"NoInitAfterShutdown", "OvertakenInitIsFatal"},
    "deferred-shutdown-during-construct-construct-fails": {"OvertakenInitIsFatal"},
    "deferred-shutdown-during-start-start-fails": {"OvertakenInitIsFatal"},
    "deferred-interrupted-construct": {"OvertakenInitIsFatal"},
    "deferred-interrupted-start": {"OvertakenInitIsFatal"},
    "channel-event-outlives-detach": {"NoEventAfterDetach"},
}
# These end in the middle of a call into the instance, which no other trace may do.
OPEN = {"deferred-start-waits-for-shutdown", "deferred-teardown-blocks"}

# Scenario or ledger row: the traces that reach its trigger path, and what happens in them.
PATHS = [
    ("Scenario 1", ["hocon-key-removed-between-reads", "hocon-key-null-between-reads", "hocon-parent-scalar-between-reads",
                    "hocon-key-retyped-between-reads"],
     "An evaluation is held between its two reads while a `reload()` installs another config. The last one is the harmless case"),
    ("Scenario 2", ["hocon-older-installed-last", "hocon-joins-running-load", "hocon-older-properties-last",
                    "hocon-error-after-success", "hocon-failure-stored-last"],
     "Two `reload()`s overlap at each of the steps that D-3 to D-6 are about"),
    ("Scenario 3", ["deferred-second-registration-start-returns", "deferred-second-registration-start-fails",
                    "deferred-late-registration", "deferred-late-domain"],
     "A second registration during the construction, and after it, where it is harmless"),
    ("Scenario 4", ["deferred-shutdown-first", "deferred-shutdown-during-construct", "deferred-shutdown-during-start",
                    "deferred-shutdown-before-publish", "deferred-shutdown-after-publish", "deferred-evaluation-in-delegate",
                    "deferred-start-waits-for-shutdown", "deferred-teardown-blocks"],
     "`shutdown()` at every step of a start and during an evaluation (MC-14), and calls that block"),
    ("Scenario 5", ["channel-event-outlives-detach", "channel-one-wins", "channel-attached-again"],
     "An event that is under way when `detach()` returns; two channels that attach at once (MC-17)"),
    ("D-1", ["hocon-key-removed-between-reads", "hocon-key-null-between-reads"], "The evaluation answers GENERAL"),
    ("D-2", ["hocon-parent-scalar-between-reads"], "It answers TYPE_MISMATCH, which neither config gives"),
    ("D-3", ["hocon-older-installed-last"], "Both `reload()`s succeed, version 2 is served, and then version 1"),
    ("D-4", ["hocon-joins-running-load"], "The second `reload()` succeeds with the old file and the old override"),
    ("D-5", ["hocon-older-properties-last"], "The second `reload()` succeeds with the old override"),
    ("D-6", ["hocon-error-after-success", "hocon-failure-stored-last"],
     "`getState` is ERROR although a `reload()` has succeeded. In the first trace that one returns last, and the other one "
     "failed on a newer file. In the second the file was repaired and loaded before the older failure stored ERROR"),
    ("D-7", ["deferred-second-registration-start-returns", "deferred-second-registration-start-fails",
             "deferred-flags-two-chains-start-returns", "deferred-flags-two-chains-start-fails"],
     "The second domain is READY and its handlers run while the instance does not serve. In the first trace the delegate also "
     "answers without its hooks (MC-8), and in the second READY stays after the start has failed. The last two are the same under "
     "`FeatureFlags`"),
    ("D-8", ["deferred-start-waits-for-shutdown"], "`shutdown()` has returned, nobody has told the delegate, and `initialize()` does not end"),
    ("D-9", ["deferred-shutdown-during-construct"], "The delegate's `initialize()` begins after `shutdown()` has returned"),
    ("D-10", ["deferred-shutdown-during-construct-construct-fails", "deferred-shutdown-during-start-start-fails",
              "deferred-interrupted-construct", "deferred-interrupted-start"],
     "The overtaken `initialize()` ends with the failure of `construct()` or of the delegate, and in the last two with the "
     "SDK's real interrupt"),
    ("D-11", ["deferred-teardown-blocks"], "The start has failed and the delegate's `shutdown()` blocks: the SDK still says NOT_READY"),
    ("D-12", ["channel-event-outlives-detach"], "`onEvent` begins after `detach()` has returned"),
]

# ---- the spec -------------------------------------------------------------------------------------------------------------

RECORDS = ("ev", "hev", "em")  # variables whose fields are told apart


def spec_text(module):
    with open(f"{tlc.SPEC}/{module}.tla") as f:
        return re.sub(r"\\\*.*", "", f.read())


def spec_actions():
    """Every action of the spec, with the variables it writes."""
    found = {"Done": set()}
    for module in ("Deferred", "Hocon", "Channel"):
        for name, body in re.findall(r"^(\w+)(?:\([^)]*\))? ==\n((?:[ \t]+.*\n|\n(?=[ \t]))+)", spec_text(module), re.M):
            if not re.match(r"\s*/\\ In(?:Deferred|Hocon|Channel)\b", body):
                continue
            writes = set(re.findall(r"\b(\w+)' = ", body))
            for v in writes & set(RECORDS):
                writes = writes - {v} | {f"{v}.{f}" for f in re.findall(r"!(?:\[\w+\])?\.(\w+) = ", body)}
            if "snap" in writes:
                writes = writes - {"snap"} | {"snap.by", "snap.pv"}
            if "attachment" in writes:
                writes = writes - {"attachment"} | {"attachment.ch", "attachment.n"}
            found[name] = writes
    return found


def compared_fields():
    """event: the fields that Trace.tla compares, from its operator Shown."""
    shown = re.search(r"^Shown ==\n(.*?)\n\n", spec_text("Trace"), re.M | re.S)[1]
    return {event: set(re.findall(r"\w+", fields)) for event, fields in re.findall(r'"(\w+)" :> \{([^}]*)\}', shown)}


def places(action):
    """The (event, field) pairs that compare what the action writes."""
    names = [n for where in ACTIONS[action][1].values() for n in where.split(", ")]
    return {tuple(n.split(".")) if "." in n else (action, n) for n in names}


def check_audit(actions, fields):
    """The tables above fit the spec."""
    wrong = []
    if set(actions) != set(ACTIONS) | set(EXCLUDED):
        wrong.append(f"actions of the spec and of the audit differ: {sorted(set(actions) ^ (set(ACTIONS) | set(EXCLUDED)))}")
    hidden = {v for names, _ in UNOBSERVABLE for v in names.split()}
    for a in sorted(set(actions) & set(ACTIONS)):
        shown = {v for v in actions[a] - hidden if (a, v) not in BY_THE_EVENT}
        if shown != set(ACTIONS[a][1]):
            wrong.append(f"{a} writes {sorted(shown)}, and the audit says where {sorted(ACTIONS[a][1])} are compared")
        wrong += [f"{a}: Trace.tla does not compare {event}.{f}" for event, f in places(a) if f not in fields.get(event, ())]
    if wrong:
        sys.exit("the audit in coverage.py does not fit the spec:\n  " + "\n  ".join(wrong))


# ---- the traces -----------------------------------------------------------------------------------------------------------

class Trace:
    def __init__(self, path):
        self.name = os.path.basename(path).removesuffix(".ndjson")
        self.path, self.free = path, bool(FREE.match(os.path.basename(path)))
        with open(path) as f:
            self.records = [r for r in map(json.loads, f) if r["tag"] == "trace"]
        self.events = {r["event"] for r in self.records}
        pairs = [a["start"] <= b["end"] and b["start"] <= a["end"]
                 for a, b in itertools.combinations(self.records, 2) if a["tid"] != b["tid"]]
        self.overlap = sum(pairs) / max(len(pairs), 1)
        self.lost = sum(r.get("won") is False or r.get("result") == "refused" for r in self.records)

    def values(self, event):
        """(field, value) of what the event's records say, without versions and configs."""
        return {(f, v) for r in self.records if r["event"] == event for f, v in r.items()
                if f not in ("tag", "event", "tid", "start", "end", "ns") and isinstance(v, (bool, str))}


def examples(action, traces):
    """At most three traces that together show most of what the action's records can say. Held ones first."""
    left, chosen = sorted(traces, key=lambda t: (t.free, t.name)), []
    wanted = set().union(*(t.values(action) for t in traces))
    while left and len(chosen) < 3 and (wanted or not chosen):
        best = max(left, key=lambda t: len(t.values(action) & wanted))
        if chosen and not best.values(action) & wanted:
            break
        chosen.append(best)
        left.remove(best)
        wanted -= best.values(action)
    return chosen


def link(name):
    return f"`traces/{name}.ndjson`"


def said(action, traces, fields):
    """The fields that the action's records have, with the values that the traces show."""
    seen = collections.defaultdict(set)
    for t in traces:
        for f, v in t.values(action):
            seen[f].add(str(v).lower() if isinstance(v, bool) else v)
    return ", ".join(f"`{f}`" + (f" ({', '.join(sorted(seen[f]))})" if seen[f] and f not in ("domain", "ch", "thread", "to", "holder") else "")
                     for f in sorted(fields[action]))


def main():
    folder = sys.argv[1] if len(sys.argv) > 1 else f"{tlc.OUT}/out/traces"
    actions, fields = spec_actions(), compared_fields()
    check_audit(actions, fields)
    traces = [Trace(p) for p in sorted(glob.glob(f"{folder}/*.ndjson"))]
    if not traces:
        sys.exit(f"no traces in {folder}")

    verdict = dict(zip([t.name for t in traces], tlc.each(tlc.check, [t.path for t in traces])))
    is_open = {name for name, v in verdict.items() if v.open}

    problems = [f"{name}: {v.message}" for name, v in verdict.items() if not v.accepted]
    for t in traces:
        if not t.free and verdict[t.name].broken != BREAKS.get(t.name, set()):
            problems.append(f"{t.name} breaks {sorted(verdict[t.name].broken)}, and not {sorted(BREAKS.get(t.name, set()))}")
    if is_open != OPEN:
        problems.append(f"traces that end inside a call: {sorted(is_open)}, and not {sorted(OPEN)}")
    problems += [f"{name} is missing" for name in sorted((set(BREAKS) | OPEN | {n for _, names, _ in PATHS for n in names}) - set(verdict))]

    good = [t for t in traces if verdict[t.name].accepted]
    rows, count = [], collections.Counter()
    for a in ACTIONS:
        what, compared = ACTIONS[a]
        needs = {a} | {event for event, _ in places(a)}
        showing = [t for t in good if needs <= t.events]
        status = "not covered" if not showing else "covered" if compared else "event only"
        count[status] += 1
        if not showing:
            rows.append(f"| {a} | not covered | | No accepted trace has {', '.join(sorted(needs))} |")
            continue
        looks = ", ".join(sorted(f"`{e}.{f}`" for e, f in places(a) if e != a))
        if compared:
            notes = "Compared: " + "; and ".join(filter(None, [said(a, showing, fields), looks]))
        else:
            notes = f"Writes only {', '.join(f'`{v}`' for v in sorted(actions[a]))}"
            notes += f". Compared all the same: {STILL_COMPARED[a]}" if a in STILL_COMPARED else ""
            notes += "".join(f". {why}" for (b, _), why in BY_THE_EVENT.items() if b == a)
        where = ", ".join(link(t.name) for t in examples(a, showing))
        rows.append(f"| {a} | {status} | {what}. {notes} ({where}; {len(showing)} trace{'s'[:len(showing) > 1]}) | |")
    rows += [f"| {a} | excluded | | {why} |" for a, why in EXCLUDED.items()]

    total, covered = len(ACTIONS), count["covered"] + count["event only"]
    first = f"Real coverage: {covered}/{total} ({100 * covered / total:.1f}%)"
    if count["event only"]:
        first += f"; {count['covered']}/{total} without event-only actions"
    if covered < 0.9 * total:
        first += " - below the 90% target"

    def shows(names):
        out = []
        for n in names:
            if n not in verdict:
                continue
            broken = sorted(verdict[n].broken)
            out.append(link(n) + (f" breaks {', '.join(f'`{b}`' for b in broken)}" if broken else "")
                       + (" ends inside the call (`EveryCallEnded`)" if n in is_open else ""))
        return "; ".join(out)

    doc = [first, "", *PREFACE.format(traces=len(traces), accepted=len(good), records=sum(len(t.records) for t in traces)).splitlines(), "",
           "## Actions", "", "| Action | Status | Driven and observed by | Reason if not covered |", "|---|---|---|---|", *rows, "",
           "## Unobservable Fields", "", "| Field | Why it has no code counterpart |", "|---|---|",
           *(f"| {', '.join(f'`{n}`' for n in names.split())} | {why} |" for names, why in UNOBSERVABLE), "",
           "## Bug-Relevant Paths", "", *PATHS_PREFACE.splitlines(), "",
           "| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |", "|---|---|---|",
           *(f"| {row} | {what}. {shows(names)} | |" for row, names, what in PATHS), "",
           "## Overlap", "", *OVERLAP_PREFACE.splitlines(), "",
           "| Trace | Overlapping pairs | Records | Lost `compareAndSet`s | States | Breaks |", "|---|---|---|---|---|---|"]
    for t in sorted((t for t in good if t.free), key=lambda t: -t.overlap):
        v = verdict[t.name]
        broken = [f"`{b}`" for b in sorted(v.broken)] + [f"`{b}` in some orders" for b in sorted(v.sometimes)]
        doc.append(f"| `{t.name}` | {100 * t.overlap:.1f}% | {len(t.records)} | {t.lost} | {v.states} | {', '.join(broken)} |")
    os.makedirs(f"{tlc.OUT}/out", exist_ok=True)
    with open(f"{tlc.OUT}/out/trace-coverage.md", "w") as f:
        f.write("\n".join(doc) + "\n")

    print(first)
    print(f"{len(good)} of {len(traces)} traces accepted")
    for component in ("deferred", "hocon", "channel"):
        most = max((t for t in good if t.name.startswith(component)), key=lambda t: t.overlap, default=None)
        if most:
            print(f"{component}: {100 * most.overlap:.1f}% of the pairs of records overlap in {most.name}"
                  + (" - below the 20% target" if most.overlap < 0.2 else ""))
    for p in problems:
        print(f"PROBLEM {p}")
    return 1 if problems else 0


PREFACE = """\
Written by `harness/coverage.py` from {traces} recorded runs with {records} records, {accepted} of them accepted by `spec/Trace.tla` from the
first record to the last. Only accepted runs count.

- **covered**: the action's own code ran, and every variable it writes that the code shows was read there and compared.
- **event only**: everything it writes is in the list of unobservable fields below, so its real event alone covers it. Some of
  these records carry a reading all the same, and `Trace.tla` compares that too; the table says which.
- `configRef.set`, `state.set` and the channel's `attached.set(true)` are recorded with the value that `set` was given: read
  back, the cell may already hold another thread's. A look (`Saw...`) reads the cell right after.
- `EvalState` compares whether the client refused, which tells `NOT_READY` and `FATAL` from the rest; `EvalAnswer` tells those
  two apart. `READY` and `ERROR` are not told apart, because the client treats them alike.
- The delegate, `construct()`, the emitter and the READY handlers stand in for the user's and the vendor's code. They cover
  nothing themselves. Their failures are exceptions that reach the class at its own call of them.

Short names of files are those of `spec/instrumentation-spec.md`: DP `DeferredProvider.scala`, HP `HoconProvider.scala`, DC
`DelegateEventChannel.scala`, at f5621196; SM, PR, API, CL, EP the SDK's `FeatureProviderStateManager`, `ProviderRepository`,
`OpenFeatureAPI`, `OpenFeatureClient`, `EventProvider`, 1.23.0; CF, CI Typesafe Config's `ConfigFactory` and `ConfigImpl`, 1.4.10."""

PATHS_PREFACE = """\
Every trace named here is held in place with latches or gates, so it takes the same path each time. "Breaks" means in every
order of the records that `Trace.tla` accepts, and `coverage.py` fails if that changes. D-13 to D-19 are `CR` rows and not in the
model."""

OVERLAP_PREFACE = """\
The runs in which the threads are not held. The target is that 20% of the pairs of records of different logical threads
overlap. The `contended` runs are for that: nothing but threads that begin at the same reading of the clock, after the JVM has
compiled the code. The others also show what comes before and after, which cannot overlap. A lost `compareAndSet` is a `Claim` or
`Publish` that failed, or an `attach()` that was refused. What these runs break differs from one recording to the next."""


if __name__ == "__main__":
    sys.exit(main())
