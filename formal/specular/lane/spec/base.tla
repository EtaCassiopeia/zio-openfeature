-------------------------------- MODULE base --------------------------------
(***************************************************************************)
(* The event lane at the provider-lifecycle boundary (modeling-brief.md).  *)
(*                                                                         *)
(* Lane.tla (supplied, unchanged beside this module) models one lane's     *)
(* inside: order of receipt, the API lock, the 3 s close bound.  This      *)
(* module models what Lane.tla leaves out: the registrations an emission   *)
(* reaches (SDK 1.23.0 captures the listener and attachment when the lane  *)
(* calls emit), per-cycle lanes of ManagedProvider (MP), the switchable    *)
(* MP's switchTo, the extras wrappers' one-shot lanes and the breaker's    *)
(* decisions, the SDK's init task and queued shutdown, and the bridge that *)
(* turns slot writes into the client's status.  One domain slot.           *)
(*                                                                         *)
(* Wrappers "a" (initially installed, READY) and "b" are MPs.  a's         *)
(* delegate is "x", or the extras wrapper "X" over "x" (XKind).  b's is    *)
(* "y".  "c" is the composed stack a switchable "a" switches to.  The      *)
(* library runs Script: "swap_b", "swap_a" (swap back) and "switch_c";     *)
(* a failed swap rolls back to the previous wrapper.                       *)
(*                                                                         *)
(* Source references are to the analyzed commit (ed72250): core/... and    *)
(* extras/... paths, and the SDK 1.23.0 sources (EventProvider.java,       *)
(* ProviderRepository.java, OpenFeatureAPI.java,                           *)
(* FeatureProviderStateManager.java = FPSM).                               *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    XKind,      \* "none" | "cache" | "breaker": what a's delegate is
    Script,     \* sequence over {"swap_b", "swap_a", "switch_c"}
    EmitBy,     \* the delegates that emit from their own threads: subset of {"x", "y", "c"}
    EmitEvents, \* the events they emit: subset of {"READY", "ERROR", "STALE", "FATAL"}
    MaxEmit,    \* emissions per delegate
    MaxEval,    \* breaker evaluation outcomes and reset timeouts (XKind = "breaker")
    MaxMgr,     \* state managers the SDK creates (bound)
    MaxLanes    \* lanes created (bound)

ASSUME XKind \in {"none", "cache", "breaker"}
ASSUME \A i \in 1..Len(Script) : Script[i] \in {"swap_b", "swap_a", "switch_c"}
ASSUME EmitBy \subseteq {"x", "y", "c"} /\ EmitEvents \subseteq {"READY", "ERROR", "STALE", "FATAL"}
ASSUME MaxEmit \in Nat /\ MaxEval \in Nat /\ MaxMgr \in Nat \ {0} /\ MaxLanes \in Nat \ {0}

\* The scripts the configurations name (a TLC cfg file cannot write a sequence literal): `Script <- ScriptSwap`.
ScriptSwap == << "swap_b" >>
ScriptSwapBack == << "swap_b", "swap_a" >>
ScriptSwitch == << "switch_c" >>
ScriptNone == << >>

W == {"a", "b"}                       \* the library's ManagedProvider wrappers
Delegates == {"x", "y", "c", "X"}     \* user providers, and the extras wrapper as a's delegate
Mgr == 1..MaxMgr
Lanes == 1..MaxLanes
Owners == W \cup {"X"}                \* a lane's owner: the EventProvider whose emit it calls
MStates == {"NOT_READY", "READY", "ERROR", "STALE", "FATAL"}
Statuses == {"NotReady", "Ready", "Error", "Stale", "Fatal"}
Signals == {"Ready", "Error", "Stale", "Fatal", "None"}

\* The delegate whose events root at a wrapper, and the wrapper each delegate belongs to.
RootW(d) == IF d = "y" THEN "b" ELSE "a"
Inner == IF XKind = "none" THEN "x" ELSE "X"

VARIABLES
    \* --- SDK registry (environment) ---
    slot,      \* the state manager in the domain's slot (0: none)
    mprov,     \* manager -> the wrapper it registers ("none": unused id)
    mst,       \* manager -> its state (FPSM.state)
    mlast,     \* ghost: manager -> source of the last event written to it ("none", a delegate, "init")
    nm,        \* managers created
    lsn,       \* wrapper -> the manager its eventProviderListener points at (0: none)
    att,       \* wrapper -> attached to the API (EventProvider.attachment non-null)
    wl,        \* the API write lock: "free" | "bind"
    inits,     \* SDK init tasks submitted, not yet checked: [m, old, w]
    irun,      \* SDK init tasks inside initialize(): [m, old, w]
    ipub,      \* SDK init tasks whose initialize() returned, FPSM's state write and afterInit/afterError still to
               \* come: [m, old, w, ok]
    shuts,     \* wrappers whose shutdown() the SDK submitted to its task executor, not yet run
    \* --- lanes ---
    lane,      \* owner -> its current lane
    lowner,    \* lane -> owner
    lq,        \* lane -> queued events
    lst,       \* lane -> "open" | "closed"
    lwait,     \* lane -> its thread waits on an emitter task
    nl,        \* lanes created
    etasks,    \* SDK emitter tasks: [o, l, m (captured listener), a (captured attachment), ev]
    \* --- delegates and wrappers ---
    dto,       \* delegate -> the callback it is attached to ("none", a wrapper, "X")
    dtasks,    \* delegate emitter tasks: [d, to (captured), ev]
    emits,     \* delegate -> emissions made
    mpq,       \* MP callbacks past their identity check, not yet enqueued: [w, ev]
    cur,       \* wrapper -> its current delegate (ManagedProvider.current)
    down,      \* wrapper -> its cycle was shut down (ManagedProvider.shutDown)
    gen,       \* wrapper -> its cycle (ManagedProvider.generation)
    datt,      \* wrapper -> its delegate is attached (ManagedProvider.attached)
    attempt,   \* wrapper -> "none" | "armed" | "entered" | "ok" | "err"
    stl,       \* wrapper -> its attempt's `stale` completed while the attempt ran (ManagedProvider.scala:427-429)
    ecyc,      \* wrapper -> endCycle progress: "idle" | "target" | "xdrain" | "close" | "drain"
    ecap,      \* wrapper -> what endCycle captured: [l, g]
    xshut,     \* the extras wrapper's one-shot shutdown ran (shutdownRan)
    xexec,     \* the extras wrapper's own emitter executor still accepts tasks
    brk,       \* breaker: "closed" | "open_ext" | "open_fail" | "half"
    cbq,       \* breaker decisions made, enqueue pending: [ev, fwd]
    evals,     \* breaker evaluation outcomes and timeouts used
    \* --- library and bridge ---
    lpc,       \* the library's swap/switch step
    si,        \* index of the Script op in progress
    inst,      \* the wrapper the library has installed
    prev,      \* the wrapper a failed swap rolls back to
    rb,        \* the bind in progress is a rollback's
    gate,      \* swapInProgress
    status,    \* the client's status
    nameRef,   \* the bridge's current provider name
    htasks,    \* handler tasks for the library's client: [ev, name, st]
    recon,     \* the reconcile's slot read, not applied yet ("none")
    \* --- ghosts for the boundary invariants ---
    dropB, skipInit, lostW, strag, swDone, oldCycW, fatalOf

sdkVars  == <<slot, mprov, mst, mlast, nm, lsn, att, wl, inits, irun, ipub, shuts>>
laneVars == <<lane, lowner, lq, lst, lwait, nl, etasks>>
wrapVars == <<dto, dtasks, emits, mpq, cur, down, gen, datt, attempt, stl, ecyc, ecap, xshut, xexec, brk, cbq,
              evals>>
libVars  == <<lpc, si, inst, prev, rb, gate, status, nameRef, htasks, recon>>
ghostVars == <<dropB, skipInit, lostW, strag, swDone, oldCycW, fatalOf>>
vars == <<sdkVars, laneVars, wrapVars, libVars, ghostVars>>

-----------------------------------------------------------------------------
(* Helpers *)

\* FeatureProviderStateManager.onEmit (FPSM.java:54-66): the state an event writes.
EvState(e) == CASE e = "READY" -> "READY" [] e = "ERROR" -> "ERROR" [] e = "STALE" -> "STALE" [] e = "FATAL" -> "FATAL"

\* EventBridge.signalForSlot: the signal a slot state implies; NOT_READY implies none (EventBridge.scala:88-109).
SigOfSlot(s) == CASE s = "READY" -> "Ready" [] s = "ERROR" -> "Error" [] s = "STALE" -> "Stale"
                  [] s = "FATAL" -> "Fatal" [] s = "NOT_READY" -> "None"

StatusOf(s) == CASE s = "READY" -> "Ready" [] s = "ERROR" -> "Error" [] s = "STALE" -> "Stale"
                 [] s = "FATAL" -> "Fatal" [] s = "NOT_READY" -> "NotReady"

\* ProviderStatusMachine: an event signal; dropped while the swap gate is up (ProviderStatusMachine.scala:76); Fatal
\* is left only by a setProvider; Error->Ready allowed; Stale from NotReady, Ready, Error.
SM(st, sig, g) ==
    IF g \/ sig = "None" THEN st
    ELSE CASE sig = "Ready" -> (IF st \in {"NotReady", "Stale", "Error"} THEN "Ready" ELSE st)
           [] sig = "Error" -> (IF st \in {"Fatal", "Error"} THEN st ELSE "Error")
           [] sig = "Fatal" -> "Fatal"
           [] sig = "Stale" -> (IF st \in {"NotReady", "Ready", "Error"} THEN "Stale" ELSE st)

\* The provider name the SDK stamps on a wrapper's events: MP.getMetadata is the current delegate's
\* (ManagedProvider.scala:444; OpenFeatureAPI.java:529-531).
Name(w) == cur[w]

SlotState == IF slot = 0 THEN "NOT_READY" ELSE mst[slot]
SlotProv == IF slot = 0 THEN "none" ELSE mprov[slot]

\* The wrapper chain of `o` holds the slot now, in a cycle not shut down.
ChainBound(o) ==
    IF o = "X" THEN cur["a"] = "X" /\ SlotProv = "a" /\ ~down["a"]
    ELSE SlotProv = o /\ ~down[o]

\* An event that would change the slot's state.
Changes(ev) == EvState(ev.e) /= SlotState

\* MP(w)'s callback (ManagedProvider.scala:427-429): a STALE that arrives while w's attempt has entered and not ended
\* is enqueued with a callback that completes the attempt's `stale` once the lane has delivered it (OrderedEmitter
\* .scala:44-47); the settle completes on it (ProviderRegistration.scala:223-225).  The event carries the attempt it
\* belongs to, as the manager its binding created (lsn[w]: every bind arms a fresh attempt here); 0 for none.
StaleTag(w, ev) == [ev EXCEPT !.k = IF ev.e = "STALE" /\ attempt[w] = "entered" THEN lsn[w] ELSE 0]

\* Append ev to lane l, or drop it there when the lane is closed (OrderedEmitter.scala:45-49, :72-81: a closed lane's
\* executor() is None and enqueue is a no-op).
EnqueueOn(l, ev, o) ==
    IF lst[l] = "closed"
    THEN /\ lq' = lq
         /\ dropB' = (dropB \/ (ChainBound(o) /\ Changes(ev)))
    ELSE /\ lq' = [lq EXCEPT ![l] = Append(@, ev)]
         /\ dropB' = dropB

\* ProviderRepository.shutDownOld (ProviderRepository.java:277-286): when no slot holds the old manager, submit the
\* old provider's shutdown() to the task executor (:300-329), THEN detach it (afterShutdown =
\* OpenFeatureAPI.detachEventProvider, OpenFeatureAPI.java:310-314).
ShutDownOld(old) ==
    IF old /= 0 /\ old /= slot /\ mprov[old] \in W
    THEN /\ shuts' = shuts \cup {mprov[old]}
         /\ att' = [att EXCEPT ![mprov[old]] = FALSE]
    ELSE UNCHANGED <<shuts, att>>

\* runHandlersForProvider (OpenFeatureAPI.java:524-549): the library's client handler runs only when the client's
\* domain's manager holds the provider now; the event carries the provider's name at that moment.
Handlers(w, ev) == IF SlotProv = w THEN {[ev |-> ev, name |-> Name(w), st |-> "new"]} ELSE {}

Quiet ==
    /\ dtasks = {} /\ etasks = {} /\ mpq = {} /\ cbq = {} /\ htasks = {}
    /\ inits = {} /\ irun = {} /\ ipub = {} /\ wl = "free" /\ lpc = "idle"
    /\ \A l \in 1..nl : lq[l] = << >> /\ ~lwait[l]

-----------------------------------------------------------------------------
(* Initial state: a is installed, initialized and READY (a build that already ran); MP(b) does not exist yet. *)

Init ==
    /\ slot = 1
    /\ mprov = [m \in Mgr |-> IF m = 1 THEN "a" ELSE "none"]
    /\ mst = [m \in Mgr |-> IF m = 1 THEN "READY" ELSE "NOT_READY"]
    /\ mlast = [m \in Mgr |-> IF m = 1 THEN "init" ELSE "none"]
    /\ nm = 1
    /\ lsn = [w \in W |-> IF w = "a" THEN 1 ELSE 0]
    /\ att = [w \in W |-> w = "a"]
    /\ wl = "free"
    /\ inits = {} /\ irun = {} /\ ipub = {} /\ shuts = {}
    \* a's lane 1, b's lane 2 (made with MP(b), started lazily: not observable here), X's lane 3.
    /\ lane = [o \in Owners |-> CASE o = "a" -> 1 [] o = "b" -> 2 [] o = "X" -> 3]
    /\ lowner = [l \in Lanes |-> CASE l = 1 -> "a" [] l = 2 -> "b" [] l = 3 -> "X" [] OTHER -> "none"]
    /\ lq = [l \in Lanes |-> << >>]
    /\ lst = [l \in Lanes |-> "open"]
    /\ lwait = [l \in Lanes |-> FALSE]
    /\ nl = 3
    /\ etasks = {}
    /\ dto = [d \in Delegates |-> CASE d = "x" -> (IF XKind = "none" THEN "a" ELSE "X")
                                   [] d = "X" -> (IF XKind = "none" THEN "none" ELSE "a")
                                   [] OTHER -> "none"]
    /\ dtasks = {}
    /\ emits = [d \in {"x", "y", "c"} |-> 0]
    /\ mpq = {}
    /\ cur = [w \in W |-> IF w = "a" THEN Inner ELSE "y"]
    /\ down = [w \in W |-> FALSE]
    /\ gen = [w \in W |-> 0]
    /\ datt = [w \in W |-> w = "a"]
    /\ attempt = [w \in W |-> IF w = "a" THEN "ok" ELSE "none"]
    /\ stl = [w \in W |-> FALSE]
    /\ ecyc = [w \in W |-> "idle"]
    /\ ecap = [w \in W |-> [l |-> 0, g |-> 0]]
    /\ xshut = FALSE /\ xexec = TRUE /\ brk = "closed" /\ cbq = {} /\ evals = 0
    /\ lpc = "idle" /\ si = 1 /\ inst = "a" /\ prev = "none" /\ rb = FALSE
    /\ gate = FALSE /\ status = "Ready" /\ nameRef = Inner
    /\ htasks = {} /\ recon = "none"
    /\ dropB = FALSE /\ skipInit = FALSE /\ lostW = FALSE /\ strag = FALSE /\ swDone = FALSE
    /\ oldCycW = FALSE /\ fatalOf = {}

-----------------------------------------------------------------------------
(* Delegates: a user provider emits from its own thread, inside initialize(), or during or after shutdown().    *)

\* EventProvider.emit (EventProvider.java:97-125) on the delegate: the attachment is captured now; with neither a
\* listener (the library never sets one on a delegate: EventProviderAccess.scala:28-36, EventProviderBridge.scala:28-34)
\* nor an attachment it returns FINISHED and the event is dropped (:101-103).
DelegateEmit(d, e) ==
    /\ d \in EmitBy /\ e \in EmitEvents /\ emits[d] < MaxEmit
    /\ LET ev == [e |-> e, src |-> d, n |-> emits[d] + 1, g |-> gen[RootW(d)], k |-> 0] IN
       dtasks' = IF dto[d] /= "none" THEN dtasks \cup {[d |-> d, to |-> dto[d], ev |-> ev]} ELSE dtasks
    /\ emits' = [emits EXCEPT ![d] = @ + 1]
    /\ fatalOf' = IF e = "FATAL" THEN fatalOf \cup {RootW(d)} ELSE fatalOf
    /\ UNCHANGED <<sdkVars, laneVars, dto, mpq, cur, down, gen, datt, attempt, stl, ecyc, ecap, xshut, xexec, brk, cbq,
                   evals, libVars, dropB, skipInit, lostW, strag, swDone, oldCycW>>

\* The delegate's emitter task runs the captured callback (private lock: never write-locked).
\*  - MP callback (ManagedProvider.scala:419-432): `if (current.get() eq provider)` -- the check; the enqueue on
\*    currentLane is a separate step (MPEnqueue), outside cycleLock.
\*  - CachingProvider.onDelegateEvent (CachingProvider.scala:184-187): invalidate on CONFIG_CHANGED, lane.enqueue.
\*  - CircuitBreakerProvider.onDelegateEvent (CircuitBreakerProvider.scala:198-214): the breaker decides here; the
\*    enqueue is CBEnqueue.  StalePolicy.Open (trip External, stale).
DelegateTask(t) ==
    /\ t \in dtasks
    /\ dtasks' = dtasks \ {t}
    /\ CASE t.to \in W ->
              /\ mpq' = IF cur[t.to] = t.d THEN mpq \cup {[w |-> t.to, ev |-> t.ev]} ELSE mpq
              /\ UNCHANGED <<lq, brk, cbq, dropB>>
         [] t.to = "X" /\ XKind = "cache" ->
              /\ EnqueueOn(lane["X"], t.ev, "X")
              /\ UNCHANGED <<mpq, brk, cbq>>
         [] t.to = "X" /\ XKind = "breaker" ->
              \* trip(): Closed/HalfOpen -> Open(External); Open(Failures) stays (CircuitBreaker.scala:301-324).
              \* reset(): only an External/Polled open closes (:326-345); READY forwarded iff closed (:203).
              LET nb == CASE t.ev.e \in {"ERROR", "FATAL", "STALE"} ->
                               (IF brk \in {"closed", "half"} THEN "open_ext" ELSE brk)
                          [] t.ev.e = "READY" -> (IF brk = "open_ext" THEN "closed" ELSE brk)
                  fwd == IF t.ev.e = "READY" THEN nb = "closed" ELSE TRUE
              IN /\ brk' = nb
                 /\ cbq' = cbq \cup {[ev |-> t.ev, fwd |-> fwd]}
                 /\ UNCHANGED <<mpq, lq, dropB>>
         [] OTHER -> FALSE
    /\ UNCHANGED <<sdkVars, lane, lowner, lst, lwait, nl, etasks, dto, emits, cur, down, gen, datt, attempt, stl, ecyc,
                   ecap, xshut, xexec, evals, libVars, skipInit, lostW, strag, swDone, oldCycW, fatalOf>>

\* The MP callback's enqueue: `currentLane.enqueue(event, details)` (ManagedProvider.scala:427-430), reading the lane
\* current NOW (:405), with no cycle check; a STALE during a running attempt is tagged for it (StaleTag).
MPEnqueue(q) ==
    /\ q \in mpq
    /\ mpq' = mpq \ {q}
    /\ EnqueueOn(lane[q.w], StaleTag(q.w, q.ev), q.w)
    /\ UNCHANGED <<sdkVars, lane, lowner, lst, lwait, nl, etasks, dto, dtasks, emits, cur, down, gen, datt, attempt,
                   stl, ecyc, ecap, xshut, xexec, brk, cbq, evals, libVars, skipInit, lostW, strag, swDone, oldCycW,
                   fatalOf>>

\* The breaker's enqueue after its decision (CircuitBreakerProvider.scala:213, :464-468).
CBEnqueue(q) ==
    /\ q \in cbq
    /\ cbq' = cbq \ {q}
    /\ IF q.fwd THEN EnqueueOn(lane["X"], q.ev, "X") ELSE UNCHANGED <<lq, dropB>>
    /\ UNCHANGED <<sdkVars, lane, lowner, lst, lwait, nl, etasks, dto, dtasks, emits, mpq, cur, down, gen, datt,
                   attempt, stl, ecyc, ecap, xshut, xexec, brk, evals, libVars, skipInit, lostW, strag, swDone, oldCycW,
                   fatalOf>>

\* Evaluation threads (CircuitBreakerProvider.scala:358-361, :377-379): recordFailure opens the circuit (Failures)
\* from Closed or HalfOpen and returns true (CircuitBreaker.scala:275-299), then emitStale; threshold abstracted to one.
CBEvalFail ==
    /\ XKind = "breaker" /\ evals < MaxEval /\ brk \in {"closed", "half"}
    /\ brk' = "open_fail"
    /\ cbq' = cbq \cup {[ev |-> [e |-> "STALE", src |-> "X", n |-> evals + 1, g |-> gen["a"], k |-> 0], fwd |-> TRUE]}
    /\ evals' = evals + 1
    /\ UNCHANGED <<sdkVars, laneVars, dto, dtasks, emits, mpq, cur, down, gen, datt, attempt, stl, ecyc, ecap, xshut,
                   xexec, libVars, ghostVars>>

\* The reset timeout elapses: Open(Failures) reads HalfOpen for the next probe.
CBTimeout ==
    /\ XKind = "breaker" /\ evals < MaxEval /\ brk = "open_fail"
    /\ brk' = "half" /\ evals' = evals + 1
    /\ UNCHANGED <<sdkVars, laneVars, dto, dtasks, emits, mpq, cur, down, gen, datt, attempt, stl, ecyc, ecap, xshut,
                   xexec, cbq, libVars, ghostVars>>

\* A probe succeeds: recordSuccess closes a HalfOpen circuit and returns true (CircuitBreaker.scala:207-238), then
\* emitReady (CircuitBreakerProvider.scala:359).
CBProbeOk ==
    /\ XKind = "breaker" /\ evals < MaxEval /\ brk = "half"
    /\ brk' = "closed"
    /\ cbq' = cbq \cup {[ev |-> [e |-> "READY", src |-> "X", n |-> evals + 1, g |-> gen["a"], k |-> 0], fwd |-> TRUE]}
    /\ evals' = evals + 1
    /\ UNCHANGED <<sdkVars, laneVars, dto, dtasks, emits, mpq, cur, down, gen, datt, attempt, stl, ecyc, ecap, xshut,
                   xexec, libVars, ghostVars>>

-----------------------------------------------------------------------------
(* Lanes: one thread each, FIFO, waiting on each emission (OrderedEmitter.scala:45-49, :85-87).                 *)

\* The lane thread runs `owner.emit(event, details).await()`.  EventProvider.emit (EventProvider.java:97-125)
\* captures the listener and the attachment on THIS thread (:98-99): FINISHED when both are null (:101-103); a
\* stopped emitter executor (the extras wrapper's super.shutdown(), :78-89) rejects the submit, which the lane
\* swallows (OrderedEmitter.scala:85-87).  The extras wrapper has no listener; its attachment is MP(a)'s callback.
LaneEmit(l) ==
    /\ l \in 1..nl /\ lq[l] /= << >> /\ ~lwait[l]
    /\ LET ev == Head(lq[l])
           o == lowner[l]
           m == IF o \in W THEN lsn[o] ELSE 0
           a == IF o \in W THEN att[o] ELSE dto["X"] /= "none"
           rejected == o = "X" /\ ~xexec
           finished == m = 0 /\ ~a
       IN /\ lq' = [lq EXCEPT ![l] = Tail(@)]
          /\ IF rejected \/ finished
             THEN /\ UNCHANGED <<etasks, lwait>>
                  /\ dropB' = (dropB \/ (rejected /\ ChainBound(o) /\ Changes(ev)))
             ELSE /\ etasks' = etasks \cup {[o |-> o, l |-> l, m |-> m, a |-> a, ev |-> ev]}
                  /\ lwait' = [lwait EXCEPT ![l] = TRUE]
                  /\ dropB' = dropB
    /\ UNCHANGED <<sdkVars, lane, lowner, lst, nl, wrapVars, libVars, skipInit, lostW, strag, swDone, oldCycW, fatalOf>>

\* The emission's task on the owner's emitter pool (EventProvider.java:109-122): the captured attachment's read lock
\* (the API lock for a registered wrapper: wait while a bind holds the write lock), the captured listener's onEmit
\* (FPSM.java:54-66: the manager's state), the captured attachment's onEmit (runHandlersForProvider), wakeup.
\* For the extras wrapper the attachment is MP(a)'s callback under a private lock: its check (cur["a"] = "X") and its
\* enqueue on MP(a)'s current lane run inside this task, before the wakeup that lets X's lane emit its next event
\* (EventProvider.java:116-121), so they are one step here.
EmitterRun(t) ==
    /\ t \in etasks
    /\ etasks' = etasks \ {t}
    /\ lwait' = [lwait EXCEPT ![t.l] = FALSE]
    /\ IF t.o \in W
       THEN /\ (t.a => wl = "free")
            /\ mst' = IF t.m /= 0 THEN [mst EXCEPT ![t.m] = EvState(t.ev.e)] ELSE mst
            /\ mlast' = IF t.m /= 0 THEN [mlast EXCEPT ![t.m] = t.ev.src] ELSE mlast
            /\ htasks' = IF t.a THEN htasks \cup Handlers(t.o, t.ev) ELSE htasks
            \* Ghosts (brief Sec. 5): a write lost to a manager no slot holds while handlers run for the slot (I11);
            \* the replaced delegate's event written over the stack's after switchTo (I4); an earlier cycle's event
            \* written (I12).
            /\ lostW' = (lostW \/ (t.a /\ t.m /= 0 /\ t.m /= slot /\ SlotProv = t.o /\ Changes(t.ev)))
            /\ strag' = (strag \/ (swDone /\ t.m = slot /\ t.ev.src = "x" /\ mlast[slot] = "c"))
            /\ oldCycW' = (oldCycW \/ (t.m = slot /\ SlotProv = t.o /\ t.ev.g < gen[t.o]))
            \* The lane, its wait over, runs the enqueue's callback (OrderedEmitter.scala:47): a STALE tagged for the
            \* attempt the owner still runs completes that attempt's `stale` before its outcome.
            /\ stl' = IF t.ev.k /= 0 /\ t.ev.k = lsn[t.o] /\ attempt[t.o] = "entered"
                      THEN [stl EXCEPT ![t.o] = TRUE] ELSE stl
            /\ UNCHANGED <<mpq, lq, dropB>>
       ELSE /\ IF cur["a"] = "X" THEN EnqueueOn(lane["a"], StaleTag("a", t.ev), "a") ELSE UNCHANGED <<lq, dropB>>
            /\ UNCHANGED <<mst, mlast, htasks, lostW, strag, oldCycW, mpq, stl>>
    /\ UNCHANGED <<slot, mprov, nm, lsn, att, wl, inits, irun, ipub, shuts, lane, lowner, lst, nl, dto, dtasks, emits,
                   cur, down, gen, datt, attempt, ecyc, ecap, xshut, xexec, brk, cbq, evals, lpc, si, inst, prev, rb,
                   gate, status, nameRef, recon, skipInit, swDone, fatalOf>>

-----------------------------------------------------------------------------
(* The SDK's init task and queued shutdown (environment).                                                       *)

\* ProviderRepository.initializeProvider (ProviderRepository.java:249-275): initialize() only when the manager is
\* NOT_READY (:257); otherwise skip it and shut the old provider down.  Entering initialize() is
\* ManagedProvider.observeInit (ManagedProvider.scala:329-355): startCycle (:396-403) -- a new cycle and lane after a
\* shutdown, the delegate attached again (:410-416) -- and the attempt entered; the delegate's initialize()
\* (:265-273): an extras wrapper re-attaches its channel (CachingProvider.scala:191-199,
\* CircuitBreakerProvider.scala:216-219).
SdkInitCheck(i) ==
    /\ i \in inits
    /\ inits' = inits \ {i}
    /\ IF mst[i.m] = "NOT_READY"
       THEN LET w == i.w
                newCycle == down[w] /\ nl < MaxLanes
            IN /\ (down[w] => nl < MaxLanes)
               /\ irun' = irun \cup {i}
               /\ down' = [down EXCEPT ![w] = FALSE]
               /\ gen' = IF down[w] THEN [gen EXCEPT ![w] = @ + 1] ELSE gen
               /\ nl' = IF newCycle THEN nl + 1 ELSE nl
               /\ lane' = IF newCycle THEN [lane EXCEPT ![w] = nl + 1] ELSE lane
               /\ lowner' = IF newCycle THEN [lowner EXCEPT ![nl + 1] = w] ELSE lowner
               /\ datt' = [datt EXCEPT ![w] = TRUE]
               /\ dto' = LET d1 == IF ~datt[w] THEN [dto EXCEPT ![cur[w]] = w] ELSE dto
                         IN IF cur[w] = "X" /\ d1["x"] = "none" THEN [d1 EXCEPT !["x"] = "X"] ELSE d1
               /\ attempt' = [attempt EXCEPT ![w] = "entered"]
               /\ UNCHANGED <<shuts, att, skipInit>>
       ELSE /\ skipInit' = (skipInit \/ attempt[i.w] = "armed")
            /\ ShutDownOld(i.old)
            /\ UNCHANGED <<irun, down, gen, nl, lane, lowner, datt, dto, attempt>>
    /\ UNCHANGED <<slot, mprov, mst, mlast, nm, lsn, wl, ipub, lq, lst, lwait, etasks, dtasks, emits, mpq, cur, stl,
                   ecyc, ecap, xshut, xexec, brk, cbq, evals, libVars, dropB, lostW, strag, swDone, oldCycW, fatalOf>>

\* The wrapper's initialize() returned: the attempt's outcome (ManagedProvider.scala:371-393), recorded at InitOutcome
\* (:380) and completed before InitReturned (:390).  The SDK's own steps for the call come after the wrapper returns
\* (SdkInitPublish).
SdkInitReturnOk(i) ==
    /\ i \in irun
    /\ irun' = irun \ {i}
    /\ ipub' = ipub \cup {[m |-> i.m, old |-> i.old, w |-> i.w, ok |-> TRUE]}
    /\ attempt' = [attempt EXCEPT ![i.w] = "ok"]
    /\ UNCHANGED <<slot, mprov, mst, mlast, nm, lsn, att, wl, inits, shuts, laneVars, dto, dtasks, emits, mpq, cur,
                   down, gen, datt, stl, ecyc, ecap, xshut, xexec, brk, cbq, evals, libVars, ghostVars>>

\* initialize() threw (fault): the attempt fails (ManagedProvider.scala:385-388); FPSM's write and afterError follow.
SdkInitReturnFail(i) ==
    /\ i \in irun
    /\ irun' = irun \ {i}
    /\ ipub' = ipub \cup {[m |-> i.m, old |-> i.old, w |-> i.w, ok |-> FALSE]}
    /\ attempt' = [attempt EXCEPT ![i.w] = "err"]
    /\ UNCHANGED <<slot, mprov, mst, mlast, nm, lsn, att, wl, inits, shuts, laneVars, dto, dtasks, emits, mpq, cur,
                   down, gen, datt, stl, ecyc, ecap, xshut, xexec, brk, cbq, evals, libVars, ghostVars>>

\* Back in the SDK once the wrapper's initialize() returned (after InitReturned, ManagedProvider.scala:390): FPSM
\* writes READY, or ERROR when the call threw (FPSM.java:25-45); afterInit = emitReady runs the handlers with READY
\* (OpenFeatureAPI.java:303-308) and shutDownOld follows (ProviderRepository.java:257-261); afterError runs them with
\* ERROR and nothing is shut down (:262-274).
SdkInitPublish(r) ==
    /\ r \in ipub
    /\ ipub' = ipub \ {r}
    /\ mst' = [mst EXCEPT ![r.m] = IF r.ok THEN "READY" ELSE "ERROR"]
    /\ mlast' = [mlast EXCEPT ![r.m] = "init"]
    /\ htasks' = htasks \cup Handlers(r.w, [e |-> IF r.ok THEN "READY" ELSE "ERROR", src |-> "init", n |-> r.m,
                                            g |-> gen[r.w], k |-> 0])
    /\ IF r.ok THEN ShutDownOld(r.old) ELSE UNCHANGED <<shuts, att>>
    /\ UNCHANGED <<slot, mprov, nm, lsn, wl, inits, irun, laneVars, wrapVars, lpc, si, inst, prev, rb, gate, status,
                   nameRef, recon, ghostVars>>

\* The task executor runs the queued shutdown(): ManagedProvider.shutdown (ManagedProvider.scala:279-287) ->
\* endCycle (:294-327): cancel a queued attempt (:298-299); first call of the cycle captures (target, lane,
\* generation) under cycleLock (:300-309).
SdkShutRun(w) ==
    /\ w \in shuts
    /\ shuts' = shuts \ {w}
    /\ attempt' = IF attempt[w] = "armed" THEN [attempt EXCEPT ![w] = "err"] ELSE attempt
    /\ IF ~down[w]
       THEN /\ down' = [down EXCEPT ![w] = TRUE]
            /\ ecap' = [ecap EXCEPT ![w] = [l |-> lane[w], g |-> gen[w]]]
            /\ ecyc' = [ecyc EXCEPT ![w] = "target"]
       ELSE UNCHANGED <<down, ecap, ecyc>>
    /\ UNCHANGED <<slot, mprov, mst, mlast, nm, lsn, att, wl, inits, irun, ipub, laneVars, dto, dtasks, emits, mpq, cur,
                   gen, datt, stl, xshut, xexec, brk, cbq, evals, libVars, ghostVars>>

\* target.shutdown() (ManagedProvider.scala:314).  For the extras wrapper, its one-shot shutdown
\* (CachingProvider.scala:208-215, CircuitBreakerProvider.scala:242-248): channel.detach, lane.close (drains first:
\* EndCycleXDrain), underlying.shutdown, super.shutdown.  A plain delegate's shutdown() may emit (DelegateEmit).
EndCycleTarget(w) ==
    /\ ecyc[w] = "target"
    /\ IF cur[w] = "X" /\ ~xshut
       THEN /\ xshut' = TRUE
            /\ dto' = [dto EXCEPT !["x"] = "none"]
            /\ lst' = [lst EXCEPT ![lane["X"]] = "closed"]
            /\ ecyc' = [ecyc EXCEPT ![w] = "xdrain"]
       ELSE /\ ecyc' = [ecyc EXCEPT ![w] = "close"]
            /\ UNCHANGED <<xshut, dto, lst>>
    /\ UNCHANGED <<sdkVars, lane, lowner, lq, lwait, nl, etasks, dtasks, emits, mpq, cur, down, gen, datt, attempt,
                   stl, ecap, xexec, brk, cbq, evals, libVars, ghostVars>>

\* The extras wrapper's lane.close() returned (its queue drained; the 3 s cut-off is a documented limit), then
\* super.shutdown() stops its emitter executor (EventProvider.java:78-89).
EndCycleXDrain(w) ==
    /\ ecyc[w] = "xdrain"
    /\ lq[lane["X"]] = << >> /\ ~lwait[lane["X"]]
    /\ xexec' = FALSE
    /\ ecyc' = [ecyc EXCEPT ![w] = "close"]
    /\ UNCHANGED <<sdkVars, laneVars, dto, dtasks, emits, mpq, cur, down, gen, datt, attempt, stl, ecap, xshut, brk,
                   cbq, evals, libVars, ghostVars>>

\* cycleLane.close() (ManagedProvider.scala:321): the cycle's lane refuses new emissions and drains the queued ones.
EndCycleClose(w) ==
    /\ ecyc[w] = "close"
    /\ lst' = [lst EXCEPT ![ecap[w].l] = "closed"]
    /\ ecyc' = [ecyc EXCEPT ![w] = "drain"]
    /\ UNCHANGED <<sdkVars, lane, lowner, lq, lwait, nl, etasks, dto, dtasks, emits, mpq, cur, down, gen, datt, attempt,
                   stl, ecap, xshut, xexec, brk, cbq, evals, libVars, ghostVars>>

\* close() returned once the lane drained; then, under cycleLock, detach the delegate unless a new cycle started
\* (ManagedProvider.scala:322-324); the cycle's signal completes (:325).
EndCycleDetach(w) ==
    /\ ecyc[w] = "drain"
    /\ lq[ecap[w].l] = << >> /\ ~lwait[ecap[w].l]
    /\ IF gen[w] = ecap[w].g /\ datt[w]
       THEN /\ datt' = [datt EXCEPT ![w] = FALSE]
            /\ dto' = [dto EXCEPT ![cur[w]] = "none"]
       ELSE UNCHANGED <<datt, dto>>
    /\ ecyc' = [ecyc EXCEPT ![w] = "idle"]
    /\ UNCHANGED <<sdkVars, laneVars, dtasks, emits, mpq, cur, down, gen, attempt, stl, ecap, xshut, xexec, brk, cbq,
                   evals, libVars, ghostVars>>

-----------------------------------------------------------------------------
(* The library: one instance's swap protocol, as far as events cross it (FeatureFlagsLive.scala:895-960,         *)
(* :1076-1145; ProviderStateAccess.bindReclaiming; ProviderRegistration.scala:200-292).                         *)

Op == IF si <= Len(Script) THEN Script[si] ELSE "done"
Target(op) == IF op = "swap_b" THEN "b" ELSE "a"

\* The SDK owes w a shutdown, or runs it: a registration that replaced w's manager has an init in flight, or one that
\* succeeded and has not reached shutDownOld yet (its success queues w's shutdown, ProviderRepository.java:261), the
\* shutdown is queued, or endCycle runs.  ManagedProvider keeps these as `owed` (ManagedProvider.scala:84-88,
\* :201-224: withdrawn when the replacing call fails) and the cycle signal; admission refuses a swap back or a rollback
\* to w meanwhile (given by formal/lifecycle).
Owed(w) ==
    \/ \E i \in inits \cup irun : i.old /= 0 /\ mprov[i.old] = w /\ i.w /= w
    \/ \E r \in ipub : r.ok /\ r.old /= 0 /\ mprov[r.old] = w /\ r.w /= w
    \/ w \in shuts
    \/ ecyc[w] /= "idle"

\* SwapStart: the gate goes up, the status NotReady, the bridge's name the new provider's.  Admission of a provider
\* whose SDK shutdown is queued or running is refused: the guard waits for it.  Wrapping b builds MP(b),
\* whose constructor attaches y (ManagedProvider.scala:95, :410-416).
LibSwapStart ==
    /\ lpc = "idle" /\ Op \in {"swap_b", "swap_a"}
    /\ LET w == Target(Op) IN
       /\ w /= inst /\ ~Owed(w)
       /\ gate' = TRUE /\ status' = "NotReady" /\ nameRef' = Name(w)
       /\ prev' = inst /\ inst' = w /\ rb' = FALSE
       /\ IF w = "b" /\ ~datt["b"] /\ gen["b"] = 0 /\ ~down["b"]
          THEN /\ datt' = [datt EXCEPT !["b"] = TRUE]
               /\ dto' = [dto EXCEPT !["y"] = "b"]
          ELSE UNCHANGED <<datt, dto>>
       /\ lpc' = "bind"
    /\ UNCHANGED <<sdkVars, laneVars, dtasks, emits, mpq, cur, down, gen, attempt, stl, ecyc, ecap, xshut, xexec, brk,
                   cbq, evals, si, htasks, recon, ghostVars>>

\* A scripted op with nothing to do: a swap to the wrapper already installed (a failed swap rolled back to it), or a
\* switch of a wrapper that is not installed or was shut down.  The script moves on (model bookkeeping, no code step).
LibSkipOp ==
    /\ lpc = "idle"
    /\ \/ Op \in {"swap_b", "swap_a"} /\ Target(Op) = inst
       \/ Op = "switch_c" /\ (inst /= "a" \/ down["a"])
    /\ si' = si + 1
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, lpc, inst, prev, rb, gate, status, nameRef, htasks, recon, ghostVars>>

\* bindReclaiming under the API write lock: the SDK's prepareAndInitializeProvider (ProviderRepository.java:156-196)
\* creates a manager -- whose constructor points the provider's listener at it (FPSM.java:14-19) -- attaches the
\* provider, points the slot at the manager and submits the init task.  A provider still attached refuses the attach
\* ("already attached", EventProvider.java:57-64) after its listener moved: the first half of the reclaim.
LibBind ==
    /\ lpc = "bind" /\ wl = "free" /\ nm < MaxMgr
    /\ LET w == inst
           m == nm + 1
       IN /\ nm' = m
          /\ mprov' = [mprov EXCEPT ![m] = w]
          /\ lsn' = [lsn EXCEPT ![w] = m]
          /\ IF att[w]
             THEN /\ wl' = "bind"
                  /\ lpc' = "reclaim"
                  /\ UNCHANGED <<att, slot, inits, attempt, stl, fatalOf>>
             ELSE /\ att' = [att EXCEPT ![w] = TRUE]
                  /\ slot' = m
                  /\ inits' = inits \cup {[m |-> m, old |-> slot, w |-> w]}
                  /\ attempt' = [attempt EXCEPT ![w] = "armed"]
                  /\ stl' = [stl EXCEPT ![w] = FALSE]
                  /\ fatalOf' = fatalOf \ {w}
                  /\ lpc' = "settle"
                  /\ UNCHANGED wl
    /\ UNCHANGED <<mst, mlast, irun, ipub, shuts, laneVars, dto, dtasks, emits, mpq, cur, down, gen, datt, ecyc, ecap,
                   xshut, xexec, brk, cbq, evals, si, inst, prev, rb, gate, status, nameRef, htasks, recon, dropB,
                   skipInit, lostW, strag, swDone, oldCycW>>

\* The reclaim (still under the write lock): detach, then bind again with a new manager.
LibReclaim ==
    /\ lpc = "reclaim" /\ nm < MaxMgr
    /\ LET w == inst
           m == nm + 1
       IN /\ nm' = m
          /\ mprov' = [mprov EXCEPT ![m] = w]
          /\ lsn' = [lsn EXCEPT ![w] = m]
          /\ att' = [att EXCEPT ![w] = TRUE]
          /\ slot' = m
          /\ inits' = inits \cup {[m |-> m, old |-> slot, w |-> w]}
          /\ attempt' = [attempt EXCEPT ![w] = "armed"]
          /\ stl' = [stl EXCEPT ![w] = FALSE]
          /\ fatalOf' = fatalOf \ {w}
    /\ wl' = "free"
    /\ lpc' = "settle"
    /\ UNCHANGED <<mst, mlast, irun, ipub, shuts, laneVars, dto, dtasks, emits, mpq, cur, down, gen, datt, ecyc, ecap,
                   xshut, xexec, brk, cbq, evals, si, inst, prev, rb, gate, status, nameRef, htasks, recon, dropB,
                   skipInit, lostW, strag, swDone, oldCycW>>

\* settleManaged (ProviderRegistration.scala:216-240) waits for the first of the attempt's outcome and its `stale`
\* (a STALE the provider reported while it initialized, :223-225), then awaitWritten (:259-279) for the slot to leave
\* NOT_READY; the settled state is applied under the gate (FeatureFlagsLive swap).
SettledOk(w) == attempt[w] = "ok" \/ stl[w]

LibSettleOk ==
    /\ lpc = "settle" /\ SettledOk(inst) /\ SlotState /= "NOT_READY"
    /\ status' = StatusOf(SlotState)
    /\ lpc' = "gatedown"
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, si, inst, prev, rb, gate, nameRef, htasks, recon, ghostVars>>

\* The attempt failed first (FeatureFlagsLive.scala:857-886).  A swap rolls back to the previous wrapper; a failed
\* rollback ends in Error (:419-427).
LibSettleFail ==
    /\ lpc = "settle" /\ attempt[inst] = "err" /\ ~stl[inst]
    /\ status' = "Error"
    /\ IF ~rb /\ prev /= "none"
       THEN /\ lpc' = "rollback"
       ELSE /\ lpc' = "gatedown"
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, si, inst, prev, rb, gate, nameRef, htasks, recon, ghostVars>>

\* The settle's deadline elapsed (fault; bounded in MC): before the attempt ended, or in awaitWritten, which shares
\* the bound (ProviderRegistration.scala:265-279: initialize() returned and the SDK has not written the slot yet).  A
\* timed-out swap is not rolled back (FeatureFlagsLive.scala:842-856): the new wrapper stays bound, in Error, and the
\* SDK shuts the previous one down once the init returns.  A timed-out rollback ends in Error too (:419-426).
LibSettleTimeout ==
    /\ lpc = "settle"
    /\ \/ attempt[inst] \in {"armed", "entered"} /\ ~stl[inst]
       \/ SettledOk(inst) /\ SlotState = "NOT_READY"
    /\ status' = "Error"
    /\ lpc' = "gatedown"
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, si, inst, prev, rb, gate, nameRef, htasks, recon, ghostVars>>

\* The rollback rebinds the previous wrapper (bindReclaiming reclaims it when it is still attached).
LibRollback ==
    /\ lpc = "rollback" /\ ~Owed(prev)
    /\ inst' = prev /\ prev' = "none" /\ rb' = TRUE /\ nameRef' = Name(prev)
    /\ lpc' = "bind"
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, si, gate, status, htasks, recon, ghostVars>>

\* The rollback is refused while the SDK owes the previous wrapper a shutdown (RollbackRefused): the failed provider
\* stays installed, in Error.
LibRollbackRefused ==
    /\ lpc = "rollback" /\ Owed(prev)
    /\ prev' = "none" /\ lpc' = "gatedown"
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, si, inst, rb, gate, status, nameRef, htasks, recon, ghostVars>>

\* GateDown (FeatureFlagsLive.scala:905-924, `ensuring`).
LibGateDown ==
    /\ lpc = "gatedown"
    /\ gate' = FALSE /\ lpc' = "recread"
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, si, inst, prev, rb, status, nameRef, htasks, recon, ghostVars>>

\* reconcileRegistration (FeatureFlagsLive.scala:1120-1142): reads the slot in attemptBlocking, OUTSIDE the
\* serialized step, when the API still binds the installed provider ...
LibReconcileRead ==
    /\ lpc = "recread"
    /\ recon' = IF SlotProv = inst THEN SlotState ELSE "none"
    /\ lpc' = "recapply"
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, si, inst, prev, rb, gate, status, nameRef, htasks, ghostVars>>

\* ... and applies the signal it read later, through applySignal (EventBridge.scala:68-70): no re-read.
LibReconcileApply ==
    /\ lpc = "recapply"
    /\ status' = IF recon = "none" THEN status ELSE SM(status, SigOfSlot(recon), gate)
    /\ recon' = "none"
    /\ lpc' = "idle" /\ si' = si + 1 /\ rb' = FALSE
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, inst, prev, gate, nameRef, htasks, ghostVars>>

\* fromAcquireAsync's switch (FeatureFlagsFactories.scala:756-770 -> FeatureFlagsLive.scala:1081-1103): the Switch
\* step renames to the stack's name; no gate.
LibSwitchName ==
    /\ lpc = "idle" /\ Op = "switch_c" /\ inst = "a" /\ ~down["a"]
    /\ nameRef' = "c" /\ lpc' = "switch"
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, si, inst, prev, rb, gate, status, htasks, recon, ghostVars>>

\* ManagedProvider.switchTo (ManagedProvider.scala:106-114) under cycleLock: attach the stack, current := stack,
\* detach the replaced delegate.  Nothing re-reads the slot or re-asserts the status after it.
LibSwitchTo ==
    /\ lpc = "switch" /\ ~down["a"]
    /\ LET old == cur["a"] IN
       dto' = [dto EXCEPT !["c"] = "a", ![old] = "none"]
    /\ cur' = [cur EXCEPT !["a"] = "c"]
    /\ swDone' = TRUE
    /\ lpc' = "idle" /\ si' = si + 1
    /\ UNCHANGED <<sdkVars, laneVars, dtasks, emits, mpq, down, gen, datt, attempt, stl, ecyc, ecap, xshut, xexec, brk,
                   cbq, evals, inst, prev, rb, gate, status, nameRef, htasks, recon, dropB, skipInit, lostW, strag,
                   oldCycW, fatalOf>>

-----------------------------------------------------------------------------
(* The bridge: the library client's handlers on the SDK's handler pool (unordered).                             *)

\* The identity guard runs before the serialized step: applyFor(fromCurrentProvider(details), ...)
\* (EventBridge.scala:197-200, :251); an event whose name is not the current provider's is dropped.
BridgeCheck(h) ==
    /\ h \in htasks /\ h.st = "new"
    /\ htasks' = IF h.name = nameRef THEN (htasks \ {h}) \cup {[h EXCEPT !.st = "adm"]} ELSE htasks \ {h}
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, lpc, si, inst, prev, rb, gate, status, nameRef, recon, ghostVars>>

\* applySdkSignal (EventBridge.scala:88-109), inside the serialized step: a fatal error applies as sent; otherwise
\* the signal the slot's state implies, read now.  The gate drops event signals (ProviderStatusMachine.scala:76).
BridgeApply(h) ==
    /\ h \in htasks /\ h.st = "adm"
    /\ htasks' = htasks \ {h}
    /\ LET sig == IF h.ev.e = "FATAL" THEN "Fatal" ELSE SigOfSlot(SlotState)
       IN status' = SM(status, sig, gate)
    /\ UNCHANGED <<sdkVars, laneVars, wrapVars, lpc, si, inst, prev, rb, gate, nameRef, recon, ghostVars>>

-----------------------------------------------------------------------------

Terminated ==
    /\ Op = "done" /\ Quiet /\ shuts = {} /\ \A w \in W : ecyc[w] = "idle"

Done == Terminated /\ UNCHANGED vars

\* Environment and reactive steps (not fault injections).
EnvNext ==
    \/ \E t \in dtasks : DelegateTask(t)
    \/ \E q \in mpq : MPEnqueue(q)
    \/ \E q \in cbq : CBEnqueue(q)
    \/ \E l \in 1..nl : LaneEmit(l)
    \/ \E t \in etasks : EmitterRun(t)
    \/ \E i \in inits : SdkInitCheck(i)
    \/ \E i \in irun : SdkInitReturnOk(i)
    \/ \E r \in ipub : SdkInitPublish(r)
    \/ \E w \in shuts : SdkShutRun(w)
    \/ \E w \in W : EndCycleTarget(w) \/ EndCycleXDrain(w) \/ EndCycleClose(w) \/ EndCycleDetach(w)
    \/ \E h \in htasks : BridgeCheck(h) \/ BridgeApply(h)

LibNext ==
    \/ LibSwapStart \/ LibBind \/ LibReclaim \/ LibSettleOk \/ LibSettleFail \/ LibRollback \/ LibRollbackRefused
    \/ LibGateDown \/ LibSkipOp
    \/ LibReconcileRead \/ LibReconcileApply \/ LibSwitchName \/ LibSwitchTo

\* Fault injections and the environment's free choices (bounded by MC.tla).
FaultNext ==
    \/ \E d \in EmitBy, e \in EmitEvents : DelegateEmit(d, e)
    \/ \E i \in irun : SdkInitReturnFail(i)
    \/ LibSettleTimeout
    \/ CBEvalFail \/ CBTimeout \/ CBProbeOk

Next == EnvNext \/ LibNext \/ FaultNext \/ Done

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Invariants (modeling-brief.md Sec. 5)                                                                         *)

EvRec == [e : {"READY", "ERROR", "STALE", "FATAL"}, src : {"x", "y", "c", "X", "init"}, n : Nat, g : Nat,
          k : 0..MaxMgr]

TypeOK ==
    /\ slot \in 0..MaxMgr /\ nm \in 0..MaxMgr
    /\ mprov \in [Mgr -> W \cup {"none"}] /\ mst \in [Mgr -> MStates]
    /\ lsn \in [W -> 0..MaxMgr] /\ att \in [W -> BOOLEAN] /\ wl \in {"free", "bind"}
    /\ ipub \subseteq [m : Mgr, old : 0..MaxMgr, w : W, ok : BOOLEAN]
    /\ shuts \subseteq W
    /\ lane \in [Owners -> Lanes] /\ lst \in [Lanes -> {"open", "closed"}] /\ lwait \in [Lanes -> BOOLEAN]
    /\ nl \in 1..MaxLanes /\ \A l \in Lanes : lq[l] \in Seq(EvRec)
    /\ dto \in [Delegates -> W \cup {"X", "none"}] /\ cur \in [W -> Delegates]
    /\ attempt \in [W -> {"none", "armed", "entered", "ok", "err"}] /\ stl \in [W -> BOOLEAN]
    /\ ecyc \in [W -> {"idle", "target", "xdrain", "close", "drain"}]
    /\ brk \in {"closed", "open_ext", "open_fail", "half"}
    /\ status \in Statuses /\ gate \in BOOLEAN

\* I2: an emission writes only a manager of its own wrapper -- never the slot of another provider (Q2).
WritesOnlyOwnManager == \A t \in etasks : (t.o \in W /\ t.m /= 0) => mprov[t.m] = t.o

\* I3 (structural): a task belongs to its lane's owner, and a lane waits on at most one task.
LaneFifo ==
    /\ \A t \in etasks : lowner[t.l] = t.o /\ lwait[t.l]
    /\ \A t1, t2 \in etasks : t1.l = t2.l => t1 = t2

\* I4 (D-2): after switchTo, the replaced delegate never writes the slot over a write of the stack (an inversion of
\* the order the events crossed the switch).
NoStragglerAfterSwitch == ~strag

\* I5 (D-3): switched and quiet, the slot does not hold a non-READY state the replaced delegate left.
SwitchCarriesNoOldState == (swDone /\ Quiet) => ~(slot /= 0 /\ mlast[slot] = "x" /\ mst[slot] /= "READY")

\* I6 (D-1): no event that would change the slot's state is dropped by a closed lane or a stopped executor while its
\* wrapper chain holds the slot.
NoDropWhileBound == ~dropB

\* I7 (D-4): with the breaker's pipeline quiet, the slot is READY exactly when the circuit is closed.
BreakerAgrees == (XKind = "breaker" /\ Quiet) => ((SlotState = "READY") = (brk = "closed"))

\* I8 (D-5): the status is Fatal only for an installed wrapper whose delegate emitted FATAL since its bind.
NoStaleFatal == status = "Fatal" => inst \in fatalOf

\* I9 (D-6): everything quiet, the status is the slot's (Fatal is sticky by design and excluded).
StatusFollowsSlotWhenQuiet == (Quiet /\ status /= "Fatal") => status = StatusOf(SlotState)

\* I10 (D-7): the SDK never skips initialize() of a registration whose wrapper has an armed attempt.
InitNotSkipped == ~skipInit

\* Observation only (brief S7, analysed and benign; enabled in no cfg): no emission's write is lost to a manager no
\* slot holds while its handlers run for the slot.  The re-init's outcome supersedes such a write.
NoLostWrite == ~lostW

\* I12 (D-8): the slot is never written by an event its wrapper's delegate emitted in an earlier cycle.
NoOldCycleWrite == ~oldCycW

\* I13 (Q3): the write lock is held only by a bind, which waits on no lane.
NoLaneWaitUnderWriteLock == wl = "bind" => lpc = "reclaim"

\* I14 (Q1): between ops, the slot's manager registers the installed wrapper.
SlotReflectsBound == (lpc = "idle" /\ irun = {} /\ inits = {}) => SlotProv = inst

=============================================================================
