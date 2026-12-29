#!/usr/bin/env python3
"""Take each fix of the multi-provider chain out of MultiProvider.tla and check that TLC catches it.

Usage: python3 mutants.py <path to tla2tools.jar>.  Exits non-zero when one is not caught by the invariant named for it.
Each runs with that invariant alone: with several, TLC reports whichever its workers reach first.
"""
import os
import re
import subprocess
import sys
import tempfile

here = os.path.dirname(os.path.abspath(__file__))
jar = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else 'tla2tools.jar')
spec = open(os.path.join(here, 'MultiProvider.tla')).read()

BASE = dict(N=2, MaxInits=2, MaxShuts=2, MaxEvents=0, Kinds='{"ERROR"}', MaxFails=0, MaxInterrupts=0,
            OwnerWaits='FALSE', Reentrant='FALSE', Hangs='{}')
EVENTS = dict(MaxEvents=1, Kinds='{"STALE", "READY", "CONFIG"}')


LIVENESS = 'EveryMemberShutdownStarts'


def const(**changes):
    return {**BASE, **changes}


# name: (invariant, 'Deadlock' or the temporal property, constants, edits of the model)
cases = {
    'a failed initialize() does not shut down': ('FailedInitHasShutDown', const(MaxInits=1, MaxShuts=0, MaxFails=1), [
        ('''    IF icyc[x] = cur /\\ ~IsEnded(cur)
    THEN EndCycle(x)''', '''    IF FALSE
    THEN EndCycle(x)''')]),
    'an overtaken initialize() returns normally': ('OvertakenInitFails', const(MaxInits=1, MaxShuts=1), [
        ('IF overtaken THEN "threw" ELSE "ok"', '"ok"')]),
    'an attach that the chain\'s end overtook is kept': ('ChannelsReleased', const(MaxInits=1, MaxShuts=1), [
        ('late == tgt[x] /= cur \\/ IsEnded(cur)', 'late == FALSE')]),
    'the check after an attach looks only at whether the chain has ended': ('RecordedMeansHeld', const(MaxShuts=1), [
        ('late == tgt[x] /= cur \\/ IsEnded(cur)', 'late == IsEnded(cur)')]),
    'an overtaken attach is not tried again': ('AttachedWhileRunning', const(MaxShuts=1), [
        ('''THEN /\\ chan' = [chan EXCEPT ![i] = 0] /\\ ipc' = [ipc EXCEPT ![x] = "attach"] /\\ UNCHANGED <<att, iat, task>>''',
         '''THEN /\\ chan' = [chan EXCEPT ![i] = 0] /\\ NextMember(x) /\\ UNCHANGED att''')]),
    'a queued member starts after the shutdown': ('NoInitAfterShutdown', const(MaxInits=1, MaxShuts=1), [
        ('IF IsEnded(icyc[x]) THEN "refused" ELSE "running"', '"running"')]),
    'a member that comes up late is not marked': ('LeftUpIsKnown', const(MaxInits=1, MaxShuts=1), [
        ("upSince' = [upSince EXCEPT ![i] = @ \\/ IsEnded(cur)]", "upSince' = upSince")]),
    'a failed initialize() ends whichever cycle is current': ('OnlyOwnFailureEnds', const(MaxShuts=1, MaxFails=1), [
        ('''    IF icyc[x] = cur /\\ ~IsEnded(cur)
    THEN EndCycle(x)''', '''    IF ~IsEnded(cur)
    THEN EndCycle(x)''')]),
    'two shutdowns of a member overlap': ('OneShutdownAtATime', const(MaxInits=1), [
        ('    /\\ ~InTurn(i)\n', '')]),
    'every initialize() starts a cycle': ('AggregateMatches', const(MaxShuts=0), [
        ('IsEnded(cur) \\/ initing = 0\n', 'IsEnded(cur) \\/ TRUE\n')]),
    'a call from a member\'s shutdown() is not recognised': ('Deadlock', const(Reentrant='TRUE'), [
        ('    /\\ IF from /= <<0, 0>>\n', '    /\\ IF FALSE\n')]),
    'a later shutdown() returns at once': ('ShutdownReturnsAfterMembers', const(MaxInits=1), [
        ('RoundsFor(scyc[y]) = {}', 'TRUE')]),
    'a shutdown() does not wait for an earlier cycle': ('ShutdownReturnsAfterMembers', const(), [
        ('rcyc[z] <= c}', 'rcyc[z] = c}')]),
    'a callback counts in any cycle': ('NoCrossCycleEvent', const(N=1, MaxShuts=0, **EVENTS), [
        ('Counts(c, i) == c = cur /\\ ', 'Counts(c, i) == ')]),
    'a new cycle keeps the old channels': ('RecordedMeansHeld', const(N=1, MaxShuts=0), [
        ('''                   /\\ chan' = [i \\in Members |-> IF att[i] THEN 0 ELSE chan[i]]
                   /\\ att' = [i \\in Members |-> FALSE]
''', '''                   /\\ UNCHANGED ichan
''')]),
    'emissions leave in any order': (
        'OwnerSeesStatus',
        const(N=1, MaxInits=1, MaxShuts=0, MaxEvents=2, Kinds='{"STALE", "READY", "CONFIG"}'), [
            ('''    /\\ lane' = [lane EXCEPT ![c] = Tail(@)]
    /\\ emit' = [emit EXCEPT ![c] = IF Due(c, Head(lane[c])) THEN Head(lane[c]) ELSE "none"]
    /\\ LET config == Head(lane[c])''', '''    /\\ \\E n \\in 1..Len(lane[c]) :
         /\\ lane' = [lane EXCEPT ![c] = SubSeq(@, 1, n - 1) \\o SubSeq(@, n + 1, Len(@))]
         /\\ emit' = [emit EXCEPT ![c] = lane[c][n]]
    /\\ LET config == Head(lane[c])''')]),
    'shutdown() does not wait for the lane': ('NoLateDelivery', const(N=1, MaxInits=1, MaxShuts=1, **EVENTS), [
        ('/\\ mon = 0 /\\ \\A c \\in retired : Empty(c)\n',
         '/\\ mon = 0 /\\ (rst[z] /= "none" \\/ \\A c \\in retired : Empty(c))\n')]),
    'initialize() does not wait for the lane': ('NoLateDelivery', const(N=1, MaxShuts=0, **EVENTS), [
        ('/\\ mon = 0 /\\ \\A c \\in retired : Empty(c)\n',
         '/\\ mon = 0 /\\ (rst[z] = "none" \\/ \\A c \\in retired : Empty(c))\n')]),
    'the lanes are closed without the monitor': ('NoLateDelivery', const(N=1, MaxShuts=1, **EVENTS), [
        ('/\\ mon = 0 /\\ \\A c \\in retired : Empty(c)\n', '/\\ \\A c \\in retired : Empty(c)\n')]),
    'a queued status leaves after its cycle': ('NoStaleEmission', const(N=1, MaxInits=1, MaxShuts=1, **EVENTS), [
        ('Due(c, k) == Unbroken(c) /\\ (k = "CONFIG" \\/ c = cur)', 'Due(c, k) == TRUE')]),
    'a new initialize() drops a queued configuration change': ('ConfigKept', const(N=1, MaxShuts=0, **EVENTS), [
        ('Due(c, k) == Unbroken(c) /\\ (k = "CONFIG" \\/ c = cur)', 'Due(c, k) == Unbroken(c) /\\ c = cur')]),
    'a late configuration change goes to its own cycle\'s lane': ('ConfigKept', const(N=1, MaxShuts=0, **EVENTS), [
        ('''                   THEN lane' = [lane EXCEPT ![ConfigLane] = Append(@, k)] /\\ Flag(ConfigLane \\in closed,''',
         '''                   THEN lane' = [lane EXCEPT ![c] = Append(@, k)] /\\ Flag(c \\in closed,''')]),
    'a status counts only once the chain runs': (
        'MemberStatusFollowsEvents', const(MaxInits=1, MaxShuts=0, **EVENTS), [
            ('~IsEnded(cur) /\\ ret[i]\n', '~IsEnded(cur) /\\ running\n')]),
    'the end of initialize() reports READY': ('AggregateMatches', const(MaxInits=1, MaxShuts=0, **EVENTS), [
        ('''running' = TRUE /\\ state' = Worst(mem)''', '''running' = TRUE /\\ state' = "READY"''')]),
    'a second return resets the status': ('MemberStatusFollowsEvents', const(N=1, MaxShuts=0, **EVENTS), [
        ('''       THEN /\\ ret' = [ret EXCEPT ![i] = TRUE] /\\ mem' = [mem EXCEPT ![i] = "READY"]
            /\\ slot' = [slot EXCEPT ![i] = "READY"]''',
         '''       THEN /\\ ret' = [ret EXCEPT ![i] = TRUE] /\\ mem' = [mem EXCEPT ![i] = "READY"]
            /\\ slot' = IF ret[i] THEN slot ELSE [slot EXCEPT ![i] = "READY"]'''),
        (''' /\\ ~IsEnded(cur) /\\ ~ret[i]\n''', ''' /\\ ~IsEnded(cur)\n''')]),
    'a configuration change during the start is dropped': (
        'ConfigKept', const(N=1, MaxInits=1, MaxShuts=0, **EVENTS), [
            ('ConfigCounts(c) == Unbroken(c)', 'ConfigCounts(c) == Unbroken(c) /\\ running')]),
    'members are shut down one after another': (
        LIVENESS, const(N=3, MaxInits=1, MaxShuts=1, Hangs='{1}'), [
            ('    /\\ ~InTurn(i)\n', '    /\\ \\A j \\in Members : ~InTurn(j)\n')]),
    # No step of the chain to take out: the invariant needs what the library does around it.
    'without OwnerWaits a running chain can have a member down': (
        'ReadyMeansMembersUp', const(N=1, MaxShuts=1), []),
}


def edit(text, edits, what):
    for old, new in edits:
        if text.count(old) != 1:
            raise SystemExit(f'{what}: the edit no longer applies; update it')
        text = text.replace(old, new)
    return text


def tlc(module, invariant, constants):
    cfg = 'CONSTANTS\n' + ''.join(f'    {k} = {v}\n' for k, v in constants.items())
    if invariant == LIVENESS:
        cfg += f'\nSPECIFICATION LiveSpec\n\nPROPERTY {invariant}\n'
    else:
        cfg += '\nSPECIFICATION Spec\n'
        if invariant != 'Deadlock':
            cfg += f'\nINVARIANT {invariant}\n'
    with tempfile.TemporaryDirectory() as d:
        with open(os.path.join(d, 'MultiProvider.tla'), 'w') as f:
            f.write(module)
        with open(os.path.join(d, 'MultiProvider.cfg'), 'w') as f:
            f.write(cfg)
        out = subprocess.run(['java', '-XX:+UseParallelGC', '-cp', jar, 'tlc2.TLC', '-workers', 'auto', '-config',
                              'MultiProvider.cfg', 'MultiProvider.tla'], cwd=d, capture_output=True, text=True).stdout
    found = re.findall(r'Invariant (\w+) is violated', out)
    if found:
        return found[0], out
    if f'Temporal property {LIVENESS} was violated' in out:
        return LIVENESS, out
    if 'Deadlock reached' in out:
        return 'Deadlock', out
    return ('ok' if 'Model checking completed. No error has been found.' in out else 'error'), out


missed = []
for name, (invariant, constants, edits) in cases.items():
    verdict, out = tlc(edit(spec, edits, name), invariant, constants)
    if verdict == invariant:
        print(f'{name}: caught ({verdict})', flush=True)
    else:
        print(f'{name}: NOT CAUGHT as {invariant}, got {verdict}\n{out[-1500:]}', flush=True)
        missed.append(name)
sys.exit(1 if missed else 0)
