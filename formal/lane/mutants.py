#!/usr/bin/env python3
"""Put each bug the lane's design excludes into the model and check that TLC reports it.

Usage: python3 mutants.py <path to tla2tools.jar>.  Exits non-zero when a mutant goes uncaught, or is caught by
anything but its expected verdict.
"""
import os
import sys

from lanecheck import edit, lane_cfg, spec, tlc

jar = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else 'tla2tools.jar')
LANE_EMIT = '      await ~Held;\n'
LANE_AWAIT = '      await task[laneCur] \\in {"done", "dropped"};\n'
mutants = {
    # A second lane thread: two emissions run at once and may write the slot in either order.
    'two lane threads': ('SlotOrderFollowsReceipt', spec, [
        ('fair process Lane = "lane"', 'fair process Lane \\in {"lane", "lane2"}')]),
    # The lane holds the write lock while it waits: its emission's task needs the read lock.  A direct cycle.
    'the lane holds the write lock while it waits': ('deadlock', spec, [
        (LANE_EMIT, '      await CanWrite;\n      writer := "lane";\n' + LANE_EMIT),
        (LANE_AWAIT, LANE_AWAIT + '      writer := "none";\n')]),
    # The lane holds the read lock while it waits: a queued writer blocks the task's read request, and waits for the
    # lane's read lock.
    'the lane holds the read lock while it waits': ('deadlock', spec, [
        (LANE_EMIT, '      await CanRead;\n      readers := readers + 1;\n' + LANE_EMIT),
        (LANE_AWAIT, LANE_AWAIT + '      readers := readers - 1;\n')]),
    # shutdown closes the lane under the write lock and waits for it without a bound.
    'shutdown waits for the lane under the write lock': ('deadlock', spec, [('''  SRelease:
    writer := "none";
  SCancel:
    if Queued then cancelled := TRUE end if;
    shut := TRUE;
  SClose:
    open := FALSE;
  SWait:
    either
      await queue = <<>> /\\ pc["lane"] \\in {"LTake", "Done"};
    or
      await Stalled;
      cutOff := cutOff \\o queue;
      queue := <<>>;
    end either;''', '''  SCancel:
    if Queued then cancelled := TRUE end if;
    shut := TRUE;
  SClose:
    open := FALSE;
  SWait:
    await queue = <<>> /\\ pc["lane"] \\in {"LTake", "Done"};
  SRelease:
    writer := "none";''')]),
    # The forwarder waits for the lane to go idle: it blocks the delegate's pool.
    'the forwarder waits for the lane': ('ForwardNeverBlocks', spec, [
        ('      with e \\in inflight do', '      await queue = <<>>;\n      with e \\in inflight do')]),
    # The hold is read, then the listener captured, in two steps: the bind installs the new manager in between.
    # Either invariant may be the first TLC reports: the new manager is reached before the init task reads it.
    'the lane checks the hold outside the wrapper\'s lock': (('InitNotSkipped', 'NoStaleStateOverReinit'), spec, [(
        '      await ~Held;\n      await ~Unwritten',
        '      await ~Held;\n  LCapture:\n      await ~Unwritten')]),
    # A shutdown that cancels the queued call releases the held emissions to the manager the bind made.
    'held emissions of a cancelled call reach the new manager': (('InitNotSkipped', 'NoStaleStateOverReinit'), spec, [
        ('      if Dropping \\/ Unwritten', '      if FALSE \\/ Unwritten')]),
    # The lane hands over an emission reported before the queued call entered.
    'the lane does not check the epoch an emission was reported under': ('NoStaleStateOverReinit', spec, [
        (' \\/ tag[laneCur] # epoch then', ' then')]),
    # The epoch is read when the delegate's pool runs the callback, not when the delegate reported.
    'the epoch is read when the callback runs': ('NoStaleStateOverReinit', spec, [
        ('      tag[Ev(i)] := epoch;\n', ''),
        ('        received := Append(received, e);\n',
         '        received := Append(received, e);\n        tag[e] := epoch;\n')]),
    # The epoch is replaced when the binding records its call, before that call enters.
    'the epoch is replaced when the binding records its call': ('NoStaleStateOverReinit', spec, [
        ('      epoch := "new";\n', ''),
        ('      binding := FALSE;\n', '      epoch := "new";\n      binding := FALSE;\n')]),
    # The lane hands over a status reported since initialize() started before the SDK has written READY for the call.
    'the lane does not wait for the SDK to write READY': ('NoReportOverwritten', spec, [
        ('      await ~Unwritten(laneCur) \\/ shut;\n', ''),
        ('      if Dropping \\/ Unwritten(laneCur) \\/ tag', '      if Dropping \\/ tag')]),
}
missed = []
for name, (expected, module, edits) in mutants.items():
    verdict, out = tlc(jar, edit(module, edits, name), lane_cfg)
    if verdict in (expected if isinstance(expected, tuple) else (expected,)):
        print(f'{name}: caught ({verdict})')
    else:
        print(f'{name}: NOT CAUGHT as {expected}, got {verdict}\n{out}')
        missed.append(name)
# The library calls setProviderAndWait: the clause the lock argument rests on.
verdict, out = tlc(jar, spec, edit(lane_cfg, [('LibraryCallsSetProviderAndWait = FALSE',
                                               'LibraryCallsSetProviderAndWait = TRUE')], 'Lane.cfg'))
if verdict == 'NoDrop':
    print(f'the library calls setProviderAndWait: caught ({verdict})')
else:
    print(f'the library calls setProviderAndWait: NOT CAUGHT as NoDrop, got {verdict}\n{out}')
    missed.append('setProviderAndWait')
# No hold: an emission handed over after the bind reaches the new manager before the SDK's init task reads it.
verdict, out = tlc(jar, spec, edit(lane_cfg, [('Gated = TRUE', 'Gated = FALSE')], 'Lane.cfg'))
# Either invariant may be the first TLC reports: an emission reaches the new manager before the init task reads it.
if verdict in ('InitNotSkipped', 'NoStaleStateOverReinit'):
    print(f'the wrapper does not hold its emissions: caught ({verdict})')
else:
    print(f'the wrapper does not hold its emissions: NOT CAUGHT as InitNotSkipped, got {verdict}\n{out}')
    missed.append('no hold')
sys.exit(1 if missed else 0)
