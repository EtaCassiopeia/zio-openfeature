-------------------------------- MODULE base --------------------------------
(***************************************************************************)
(* CachingProvider with what formal/caching/Caching.tla leaves out: TTL    *)
(* expiry, capacity eviction, an interrupted joiner, direct invalidateAll  *)
(* calls, shutdown(), initialize() and the delegate's events with their    *)
(* re-emission.  One flag key and one context, as there.                   *)
(*                                                                         *)
(* Caching.tla is kept unchanged beside this module.  The caller's steps   *)
(* and the invalidation's two steps are its own, one for one;              *)
(* RefinesCaching.tla checks that, without the additions, every behaviour  *)
(* of this module is one of Caching's.                                     *)
(*                                                                         *)
(* Line references:                                                        *)
(*   CP  extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala*)
(*   DC  .../extras/DelegateEventChannel.scala                             *)
(*   BR  extras/src/main/scala/dev/openfeature/sdk/EventProviderBridge.scala*)
(*   OE  core/src/main/scala/zio/openfeature/internal/OrderedEmitter.scala *)
(*   ZC  zio-cache 0.2.8, zio/cache/Cache.scala                            *)
(*   RT  ZIO 2.1.27, zio/Runtime.scala                                     *)
(*   EP  OpenFeature Java SDK 1.23.0, dev/openfeature/sdk/EventProvider.java*)
(*                                                                         *)
(* Assumed, not modelled: the lane delivers what it accepted, in the order *)
(* of enqueue (formal/lane's NoDrop and SlotOrderFollowsReceipt).          *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    Callers,        \* evaluations of one flag key with one context, one per calling thread
    MaxEmits,       \* emit() calls the delegate makes
    EmitKinds,      \* the kinds it emits, out of "config", "ready", "error", "stale"
    MaxChanges,     \* configuration changes the delegate makes
    Directs,        \* the application's own invalidateAll calls
    Stoppers,       \* shutdown() calls on the wrapper
    Initers,        \* initialize() calls on the wrapper
    StartAttached,  \* TRUE: the wrapper was initialized before the behaviour starts
    NoOne           \* no caller

Emits == 1..MaxEmits
\* Every invalidation bumps the epoch once: one per config event, one per direct call, one for the shutdown that runs.
Epochs == 0..((IF "config" \in EmitKinds THEN MaxEmits ELSE 0) + Cardinality(Directs)
              + (IF Stoppers = {} THEN 0 ELSE 1))
Max(a, b) == IF a >= b THEN a ELSE b
Range(q) == {q[n] : n \in DOMAIN q}

\* A delegate result: "ok", "soft" (an error code or the DEFAULT reason, returned but not kept) or "fail" (it threw).
\* `by` is the caller whose evaluation produced it.
Results == {"ok", "soft", "fail"}
Exit(r, v, c) == [res |-> r, pv |-> v, by |-> c]
NoExit == Exit("none", 0, NoOne)

\* zio-cache's map values (ZC:204, :208).  `old`: the entry's ttl has passed.  It stays in the map until a read drops it.
Absent == [st |-> "absent"]
Pending(c) == [st |-> "pending", owner |-> c]
Complete(x) == [st |-> "complete", exit |-> x, old |-> FALSE]

VARIABLES
    \* the delegate
    pv,             \* the version its evaluations answer with
    attached,       \* its event channel is attached to the wrapper (EP:48)
    dinit,          \* its initialize(): "none", "running" or "done"
    dshut,          \* its shutdown(): "none", "running" or "done"
    \* its emissions and the wrapper's lane
    em,             \* each emission: next step, kind, version announced, version covered, callbacks ended before it began
    received,       \* ghost: emissions in the order their callbacks began
    laneOpen,       \* OrderedEmitter's state is Idle or Running, not Closed (OE:121-126)
    laneQ,          \* emissions handed to the lane and not yet delivered
    sent,           \* emissions delivered to the wrapper's own handlers, in order
    \* the cache
    epoch,          \* CachingProvider.generation (CP:173)
    map,            \* zio-cache's map for this flag and context, by epoch
    promise,        \* the outcome of the lookup each caller ran
    top,            \* ghost: the newest good version written back under each epoch
    invalidatedAt,  \* ghost: the version the newest completed invalidation covers
    dropped,        \* ghost: callers whose lookup lost its entry, while in flight, to an invalidation or an eviction
    \* the callers
    cpc, ck, ran, joined, got,
    floor,          \* ghost: the version the caller must not answer below
    newest,         \* ghost: top of the caller's key when it started
    late,           \* ghost: the caller started once shutdown() had returned
    \* direct invalidations, shutdown() calls and initialize() calls
    dpc, dcov,
    shutdownRan, spc, scov,
    ipc,
    sentLate,       \* ghost: an event was delivered after a shutdown() call had returned
    initLate        \* ghost: the delegate's initialize() was called after its shutdown() had returned

delegateVars == <<pv, attached, dinit, dshut>>
eventVars    == <<em, received, laneOpen, laneQ, sent, sentLate>>
cacheVars    == <<epoch, map, promise, top, invalidatedAt, dropped>>
callerVars   == <<cpc, ck, ran, joined, got, floor, newest, late>>
directVars   == <<dpc, dcov>>
stopVars     == <<shutdownRan, spc, scov>>
initVars     == <<ipc, initLate>>
vars == <<delegateVars, eventVars, cacheVars, callerVars, directVars, stopVars, initVars>>

NoEmit == [st |-> "none", kind |-> "none", says |-> 0, covers |-> 0, after |-> {}]

Init ==
    /\ pv = 0
    /\ attached = StartAttached
    /\ dinit = IF StartAttached THEN "done" ELSE "none"
    /\ dshut = "none"
    /\ em = [e \in Emits |-> NoEmit]
    /\ received = << >> /\ laneOpen = TRUE /\ laneQ = << >> /\ sent = << >> /\ sentLate = FALSE
    /\ epoch = 0
    /\ map = [k \in Epochs |-> Absent]
    /\ promise = [c \in Callers |-> NoExit]
    /\ top = [k \in Epochs |-> 0]
    /\ invalidatedAt = 0
    /\ dropped = {}
    /\ cpc = [c \in Callers |-> "start"]
    /\ ck = [c \in Callers |-> 0]
    /\ ran = [c \in Callers |-> FALSE]
    /\ joined = [c \in Callers |-> NoOne]
    /\ got = [c \in Callers |-> NoExit]
    /\ floor = [c \in Callers |-> 0]
    /\ newest = [c \in Callers |-> 0]
    /\ late = [c \in Callers |-> FALSE]
    /\ dpc = [d \in Directs |-> "bump"]
    /\ dcov = [d \in Directs |-> 0]
    /\ shutdownRan = FALSE
    /\ spc = [s \in Stoppers |-> "enter"]
    /\ scov = [s \in Stoppers |-> 0]
    /\ ipc = [i \in Initers |-> "attach"]
    /\ initLate = FALSE

\* A shutdown() call has returned: the one that did the work ("ret"), or a later one, which does nothing ("skipped").
StopReturned(s) == spc[s] \in {"ret", "skipped"}

\* The version announced by the config events the wrapper's handlers have been given.
Announced == LET told == {em[e].says : e \in Range(sent)}
             IN IF told = {} THEN 0 ELSE CHOOSE v \in told : \A w \in told : w <= v

\* generation.incrementAndGet() (CP:391).  Every evaluation that builds its key from here on uses the new epoch.
Bump == epoch' = epoch + 1

\* The callers whose lookup is in flight with its entry among the keys ks.
InFlight(ks) == {map[k].owner : k \in {j \in ks : map[j].st = "pending"}}

\* cache.invalidateAll (CP:391): zio-cache's map.clear() (ZC:263), pending entries included, those of the new epoch too.
Clear(covers) ==
    /\ map' = [k \in Epochs |-> Absent]
    /\ invalidatedAt' = Max(invalidatedAt, covers)
    /\ dropped' = dropped \cup InFlight(Epochs)

-----------------------------------------------------------------------------
(* The delegate and its events *)

\* The delegate's configuration changes.  Every evaluation it answers from here on has the new version.
Change ==
    /\ pv < MaxChanges
    /\ pv' = pv + 1
    /\ UNCHANGED <<attached, dinit, dshut, eventVars, cacheVars, callerVars, directVars, stopVars, initVars>>

\* emit() (EP:97-125).  The attachment is read here (EP:99); the callback is a task on the delegate's emitter pool
\* (EP:109).  While detached emit returns at once (EP:101-103), so there is no step for it.
\* A config event follows a change, at most one per change.
DelegateEmit(e, kind) ==
    /\ em[e].st = "none" /\ (e > 1 => em[e - 1].st # "none")
    /\ attached
    /\ kind = "config" => pv > Cardinality({d \in Emits : em[d].kind = "config"})
    /\ em' = [em EXCEPT ![e] = [@ EXCEPT !.st = "task", !.kind = kind, !.says = IF kind = "config" THEN pv ELSE 0]]
    /\ UNCHANGED <<received, laneOpen, laneQ, sent, sentLate>>
    /\ UNCHANGED <<delegateVars, cacheVars, callerVars, directVars, stopVars, initVars>>

\* The pool runs the callback (EP:117), onDelegateEvent (CP:185), in any order and under a read lock: callbacks may
\* overlap (BR:28-38).  It was captured at emit(), so it still runs after a detach.
EvReceive(e) ==
    /\ em[e].st = "task"
    /\ em' = [em EXCEPT ![e] = [@ EXCEPT !.st = IF em[e].kind = "config" THEN "bump" ELSE "enqueue",
                                         !.after = {d \in Emits : em[d].st = "done"}]]
    /\ received' = Append(received, e)
    /\ UNCHANGED <<laneOpen, laneQ, sent, sentLate>>
    /\ UNCHANGED <<delegateVars, cacheVars, callerVars, directVars, stopVars, initVars>>

\* CP:186, invalidateAllNow (CP:393-396): bump, then clear.  Two steps, as Caching.tla's IBump and IClear.
EvBump(e) ==
    /\ em[e].st = "bump"
    /\ Bump
    /\ em' = [em EXCEPT ![e] = [@ EXCEPT !.st = "clear", !.covers = pv]]
    /\ UNCHANGED <<map, promise, top, invalidatedAt, dropped, received, laneOpen, laneQ, sent, sentLate>>
    /\ UNCHANGED <<delegateVars, callerVars, directVars, stopVars, initVars>>

EvClear(e) ==
    /\ em[e].st = "clear"
    /\ Clear(em[e].covers)
    /\ em' = [em EXCEPT ![e].st = "enqueue"]
    /\ UNCHANGED <<epoch, promise, top, received, laneOpen, laneQ, sent, sentLate>>
    /\ UNCHANGED <<delegateVars, callerVars, directVars, stopVars, initVars>>

\* lane.enqueue (CP:187, OE:55-59), then the callback returns.  A no-op once the lane is closed (OE:100, :58).
EvEnqueue(e) ==
    /\ em[e].st = "enqueue"
    /\ laneQ' = IF laneOpen THEN Append(laneQ, e) ELSE laneQ
    /\ em' = [em EXCEPT ![e].st = "done"]
    /\ UNCHANGED <<received, laneOpen, sent, sentLate>>
    /\ UNCHANGED <<delegateVars, cacheVars, callerVars, directVars, stopVars, initVars>>

\* The lane's thread runs owner.emit(event, details).await() (OE:57, :111-113): the wrapper's handlers get the event.
\* One at a time and in order.  close() lets the queued ones finish (OE:86-88).
LaneSend ==
    /\ laneQ # << >>
    /\ sent' = Append(sent, Head(laneQ))
    /\ laneQ' = Tail(laneQ)
    /\ sentLate' = (sentLate \/ \E s \in Stoppers : StopReturned(s))
    /\ UNCHANGED <<em, received, laneOpen>>
    /\ UNCHANGED <<delegateVars, cacheVars, callerVars, directVars, stopVars, initVars>>

-----------------------------------------------------------------------------
(* An evaluation: cached (CP:289-342) over zio-cache's get (ZC:184-229) *)

\* CP:300-306: the key takes the epoch (CP:304).  The ghosts record what this evaluation may be held to.
CStart(c) ==
    /\ cpc[c] = "start"
    /\ ck' = [ck EXCEPT ![c] = epoch]
    /\ floor' = [floor EXCEPT ![c] = Max(invalidatedAt, Announced)]
    /\ newest' = [newest EXCEPT ![c] = top[epoch]]
    /\ late' = [late EXCEPT ![c] = \E s \in Stoppers : spc[s] = "ret"]
    /\ cpc' = [cpc EXCEPT ![c] = "get"]
    /\ UNCHANGED <<ran, joined, got>>
    /\ UNCHANGED <<delegateVars, eventVars, cacheVars, directVars, stopVars, initVars>>

\* cache.get(ck) (CP:309), getUnsafe (ZC:188-229).
CGet(c) ==
    /\ cpc[c] = "get"
    /\ LET entry == map[ck[c]] IN
       CASE entry.st = "absent" ->                       \* putIfAbsent(Pending), then this caller's lookup (ZC:193-203)
              /\ map' = [map EXCEPT ![ck[c]] = Pending(c)]
              /\ cpc' = [cpc EXCEPT ![c] = "eval"]
              /\ UNCHANGED <<joined, got>>
         [] entry.st = "pending" ->                      \* wait for the lookup in flight (ZC:204-207)
              /\ joined' = [joined EXCEPT ![c] = entry.owner]
              /\ cpc' = [cpc EXCEPT ![c] = "await"]
              /\ UNCHANGED <<map, got>>
         [] entry.st = "complete" /\ entry.old ->        \* expired (ZC:210)
              /\ cpc' = [cpc EXCEPT ![c] = "expired"]
              /\ UNCHANGED <<map, joined, got>>
         [] entry.st = "complete" /\ ~entry.old ->       \* a hit (ZC:213-216)
              /\ got' = [got EXCEPT ![c] = entry.exit]
              /\ cpc' = [cpc EXCEPT ![c] = "tail"]
              /\ UNCHANGED <<map, joined>>
    /\ UNCHANGED <<epoch, promise, top, invalidatedAt, dropped, ck, ran, floor, newest, late>>
    /\ UNCHANGED <<delegateVars, eventVars, directVars, stopVars, initVars>>

\* map.remove(k, value), which removes only the entry that was read, then get again (ZC:211-212).  Any expired entry
\* stands for "the entry that was read": no reader is ever answered by one.
CExpired(c) ==
    /\ cpc[c] = "expired"
    /\ map' = IF map[ck[c]].st = "complete" /\ map[ck[c]].old THEN [map EXCEPT ![ck[c]] = Absent] ELSE map
    /\ cpc' = [cpc EXCEPT ![c] = "get"]
    /\ UNCHANGED <<epoch, promise, top, invalidatedAt, dropped, ck, ran, joined, got, floor, newest, late>>
    /\ UNCHANGED <<delegateVars, eventVars, directVars, stopVars, initVars>>

\* The lookup calls the delegate on this thread (ZC:271, CP:453); the thunk flips `ran` (CP:305).  The call may take
\* any time before this step, which is when the delegate reads its version, and after it (CWrite).
CEval(c, r) ==
    /\ cpc[c] = "eval"
    /\ ran' = [ran EXCEPT ![c] = TRUE]
    /\ got' = [got EXCEPT ![c] = Exit(r, pv, c)]
    /\ cpc' = [cpc EXCEPT ![c] = "write"]
    /\ UNCHANGED <<ck, joined, floor, newest, late>>
    /\ UNCHANGED <<delegateVars, eventVars, cacheVars, directVars, stopVars, initVars>>

\* map.put, unconditional, with a new ttl, then promise.done (ZC:280-285).  One step, as in Caching.tla: a joiner's
\* wake-up is its own step (CAwait) and may come any time later, so no order is lost.
\* A lookup that had lost its entry may write over the pending entry of the one that started after it, which then has
\* lost its own for the same reason.
CWrite(c) ==
    /\ cpc[c] = "write"
    /\ map' = [map EXCEPT ![ck[c]] = Complete(got[c])]
    /\ promise' = [promise EXCEPT ![c] = got[c]]
    /\ top' = IF got[c].res = "ok" THEN [top EXCEPT ![ck[c]] = Max(@, got[c].pv)] ELSE top
    /\ dropped' = IF c \in dropped THEN dropped \cup InFlight({ck[c]}) ELSE dropped
    /\ cpc' = [cpc EXCEPT ![c] = "tail"]
    /\ UNCHANGED <<epoch, invalidatedAt, ck, ran, joined, got, floor, newest, late>>
    /\ UNCHANGED <<delegateVars, eventVars, directVars, stopVars, initVars>>

\* promise.await returns (ZC:207).
CAwait(c) ==
    /\ cpc[c] = "await"
    /\ promise[joined[c]] # NoExit
    /\ got' = [got EXCEPT ![c] = promise[joined[c]]]
    /\ cpc' = [cpc EXCEPT ![c] = "tail"]
    /\ UNCHANGED <<ck, ran, joined, floor, newest, late>>
    /\ UNCHANGED <<delegateVars, eventVars, cacheVars, directVars, stopVars, initVars>>

\* The joiner's thread is interrupted while it waits in runtime.unsafe.run (a circuit breaker's evaluation timeout, say).
\* run interrupts the fiber (RT:142-144), whose onError invalidates the key (CP:312), and rethrows (RT:145-146), without a
\* retry (CP:327-331).  The step is the fiber's: the call may return before it, if the interrupts go on, as a breaker's do.
\* For a wrapper from make or apply.  In one from scoped the fiber cannot be interrupted and the joiner stays (D-7).
CInterrupted(c) ==
    /\ cpc[c] = "await"
    /\ map' = [map EXCEPT ![ck[c]] = Absent]
    /\ got' = [got EXCEPT ![c] = Exit("interrupted", 0, NoOne)]
    /\ cpc' = [cpc EXCEPT ![c] = "ret"]
    /\ UNCHANGED <<epoch, promise, top, invalidatedAt, dropped, ck, ran, joined, floor, newest, late>>
    /\ UNCHANGED <<delegateVars, eventVars, directVars, stopVars, initVars>>

\* onError and tap (CP:312, :317): a caller that holds a failed or DEFAULT result removes the key's entry, whichever
\* entry that is by now.  Then it returns, or, for a failure it did not produce, retries (CP:327-331).
CTail(c) ==
    /\ cpc[c] = "tail"
    /\ map' = IF got[c].res # "ok" THEN [map EXCEPT ![ck[c]] = Absent] ELSE map
    /\ cpc' = [cpc EXCEPT ![c] = IF got[c].res = "fail" /\ ~ran[c] THEN "retry" ELSE "ret"]
    /\ UNCHANGED <<epoch, promise, top, invalidatedAt, dropped, ck, ran, joined, got, floor, newest, late>>
    /\ UNCHANGED <<delegateVars, eventVars, directVars, stopVars, initVars>>

\* cache.invalidate(ck) before the retry (CP:329).
CRetry(c) ==
    /\ cpc[c] = "retry"
    /\ map' = [map EXCEPT ![ck[c]] = Absent]
    /\ cpc' = [cpc EXCEPT ![c] = "reval"]
    /\ UNCHANGED <<epoch, promise, top, invalidatedAt, dropped, ck, ran, joined, got, floor, newest, late>>
    /\ UNCHANGED <<delegateVars, eventVars, directVars, stopVars, initVars>>

\* Exit.attempt(ck.evaluate()) (CP:330): the delegate called directly, past the cache.
CRetryEval(c, r) ==
    /\ cpc[c] = "reval"
    /\ ran' = [ran EXCEPT ![c] = TRUE]
    /\ got' = [got EXCEPT ![c] = Exit(r, pv, c)]
    /\ cpc' = [cpc EXCEPT ![c] = "ret"]
    /\ UNCHANGED <<ck, joined, floor, newest, late>>
    /\ UNCHANGED <<delegateVars, eventVars, cacheVars, directVars, stopVars, initVars>>

-----------------------------------------------------------------------------
(* zio-cache's own removals *)

\* An entry's ttl passes (ZC:291-292).  Only a complete entry has one: it is set at the write-back (ZC:283).
Expire(k) ==
    /\ map[k].st = "complete" /\ ~map[k].old
    /\ map' = [map EXCEPT ![k].old = TRUE]
    /\ UNCHANGED <<epoch, promise, top, invalidatedAt, dropped>>
    /\ UNCHANGED <<delegateVars, eventVars, callerVars, directVars, stopVars, initVars>>

\* An access of any key while the map is over capacity removes the oldest tracked keys (ZC:294-328), by key, so a
\* pending entry goes like a complete one.
Evict(k) ==
    /\ map[k].st # "absent"
    /\ map' = [map EXCEPT ![k] = Absent]
    /\ dropped' = dropped \cup InFlight({k})
    /\ UNCHANGED <<epoch, promise, top, invalidatedAt>>
    /\ UNCHANGED <<delegateVars, eventVars, callerVars, directVars, stopVars, initVars>>

-----------------------------------------------------------------------------
(* The application's own invalidateAll (CP:389-391) *)

DirectBump(d) ==
    /\ dpc[d] = "bump"
    /\ Bump
    /\ dcov' = [dcov EXCEPT ![d] = pv]
    /\ dpc' = [dpc EXCEPT ![d] = "clear"]
    /\ UNCHANGED <<map, promise, top, invalidatedAt, dropped>>
    /\ UNCHANGED <<delegateVars, eventVars, callerVars, stopVars, initVars>>

DirectClear(d) ==
    /\ dpc[d] = "clear"
    /\ Clear(dcov[d])
    /\ dpc' = [dpc EXCEPT ![d] = "ret"]
    /\ UNCHANGED <<epoch, promise, top, dcov>>
    /\ UNCHANGED <<delegateVars, eventVars, callerVars, stopVars, initVars>>

-----------------------------------------------------------------------------
(* shutdown() (CP:216-222) *)

\* CP:217, under lifecycleLock: the first call sets shutdownRan and detaches the delegate's channel (DC:36-42, EP:69-71).
\* Any later call returns at once, whatever the first one is still doing.
StopEnter(s) ==
    /\ spc[s] = "enter"
    /\ IF shutdownRan
       THEN /\ spc' = [spc EXCEPT ![s] = "skipped"]
            /\ UNCHANGED <<shutdownRan, attached>>
       ELSE /\ spc' = [spc EXCEPT ![s] = "close"]
            /\ shutdownRan' = TRUE
            /\ attached' = FALSE
    /\ UNCHANGED <<pv, dinit, dshut, scov>>
    /\ UNCHANGED <<eventVars, cacheVars, callerVars, directVars, initVars>>

\* lane.close() (CP:218): the lane takes nothing more (OE:78-84) ...
StopLaneClose(s) ==
    /\ spc[s] = "close"
    /\ laneOpen' = FALSE
    /\ spc' = [spc EXCEPT ![s] = "drain"]
    /\ UNCHANGED <<em, received, laneQ, sent, sentLate, shutdownRan, scov>>
    /\ UNCHANGED <<delegateVars, cacheVars, callerVars, directVars, initVars>>

\* ... and close() waits until it has delivered what it had (OE:85-94, bounded there; formal/lane's NoDrop).
StopDrain(s) ==
    /\ spc[s] = "drain"
    /\ laneQ = << >>
    /\ spc' = [spc EXCEPT ![s] = "bump"]
    /\ UNCHANGED <<shutdownRan, scov>>
    /\ UNCHANGED <<delegateVars, eventVars, cacheVars, callerVars, directVars, initVars>>

\* invalidateAllNow() (CP:219), in its two steps.
StopBump(s) ==
    /\ spc[s] = "bump"
    /\ Bump
    /\ scov' = [scov EXCEPT ![s] = pv]
    /\ spc' = [spc EXCEPT ![s] = "clear"]
    /\ UNCHANGED <<map, promise, top, invalidatedAt, dropped, shutdownRan>>
    /\ UNCHANGED <<delegateVars, eventVars, callerVars, directVars, initVars>>

StopClear(s) ==
    /\ spc[s] = "clear"
    /\ Clear(scov[s])
    /\ spc' = [spc EXCEPT ![s] = "delegate"]
    /\ UNCHANGED <<epoch, promise, top, shutdownRan, scov>>
    /\ UNCHANGED <<delegateVars, eventVars, callerVars, directVars, initVars>>

\* underlying.shutdown() is called (CP:220) ...
StopDelegateEnter(s) ==
    /\ spc[s] = "delegate"
    /\ dshut' = "running"
    /\ spc' = [spc EXCEPT ![s] = "stopping"]
    /\ UNCHANGED <<pv, attached, dinit, shutdownRan, scov>>
    /\ UNCHANGED <<eventVars, cacheVars, callerVars, directVars, initVars>>

\* ... and returns or throws, after any time.
StopDelegateReturn(s) ==
    /\ spc[s] = "stopping"
    /\ dshut' = "done"
    /\ spc' = [spc EXCEPT ![s] = "super"]
    /\ UNCHANGED <<pv, attached, dinit, shutdownRan, scov>>
    /\ UNCHANGED <<eventVars, cacheVars, callerVars, directVars, initVars>>

\* super.shutdown() (CP:221, EP:78-89) stops the wrapper's emitter, which has nothing left to do; the call returns.
StopSuper(s) ==
    /\ spc[s] = "super"
    /\ spc' = [spc EXCEPT ![s] = "ret"]
    /\ UNCHANGED <<shutdownRan, scov>>
    /\ UNCHANGED <<delegateVars, eventVars, cacheVars, callerVars, directVars, initVars>>

-----------------------------------------------------------------------------
(* initialize() (CP:198-206) *)

\* attachDelegate() (CP:193-196) under lifecycleLock: refused once shutdown() has run, else the channel is taken (DC:25-33).
InitAttach(i) ==
    /\ ipc[i] = "attach"
    /\ IF shutdownRan
       THEN ipc' = [ipc EXCEPT ![i] = "refused"] /\ UNCHANGED attached
       ELSE ipc' = [ipc EXCEPT ![i] = "call"] /\ attached' = TRUE
    /\ UNCHANGED <<pv, dinit, dshut, initLate>>
    /\ UNCHANGED <<eventVars, cacheVars, callerVars, directVars, stopVars>>

\* underlying.initialize(...) is called (CP:200, :205), outside the lock.
InitDelegateEnter(i) ==
    /\ ipc[i] = "call"
    /\ dinit' = "running"
    /\ initLate' = (initLate \/ dshut = "done")
    /\ ipc' = [ipc EXCEPT ![i] = "running"]
    /\ UNCHANGED <<pv, attached, dshut>>
    /\ UNCHANGED <<eventVars, cacheVars, callerVars, directVars, stopVars>>

InitDelegateReturn(i) ==
    /\ ipc[i] = "running"
    /\ dinit' = "done"
    /\ ipc' = [ipc EXCEPT ![i] = "ret"]
    /\ UNCHANGED <<pv, attached, dshut, initLate>>
    /\ UNCHANGED <<eventVars, cacheVars, callerVars, directVars, stopVars>>

-----------------------------------------------------------------------------
Returned(c) == cpc[c] = "ret"

\* What each thread does on its own.  The delegate's outcomes are its choice.
CallerStep(c) ==
    \/ CStart(c) \/ CGet(c) \/ CExpired(c) \/ CWrite(c) \/ CAwait(c) \/ CTail(c) \/ CRetry(c)
    \/ \E r \in Results : CEval(c, r) \/ CRetryEval(c, r)
CallbackStep(e) == EvReceive(e) \/ EvBump(e) \/ EvClear(e) \/ EvEnqueue(e)
DirectStep(d) == DirectBump(d) \/ DirectClear(d)
StopStep(s) ==
    \/ StopEnter(s) \/ StopLaneClose(s) \/ StopDrain(s) \/ StopBump(s) \/ StopClear(s)
    \/ StopDelegateEnter(s) \/ StopDelegateReturn(s) \/ StopSuper(s)
InitStep(i) == InitAttach(i) \/ InitDelegateEnter(i) \/ InitDelegateReturn(i)

\* Everything has ended.  TLC's deadlock check stays on: any other state without a step is one where a thread waits forever.
Finished ==
    /\ \A c \in Callers : Returned(c)
    /\ \A e \in Emits : em[e].st \in {"none", "done"}
    /\ laneQ = << >>
    /\ \A d \in Directs : dpc[d] = "ret"
    /\ \A s \in Stoppers : StopReturned(s)
    /\ \A i \in Initers : ipc[i] \in {"ret", "refused"}
Done == Finished /\ UNCHANGED vars

Next ==
    \/ Change
    \/ \E e \in Emits : (\E kind \in EmitKinds : DelegateEmit(e, kind)) \/ CallbackStep(e)
    \/ LaneSend
    \/ \E c \in Callers : CallerStep(c) \/ CInterrupted(c)
    \/ \E k \in Epochs : Expire(k) \/ Evict(k)
    \/ \E d \in Directs : DirectStep(d)
    \/ \E s \in Stoppers : StopStep(s)
    \/ \E i \in Initers : InitStep(i)
    \/ Done

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Structural *)

CallerPcs == {"start", "get", "expired", "eval", "write", "await", "tail", "retry", "reval", "ret"}
TypeOK ==
    /\ pv \in 0..MaxChanges /\ epoch \in Epochs /\ invalidatedAt \in 0..MaxChanges
    /\ attached \in BOOLEAN /\ laneOpen \in BOOLEAN /\ shutdownRan \in BOOLEAN
    /\ dinit \in {"none", "running", "done"} /\ dshut \in {"none", "running", "done"}
    /\ \A k \in Epochs : /\ map[k].st \in {"absent", "pending", "complete"}
                         /\ map[k].st = "pending" => cpc[map[k].owner] \in {"eval", "write"}
                         /\ map[k].st = "complete" => map[k].exit.res \in Results
    /\ \A e \in Emits : /\ em[e].st \in {"none", "task", "bump", "clear", "enqueue", "done"}
                        /\ em[e].kind \in EmitKinds \cup {"none"}
    /\ \A c \in Callers : /\ cpc[c] \in CallerPcs /\ ck[c] \in Epochs
                          /\ cpc[c] = "await" => joined[c] \in Callers \ {c}
                          /\ Returned(c) => got[c].res \in Results \cup {"interrupted"}
    /\ \A s \in Stoppers : spc[s] \in {"enter", "close", "drain", "bump", "clear", "delegate", "stopping", "super",
                                       "ret", "skipped"}
    /\ \A i \in Initers : ipc[i] \in {"attach", "call", "running", "ret", "refused"}

\* One shutdown() call does the work, and the wrapper holds the delegate's channel only before it.
OneShutdownRuns ==
    /\ \A s, t \in Stoppers : spc[s] \notin {"enter", "skipped"} /\ spc[t] \notin {"enter", "skipped"} => s = t
    /\ shutdownRan => ~attached

-----------------------------------------------------------------------------
(* The three invariants of formal/caching, over the wider set of steps *)

\* An evaluation that started once an invalidation had completed, or once a config event had reached the wrapper's
\* handlers, never answers with a version older than the one it covers or announced.
NoStaleAfterInvalidate ==
    \A c \in Callers : Returned(c) /\ got[c].res \in {"ok", "soft"} => got[c].pv >= floor[c]

\* A failed or DEFAULT result is in the map only between its lookup's write-back and that caller's next step.
NoCachedFailure ==
    \A k \in Epochs : map[k].st = "complete" /\ map[k].exit.res # "ok" => cpc[map[k].exit.by] = "tail"

\* A caller that returns a failure ran the delegate itself.
JoinersGetARun ==
    \A c \in Callers : Returned(c) /\ got[c].res = "fail" => ran[c]

(* The event path *)

\* A config event reaches the wrapper's handlers only once an invalidation that covers its version has completed.
InvalidateBeforeReemit ==
    \A n \in DOMAIN sent : em[sent[n]].kind = "config" => invalidatedAt >= em[sent[n]].says

\* An event whose callback had returned before another's began is delivered before it.
ReemitInReceivedOrder ==
    \A m, n \in DOMAIN sent : m < n => sent[n] \notin em[sent[m]].after

\* Nothing is delivered once a shutdown() call has returned.
NothingReemittedAfterShutdown == ~sentLate

(* Scenario invariants *)

\* S2.  "The underlying provider is called exactly once" for simultaneous evaluations of one key (CP:109-110): no two
\* lookups of one key run at once.  A joiner's documented second evaluation (CP:138-141) is not a lookup.  A lookup
\* whose entry an invalidation or an eviction removed is excused: that removal is the point of the first, and
\* zio-cache's own doing in the second.  What is left is a removal by another evaluation.
Overlapping(c, d) == c # d /\ cpc[c] \in {"eval", "write"} /\ cpc[d] \in {"eval", "write"} /\ ck[c] = ck[d]
SingleFlight == \A c, d \in Callers : Overlapping(c, d) => c \in dropped \/ d \in dropped

\* S2.  Once a good result has been written back for a key, a later evaluation the cache answers never gets an older
\* one, with the same excuse for the lookup that produced it.
CachedReadsNeverGoBack ==
    \A c \in Callers : Returned(c) /\ ~ran[c] /\ got[c].res = "ok" /\ got[c].by \notin dropped => got[c].pv >= newest[c]

\* S4.  Shutdown drops every entry (CP:130): an evaluation that starts once shutdown() has returned is not answered by
\* a lookup that started before it returned.
NoCacheAcrossShutdown ==
    \A c \in Callers : Returned(c) /\ late[c] /\ got[c].res \in {"ok", "soft"} => late[got[c].by]

\* S5.  A returned shutdown() means the delegate's own shutdown has ended, whoever ran it.
ShutdownWaits ==
    \A s \in Stoppers : StopReturned(s) => dshut = "done"

\* S6.  The delegate is never initialized after its shutdown.
NoInitAfterShutdown == ~initLate

-----------------------------------------------------------------------------
(* Liveness, under fairness per thread *)

Fairness ==
    /\ \A c \in Callers : WF_vars(CallerStep(c))
    /\ \A e \in Emits : WF_vars(CallbackStep(e))
    /\ WF_vars(LaneSend)
    /\ \A d \in Directs : WF_vars(DirectStep(d))
    /\ \A s \in Stoppers : WF_vars(StopStep(s))
    /\ \A i \in Initers : WF_vars(InitStep(i))

\* An evaluation that started returns, given that every delegate call does.
EvaluationsReturn == \A c \in Callers : cpc[c] = "get" ~> Returned(c)

\* A shutdown() call returns, given that the delegate's does.
ShutdownReturns == \A s \in Stoppers : spc[s] = "close" ~> StopReturned(s)

-----------------------------------------------------------------------------
(* Reachability witnesses: each is expected to be violated, which shows that the steps it names happen *)

NoExpiredRead == \A c \in Callers : cpc[c] # "expired"
NoOverlapAtAll ==             \* SingleFlight without its excuse: an eviction, or an invalidation's clear, breaks it
    \A c, d \in Callers : ~Overlapping(c, d)
NeverGoesBackAtAll ==         \* and CachedReadsNeverGoBack without its excuse
    \A c \in Callers : Returned(c) /\ ~ran[c] /\ got[c].res = "ok" => got[c].pv >= newest[c]
NoStrandedWrite == \A k \in Epochs : map[k].st = "complete" /\ k < epoch => cpc[map[k].exit.by] = "tail"
NoEventDropped ==             \* a callback that ran once the lane was closed
    \A e \in Emits : em[e].st = "done" => e \in Range(laneQ) \cup Range(sent)
NoReadHeldToAnEvent ==        \* an evaluation that must not answer below a version
    \A c \in Callers : ~(Returned(c) /\ got[c].res = "ok" /\ floor[c] > 0)
ReemitInEntryOrder ==         \* the order the callbacks began in: overlapping callbacks do not keep it (docs/extras.md)
    \A m, n \in DOMAIN sent : m < n =>
        (CHOOSE i \in DOMAIN received : received[i] = sent[m]) < (CHOOSE i \in DOMAIN received : received[i] = sent[n])
NoRefusedInit == \A i \in Initers : ipc[i] # "refused"
NoLateEvaluation == \A c \in Callers : ~(Returned(c) /\ late[c])
=============================================================================
