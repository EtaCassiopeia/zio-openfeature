#!/usr/bin/env python3
"""Put each bug the replay must catch into the cache's source, and require the replay to turn red with it.

Usage: python3 codemutants.py <behaviours>, the comma-separated files or directories `CachingReplaySpec` reads (the
generated behaviours and mbt-regressions). Run from anywhere; it runs sbt at the repository root.

Each mutant is an exact edit of AnswerCache.scala or CachingProvider.scala. The replay must fail, with a mismatch of the mutant's kind among both the
generated and the targeted behaviours, per the counts the spec logs. The source is restored after every mutant,
whatever happens. Each mutant recompiles extras, so this runs on main and on demand, not on pull requests.
"""
import os
import re
import subprocess
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
SOURCES = os.path.join(ROOT, "extras", "src", "main", "scala", "zio", "openfeature", "extras")
CACHE = os.path.join(SOURCES, "AnswerCache.scala")
PROVIDER = os.path.join(SOURCES, "CachingProvider.scala")
TIMEOUT_SECS = int(os.environ.get("CODEMUTANTS_TIMEOUT_SECS", "1800"))

# (name, the mismatch field that must show it, file, old, new)
MUTANTS = [
    ("a cleared lookup is written back: the cache holds it again", "map", CACHE,
     "if (isKept(answer)) entry.keptAt = nanos()\n",
     "if (isKept(answer)) { entry.keptAt = nanos(); val _ = entries.synchronized(entries.put(key, entry)); () }\n"),
    ("a bad answer is not dropped: it stays in the cache", "map", CACHE,
     "entries.synchronized(entries.remove(key, entry))", "entries.synchronized(entries.containsKey(key))"),
    ("a joiner never retries: it returns the failure it shared", "retry", PROVIDER,
     "case AnswerCache.Shared(answer) if AnswerCache.isFailure(answer) && !Thread.currentThread().isInterrupted =>",
     "case AnswerCache.Shared(answer) if false =>"),
    ("the retry goes back through the shared cache: its pending entry stays in the cache", "map", PROVIDER,
     "answerOrThrow[A](AnswerCache.attempt(call))\n",
     "answerOrThrow[A](answers.get(CacheKey(key, flagType, contextFingerprint(context)))(call) match {\n"
     "          case AnswerCache.Called(again) => again\n"
     "          case AnswerCache.Shared(again) => again\n"
     "          case AnswerCache.Interrupted   => sys.error(\"interrupted\")\n"
     "        })\n"),
]


def by_field(text, label):
    m = re.search(rf"{label}: \[([^\]]*)\]", text)
    if not m:
        return None
    return dict((k, int(v)) for k, v in (kv.split("=") for kv in m.group(1).split()))


def replay(behaviours):
    env = dict(os.environ, ZOF_CACHING_BEHAVIOURS_REQUIRED="1")
    run = subprocess.run(
        ["sbt", "-Dsbt.server.autostart=false", f"-Dzof.caching.behaviours={behaviours}",
         "extras/testOnly zio.openfeature.extras.CachingReplaySpec"],
        cwd=ROOT, env=env, capture_output=True, text=True, timeout=TIMEOUT_SECS)
    return run.returncode, run.stdout + run.stderr


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    behaviours = sys.argv[1]
    # A run killed before its `finally` leaves a mutant in the file: refuse to start from anything but the committed one.
    if subprocess.run(["git", "-C", ROOT, "diff", "--quiet", "HEAD", "--", CACHE, PROVIDER]).returncode != 0:
        sys.exit("the cache's source differs from HEAD (a mutant left by an interrupted run?); restore it first")
    missed = []
    for name, field, source, old, new in MUTANTS:
        original = open(source).read()
        if original.count(old) != 1:
            sys.exit(f"{name}: the edit no longer applies to {os.path.basename(source)}; update it")
        try:
            with open(source, "w") as f:
                f.write(original.replace(old, new))
            code, out = replay(behaviours)
        finally:
            with open(source, "w") as f:
                f.write(original)
        if "Compilation failed" in out:
            sys.exit(f"{name}: the mutant does not compile:\n{out[-3000:]}")
        generated, targeted = by_field(out, "; by field"), by_field(out, "targeted by field")
        if code != 0 and generated and targeted and generated.get(field) and targeted.get(field):
            print(f"{name}: caught ({field}); by field {generated}, targeted {targeted}")
        else:
            print(f"{name}: NOT CAUGHT as {field}; exit {code}, by field {generated}, targeted {targeted}\n"
                  + out[-3000:])
            missed.append(name)
    sys.exit(1 if missed else 0)


if __name__ == "__main__":
    main()
