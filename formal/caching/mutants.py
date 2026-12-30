#!/usr/bin/env python3
"""Put each bug the cache's design excludes into the model and check that TLC reports it.

Usage: python3 mutants.py <path to tla2tools.jar>.  Exits non-zero when a mutant goes uncaught, or is caught by
anything but its expected verdict.
"""
import os
import sys

from cachingcheck import caching_cfg, edit, sharing_cfg, spec, tlc

jar = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else 'tla2tools.jar')
FINISH = '''      if entry.owner = self then
        entry := IF got.res = "ok" THEN Complete(self, got) ELSE Absent;
      end if;'''
RETRY_GUARD = '''    if got.res # "fail" then
      goto Done;'''
mutants = {
    # A thrown failure or an error code stays for the TTL.
    'a failure is not dropped': ('OnlyGoodAnswersKept', caching_cfg, [
        (FINISH, FINISH.replace('got.res = "ok"', 'got.res # "soft"'))]),
    # One caller's DEFAULT stays, for others to be served.
    'a DEFAULT answer is not dropped': ('OnlyGoodAnswersKept', caching_cfg, [
        (FINISH, FINISH.replace('got.res = "ok"', 'got.res # "fail"'))]),
    # A call whose entry was cleared puts its answer back.
    'a cleared lookup is written back': ('OnlyGoodAnswersKept', caching_cfg, [(FINISH, '''      skip;
    end if;
    if got.res = "ok" then
      entry := Complete(self, got);
    elsif entry.st # "absent" then
      if entry.owner = self then
        entry := Absent;
      end if;''')]),
    # A bad answer drops whatever the key holds, a later caller's entry included.
    "a bad answer drops another caller's entry": ('OneLookupPerKey', caching_cfg, [(FINISH, '''      skip;
    end if;
    if got.res # "ok" then
      entry := Absent;
    elsif entry.st # "absent" then
      if entry.owner = self then
        entry := Complete(self, got);
      end if;''')]),
    'a joiner drops the key': ('OneLookupPerKey', sharing_cfg, [(RETRY_GUARD, '''    if got.res # "ok" then
      entry := Absent;
    end if;
  CSharedDone:
    if got.res # "fail" then
      goto Done;''')]),
    'an interrupted waiter drops the key': ('OneLookupPerKey', caching_cfg, [
        ('      got := Cut;\n', '      got := Cut;\n      entry := Absent;\n')]),
    # No retry at all: a joiner returns the failure of the call it shared.
    'a joiner is not retried': ('JoinersGetARun', caching_cfg, [(RETRY_GUARD, RETRY_GUARD.replace(
        'got.res # "fail"', 'TRUE'))]),
    # The retry goes back through the cache: another caller's call may answer it.
    'the retry goes back through the shared cache': ('JoinersGetARun', caching_cfg, [
        ('    got = NoExit;    \\* the answer it holds', '    retried = FALSE,\n    got = NoExit;'),
        (RETRY_GUARD, RETRY_GUARD.replace('got.res # "fail"', 'got.res # "fail" \\/ retried')),
        ('''  CRetryEval:
    ran := TRUE;
    with r \\in {"ok", "soft", "fail"} do
      got := [res |-> r, pv |-> pv];
    end with;
''', '''  CRetryEval:
    retried := TRUE;
    goto CGet;
''')]),
}
missed = []
for name, (expected, cfg, edits) in mutants.items():
    verdict, out = tlc(jar, edit(spec, edits, name), cfg)
    if verdict == expected:
        print(f'{name}: caught ({verdict})')
    else:
        print(f'{name}: NOT CAUGHT as {expected}, got {verdict}\n{out}')
        missed.append(name)
sys.exit(1 if missed else 0)
