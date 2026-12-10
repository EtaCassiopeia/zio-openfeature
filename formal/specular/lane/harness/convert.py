#!/usr/bin/env python3
"""Convert TraceProbe recordings (out/traces/raw/*.ndjson) into Trace.tla labels (out/traces/<run>.ndjson).

The steps are instrumentation-spec.md, Section 1.3:

1. Window: from the run's Begin through the last record before the instance's teardown.
2. Drop the evaluation pipeline's points.
3. `point` becomes `action`; harness steps `Name:arg1:arg2` are split on ':'.
4. `arg` becomes the label's fields (signal/settled, status, event, ok).
5. Provider names become roles: x, y, c as named; CachingProvider(x) and CircuitBreakerProvider(x) are X.
6. ShutdownReturned takes the provider of the ProviderShutDown with the same call number.
7. Begin gets xkind (none, cache, breaker) from the provider Begin names.

A recording that cannot be converted (no Begin, an unknown provider name, a malformed argument) is reported and
skipped, and the script exits non-zero: no label is guessed.

usage: convert.py [RAW_DIR [OUT_DIR]]    (defaults: out/traces/raw and out/traces, beside harness/)
"""
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
WORK = HERE.parent / "out"  # git-ignored

TEARDOWN = {"ShutdownStart", "ScopeClose", "RetireSiblings", "ApiShutdown",
            "AcquireReleaseOwned", "AcquireReleaseInterrupted"}
EVALUATION = {"CallStarting", "CallForked", "CallReturned", "BeforeHooks", "AfterHooks", "ErrorHooks",
              "FinallyAfter", "Decoded", "ContextMerged", "TransactionLookup", "StatusGate", "GateRechecked"}
KEEP = ("action", "seq", "provider", "event", "fatal", "signal", "settled", "status", "ok", "state", "xkind")

# Trace.tla's KnownActions; anything else is passed through and rejected there ("TRACE: unknown label").
KNOWN = {"Begin", "InitReturned", "LateReady", "SwapSkipped", "AwaitSdkShutDown", "Watchdog",
         "AcquireAttemptStart", "AcquireAccepted", "AcquireComposed", "AcquireStackInit",
         "OrphanRecorded", "OrphanResolved", "OrphanDropped", "FailedRegistration", "FailDecided",
         "RegistryInsert", "RegistryComplete",
         "ProviderEmit", "InitEntering", "InitOutcome", "ProviderShutDown", "ShutdownReturned", "DeliverEvent",
         "SwapTimeout", "RollbackRefused", "EvalOutcome", "ClockAdvance", "ApplySignal", "SwapStart", "SwapBind",
         "SdkBind", "SwapRollback", "RollbackBind", "GateDown", "SwapReconcile", "SwapDone", "AcquireSwitched",
         "InitEntered", "StatusWritten", "SlotSeen"}

WRAPPED = re.compile(r"^(CachingProvider|CircuitBreakerProvider)\((.*)\)$")
SIGNAL = re.compile(r"^([A-Za-z]+)(?:\((.*)\))?$")


class ConversionError(Exception):
    pass


def role(name):
    """The model role of a provider name (instrumentation-spec 1.3 step 5)."""
    if name in ("x", "y", "c"):
        return name
    m = WRAPPED.match(name)
    if m and m.group(2) == "x":
        return "X"
    raise ConversionError(f"provider name {name!r} has no role (expected x, y, c, CachingProvider(x), "
                          f"CircuitBreakerProvider(x))")


def xkind(name):
    m = WRAPPED.match(name)
    if not m:
        return "none"
    return "cache" if m.group(1) == "CachingProvider" else "breaker"


def boolean(text, what):
    if text == "true":
        return True
    if text == "false":
        return False
    raise ConversionError(f"{what}: expected true/false, got {text!r}")


def signal_fields(arg):
    """ApplySignal's argument: the signal's head; SwapSucceeded/RollbackSucceeded also give the settled state's head."""
    m = SIGNAL.match(arg)
    if not m:
        raise ConversionError(f"ApplySignal argument {arg!r} is not Name or Name(...)")
    head, inner = m.group(1), m.group(2)
    if head in ("EventError",):
        return {"signal": arg}  # EventError(false) / EventError(true) are distinct signals in Trace.tla
    if head in ("SwapSucceeded", "RollbackSucceeded"):
        if inner is None:
            raise ConversionError(f"{head} without a settled state: {arg!r}")
        settled = SIGNAL.match(inner)
        if not settled:
            raise ConversionError(f"{head}: settled state {inner!r} is not Name or Name(...)")
        return {"signal": head, "settled": settled.group(1)}
    return {"signal": head}


def convert(records):
    records = sorted(records, key=lambda r: r["seq"])
    begins = [i for i, r in enumerate(records) if r["point"] == "Begin"]
    if len(begins) != 1:
        raise ConversionError(f"expected one Begin, found {len(begins)}")
    start = begins[0]
    end = len(records)
    for i in range(start + 1, len(records)):
        r = records[i]
        if r["point"] in TEARDOWN or (r["point"] == "ApplySignal" and r.get("arg") == "ShutdownStarted"):
            end = i
            break

    # Step 6 looks the call number up over the whole run: the ProviderShutDown may precede the window.
    shut_by_call = {}
    for r in records:
        if r["point"] == "ProviderShutDown":
            shut_by_call[r["arg"]] = r.get("provider")

    labels = []
    for r in records[start:end]:
        point = r["point"]
        if point in EVALUATION:
            continue
        parts = point.split(":")
        action, extra = parts[0], parts[1:]
        arg = r.get("arg", "")
        lab = {"action": action, "seq": r["seq"]}
        if "provider" in r:
            lab["provider"] = role(r["provider"])

        if action == "ProviderEmit":
            if not extra or extra[0] not in ("PROVIDER_READY", "PROVIDER_ERROR", "PROVIDER_STALE"):
                raise ConversionError(f"ProviderEmit without a provider event: {point!r}")
            if "provider" not in lab:
                raise ConversionError(f"ProviderEmit at seq {r['seq']} names no provider")
            lab["event"] = extra[0]
            if extra[1:] == ["fatal"]:
                lab["fatal"] = True
            elif extra[1:]:
                raise ConversionError(f"ProviderEmit: unexpected suffix in {point!r}")
        elif action == "SlotSeen":
            if len(extra) != 1:
                raise ConversionError(f"SlotSeen without a state: {point!r}")
            lab["state"] = extra[0]
        elif action == "EvalOutcome":
            if extra not in (["ok"], ["fail"]):
                raise ConversionError(f"EvalOutcome must be ok or fail: {point!r}")
            lab["ok"] = extra[0] == "ok"
        elif extra:
            raise ConversionError(f"unexpected ':' arguments on {point!r}")
        elif action == "ApplySignal":
            lab.update(signal_fields(arg))
        elif action == "StatusWritten":
            lab["status"] = arg
        elif action == "DeliverEvent":
            lab["event"] = arg
        elif action in ("InitOutcome", "AcquireSwitched"):
            lab["ok"] = boolean(arg, action)
        elif action == "ShutdownReturned":
            call, _, ok = arg.partition(" ")
            lab["ok"] = boolean(ok, "ShutdownReturned")
            name = shut_by_call.get(call)
            if name is None:
                raise ConversionError(f"ShutdownReturned call {call} has no ProviderShutDown")
            lab["provider"] = role(name)
        elif action == "Begin":
            if "provider" not in r:
                raise ConversionError("Begin names no provider")
            lab["xkind"] = xkind(r["provider"])
        labels.append({k: lab[k] for k in KEEP if k in lab})
    return labels


def main(argv):
    raw_dir = Path(argv[1]) if len(argv) > 1 else WORK / "traces" / "raw"
    out_dir = Path(argv[2]) if len(argv) > 2 else WORK / "traces"
    out_dir.mkdir(parents=True, exist_ok=True)
    failed = 0
    unknown = {}
    raws = sorted(raw_dir.glob("*.ndjson"))
    for raw in raws:
        try:
            records = [json.loads(line) for line in raw.read_text().splitlines() if line.strip()]
            labels = convert(records)
        except (ConversionError, json.JSONDecodeError, KeyError) as e:
            failed += 1
            print(f"FAILED {raw.name}: {e}", file=sys.stderr)
            continue
        for lab in labels:
            if lab["action"] not in KNOWN:
                unknown.setdefault(lab["action"], []).append(raw.name)
        out = out_dir / raw.name
        out.write_text("".join(json.dumps(lab, separators=(",", ":")) + "\n" for lab in labels))
    for action, files in sorted(unknown.items()):
        print(f"warning: label {action} is not one Trace.tla knows ({len(files)} runs, e.g. {files[0]}); "
              f"those traces will be rejected", file=sys.stderr)
    print(f"converted {len(raws) - failed} of {len(raws)} recordings into {out_dir}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
