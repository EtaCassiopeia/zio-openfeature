#!/usr/bin/env python3
"""Put each bug the evaluation design excludes into Evaluation.tla or TimedCall.tla and check that it is caught.

Usage: python3 mutants.py <path to tla2tools.jar>.  Exits non-zero when one is not caught by the property named for it.
Each runs with that property alone, on the constants of the config named for it.
"""
import os
import re
import subprocess
import sys
import tempfile

here = os.path.dirname(os.path.abspath(__file__))
jar = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else 'tla2tools.jar')
ACTION_PROPERTIES = {'ClosedIsFrozen'}
TEMPORAL = {'BoundedWait'}


def read(name):
    with open(os.path.join(here, name)) as f:
        return f.read()


# Two reads of a pair where the code makes one.
TWO_HOOK_READS = [
    ('''Select(f) ==
    /\\ ev[f].pc = "Select"
''', '''ReadApi(f) ==
    /\\ ev[f].pc = "Select" /\\ Set(f, [ev[f] EXCEPT !.pc = "Select2", !.tiers = <<tiers[1], 0>>])
    /\\ UNCHANGED <<prov, txv, refv, nreads, budget, regv, histv>>

Select(f) ==
    /\\ ev[f].pc = "Select2"
'''),
    ('ELSE "Before", !.tiers = tiers,', 'ELSE "Before", !.tiers = <<ev[f].tiers[1], tiers[2]>>,'),
    ('\\/ Start(f) \\/ Select(f)', '\\/ Start(f) \\/ ReadApi(f) \\/ Select(f)'),
    ('{"Idle", "Select"}', '{"Idle", "Select", "Select2"}'),
]
TWO_CONTEXT_READS = [
    ('!.pc = "Select", !.kind = k', '!.pc = "Merge", !.kind = k'),
    ('''Select(f) ==
    /\\ ev[f].pc = "Select"
''', '''Merge(f) ==
    /\\ ev[f].pc = "Merge" /\\ Set(f, [ev[f] EXCEPT !.pc = "Select", !.levels = <<@[1], levels[2]>>])
    /\\ UNCHANGED <<prov, txv, refv, nreads, budget, regv, histv>>

Select(f) ==
    /\\ ev[f].pc = "Select"
'''),
    ('\\/ Start(f) \\/ Select(f)', '\\/ Start(f) \\/ Merge(f) \\/ Select(f)'),
    ('ev[f].pc /= "Idle" => ev[f].levels', 'ev[f].pc \\notin {"Idle", "Merge"} => ev[f].levels'),
]
TWO_STEP_ABANDON = [
    ('''    /\\ state' = [state EXCEPT ![c] = CASE @ = "NotStarted" -> "Skipped" [] @ = "Running" -> "Abandoned" [] OTHER -> @]
    /\\ Cl(c, IF state[c] = "Running" THEN "increment" ELSE "left")
    /\\ UNCHANGED <<fiber, hung, count, killed>>
''', '''    /\\ IF state[c] = "Running" THEN state' = [state EXCEPT ![c] = "Abandoned"] /\\ Cl(c, "increment")
       ELSE Cl(c, "skipping") /\\ UNCHANGED state
    /\\ UNCHANGED <<fiber, hung, count, killed>>

Skip(c) ==
    /\\ caller[c] = "skipping" /\\ Cl(c, "left")
    /\\ state' = [state EXCEPT ![c] = IF @ = "NotStarted" THEN "Skipped" ELSE @]
    /\\ UNCHANGED <<fiber, hung, count, killed>>
'''),
    ('\\/ Abandon(c) \\/ Increment(c)', '\\/ Abandon(c) \\/ Skip(c) \\/ Increment(c)'),
]

# name: (module, config whose constants it runs with, property, edits of the module)
cases = {
    'record replaces the entry and the read keeps its own answer': ('Evaluation', 'Cache', 'OneValuePerKind', [
        ('held == IF t \\in OvTxs THEN {} ELSE', 'held == IF TRUE THEN {} ELSE')]),
    'a second kind is never recorded': ('Evaluation', 'Kinds', 'OneValuePerKind', [
        ('IF coded /\\ held /= {} THEN /\\ Set(f, next(e)) /\\ UNCHANGED ent',
         'IF held /= {} THEN /\\ Set(f, next([e EXCEPT !.intx = TRUE])) /\\ UNCHANGED ent')]),
    'a read of another kind evicts the entry': ('Evaluation', 'Kinds', 'ServedIsRecorded', [
        ('IF held = {} THEN <<Entry(f)>> ELSE Append(@, Entry(f))', '<<Entry(f)>>')]),
    'a cache hit is not counted on the entry': ('Evaluation', 'Cache', 'ServedIsRecorded', [
        ('[ent EXCEPT ![t] = AddReader(@, i)] ELSE ent', 'ent ELSE ent')]),
    'a claim of a withdrawn entry gives its answer anyway': ('Evaluation', 'Cache', 'ServedIsRecorded', [
        ('!.pc = IF e.from = "cache" THEN "Lookup" ELSE "Record", !.again = TRUE',
         '!.pc = AfterEval(f), !.used = {e.id}, !.orig = "ok", !.out = "ok", !.intx = TRUE')]),
    'the answer of a dying after stays recorded': ('Evaluation', 'Cache', 'RecordedIsServed', [
        ("/\\ ent' = Withdraw(f)", "/\\ ent' = ent")]),
    'a fork uses the transaction after the block': ('Evaluation', 'Fibers', 'NoUseAfterBlock', [
        ('IF Open(txRef[f]) THEN txRef[f] ELSE None', 'txRef[f]')]),
    'record does not check the end': ('Evaluation', 'Fibers', 'ClosedIsFrozen', [
        ('IF st[t] /= "open" THEN /\\ Set(f, next(e))', 'IF FALSE THEN /\\ Set(f, next(e))')]),
    'claim counts a read after the end': ('Evaluation', 'Cache', 'ClosedIsFrozen', [
        ('IF st[t] = "open" THEN [ent EXCEPT', 'IF TRUE THEN [ent EXCEPT')]),
    'withdraw changes an ended transaction': ('Evaluation', 'Cache', 'ClosedIsFrozen', [
        ('e.used = {} \\/ st[t] /= "open" THEN ent', 'e.used = {} THEN ent')]),
    'a join takes the transaction': ('Evaluation', 'Fibers', 'FiberIsolation', [
        ('JoinTx(own, inherited) == own', 'JoinTx(own, inherited) == inherited')]),
    'a join takes the scoped context': ('Evaluation', 'Fibers', 'FiberIsolation', [
        ('JoinCtx(own, inherited) == own', 'JoinCtx(own, inherited) == inherited')]),
    'a nested block opens its own transaction': ('Evaluation', 'Fibers', 'NestingRespected', [
        ('\\/ /\\ cur = None\n', '\\/ /\\ TRUE\n')]),
    'two reads of the hook tiers': ('Evaluation', 'Stages', 'HooksHeldTogether', TWO_HOOK_READS),
    'two reads of the context levels': ('Evaluation', 'Stages', 'ContextsHeldTogether', TWO_CONTEXT_READS),
    'a dying finallyAfter ends the stage': ('Evaluation', 'Stages', 'OneHookList', [
        ('FinallyRun(S, d) == S ', 'FinallyRun(S, d) == DownTo(S, d) ')]),
    'each stage asks the hooks for their types again': ('Evaluation', 'Stages', 'OneHookList', [
        ('Stage(f) == ev[f].hooks\n', 'Stage(f) == {h \\in ev[f].hooks : supports[h]}\n')]),
    'a dying error hook ends the stage': ('Evaluation', 'Stages', 'ErrorReachesAll', [
        ('ErrorRun(S, d) == S ', 'ErrorRun(S, d) == DownTo(S, d) ')]),
    'a defect of the call skips the error stage': ('Evaluation', 'Stages', 'ErrorReachesAll', [
        ('[] o = "died" ->\n                   Set(f, [e EXCEPT !.pc = Exit(f), !.orig = o, !.out = o, !.ran.e = errors])',
         '[] o = "died" ->\n                   Set(f, [e EXCEPT !.pc = Exit(f), !.orig = o, !.out = o])')]),
    'a dying error hook replaces the outcome': ('Evaluation', 'Stages', 'OutcomeKept', [
        ('ErrorOut(out) == out', 'ErrorOut(out) == "died"')]),
    'a defect gives finallyAfter nothing': ('Evaluation', 'Stages', 'DetailsMatchServed', [
        ('{"afterDied", "died"} -> "GENERAL"', '{"afterDied"} -> "GENERAL"')]),
    'after runs on an error code': ('Evaluation', 'Stages', 'AfterOnlyWhenClean', [
        ('!.pc = IF e.t = None THEN Exit(f) ELSE "Record", !.val = None',
         '!.pc = IF e.t = None THEN AfterEval(f) ELSE "Record", !.val = None')]),
    'giving up takes two steps': ('TimedCall', 'TimedCall', 'CountedWhileAbandoned', TWO_STEP_ABANDON),
    'a skipped call is counted': ('TimedCall', 'TimedCall', 'NoDrift', [
        ('Cl(c, IF state[c] = "Running" THEN', 'Cl(c, IF state[c] \\in {"Running", "NotStarted"} THEN')]),
    'an abandoned call that ends stays counted': ('TimedCall', 'TimedCall', 'CountIsAbandoned', [
        ('IF state[c] = "Abandoned" THEN "decrement" ELSE "ended"', '"ended"')]),
    'a skipped call still reaches the provider': ('TimedCall', 'TimedCall', 'SkippedNeverCalled', [
        ('THEN state\' = [state EXCEPT ![c] = "Running"] /\\ Fb(c, "started")\n       ELSE Fb(c, "ending") /\\ UNCHANGED state',
         'THEN state\' = [state EXCEPT ![c] = "Running"] /\\ Fb(c, "started")\n'
         '       ELSE Fb(c, "inProvider") /\\ UNCHANGED state')]),
    'the race cannot be interrupted': ('TimedCall', 'TimedCall', 'BoundedWait', [
        ('Timeout(c) == caller[c] = "waiting" /\\ Leave(c)',
         'Timeout(c) == caller[c] = "waiting" /\\ (c \\in Uninterruptible => fiber[c] = "ended") /\\ Leave(c)')]),
    # Not a bug: without such a wait BoundedWait would hold for nothing.
    'premise: an uninterruptible caller waits on a hung call': (
        'TimedCall', 'TimedCall', 'NoUninterruptibleWaitOnAHungCall', []),
}


def edit(text, edits, what):
    for old, new in edits:
        if text.count(old) != 1:
            raise SystemExit(f'{what}: the edit no longer applies; update it')
        text = text.replace(old, new)
    return text


def tlc(module, text, config, prop):
    constants = read(config + '.cfg').split('SPECIFICATION')[0]
    kind = 'PROPERTY' if prop in ACTION_PROPERTIES | TEMPORAL else 'INVARIANT'
    with tempfile.TemporaryDirectory() as d:
        with open(os.path.join(d, module + '.tla'), 'w') as f:
            f.write(text)
        with open(os.path.join(d, module + '.cfg'), 'w') as f:
            f.write(f'{constants}SPECIFICATION Spec\n\n{kind} {prop}\n')
        out = subprocess.run(['java', '-XX:+UseParallelGC', '-cp', jar, 'tlc2.TLC', '-workers', 'auto', '-deadlock',
                              '-config', module + '.cfg', module + '.tla'], cwd=d, capture_output=True, text=True).stdout
    found = re.findall(r'(?:Invariant|Action property) (\w+) is violated', out)
    if found:
        return found[0], out
    if re.search(rf'Temporal property {prop} was violated', out):
        return prop, out
    return ('ok' if 'Model checking completed. No error has been found.' in out else 'error'), out


missed = []
for name, (module, config, prop, edits) in cases.items():
    verdict, out = tlc(module, edit(read(module + '.tla'), edits, name), config, prop)
    if verdict == prop:
        print(f'{name}: caught ({verdict})', flush=True)
    else:
        print(f'{name}: NOT CAUGHT as {prop}, got {verdict}\n{out[-1500:]}', flush=True)
        missed.append(name)
print(f'{len(cases) - len(missed)}/{len(cases)} caught')
sys.exit(1 if missed else 0)
