#!/usr/bin/env python3
"""Checks recorded runs of the chain against ../Trace.tla.

  python3 check.py                    the runs beside this file: accept-* have to match the model to the last record,
                                      reject-* have to fail at the line given below
  python3 check.py --violated <logs>  for runs that match: which scenario properties hold no longer at their end

TLA_JARS names the folder with tla2tools.jar and CommunityModules-deps.jar (required).
"""
import glob
import os
import re
import subprocess
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))
SPEC = os.path.dirname(HERE)
LIB = os.environ.get("TLA_JARS") or sys.exit("set TLA_JARS to the directory holding tla2tools.jar and CommunityModules-deps.jar")

REJECTED_AT = {
    "reject-missing-detach": 9,
    "reject-missing-shutdown-end": 30,
    "reject-return-before-enter": 9,
    "reject-throw-before-members-down": 16,
    "reject-quiet-during-evaluation": 33,
    "reject-state-as-documented": 22,
    "reject-member-status": 24,
    "reject-member-down": 19,
    "reject-foreign-metadata": 30,
    "reject-other-answer": 20,
}

PROPERTIES = """
    NotReadyAfterShutdown NoReemitAfterShutdown NoAttachmentAfterShutdown NoInitAfterShutdown MemberNotLeftUp
    ShutDownOncePerInit ReinitShutsDownAgain AttachmentHeldOrReleased FailedInitHasShutDown ShutdownReturnsAfterMembers
    NoOldShutdownOnNewCycle ReadyMeansMembersUp NoDeliveryAfterShutdown LastEventMatchesState MemberStatusFollowsEvents
    NoCrossCycleEvent AttachedWhileRunning
""".split()


def name(log):
    return os.path.basename(log)[: -len(".ndjson")]


def tlc(folder, module, log):
    """One worker, breadth first: Trace.tla refuses anything else."""
    with tempfile.TemporaryDirectory() as states:
        command = ["java", "-XX:+UseParallelGC", "-Xmx2g", f"-DTLA-Library={SPEC}",
                   "-cp", f"{LIB}/tla2tools.jar:{LIB}/CommunityModules-deps.jar", "tlc2.TLC",
                   "-noGenerateSpecTE", "-metadir", states, "-config", f"{module}.cfg", f"{module}.tla"]
        return subprocess.run(command, cwd=folder, env={**os.environ, "JSON": os.path.abspath(log)},
                              capture_output=True, text=True).stdout


def verdict(log):
    out = tlc(SPEC, "Trace", log)
    if "No error has been found" in out:
        return "accepted"
    lines = re.findall(r"^State \d+:.*?/\\ l = (\d+)", out, re.S | re.M)
    if "TraceMatched was violated" in out and lines:
        return f"rejected at line {lines[-1]}"
    return "error: " + " ".join(re.findall(r"^Error: .*", out, re.M))[:300]


def violated(log):
    """Several behaviours can match one log.  A property counts if it is violated at the end of each of them."""
    with tempfile.TemporaryDirectory() as folder:
        checks = "".join(f'       /\\ {p} \\/ PrintT("violated {p}")\n' for p in PROPERTIES)
        with open(f"{folder}/AtEnd.tla", "w") as f:
            f.write("---- MODULE AtEnd ----\nEXTENDS Trace\nReport ==\n    l = Len(TraceLog) + 1 =>\n"
                    f'       /\\ PrintT("end")\n{checks}====\n')
        with open(f"{SPEC}/Trace.cfg") as f:
            setting = f.read().split("INVARIANTS")[0]
        with open(f"{folder}/AtEnd.cfg", "w") as f:
            f.write(setting + "INVARIANTS\n    Report\nPROPERTIES TraceMatched\nCHECK_DEADLOCK FALSE\n")
        out = tlc(folder, "AtEnd", log)
    if "No error has been found" not in out:
        return "not accepted"
    ends = out.count('"end"')
    return ", ".join(p for p in PROPERTIES if out.count(f'"violated {p}"') == ends) or "none"


def main(arguments):
    with ThreadPoolExecutor(4) as pool:
        if arguments[:1] == ["--violated"]:
            for log, result in zip(arguments[1:], pool.map(violated, arguments[1:])):
                print(f"{name(log)}: {result}")
            return 0
        logs = sorted(glob.glob(f"{HERE}/*.ndjson"))
        wrong = 0
        for log, result in zip(logs, pool.map(verdict, logs)):
            line = REJECTED_AT.get(name(log))
            expected = "accepted" if line is None else f"rejected at line {line}"
            wrong += result != expected
            print(f"{'ok' if result == expected else 'WRONG'}  {name(log)}: {result}"
                  + ("" if result == expected else f", expected {expected}"))
        print(f"{len(logs) - wrong} of {len(logs)} as expected")
        return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
