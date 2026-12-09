"""Turn a recorded run of several instances on one API (the probe points a test passed) into Registry.tla's actions.

Spec validation, Round 1 (spec/changelog.md): this is the supplied labeler (formal/registry/trace_labels.py, imported
unchanged for its STEPS and read; ZOF_TRACE_LABELS_DIR overrides where it is found) with its labels() extended to the
labels the widened spec/Registry.tla takes. The probe points are unchanged; only their reading is. What it adds to the
mapping below:
  ApplySignal(SwapSucceeded), the
    old provider held by no slot and
    not yet shut down              -> SwapDone carries `defer`: the swap saw its provider ready and returned before the
                                      SDK's task ran shutDownOld (the SDK's thread may be parked between them)
  ProviderShutDown of such a
    deferred provider              -> SdkShutOld, carrying the provider: the SDK's task ran it, whatever slot holds it
  ShutdownStart of the owner       -> OwnerClose carries `explicit`: its own shutdown(), with its scope still open, so
                                      its scope close tears the API down again (the owner is stale)
  BuildBind or UserBind after an
    explicit owner close           -> ApiReuse first: the SDK reset the API, and a layer is built on it again, or the
                                      user binds a provider on it
  ScopeClose of a stale owner      -> StaleClose; its RetireSiblings and the retirements after it are part of it, as for
                                      OwnerClose. An owner it retires is stale in turn
  FailedRegistration, FailDecided
    of a registry build's own
    provider after its Watchdog,
    with that provider's
    initialize() still running     -> BuildTimeout: the async build's init deadline failed it, and the call stays
                                      pending until its InitOutcome (InitSettle). It carries the watchdog's decision
                                      (`decided`, FailDecided's) and what came of it (`shut`): 1 when the provider's
                                      next ProviderShutDown is the library's own (not on an SDK thread). The failed
                                      build's release closes its scope, which interrupts the watchdog, so a decided
                                      shutdown may never run; the provider is then shut down by the SDK, at the latest
                                      with the API
  BuildRefused (the test's record
    of a build it saw refused)     -> Check and CreateRefused, carrying the provider. For a registry build then Evict,
                                      since the registry removes the promise before it fails the caller: at the test's
                                      Evicted record when one follows, else inferred there
  Evicted (the test's record that
    the registry's map no longer
    holds the domain's promise)    -> Evict of that refused build
  SwapRefused (the test's record
    of a swap it saw refused)      -> SwapRefused, carrying the provider, of the instance on that domain
  Lookup (the test's record that a
    getClient returned the client
    the registry had memoized)     -> Lookup of the domain, by an instance of its own that takes no other step
An Evict the labeler places without such a record (here, or at the domain's next RegistryInsert below) carries
`inferred`: no event of the code names it, so it covers nothing (harness/coverage.py).
The run's `swaps` constant counts SwapRefused labels too (the model's SwapRefused needs swaps < MaxSwaps).

Input: ndjson lines {"seq": n, "point": "<LifecycleProbe point name>", "arg": "<payload or empty>", ...}, possibly out
of order (several threads record). `instance` tags the instance a point belongs to; `providerInstance` names a provider
by its identity (not its wrapper's), and `domain` a slot, absent for the default one. A point a provider's wrapper
records carries the tag of the instance that wrapped it first. Lines without `instance` are the test's own steps on the
API (UserBind, UserApiShutdown, UserRetryInit). Output: a list of model actions {"action": label, ...}, or a string, the
reason the model does not cover the run.

A model instance is one build attempt, not one tag: a registry's retry under a domain's tag is another instance.

The mapping (formal/registry/trace-map.md):
  BuildBind                        -> Check, then Create, carrying the provider and `own`; then Complete for an async
                                      build outside a registry, which returns once its provider is bound. Under a
                                      registry tag whose last instance was evicted, a new model instance
  RegistryInsert                   -> no action for the domain's first promise (Check is taken at the binding: the
                                      semaphore is held from the lookup to the insert, and nothing in between touches
                                      another domain), nor for a retry after an attempt that never bound its slot (it
                                      took no step). A retry after one that bound: BuildFail of that instance, unless its
                                      scope close took it already, then Evict; its domain then has no instance
  ScopeClose of a registry build
    still running                  -> BuildFail: its failed wait for readiness released what it had to, then closed its
                                      client's scope
  FailedRegistration, FailDecided
    of a previous attempt's
    provider under its tag         -> ReleaseReplaced of that evicted instance, at FailDecided, carrying `shut`: a retry
                                      with another provider failed too, and the previous failed client released its own
  RegistryComplete                 -> Complete, unless a failure of the instance is deciding
  (a sync build's success)         -> Complete, taken before the instance's first step that needs it open: its swap's
                                      binding, its close, the owner's close
  SdkBind in a swap                -> SwapStart, carrying the SwapStart point's provider. A swap without one was refused
                                      before it bound, and changed nothing
  ApplySignal(SwapSucceeded)       -> SwapDone
  ProviderShutDown of a swap's old
    provider before its outcome,
    while a sibling holds the
    swap's provider                -> SwapOldShut (once per swap; the shutdown is still counted)
  FailedRegistration in a swap     -> SwapFailMark, the first; a later one is the rollback's decision, whose FailDecided
                                      gives SwapFail its `shut`
  SwapDone point, after a mark     -> SwapFail, with `shut`, or -1 when the library did not decide (the SDK did)
  SwapTimeout in a swap            -> SwapTimeout, carrying `recorded`: 1 when the instance's OrphanRecorded follows
                                      (an instance that owns its API records the provider the swap replaced). Not
                                      covered for a swap to a provider the user bound, which no wrapper reports on.
                                      The swap's SwapDone point then ends it, with no outcome
  InitOutcome of a timed-out
    swap's provider                -> InitSettle, carrying the provider and `ok`; one recorded before the swap's
                                      SwapTimeout is taken right after it. The orphan list's OrphanResolved and
                                      OrphanDropped, and the SDK's or the library's shutdown that follows, are part of it;
                                      after the owner's close they are part of OwnerClose (OrphanedProviders.resolveAll)
  FailedRegistration otherwise     -> FailMark; FailDecided -> FailDecide, carrying `shut`
  ShutdownDone, ScopeClose         -> CloseInstance of an instance that does not own the API (once, and not for one
                                      whose failed build was closed by its FailDecide)
  ShutdownStart, ScopeClose of the
    owner                          -> OwnerClose. Its RetireSiblings comes first: the others' teardowns after it are
                                      their retirement, part of OwnerClose, and nothing after it but the API's
                                      shutdowns is a step
  UserBind                         -> UserBind; not covered for a provider the library bound before, as its wrapper:
                                      the SDK then holds two registrations of it, which the model cannot tell apart
  ApiShutdown                      -> RegistryClose, the registry's finalizer, taken at the end of the run: the
                                      retirements (ShutdownDone) and the API's shutdowns that follow are part of it. Every
                                      instance that opened must have been torn down by then, by its own shutdown or its
                                      retirement (UnretiredSibling otherwise)
  UserApiShutdown                  -> the end of what is checked: the test's own api.shutdown(), which retires nothing
  ProviderShutDown                 -> counted per provider into End, up to the end of what is checked; the SDK's
                                      shutdown of a provider a successful retry replaced is Complete's in the model
  End                              -> last: `shuts`, how many times each provider's shutdown() ran (-1 for one the user
                                      bound, whose shutdowns no wrapper records)
A step of the model (STEPS, or a swap's success) from an instance that has closed, or after the API closed, is labelled
AfterClose; an owner's close before every other instance still on the API ended its retirement (a ShutdownDone after the
owner's RetireSiblings), UnretiredSibling; a second RegistryInsert for a domain whose client completed (open or
closed: the registry keeps its promise), SecondInsert. No behaviour takes these labels, so the run is rejected. The shutdowns after the API's own
shutdown are counted apart into End's `late`: one the model ran may land there.
Everything else (the lifecycle points of each instance, Watchdog, any other InitOutcome, ...) is part of one of these
steps.
Instances are named i1, i2, ... by binding, providers p1, p2, ... by first appearance, domains default, d1, ...
"""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
_CANDIDATES = [
    os.environ.get("ZOF_TRACE_LABELS_DIR", ""),
    os.path.join(HERE, "..", "..", "..", "registry"),
]
for _d in _CANDIDATES:
    if _d and os.path.exists(os.path.join(_d, "trace_labels.py")):
        sys.path.insert(0, os.path.abspath(_d))
        break
sys.dont_write_bytecode = True  # write no bytecode beside the supplied labeler
# The supplied labeler, unchanged: the points that are steps of the model (none may follow its instance's close, or the
# API's), and the reader of a raw run.
from trace_labels import STEPS, read  # noqa: E402,F401


def labels(records):
    records = sorted(records, key=lambda r: r["seq"])
    providers, domains = {}, {}

    def prov(r):
        key = r.get("providerInstance")
        if key is None:
            raise ValueError(f"{r['point']} at {r['seq']} names no provider")
        return providers.setdefault(key, f"p{len(providers) + 1}")

    def dom(r):
        d = r.get("domain")
        if d is None:
            return "default"
        return domains.setdefault(d, f"d{len(domains) + 1}")

    for r in records:
        if r["point"] in ("UserBind", "BuildBind", "SwapStart", "FailedRegistration", "FailDecided", "BuildRefused",
                          "SwapRefused"):
            prov(r)
        if r["point"] in ("UserBind", "BuildBind", "RegistryInsert", "BuildRefused", "SwapRefused", "Evicted", "Lookup"):
            dom(r)

    out = []

    def emit(action, **fields):
        out.append(dict(action=action, **fields))

    class Inst:
        def __init__(self, name, tag, registry):
            self.name, self.tag, self.registry = name, tag, registry
            self.domain = None
            self.owns = self.async_ = False
            self.phase = "absent"  # absent, building, open, closed, failed (a registry build), evicted
            self.failing = False  # a failure marked and not yet decided
            self.failure_closed = False  # its build was closed by a failure's decision
            self.swap = None
            self.provider = None  # the provider its slot holds

    inst = {}  # model instance name -> Inst: one per build attempt
    cur = {}  # tag -> the name of its current model instance (a registry's retry is another)
    evicted = {}  # tag -> the names of its evicted model instances
    releasing = {}  # tag -> the evicted instance whose release of its provider is marked and not yet decided
    registry_tags = set()  # the tags a registry inserted a promise for
    user_slots = {}  # provider -> the slots the user bound it to
    built_on = set()  # the domains an instance was built on
    owner = None
    retiring = False
    pending = set()  # the providers whose initialize() a timed-out swap left running
    waits_on = {}  # each of those: the provider its swap replaced, which waits on that initialize()
    # The checked part ends at an API shutdown the model has no action for; after the owner's (OwnerClose) or the
    # registry's (RegistryClose), only the shutdowns it runs are counted.
    stopped = owner_closed = registry_closed = False
    opened, torn_down = set(), set()  # instances that opened; tags whose teardown ran (a ShutdownDone)
    shut_count, late = {}, {}
    retired = set()  # the instances retired by the owner's RetireSiblings
    library = set()  # the providers the library has bound
    # Round 1
    slot = {}  # domain -> the provider its slot holds, as far as the run shows
    deferred = set()  # providers whose shutDownOld a swap that returned left queued (SwapDone's `defer`)
    stale = set()  # the owners whose scope close will tear the API down again
    stale_closing = None  # the stale owner whose scope close is retiring the instances on the API
    watchdog = set()  # the tags whose instance's init watchdog fired
    init_seen = set()  # the providers whose initialize() returned since their last binding
    reg_tag = {}  # domain -> the registry tag that inserted a promise for it
    explicit_close = False  # the API was torn down by an owner's explicit shutdown, and may be reused
    evicting = {}  # domain -> the refused registry build whose eviction the test records next (an Evicted record)

    def held(p):
        return p in slot.values()

    def complete(s):
        if s.phase == "building" and not s.failing:
            emit("Complete", instance=s.name)
            s.phase = "open"
            opened.add(s.name)

    def fail(s):
        """A registry build that failed: its failed wait for readiness released what it had to, then closed its scope."""
        emit("BuildFail", instance=s.name)
        s.phase = "failed"

    def after_close(r):
        """A step of the model after its instance, or the API, has closed: a label no behaviour takes."""
        emit("AfterClose", point=r["point"], seq=r["seq"])

    def released(r, n):
        """The domain's previous failed instance whose provider a failure point under tag `n` names, or None."""
        p = prov(r)
        if n in cur and inst[cur[n]].provider == p:
            return None
        return next((e for e in reversed(evicted.get(n, [])) if inst[e].provider == p), None)

    for r in records:
        point, n = r["point"], r.get("instance")
        if point == "ProviderShutDown":
            p = prov(r)
            counts = late if stopped else shut_count
            counts[p] = counts.get(p, 0) + 1
            # Round 1: a swap in flight off p sees its old provider shut down before its success: nothing to defer.
            for t in inst.values():
                w = t.swap
                if w is not None and w.get("bound") and not w["done"] and w.get("was") == p:
                    w["old_shut"] = True
            # Round 1: the SDK's task ran the shutDownOld a swap that returned left queued.
            if not stopped and not owner_closed and not registry_closed and p in deferred:
                emit("SdkShutOld", provider=p)
                deferred.discard(p)
                continue
            # The SDK shut a swap's old provider down before the swap's outcome: a sibling's binding of the swap's
            # provider shares its registration and started its initialize() first (the model's SwapOldShut).
            # One shutdown is one SwapOldShut, however many swaps in flight moved off p: two instances swapping off a
            # provider they share both see it shut down, and the model's SwapDone of the other then finds it no longer
            # registered.
            if not stopped and not owner_closed and not registry_closed:
                swaps_off = [(m, t.swap) for m, t in inst.items()
                             if t.swap is not None and t.swap["bound"] and not t.swap["done"]
                             and t.swap.get("prior") == p
                             and any(o is not t and o.provider == t.swap["provider"] for o in inst.values())]
                if swaps_off:
                    emit("SwapOldShut", instance=swaps_off[0][0])
                    for _, w in swaps_off:
                        w["prior"] = None
            continue
        if point == "ShutdownDone" and n is not None:
            torn_down.add(n)
        # Round 1: the scope close of a stale owner (one shut down explicitly, or retired as an owner by such a close).
        sm = cur.get(n) if n is not None else None
        if sm is not None and sm in stale and not stopped:
            api_open = not (owner_closed or registry_closed)
            if point == "RetireSiblings":
                if api_open:
                    stale_closing = sm
            elif point == "ScopeClose":
                if api_open:
                    if any(o != sm and inst[o].phase in ("building", "open") and o not in retired for o in inst):
                        emit("UnretiredSibling", instance=sm)
                    for o in inst.values():
                        if o.name != sm and o.phase == "building" and not o.async_:
                            complete(o)
                emit("StaleClose", instance=sm)
                stale.discard(sm)
                if api_open:
                    for o in inst.values():
                        if o.phase in ("building", "open"):
                            o.phase = "closed"
                    if owner is not None:
                        stale.add(owner)
                    owner = None
                    owner_closed = True
                    explicit_close = False
                    slot.clear()
                    deferred.clear()
                stale_closing = None
            # Its other points (its teardown as another stale owner retires it again) take no step.
            continue
        # Round 1: the instances a stale owner's close retires: their teardowns are part of its StaleClose.
        if stale_closing is not None and sm is not None and point in ("ShutdownStart", "ShutdownDone", "ScopeClose"):
            if point == "ShutdownDone":
                retired.add(sm)
            continue
        if stopped or owner_closed or registry_closed:
            if (owner_closed and explicit_close and stale and not stopped
                    and ((point == "BuildBind" and n is not None and n not in cur)
                         or (point == "UserBind" and n is None))):
                # Round 1: a layer is built on the API an owner's explicit shutdown tore down, or the user binds a
                # provider on it: the SDK reset it for reuse. The instances of the earlier API hold no domain any more.
                emit("ApiReuse")
                owner_closed = explicit_close = retiring = False
                retired = set()
                built_on = set()
                for o in inst.values():
                    if o.phase != "absent":
                        o.phase = "gone"
            else:
                if point in STEPS or (point == "ApplySignal" and r.get("arg", "").startswith("SwapSucceeded")):
                    after_close(r)
                continue
        if point == "Watchdog" and n is not None:
            watchdog.add(n)
        if point == "InitOutcome":
            p = providers.get(r.get("providerInstance"))
            init_seen.add(p)
            if p in pending:
                # A timed-out swap's provider settled: the SDK's shutDownOld, or the orphan list's shutdown, follows.
                emit("InitSettle", provider=p, ok=r.get("arg") == "true")
                pending.discard(p)
                continue
            # The outcome of a swap's provider that the swap's timeout has not yet seen: settled once it does.
            for t in inst.values():
                w = t.swap
                if w is not None and w["bound"] and not w["done"] and w["provider"] == p:
                    w["outcome"] = r.get("arg") == "true"
        if point == "UserRetryInit":
            return "a retry of a failed registration"
        if point == "UserApiShutdown":
            stopped = True
            continue
        if point == "ApiShutdown":
            if any(m.failing for m in inst.values()) or releasing:
                return "a failure's decision interrupted by the registry's close"
            registry_closed = True
            slot.clear()
            deferred.clear()
            continue
        if point == "UserBind":
            p, d = prov(r), dom(r)
            if p in library:
                return "the user bound a provider the library had bound as its wrapper"
            user_slots.setdefault(p, set()).add(d)
            slot[d] = p
            emit("UserBind", domain=d, provider=p)
            continue
        if point == "BuildRefused" and n is None:
            # Round 1: the test saw a build refused before it bound anything (ShutdownQueued, StillInitializing).
            d, p = dom(r), prov(r)
            tag = reg_tag.get(d)
            name = f"i{len(inst) + 1}"
            t = Inst(name, tag if tag is not None else f"refused:{r['seq']}", tag is not None)
            inst[name] = t
            t.domain, t.phase = d, "failed"
            emit("Check", instance=name, domain=d)
            emit("CreateRefused", instance=name, provider=p)
            if tag is not None:
                # The registry removed the failed promise before it failed the caller (runBuild). The test may have
                # read that from the registry's map (an Evicted record, before the domain's next promise).
                later = next((x for x in records if x["seq"] > r["seq"] and x.get("domain") == r.get("domain")
                              and x["point"] in ("Evicted", "RegistryInsert", "BuildRefused")), None)
                if later is not None and later["point"] == "Evicted" and later.get("instance") is None:
                    evicting[d] = name
                else:
                    emit("Evict", instance=name, inferred=True)
                    t.phase = "evicted"
                    evicted.setdefault(tag, []).append(name)
                    if cur.get(tag) == name:
                        del cur[tag]
            continue
        if point == "Evicted" and n is None:
            # Round 1: the test read the registry's map after a refused build: its promise is gone.
            d = dom(r)
            name = evicting.pop(d, None)
            if name is None:
                raise ValueError(f"Evicted at {r['seq']}: no refused registry build on {d}")
            t = inst[name]
            emit("Evict", instance=name)
            t.phase = "evicted"
            evicted.setdefault(t.tag, []).append(name)
            if cur.get(t.tag) == name:
                del cur[t.tag]
            continue
        if point == "Lookup" and n is None:
            # Round 1: the test's getClient returned the client the registry had memoized for the domain: a lookup,
            # by a caller that builds nothing (an instance of its own, absent throughout).
            d = dom(r)
            if not any(o.domain == d and o.phase in ("building", "open") for o in inst.values()):
                raise ValueError(f"Lookup at {r['seq']}: no instance holds {d}")
            name = f"i{len(inst) + 1}"
            inst[name] = Inst(name, f"lookup:{r['seq']}", True)
            emit("Lookup", instance=name, domain=d)
            continue
        if point == "SwapRefused" and n is None:
            # Round 1: the test saw a swap refused before it bound anything (ShutdownQueued).
            d, p = dom(r), prov(r)
            m = next((o.name for o in inst.values() if o.domain == d and o.phase == "open"), None)
            if m is None:
                raise ValueError(f"SwapRefused at {r['seq']}: no open instance on {d}")
            emit("SwapRefused", instance=m, provider=p)
            continue
        if point == "RegistryInsert":
            d = dom(r)
            registry_tags.add(n)
            reg_tag[d] = n
            m = cur.get(n)
            if m is None:
                # The first promise for the domain, or a retry after an attempt that never bound its slot (its
                # registration threw before it took a step of the model) or whose promise was evicted.
                continue
            s = inst[m]
            if s.phase in ("open", "closed"):
                if s.failure_closed:
                    return "a registry retry after a failure under its build"
                # A second promise while the domain's client is still in the map.
                emit("SecondInsert", domain=d)
                continue
            # A retry: the previous build failed, and its promise was evicted.
            if s.phase == "building":
                fail(s)
            emit("Evict", instance=m, inferred=True)
            s.phase = "evicted"
            evicted.setdefault(n, []).append(m)
            del cur[n]
            continue
        if point in ("FailedRegistration", "FailDecided") and n is not None:
            # A retry with another provider failed too: the previous failed client releases the provider it replaced.
            e = released(r, n)
            if e is not None:
                if point == "FailedRegistration":
                    releasing[n] = e
                else:
                    if releasing.pop(n, None) != e:
                        raise ValueError(f"FailDecided at {r['seq']} follows no FailedRegistration of its instance")
                    emit("ReleaseReplaced", instance=e, shut=1 if r.get("arg") == "true" else 0)
                continue
        if point == "BuildBind" and n is not None and n not in cur:
            name = f"i{len(inst) + 1}"
            inst[name] = Inst(name, n, n in registry_tags)
            cur[n] = name
        if n not in cur:
            # An instance that never bound its slot: its registration threw, so it took no step of the model.
            continue
        s = inst[cur[n]]
        m = s.name
        if point == "BuildBind":
            d, p = dom(r), prov(r)
            if d in built_on and not s.registry:
                return "two shared-API layers on one domain"
            slots = user_slots.get(p, set())
            if slots and d not in slots and "default" not in slots and not (slots & built_on):
                return "a provider the user bound under a domain no instance is on"
            built_on.add(d)
            if p not in user_slots:
                library.add(p)
            s.domain, s.owns, s.async_ = d, r.get("owns") == "true", r.get("async") == "true"
            s.provider = p
            s.phase = "building"
            slot[d] = p
            init_seen.discard(p)
            watchdog.discard(n)
            if s.owns:
                owner = m
            emit("Check", instance=m, domain=d)
            emit("Create", instance=m, provider=p, own=s.owns)
            if s.async_ and not s.registry:
                complete(s)
        elif s.phase == "absent":
            continue
        elif s.phase in ("closed", "failed", "gone"):
            if point in STEPS:
                after_close(r)
        elif point == "RegistryComplete":
            complete(s)
        elif point == "SwapStart":
            s.swap = {"provider": prov(r), "bound": False, "marked": False, "rolled": False, "deciding": False,
                      "shut": -1, "done": False}
        elif s.swap is not None and point == "SdkBind":
            p = s.swap["provider"]
            slots = user_slots.get(p, set())
            if slots and s.domain not in slots and "default" not in slots and not (slots & built_on):
                return "a provider the user bound under a domain no instance is on"
            complete(s)
            if p not in user_slots:
                library.add(p)
            emit("SwapStart", instance=m, provider=p)
            s.swap["bound"] = True
            s.swap["prior"] = s.swap["was"] = s.provider
            s.swap["old_shut"] = False
            s.provider = p
            slot[s.domain] = p
            init_seen.discard(p)
        elif s.swap is not None and point == "SwapTimeout" and s.swap["bound"] and not s.swap["done"]:
            p = s.swap["provider"]
            if p in user_slots:
                return "a timed-out swap to a provider the user registered"
            if any(q in pending and w == s.swap["was"] for q, w in waits_on.items()):
                return "a timed-out swap off a provider another timed-out swap left waiting"
            emit("SwapTimeout", instance=m, recorded=0)
            s.swap["timeout"] = out[-1]
            s.swap["done"] = True
            if "outcome" in s.swap:
                emit("InitSettle", provider=p, ok=s.swap["outcome"])
            else:
                pending.add(p)
                waits_on[p] = s.swap["was"]
        elif s.swap is not None and point == "OrphanRecorded" and "timeout" in s.swap:
            s.swap["timeout"]["recorded"] = 1
        elif s.swap is not None and point == "ApplySignal" and r.get("arg", "").startswith("SwapSucceeded"):
            old = s.swap.get("was")
            if (old is not None and old != s.swap["provider"] and not held(old) and old not in user_slots
                    and not s.swap.get("old_shut")):
                # Round 1: the swap returns before the SDK's task has shut its old provider down (shutDownOld).
                emit("SwapDone", instance=m, defer=True)
                deferred.add(old)
            else:
                emit("SwapDone", instance=m)
            s.swap["done"] = True
        elif s.swap is not None and point == "SwapRollback":
            s.swap["rolled"] = True
        elif s.swap is not None and point == "FailedRegistration":
            if not s.swap["marked"] and not s.swap["rolled"]:
                emit("SwapFailMark", instance=m)
                s.swap["marked"] = True
            else:
                s.swap["deciding"] = True
        elif s.swap is not None and point == "FailDecided" and s.swap["deciding"]:
            s.swap["shut"] = 1 if r.get("arg") == "true" else 0
            s.swap["deciding"] = False
        elif s.swap is not None and point == "SwapDone":
            if s.swap["bound"] and not s.swap["done"]:
                if not s.swap["marked"]:
                    return "a swap whose registration was superseded"
                emit("SwapFail", instance=m, shut=s.swap["shut"])
                s.provider = s.swap["was"]
                slot[s.domain] = s.provider
            s.swap = None
        elif point == "FailedRegistration":
            if s.phase == "building" and s.owns:
                return "an owner's failed build"
            if (s.registry and s.phase == "building" and n in watchdog and prov(r) == s.provider
                    and s.provider not in init_seen):
                # Round 1: the async build's init deadline, with its provider's initialize() still running.
                s.timing_out = True
                continue
            emit("FailMark", instance=m)
            s.failing = True
        elif point == "FailDecided" and getattr(s, "timing_out", False):
            decided = 1 if r.get("arg") == "true" else 0
            shut = 0
            if decided:
                down = next((x for x in records if x["seq"] > r["seq"] and x["point"] == "ProviderShutDown"
                             and x.get("providerInstance") == r.get("providerInstance")), None)
                shut = int(down is not None and not str(down.get("caller", "")).startswith("openfeature-provider-thread"))
            emit("BuildTimeout", instance=m, shut=shut, decided=decided)
            s.timing_out = False
            s.phase = "failed"
            pending.add(s.provider)
        elif point == "FailDecided":
            if not s.failing:
                raise ValueError(f"FailDecided at {r['seq']} follows no FailedRegistration of its instance")
            emit("FailDecide", instance=m, shut=1 if r.get("arg") == "true" else 0)
            s.failing = False
            if s.phase == "building":
                s.phase = "closed"
                s.failure_closed = True
        elif point == "RetireSiblings":
            retiring = True
        elif point == "ScopeClose" and s.registry and s.phase == "building" and not s.failing:
            # A registry build whose wait for readiness failed closes its client's own scope: the build failed.
            fail(s)
        elif point in ("ShutdownStart", "ShutdownDone", "ScopeClose"):
            if m == owner:
                if point == "ShutdownDone":
                    continue
                # The owner retired every other instance still on the API first, each a whole teardown.
                if any(o != m and inst[o].phase in ("building", "open") and o not in retired for o in inst):
                    emit("UnretiredSibling", instance=m)
                for o in inst.values():
                    if o.name != m and o.phase == "building" and not o.async_:
                        complete(o)
                complete(s)
                if point == "ShutdownStart":
                    # Round 1: the owner's own shutdown(); its scope close is still to come (a stale owner).
                    emit("OwnerClose", instance=m, explicit=True)
                    stale.add(m)
                    explicit_close = True
                else:
                    emit("OwnerClose", instance=m)
                for o in inst.values():
                    if o.phase == "open":
                        o.phase = "closed"
                owner = None
                owner_closed = True
                slot.clear()
                deferred.clear()
            elif retiring:
                if point == "ShutdownDone":
                    retired.add(m)
            elif point != "ShutdownStart":
                complete(s)
                emit("CloseInstance", instance=m)
                s.phase = "closed"
    if registry_closed:
        # The registry retired every instance on its API (ApiInstances.retireAll) before shutting it down. One whose
        # build failed or was interrupted may have been collected already, and is not required.
        for m in sorted(opened, key=lambda m: int(m[1:])):
            if inst[m].tag not in torn_down:
                emit("UnretiredSibling", instance=m)
        emit("RegistryClose")
    user = set(user_slots)
    names = sorted(set(providers.values()), key=lambda p: int(p[1:]))
    emit("End", shuts={p: (-1 if p in user else shut_count.get(p, 0)) for p in names},
         late={p: late.get(p, 0) for p in names})
    instances = sorted(inst, key=lambda t: int(t[1:]))
    constants = {"instances": instances, "providers": names,
                 "domains": ["default"] + sorted(set(domains.values()), key=lambda d: int(d[1:])),
                 "swaps": sum(1 for a in out if a["action"] in ("SwapStart", "SwapRefused"))}
    if not instances:
        return "no instance bound a slot"
    for a in out:
        a["constants"] = constants
    return out


if __name__ == "__main__":
    for a in labels(read(sys.argv[1])):
        print({k: v for k, v in a.items() if k != "constants"} if isinstance(a, dict) else a)
