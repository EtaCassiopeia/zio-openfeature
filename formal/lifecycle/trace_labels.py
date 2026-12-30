"""Turn a recorded run (the lifecycle probe points a test passed) into the model actions it took.

Input: ndjson lines {"seq": n, "point": "<LifecycleProbe point name>", "arg": "<payload or empty>"}, possibly
out of order (several threads record), with a {"point": "Begin"} marker once the instance is built. A line may also
name the providers its point concerns: `providerInstance` (and `watchInstance`), an identity hash that tells apart
providers sharing a name; `provider`/`watch` are their names, `caller` the thread of a shutdown.
Output: a list of model actions, each {"action": label, ...} with what the run recorded about it (a delivered event's
type, the SDK state a swap or its rollback settled in, whether the rollback succeeded), or None when the run uses something
the model does not cover. The Begin line's arg is "pending" when the initial provider's initialize() had not settled by
then (an async build); every label carries that as `pending`. A run without its Begin marker raises ValueError: the
recording is broken.

The mapping (formal/lifecycle/README.md, "Trace validation"):
  SwapStart                          -> SwapStart, naming its provider
  SdkBind                            -> SdkBind
  ApplySignal(SwapSucceeded(_))      -> SwapDone, settled in its state
  SwapTimeout                        -> SwapTimeout
  SwapReconcile                      -> SwapReconcile, carrying `status`: the last StatusWritten before the swap's
                                        SwapDone point, which is the status the swap ends on ("" when it wrote none, or
                                        when an event was delivered between SwapReconcile and SwapDone: the model's
                                        step does not include a write that comes after it), and `dropped`: the kinds
                                        of the bound provider's events delivered while the swap's gate was up, which
                                        the gate dropped and the reconcile may still read from the SDK's state
  RollbackRefused after SwapRollback -> that step becomes SwapRollbackRefused: the rollback's registration was refused
                                        before it bound, and the failed provider is installed again
  SwapRollback                       -> SwapRollback, or SwapRollbackUnbound when the swap
                                        recorded no SdkBind (its registration was refused), carrying `seenBefore`:
                                        whether the swap's provider instance appeared on any record before the
                                        swap's SwapStart, the Begin line included
  OrphanRecorded, no timeout or
    rollback in the same swap        -> SwapFailNoRollback
  ApplySignal(SwapFailed), no other
    outcome by SwapReconcile         -> SwapFailNoRollback, before SwapReconcile (an instance that does not own its API
                                        records no orphan)
  OrphanRecorded after a rollback    -> the run is not covered: a rollback that timed out, whose wait the model folds
                                        into SwapRollback
  DeliverEvent, outside a swap and
    before any shutdown              -> Deliver, carrying `status`: the StatusWritten that follows it, when exactly one
                                        delivery is waiting for its write and the status is not Fatal (the model's SDK
                                        state FATAL is final for a provider, the SDK's is not)
  DeliverEvent, outside a swap, from
    another provider than the slot's
    (by name), with no signal applied -> not a step: the slot moved on after the SDK picked the handler, and the bridge
                                        ignored the event
  DeliverEvent in a swap after
    GateDown, no InitOutcome since,
    before SwapReconcile, from the
    provider the slot binds (by name) -> Deliver, without a status: the gate is down in the code but not in the model,
                                        whose SwapReconcile reads the state the event reported
  OrphanDropped, outside a shutdown
    or scope close, inside a swap
    too (a failed swap settles an
    earlier one's entry)             -> OrphanResolved, naming the entry's provider and the one it watches. The claim
                                        (the OrphanResolved point) comes before the settle's wait for the SDK's shutdown
                                        and is no step: the entry leaves the record at OrphanDropped.
                                        An entry claimed and its provider shut down before a teardown starts is resolved
                                        there, before the teardown's step, when its drop comes after the teardown began.
  InitOutcome                        -> InitOutcome, naming the provider, `ok` whether its initialize() returned. A
                                        pending Begin's own provider may record it just before the Begin line.
  ProviderShutDown outside a
    teardown, on the SDK's executor  -> ShutDownOld, naming the provider (the SDK's queued shutdown of a replaced one)
  ShutdownStart, ShutdownDone,
  ScopeClose                         -> themselves
The optional branches (Lifecycle.tla `Branches`):
  SwapRollback whose rollback bound
    again, then OrphanRecorded (an
    owner) or the swap's SwapReconcile
    with nothing settled (a non-owner) -> SwapRollbackTimeout: the rollback's own wait timed out. That OrphanRecorded is
                                        the watch on the failed provider, part of the step.
  OrphanDropped of an entry whose
    previous provider the watcher shut
    down itself after its claim, its
    watched provider initialized      -> OrphanResolvedWaitElapsed instead of OrphanResolved: the watcher's wait for the
                                        SDK's shutdown elapsed
  SwapRefused<why>, the test's record
    of a setProvider it saw refused   -> SwapRefused, naming the provider, carrying `refusal` (StillShuttingDown,
                                        ShutdownQueued or Closed): a check of the state, no step
  ShutdownReturned outside a teardown
    of a call a StillShuttingDown
    refusal of its provider waited on -> ShutdownReturnsLate, naming the provider
  BuildReturned (a run whose Begin,
    arg "building", came before its
    synchronous build)               -> BuildSeed, carrying `status`: the status the build returned the instance in. Every
                                        label of such a run carries `building`.
A run of several instances on one API (lines tagged `instance`) is first projected onto the instance whose build binds
the Begin line's provider (`project`): its own lines, the test's, and the wrapper lines of the providers it registered.
A sibling's swap off a provider this instance names later, but has not bound, is SiblingMovesOff; the SDK's executor
running that shutdown SdkShutDownSibling; the API's owner retiring this live instance and tearing the API down
SiblingOwnerTearDown, carrying the status the retirement wrote last and the teardown's counts over this instance's
providers.
A named provider is `q0` (the Begin line's instance, and only that), `q1`, `q2`, ... by first appearance of its
instance in seq order: a label's `provider` and `watch` hold that name, or "" when the record carries no identity.
Everything else is part of one of those steps, or no action at all: the StatusWritten points (read as the `status` of the
step they fall in), LateReady, SwapSkipped (a
setProvider of the bound provider, which changes nothing), the SwapDone point that closes every swap, GateDown (the
gate dropping inside it), deliveries while a swap's gate is up (the model drops those) and those after it that are not
the bound provider's, and deliveries once a shutdown
has started (the bridge is deregistered then; a handler already running records one anyway). Watchdog is not modelled.
AwaitSdkShutDown is the wait SwapStart's guard stands for, before the swap starts.
InitEntering, InitEntered and InitReturned, which the registered wrapper records, are SDK steps (an `initialize()` running and
returning), which the check leaves free. The model's SdkInitOk and SdkInitFail are pinned to the InitOutcome records,
and its SdkShutDownOld to the ShutDownOld ones, but only in a run that records some: an older recording leaves them
free. A recording without OrphanDropped resolves an entry at its OrphanResolved claim, as before. ProviderShutDown and
ShutdownReturned(ok) are counted on the teardown they
fall in: a ShutdownDone or ScopeClose label carries `shuts`, how many providers' shutdown() the teardown called,
`threw`, how many of those calls threw, and `returned`, how many returned at all (the rest outlived the bound); the
model's TearDown may shut down no more providers, and no more of each behaviour, than the run counted (the SDK's
executor can run a queued shutdown inside the teardown that the model placed before it, so the run may count more).
Every label carries `owner`: the build's BuildBind with `owns` true, or an OrphanRecorded point, marks the instance as
owning its API, the topology whose teardown the counts constrain. Shutdown points outside a teardown (the SDK's shutDownOld, an orphan's settle, a rollback's
cleanup) stay free. A run recorded before the wrapper had these
points carries `shuts = -1`, and the check does not constrain its teardowns.
"""
import json
import re
import sys


SDK_THREAD = "openfeature-provider-thread-"
WRAPPER_POINTS = {"InitEntering", "InitEntered", "InitReturned", "InitOutcome", "ProviderShutDown", "ShutdownReturned"}
# A retired instance's own points between the owner's RetireSiblings and the end of its API teardown.
RETIRED_POINTS = {"ShutdownStart", "ShutdownDone", "StatusWritten", "ApplySignal"}


def _begin(records):
    begin = next((k for k, r in enumerate(records) if r["point"] == "Begin"), None)
    if begin is None:
        raise ValueError("the run has no Begin marker")
    return begin


def project(records):
    """A run of several instances on one API, as the instance its Begin line names sees it.

    That instance (`me`) is the last one built before Begin on the Begin line's provider, or, in a run that begins
    before its build, the first one after. Kept: its lines, the test's (untagged), and the wrapper lines of the providers
    it registered (a wrapper records with the probe of the instance that first wrapped it, so these may carry another
    tag): an InitOutcome when the provider's latest registration is this instance's, a ProviderShutDown and its
    ShutdownReturned. Added, at the sibling's record:
      SiblingMovesOff   a sibling's swap off x succeeded (its SwapDone point), x named by this instance later and not
                        bound by it yet, nor the provider it binds: the SDK has x's shutdown decided;
      SiblingShutDown   (a renamed ProviderShutDown) the SDK's executor running such a shutdown of x;
      SiblingTearDown   the API's owner retires this live instance (RetireSiblings): this instance's teardown points
                        and its providers' shutdowns until the owner's API teardown ends are renamed Retired*.
    """
    records = sorted(records, key=lambda r: r["seq"])
    begin = _begin(records)
    initial = records[begin].get("providerInstance")
    binds = [k for k, r in enumerate(records) if r["point"] == "BuildBind" and r.get("providerInstance") == initial]
    before = [k for k in binds if k < begin]
    at = before[-1] if before else (binds[0] if binds else None)
    me = records[at].get("instance") if at is not None else None
    if not me:
        raise ValueError("no build binds the Begin line's provider")
    later = {r.get("providerInstance") for r in records[begin + 1:]
             if (r.get("instance") == me and r["point"] == "SwapStart")
             or (r.get("instance") is None and r["point"].startswith("SwapRefused"))}
    registered = {initial}
    mine = {initial}  # the providers this instance has bound
    latest, bound, target, moving, succeeded, pname = {}, {}, {}, {}, {}, {}
    sib_pending, calls = {}, {}
    live, window, owner_done = True, False, False
    out = []
    for k, r in enumerate(records):
        tag, point = r.get("instance"), r["point"]
        p = r.get("providerInstance", "")
        if p:
            pname.setdefault(p, r.get("provider", ""))
        if point == "BuildBind":
            bound[tag] = p
            latest[p] = tag
        if k <= begin:
            if k == begin or tag in (None, me):
                out.append(r)
            continue
        # The owner's API teardown has ended at the first line of this instance, or of the test, after the owner's close.
        # Not at a DeliverEvent, nor the signal it applies: the SDK's event threads deliver one queued before the
        # retirement at any time.
        delivery = point == "DeliverEvent" or (point == "ApplySignal" and r.get("arg", "").startswith("Event"))
        if window and owner_done and point not in WRAPPER_POINTS and not delivery and tag in (None, me):
            window = False
        if point in WRAPPER_POINTS:
            if point == "InitOutcome":
                if latest.get(p) == me:
                    out.append(r)
            elif point == "ProviderShutDown":
                call = r.get("arg", "")
                if p not in registered:
                    calls[call] = "drop"
                elif window:
                    calls[call] = "retired"
                    out.append(dict(r, point="RetiredProviderShutDown"))
                elif r.get("caller", "").startswith(SDK_THREAD) and sib_pending.get(p, 0) > 0:
                    sib_pending[p] -= 1
                    calls[call] = "sibling"
                    out.append(dict(r, point="SiblingShutDown"))
                else:
                    calls[call] = "keep"
                    out.append(r)
            elif point == "ShutdownReturned":
                how = calls.get((r.get("arg", "").split() or [""])[0], "drop")
                if how == "retired":
                    out.append(dict(r, point="RetiredShutdownReturned"))
                elif how != "drop":
                    out.append(r)
            elif tag == me:
                out.append(r)
            continue
        if tag is None:
            out.append(r)
            continue
        if tag == me:
            if point == "SwapStart":
                registered.add(p)
                latest[p] = me
                target[me] = p
            elif point == "SdkBind":
                mine.add(target.get(me))
                bound[me] = target.get(me)
            if window and point in RETIRED_POINTS:
                out.append(dict(r, point="Retired" + point))
                continue
            if point in ("ScopeClose", "ShutdownDone"):
                live = False
            out.append(r)
            continue
        # A sibling's line.
        if point == "SwapStart":
            latest[p] = tag
            target[tag] = p
            succeeded[tag] = False
            moving.pop(tag, None)
        elif point == "SdkBind":
            moving[tag] = bound.get(tag)
            bound[tag] = target.get(tag)
        elif point == "ApplySignal" and r.get("arg", "").startswith("SwapSucceeded"):
            succeeded[tag] = True
        elif point == "SwapDone":
            x = moving.pop(tag, None)
            if succeeded.get(tag) and x and x in later and x not in mine and x != bound.get(me):
                sib_pending[x] = sib_pending.get(x, 0) + 1
                registered.add(x)
                out.append({"seq": r["seq"], "point": "SiblingMovesOff", "arg": "", "provider": pname.get(x, ""),
                            "providerInstance": x})
        elif point == "RetireSiblings" and live and not window:
            window, owner_done = True, False
            out.append({"seq": r["seq"], "point": "SiblingTearDown", "arg": ""})
        elif point in ("ScopeClose", "ShutdownDone") and window:
            owner_done = True
    # The run records ProviderShutDown points (labels' `recorded`), whichever of them the projection keeps.
    if any(r["point"] == "ProviderShutDown" for r in records):
        out.append({"seq": records[begin]["seq"] - 0.25, "point": "ProviderShutDown", "arg": "", "caller": ""})
    return sorted(out, key=lambda r: r["seq"])


def _rollback_timeouts(records, begin):
    """The rollbacks whose own wait timed out: (the indices of their SwapRollback records, the indices of the
    OrphanRecorded records that are part of them). A rollback that bound again (RollbackBind), and then, in the same
    swap, an OrphanRecorded (an owner watches the failed provider against the restored registration), or the swap's
    SwapReconcile with no RollbackSucceeded, RollbackRefused or InitOutcome of the restored provider in between (a
    non-owner records no orphan). The restored provider's initialize() runs on another thread, so its InitOutcome may
    also be recorded before the RollbackBind; its instance tells it apart there from the late outcome of an earlier
    hung provider."""
    rollbacks, orphans = set(), set()
    swap = None
    installed = records[begin].get("providerInstance")
    for k in range(begin + 1, len(records)):
        r = records[k]
        point, arg = r["point"], r.get("arg", "")
        if point == "SwapStart":
            swap = {"rollback": None, "bind": False, "orphan": False, "settled": False,
                    "new": r.get("providerInstance"), "prev": installed}
        elif swap is None:
            continue
        elif point == "SdkBind":
            installed = swap["new"]
        elif point == "SwapRollback" and swap["rollback"] is None:
            swap["rollback"] = k
        elif point == "RollbackBind" and swap["rollback"] is not None:
            swap["bind"] = True
            installed = swap["prev"]
        elif (point == "InitOutcome" and swap["rollback"] is not None and swap["prev"] is not None
              and r.get("providerInstance") == swap["prev"]):
            swap["settled"] = True
        elif swap["bind"] and (point == "RollbackRefused" or (point == "ApplySignal"
                                                             and arg.startswith("RollbackSucceeded"))):
            swap["settled"] = True
        elif swap["bind"] and point == "InitOutcome":
            swap["settled"] = True
        elif point == "OrphanRecorded" and swap["bind"] and not swap["orphan"] and not swap["settled"]:
            swap["orphan"] = True
            rollbacks.add(swap["rollback"])
            orphans.add(k)
        elif point == "SwapReconcile" and swap["bind"] and not swap["orphan"] and not swap["settled"]:
            rollbacks.add(swap["rollback"])
        elif point == "SwapDone":
            swap = None
    return rollbacks, orphans


def _self_shut(records, begin):
    """The indices of the claims (OrphanResolved) and drops (OrphanDropped) of the entries the watcher shut down itself:
    between claim and drop its previous provider was shut down off the SDK's executor, while the watched provider's
    last InitOutcome before the claim was ok (the watcher's wait for the SDK's shutdown elapsed)."""
    out = set()
    for k in range(begin + 1, len(records)):
        r = records[k]
        a, b = r.get("providerInstance"), r.get("watchInstance")
        if r["point"] != "OrphanResolved" or not a or not b:
            continue
        drop = next((j for j in range(k + 1, len(records)) if records[j]["point"] == "OrphanDropped"
                     and records[j].get("providerInstance") == a and records[j].get("watchInstance") == b), None)
        if drop is None:
            continue
        shut = any(records[j]["point"] == "ProviderShutDown" and records[j].get("providerInstance") == a
                   and not records[j].get("caller", "").startswith(SDK_THREAD) for j in range(k + 1, drop))
        outcomes = [x for x in records[begin + 1:k] if x["point"] == "InitOutcome" and x.get("providerInstance") == b]
        if shut and outcomes and outcomes[-1].get("arg") == "true":
            out |= {k, drop}
    return out


def _retired(records, k):
    """The SiblingOwnerTearDown fields for the SiblingTearDown record at k, or None when the retirement did not end."""
    after = records[k + 1:]
    if not any(r["point"] == "RetiredShutdownDone" for r in after):
        return None
    shuts, threw, returned, calls, status = 0, 0, 0, set(), ""
    for r in after:
        if r["point"] == "RetiredProviderShutDown":
            shuts += 1
            calls.add(r.get("arg", ""))
        elif r["point"] == "RetiredShutdownReturned":
            parts = r.get("arg", "").split()
            if parts and parts[0] in calls:
                calls.discard(parts[0])
                returned += 1
                threw += len(parts) > 1 and parts[1] == "false"
        elif r["point"] == "RetiredStatusWritten":
            status = r.get("arg", "")
    return {"shuts": shuts, "threw": threw, "returned": returned, "status": status}


def labels(records):
    records = sorted(records, key=lambda r: r["seq"])
    if len({r["instance"] for r in records if r.get("instance")}) > 1:
        records = project(records)
    begin = _begin(records)
    timeouts, timeout_orphans = _rollback_timeouts(records, begin)
    self_shut = _self_shut(records, begin)
    out = []
    names = {}
    # The SDK's executor, which runs shutDownOld; the library's own calls run on the ZIO blocking pool.
    sdk_thread = SDK_THREAD

    def who(r, key):
        """The model name of the provider instance `r` records under `key`, or "" when it records none."""
        instance = r.get(key)
        if not instance:
            return ""
        # q0 is the Begin line's provider alone: a run whose Begin names none must not make its first swap's q0.
        return names.setdefault(instance, f"q{len(names) + (0 if 'q0' in names.values() else 1)}")

    pending = records[begin].get("arg") == "pending"
    # The run began before its synchronous build: its points follow, and BuildReturned ends it.
    building = records[begin].get("arg") == "building"
    # A recorder that records every initialize() outcome says so on Begin; one that does not leaves the model's free.
    pin_inits = records[begin].get("pins") == "inits"
    initial = records[begin].get("providerInstance")
    if initial:
        names[initial] = "q0"
    # The metadata name of each model provider: a delivered event names its provider by that alone.
    provider_names = {"q0": records[begin].get("provider", "")}
    for r in records[begin + 1:]:  # first appearance in seq order, not in the order the labels are made
        for key in ("providerInstance", "watchInstance"):
            who(r, key)
    recorded = any(r["point"] == "ProviderShutDown" for r in records)
    # The run's instance owns its API when its build says so (`owns` on the BuildBind before Begin), or when it records
    # an orphan, which only an owner does; the model then takes the owning topology, whose teardown the counts
    # constrain. Without either, the model may take either topology.
    owner = any(r["point"] == "OrphanRecorded" for r in records) or any(
        r["point"] == "BuildBind" and r.get("owns") == "true" for r in records[:begin]) or (building and any(
            r["point"] == "BuildBind" and r.get("owns") == "true" and r.get("providerInstance") == initial
            for r in records[begin + 1:]))
    teardown = None
    in_swap = False
    swap_outcome = None
    rollback = None
    failed = False
    bound_new = False
    swap_prev = None  # the provider bound when the swap started
    swap_seen = False  # the swap's provider instance appeared in the run before the swap started
    bound = "q0"  # the provider the slot binds
    gate_down = False  # a swap's GateDown has been recorded, and no initialize() outcome since
    reconcile = None  # the swap's SwapReconcile label, which closes its status
    swap_status = ""  # the last status written since the swap started
    late_delivery = False  # an event was delivered between the swap's SwapReconcile and SwapDone
    dropped = []  # kinds of the bound provider's events the swap's gate dropped, which its SwapReconcile may read
    open_delivers = []  # Deliver labels outside a swap that no status write has been attributed to yet
    in_shutdown = False
    shut_down = False
    closed = False
    claims = []  # entries claimed and not yet dropped: [previous, watch, whether previous was shut down since, claim]
    made = {}  # each shutdown() call outside a teardown, by number: the provider it was for
    refusals = set()  # the providers a StillShuttingDown refusal was recorded for, since their call was made
    # A recording made before the settle recorded its drop marks an entry resolved at its claim, as before.
    resolved = "OrphanDropped" if any(r["point"] == "OrphanDropped" for r in records) else "OrphanResolved"

    def act(label, **fields):
        entry = {"action": label, "event": "", "state": "", "ok": False, "shuts": -1, "threw": 0, "returned": 0,
                 "owner": owner, "provider": "", "watch": "", "pending": pending, "building": building,
                 "pinInits": pin_inits, "status": "", "seenBefore": False, "dropped": [], "refusal": ""}
        entry.update(fields)
        if label != "Deliver":
            open_delivers.clear()
        out.append(entry)
        return entry

    calls = set()  # the shutdown() calls the current teardown made, by number, until they return

    def count(entry, point, arg):
        if entry is None or not recorded:
            return
        if point == "ProviderShutDown":
            entry["shuts"] = max(entry["shuts"], 0) + 1
            calls.add(arg)
        # A return counts for the teardown that made the call; one whose call came before the teardown (a late return
        # of the SDK's queued shutdown) does not.  A run recorded before the points numbered their call pairs returns
        # with calls by count.
        elif point == "ShutdownReturned":
            parts = arg.split()
            call, ok = (parts[0], parts[1]) if len(parts) == 2 else ("", parts[0])
            if (call in calls) if call else entry["returned"] < entry["shuts"]:
                calls.discard(call)
                entry["returned"] += 1
                entry["threw"] += ok == "false"

    # The pending initial provider's init can end between Begin's check and its line, so its outcome precedes the line.
    if pending and initial:
        for r in records[:begin]:
            if r["point"] == "InitOutcome" and r.get("providerInstance") == initial:
                act("InitOutcome", provider="q0", ok=r.get("arg") == "true")

    def resolve_claims():
        """An entry whose provider was shut down after its claim has settled, though its drop may come after the
        teardown that is starting: the model resolves it before the teardown's step."""
        for claim in [c for c in claims if c[2]]:
            act("OrphanResolvedWaitElapsed" if claim[3] in self_shut else "OrphanResolved", provider=claim[0],
                watch=claim[1])
            claims.remove(claim)

    for k, r in enumerate(records[begin + 1:], begin + 1):
        point, arg = r["point"], r.get("arg", "")
        if point == "Watchdog":
            return None
        if k in timeout_orphans:
            continue
        # The test's record of a setProvider it saw refused: a check, wherever it falls.
        if point.startswith("SwapRefused"):
            refusal = point[len("SwapRefused"):]
            act("SwapRefused", provider=who(r, "providerInstance"), refusal=refusal)
            if refusal == "StillShuttingDown":
                refusals.add(who(r, "providerInstance"))
            continue
        if point == "SiblingMovesOff":
            act("SiblingMovesOff", provider=who(r, "providerInstance"))
            continue
        if point == "SiblingShutDown":
            act("SdkShutDownSibling", provider=who(r, "providerInstance"))
            continue
        if point == "SiblingTearDown":
            fields = _retired(records, k)
            if fields is not None:
                act("SiblingOwnerTearDown", **fields)
                shut_down = True
            continue
        if point.startswith("Retired"):
            continue
        if point == "BuildReturned":
            act("BuildSeed", status=arg)
            continue
        if not (closed or in_shutdown):
            if point == "ProviderShutDown":
                made[arg] = who(r, "providerInstance")
                refusals.discard(made[arg])
            elif point == "ShutdownReturned" and made.get((arg.split() or [""])[0]) in refusals:
                provider = made.pop(arg.split()[0])
                refusals.discard(provider)
                act("ShutdownReturnsLate", provider=provider)
                continue
        # A provider whose name is read only once it has initialized (a multi-provider's) is "unknown" at SwapStart;
        # its InitOutcome names it, and its events name it so too.
        if (point == "InitOutcome" and who(r, "providerInstance") and r.get("provider") not in (None, "", "unknown")
                and provider_names.get(who(r, "providerInstance")) in (None, "", "unknown")):
            provider_names[who(r, "providerInstance")] = r["provider"]
        claiming = resolved == "OrphanDropped" and point == "OrphanResolved"
        if claiming and not (closed or in_shutdown) and who(r, "providerInstance"):
            claims.append([who(r, "providerInstance"), who(r, "watchInstance"), False, k])
        if point == "ProviderShutDown" and not (closed or in_shutdown):
            for claim in claims:
                claim[2] = claim[2] or claim[0] == who(r, "providerInstance")
        if point == "OrphanDropped":
            claims[:] = [c for c in claims if c[:2] != [who(r, "providerInstance"), who(r, "watchInstance")]]
        if closed:
            count(teardown, point, arg)
            continue
        if point == "ScopeClose":
            resolve_claims()
            teardown = act("ScopeClose", shuts=0 if recorded else -1)
            calls.clear()
            closed = True
            continue
        if in_shutdown:
            if point == "ShutdownDone":
                teardown["action"] = "ShutdownDone"
                in_shutdown = False
            else:
                count(teardown, point, arg)
            continue
        if point == "ShutdownStart":
            resolve_claims()
            act("ShutdownStart")
            # The teardown's points come between ShutdownStart and ShutdownDone; the entry is labelled at ShutdownDone.
            teardown = act("ShutdownDone", shuts=0 if recorded else -1)
            calls.clear()
            in_shutdown = shut_down = True
            continue
        if point == "InitOutcome":
            gate_down = False
            act("InitOutcome", provider=who(r, "providerInstance"), ok=arg == "true")
            continue
        if point == "ProviderShutDown" and r.get("caller", "").startswith(sdk_thread):
            act("ShutDownOld", provider=who(r, "providerInstance"))
            continue
        if point == "SwapStart":
            act("SwapStart", provider=who(r, "providerInstance"))
            provider_names[who(r, "providerInstance")] = r.get("provider", "")
            in_swap, swap_outcome, rollback, bound_new, failed = True, None, None, False, False
            swap_prev, swap_new = bound, who(r, "providerInstance")
            gate_down, reconcile, swap_status, late_delivery = False, None, "", False
            dropped = []
            swap_seen = bool(swap_new) and any(
                e.get("providerInstance") == r.get("providerInstance") for e in records[:k])
            continue
        if in_swap:
            succeeded = (re.match(r"(SwapSucceeded|RollbackSucceeded)\((Ready|Stale|Error|Fatal)\b", arg)
                         if point == "ApplySignal" else None)
            if point == "SdkBind":
                act("SdkBind")
                bound_new = True
                bound = swap_new
            elif succeeded and succeeded.group(1) == "SwapSucceeded" and swap_outcome is None:
                swap_outcome = "SwapDone"
                act("SwapDone", state=succeeded.group(2).upper())
            elif succeeded and succeeded.group(1) == "RollbackSucceeded" and rollback is not None:
                rollback["ok"] = True
                rollback["state"] = succeeded.group(2).upper()
            elif point == "SwapTimeout" and swap_outcome is None:
                swap_outcome = "SwapTimeout"
                act("SwapTimeout")
            elif point == "SwapRollback" and swap_outcome is None and k in timeouts:
                swap_outcome = "SwapRollbackTimeout"
                act("SwapRollbackTimeout")
                bound = swap_prev
            elif point == "SwapRollback" and swap_outcome is None:
                swap_outcome = "SwapRollback"
                rollback = act("SwapRollback" if bound_new else "SwapRollbackUnbound", seenBefore=swap_seen)
                bound = swap_prev
            # The rollback's registration was refused before it bound: the slot keeps the failed provider, which the
            # instance installs again.
            elif point == "RollbackRefused" and rollback is not None:
                rollback["action"] = "SwapRollbackRefused"
                bound = swap_new
            elif point == "OrphanRecorded" and swap_outcome == "SwapRollback":
                return None
            elif point == "OrphanRecorded" and swap_outcome is None:
                swap_outcome = "SwapFailNoRollback"
                act("SwapFailNoRollback")
            elif point == "ApplySignal" and arg.startswith("SwapFailed"):
                failed = True
            elif point == "SwapReconcile":
                if failed and swap_outcome is None:
                    swap_outcome = "SwapFailNoRollback"
                    act("SwapFailNoRollback")
                reconcile = act("SwapReconcile", dropped=list(dropped))
            # A failed swap settles an earlier swap's orphan before it ends; the model's OrphanResolved takes no lock.
            elif point == resolved:
                act("OrphanResolvedWaitElapsed" if k in self_shut else "OrphanResolved",
                    provider=who(r, "providerInstance"), watch=who(r, "watchInstance"))
            elif point == "GateDown":
                gate_down = True
            elif point == "StatusWritten":
                swap_status = arg
            elif point == "DeliverEvent":
                if reconcile is not None:
                    late_delivery = True
                elif shut_down or not r.get("provider") or r.get("provider") != provider_names.get(bound):
                    pass
                elif gate_down:
                    act("Deliver", event=arg.replace("PROVIDER_", ""))
                else:
                    dropped.append(arg.replace("PROVIDER_", ""))
            elif point == "SwapDone":
                in_swap = False
                if reconcile is not None and not late_delivery:
                    reconcile["status"] = swap_status
            continue
        if point == "DeliverEvent" and not shut_down and not ignored(records, k, provider_names.get(bound)):
            open_delivers.append(act("Deliver", event=arg.replace("PROVIDER_", "")))
        elif point == "StatusWritten":
            # Not Fatal: the model's SDK state FATAL is final for a provider, which the SDK's is not, so a run that
            # delivers more events after a fatal one would have no behaviour.
            if len(open_delivers) == 1 and arg != "Fatal":
                open_delivers[0]["status"] = arg
            open_delivers.clear()
        elif point == resolved:
            act("OrphanResolvedWaitElapsed" if k in self_shut else "OrphanResolved",
                provider=who(r, "providerInstance"), watch=who(r, "watchInstance"))
    # A run cut off inside a shutdown never reached ShutdownDone: the entry made for it is not a step it took.
    if in_shutdown:
        del out[-1]
    return out


def ignored(records, k, bound_name):
    """Whether the bridge ignored the delivery `records[k]`: it names another provider than the slot's, and no event
    signal follows before the next delivery. The SDK had picked the handler while that provider still held the slot, so
    the model has discarded the event. One the bridge did apply stays a `Deliver`, which the model then refuses."""
    name = records[k].get("provider")
    if not name or bound_name in (None, "", "unknown") or name == bound_name:
        return False
    for r in records[k + 1:]:
        if r["point"] == "DeliverEvent":
            return True
        if r["point"] == "ApplySignal" and r.get("arg", "").startswith("Event"):
            return False
    return True


def read(path):
    with open(path) as f:
        return [json.loads(line) for line in f if line.strip()]


if __name__ == "__main__":
    print(labels(read(sys.argv[1])))
