#!/usr/bin/env python3
"""Replays the traces against spec/Trace.tla and counts what they cover.

    audit.py            replay every trace, check that each run breaks the property it is there for,
                        and write ../out/trace-coverage.md and ../out/audit.json (what every trace is and breaks)
    audit.py falsify    change one value of every kind of record, or leave the record out if it has none, and see that
                        TLC rejects the changed trace
    audit.py one FILE   replay one trace and print what TLC says about it

The traces are those in ../out/traces, or in $TRACES; with $TRACES set nothing is written, and rows without a trace are no
problem. The exit code is 0 only if everything is as expected.
Needs java, and $TLA_JARS: the folder with tla2tools.jar and CommunityModules-deps.jar.
"""
import concurrent.futures
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

HARNESS = Path(__file__).resolve().parent
SPEC = HARNESS.parent / "spec"
OUT = HARNESS.parent / "out"
ELSEWHERE = "TRACES" in os.environ
TRACES = Path(os.environ.get("TRACES", HARNESS.parent / "out" / "traces")).resolve()
WORKERS = 8
TIMEOUT = 300

# What the code is known or suspected to break (spec/base.tla, "Scenario properties").
PROPERTIES = """
    HandlerRemovedOnce LatchIsolation NeverReadyAfterShutdown OvertakenInitThrows NoFalseReady NoRejectedExecution
    NoClosedClientError WaitReleasedByShutdown NoCrossLifecycle NoCrossEvent CycleIsolation RetryNotSilent
    NoEventAfterShutdown NoDeliveryAfterShutdown SdkStateFollows ChangeNotBeforeReady EveryServedChangeAnnounced
    RecoveryHonest EvaluationAnswer TrackNotLost TrackDocumentedError NoStuckClose
""".split()

# Row of the brief or of the ledger: the traces that reach its trigger path, and the properties they have to break.
# StalenessHonest is about elapsed time, which a trace does not order: overdue_ticks() shows it from the clock readings.
ROWS = [
    ("Scenario 1", ["shutdown_during_wait", "shutdown_before_handle", "retry_loses_to_shutdown"],
     ["OvertakenInitThrows", "NoFalseReady"]),
    ("Scenario 2", ["cycles_meet_in_isvalid", "old_shutdown_releases_latch"], ["CycleIsolation"]),
    ("Scenario 3", ["interrupted_start", "owner_closes_client"], ["RetryNotSilent", "NoFalseReady"]),
    ("Scenario 4", ["change_after_shutdown", "stale_after_shutdown"], ["NoEventAfterShutdown"]),
    ("Scenario 5", ["revision_returns", "no_change_announced"], ["EveryServedChangeAnnounced"]),
    ("Scenario 6", ["page_keeps_ready", "old_datafile_at_start"], ["StalenessHonest"]),
    ("Scenario 7", ["second_shutdown_stuck"], ["NoStuckClose"]),
    ("D-1", ["revision_returns"], ["EveryServedChangeAnnounced"]),
    ("D-2", ["page_keeps_ready"], ["StalenessHonest"]),
    ("D-2, recovery", ["page_ends_stale"], ["RecoveryHonest"]),
    ("D-3", ["shutdown_during_wait", "abort_removes_handler", "shutdown_before_handle", "retry_loses_to_shutdown"],
     ["OvertakenInitThrows", "NoFalseReady"]),
    ("D-4", ["shutdown_before_schedule"], ["NoRejectedExecution"]),
    ("D-5", ["shutdown_before_isvalid"], ["NoClosedClientError"]),
    ("D-6", ["ready_after_shutdown", "ready_after_shutdown_caller"], ["NeverReadyAfterShutdown"]),
    ("D-7", ["interrupted_start", "owner_closes_client"], ["RetryNotSilent", "NoFalseReady"]),
    ("D-8", ["stale_after_shutdown", "recovery_after_shutdown"], ["NoEventAfterShutdown"]),
    ("D-9", ["change_after_shutdown"], ["NoEventAfterShutdown"]),
    ("D-10", ["delivery_after_shutdown"], ["NoDeliveryAfterShutdown"]),
    ("D-11", ["deliveries_out_of_order"], ["SdkStateFollows"]),
    ("D-12", ["cycles_meet_in_isvalid", "old_call_overwrites_handle"], ["CycleIsolation"]),
    ("D-13", ["old_shutdown_releases_latch", "old_shutdown_removes_handler", "old_shutdown_stores_not_ready"],
     ["CycleIsolation"]),
    ("D-14", ["old_handler_in_new_cycle"], ["NoCrossEvent"]),
    ("D-16", ["shutdown_during_isvalid"], ["WaitReleasedByShutdown"]),
    ("D-17, lost conversion", ["conversion_lost"], ["TrackNotLost"]),
    ("D-17, raw exception", ["track_on_closed_client"], ["TrackDocumentedError"]),
    ("D-18", ["evaluation_on_closed_client"], ["EvaluationAnswer"]),
    ("D-19", ["second_shutdown_stuck"], ["NoStuckClose"]),
    ("D-24", ["old_datafile_at_start"], ["StalenessHonest"]),
    ("D-31", ["change_before_ready"], ["ChangeNotBeforeReady"]),
    ("Found by the model: a handler opens the next cycle's latch", ["old_call_takes_new_latch"], ["LatchIsolation"]),
    ("Found by the model: no later change is announced", ["no_change_announced", "interrupted_twice"],
     ["EveryServedChangeAnnounced"]),
    ("Found by the model: a handler is never removed", ["handler_never_removed", "two_handlers"],
     ["HandlerRemovedOnce"]),
]

EXCLUDED = {"DeadlinePasses": "The passing of `staleAfter`; no code counterpart. `Trace.tla` takes it in a silent step"}
UNREACHABLE = {
    "FailInitializeStopWatchdogShut":
        "The code cannot get there. A watchdog exists only after P:203, and every call of `failInitialize` (P:150, "
        "P:184, P:210) comes before that line in the same `initialize()`. An earlier cycle leaves no watchdog either: "
        "only a factory-built provider has one, and it is single-use. Tried: a whole `shutdown()` before every step of "
        "`initialize()` and `failInitialize` (`traces/sweep_*.ndjson`), retries after failures; two exhaustive runs of "
        "the model did not reach it either",
}
# The SDK leaves no room for a look here; the next record of the same thread shows these fields.
SEEN_LATER = {"SdkBlockingTimeout": "configLatch", "SetConfigProject": "projectConfig"}
# `closed` and `latchOpen` are compared as subsets, so the record itself has to show the part or the latch of its step.
CLOSES = {
    "CloseEventProcessorStopped": "eventProcessor", "CloseEventProcessorTimeout": "eventProcessor",
    "CloseEventHandler": "eventHandler", "CloseConfigManager": "configManager",
    "CloseEventExecutor": "eventExecutor", "CloseCmabClient": "cmabClient", "OwnerClosesClient": "configManager",
}
DRIVEN_BY = {
    "init": "real `initialize()`, called by the Java SDK",
    "down": "real `shutdown()`, called by the Java SDK, the scope's finalizer or the test",
    "poller": "the SDK's polling thread against WireMock",
    "watchdog": "the provider's own scheduled executor",
    "pool": "the SDK's emitter pool",
    "eval": "real evaluation of a flag",
    "track": "real `track()`",
    "consumer": "the consumer thread of the SDK's `BatchEventProcessor`",
    "test": "the test closes the real client, as its owner would",
}
UNOBSERVABLE = [
    ("`cycle`, `removals`, `announced`, `usableSinceStale`, `alarms`, `iCycle`, `iAfterDown`, `iDownAfterLook`, "
     "`dCycle`", "History that only the invariants use"),
    ("`reallyOverdue`, `clockAhead`, `kReallyOverdue`",
     "What the staleness clock ought to say. The code has only the clock itself (`overdue`, compared)"),
    ("Program counters (`ipc`, `dpc`, ...)", "The position in the code; the names of the events stand for them"),
    ("`pool`", "The SDK's emitter pool has no queue to look into. An event is compared when it leaves (`Deliver`)"),
    ("`queued` and `lost` in `tResult`",
     "The model's judgement of a conversion. What the code shows, `eventQueue` and `consumer`, is compared"),
]


# ---------------------------------------------------------------- traces and TLC

def library():
    folder = os.environ.get("TLA_JARS")
    if not folder:
        sys.exit("audit.py: set TLA_JARS to the folder with tla2tools.jar and CommunityModules-deps.jar")
    return os.pathsep.join(str(Path(folder) / jar) for jar in ("tla2tools.jar", "CommunityModules-deps.jar"))


def load(path):
    return [json.loads(line) for line in path.read_text().splitlines()]


def records(lines):
    return [r for r in lines if r["tag"] == "trace"]


def last_time(record):
    return record.get("read", record["end"])


class Tlc:
    """Runs Trace.tla with one more invariant, which prints the properties that are broken where a trace ends."""

    def __init__(self, directory):
        self.directory = Path(directory)
        self.classpath = library()
        broken = " \\cup\n    ".join(f'(IF {p} THEN {{}} ELSE {{"{p}"}})' for p in PROPERTIES)
        (self.directory / "Audit.tla").write_text(
            "---- MODULE Audit ----\nEXTENDS Trace\n"
            f"Broken ==\n    {broken}\n"
            'AtTheEnd == ThreadsWithEvents = {} => PrintT(<<"BROKEN", Broken>>)\n====\n')
        (self.directory / "Audit.cfg").write_text((SPEC / "Trace.cfg").read_text() + "\nINVARIANT AtTheEnd\n")

    def run(self, trace):
        """What TLC says about the trace in this file."""
        with tempfile.TemporaryDirectory(dir=self.directory) as states:
            command = ["java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", f"-DTLA-Library={SPEC}", "-cp",
                       self.classpath, "tlc2.TLC", "-noTE", "-metadir", states, "-config", "Audit.cfg", "Audit.tla"]
            try:
                done = subprocess.run(command, cwd=self.directory, env={**os.environ, "JSON": str(trace)},
                                      capture_output=True, text=True, timeout=TIMEOUT)
            except subprocess.TimeoutExpired:
                return f"audit.py: no answer from TLC within {TIMEOUT} s"
            return done.stdout + done.stderr

    def replay(self, trace):
        """Whether the trace is accepted, and which properties are broken in every order that fits it."""
        said = self.run(trace)
        ends = [set(re.findall(r'"(\w+)"', found)) for found in re.findall(r'<<\s*"BROKEN",\s*\{([^}]*)\}', said)]
        if "Model checking completed. No error has been found." in said and ends:
            return True, set.intersection(*ends), ""
        why = re.search(r"TRACE (REJECTED|REFUSED)[\s\S]{0,600}", said) or re.search(r"Error: [\s\S]{0,600}", said)
        return False, set(), why.group(0) if why else said[-1500:]

    def replay_lines(self, name, lines):
        """The same for lines that are in no file yet."""
        path = self.directory / f"{name}.ndjson"
        path.write_text("".join(json.dumps(line) + "\n" for line in lines))
        return self.replay(path)


def in_parallel(work, items):
    with concurrent.futures.ThreadPoolExecutor(WORKERS) as pool:
        return list(pool.map(work, items))


# ---------------------------------------------------------------- the model

def strip_comments(text):
    return re.sub(r"\\\*[^\n]*", "", re.sub(r"\(\*[\s\S]*?\*\)", "", text))


def schema():
    """Event -> (whose, args, state fields), from Trace.tla."""
    text = strip_comments((SPEC / "Trace.tla").read_text())
    names = lambda braces: re.findall(r'"(\w+)"', braces)
    found = {}
    for who, events, args, state in re.findall(
            r'Group\(\s*"(\w+)",\s*\{([^}]*)\},\s*\{([^}]*)\},\s*(\{[^}]*\}|Clock)\s*\)', text):
        for event in names(events):
            found[event] = (who, names(args), ["overdue"] if state == "Clock" else names(state))
    return found


def actions():
    """Every action that Next of base.tla can take."""
    text = strip_comments((SPEC / "base.tla").read_text())
    parts = re.split(r"^(\w+)(?:\([^)\n]*\))? ==", text, flags=re.M)
    bodies = dict(zip(parts[1::2], parts[2::2]))

    def expand(name):
        body = bodies[name].split("\n---")[0]
        if "UNCHANGED" in body or "'" in body:
            return {name}
        return set().union(*(expand(n) for n in re.findall(r"\b[A-Z]\w+\b", body) if n in bodies and n != name))

    return expand("Next")


# ---------------------------------------------------------------- what the records show by themselves

def overdue_ticks(lines):
    """How long, in ms, after the last usable answer of the service a tick still found the clock in time, over the
    longest it may: more than 0 breaks StalenessHonest."""
    stale_after = int(lines[0].get("staleAfterNanos", 0))
    usable, worst = None, None
    for r in sorted(records(lines), key=lambda r: int(r["startNanos"])):
        if r["event"] == "ExecuteUsable" or r["event"] == "ExecuteNotModified" and not r["args"]["rejectedStored"]:
            usable = int(r["endNanos"])
        elif r["event"] == "TickReadClock" and not r["args"]["overdue"] and usable is not None:
            over = int(r["startNanos"]) - usable - stale_after
            worst = over if worst is None else max(worst, over)
    return None if worst is None else worst / 1e6


def overlap(lines):
    """The share of the pairs of records of different threads whose intervals overlap, and their number."""
    log = records(lines)
    pairs = [(a, b) for n, a in enumerate(log) for b in log[:n] if a["tid"] != b["tid"]]
    meeting = sum(a["start"] <= b["end"] and b["start"] <= a["end"] for a, b in pairs)
    return meeting / len(pairs) if pairs else 0.0, meeting


def lost_races(lines):
    return sum(r.get("args", {}).get("won") is False for r in records(lines))


def shows_what_it_wrote(record, following, state):
    """Whether the record, or for SEEN_LATER the thread's next ones, shows what the step wrote."""
    event = record["event"]
    if event in SEEN_LATER:
        return any(SEEN_LATER[event] in r.get("state", {}) for r in following[:2])
    if event in CLOSES and CLOSES[event] not in record["state"]["closed"]:
        return False
    if "latchOpen" in state and record["args"]["latch"] not in record["state"]["latchOpen"]:
        return False
    return set(state) <= set(record.get("state", {})) or state == ["overdue"]


# ---------------------------------------------------------------- the audit

def audit():
    paths = sorted(TRACES.glob("*.ndjson"))
    if not paths:
        sys.exit(f"audit.py: no traces in {TRACES}; run run.sh first")
    lines = {p.stem: load(p) for p in paths}
    complaints = []

    with tempfile.TemporaryDirectory() as directory:
        tlc = Tlc(directory)
        # A copy that ends where the scenario saw the property broken, for those that a later step repairs.
        cuts = []
        for name, trace in lines.items():
            end = max(last_time(r) for r in records(trace))
            for mark in (l for l in trace if l["tag"] == "shows" and l["until"] < end):
                cut = [trace[0]] + [r for r in records(trace) if last_time(r) <= mark["until"]]
                cuts.append((name, mark["property"], cut))
        jobs = [(tlc.replay, (path,)) for path in paths] + \
               [(tlc.replay_lines, (f"{name}-{prop}", cut)) for name, prop, cut in cuts]
        results = in_parallel(lambda job: job[0](*job[1]), jobs)

    accepted, broken = set(), {}
    for path, (fine, properties, why) in zip(paths, results):
        broken[path.stem] = properties
        if fine:
            accepted.add(path.stem)
        else:
            complaints.append(f"{path.name} is not accepted: {why}")
    for (name, prop, _), (fine, properties, why) in zip(cuts, results[len(paths):]):
        if fine and prop in properties:
            broken[name] = broken[name] | {prop}
        else:
            complaints.append(f"{name}: the copy for {prop} " + ("does not break it" if fine else f"fails: {why}"))
    for name, trace in lines.items():
        if (overdue_ticks(trace) or 0) > 0:
            broken[name] = broken[name] | {"StalenessHonest"}
        for mark in (l for l in trace if l["tag"] == "shows"):
            if mark["property"] not in broken[name]:
                complaints.append(f"{name} does not break {mark['property']} in every order that fits its records")

    known, model = schema(), actions()
    events = set(known) - {"Observe"}
    if events | set(EXCLUDED) != model:
        complaints.append(f"Trace.tla and base.tla differ in {sorted((events | set(EXCLUDED)) ^ model)}")

    seen = {event: [] for event in model}
    for name in sorted(accepted, key=lambda n: (len(lines[n]), n)):
        threads = {}
        for r in records(lines[name]):
            threads.setdefault(r["tid"], []).append(r)
        for log in threads.values():
            for n, r in enumerate(log):
                if r["event"] in seen and name not in seen[r["event"]] and \
                        shows_what_it_wrote(r, log[n + 1:], known[r["event"]][2]):
                    seen[r["event"]].append(name)

    status = {}
    for event in model:
        compares = event in SEEN_LATER or event in known and (known[event][1] or known[event][2])
        status[event] = "excluded" if event in EXCLUDED else "not covered" if not seen[event] \
            else "covered" if compares else "event only"
        if status[event] == "not covered" and event not in UNREACHABLE and not ELSEWHERE:
            complaints.append(f"no accepted trace covers {event}")

    rows = []
    for row, names, properties in ROWS:
        missing = [n for n in names if n not in accepted]
        unbroken = [f"{p} in {n}" for n in names if n in accepted for p in properties if p not in broken[n]]
        if (missing or unbroken) and not ELSEWHERE:
            complaints.append(f"{row}: not accepted: {missing}, not broken: {unbroken}")
        rows.append((row, names, properties, missing, unbroken))

    if not ELSEWHERE:
        report(lines, accepted, known, status, seen, rows)
        (OUT / "audit.json").write_text(json.dumps({name: {
            "accepted": name in accepted, "records": len(records(trace)),
            "threads": len({r["tid"] for r in records(trace)}), "breaks": sorted(broken[name]),
            "overlappingPairs": round(overlap(trace)[0], 3), "lostCas": lost_races(trace), "note": trace[0]["note"],
        } for name, trace in lines.items()}, indent=1) + "\n")
    print(f"{len(accepted)} of {len(paths)} traces accepted, {sum(len(records(l)) for l in lines.values())} records; "
          f"{len(cuts)} cut copies checked")
    if not ELSEWHERE:
        print((OUT / "trace-coverage.md").read_text().splitlines()[0])
    for complaint in complaints:
        print("PROBLEM:", complaint)
    return 1 if complaints else 0


def report(lines, accepted, known, status, seen, rows):
    count = lambda *wanted: sum(s in wanted for s in status.values())
    total = len(status) - count("excluded")
    reached = count("covered", "event only")
    percent = 100 * reached / total
    first = f"Real coverage: {reached}/{total} ({percent:.1f}%)"
    if count("event only"):
        first += f"; {count('covered')}/{total} without event-only actions"
    if percent < 90:
        first += " - below the 90% target"

    out = [first, "",
           f"Counted by `harness/audit.py` from the {len(accepted)} traces in `traces/` that `spec/Trace.tla` accepts "
           "from the first record to the last. P is `OptimizelyFeatureProvider.scala` at the commit in `patches/BASE`.",
           "", "## Actions", "",
           "| Action | Status | Driven and observed by | Reason if not covered |", "|---|---|---|---|"]
    order = sorted(status, key=lambda e: (list(DRIVEN_BY).index(known[e][0]) if e in known else 99, e))
    for event in order:
        if event in EXCLUDED:
            out.append(f"| {event} | excluded | | {EXCLUDED[event]} |")
            continue
        if not seen[event]:
            out.append(f"| {event} | not covered | | {UNREACHABLE.get(event, 'No accepted trace has it')} |")
            continue
        who, args, state = known[event]
        fields = [f"`{f}`" for f in args + state]
        compared = "compares " + ", ".join(fields) if fields else \
            f"`{SEEN_LATER[event]}` is compared at the thread's next record" if event in SEEN_LATER else \
            "it writes nothing that can be read"
        more = f" and {len(seen[event]) - 1} more" if len(seen[event]) > 1 else ""
        out.append(f"| {event} | {status[event]} | {DRIVEN_BY[who]}; {compared} "
                   f"(`traces/{seen[event][0]}.ndjson`{more}) | |")

    out += ["", "## Unobservable Fields", "", "| Field | Why it has no code counterpart |", "|---|---|"]
    out += [f"| {field} | {why} |" for field, why in UNOBSERVABLE]

    out += ["", "## Bug-Relevant Paths", "",
            "Every trace here breaks the property in every order of its steps that fits the clock readings.", "",
            "| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |", "|---|---|---|"]
    for row, names, properties, missing, unbroken in rows:
        reached = ", ".join(f"`traces/{n}.ndjson`" for n in names if n not in missing)
        breaks = " (breaks " + ", ".join(f"`{p}`" for p in properties) + ")" if reached else ""
        problem = "; ".join([f"not accepted: {n}" for n in missing] + [f"does not break {u}" for u in unbroken])
        out.append(f"| {row} | {reached}{breaks} | {problem} |")

    shares = sorted(((*overlap(lines[n]), n) for n in accepted), reverse=True)
    lost = sum(lost_races(lines[n]) for n in accepted)
    ticks = [(n, overdue_ticks(lines[n])) for n in ("page_keeps_ready", "old_datafile_at_start") if n in accepted]
    out += ["", "## Trace Quality", "",
            f"- Records of different threads overlap in {sum(m > 0 for _, m, _ in shares)} of {len(shares)} traces. "
            "The largest shares of overlapping pairs: "
            + ", ".join(f"{share:.0%} (`{n}`)" for share, _, n in shares[:5]) + ".",
            f"- {lost} `compareAndSet` calls lost their race or found another state (`won` is false).",
            "- `StalenessHonest` is shown by the clock readings, not by TLC: "
            + "; ".join(f"in `{n}` a tick finds nothing overdue {over:.0f} ms after `staleAfter` had passed since the "
                        "last usable answer" for n, over in ticks) + ".", ""]
    (OUT / "trace-coverage.md").write_text("\n".join(out))


# ---------------------------------------------------------------- does TLC compare what is recorded?

def other(field, value, everything):
    """A wrong value for the field, or None."""
    if isinstance(value, bool):
        return not value
    if isinstance(value, list):
        # `closed` is compared as a subset, so only a part that is still open is wrong there.
        extra = [v for v in everything if v not in value]
        if extra:
            return value + extra[:1]
        return None if field == "closed" else value[1:]
    wrong = [v for v in everything if v != value]
    return wrong[0] if wrong else None


POOLS = {
    "closed": ["eventProcessor", "eventHandler", "configManager", "eventExecutor", "cmabClient"],
    "eventQueue": ["event", "stop"], "consumer": ["running", "ended"], "item": ["event", "stop"],
    "outcome": ["value", "general", "threwFailed", "threwShutDown"], "type": ["CHANGED", "STALE", "READY"],
    "stateRef": ["READY", "NOT_READY", "ERROR", "STALE"], "sdkState": ["READY", "NOT_READY", "ERROR", "STALE"],
    "lifecycle": ["Initialized", "ShutDown", "Failed", "Fresh"],
}


def falsify():
    """Up to four traces per kind of record: what a wrong value contradicts may come only after a trace has ended."""
    known = schema()
    lines = {p.stem: load(p) for p in sorted(TRACES.glob("*.ndjson"), key=lambda p: p.stat().st_size)}
    kinds = {}

    def add(kind, name, wrong, how):
        if len(kinds.setdefault(kind, [])) < 4:
            kinds[kind].append((name, wrong, how))

    for name, trace in lines.items():
        calls = sorted({r["tid"] for r in records(trace) if re.fullmatch(r"i\d+", r["tid"])})
        revisions = sorted({r["args"]["revision"] for r in records(trace) if r["event"] == "ExecuteUsable"})
        done = set()
        for at, r in enumerate(trace):
            if r.get("event") not in known or r["event"] == "Observe":
                continue
            event, (_, args, state) = r["event"], known[r["event"]]
            if not args and not state and event not in done and any(l.get("tid") == r["tid"] for l in trace[at + 1:]):
                done.add(event)
                add(f"{event} left out", name, trace[:at] + trace[at + 1:], "")
            for part, field in [("args", a) for a in args] + [("state", f) for f in state]:
                kind = f"{event}.{part}.{field}"
                # The model closes every part in this one step.
                if kind in done or field not in r.get(part, {}) or kind == "OwnerClosesClient.state.closed":
                    continue
                everything = POOLS.get(field) or ["none", "latch0"] + calls + revisions
                if field == "saw":
                    everything = POOLS["stateRef" if event.endswith("ReadState") else "lifecycle"]
                if field == "handlers":
                    everything = calls
                value = other(field, r[part][field], everything)
                if value is None:
                    continue
                done.add(kind)
                wrong = json.loads(json.dumps(trace))
                wrong[at][part][field] = value
                add(kind, name, wrong, f"{r[part][field]} -> {value}")

    with tempfile.TemporaryDirectory() as directory:
        tlc = Tlc(directory)

        def attempts(kind):
            for n, (name, wrong, _) in enumerate(kinds[kind]):
                if not tlc.replay_lines(f"{kind.replace(' ', '-')}-{n}", wrong)[0]:
                    return n
            return None

        answers = dict(zip(kinds, in_parallel(attempts, list(kinds))))
    missed = [kind for kind, n in answers.items() if n is None]
    print(f"{len(kinds) - len(missed)} of {len(kinds)} kinds of wrong records are rejected")
    for kind, n in answers.items():
        for name, _, how in kinds[kind][:4 if n is None else n]:
            print(f"{'NOT NOTICED' if n is None else 'not noticed, but in another trace'}: {kind} {how} in {name}")
    return 1 if missed else 0


def one(path):
    with tempfile.TemporaryDirectory() as directory:
        fine, broken, why = Tlc(directory).replay(Path(path).resolve())
    print("accepted" if fine else why)
    if broken:
        print("broken where it ends, in every order that fits:", ", ".join(sorted(broken)))
    return 0 if fine else 1


if __name__ == "__main__":
    if sys.argv[1:] == []:
        sys.exit(audit())
    if sys.argv[1:] == ["falsify"]:
        sys.exit(falsify())
    if len(sys.argv) == 3 and sys.argv[1] == "one":
        sys.exit(one(sys.argv[2]))
    sys.exit(__doc__)
