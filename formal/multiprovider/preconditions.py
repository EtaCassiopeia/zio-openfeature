"""Check that every guard the trace check rests on is exercised by a reject fixture, both ways.

Usage: python3 preconditions.py <tla2tools.jar> <CommunityModules-deps.jar>.  For each guard below (a precondition of a
recorded action in MultiProvider.tla, or a check MultiProviderTrace.tla adds), its reject fixture under traces/reject
must be rejected as the model stands and accepted once the guard is deleted: that shows the fixture is the run the
guard rules out, and that the check is not passing for some other reason. A guard that two places state is deleted from
both. Exits non-zero when a guard is not exercised.
"""
import os
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor

import trace_labels
import validate
from tracecheck import ACCEPTED, PARALLEL, REJECTED, TOOL

here = os.path.dirname(os.path.abspath(__file__))
MODEL, TRACE = validate.MODULES


def model(old, new=""):
    return (MODEL, old, new)


def trace(old, new=""):
    return (TRACE, old, new)


# (the guard, the edits that delete it, the fixture it rules out)
guards = [
    # ---- initialize()
    ("the status after a step", [trace("Shown == state' = Rec.status", "Shown == TRUE")], "status-after-a-step"),
    ("Begin: the cycle", [trace("    /\\ cur' = C\n")], "begin-cycle"),
    ("Begin: new or joined", [trace("    /\\ (cur' = cur) = Rec.joined\n")], "begin-joined"),
    ("AttachRecord: the member", [trace("        /\\ iat[x] = M\n")], "attached-member"),
    ("AttachRecord: the cycle", [trace("        /\\ tgt[x] = C\n")], "attached-cycle"),
    ("AttachRecord: kept or released", [trace("        /\\ (iat'[x] # M) = Rec.kept\n")], "attached-kept"),
    ("AttachSkip: the chain has ended or has the member",
     [model('ipc[x] = "attach" /\\ (IsEnded(cur) \\/ att[iat[x]])', 'ipc[x] = "attach"')], "not-attached-but-free"),
    ("AttachSkip: the cycle", [trace("    /\\ cur = C\n    /\\ \\E x \\in Inits : ipc[x]",
                                     "    /\\ \\E x \\in Inits : ipc[x]")], "skip-cycle"),
    ("AttachSkip: the member", [trace('ipc[x] = "attach" /\\ iat[x] = M /\\ AttachSkip(x)',
                                      'ipc[x] = "attach" /\\ AttachSkip(x)')], "skip-member"),
    ("AttachSkip: a call that had something to do", [trace('ipc[x] = "attach" /\\ iat[x] = M /\\ ', 'iat[x] = M /\\ ')],
     "skip-of-a-refusal-as-not-needed"),
    ("a refusal record has its refusal",
     [trace('\\E o \\in owed : o[1] = "refused" /\\ o[3] = M /\\ o[4] = C /\\ owed\' = owed \\ {o}',
            "UNCHANGED owed")], "refusal-never-made"),
    ("AttachSkip: a refused channel is held",
     [model('ipc[x] = "aimed" /\\ chan[iat[x]] /= 0', 'ipc[x] = "aimed"'),
      trace('ipc[x] = "aimed" /\\ chan[iat[x]] # 0', 'ipc[x] = "aimed"')], "refusal-of-a-free-channel"),
    ("MemberStart: a queued task", [model('MemberStart(x, i) ==\n    /\\ task[x][i] = "queued"\n',
                                          "MemberStart(x, i) ==\n")], "start-twice"),
    ("MemberStart: the cycle", [trace("        /\\ icyc[x] = C\n        /\\ MemberStart", "        /\\ MemberStart")],
     "start-cycle"),
    ("MemberStart: started or refused", [trace("        /\\ (task'[x][M] = \"refused\") = Rec.refused\n")],
     "start-refused"),
    ("a late refusal needs an interrupt", [trace("    /\\ ints > 0\n")], "refusal-without-an-interrupt"),
    ("a late refusal needs an ended cycle", [trace("    /\\ C \\in ended\n    /\\ UNCHANGED", "    /\\ UNCHANGED")],
     "late-refusal-of-a-running-cycle"),
    ("MemberUp: a running call", [model('MemberUp(x, i) ==\n    /\\ task[x][i] = "running"\n', "MemberUp(x, i) ==\n")],
     "returned-twice"),
    ("MemberFails: a running call", [model('/\\ task[x][i] = "running" /\\ fails < MaxFails', "/\\ fails < MaxFails")],
     "thrown-twice"),
    ("MemberNoted: a returned member", [model('MemberNoted(x, i) ==\n    /\\ task[x][i] = "up"\n',
                                              "MemberNoted(x, i) ==\n")], "noted-twice"),
    ("InitDone: every member started", [model(' /\\ \\A i \\in Members : task[x][i] = "ok"\n    /\\ LET overtaken',
                                              "\n    /\\ LET overtaken")], "end-of-initialize-with-a-failure"),
    ("InitDone: the cycle", [trace("        /\\ icyc[x] = C\n        /\\ InitDone", "        /\\ InitDone")],
     "end-of-initialize-cycle"),
    ("InitDone: returns or throws", [trace("        /\\ (ipc'[x] = \"ok\") = Rec.ok\n")], "end-of-initialize-outcome"),
    ("a failed initialize(): the cycle", [trace("        /\\ icyc[x] = C\n        /\\ \\/", "        /\\ \\/")],
     "failure-cycle"),
    ("a failed initialize(): whether it ends the cycle",
     [trace("        /\\ (ipc'[x] = \"failing\") = Rec.ends\n")], "failure-ends"),
    ("a failed initialize(): whom it shuts down",
     [trace("        /\\ Waiting(x) = Elements(Rec.members)\n    /\\ Shown",
                                                         "    /\\ Shown")], "failure-members"),
    ("InitFails: every member's call is over",
     [model('    /\\ \\A i \\in Members : task[x][i] \\in {"ok", "failed", "refused"}\n')],
     "failure-claimed-before-the-members-are-done"),
    ("InitFails: a member failed", [model('    /\\ \\E i \\in Members : task[x][i] /= "ok"\n')],
     "failure-claimed-with-every-member-up"),
    ("StartFails: no member has started",
     [model('    /\\ \\A i \\in Members : task[x][i] = "queued"\n')], "failure-claimed-before-the-members-are-done"),
    ("InitInterrupted: a member is unfinished",
     [model('    /\\ \\E i \\in Members : task[x][i] \\in {"queued", "running", "up"}\n')],
     "interrupt-with-every-member-up"),
    # ---- shutdown()
    ("ShutCall: ends the cycle or not", [trace("        /\\ sends'[y] = Rec.ends\n")], "shutdown-ends"),
    ("ShutCall: whom it shuts down", [trace("        /\\ Waiting(y) = Elements(Rec.members)\n    /\\ cur = C",
                                            "    /\\ cur = C")], "shutdown-members"),
    ("ShutCall: the cycle", [trace("    /\\ cur = C\n    /\\ Shown\n    /\\ Took(\"ShutCall\")",
                                   "    /\\ Shown\n    /\\ Took(\"ShutCall\")")], "shutdown-cycle"),
    ("ShutAgain: the cycle", [trace("        /\\ scyc[y] = C\n        /\\ ShutAgain", "        /\\ ShutAgain")],
     "again-cycle"),
    ("ShutAgain: whom it shuts down",
     [trace("        /\\ ShutAgain(y)\n        /\\ Waiting(y) = Elements(Rec.members)\n",
                                             "        /\\ ShutAgain(y)\n")], "again-members"),
    ("ShutAgain: a member is due", [model(" /\\ DueAgain(y) /= {}\n")], "again-with-nothing-due"),
    ("ShutAgain: its own round is over",
     [model('spc[y] = "active" /\\ rst[y] = "none" /\\ DueAgain(y) /= {}', 'spc[y] = "active" /\\ DueAgain(y) /= {}')],
     "again-before-its-round-is-over"),
    ("ShutReturn: no round it waits for runs", [model(" /\\ RoundsFor(scyc[y]) = {}")], "return-while-a-round-runs"),
    ("ShutReturn: no member is due", [model("MayReturn(y) == DueAgain(y) = {} /\\ ", "MayReturn(y) == ")],
     "return-with-a-member-due"),
    ("ShutReturn: the cycle", [trace("\\E y \\in Shuts : scyc[y] = C /\\ ShutReturn(y)",
                                     "\\E y \\in Shuts : ShutReturn(y)")], "return-cycle"),
    ("MemberShutEnter: waiting for it", [model(' /\\ thr[z][i] = "wait"\n    /\\ ~InTurn', "\n    /\\ ~InTurn")],
     "member-shut-down-twice-in-a-round"),
    ("MemberShutEnter: the member's turn", [model("    /\\ ~InTurn(i)\n")], "two-shutdowns-of-a-member-overlap"),
    ("MemberShutEnter: the cycle", [trace("\\E z \\in Callers : rcyc[z] = C /\\ MemberShutEnter(z, M)",
                                          "\\E z \\in Callers : MemberShutEnter(z, M)")], "enter-cycle"),
    ("MemberShutReturn: the cycle", [trace("\\E z \\in Callers : rcyc[z] = C /\\ MemberShutReturn(z, M)",
                                           "\\E z \\in Callers : MemberShutReturn(z, M)")], "leave-cycle"),
    ("MemberShutReturn: the call was made", [model('/\\ thr[z][i] = "in" /\\ i \\notin Hangs', "/\\ i \\notin Hangs")],
     "leave-without-enter"),
    # ---- lanes
    ("lanes: the members have returned",
     [model('    \\/ rst[z] = "members" /\\ \\A i \\in Members : thr[z][i] \\in {"none", "done"}\n',
            '    \\/ rst[z] = "members"\n')], "lanes-before-the-members-return"),
    ("LanesSkip: nothing is left to drain", [model(" /\\ mon = 0 /\\ \\A c \\in retired : Empty(c)", " /\\ mon = 0")],
     "lane-closed-with-an-emission-on-its-way"),
    ("LanesClosed: what it took has drained", [model("    /\\ \\A c \\in taking : Empty(c)\n")],
     "lane-closed-with-an-emission-on-its-way"),
    ("LanesSkip: the monitor is free", [model("/\\ AtLanes(z) /\\ mon = 0 /\\ \\A c", "/\\ AtLanes(z) /\\ \\A c")],
     "lanes-closed-past-the-monitor"),
    ("lanes: a round's or an initialize()'s",
     [trace('        /\\ IF Rec.round THEN rcyc[z] = C /\\ rst[z] # "none"\n'
            '           ELSE z \\in Inits /\\ icyc[z] = C /\\ rst[z] = "none"\n',
            '        /\\ \\/ rcyc[z] = C /\\ rst[z] # "none"\n'
            '           \\/ z \\in Inits /\\ icyc[z] = C /\\ rst[z] = "none"\n')], "lanes-of-a-round-or-not"),
    ("lanes: the round's cycle", [trace('THEN rcyc[z] = C /\\ rst[z]', "THEN rst[z]")], "lanes-round-cycle"),
    ("lanes: the initialize()'s cycle", [trace("ELSE z \\in Inits /\\ icyc[z] = C /\\ ", "ELSE z \\in Inits /\\ ")],
     "lanes-initialize-cycle"),
    # ---- events
    ("Callback: the member reports over this cycle's channel",
     [trace("chan[m] = r.cycle /\\ ", ""), trace("evq[M] = [c |-> C, k |-> Rec.kind]", "evq[M] # NoEvent")],
     "event-over-another-cycles-channel"),
    ("Report: the chain holds the channel", [model("/\\ chan[i] /= 0 /\\ sent < MaxEvents", "/\\ sent < MaxEvents")],
     "event-without-a-channel"),
    ("LaneCheck: the lane's order", [trace("    /\\ Head(lane[C]) = Rec.kind\n")], "emission-out-of-order"),
    ("LaneCheck: due or dropped", [trace("    /\\ (emit'[C] # \"none\") = Rec.due\n")],
     "emission-of-a-cycle-that-is-over"),
    ("LaneCheck: one emission at a time", [model(' /\\ emit[c] = "none"\n    /\\ lane\'', "\n    /\\ lane'")],
     "two-emissions-at-once"),
    ("Deliver: what was emitted", [trace("        /\\ emit[c] = Rec.kind\n")], "delivered-another-status"),
    ("Deliver: something was emitted",
     [trace("        /\\ emit[c] = Rec.kind\n"),
      model('Deliver(c) ==\n    /\\ emit[c] /= "none"\n', "Deliver(c) ==\n")],
     "delivered-nothing-emitted"),
    # ---- the end
    ("End: every call is over", [trace("    /\\ Quiet\n")], "end-while-shutting-down"),
    ("End: every step ran ahead has its record", [trace("    /\\ owed = {}\n")], "refusal-without-its-record"),
    ("End: the chain's status", [trace("    /\\ state = Rec.status\n")], "end-status"),
    ("End: the owner's last status", [trace("    /\\ told = Rec.owner\n")], "end-owner"),
    ("End: the members that are up",
     [trace("    /\\ \\A m \\in Members : Rec.up[m] < 0 \\/ (Rec.up[m] = 1) = up[m]\n")], "end-member-up"),
    ("End: each member's shutdown() calls",
     [trace("    /\\ \\A m \\in Members : Rec.shutdowns[m] < 0 \\/ Rec.shutdowns[m] = calls[m]\n")],
     "end-shutdown-count"),
]


def verdict_of(tla_jar, cm_jar, directory, records):
    """validate.check against the modules in `directory`."""
    return validate.tracecheck.tlc(tla_jar, cm_jar, directory, validate.MODULES, "MultiProviderTrace",
                                   lambda t: validate.config(records[0]["run"], t), records)[:2]


def exercised(tla_jar, cm_jar, guard):
    """(the guard's line of the report, whether it is exercised); a guard that cannot be checked at all raises."""
    name, edits, fixture = guard
    specs = {f: open(os.path.join(here, f)).read() for f in validate.MODULES}
    for file, old, new in edits:
        if specs[file].count(old) != 1:
            raise SystemExit(f"{name}: its text no longer occurs exactly once in {file}")
        specs[file] = specs[file].replace(old, new)
    records = trace_labels.labels(trace_labels.read(os.path.join(here, "traces", "reject", fixture + ".ndjson")))
    baseline, why = verdict_of(tla_jar, cm_jar, here, records)
    if baseline == TOOL:
        raise SystemExit(f"reject/{fixture}: {why}")
    if baseline != REJECTED:
        raise SystemExit(f"reject/{fixture}: {baseline} by the model as it stands, so it shows nothing")
    with tempfile.TemporaryDirectory() as d:
        for f, spec in specs.items():
            with open(os.path.join(d, f), "w") as out:
                out.write(spec)
        verdict, why = verdict_of(tla_jar, cm_jar, d, records)
    if verdict == TOOL:
        raise SystemExit(f"reject/{fixture} without {name}: {why}")
    ok = verdict == ACCEPTED
    return f"{name}: {'exercised by' if ok else 'NOT exercised by'} reject/{fixture} ({verdict})", ok


def main():
    tla_jar, cm_jar = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    with ThreadPoolExecutor(PARALLEL) as pool:
        results = list(pool.map(lambda g: exercised(tla_jar, cm_jar, g), guards))
    for line, _ in results:
        print(line)
    missing = [g[0] for g, (_, ok) in zip(guards, results) if not ok]
    used = {g[2] for g in guards}
    spare = sorted(f[:-len(".ndjson")] for f in os.listdir(os.path.join(here, "traces", "reject"))
                   if f[:-len(".ndjson")] not in used)
    if spare:
        sys.exit("reject fixtures no guard names: " + ", ".join(spare))
    if missing:
        sys.exit("not exercised: " + ", ".join(missing))


if __name__ == "__main__":
    main()
