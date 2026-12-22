#!/usr/bin/env python3
"""Check that the lifecycle model can reach a silently dead provider reported as Ready.

Usage: python3 witness.py <path to tla2tools.jar>.  Runs TLC on Witness.cfg twice, with AllowDeath = TRUE:
  1. without SilentDeathUndetected: every invariant must hold while providers may die silently;
  2. with it: TLC must report SilentDeathUndetected violated, and nothing else.
A second run that finds no violation means the library now detects a silent death (or the model lost Die), and
README.md's account of the gap must change with the model.

Then, for each optional branch, TLC must report its never-predicate violated on the cfg that turns the branch on
(Branches.cfg, Siblings.cfg), checked alone: a branch a change makes unreachable fails here.
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile

here = os.path.dirname(os.path.abspath(__file__))
jar = os.path.abspath(sys.argv[1]) if len(sys.argv) > 1 else os.path.join(here, 'tla2tools.jar')
witness_cfg = open(os.path.join(here, 'Witness.cfg')).read()


def tlc(config, deadlock=False):
    with tempfile.TemporaryDirectory() as d:
        shutil.copy(os.path.join(here, 'Lifecycle.tla'), d)
        open(os.path.join(d, 'Witness.cfg'), 'w').write(config)
        return subprocess.run(['java', '-XX:+UseParallelGC', '-cp', jar, 'tlc2.TLC', '-workers', 'auto']
                              + (['-deadlock'] if deadlock else []) + ['-config', 'Witness.cfg', 'Lifecycle.tla'],
                              cwd=d, capture_output=True, text=True).stdout


def fail(message, out):
    print(message)
    print(out[-3000:])
    sys.exit(1)


if '    SilentDeathUndetected\n' not in witness_cfg:
    fail('Witness.cfg does not check SilentDeathUndetected', '')

out = tlc(witness_cfg.replace('    SilentDeathUndetected\n', ''))
if 'Model checking completed. No error has been found.' not in out:
    fail('with silent deaths allowed, the model fails:', out)
print('every invariant holds while providers may die silently')

out = tlc(witness_cfg)
violated = re.findall(r'Invariant (\w+) is violated', out)
if violated != ['SilentDeathUndetected']:
    fail('unreachable: TLC found no state where a silently dead provider is reported Ready' if not violated
         else 'violated: ' + ', '.join(violated), out)
print('reachable: the instance reports Ready while its provider has silently died')

# Each optional branch, and the cfg that turns it on.
branches = [
    ('NoWatcherSelfShutdown', 'Branches.cfg', "the watcher shuts a provider down while the SDK's shutdown of it is queued"),
    ('NoRollbackTimeout', 'Branches.cfg', "a rollback's wait times out with the restored provider still initializing"),
    ('NoLateReturn', 'Branches.cfg', 'a shutdown() that hung returns'),
    ('NoStillShuttingDownRefusal', 'Branches.cfg', 'a swap is refused only because a shutdown() of its provider still runs'),
    ('NoSiblingQueuedAtBind', 'Siblings.cfg', "a started swap waits to bind a provider a sibling's shutdown is queued for"),
    ('NoOwnerTearDown', 'Siblings.cfg', "the API's owner tears the API down under this instance"),
    ('NoRetiredBuild', 'Siblings.cfg', 'a build retired while it waited sees its initialize() return'),
]
for predicate, config, what in branches:
    base = open(os.path.join(here, config)).read()
    out = tlc(re.sub(r'INVARIANTS\n(    \w+\n)+', f'INVARIANTS\n    {predicate}\n', base), deadlock=True)
    if re.findall(r'Invariant (\w+) is violated', out) != [predicate]:
        fail(f'unreachable on {config}: {what} ({predicate} holds)', out)
    print(f'reachable on {config}: {what}')
