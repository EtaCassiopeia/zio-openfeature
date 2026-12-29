#!/usr/bin/env python3
"""Which actions of base.tla the recorded traces cover, by the rules of Specular's references/trace-coverage.md.

  python3 formal/specular/circuitbreaker/harness/trace_coverage.py            validates every trace in out/traces/ with TLC and writes trace-coverage.md
  python3 formal/specular/circuitbreaker/harness/trace_coverage.py --fields   changes each compared field in one record of an accepted trace, and expects
                                               TLC to reject the copy; writes no file

An action is covered by a record of it in an accepted trace of a watched run: there the code itself has made every step that
a record shows, and Trace.tla infers none.  The exit status is 1 when an action or a path is not covered, a trace is
rejected, or a changed copy is accepted.

TLA_JARS names the directory of tla2tools.jar and CommunityModules-deps.jar (required).
Two TLC runs at a time.
"""
import collections
import concurrent.futures
import copy
import itertools
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile

HARNESS = pathlib.Path(__file__).resolve().parent
TRACES, SPEC = HARNESS.parent / 'out' / 'traces', HARNESS.parent / 'spec'
SUPPLIED = HARNESS.parents[2] / 'circuitbreaker'
if not os.environ.get('TLA_JARS'):
    sys.exit('set TLA_JARS to the directory of tla2tools.jar and CommunityModules-deps.jar')
TOOLS = pathlib.Path(os.environ['TLA_JARS'])
TARGET = 90

# --- What is to be covered ---

D = 'debugger'
# (action, fields compared, where its code is seen, why no field is compared).  CB is CircuitBreaker.scala, CBP
# CircuitBreakerProvider.scala, OE OrderedEmitter.scala.  A field in brackets is there only on some of its paths.
ACTIONS = [
    ('Protect', '', f'{D}: entry of `protect` (CBP:319)', 'writes only `pc`'),
    ('CheckDelegateState', 'last at', f'{D}: `lastStateCheckAt.get` returns (CBP:452); the `Ticker` (CBP:453)', ''),
    ('CheckDelegateStateCas', 'won [now]', f'{D}: `lastStateCheckAt.compareAndSet` returns (CBP:454)', ''),
    ('DoCheckDelegateState', 'answer', 'delegate: around its `getState()` (CBP:439)', ''),
    ('SignalRead', 'read via locked [at]', f'{D}: `stateRef.get` returns (CB:310, :334, :350); the `Ticker` (CB:318)', ''),
    ('SignalCas', 'won locked [to]', f'{D}: `stateRef.compareAndSet` returns (CB:313, :315, :318, :337, :353)', ''),
    ('AcquireRead', 'read [at takes]', f'{D}: `stateRef.get` returns (CB:153); the `Ticker` (CB:173, :179, :160)', ''),
    ('AcquireCas', 'won [to]', f'{D}: `stateRef.compareAndSet` returns (CB:161)', ''),
    ('EvaluateStart', '', "delegate: entry of its `getBooleanEvaluation` (CBP:356, :363)", 'writes only `pc`'),
    ('EvaluateReturn', 'outcome', "delegate and caller: how the call ended (CBP:371-384); then `via` of `RecordRead`", ''),
    ('EvaluateTimeout', 'goesOn', "caller: the cause is ZIO's timeout (CBP:352-360); delegate: still busy or not", ''),
    ('EvaluateInterrupted', 'RecordRead.via', "caller: its thread was interrupted (CBP:366), and the cause says so; then "
                                              "`recordFailure`, seen as `via` of `RecordRead`", ''),
    ('OrphanReturn', 'of', 'delegate: the end of an evaluation that had timed out', ''),
    ('RecordRead', 'read via permit locked [at]', f'{D}: `stateRef.get` returns (CB:192); the `Ticker` (CB:290)', ''),
    ('RecordCas', 'won locked [to]', f'{D}: `stateRef.compareAndSet` returns (CB:217, :222, :225, :254, :258, :285, :288)', ''),
    ('EmitOwn', 'kind accepted', f"{D}: `enqueue` (CBP:478, :481); the lane's executor (OE:57)", ''),
    ('DelegateEmit', 'kind', 'delegate: around its `emit()`', ''),
    ('OnDelegateEvent', 'kind locked', f'{D}: after the `monitorenter` of `onDelegateEvent` (CBP:204)', ''),
    ('IsClosed', 'read locked', f'{D}: `stateRef.get` returns (CB:366)', ''),
    ('Forward', 'kind accepted', f"{D}: `enqueue` (CBP:219); the lane's executor (OE:57)", ''),
    ('LaneDeliver', 'kind status', "listener: around the SDK's `onEmit` for the wrapper, on the lane's emission (OE:112)", ''),
    ('InitBegin', 'refused [attached status]', "delegate: entry of its `initialize()`, or the caller when refused (CBP:226-229)", ''),
    ('InitDelegateEnter', '', "delegate: entry of its `initialize()` (CBP:231)", "`dinit` is the delegate's call itself"),
    ('InitDelegateReturn', 'ok', "delegate: end of its `initialize()` (CBP:231, :236)", ''),
    ('InitReturn', 'status', 'caller: the registration has returned', ''),
    ('StopEnter', 'first shutdownRan attached', "the lane's executor is shut down, or the call has returned (CBP:257)", ''),
    ('StopLaneClose', 'laneOpen', "the lane's executor is shut down (CBP:258, OE:78-86)", ''),
    ('StopDrain', '', "the lane's executor has terminated (OE:88)", 'writes only `pc`'),
    ('StopDelegateEnter', '', "delegate: entry of its `shutdown()` (CBP:259)", "`dshut` is the delegate's call itself"),
    ('StopDelegateReturn', '', "delegate: end of its `shutdown()` (CBP:259)", "`dshut` is the delegate's call itself"),
    ('StopSuper', '', 'caller: `shutdown()` has returned (CBP:260)', 'writes only `pc`'),
]
EXCLUDED = [
    ('Tick', 'Time passes'),
    ('DelegateTurns', "The delegate's health changes, outside the wrapper"),
    ('InitAgain', "The caller's thread gets ready for a second `initialize()`; the call itself is the next `InitBegin`"),
    ('Done', 'Bookkeeping of the model'),
]
UNOBSERVABLE = [
    ('`probes`, `staleAllowed`, `outdated`, `lateOutcome`, `interruptCounted`, `liveTaken`, `openedBy`, `heard`, `owed`, '
     '`decided`, `disorder`, `emitted`, `ended`, `before`, `sent`, `sentLate`, `initLate`',
     'Ghosts: records that only the invariants use'),
    ('`pc`', "A thread's place in the code. The record's event says where it is"),
    ('`callAge`', "The evaluation's age is kept by ZIO's timeout, not by the wrapper. `EvaluateTimeout` says when it struck"),
    ('`dinit`, `dshut`', "Where the delegate is in its own `initialize()` and `shutdown()`. The records are those calls"),
    ('`permit.kind`, `result.by`, `ev.id`', "Parts of the model's records that the code's values do not have: a permit is an "
                                            "epoch, an outcome is the method called, an event has no number"),
]


# --- What a trace shows ---

def threads(records):
    own = collections.defaultdict(list)
    for r in records:
        own[r['tid']].append(r)
    return own.values()


def next_to(records, first, then):
    """The pairs of consecutive records of one thread with these events."""
    return [(a, b) for own in threads(records) for a, b in zip(own, own[1:]) if a['event'] == first and b['event'] == then]


def some(records, event, **fields):
    return [r for r in records if r['event'] == event and all(r.get(k) == v for k, v in fields.items())]


def taken_over(records):
    """A caller has won the slot of a probe that was still out."""
    return [b for a, b in next_to(records, 'AcquireRead', 'AcquireCas') if a['read']['circuit']['probing'] and b['won']]


def too_late(records):
    """An outcome was dropped because the circuit had moved on: read under a permit of an earlier epoch."""
    return [r for r in some(records, 'RecordRead') if r['permit'] != r['read']['epoch']]


def late_clock(records):
    """A caller has read a slot it may not take, then the clock when the deadline was over, and lost its compareAndSet."""
    ticks = some(records, 'Tick')
    return [a for a, b in next_to(records, 'AcquireRead', 'AcquireCas')
            if not b['won'] and any(a['start'] < t['start'] and t['end'] < a['end'] for t in ticks)]


def waited_for_the_lock(records):
    return [r for r in some(records, 'OnDelegateEvent') for o in some(records, 'EmitOwn') if r['start'] < o['end'] < r['end']]


def stopped_among_calls(records):
    """Two calls of shutdown(), one of which does the work, with calls from before its first step and after its close."""
    first, second = some(records, 'StopEnter', first=True), some(records, 'StopEnter', first=False)
    calls, close = some(records, 'Protect'), some(records, 'StopLaneClose')
    return first and second and (any(c['end'] < first[0]['start'] for c in calls)
                                 and any(close[0]['end'] < c['start'] for c in calls))


def started_after_stop(records):
    return [r for r in some(records, 'InitDelegateEnter') for s in some(records, 'StopDelegateReturn') if s['end'] <= r['start']]


# (row, its trigger path, the traces recorded for it, what must be seen in each: a name is an End* invariant of Trace.tla that
# the last state breaks)
PATHS = [
    ('Scenario 1', 'a probe held for longer than `probeTimeout` loses its slot to the next caller, and its late outcome '
     'does nothing', ['takeover'], lambda r: taken_over(r) and too_late(r)),
    ('Scenario 1', 'the same for a probe the timeout has abandoned; the delegate answers later still',
     ['abandoned-probe'], lambda r: taken_over(r) and too_late(r) and some(r, 'OrphanReturn')),
    ('Scenario 1', 'callers that read the same open circuit race for the one slot', ['probe-queue', 'burst-watched'],
     lambda r: some(r, 'AcquireCas', won=False)),
    ('Scenario 1', "`resetTimeout`, then `probeTimeout`, passes between a caller's read of the circuit and its read of the "
     'clock, and the circuit closes meanwhile', ['late-clock'],
     lambda r: {a['read']['circuit']['kind'] for a in late_clock(r)} == {'Open', 'HalfOpen'}),
    ('Scenario 2', 'a call times out: the delegate stops at the interrupt, or goes on and answers to no effect',
     ['timed-out'], lambda r: some(r, 'EvaluateTimeout', goesOn=False) and some(r, 'OrphanReturn')),
    ('Scenario 2, D-4', "a caller's thread is interrupted", ['interrupted'], 'EndInterruptedNeverCounts'),
    ('Scenario 3, D-1', 'a poll re-opens the half-open circuit, and the next one closes it', ['silent-close'],
     'EndClosedIsReported'),
    ('Scenario 3, D-2', "a poll trips the breaker between a READY event's `reset()` and its `isClosed`", ['held-ready'],
     'EndClosedIsReported'),
    ('Scenario 3, D-3', 'a poll opens the circuit in service or at the end of `initialize()`, an ERROR comes while the '
     'delegate initializes, or a poll falls between a closing and its READY',
     ['silent-open', 'silent-open-init', 'error-during-init', 'late-ready'], 'EndOpenIsReported'),
    ('Scenario 4', "events of the delegate wait for `emissionLock` while the breaker's own emission is on its way",
     ['lock-queue'], waited_for_the_lock),
    ('Scenario 5, D-5', '`initialize()` fails, is repeated and succeeds', ['reinitialized'], 'EndInitClosesItsOwnTrip'),
    ('Scenario 6, D-6', "a second `shutdown()` returns while the first is inside the delegate's", ['second-shutdown'],
     'EndShutdownWaits'),
    ('Scenario 6, D-6', 'an event is delivered after a second `shutdown()` has returned', ['late-delivery'],
     'EndNothingForwardedLate'),
    ('Scenario 6, path to #1141', "`shutdown()` falls between `initialize()`'s check and its call of the delegate's",
     ['shutdown-during-init'], started_after_stop),
    ('Scenario 6', '`shutdown()` from two threads while `initialize()` and the first calls run', ['start-and-stop',
     'start-and-stop-watched'], lambda r: some(r, 'StopEnter', first=True) and some(r, 'StopEnter', first=False)),
    ('Callers, `compareAndSet`, events and polls', 'an outcome, an event and the gate each lose their `compareAndSet` to a '
     'poll', ['lost-swaps'], lambda r: all(some(r, e, won=False) for e in ('RecordCas', 'SignalCas', 'CheckDelegateStateCas'))),
    ('`emissionLock` and the lane against `shutdown()`', 'an event finds the lane closed', ['late-delivery'],
     lambda r: some(r, 'Forward', accepted=False)),
    ('`emissionLock` and the lane against `shutdown()`', '`shutdown()` from two threads in the middle of calls, polls and '
     'events', ['stopped', 'stopped-watched'], stopped_among_calls),
]
ENDS = sorted({p[3] for p in PATHS if isinstance(p[3], str)})
UNORDERED = 'burst|first-calls|start-and-stop|contended|stopped'   # the runs in which nothing orders the threads


def overlap(records):
    """How many pairs of records of different threads overlap, and how many records overlap one of another thread."""
    meets = lambda a, b: a['tid'] != b['tid'] and a['start'] <= b['end'] and b['start'] <= a['end']
    pairs = [(a, b) for a, b in itertools.combinations(records, 2) if a['tid'] != b['tid']]
    return (sum(meets(a, b) for a, b in pairs) / max(len(pairs), 1),
            sum(any(meets(a, b) for b in records) for a in records) / len(records))


# --- TLC ---

def validate(files):
    """For each file whether Trace.tla accepts it, the End* invariants its last state breaks, and TLC's output."""
    with tempfile.TemporaryDirectory() as d:
        for name in ('base.tla', 'CircuitBreaker.tla', 'Trace.tla'):
            shutil.copy((SUPPLIED if name == 'CircuitBreaker.tla' else SPEC) / name, d)
        ends = ''.join(f'INVARIANT {e}\n' for e in ENDS)
        pathlib.Path(d, 'run.cfg').write_text((SPEC / 'Trace.cfg').read_text() + ends)
        jars = os.pathsep.join(str(TOOLS / j) for j in ('tla2tools.jar', 'CommunityModules-deps.jar'))

        def run(numbered):
            n, file = numbered
            # With -continue TLC names every invariant that breaks and still checks the postcondition.
            out = subprocess.run(['java', '-Xmx2g', '-XX:+UseParallelGC', '-cp', jars, 'tlc2.TLC', '-noGenerateSpecTE',
                                  '-continue', '-metadir', f'states/{n}', '-config', 'run.cfg', 'Trace.tla'],
                                 cwd=d, env={**os.environ, 'JSON': str(file)}, stdin=subprocess.DEVNULL,
                                 capture_output=True, text=True, timeout=600).stdout
            broken = set(re.findall(r'Invariant (\w+) is violated', out))
            accepted = 'Model checking completed. No error has been found.' in out and 'TraceInvariants' not in broken
            if not accepted and 'TRACE REJECTED' not in out and not broken:
                raise SystemExit(f'TLC failed on {file}:\n{out[-2000:]}')
            return accepted, broken, out

        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            return list(pool.map(run, enumerate(files)))


def load(file):
    first, *records = map(json.loads, file.read_text().splitlines())
    return first, records


# --- The audit ---

def audit():
    files = sorted(TRACES.glob('*.ndjson'))
    if not files:
        raise SystemExit(f'no traces in {TRACES}')
    runs, problems = {}, []
    for file, (accepted, broken, out) in zip(files, validate(files)):
        config, records = load(file)
        states = re.findall(r'([\d,]+) distinct states found', out)[-1]
        runs[file.stem] = (config, records, broken, states) if accepted else None
        if not accepted:
            problems.append(f'{file.name} is rejected: ' + ' '.join(re.findall(r'TRACE REJECTED[^>]*', out)))
        print(f'{file.name}: {"accepted" if accepted else "REJECTED"}, {len(records)} records, {states} states', flush=True)
    accepted = {n: r for n, r in runs.items() if r}
    watched = {n: r for n, r in accepted.items() if r[0]['watched']}

    rows, covered, events = [], 0, 0
    for action, fields, seen, why in ACTIONS:
        of = {n: [r for r in records if r['event'] == action] for n, (_, records, *_) in watched.items()}
        of = {n: rs for n, rs in of.items() if rs}
        wanted = [f for f in re.findall(r'[\w.]+', fields) if '.' not in f]
        missing = [f for f in wanted if not any(f in r for rs in of.values() for r in rs)]
        if not of or missing:
            problems.append(f'{action} is not covered' + (f': no record has {missing}' if of else ''))
            rows.append((action, 'not covered', seen, f'no accepted trace has {"the fields " + ", ".join(missing) if of else "it"}'))
            continue
        covered += 1
        events += not fields
        most = sorted(of, key=lambda n: (-len(of[n]), n))
        shown = f'. Compared: {", ".join(f"`{f}`" for f in re.findall(r"[a-zA-Z.]+", fields))}' if fields else ''
        rows.append((action, 'covered' if fields else 'event only',
                     f'{seen}{shown}. {sum(map(len, of.values()))} records, in ' + ', '.join(f'`{n}`' for n in most[:2])
                     + (f' and {len(most) - 2} more' if len(most) > 2 else ''), why))

    paths = []
    for row, what, names, shows in PATHS:
        reached = [n for n in names if accepted.get(n) and
                   (shows in accepted[n][2] if isinstance(shows, str) else shows(accepted[n][1]))]
        if reached != names:
            problems.append(f'{row}, {what}: not reached in {sorted(set(names) - set(reached))}')
        paths.append((row, what[0].upper() + what[1:] + '. ' + ', '.join(f'`traces/{n}.ndjson`' for n in reached)
                      + (f', which end in a state that breaks `{shows}`' if isinstance(shows, str) and len(reached) > 1 else
                         f', which ends in a state that breaks `{shows}`' if isinstance(shows, str) and reached else ''),
                      '' if reached == names else 'not reached in this set of traces'))

    shares = {n: overlap(r[1]) for n, r in accepted.items() if re.match(UNORDERED, n)}
    busiest = max(shares, key=lambda n: shares[n])
    total, percent = len(ACTIONS), 100 * covered / len(ACTIONS)
    text = [f'Real coverage: {covered}/{total} ({percent:.1f}%); {covered - events}/{total} without event-only actions'
            + ('' if percent >= TARGET else f' - below the {TARGET}% target'),
            '',
            f'Written by `python3 harness/trace_coverage.py` from the {len(runs)} traces in `traces/`. `Trace.tla` accepts '
            + (f'all of them' if len(accepted) == len(runs) else f'{len(accepted)} of them')
            + f', from the first record to the last. An action counts only from the {len(watched)} watched runs: there a debugger '
            'stops the unmodified classes where no test can stand, and the trace spec infers no step of the code. `--fields` checks '
            'that each compared field is compared: TLC has to reject a copy in which it was changed.',
            '',
            '## Actions',
            '',
            '| Action | Status | Driven and observed by | Reason if not covered |',
            '|---|---|---|---|',
            *(f'| `{a}` | {s} | {d} | {w} |' for a, s, d, w in rows),
            *(f'| `{a}` | excluded | | {w} |' for a, w in EXCLUDED),
            '',
            'Every run drives the real `CircuitBreakerProvider`: registered with the SDK, called through its '
            "`getBooleanEvaluation` and `shutdown()`, and through what its delegate says and emits. The delegate, the `Ticker` and the callers are the test's; they cover nothing "
            'themselves. The faults are real ones: the delegate throws or blocks, the evaluation timeout strikes, the caller\'s '
            'thread is interrupted.',
            '',
            '## Unobservable Fields',
            '',
            '| Field | Why it has no code counterpart |',
            '|---|---|',
            *(f'| {f} | {w} |' for f, w in UNOBSERVABLE),
            '',
            'What a thread holds between two steps is compared where the code uses it: `snap` as `read`, `stamp` as `at` and '
            '`since`, `gate` as `won`, `op` and `result` as `via`, `ev` as `kind`, `permit` as `permit`.',
            '',
            '## Bug-Relevant Paths',
            '',
            '| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |',
            '|---|---|---|',
            *(f'| {r} | {p} | {w} |' for r, p, w in paths),
            '',
            'D-7, D-8 and D-9 are `CR` rows: a bound that is missing, an `Error` that passes through and a duration that '
            'overflows. The model has no step for them.',
            '',
            '## Overlap',
            '',
            'The runs in which nothing orders the threads. The harness guide asks for a trace in which 20% of the pairs of records '
            f'of different threads overlap; the busiest here is `{busiest}` with {shares[busiest][0]:.1%}. A record covers one step '
            'of a call, so even calls that run side by side for all their time overlap in about two pairs of every seven, and the '
            'records before and after them in none. What the overlap asks of TLC shows in the states: a trace whose order is fixed '
            'has one more than records.',
            '',
            '| Trace | Overlapping pairs | Records that overlap another thread | Records, states | Lost `compareAndSet`s | '
            'Ends in a state that breaks |',
            '|---|---|---|---|---|---|']
    for name in sorted(shares):
        config, records, broken, states = accepted[name]
        lost = collections.Counter(r['event'] for r in records if r.get('won') is False)
        text.append(f'| `{name}` | {shares[name][0]:.1%} | {shares[name][1]:.0%} | {len(records)}, {states} | '
                    + (', '.join(f'{n} `{e}`' for e, n in sorted(lost.items())) or ('none' if config['watched'] else 'not recorded'))
                    + ' | ' + ', '.join(f'`{e}`' for e in sorted(broken)) + ' |')
    text += ['', 'No thread was held in these runs, so what the last column shows has come about by itself.']
    (HARNESS / 'trace-coverage.md').write_text('\n'.join(text) + '\n')
    print(text[0])
    return problems


# --- Whether each field is compared ---

OTHER = {'READY': 'STALE', 'STALE': 'ERROR', 'ERROR': 'READY', 'CONFIG': 'READY', 'OTHER': 'ERROR', 'THROWS': 'OTHER',
         'FATAL': 'READY', 'NOT_READY': 'READY', 'success': 'failure', 'reachable': 'success', 'failure': 'reachable',
         'trip': 'reset', 'reset': 'resetIfOpenedBy', 'resetIfOpenedBy': 'reset', 'transitionToHalfOpen': 'trip',
         'recordSuccess': 'recordFailure', 'recordFailure': 'recordSuccess', 'recordReachable': 'recordSuccess',
         'Failures': 'External', 'External': 'Polled', 'Polled': 'External', 'none': 'Failures',
         'Closed': 'Open', 'Open': 'Closed', 'HalfOpen': 'Closed'}
NOT_COMPARED = {'tag', 'event', 'tid', 'start', 'end', 'startNanos', 'endNanos'}


def other(value, record, records):
    if isinstance(value, bool):
        return not value
    if isinstance(value, int):
        return value + 1
    # `of` names a caller: another one, or one there is not.
    return OTHER.get(value) or next((r['tid'] for r in records if r['tid'][0] == 'c' and r['tid'] != value), 'c0')


def leaves(value, path=()):
    for key, v in value.items():
        if path or key not in NOT_COMPARED:
            yield from leaves(v, path + (key,)) if isinstance(v, dict) else [(path + (key,), v)]


def ignored(record, path):
    """The time in a circuit that no deadline is measured from: 0 in the code, and no age in the model."""
    if path[-1] != 'since':
        return False
    circuit = (record if len(path) == 1 else record[path[0]])['circuit']
    return circuit['kind'] == 'Closed' or (circuit['kind'] == 'HalfOpen' and not circuit['probing'])


def check_fields():
    of_actions = {a for a, *_ in ACTIONS}
    chosen = {}   # (event, path) -> the shortest trace that has it, and the record
    for file in sorted(TRACES.glob('*.ndjson'), key=lambda f: f.stat().st_size):
        config, records = load(file)
        for n, r in enumerate(records):
            # A caller that loses the slot reads the ticker once more than it uses: only a lower bound is compared then.
            lost = r.get('takes') and not any(a is r and b['won'] for a, b in next_to(records, 'AcquireRead', 'AcquireCas'))
            if config['watched'] and r['event'] in of_actions and not re.match(UNORDERED, file.stem):
                for path, value in leaves(r):
                    if not ignored(r, path) and not (lost and path == ('at',)):
                        chosen.setdefault((r['event'], path), (file, n))
    problems = []
    with tempfile.TemporaryDirectory() as d:
        copies = []
        for (event, path), (file, n) in sorted(chosen.items()):
            config, records = load(file)
            changed = copy.deepcopy(records)
            at = changed[n]
            for key in path[:-1]:
                at = at[key]
            at[path[-1]] = other(at[path[-1]], changed[n], records)
            name = f'{event}.{".".join(path)}'
            copies.append((name, pathlib.Path(d, name + '.ndjson')))
            copies[-1][1].write_text(''.join(json.dumps(r) + '\n' for r in [config, *changed]))
        for (name, _), (accepted, _, _) in zip(copies, validate([f for _, f in copies])):
            if accepted:
                problems.append(f'{name} is not compared: a changed one is accepted')
        print(f'{len(copies) - len(problems)} of {len(copies)} changed copies are rejected')
    return problems


found = check_fields() if sys.argv[1:] == ['--fields'] else audit()
print(*found, sep='\n', end='\n' if found else '')
sys.exit(1 if found else 0)
