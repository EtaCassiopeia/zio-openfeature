#!/usr/bin/env python3
"""Runs the safety configurations MC_hunt_*.cfg to the end, several at a time.

  python3 -I hunt.py [--jobs 8] [--workers 1] [--heap 1000M] [--offheap 400M] <config> ...
  python3 -I hunt.py --questions [the same options] [<question> ...]
  python3 -I hunt.py --live [the same options]

Each configuration first runs as it is (breadth first, deadlock check on).  If a property is violated, the run is kept
as output/<config>.<property>.out, that property alone is switched off, and the configuration runs again, until the
remaining properties hold: output/<config>.rest.out.  If the structure and contract invariants alone remain, it stops:
MC_hunt_everything_contracts.cfg is that run.  No bound is changed.  One worker, so a counterexample is a shortest
one.  output/runs.jsonl gets one line per run.

--questions checks the questions at the end of MC.tla instead, each alone in the configuration it is about.  A violation
answers "yes, this can happen", and its counterexample shows how: output/<config>.<question>.out.

--live checks the three MC_hunt_*_live.cfg files, without deadlock check: the property (output/<config>.out), then its
premises as invariants, which have to be violated, or the property holds for lack of a case.  The last line is a control:
with a member that hangs, ShutdownEnds has to fail.

TLA_JARS names the folder with tla2tools.jar and CommunityModules-deps.jar. --jobs times (--heap plus --offheap) has to
fit in the machine's memory. A run is stopped after 30 minutes. Everything goes to ../out/hunt/ (git-ignored).
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor

SPEC = os.path.dirname(os.path.abspath(__file__))
OUTPUT = os.path.join(os.path.dirname(SPEC), "out", "hunt")
SAVE = threading.Lock()
CONTRACTS = {"TypeOK", "RecordedMeansHeld", "OwnCallInsideInit", "ThreadsBelongToCalls", "AggregateMatches",
             "SilentMembersStayReady", "StrategyTable", "OwnClientMetadata"}


def without(config, properties):
    """The configuration's text with these properties switched off."""
    for name in properties:
        config, changed = re.subn(rf"^(\s+){name}[ \t]*$", rf"\1\\* {name}  (off: has a run of its own)", config, flags=re.M)
        if changed != 1:
            raise ValueError(f"{name} is listed {changed} times")
    return config


QUESTIONS = {
    "NoReemitWhileRunningAgain": "MC_hunt_s1_before_final",
    "NotLeftUpByFailure": "MC_hunt_s1_members_start",
    "NoQueuedInitAfterShutdown": "MC_hunt_s1_members_start_pool1",
    "NoErasedShutdown": "MC_hunt_s1_before_reset",
    "OwnerWaitsForMembers": "MC_hunt_s2_second_call",
    "NoOldShutdownDownsNewCycle": "MC_hunt_s2_new_cycle",
    "NoSlowShutdownDownsNewCycle": "MC_hunt_s2_new_cycle",
    "NoOldFlag": "MC_hunt_s2_new_cycle",
    "NoOldClear": "MC_hunt_s2_new_cycle",
    "NoOldUnrecord": "MC_hunt_s2_new_cycle",
    "NoOldDetach": "MC_hunt_s2_new_cycle",
    "NoOldStart": "MC_hunt_s2_new_cycle",
    "NoOldEnter": "MC_hunt_s2_new_cycle",
    "NoOldEnd": "MC_hunt_s2_new_cycle",
    "NoMilderStatusForGood": "MC_hunt_s3_one_member",
    "NoReadyWhileError": "MC_hunt_s3_two_members",
    "NoLateStatusAfterRetry": "MC_hunt_s4_retry",
    "NoFatalLost": "MC_hunt_s4_during_init",
    "NoErrorLost": "MC_hunt_s4_during_init",
}

STEP_PROPERTIES = {"NoReemitWhileRunningAgain", "NoQueuedInitAfterShutdown"}


LIVE = [
    ("MC_hunt_s5_starts_live", None, "holds"),
    ("MC_hunt_s5_starts_live", "NeverSetsFlag", "NeverSetsFlag"),
    ("MC_hunt_s5_starts_live", "NeverHangs", "NeverHangs"),
    ("MC_hunt_s5_ends_live", None, "holds"),
    ("MC_hunt_s5_ends_live", "NeverShutsDown", "NeverShutsDown"),
    ("MC_hunt_s5_interrupt_live", None, "holds"),
    ("MC_hunt_s5_interrupt_live", "NeverInterrupted", "NeverInterrupted"),
    ("MC_hunt_s5_ends_live", "control_hangs", "TemporalProperty"),
]


def live_config(config, variant):
    if variant is None:
        return config
    if variant == "control_hangs":
        changed = re.sub(r"^    Hangs            = \{\}$", "    Hangs            = {2}", config, flags=re.M)
        assert changed != config
        return changed
    return re.sub(r"^PROPERTY \w+$", f"INVARIANT {variant}", config, flags=re.M)


def only(config, question):
    """The configuration's text with this question in place of its invariants."""
    kind = "PROPERTIES" if question in STEP_PROPERTIES else "INVARIANTS"
    return config.split("INVARIANTS")[0] + f"{kind}\n    {question}\n\nCHECK_DEADLOCK TRUE\n"


def scenario_properties(name):
    with open(os.path.join(SPEC, f"{name}.cfg")) as f:
        listed = f.read().split("INVARIANTS")[1].split("CHECK_DEADLOCK")[0]
    return set(re.findall(r"^\s+(\w+)[ \t]*$", listed, re.M)) - CONTRACTS


def number(pattern, text):
    found = re.findall(pattern, text)
    return int(found[-1].replace(",", "")) if found else None


def result(text):
    violated = re.search(r"^Error: (?:Invariant|Action property) (\w+) is violated", text, re.M)
    outcome = ("holds" if "Model checking completed. No error has been found." in text
               else violated.group(1) if violated
               else "Deadlock" if "Error: Deadlock reached" in text
               else "TemporalProperty" if re.search(r"^Error: Temporal propert(y \w+ was|ies were) violated", text, re.M)
               else "UNFINISHED")
    return {
        "outcome": outcome,
        "trace": len(re.findall(r"^State \d+:", text, re.M)) or None,
        "generated": number(r"([\d,]+) states generated", text),
        "distinct": number(r"([\d,]+) distinct states found", text),
        "queue": number(r"([\d,]+) states left on queue", text),
        "depth": number(r"depth of the complete state graph search is (\d+)", text) or number(r"Progress\((\d+)\)", text),
    }


def run(name, off, options, question=None, live=False):
    with open(os.path.join(SPEC, f"{name}.cfg")) as f:
        config = (live_config(f.read(), question) if live
                  else only(f.read(), question) if question else without(f.read(), off))
    with tempfile.TemporaryDirectory(prefix="hunt-") as folder:  # TLC writes its trace explorer files beside the spec
        for module in ("base.tla", "MC.tla"):
            shutil.copy(os.path.join(SPEC, module), folder)
        with open(os.path.join(folder, f"{name}.cfg"), "w") as f:
            f.write(config)
        jars = os.environ.get("TLA_JARS") or sys.exit("set TLA_JARS to the directory holding the TLC jars")
        command = ["java", "-XX:+UseParallelGC", "-Dtlc2.tool.fp.FPSet.impl=tlc2.tool.fp.OffHeapDiskFPSet",
                   f"-XX:MaxDirectMemorySize={options.offheap}", f"-Xmx{options.heap}",
                   "-cp", f"{jars}/CommunityModules-deps.jar:{jars}/tla2tools.jar", "tlc2.TLC",
                   "-config", f"{name}.cfg", "-workers", str(options.workers), "-checkpoint", "0",
                   "-metadir", os.path.join(folder, "states"), *(["-deadlock"] if live else []), "MC.tla"]
        started = time.time()
        log = os.path.join(folder, "tlc.log")
        with open(log, "w") as f:
            try:
                code = subprocess.run(command, cwd=folder, stdout=f, stderr=subprocess.STDOUT, timeout=30 * 60).returncode
            except subprocess.TimeoutExpired:
                code = "stopped after 30 minutes"
        with open(log) as f:
            text = f.read()
    entry = {"config": name, "off": list(off), **result(text), "seconds": round(time.time() - started, 1)}
    if entry["outcome"] == "UNFINISHED":
        text += f"\n(exit code {code})\n"
    if live:
        entry["live"] = question or "property"
        entry["output"] = f"{name}{'.' + question if question else ''}.out"
        header = f"{name}.cfg" + (f", changed for the check {question}\n" if question else "\n")
    elif question:
        entry["question"] = question
        entry["output"] = f"{name}.{question}.out"
        header = f"{name}.cfg with one property only, the question {question}\n"
    else:
        entry["output"] = f"{name}.{'rest' if entry['outcome'] == 'holds' else entry['outcome']}.out"
        header = f"{name}.cfg, switched off because each has a run of its own: {', '.join(off) or 'nothing'}\n"
    with SAVE:
        with open(os.path.join(OUTPUT, entry["output"]), "w") as f:
            f.write(header + text)
        with open(os.path.join(OUTPUT, "runs.jsonl"), "a") as f:
            f.write(json.dumps(entry) + "\n")
    return entry


def hunt(name, options):
    runs = []
    while True:
        entry = run(name, [r["outcome"] for r in runs], options)
        runs.append(entry)
        if entry["outcome"] in ("holds", "UNFINISHED", "Deadlock"):
            return name, runs
        if scenario_properties(name) == {r["outcome"] for r in runs}:
            return name, runs


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jobs", type=int, default=8)
    parser.add_argument("--workers", type=int, default=1)
    parser.add_argument("--heap", default="1000M")
    parser.add_argument("--offheap", default="400M")
    parser.add_argument("--questions", action="store_true")
    parser.add_argument("--live", action="store_true")
    parser.add_argument("configs", nargs="*")
    options = parser.parse_args()
    os.makedirs(OUTPUT, exist_ok=True)
    if options.live:
        with ThreadPoolExecutor(options.jobs) as pool:
            entries = list(pool.map(lambda c: run(c[0], [], options, c[1], live=True), LIVE))
        for (name, variant, expected), r in zip(LIVE, entries):
            print(f"{'ok ' if r['outcome'] == expected else 'BAD'} {name:28} {variant or 'the property':18} {r['outcome']:18} "
                  f"trace {r['trace'] or '-':>3}  distinct {r['distinct'] or 0:>8,}  queue {r['queue']}  {r['seconds']} s")
        return 0 if all(r["outcome"] == expected for (_, _, expected), r in zip(LIVE, entries)) else 1
    if options.questions:
        with ThreadPoolExecutor(options.jobs) as pool:
            for r in pool.map(lambda q: run(QUESTIONS[q], [], options, q), options.configs or QUESTIONS):
                answer = "can happen" if r["outcome"] == r["question"] else r["outcome"]
                print(f"{r['question']:28} {answer:11} trace {r['trace'] or '-':>3}  distinct {r['distinct'] or 0:>7,}  {r['config']}")
        return 0
    unfinished = 0
    with ThreadPoolExecutor(options.jobs) as pool:
        for name, runs in pool.map(lambda c: hunt(c.removesuffix(".cfg"), options), options.configs):
            print(f"{name} ({sum(r['seconds'] for r in runs):.0f} s)")
            for r in runs:
                print(f"    {r['outcome']:28} trace {r['trace'] or '-':>3}  distinct {r['distinct'] or 0:>9,}  "
                      f"queue {r['queue']}  depth {r['depth']}  {r['seconds']} s")
            if runs[-1]["outcome"] in ("UNFINISHED", "Deadlock"):
                unfinished += 1
            elif runs[-1]["outcome"] != "holds":
                print("    every Scenario property is violated here; the contracts alone: MC_hunt_everything_contracts")
    return 1 if unfinished else 0


if __name__ == "__main__":
    sys.exit(main())
