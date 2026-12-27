"""Put each fixed lifecycle bug back into the model and check that TLC reports an invariant violated for it; then put
each bug in an optional branch's guards in and check that TLC reports its invariant violated on the branch's cfg; then put
each evaluation bug in and check that TLC reports its invariant violated on Evaluation.cfg; then put each progress bug
in and check that TLC reports its recovery property violated under FairSpec.

Usage: python3 mutants.py <path to tla2tools.jar>.  Exits non-zero when a mutant goes uncaught.
"""
import os, re, subprocess, sys, tempfile

here = os.path.dirname(os.path.abspath(__file__))
spec = open(os.path.join(here, 'Lifecycle.tla')).read()

mutants = {
    # The swap body is interruptible: an interrupt of the caller skips the outcome and the rollback.
    'the swap body is interruptible': (
        'Interruptible == {}',
        'Interruptible == {"bind", "wait"}'),
    # The re-read of the slot after the outcome is interruptible: an interrupt skips it.
    'the reconcile is interruptible': (
        'Interruptible == {}',
        'Interruptible == {"reconcile"}'),
    # An interrupted swap does not drop its gate.
    'an interrupted swap leaves its gate up': [
        ('Interruptible == {}', 'Interruptible == {"reconcile"}'),
        ("    /\\ gate' = FALSE /\\ lock' = \"free\" /\\ swap' = None\n    /\\ UNCHANGED << status, installed,",
         "    /\\ lock' = \"free\" /\\ swap' = None\n    /\\ UNCHANGED << gate, status, installed,"),
    ],
    # A failed swap always rolls back, even onto a provider whose initialize() still runs.
    'a failed swap rolls back onto a provider still initializing': (
        '    /\\ ~(pending = swap.prev /\\ sdk[swap.prev] = "NOT_READY")\n    /\\ ok \\/ r',
        '    /\\ ok \\/ r'),
    # Shutdown does not wait for a swap in flight.
    'shutdown does not wait for a swap in flight': (
        'ShutdownStart ==\n    /\\ lock = "free"\n    /\\ lock\' = "shutdown"',
        'ShutdownStart ==\n    /\\ lock # "shutdown"\n    /\\ lock\' = IF lock = "swap" THEN lock ELSE "shutdown"'),
    # STALE moves the status only from Ready.
    'STALE moves the status only from Ready': (
        'IF s \\in {"NotReady", "Ready", "Error"} THEN "Stale" ELSE s',
        'IF s \\in {"Ready"} THEN "Stale" ELSE s'),
    # A successful swap always ends Ready.
    'a swap into a STALE provider ends Ready': (
        '    /\\ status\' = StatusOf(sdk[swap.new])',
        '    /\\ status\' = "Ready"'),
    # A timed-out swap forgets the provider it replaced.
    'a timed-out swap forgets the provider it replaced': (
        '    /\\ orphans\' = IF owns /\\ swap.prev # swap.new THEN orphans \\cup {Watch(swap.prev, swap.new)} ELSE orphans',
        '    /\\ orphans\' = orphans'),
    # The bridge applies the event's own type instead of the SDK's state for the slot.
    'the status follows the event type, not the SDK state': (
        '         ELSE Apply(status, sdk[bound])',
        '         ELSE Apply(status, ev.e)'),
    # A swap does not read the SDK state once its gate drops.
    'a swap does not read the SDK state after its gate drops': (
        '    /\\ status\' = IF sdk[bound] = "NOT_READY" THEN status ELSE Apply(status, sdk[bound])',
        '    /\\ status\' = status'),
    # The swap's wait reads an ERROR the new provider reports right after initializing as a failed initialize().
    'a swap reads an error after initialize() returned as a failed initialization': [
        ('    /\\ sdk[swap.new] \\in {"READY", "STALE"} \\/ (ran[swap.new] /\\ sdk[swap.new] \\in {"ERROR", "FATAL"})',
         '    /\\ sdk[swap.new] \\in {"READY", "STALE"}'),
        ('SwapRollback(ok, r, early) ==\n    /\\ swap # None /\\ swap.phase = "wait"\n'
         '    /\\ sdk[swap.new] \\in {"ERROR", "FATAL"} /\\ ~ran[swap.new]\n',
         'SwapRollback(ok, r, early) ==\n    /\\ swap # None /\\ swap.phase = "wait"\n'
         '    /\\ sdk[swap.new] \\in {"ERROR", "FATAL"}\n'),
        # The evaluation check's view of the rollback (RollingBack) mirrors SwapRollback's guard.
        ('RollingBack ==\n    /\\ swap # None /\\ swap.phase = "wait"\n'
         '    /\\ sdk[swap.new] \\in {"ERROR", "FATAL"} /\\ ~ran[swap.new]\n',
         'RollingBack ==\n    /\\ swap # None /\\ swap.phase = "wait"\n'
         '    /\\ sdk[swap.new] \\in {"ERROR", "FATAL"}\n'),
        ('    /\\ sdk[swap.new] \\in {"ERROR", "FATAL"} /\\ ~ran[swap.new]\n    /\\ pending',
         '    /\\ sdk[swap.new] \\in {"ERROR", "FATAL"}\n    /\\ pending'),
    ],
    # The rollback's wait reads an ERROR the restored provider reports right after initializing as a failed
    # rollback, whose cleanup shuts the failed provider down after the SDK already did.
    'a rollback reads an error after initialize() returned as a failed rollback': (
        "       /\\ IF ok THEN UNCHANGED << shuts, shutOutcome >> ELSE CallShutdown(failed)",
        "       /\\ IF ok /\\ r \\notin {\"ERROR\", \"FATAL\"} THEN UNCHANGED << shuts, shutOutcome >> ELSE CallShutdown(failed)"),
    # The watcher of a timed-out swap's provider reads an ERROR it reports right after initializing as a failed one.
    'the orphan watcher reads an error after initialize() returned as a failed one': (
        'Released(o) == View(o) \\in {"READY", "STALE"} \\/ RanView(o)',
        'Released(o) == View(o) \\in {"READY", "STALE"}'),
    # A swap after shutdown is not refused, and revives the instance.
    'a swap after shutdown is not refused': (
        '    /\\ lock = "free" /\\ ~shutDown /\\ ~closed /\\ ~Settling\n    /\\ p # bound /\\ inits[p] = 0',
        '    /\\ lock = "free" /\\ ~closed /\\ ~Settling\n    /\\ p # bound /\\ inits[p] = 0'),
    # A failed swap that never bound its provider reads a still-initializing previous provider as Ready.
    'a failed swap that never bound reads a still-initializing provider as Ready': (
        '    /\\ status\' = swap.before\n',
        '    /\\ status\' = IF sdk[swap.prev] = "NOT_READY" THEN "Ready" ELSE swap.before\n'),
    # The async build does not record its provider as initializing, so a failed swap rolls back onto it.
    'the async build does not record its provider as initializing': (
        '    /\\ swap = None\n    /\\ pending = P0\n',
        '    /\\ swap = None\n    /\\ pending = None\n'),
    # The scope close does not wait for a swap in flight.
    'the scope close does not wait for a swap in flight': (
        'ScopeClose ==\n    /\\ lock = "free" /\\ ~closed',
        'ScopeClose ==\n    /\\ ~closed'),
    # A swap after the scope close is not refused.
    'a swap after the scope close is not refused': (
        '    /\\ lock = "free" /\\ ~shutDown /\\ ~closed /\\ ~Settling\n    /\\ p # bound /\\ inits[p] = 0',
        '    /\\ lock = "free" /\\ ~shutDown /\\ ~Settling\n    /\\ p # bound /\\ inits[p] = 0'),
    # A provider whose earlier initialize() still runs is installed again (refuseStillInitializing removed).
    'a provider still initializing is installed again': (
        '    /\\ p # bound /\\ inits[p] = 0\n',
        '    /\\ p # bound\n'),
    # A provider a timed-out swap's entry still holds is installed again (refusePendingOrphan removed).
    'a provider a timed-out swap still holds is installed again': (
        '    /\\ ~\\E o \\in orphans : o.prev = p\n',
        ''),
    # A provider that a registration still initializing replaced is installed again (refuseReplacedByPendingInit
    # removed): an instance that shares its API, which records no orphans, gets it shut down by the SDK.
    'a provider a registration still initializing replaced is installed again': (
        '    /\\ ~\\E q \\in All : prevOf[q] = p /\\ inits[q] > 0\n',
        ''),
    # A provider the SDK's executor has yet to shut down is installed again (Admit's wait elapses at its bound and the swap
    # proceeds, as before the owed mark refused it): the shutdown queued for its old registration reaches the new one.
    'a provider whose queued shutdown has not run is installed again': (
        '    /\\ ~oldPending[p]\n',
        ''),
    # A rollback refused before it binds leaves the previous provider installed while the slot binds the failed one:
    # the refs and the SDK's routing disagree, and nothing shuts the failed provider down.
    'a refused rollback keeps the previous provider installed': (
        "    /\\ installed' = swap.new\n    /\\ status' = \"Error\"\n",
        "    /\\ installed' = swap.prev\n    /\\ status' = \"Error\"\n"),
    # A rollback refused before it binds leaves the previous provider running, bound nowhere.
    'a refused rollback does not shut the previous provider down': (
        '    /\\ IF owns THEN CallShutdown(swap.prev) ELSE UNCHANGED << shuts, shutOutcome >>\n',
        '    /\\ UNCHANGED << shuts, shutOutcome >>\n'),
    # The gate never goes up.
    'no swap gate': (
        '    /\\ gate\' = TRUE\n    /\\ status\' = "NotReady"',
        '    /\\ gate\' = FALSE\n    /\\ status\' = "NotReady"'),
}

# Bugs in the optional branches' guards: each must make TLC report the named invariant violated on the cfg that turns its
# branch on (Branches.cfg or Siblings.cfg).
branches = {
    # The watcher's own shutdown is taken as the SDK's: a swap back no longer waits for the SDK's call still queued, which
    # then reaches the provider's new registration.  The bind already puts the provider both bound and owed that call
    # (TearDownOnce), one step before the call lands (BoundNotShutDown); TLC reports the first it reaches.
    "the watcher's own shutdown counts as the SDK's": ('Branches.cfg', ('TearDownOnce', 'BoundNotShutDown'), [
        ('    /\\ ~oldPending[p]\n', '    /\\ (~oldPending[p] \\/ shuts[p] >= 1)\n'),
    ]),
    # A provider whose shutdown() still runs is installed again (StillShuttingDown removed).
    'a provider whose shutdown is still running is installed again': ('Branches.cfg', 'BoundNotShuttingDown', [
        ('    /\\ ~running[p]\n', ''),
    ]),
    # The bind does not read a sibling's queued shutdown: a swap that started before the sibling moved off the provider
    # binds it, and the SDK's call for the sibling's slot reaches it.
    "the bind does not read a sibling's queued shutdown": ('Siblings.cfg', 'BoundNotShutDown', [
        ('    /\\ ~sibPending[swap.new]\n', ''),
    ]),
    # Neither the swap nor the bind reads it.  The swap's own refusal alone is not a mutant: the bind refuses the same
    # swap later, so removing only the earlier refusal changes no state an invariant reads.
    "no check reads a sibling's queued shutdown": ('Siblings.cfg', 'BoundNotShutDown', [
        ('    /\\ ~sibPending[p]\n', ''),
        ('    /\\ ~sibPending[swap.new]\n', ''),
    ]),
    # A build the API's owner retired while it waited is seeded, and a shut-down instance reports a serving status.
    'a build retired while it waits is seeded': ('Siblings.cfg', 'FinalNotReady', [
        ('IF status = "NotReady" /\\ ~shutDown /\\ ~closed THEN StatusOf(sdk[bound])', 'IF status = "NotReady" THEN StatusOf(sdk[bound])'),
    ]),
}

# Progress bugs: each must make TLC report the named temporal property violated under FairSpec (Liveness.cfg's bounds,
# checked against that property alone, so the violation is that property's).
liveness = {
    # The wait for a new provider has no timeout: a provider whose initialize() never returns holds the swap forever.
    'a swap waits for a hanging initialize() without a timeout': ('SwapEnds', [
        ('    \\/ SdkBind \\/ SdkBindFail \\/ SwapDone \\/ SwapTimeout \\/ SwapFailNoRollback',
         '    \\/ SdkBind \\/ SdkBindFail \\/ SwapDone \\/ SwapFailNoRollback'),
        ('    \\/ SwapTimeout\n', ''),
    ]),
    # The teardown waits for every orphan to settle, which a provider that never settles holds back forever.
    'shutdown waits for the orphans to settle': ('ShutdownEnds', [
        ('ShutdownDone ==\n    /\\ lock = "shutdown"\n', 'ShutdownDone ==\n    /\\ lock = "shutdown" /\\ orphans = {}\n'),
    ]),
    # A watch that resolved is never acted on.
    'a resolved orphan is never settled': ('OrphansSettleOrTearDown', [
        ('OrphanResolved(o) ==\n    /\\ o \\in orphans\n', 'OrphanResolved(o) ==\n    /\\ FALSE /\\ o \\in orphans\n'),
    ]),
}

# A progress bug that needs a provider whose shutdown() hangs: checked on ShutdownsLiveness.cfg, whose providers may.
shutdown_liveness = {
    # The teardown waits for a hung shutdown() without a bound: a provider that never returns from it holds the
    # shutdown forever.
    'the teardown waits for a hung shutdown without a bound': ('ShutdownEnds', [
        ('TearDown ==\n    /\\ ~Settling\n',
         'TearDown ==\n    /\\ ~Settling /\\ \\A p \\in TearDownShuts : shutBehaviour[p] # "hangs"\n'),
    ]),
}

# Shutdown bugs: each must make TLC report the named invariant violated on Shutdowns.cfg, whose providers may throw or
# hang.  NoRetryAfterFailure is implied by ShutDownAtMostOnce while a failed call counts like any other, so TLC reports
# whichever its workers reach first.
shutdowns = {
    # A shutdown that threw or timed out is called again at the scope close.
    'a failed shutdown is retried at scope close': (('ShutDownAtMostOnce', 'NoRetryAfterFailure'), [
        ('    /\\ IF shutDown \\/ ~owns\n         THEN UNCHANGED << shuts, shutOutcome, oldPending, inits, orphans >>\n',
         '    /\\ IF shutDown \\/ ~owns\n         THEN CallShutdowns({p \\in All : shutOutcome[p] \\in {"threw", "timedOut"}})'
         ' /\\ UNCHANGED << oldPending, inits, orphans >>\n'),
    ]),
    # A shutdown() that throws stops the teardown: the providers after it are never shut down.
    'a throwing shutdown stops the teardown': ('ClosedCleanly', [
        ('    /\\ CallShutdowns(TearDownShuts)\n',
         '    /\\ CallShutdowns({p \\in TearDownShuts : shutBehaviour[p] # "throws"})\n'),
    ]),
}

# Evaluation bugs: each must make TLC report the named invariant violated on Evaluation.cfg.  Moving the generation's
# write (to the SDK registration, or to the gate's drop) is not one: the gate covers every moment a new provider can be
# bound before its outcome, so the generation only has to move while the gate is up (README.md, "Evaluation").  Nor is
# a re-check that reads only the generation, now that the check reads the gate: an evaluation that passed the check
# started with the gate down, so a gate up at its re-check means a swap started since, which moved the generation.
evaluation = {
    # The answer is returned without the re-check.  It breaks both invariants, and TLC's workers report whichever
    # violation they reach first.
    'an evaluation returns without the re-check': (('NoAnswerDuringSwap', 'NoRejectedAnswer'), [
        ('IF Gen = @.gen0 /\\ ~gate', 'IF TRUE'),
    ]),
    # The check lets an evaluation through while a swap runs: one started during a failed swap's rollback, with status
    # Error and the slot still on the failed provider, is answered by it.
    'the check lets an evaluation through while a swap runs': ('NoRejectedAnswer', [
        (' \\/ gate THEN "refused"', ' THEN "refused"'),
    ]),
    # The re-check reads only the gate: a swap that starts and ends inside the window leaves the old provider's answer.
    'the re-check reads only the gate': ('NoRejectedAnswer', [
        ('IF Gen = @.gen0 /\\ ~gate', 'IF ~gate'),
    ]),
}

jar = os.path.abspath(sys.argv[1]) if len(sys.argv) > 1 else os.path.join(here, 'tla2tools.jar')
cfg = open(os.path.join(here, 'Lifecycle.cfg')).read()
live_cfg = open(os.path.join(here, 'Liveness.cfg')).read()
eval_cfg = open(os.path.join(here, 'Evaluation.cfg')).read()
shut_cfg = open(os.path.join(here, 'Shutdowns.cfg')).read()
shut_live_cfg = open(os.path.join(here, 'ShutdownsLiveness.cfg')).read()
missed = []


def mutate(name, edits):
    mutated = spec
    for old, new in (edits if isinstance(edits, list) else [edits]):
        if mutated.count(old) != 1:
            sys.exit(f'{name}: the mutation no longer applies to Lifecycle.tla; update mutants.py')
        mutated = mutated.replace(old, new)
    return mutated


def tlc(mutated, config, deadlock):
    with tempfile.TemporaryDirectory() as d:
        open(os.path.join(d, 'Lifecycle.tla'), 'w').write(mutated)
        open(os.path.join(d, 'Lifecycle.cfg'), 'w').write(config)
        args = ['java', '-XX:+UseParallelGC', '-cp', jar, 'tlc2.TLC', '-workers', 'auto']
        args += (['-deadlock'] if deadlock else []) + ['-config', 'Lifecycle.cfg', 'Lifecycle.tla']
        return subprocess.run(args, cwd=d, capture_output=True, text=True).stdout


for name, edits in mutants.items():
    out = tlc(mutate(name, edits), cfg, deadlock=True)
    m = re.search(r'Invariant (\w+) is violated', out)
    if m:
        print(f'{name}: caught by {m.group(1)}')
    else:
        print(f'{name}: NOT CAUGHT\n{out[-600:]}')
        missed.append(name)

for name, (invs, edits) in shutdowns.items():
    invs = invs if isinstance(invs, tuple) else (invs,)
    out = tlc(mutate(name, edits), shut_cfg, deadlock=True)
    m = re.search(r'Invariant (\w+) is violated', out)
    if m and m.group(1) in invs:
        print(f'{name}: caught by {m.group(1)}')
    else:
        print(f'{name}: NOT CAUGHT by {" or ".join(invs)}: {m.group(1) if m else "no violation"}\n{out[-600:]}')
        missed.append(name)

for name, (config, invs, edits) in branches.items():
    invs = invs if isinstance(invs, tuple) else (invs,)
    out = tlc(mutate(name, edits), open(os.path.join(here, config)).read(), deadlock=True)
    m = re.search(r'Invariant (\w+) is violated', out)
    if m and m.group(1) in invs:
        print(f'{name}: caught by {m.group(1)} on {config}')
    else:
        print(f'{name}: NOT CAUGHT by {" or ".join(invs)} on {config}: {m.group(1) if m else "no violation"}\n'
              f'{out[-600:]}')
        missed.append(name)

for name, (invs, edits) in evaluation.items():
    invs = invs if isinstance(invs, tuple) else (invs,)
    out = tlc(mutate(name, edits), eval_cfg, deadlock=True)
    m = re.search(r'Invariant (\w+) is violated', out)
    if m and m.group(1) in invs:
        print(f'{name}: caught by {m.group(1)}')
    else:
        print(f'{name}: NOT CAUGHT by {" or ".join(invs)}: {m.group(1) if m else "no violation"}\n{out[-600:]}')
        missed.append(name)

for name, (prop, edits) in list(liveness.items()) + list(shutdown_liveness.items()):
    base = shut_live_cfg if name in shutdown_liveness else live_cfg
    config = re.sub(r'PROPERTIES\n(    \w+\n)+', f'PROPERTIES\n    {prop}\n', base)
    out = tlc(mutate(name, edits), config, deadlock=True)
    # TLC 1.7.4 prints "Temporal properties were violated."; later versions name the property.  The configuration checks
    # only `prop`, so either wording is its violation.
    m = re.search(r'Temporal (?:properties were|property (\w+) was) violated', out)
    if m and m.group(1) in (None, prop):
        print(f'{name}: caught by {prop}')
    else:
        print(f'{name}: NOT CAUGHT by {prop}\n{out[-600:]}')
        missed.append(name)
sys.exit(1 if missed else 0)
