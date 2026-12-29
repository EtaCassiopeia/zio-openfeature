#!/usr/bin/env python3
"""Run base.tla's configurations, witnesses, mutants, fixes and trace fixtures, and require exactly the expected verdict
of each.

Usage: python3 basecheck.py <path to tla2tools.jar> [configs|witnesses|view|mutants|fixes|traces]...
       (all by default)

  configs    every configuration: which hold, and which violation the others stop at
  witnesses  the steps the holding configurations rely on do happen, and what the documented limits allow
  view       MC.tla's View and Symmetry leave every verdict as it is
  mutants    each guard of the code taken out of the model is caught, so the properties that hold are not vacuous
  fixes      with a finding's candidate fix the configurations that it violates hold, with every invariant on
  traces     Trace.tla accepts every trace-fixtures/accept-* (recorded from the code) and rejects every reject-* (one
             fact altered), and the recording of each finding ends in a state that breaks its invariant; needs
             CommunityModules-deps.jar beside tla2tools.jar

Two TLC runs at a time.  `edit` is the supplied breakercheck.py's; CircuitBreaker.tla is not touched.
"""
import concurrent.futures
import os
import re
import subprocess
import sys
import tempfile
import time

here = os.path.dirname(os.path.abspath(__file__))
supplied = os.path.join(here, '..', '..', '..', 'circuitbreaker')
sys.path.insert(0, supplied)
sys.dont_write_bytecode = True

from breakercheck import edit  # noqa: E402

jar = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else 'tla2tools.jar')
wanted = sys.argv[2:] or ['configs', 'witnesses', 'view', 'mutants', 'fixes', 'traces']
fixtures = os.path.join(here, 'trace-fixtures')


def read(name):
    folder = supplied if name == 'CircuitBreaker.tla' else here
    return open(os.path.join(folder, name)).read()


def tlc(module, cfg, changed=None, trace=None):
    """TLC's verdict on `module` with the text `cfg` and the modules in `changed` replaced: the violated property,
    'rejected' (a trace), 'deadlock', 'ok' or 'error'."""
    with tempfile.TemporaryDirectory() as d:
        for name in ('base.tla', 'MC.tla', 'Trace.tla', 'RefinesCircuitBreaker.tla', 'CircuitBreaker.tla'):
            open(os.path.join(d, name), 'w').write((changed or {}).get(name) or read(name))
        open(os.path.join(d, 'run.cfg'), 'w').write(cfg)
        jars = os.pathsep.join([jar, os.path.join(os.path.dirname(jar), 'CommunityModules-deps.jar')])
        # A trace needs one worker: its postcondition reads that worker's register.
        out = subprocess.run(['java', '-XX:+UseParallelGC', '-Xmx4G', '-cp', jars, 'tlc2.TLC', '-noGenerateSpecTE',
                              '-workers', '1' if trace else '4', '-config', 'run.cfg', module + '.tla'], cwd=d,
                             env={**os.environ, **({'JSON': os.path.join(fixtures, trace)} if trace else {})},
                             stdin=subprocess.DEVNULL, capture_output=True, text=True).stdout
    found = re.search(r'(?:Invariant|Action property|Temporal property) (\w+) (?:is|was) violated', out)
    if found:
        return found.group(1), out
    # Not named: a temporal property by some versions, and a step that the refinement's `[][...]_...` forbids.  The
    # configurations concerned have one PROPERTY.
    if re.search(r'Temporal properties were violated|Action property line .* is violated', out):
        return re.search(r'^PROPERTY (\w+)', cfg, re.M).group(1), out
    if 'TRACE REJECTED' in out:
        return 'rejected', out
    if 'Deadlock reached' in out:
        return 'deadlock', out
    return ('ok' if 'Model checking completed. No error has been found.' in out else 'error'), out


def replaced(text, constants):
    for name, value in constants.items():
        text, n = re.subn(rf'^    {name} = .*$', f'    {name} = {value}', text, flags=re.M)
        if n != 1:
            raise SystemExit(f'no constant {name}')
    return text


def only(cfg_name, statement, kind='INVARIANT', **constants):
    """The configuration `cfg_name` with `statement` as its only property, and some constants replaced."""
    text = re.sub(r'\n(INVARIANTS|INVARIANT|PROPERTIES|PROPERTY)\b.*', '', read(cfg_name), flags=re.S)
    return replaced(f'{text}\n{kind} {statement}\n', constants)


def all_on(cfg_name, *but, **constants):
    """The configuration `cfg_name` with every property it lists as off switched on, except those in `but`."""
    on = re.sub(r'^    \\\* off: (\w+).*$', lambda m: m.group(0) if m.group(1) in but else '    ' + m.group(1),
                read(cfg_name), flags=re.M)
    return replaced(on, constants)


CONFIGS = {   # expected verdict
    'base.cfg': 'ok', 'MC.cfg': 'ok',
    'RefinesCircuitBreaker.cfg': 'ok', 'RefinesCircuitBreaker_signals.cfg': 'ok', 'RefinesCircuitBreaker_init.cfg': 'ok',
    'MC_hunt_s1_probe_races.cfg': 'ok', 'MC_hunt_s1_takeover.cfg': 'ok', 'MC_hunt_s1_probe_races_live.cfg': 'ok',
    'MC_hunt_s2_outcomes.cfg': 'ok', 'MC_hunt_s2_recovery_live.cfg': 'ok',
    'MC_hunt_s2_interrupted.cfg': 'InterruptedNeverCounts',                 # D-4
    'MC_hunt_s2_interrupted_c1.cfg': 'HealthyStaysClosed',                  # D-4
    'MC_hunt_s3_silent_close.cfg': 'ClosedIsReported',                      # D-1
    'MC_hunt_s3_silent_close_c1.cfg': 'ClosedIsReported',                   # D-1
    'MC_hunt_s3_silent_close_live.cfg': 'StatusRecovers',                   # D-1
    'MC_hunt_s3_held_ready.cfg': 'ClosedIsReported',                        # D-2
    'MC_hunt_s3_silent_open.cfg': 'OpenIsReported',                         # D-3
    'MC_hunt_s3_silent_open_c1.cfg': 'ReadySentWhenClosed',                 # D-3
    'MC_hunt_s3_silent_open_init.cfg': 'OpenIsReported',                    # D-3
    'MC_hunt_s3_silent_open_init_c1.cfg': 'OpenIsReported',                 # D-3
    'MC_hunt_s4_events.cfg': 'ok', 'MC_hunt_s4_events_polls.cfg': 'ok',
    'MC_hunt_s4_events_halfopen.cfg': 'ok', 'MC_hunt_s4_events_ignore.cfg': 'ok',
    'MC_hunt_s5_reinitialize.cfg': 'InitClosesItsOwnTrip',                  # D-5
    'MC_hunt_s6_shutdown.cfg': 'ok', 'MC_hunt_s6_shutdown_live.cfg': 'ok',
    'MC_hunt_s6_second_shutdown.cfg': 'ShutdownWaits',                      # D-6
    'MC_hunt_s6_second_shutdown_c1.cfg': 'NothingForwardedAfterShutdown',   # D-6
    'MC_hunt_s6_init_shutdown.cfg': 'NoInitAfterShutdown',                  # a new path to #1141
}

PROBES, PROBES_LIVE, TAKEOVER = 'MC_hunt_s1_probe_races.cfg', 'MC_hunt_s1_probe_races_live.cfg', 'MC_hunt_s1_takeover.cfg'
RECOVERY, POLLS, EVENTS = 'MC_hunt_s2_recovery_live.cfg', 'MC_hunt_s4_events_polls.cfg', 'MC_hunt_s4_events.cfg'
CLOSE, STOP, STOP_LIVE = 'MC_hunt_s3_silent_close.cfg', 'MC_hunt_s6_shutdown.cfg', 'MC_hunt_s6_shutdown_live.cfg'
TWO_STOPS, INIT_STOP = 'MC_hunt_s6_second_shutdown.cfg', 'MC_hunt_s6_init_shutdown.cfg'


def reached(what, cfg_name, statement, kind='INVARIANT'):
    return what, only(cfg_name, statement, kind), statement


WITNESSES = [
    reached('a compareAndSet loses to another thread', PROBES, 'NoLostCas'),
    reached('an outcome arrives after its permit has passed', PROBES, 'NoOutdatedOutcome'),
    reached('a probe times out', PROBES, 'NoTimedOutProbe'),
    reached('a takeover while a timed-out evaluation still runs', PROBES, 'NoOrphanAcrossTakeover'),
    reached('two callers want the same poll', CLOSE, 'NoLostGate'),
    reached('a poll meets a running probe', CLOSE, 'NoPollDuringProbe'),
    reached('a time that is stored is already old', POLLS, 'NoOldStamp'),
    reached('a READY is held', EVENTS, 'NoHeldReady', 'PROPERTY'),
    reached('the lane holds an own and a forwarded emission', EVENTS, 'NoOwnAndForwarded'),
    reached('an event finds the lane closed', STOP, 'NoEventAfterClose'),
    reached('initialize() is refused after shutdown()', INIT_STOP, 'NoRefusedInit'),
    # The premises of the liveness properties that hold.
    reached('SlotFreed: a probe is taken over', PROBES_LIVE, 'NoTakeover'),
    reached('Recovers: the circuit opens', RECOVERY, 'NoOpenCircuit'),
    reached('ShutdownReturns: a second call returns at once', STOP_LIVE, 'NoSkippedShutdown'),
    # The documented limits (docs/extras.md): an infinite evaluationTimeout has no takeover, an infinite resetTimeout no probe.
    ('evaluationTimeout infinite: a hung probe keeps the slot', only(PROBES_LIVE, 'SlotFreed', 'PROPERTY', EvalTicks=1000,
                                                                     ProbeTicks=1000), 'SlotFreed'),
    ('resetTimeout infinite: a circuit that failures opened stays open', only(RECOVERY, 'Recovers', 'PROPERTY',
                                                                              ResetTicks=1000), 'Recovers'),
]


def exact(cfg_name, **constants):
    """The configuration `cfg_name` without View and Symmetry.  MCStored keeps the epochs finite."""
    text = re.sub(r'^(SYMMETRY|VIEW) .*\n', '', read(cfg_name), flags=re.M)
    return replaced(text.replace('\nSPECIFICATION', '    Stored <- MCStored\n\nSPECIFICATION', 1), constants)


VIEW = [(name, exact(name), verdict) for name, verdict in CONFIGS.items()
        if verdict != 'ok' and name.startswith('MC') and not name.endswith('_live.cfg')] + [
    (f'{name}, smaller', exact(name, **smaller), 'ok') for name, smaller in (
        (PROBES, dict(Callers='{c1, c2}', HalfOpenMaxCalls=1)),
        (EVENTS, dict(Callers='{c1}', EventLimit=2, TrackOrder='FALSE')),
        (STOP, dict(EventLimit=1, TrackOrder='FALSE')))]

LOSES_TO_NONE = '    /\\ pc[c] = "{pc}"\n    /\\ Forget(c)\n    /\\ IF Wins(c)'


def no_cas(pc):
    old = LOSES_TO_NONE.replace('{pc}', pc)
    return [(old, old.replace('Wins(c)', 'TRUE'))]


ANY_PERMIT = [('/\\ IF permit[c].epoch = st.epoch /\\ Breaker!RecordNext(result', '/\\ IF Breaker!RecordNext(result')]
EVENT_READY = 'Breaker!Op("Reset", "none", FALSE, {"External", "Polled"})'
POLL_READY = 'Breaker!Op("Reset", "none", FALSE, {"Polled"})'
SPENT = '               /\\ Spend(c)\n               /\\ outdated\' = IF moved'
MUTANTS = [   # (what the code would be without its guard, module, configuration, expected violation, edits)
    ('acquire takes the slot without a compareAndSet', 'MC', only(PROBES, 'AtMostOneProbe'), 'AtMostOneProbe',
     no_cas('acquireCas')),
    ('a second probe while probing', 'MC', read(PROBES), 'AtMostOneProbe',
     [('ELSE IF Passed(age, ProbeTicks) THEN c.successes', 'ELSE IF TRUE THEN c.successes')]),
    ('an outcome overwrites without a compareAndSet', 'MC', only(PROBES, 'StaleOutcomeIgnored'), 'StaleOutcomeIgnored',
     no_cas('recordCas')),
    ('an outcome is recorded whatever its permit', 'MC', read(PROBES), 'StaleOutcomeIgnored', ANY_PERMIT),
    ('an outcome keeps its permit', 'MC', only(PROBES, 'OutcomeCountsOnce', 'PROPERTY'), 'OutcomeCountsOnce',
     [(SPENT, SPENT.replace('Spend(c)', 'UNCHANGED <<permit, result, callAge>>'))]),
    ('probeTimeout is no longer than evaluationTimeout', 'MC', replaced(read(TAKEOVER), dict(ProbeTicks=2)), 'NoLiveTakeover',
     []),
    ('a READY event closes a circuit that failures opened', 'MC', only(EVENTS, 'ReasonRespected', 'PROPERTY'),
     'ReasonRespected', [(EVENT_READY, EVENT_READY.replace('{', '{"Failures", '))]),
    ('a polled READY closes a circuit that an event opened', 'MC', only(POLLS, 'ReasonRespected', 'PROPERTY'),
     'ReasonRespected', [(POLL_READY, POLL_READY.replace('{', '{"External", '))]),
    ('a READY is forwarded while the circuit is open (#645)', 'MC', only(EVENTS, 'OpenIsReported'), 'OpenIsReported',
     [('/\\ pc[e] = "isClosed"\n    /\\ IF st.circuit.kind = "Closed"', '/\\ pc[e] = "isClosed"\n    /\\ IF TRUE')]),
    ('the breaker emits after it has left emissionLock (#1142)', 'MC', only(EVENTS, 'EmittedInDecisionOrder'),
     'EmittedInDecisionOrder', [('/\\ UNCHANGED lock\n       ELSE /\\ Goto(c, "record")',
                                 "/\\ lock' = NoOne\n       ELSE /\\ Goto(c, \"record\")")]),
    ('an opening is not announced', 'MC', only(EVENTS, 'OpenIsReported'), 'OpenIsReported',
     [('says == IF s.circuit.kind = "Open" THEN "STALE"', 'says == IF s.circuit.kind = "Open" THEN "none"')]),
    ('a closing is reported and nothing is emitted for it', 'MC', only(EVENTS, 'OneEmissionPerTransition'),
     'OneEmissionPerTransition', [('                  ELSE /\\ Goto(c, "emit")\n',
                                   '                  ELSE IF says = "READY"\n'
                                   '                  THEN /\\ Goto(c, "idle") /\\ lock\' = IF lock = c THEN NoOne ELSE lock\n'
                                   '                       /\\ owed\' = [owed EXCEPT ![says] = @ + 1] /\\ UNCHANGED <<ev, decided>>\n'
                                   '                  ELSE /\\ Goto(c, "emit")\n')]),
    ('an ERROR leaves the circuit that a STALE opened marked stale', 'MC', only(EVENTS, 'StaleFlag'), 'StaleFlag',
     [('       THEN LET s == Breaker!SignalNext(op[t], st)\n',
       '       THEN LET next == Breaker!SignalNext(op[t], st)\n'
       '                s == IF st.circuit.kind = "Open" /\\ next.circuit.kind = "Open"\n'
       '                     THEN [next EXCEPT !.circuit.stale = st.circuit.stale] ELSE next\n')]),
    ('the lane delivers its newest emission first', 'MC', only(EVENTS, 'ReemitInReceivedOrder'), 'ReemitInReceivedOrder',
     [('Append(laneQ, ev[t])', '<<ev[t]>> \\o laneQ')]),
    ('shutdown() leaves the lane open', 'MC', only(STOP, 'NothingForwardedAfterShutdown'), 'NothingForwardedAfterShutdown',
     [("/\\ laneOpen' = FALSE", "/\\ laneOpen' = TRUE")]),
    ('close() does not wait for what the lane holds', 'MC', only(STOP, 'NothingForwardedAfterShutdown'),
     'NothingForwardedAfterShutdown', [('/\\ pc[s] = "drain"\n    /\\ laneQ = << >>', '/\\ pc[s] = "drain"')]),
    ("shutdown() keeps the delegate's channel", 'MC', only(STOP, 'OneShutdownRuns'), 'OneShutdownRuns',
     [("shutdownRan' = TRUE /\\ attached' = FALSE", "shutdownRan' = TRUE /\\ attached' = attached")]),
    ('initialize() is not refused after shutdown()', 'MC', only(INIT_STOP, 'OneShutdownRuns'), 'OneShutdownRuns',
     [('/\\ IF shutdownRan THEN Goto(Boot, "refused")', '/\\ IF FALSE THEN Goto(Boot, "refused")')]),
    # shutdown() then waits for it with no other step left, which TLC reports as a deadlock before the liveness property.
    ('a closed lane drops what it holds', 'MC', read(STOP_LIVE), 'deadlock',
     [('    /\\ laneQ # << >>\n    /\\ LET x', '    /\\ laneQ # << >> /\\ laneOpen\n    /\\ LET x')]),
    ('the supplied model: acquire without a compareAndSet', 'RefinesCircuitBreaker', read('RefinesCircuitBreaker.cfg'),
     'ImplementsCircuitBreaker', no_cas('acquireCas')),
    ('the supplied model: an outcome whatever its permit', 'RefinesCircuitBreaker', read('RefinesCircuitBreaker.cfg'),
     'ImplementsCircuitBreaker', ANY_PERMIT),
    ('the supplied model: resetTimeout read a tick early', 'RefinesCircuitBreaker', read('RefinesCircuitBreaker_signals.cfg'),
     'ImplementsCircuitBreaker', [('(IF Passed(age, ResetTicks) THEN 0 ELSE None)', '(IF Passed(age + 1, ResetTicks) THEN 0 ELSE None)')]),
]

# D-1, D-2, D-3.  Every trip and reset outside the delegate's callback, by a caller's poll or by initialize(), decides under
# emissionLock and announces what it did: READY for a closing, STALE for an opening of a closed circuit.
ALL_ANNOUNCE = [
    ('    /\\ pc[t] = "signal"\n    /\\ IF Breaker!SignalNext(op[t], st).circuit = st.circuit\n',
     '    /\\ pc[t] = "signal"\n    /\\ t \\notin Emitters => lock \\in {NoOne, t}\n'
     '    /\\ lock\' = IF t \\in Emitters THEN lock\n'
     '               ELSE IF Breaker!SignalNext(op[t], st).circuit = st.circuit THEN NoOne ELSE t\n'
     '    /\\ IF Breaker!SignalNext(op[t], st).circuit = st.circuit\n'),
    ('            /\\ UNCHANGED <<op, decided, staleAllowed>>\n    /\\ UNCHANGED <<breakerVars, lock, gateVars,',
     '            /\\ UNCHANGED <<op, decided, staleAllowed>>\n    /\\ UNCHANGED <<breakerVars, gateVars,'),
    ("               /\\ age' = NewAge(t, s.circuit)\n               /\\ SignalDone(t)\n",
     "               /\\ age' = NewAge(t, s.circuit)\n"
     '               /\\ LET says == IF t \\in Emitters THEN "none" ELSE IF s.circuit.kind = "Closed" THEN "READY"\n'
     '                              ELSE IF st.circuit.kind = "Closed" THEN "STALE" ELSE "none"\n'
     '                  IN IF says = "none"\n'
     "                     THEN SignalDone(t) /\\ lock' = (IF t \\in Emitters THEN lock ELSE NoOne) /\\ UNCHANGED ev\n"
     '                     ELSE /\\ Goto(t, "announce") /\\ UNCHANGED <<op, lock>>\n'
     "                          /\\ decided' = Append(decided, t)\n"
     "                          /\\ ev' = [ev EXCEPT ![t] = Event(says, 0)]\n"),
    ('            /\\ UNCHANGED <<breakerVars, op, decided, probes, staleAllowed, openedBy, outdated>>\n'
     '    /\\ UNCHANGED <<lock, gateVars, laneVars, lifeVars, ev, callVars,',
     '            /\\ UNCHANGED <<breakerVars, op, decided, probes, staleAllowed, openedBy, outdated, lock, ev>>\n'
     '    /\\ UNCHANGED <<gateVars, laneVars, lifeVars, callVars,'),
    ('PollStep(t) == CheckDelegateState(t)',
     'Announce(t) ==\n    /\\ pc[t] = "announce"\n    /\\ Enqueue(t)\n    /\\ ev\' = [ev EXCEPT ![t] = NoEvent]\n'
     "    /\\ lock' = NoOne\n    /\\ Goto(t, AfterSignal(t))\n    /\\ op' = [op EXCEPT ![t] = NoOp]\n"
     '    /\\ UNCHANGED <<breakerVars, gateVars, laneOpen, slot, lifeVars, readVars, callVars, dst, circuitGhosts,\n'
     '                   heard, owed, logGhosts>>\n\nPollStep(t) == CheckDelegateState(t)'),
    ('/\\ ev = [t \\in Callers \\cup Emitters |-> NoEvent]', '/\\ ev = [t \\in Movers |-> NoEvent]'),
    ('"evaluating", "record", "recordCas", "emit"}\n', '"evaluating", "record", "recordCas", "emit", "announce"}\n'),
    ('"initFailed",\n            "ready",', '"initFailed", "announce",\n            "ready",'),
]
ANNOUNCE_STEP = [
    ('MCSignalCas(t) == SignalCas(t) /\\ Same\n', 'MCSignalCas(t) == SignalCas(t) /\\ Same\nMCAnnounce(t) == Announce(t) /\\ Same\n'),
    ('\\/ MCSignalRead(t) \\/ MCSignalCas(t)\n', '\\/ MCSignalRead(t) \\/ MCSignalCas(t) \\/ MCAnnounce(t)\n')]
# D-3 at startup.  The SDK records READY over what was announced before initialize() returned (setProvider), so
# initialize() throws when it leaves the circuit open.
INIT_THROWS = [('slot\' = IF pc[Boot] = "initOk" THEN "READY" ELSE "ERROR"',
                'slot\' = IF pc[Boot] = "initOk" /\\ st.circuit.kind = "Closed" THEN "READY" ELSE "ERROR"')]
# D-4.  An interrupted call frees the probe slot and counts for nothing.  "reachable" does that here; it also clears the
# failure count of a closed circuit, which an outcome of its own need not do.
INTERRUPT_NO_FAILURE = [('EvaluateInterrupted(c) == EvaluateEnds(c, Result("failure", "interrupt"))',
                         'EvaluateInterrupted(c) == EvaluateEnds(c, Result("reachable", "interrupt"))')]
# D-5.  A successful initialize() of the delegate resets the breaker before the poll.
INIT_RESETS = [
    ('Goto(Boot, IF ok THEN "gate" ELSE "signal")', 'Goto(Boot, "signal")'),
    ("op' = IF ok THEN op ELSE [op EXCEPT ![Boot] =", "op' = IF ok THEN [op EXCEPT ![Boot] = EventOp(\"READY\")] ELSE [op EXCEPT ![Boot] ="),
    ('(IF op[t].reason = "External" THEN "initFailed" ELSE "initOk")',
     '(IF op[t].reason = "External" THEN "initFailed" ELSE IF "External" \\in op[t].openers THEN "gate" ELSE "initOk")'),
    ('eventReset == \\E e \\in Emitters :', 'eventReset == \\E e \\in Emitters \\cup {Boot} :')]
# D-6.  A later shutdown() returns once the first has.
SHUTDOWN_WAITS = [
    ('/\\ IF shutdownRan THEN Goto(s, "skipped")',
     '/\\ IF shutdownRan THEN Goto(s, IF \\E u \\in Stoppers : pc[u] = "returned" THEN "skipped" ELSE "waits")'),
    ('/\\ pc[s] = "super"\n    /\\ Goto(s, "returned")',
     '/\\ pc[s] = "super"\n    /\\ pc\' = [u \\in DOMAIN pc |-> IF u = s THEN "returned" ELSE IF pc[u] = "waits" THEN "skipped" ELSE pc[u]]'),
    ('"stopping", "super", "returned", "skipped"}\n\nCircuits', '"stopping", "super", "returned", "skipped", "waits"}\n\nCircuits'),
    ('pc[s] \\notin {"new", "skipped"} /\\ pc[t] \\notin {"new", "skipped"}',
     'pc[s] \\notin {"new", "skipped", "waits"} /\\ pc[t] \\notin {"new", "skipped", "waits"}'),
    ('"refused", "stopping", "returned", "skipped"}\n\n\\* n ticks', '"refused", "stopping", "returned", "skipped", "waits"}\n\n\\* n ticks')]
LATE = 'NoLiveTakeover'   # a clock that overtakes threads
FIXES = [(f'D-1, D-2, D-3: every transition announces, {name}', cfg, 'ok', ALL_ANNOUNCE, ANNOUNCE_STEP) for name, cfg in (
    [(n, all_on(n)) for n in (CLOSE, 'MC_hunt_s3_silent_close_c1.cfg', 'MC_hunt_s3_held_ready.cfg', 'MC_hunt_s3_silent_open.cfg',
                              'MC_hunt_s3_silent_open_c1.cfg', 'MC_hunt_s4_events_halfopen.cfg',
                              'MC_hunt_s4_events_ignore.cfg')]
    + [(POLLS, all_on(POLLS, LATE)), (STOP, all_on(STOP, LATE)),
       ('MC_hunt_s3_silent_close_live.cfg', read('MC_hunt_s3_silent_close_live.cfg'))])] + [
    ('D-3: every transition announces, but initialize() returns, MC_hunt_s3_silent_open_init.cfg',
     all_on('MC_hunt_s3_silent_open_init.cfg'), 'OpenIsReported', ALL_ANNOUNCE, ANNOUNCE_STEP)] + [
    (f'D-3: initialize() throws, {n}', all_on(n), 'ok', INIT_THROWS, []) for n in (
        'MC_hunt_s3_silent_open_init.cfg', 'MC_hunt_s3_silent_open_init_c1.cfg')] + [
    (f'D-4: an interrupt is no failure, {n}', all_on(n), 'ok', INTERRUPT_NO_FAILURE, []) for n in (
        'MC_hunt_s2_interrupted.cfg', 'MC_hunt_s2_interrupted_c1.cfg')] + [
    ('D-5: initialize() resets', all_on('MC_hunt_s5_reinitialize.cfg'), 'ok', INIT_RESETS, [])] + [
    (f'D-6: a later shutdown() waits, {n}', all_on(n), 'ok', SHUTDOWN_WAITS, []) for n in (
        TWO_STOPS, 'MC_hunt_s6_second_shutdown_c1.cfg')] + [
    # What is left is the path to #1141.
    ('all of them, MC.cfg', all_on('MC.cfg', 'NoInitAfterShutdown', InterruptLimit=1, AppErrorLimit=0), 'ok',
     ALL_ANNOUNCE + INIT_THROWS + INTERRUPT_NO_FAILURE + INIT_RESETS + SHUTDOWN_WAITS, ANNOUNCE_STEP)]

ENDS = [   # (recording, invariant its last state breaks)
    ('accept-silent-close.ndjson', 'EndClosedIsReported'),              # D-1
    ('accept-held-ready.ndjson', 'EndClosedIsReported'),                # D-2
    ('accept-silent-open.ndjson', 'EndOpenIsReported'),                 # D-3
    ('accept-silent-open-init.ndjson', 'EndOpenIsReported'),            # D-3
    ('accept-interrupted.ndjson', 'EndInterruptedNeverCounts'),         # D-4
    ('accept-reinitialized.ndjson', 'EndInitClosesItsOwnTrip'),         # D-5
    ('accept-second-shutdown.ndjson', 'EndShutdownWaits'),              # D-6
]

jobs = []   # (name, expected verdict, arguments of tlc)
if 'configs' in wanted:
    missing = {f for f in os.listdir(here) if re.match(r'(MC|base|Refines).*\.cfg$', f)} ^ set(CONFIGS)
    if missing:
        raise SystemExit(f'without an expected verdict, or without a file: {sorted(missing)}')
    jobs += [(n, v, (re.match(r'MC|base|RefinesCircuitBreaker', n).group(0), read(n))) for n, v in CONFIGS.items()]
if 'witnesses' in wanted:
    jobs += [(f'witness: {n}', v, ('MC', cfg)) for n, cfg, v in WITNESSES]
if 'view' in wanted:
    jobs += [(f'without View: {n}', v, ('MC', cfg)) for n, cfg, v in VIEW]
if 'mutants' in wanted:
    jobs += [(f'mutant: {n}', v, (module, cfg, {'base.tla': edit(read('base.tla'), edits, n)}))
             for n, module, cfg, v, edits in MUTANTS]
if 'fixes' in wanted:
    jobs += [(f'fix: {n}', v, ('MC', cfg, {'base.tla': edit(read('base.tla'), edits, n), 'MC.tla': edit(read('MC.tla'), steps, n)}))
             for n, cfg, v, edits, steps in FIXES]
if 'traces' in wanted:
    traces = sorted(f for f in os.listdir(fixtures) if f.endswith('.ndjson'))
    jobs += [(f, 'ok' if f.startswith('accept-') else 'rejected', ('Trace', read('Trace.cfg'), None, f)) for f in traces]
    jobs += [(f'{f} breaks {i}', i, ('Trace', read('Trace.cfg') + f'INVARIANT {i}\n', None, f)) for f, i in ENDS]
    # The ordinary runs break none of them.
    ends = ''.join(f'INVARIANT {i}\n' for i in sorted({i for _, i in ENDS}))
    jobs += [(f'{f} breaks none of them', 'ok', ('Trace', read('Trace.cfg') + ends, None, f))
             for f in ('accept-ordinary.ndjson', 'accept-takeover.ndjson', 'accept-timed-out.ndjson')]


def timed(arguments):
    start = time.time()
    return (*tlc(*arguments), time.time() - start)


failed = 0
with concurrent.futures.ThreadPoolExecutor(2) as pool:
    for name, expected, run in [(n, v, pool.submit(timed, a)) for n, v, a in jobs]:
        verdict, out, seconds = run.result()
        states = re.findall(r'(\d[\d,]*) distinct states found', out)
        depth = re.search(r'complete state graph search is (\d+)', out)
        steps = re.findall(r'^State (\d+):', out, re.M)
        size = f'{states[-1] if states else "?"} distinct states, ' + (
            f'depth {depth.group(1)}' if depth else f'{steps[-1]} steps' if steps else 'no depth')
        print(f'{"" if verdict == expected else "UNEXPECTED: "}{name}: {verdict} ({size}, {seconds:.0f} s)', flush=True)
        if verdict != expected:
            failed += 1
            print(f'  expected {expected}\n{out[-1500:]}', flush=True)
print(f'{len(jobs) - failed} of {len(jobs)} as expected')
sys.exit(1 if failed else 0)
