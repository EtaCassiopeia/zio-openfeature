"""Turn a recorded fromAcquireAsync run into the actions of base.tla: the supplied converter, extended.

A wrapper around the supplied formal/acquire/trace_labels.py, which it imports and never changes. A run with none
of the points or lines below gets the supplied converter's labels unchanged. Any other run is labelled here, by the
supplied rules (trace-map.md, the supplied docstring) plus those of instrumentation-spec.md §3.2 and §5:

  this instance's lines        every line without an `instance` field. A line with one comes from another instance on
                               the same API (TraceProbe.forInstance) and is read only where named below
  FreshFallbackClosed          -> ReleaseBegins, wherever it falls (a test-side line: the fresh fallback's finalizer ran)
  SwapBind (the first)         -> UserSwapAway
  ShutdownStart..ShutdownDone  -> UserShutdown at ShutdownDone, with `stack`; no step when it falls inside an owner's
                                  window (that is the retire) or comes after this instance's ScopeClose
  RetireSiblings with `instance` = owner .. OwnerTornDown
                               -> OwnerTearsDown at OwnerTornDown, with `stack` and `retired`
  AcquireVerifyFailed(a) .. AcquireRejected(a)
                               -> VerifyFails, the supplied atomic step, when no AcquireAbandoned(a) lies between them
                                  and no attempt starts afterwards. Otherwise VerifyRejects(a) at AcquireVerifyFailed,
                                  then RejectReleased(a) at AcquireRejected; or TimeoutDuringRelease(a) /
                                  InterruptDuringRelease(a) at the AcquireAbandoned(a) between them (the interrupted
                                  one takes the AcquireReleaseInterrupted that follows, as FixRelease1 does), then
                                  RejectReleasedLate(a) at AcquireRejected
  AcquireDiscarded without AcquireComposed
                               -> ComposeThrows
  ScopeClose                   -> FixRelease2. On an owning instance whose stack serves, `stack` = 1 when the stack's
                                  ShutdownReturned falls between ScopeClose and AcquireReleaseOwned, else 0; and
                                  ApiShutdownElapsed instead when the stack's shutdown started before
                                  AcquireReleaseOwned and returns after it, or never
  ShutdownReturned of the switch's shutdown (ProviderShutDown recorded by this instance's switch: its target is the
  first fallback, which BuildBind names, or the stack, which AcquireComposed names)
                               -> the step whose window it falls in: an owning FixRelease2 or UserShutdown, which take
                                  what the SDK has pending (base.tla ExtFixRelease2, UserShutdown); else, after the
                                  first SwapBind or after ApiShutdownElapsed, SdkShutDownRuns with `stack` = 1 when the
                                  target is the stack; else an owner's window (OwnerTearsDown's `stack`). A first
                                  fallback's shutdown outside those is no step
  End                          -> End, with the fresh fallback's fbShuts, fbClosed and fbShutAfterClose when observed

Runs the model does not cover return their reason instead of labels (instrumentation-spec.md §5): a swap's rollback
reinstalls the switch; two acquisition layers on one slot; ff.shutdown()'s API wait elapsed; an API shutdown without
the owner's retire; a verify interrupted with its attempt in progress (supplied).
"""
import json
import os
import sys

sys.dont_write_bytecode = True  # nothing is written next to the supplied converter
_here = os.path.dirname(os.path.abspath(__file__))
_supplied_dir = os.path.normpath(os.path.join(_here, "..", "..", "..", "acquire"))  # formal/acquire
if _supplied_dir not in sys.path:
    sys.path.insert(0, _supplied_dir)

import trace_labels as supplied  # noqa: E402

read = supplied.read

OWNER = "owner"

# Lines that only the extension reads. A run with none of them, no line from another instance, no observation of the
# fresh fallback, and none of the two runs the supplied converter skips that base.tla models, is the supplied
# converter's.
EXTENSION_POINTS = {
    "FreshFallbackClosed", "OwnerTornDown", "SwapBind", "ShutdownStart", "ShutdownDone", "ProviderShutDown",
    "ShutdownReturned", "SwapRollback", "RollbackBind",
}
NOW_MODELLED = {"an attempt after a rejected one", "a compose that threw"}
FB_FIELDS = ("fbShuts", "fbClosed", "fbShutAfterClose")

# Labels and fields only the extension emits (for the comparison with the supplied converter, check_converter.py).
NEW_LABELS = {
    "VerifyRejects", "RejectReleased", "TimeoutDuringRelease", "InterruptDuringRelease", "RejectReleasedLate",
    "ComposeThrows", "ReleaseBegins", "ApiShutdownElapsed", "UserSwapAway", "SdkShutDownRuns", "UserShutdown",
    "OwnerTearsDown",
}
NEW_FIELDS = {"stack", "retired", *FB_FIELDS}


def _extended(records):
    """Whether the run needs the extension (see EXTENSION_POINTS)."""
    if any("instance" in r for r in records):
        return True
    if any(r["point"] in EXTENSION_POINTS for r in records):
        return True
    end = next(r for r in records if r["point"] == "End")
    return any(end.get(f, "") != "" for f in FB_FIELDS)


def labels(records):
    """The run's labels, or the reason the model does not cover it (instrumentation-spec.md §2, §3, §5)."""
    records = sorted(records, key=lambda r: r["seq"])
    if not _extended(records):
        out = supplied.labels(records)
        if not (isinstance(out, str) and out in NOW_MODELLED):
            return out
    return _labels(records)


def _labels(records):
    begins = [k for k, r in enumerate(records) if r["point"] == "Begin"]
    if len(begins) != 1:
        raise ValueError(f"the run has {len(begins)} Begin markers")
    ends = [r for r in records if r["point"] == "End"]
    if len(ends) != 1:
        raise ValueError(f"the run has {len(ends)} End markers")
    begin = records[begins[0]]
    after = [r for r in records[begins[0] + 1:] if r["point"] != "End"]
    run = [r for r in after if "instance" not in r]          # this instance's lines and the test's own
    tagged = [r for r in after if "instance" in r]           # other instances on the same API
    owning = begin.get("owning") == "true"

    index = {}
    for r in run:
        if r["point"] == "AcquireAttemptStart":
            index.setdefault(r["attempt"], len(index) + 1)
    attempts = max(1, len(index))
    common = {"owning": owning, "userShuts": begin.get("userShuts") == "true", "attempts": attempts}

    def attempt_of(r):
        if r["attempt"] not in index:
            raise ValueError(f"{r['point']} names an attempt that never started")
        return index[r["attempt"]]

    def positions(point, rs=run):
        return [p for p, r in enumerate(rs) if r["point"] == point]

    # --- Runs the model does not cover (§5) -------------------------------------------------------------------------
    if positions("SwapRollback") or positions("RollbackBind"):
        return "a swap's rollback reinstalls the switch"
    own_bind = next((r for r in run if r["point"] == "BuildBind"), None)
    if own_bind is not None and any(t["point"] == "BuildBind" and t.get("domain") == own_bind.get("domain")
                                    for t in tagged):
        return "two acquisition layers on one slot"

    # --- What the run's steps refer to ------------------------------------------------------------------------------
    first_fb = own_bind.get("providerInstance") if own_bind is not None else None
    composed_at = next((p for p, r in enumerate(run) if r["point"] == "AcquireComposed"), None)
    stack_id = run[composed_at]["providerInstance"] if composed_at is not None else None
    scope_close = next(iter(positions("ScopeClose")), None)
    released = next(iter(positions("AcquireReleaseOwned")), None)
    switched_ok = next((p for p, r in enumerate(run) if r["point"] == "AcquireSwitched" and r["arg"] == "true"), None)
    first_swap = next(iter(positions("SwapBind")), None)
    fresh_closed = next(iter(positions("FreshFallbackClosed")), None)

    def within(p, lo, hi):
        return p is not None and lo is not None and lo <= p and (hi is None or p <= hi)

    # Owner windows: the owner's RetireSiblings to the test's OwnerTornDown, in this instance's sequence. A tagged line
    # is placed by its sequence number.
    owner_windows = []
    for t in tagged:
        if t["point"] == "RetireSiblings" and t["instance"] == OWNER:
            start = sum(1 for r in run if r["seq"] < t["seq"])
            done = next((p for p in positions("OwnerTornDown") if p >= start), None)
            if done is not None and not any(w[0] <= start <= w[1] for w in owner_windows):
                owner_windows.append((start, done))
    if positions("OwnerTornDown") and not owner_windows:
        raise ValueError("OwnerTornDown without the owner's RetireSiblings (instance 'owner')")

    def in_owner_window(p):
        return next((w for w in owner_windows if w[0] <= p <= w[1]), None)

    # This instance's own teardowns: ShutdownStart..ShutdownDone pairs.
    pairs = []
    for s in positions("ShutdownStart"):
        d = next((p for p in positions("ShutdownDone") if p > s), None)
        if d is None:
            raise ValueError("ShutdownStart without its ShutdownDone")
        pairs.append((s, d))
    user_shutdowns = [(s, d) for s, d in pairs
                      if in_owner_window(s) is None and (scope_close is None or d < scope_close)]

    # The switch's shutdown calls: ProviderShutDown position, its ShutdownReturned position (None while it hangs), and
    # whether it reached the stack.
    returned_at = {}
    for p, r in enumerate(run):
        if r["point"] == "ShutdownReturned":
            returned_at[r["arg"].split()[0]] = p
    calls = []
    for p, r in enumerate(run):
        if r["point"] == "ProviderShutDown" and r.get("providerInstance") in {stack_id, first_fb} - {None}:
            # 1 or 0: Trace.tla compares the flags it reads with numbers.
            to_stack = int(stack_id is not None and r["providerInstance"] == stack_id and composed_at < p)
            calls.append({"start": p, "ret": returned_at.get(r["arg"]), "stack": to_stack})

    # ApiShutdownElapsed: an owning release whose API shutdown returned with the serving stack's shutdown still running.
    elapsed = False
    stack_shut_before_close = any(c["stack"] and c["ret"] is not None and scope_close is not None
                                  and c["ret"] < scope_close for c in calls)
    if owning and switched_ok is not None and scope_close is not None and switched_ok < scope_close \
            and not stack_shut_before_close:
        in_window = [c for c in calls if c["stack"] and within(c["ret"], scope_close, released)]
        running = [c for c in calls if c["stack"] and (released is None or c["start"] < released)
                   and (c["ret"] is None or (released is not None and c["ret"] > released))]
        elapsed = not in_window and bool(running)

    # Which step each switch shutdown's return belongs to.
    sdk_steps = {}             # return position -> stack flag, for SdkShutDownRuns
    window_stack = {}          # ("release" | ("user", s) | ("owner", start)) -> stack flag
    for c in calls:
        ret = c["ret"]
        if ret is None:
            continue  # a hung shutdown() takes no step (gap G1); End's stack is then not observed
        user = next(((s, d) for s, d in user_shutdowns if s <= ret <= d), None)
        if owning and scope_close is not None and within(ret, scope_close, released) and not elapsed:
            window_stack["release"] = window_stack.get("release", 0) | c["stack"]
        elif owning and user is not None:
            window_stack[("user", user[0])] = window_stack.get(("user", user[0]), 0) | c["stack"]
        elif (first_swap is not None and c["start"] > first_swap) or (elapsed and c["stack"]):
            sdk_steps[ret] = c["stack"]
        elif in_owner_window(ret) is not None:
            w = in_owner_window(ret)
            window_stack[("owner", w[0])] = window_stack.get(("owner", w[0]), 0) | c["stack"]
        elif c["stack"]:
            started = next(((s, d) for s, d in user_shutdowns if s <= c["start"] <= d), None)
            if owning and started is not None and ret > started[1]:
                return "ff.shutdown()'s API wait elapsed"
            return "an API shutdown without the owner's retire"
        # a first fallback's shutdown by an API shutdown: no step of the model

    # --- The labels -------------------------------------------------------------------------------------------------
    out = []

    def emit(action, attempt=0, owned="", **fields):
        out.append(dict(common, action=action, attempt=attempt, owned=owned, **fields))

    # The rejection windows: per attempt, AcquireVerifyFailed .. AcquireRejected.
    windows = {}
    for p, r in enumerate(run):
        if r["point"] == "AcquireVerifyFailed":
            k = attempt_of(r)
            q = next((q for q in range(p + 1, len(run)) if run[q]["point"] == "AcquireRejected"
                      and run[q].get("attempt") == r["attempt"]), None)
            # A release that never completes (its shutdown() hangs) leaves the window open to the end of the run.
            between = next((x for x in range(p + 1, len(run) if q is None else q)
                            if run[x]["point"] == "AcquireAbandoned" and run[x].get("attempt") == r["attempt"]),
                           None)
            later = q is not None and any(s["point"] == "AcquireAttemptStart" for s in run[q + 1:])
            atomic = q is not None and between is None and not later
            windows[k] = {"rejected": q, "between": between, "atomic": atomic}

    failed, abandoned, verify_failed, settled = set(), set(), set(), set()
    releasing = set()          # attempts whose rejected candidate is being released, labelled VerifyRejects
    real = stack = None
    late = {}
    composed = refused = False
    release_taken = False
    swapped = user_down = False
    closed_seen = False
    owner_done = set()

    def abandon_early(k, r, pos):
        nonlocal release_taken
        later = next((s for s in run[pos + 1:]
                      if s["point"] == "AcquireAbandoned" and s["attempt"] == r["attempt"]), None)
        if later is None:
            return False
        abandoned.add(k)
        settled.add(k)
        if later["arg"] == "true":
            emit("FixRelease1")
            release_taken = True
        else:
            emit("Timeout", k)
        return True

    for pos, r in enumerate(run):
        point = r["point"]
        if point == "AcquireVerifyFailed":
            k = attempt_of(r)
            verify_failed.add(k)
            if not windows[k]["atomic"]:
                emit("VerifyRejects", k)
                releasing.add(k)
        elif point == "AcquireAccepted":
            emit("AttemptOk", attempt_of(r))
            real = r["providerInstance"]
        elif point == "AcquireRejected":
            k = attempt_of(r)
            if k in verify_failed:
                settled.add(k)
                if windows[k]["atomic"]:
                    emit("VerifyFails", k)
                    real = r["providerInstance"]
                elif windows[k]["between"] is None:
                    emit("RejectReleased", k)
                    releasing.discard(k)
                    late[k] = r["providerInstance"]
                else:
                    emit("RejectReleasedLate", k)
                    releasing.discard(k)
                    late[k] = r["providerInstance"]
                continue
            if k not in abandoned and not abandon_early(k, r, pos):
                return "a verify interrupted with its attempt in progress"
            emit("LateArrive", k)
            late[k] = r["providerInstance"]
        elif point == "AcquireFailed":
            k = attempt_of(r)
            if k in abandoned:
                emit("LateFail", k)
            else:
                later = next((s for s in run[pos + 1:]
                              if s["point"] == "AcquireAbandoned" and s["attempt"] == r["attempt"]), None)
                if later is not None and later["arg"] == "true":
                    emit("FixRelease1")
                    emit("LateFail", k)
                    release_taken = True
                    abandoned.add(k)
                else:
                    emit("AcquireFails", k)
            failed.add(k)
        elif point == "AcquireAbandoned":
            k = attempt_of(r)
            if k in releasing and windows[k]["between"] == pos:
                abandoned.add(k)
                if r["arg"] == "true":
                    emit("InterruptDuringRelease", k)
                    release_taken = True
                else:
                    emit("TimeoutDuringRelease", k)
                continue
            if k in failed or k in settled:
                continue
            abandoned.add(k)
            if r["arg"] == "true":
                emit("FixRelease1")
                release_taken = True
            else:
                emit("Timeout", k)
        elif point == "AcquireLateArrival":
            k = attempt_of(r)
            if k not in abandoned:
                abandon_early(k, r, pos)
            emit("LateArrive", k)
            late[k] = r["providerInstance"]
        elif point == "AcquireComposed":
            emit("Compose")
            composed, stack = True, r["providerInstance"]
        elif point == "AcquireStackInit" and r["arg"] == "true":
            emit("InitOk")
        elif point == "AcquireSwitched":
            if r["arg"] == "true":
                emit("SwitchOk")
            else:
                refused = True
        elif point == "AcquireDiscarded":
            emit("SwitchRefused" if refused else "InitFails" if composed else "ComposeThrows")
        elif point == "AcquireReleaseInterrupted":
            if release_taken:
                release_taken = False
            else:
                emit("FixRelease1")
        elif point == "ScopeClose":
            closed_seen = True
            if elapsed:
                emit("ApiShutdownElapsed")
            elif owning and switched_ok is not None and switched_ok < pos:
                emit("FixRelease2", stack=window_stack.get("release", 0))
            else:
                emit("FixRelease2")
        elif point == "AcquireReleaseOwned":
            held = r.get("providerInstance", "")
            owned = ("none" if not held else "stack" if composed and held == stack
                     else "real" if held == real else "unknown")
            emit("FixRelease3", owned=owned)
        elif point == "FreshFallbackClosed":
            if pos == fresh_closed:
                emit("ReleaseBegins")
        elif point == "SwapBind":
            if pos == first_swap and not swapped:
                swapped = True
                emit("UserSwapAway")
        elif point == "ShutdownDone":
            user = next(((s, d) for s, d in user_shutdowns if d == pos), None)
            if user is not None and not user_down:
                user_down = True
                emit("UserShutdown", stack=window_stack.get(("user", user[0]), 0))
        elif point == "OwnerTornDown":
            w = next((w for w in owner_windows if w[1] == pos), None)
            if w is not None and not owner_done:
                owner_done.add(w)
                fields = {"stack": window_stack.get(("owner", w[0]), 0)}
                release_inside = scope_close is not None and w[0] <= scope_close <= w[1] or \
                    released is not None and w[0] <= released <= w[1]
                if not release_inside:
                    retire_inside = any(w[0] <= s and d <= w[1] for s, d in pairs)
                    still_open = scope_close is None or scope_close > w[0]
                    fields["retired"] = 1 if retire_inside and still_open and not user_down else 0
                emit("OwnerTearsDown", **fields)
        if pos in sdk_steps:
            emit("SdkShutDownRuns", stack=sdk_steps[pos])

    end = ends[0]
    shuts = {}
    for entry in filter(None, end.get("shuts", "").split(",")):
        instance, n = entry.rsplit(":", 1)
        shuts[instance] = int(n)

    def flag(key):
        return {"true": 1, "false": 0}.get(end.get(key, ""), -1)

    single = len(index) == 1
    fields = dict(shuts=shuts.get(real, -1) if real else -1,
                  abShuts=[shuts.get(late[k], -1) if k in late else -1 for k in range(1, attempts + 1)],
                  stack=int(end["stack"]) if end.get("stack") else -1,
                  resource=1,
                  closed=flag("closed") if single else -1,
                  shutAfterClose=flag("shutAfterClose") if single else -1)
    if end.get("fbShuts", "") != "":
        fields["fbShuts"] = int(end["fbShuts"])
    for f in ("fbClosed", "fbShutAfterClose"):
        if end.get(f, "") != "":
            fields[f] = flag(f)
    out.append(dict(common, action="End", attempt=0, owned="", **fields))
    return out


if __name__ == "__main__":
    result = labels(read(sys.argv[1]))
    if isinstance(result, str):
        print(result)
    else:
        for a in result:
            print(json.dumps(a))
