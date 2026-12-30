#!/usr/bin/env python3
"""Check that the cache's documented limits stay reachable, and that the model's properties are not vacuous.

Usage: python3 witness.py <path to tla2tools.jar>.  Each case runs TLC with one change and requires exactly the expected
verdict; a limit that became unreachable means the code or the model changed, and README.md must change with it.
"""
import os
import sys

from cachingcheck import config, spec, tlc

jar = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else 'tla2tools.jar')
cases = [
    # A caller in flight across an invalidation may return its own call's older value.
    ('a caller in flight may return a value older than the invalidation', spec, config(['InFlightNeverStale']),
     'InFlightNeverStale'),
    # OnlyGoodAnswersKept is not vacuous: a call whose entry was cleared does finish.
    ('a lookup the cache was cleared under still finishes', spec, config(['NoClearedLookupFinishes']),
     'NoClearedLookupFinishes'),
    ('a waiter can give up', spec, config(['NoWaiterGivesUp']), 'NoWaiterGivesUp'),
    # JoinersGetARun is not vacuous: a joiner does reach its retry.
    ('a caller can reach its retry', spec, config(['NoJoinerRetries']), 'NoJoinerRetries'),
    # Two handlers overlapping, which three callers and one change cannot show.
    ('two changes, with overlapping handlers, and two callers', spec,
     config(['NoStaleAfterInvalidate', 'OnlyGoodAnswersKept', 'OneLookupPerKey', 'JoinersGetARun'], callers=2,
            changes=2), 'ok'),
]
failed = False
for name, module, cfg, expected in cases:
    verdict, out = tlc(jar, module, cfg)
    if verdict == expected:
        print(f'{name}: {verdict}')
    else:
        print(f'{name}: expected {expected}, got {verdict}\n{out}')
        failed = True
sys.exit(1 if failed else 0)
