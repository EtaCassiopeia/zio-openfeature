#!/usr/bin/env python3
"""Run base.tla's configurations, witnesses, mutants, fixes and trace fixtures, and require exactly the expected verdict
of each.

Usage: python3 basecheck.py <path to tla2tools.jar> [configs|witnesses|mutants|fixes|traces|slow]...
       (all but `slow` by default)

  configs    every MC*.cfg, base.cfg and RefinesCaching.cfg: which hold, and which violation the others stop at
  witnesses  the steps the holding configurations rely on do happen, and which limits belong to zio-cache or the docs
  mutants    each guard of the code taken out of the model is caught, so the properties that hold are not vacuous
  fixes      the model with a finding's candidate fix: the configurations that the finding violates hold, and what one of
             the two for D-1 and D-2 leaves open
  traces     Trace.tla accepts every trace-fixtures/accept-* (recorded from the code) and rejects every reject-* (one
             fact altered), and the recording of each finding ends in a state that breaks its invariant; needs
             CommunityModules-deps.jar beside tla2tools.jar
  slow       MC_hunt_combined.cfg, 57 million states: some 20 minutes

Two TLC runs at a time.  The mutants reuse the supplied cachingcheck.py's `edit`; Caching.tla is not touched.
"""
import concurrent.futures
import os
import re
import subprocess
import sys
import tempfile

here = os.path.dirname(os.path.abspath(__file__))
supplied = os.path.join(here, '..', '..', '..', 'caching')
sys.path.insert(0, supplied)
sys.dont_write_bytecode = True

from cachingcheck import edit  # noqa: E402

jar = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else 'tla2tools.jar')
wanted = sys.argv[2:] or ['configs', 'witnesses', 'mutants', 'fixes', 'traces']


def read(name):
    folder = supplied if name == 'Caching.tla' else here
    return open(os.path.join(folder, name)).read()


def tlc(module, cfg, base=None):
    """TLC's verdict on `module` with the text `cfg`: the violated property, 'deadlock', 'ok' or 'error'."""
    with tempfile.TemporaryDirectory() as d:
        for name in ('MC.tla', 'RefinesCaching.tla', 'Caching.tla'):
            open(os.path.join(d, name), 'w').write(read(name))
        open(os.path.join(d, 'base.tla'), 'w').write(base or read('base.tla'))
        open(os.path.join(d, 'run.cfg'), 'w').write(cfg)
        out = subprocess.run(['java', '-XX:+UseParallelGC', '-Xmx5G', '-cp', jar, 'tlc2.TLC', '-workers', '5',
                              '-config', 'run.cfg', module + '.tla'], cwd=d, capture_output=True, text=True).stdout
    return verdict_of(out), out


def verdict_of(out):
    found = re.findall(r'Invariant (\w+) is violated|Temporal property (\w+) was violated|(Deadlock) reached', out)
    if found:
        return next(x for x in found[0] if x)
    if 'TRACE REJECTED' in out:
        return 'rejected'
    return 'ok' if 'Model checking completed. No error has been found.' in out else 'error'


def validate(_, cfg, fixture):
    """TLC's verdict on one recording: 'ok' (accepted), 'rejected', or the violated invariant."""
    with tempfile.TemporaryDirectory() as d:
        for name in ('base.tla', 'Trace.tla'):
            open(os.path.join(d, name), 'w').write(read(name))
        open(os.path.join(d, 'run.cfg'), 'w').write(cfg)
        jars = os.pathsep.join([jar, os.path.join(os.path.dirname(jar), 'CommunityModules-deps.jar')])
        out = subprocess.run(['java', '-XX:+UseParallelGC', '-cp', jars, 'tlc2.TLC', '-config', 'run.cfg', 'Trace.tla'],
                             cwd=d, env={**os.environ, 'JSON': os.path.join(fixtures, fixture)}, capture_output=True,
                             text=True).stdout
    return verdict_of(out), out


def only(cfg_name, invariant, **constants):
    """The configuration `cfg_name` with one invariant and some constants replaced."""
    return replaced(re.sub(r'INVARIANTS\n.*', f'INVARIANTS\n    {invariant}\n', read(cfg_name), flags=re.S), constants)


def all_on(cfg_name, **constants):
    """The configuration `cfg_name` with every invariant it lists as off switched on, and some constants replaced."""
    return replaced(re.sub(r'^    \\\* off: (\w+).*$', r'    \1', read(cfg_name), flags=re.M), constants)


def replaced(text, constants):
    for name, value in constants.items():
        text, n = re.subn(rf'^    {name} = .*$', f'    {name} = {value}', text, flags=re.M)
        if n != 1:
            raise SystemExit(f'no constant {name}')
    return text


CONFIGS = {   # expected verdict
    'base.cfg': 'ok', 'MC.cfg': 'ok', 'RefinesCaching.cfg': 'ok',
    'MC_hunt_s1_expiry_eviction.cfg': 'ok', 'MC_hunt_s1_cache_races.cfg': 'ok', 'MC_hunt_s1_cache_races_live.cfg': 'ok',
    'MC_hunt_s2_interrupted_joiner.cfg': 'SingleFlight',                    # D-1
    'MC_hunt_s2_interrupted_joiner_c1.cfg': 'CachedReadsNeverGoBack',       # D-1
    'MC_hunt_s2_interrupted_joiner_c2.cfg': 'ok',
    'MC_hunt_s2_shared_failure.cfg': 'SingleFlight',                        # D-2
    'MC_hunt_s2_shared_failure_c1.cfg': 'CachedReadsNeverGoBack',           # D-2
    'MC_hunt_s2_shared_failure_c2.cfg': 'ok',
    'MC_hunt_s3_events.cfg': 'ok', 'MC_hunt_s3_handler_reads.cfg': 'ok',
    'MC_hunt_s4_shutdown_direct.cfg': 'NoCacheAcrossShutdown',              # D-5
    'MC_hunt_s4_shutdown_direct_c1.cfg': 'ok', 'MC_hunt_s4_shutdown_direct_bad.cfg': 'ok',
    'MC_hunt_s5_second_shutdown.cfg': 'ShutdownWaits',                      # D-3
    'MC_hunt_s5_second_shutdown_c1.cfg': 'NothingReemittedAfterShutdown',   # D-3
    'MC_hunt_s5_second_shutdown_c2.cfg': 'ok', 'MC_hunt_s5_second_shutdown_live.cfg': 'ok',
    'MC_hunt_s6_init_shutdown.cfg': 'NoInitAfterShutdown',                  # D-4
    'MC_hunt_s6_init_shutdown_c1.cfg': 'ok',
}
SLOW = {'MC_hunt_combined.cfg': 'ok'}

S1, S3, READS, S4, S6 = ('MC_hunt_s1_expiry_eviction.cfg', 'MC_hunt_s3_events.cfg', 'MC_hunt_s3_handler_reads.cfg',
                         'MC_hunt_s4_shutdown_direct_c1.cfg', 'MC_hunt_s6_init_shutdown_c1.cfg')
QUIET = dict(MaxEmits=0, EmitKinds='{}')   # no invalidation
WITNESSES = [
    ('a read meets an expired entry and drops it', only(S1, 'NoExpiredRead'), 'NoExpiredRead'),
    # Expiry alone only makes a later read miss: one lookup at a time, and no cached read goes back.
    ('expiry alone never runs two lookups at once', only(S1, 'NoOverlapAtAll', EvictLimit=0, **QUIET), 'ok'),
    ('expiry alone never lets a cached read go back', only(S1, 'NeverGoesBackAtAll', EvictLimit=0, **QUIET), 'ok'),
    # zio-cache's own limits: it evicts a pending entry like any other, and writes back unconditionally.
    ('evicting a pending entry runs two lookups at once', only(S1, 'NoOverlapAtAll', ExpireLimit=0, **QUIET),
     'NoOverlapAtAll'),
    ('evicting a pending entry lets a cached read go back', only(S1, 'NeverGoesBackAtAll', ExpireLimit=0, **QUIET),
     'NeverGoesBackAtAll'),
    # An invalidation's clear also drops a lookup that started between its two steps: one more call, once.
    ('an invalidation runs a second lookup beside one it dropped', only(READS, 'NoOverlapAtAll'), 'NoOverlapAtAll'),
    ('a lookup in flight strands its write under the old epoch', only(READS, 'NoStrandedWrite'), 'NoStrandedWrite'),
    ('an evaluation is held to an invalidation or an event', only(READS, 'NoReadHeldToAnEvent'), 'NoReadHeldToAnEvent'),
    ('a callback that ends after the lane closed drops its event', only(S3, 'NoEventDropped'), 'NoEventDropped'),
    # The documented limit: callbacks that overlap can enqueue in the other order (docs/extras.md).
    ('overlapping callbacks can swap two events', only(S3, 'ReemitInEntryOrder'), 'ReemitInEntryOrder'),
    ('an evaluation starts once shutdown() has returned', only(S4, 'NoLateEvaluation'), 'NoLateEvaluation'),
    ('initialize() is refused after shutdown()', only(S6, 'NoRefusedInit'), 'NoRefusedInit'),
]

MUTANTS = [   # (what the code would be without its guard, configuration, expected violation, edits)
    ('the epoch is dropped from the key, against an event', READS, 'NoStaleAfterInvalidate',
     [("ck' = [ck EXCEPT ![c] = epoch]", "ck' = [ck EXCEPT ![c] = 0]")]),
    ('the epoch is dropped from the key, against shutdown() and invalidateAll', S4, 'NoStaleAfterInvalidate',
     [("ck' = [ck EXCEPT ![c] = epoch]", "ck' = [ck EXCEPT ![c] = 0]")]),
    ('a config event is handed to the lane without invalidating', READS, 'InvalidateBeforeReemit',
     [('!.st = IF em[e].kind = "config" THEN "bump" ELSE "enqueue"', '!.st = "enqueue"')]),
    ('a failed or DEFAULT result is not removed', 'MC_hunt_s1_cache_races.cfg', 'NoCachedFailure',
     [('map\' = IF got[c].res # "ok" THEN [map EXCEPT ![ck[c]] = Absent] ELSE map', "map' = map")]),
    ('a joiner keeps the failure it shared', 'MC_hunt_s1_cache_races.cfg', 'JoinersGetARun',
     [('IF got[c].res = "fail" /\\ ~ran[c] THEN "retry" ELSE "ret"', '"ret"')]),
    ('shutdown() leaves the lane open', S3, 'NothingReemittedAfterShutdown', [("laneOpen' = FALSE", "laneOpen' = TRUE")]),
    ('close() does not wait for the queue', S3, 'NothingReemittedAfterShutdown',
     [('/\\ spc[s] = "drain"\n    /\\ laneQ = << >>', '/\\ spc[s] = "drain"')]),
    ('the lane delivers its newest event first', S3, 'ReemitInReceivedOrder',
     [('Append(laneQ, e)', '<<e>> \\o laneQ')]),
    ('shutdown() keeps the delegate\'s channel', S3, 'OneShutdownRuns',
     [("/\\ shutdownRan' = TRUE\n            /\\ attached' = FALSE",
       "/\\ shutdownRan' = TRUE\n            /\\ attached' = attached")]),
    ('initialize() is not refused after shutdown()', S6, 'OneShutdownRuns',
     [('/\\ IF shutdownRan\n       THEN ipc\'', '/\\ IF FALSE\n       THEN ipc\'')]),
    ('a lookup that lost its entry does not wake its joiners', 'MC_hunt_s1_cache_races_live.cfg', 'EvaluationsReturn',
     [("/\\ promise' = [promise EXCEPT ![c] = got[c]]",
       "/\\ promise' = IF map[ck[c]] = Pending(c) THEN [promise EXCEPT ![c] = got[c]] ELSE promise")]),
    ('a closed lane does not deliver what it holds', 'MC_hunt_s5_second_shutdown_live.cfg', 'ShutdownReturns',
     [('/\\ laneQ # << >>\n', '/\\ laneQ # << >> /\\ laneOpen\n')]),
]

REMOVE = "map' = [map EXCEPT ![ck[c]] = Absent]"
TAIL = 'map\' = IF got[c].res # "ok" THEN [map EXCEPT ![ck[c]] = Absent] ELSE map'
# D-1, D-2.  An interrupted joiner removes nothing (CP:312), nor does a joiner before its retry (CP:329) ...
JOINERS_KEEP = [(f'/\\ cpc[c] = "{pc}"\n    /\\ {REMOVE}', f'/\\ cpc[c] = "{pc}"\n    /\\ map\' = map')
                for pc in ('await', 'retry')]
# ... and either only the evaluation that ran the lookup removes a result that is not to be kept (CP:312, :317) ...
OWNER_REMOVES = JOINERS_KEEP + [(TAIL, TAIL.replace(' THEN', ' /\\ ran[c] THEN'))]
# ... or none does, because such a result is stored with a time to live already past (Cache.makeWith, ZC:115-122).  It has
# to be negative: with zero the entry is served until the clock moves on (ZC:292).
NO_TTL = JOINERS_KEEP + [
    (TAIL, "map' = map"),
    ("map' = [map EXCEPT ![ck[c]] = Complete(got[c])]",
     'map\' = [map EXCEPT ![ck[c]] = [Complete(got[c]) EXCEPT !.old = got[c].res # "ok"]]'),
    ('map[k].exit.res # "ok" => cpc[map[k].exit.by] = "tail"', 'map[k].exit.res # "ok" => map[k].old')]
# D-3.  A later shutdown() returns once the first has.
SHUTDOWN_WAITS = [
    ('THEN /\\ spc\' = [spc EXCEPT ![s] = "skipped"]',
     'THEN /\\ spc\' = [spc EXCEPT ![s] = IF \\E t \\in Stoppers : spc[t] = "ret" THEN "skipped" ELSE "waits"]'),
    ('/\\ spc[s] = "super"\n    /\\ spc\' = [spc EXCEPT ![s] = "ret"]',
     '/\\ spc[s] = "super"\n    /\\ spc\' = [t \\in Stoppers |-> IF t = s THEN "ret"\n'
     '                                       ELSE IF spc[t] = "waits" THEN "skipped" ELSE spc[t]]'),
    ('                                       "ret", "skipped"}',
     '                                       "ret", "skipped", "waits"}'),
    ('spc[s] \\notin {"enter", "skipped"} /\\ spc[t] \\notin {"enter", "skipped"}',
     'spc[s] \\notin {"enter", "skipped", "waits"} /\\ spc[t] \\notin {"enter", "skipped", "waits"}')]
# D-5.  An evaluation that finds the wrapper shut down, once its key has the epoch, calls the delegate past the cache.
BYPASS = [('CASE entry.st = "absent" ->                       \\* putIfAbsent(Pending)',
           'CASE shutdownRan -> cpc\' = [cpc EXCEPT ![c] = "reval"] /\\ UNCHANGED <<map, joined, got>>\n'
           '         [] entry.st = "absent" ->                       \\* putIfAbsent(Pending)')]

S2 = [   # the configurations that D-1 and D-2 violate, with every invariant on
    ('MC_hunt_s2_interrupted_joiner.cfg', all_on('MC_hunt_s2_interrupted_joiner.cfg')),
    ('MC_hunt_s2_interrupted_joiner_c1.cfg', all_on('MC_hunt_s2_interrupted_joiner_c1.cfg')),
    ('MC_hunt_s2_shared_failure.cfg', all_on('MC_hunt_s2_shared_failure.cfg')),
    ('MC_hunt_s2_shared_failure_c1.cfg', all_on('MC_hunt_s2_shared_failure_c1.cfg')),
]
RACES = ('MC_hunt_s1_cache_races.cfg and an interrupt',   # zio-cache's and the invalidation's removals beside them
         all_on('MC_hunt_s1_cache_races.cfg', InterruptLimit=1, BadLimit=1))
# What "only the owner removes" leaves open: an entry that is gone before its owner removes it, so that the removal takes
# the next caller's.  It goes by its ttl, by an eviction, or by the clear of an invalidation that raised the epoch before
# the owner's evaluation began.  Each alone still breaks both invariants.  Without them an interrupt and a bad result do
# not, and the other change holds with each.
FOUR = 'MC_hunt_s2_interrupted_joiner_c1.cfg'
GONE = [('an expiry', {'ExpireLimit': 1}), ('an eviction', {'EvictLimit': 1}), ('an invalidateAll', {'Directs': '{d1}'})]
LEFT_OPEN = [('an interrupt and a bad result', all_on(FOUR, BadLimit=1), 'ok')] + [
    (f'the same and {what}', cfg, broken) for what, on in GONE
    for cfg, broken in ((all_on(FOUR, BadLimit=1, **on), 'SingleFlight'),
                        (replaced(read(FOUR), {'BadLimit': 1, **on}), 'CachedReadsNeverGoBack'))]
CLOSED = [(f'an interrupt, a bad result and {what}', all_on(FOUR, BadLimit=1, **on)) for what, on in GONE]
FIXES = [(f'D-1, D-2: {how}, {name}', cfg, 'ok', edits)
         for how, edits, cfgs in (('only the owner removes', OWNER_REMOVES, S2),
                                  ('already expired', NO_TTL, S2 + CLOSED + [RACES]))
         for name, cfg in cfgs] + [
    (f'D-1, D-2: only the owner removes, {name}', cfg, v, OWNER_REMOVES) for name, cfg, v in LEFT_OPEN] + [
    ('D-3: a later shutdown() waits', all_on('MC_hunt_s5_second_shutdown.cfg'), 'ok', SHUTDOWN_WAITS),
    ('D-5: past the cache once shut down', all_on('MC_hunt_s4_shutdown_direct.cfg'), 'ok', BYPASS),
    ('D-1, D-2, D-3 and D-5 together', all_on('MC_hunt_s5_second_shutdown.cfg', ExpireLimit=1, EvictLimit=1), 'ok',
     NO_TTL + SHUTDOWN_WAITS + BYPASS),
]

fixtures = os.path.join(here, 'trace-fixtures')
ENDS = [   # (recording, invariant its last state breaks)
    ('accept-interrupted-joiner.ndjson', 'EndReadsNeverGoBack'),         # D-1
    ('accept-shared-default.ndjson', 'EndReadsNeverGoBack'),             # D-2
    ('accept-second-shutdown.ndjson', 'EndNothingReemittedLate'),        # D-3
    ('accept-late-init.ndjson', 'EndNoLateInit'),                        # D-4
    ('accept-cached-across-shutdown.ndjson', 'EndNoCacheAcrossShutdown'),   # D-5
]

jobs = []
if 'configs' in wanted:
    missing = {f for f in os.listdir(here) if f.startswith('MC') and f.endswith('.cfg')} - set(CONFIGS) - set(SLOW)
    if missing:
        raise SystemExit(f'no expected verdict for {sorted(missing)}')
    jobs += [(n, tlc, n[:-4] if n in ('base.cfg', 'RefinesCaching.cfg') else 'MC', read(n), None, v)
             for n, v in CONFIGS.items()]
if 'slow' in wanted:
    jobs += [(n, tlc, 'MC', read(n), None, v) for n, v in SLOW.items()]
if 'witnesses' in wanted:
    jobs += [(n, tlc, 'MC', cfg, None, v) for n, cfg, v in WITNESSES]
if 'mutants' in wanted:
    jobs += [(f'mutant: {n}', tlc, 'MC', read(cfg), edit(read('base.tla'), edits, n), v) for n, cfg, v, edits in MUTANTS]
if 'fixes' in wanted:
    jobs += [(f'fix: {n}', tlc, 'MC', cfg, edit(read('base.tla'), edits, n), v) for n, cfg, v, edits in FIXES]
if 'traces' in wanted:
    ends = [i for _, i in ENDS]
    jobs += [(f, validate, 'Trace', read('Trace.cfg'), f, 'ok' if f.startswith('accept-') else 'rejected')
             for f in sorted(os.listdir(fixtures)) if f.endswith('.ndjson')]
    jobs += [(f'{f} breaks {i}', validate, 'Trace', read('Trace.cfg') + f'INVARIANT {i}\n', f, i) for f, i in ENDS]
    # An eviction's second lookup and older answer are zio-cache's: they break none of the invariants.
    jobs += [(f'{f} breaks none of them', validate, 'Trace',
              read('Trace.cfg') + ''.join(f'INVARIANT {i}\n' for i in sorted(set(ends))), f, 'ok')
             for f in ('accept-ordinary.ndjson', 'accept-evicted-pending.ndjson')]

failed = False
with concurrent.futures.ThreadPoolExecutor(2) as pool:
    runs = [(name, expected, pool.submit(check, module, cfg, given)) for name, check, module, cfg, given, expected in jobs]
    for name, expected, run in runs:
        verdict, out = run.result()
        states = re.findall(r'(\d+) distinct states found', out)
        if verdict == expected:
            print(f'{name}: {verdict} ({states[-1] if states else "?"} distinct states)', flush=True)
        else:
            print(f'{name}: expected {expected}, got {verdict}\n{out[-1500:]}', flush=True)
            failed = True
sys.exit(1 if failed else 0)
