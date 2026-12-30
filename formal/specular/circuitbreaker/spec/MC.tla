--------------------------------- MODULE MC ---------------------------------
(***************************************************************************)
(* Model checking wrapper for base.tla (modeling-brief.md, 6.1).           *)
(*                                                                         *)
(* It says how the environment behaves and bounds what it may do: turns of *)
(* the delegate's health, its events, answers that do not match its        *)
(* health, interrupted callers, evaluations that outlive their timeout and *)
(* failed initializations.  Each has its own counter, checked and raised   *)
(* in the same step.  Calls, ticks and everything the wrapper does by      *)
(* itself are unbounded.                                                   *)
(*                                                                         *)
(* Epochs, and the failure count of a circuit that is not closed, only     *)
(* grow.  All the code asks of an epoch is whether it is the current one.  *)
(* View keeps just that, for the safety configurations; MCStored uses      *)
(* epoch numbers again, for the liveness ones.                             *)
(***************************************************************************)
EXTENDS base

CONSTANTS
    Healths,         \* what the delegate's health can turn to
    TurnLimit,       \* how often it turns
    EventLimit,      \* events the delegate emits
    TrueEvents,      \* TRUE: it emits its health, once after each turn.  FALSE: any event of EmitKinds at any time
    EmitKinds,
    PollsTell,       \* TRUE: getState() answers with its health.  FALSE: with the SDK's default, READY
    AppErrorLimit,   \* evaluations a healthy delegate answers with an application error
    WaywardLimit,    \* evaluations and getState() calls that do not match its health
    InterruptLimit,  \* callers interrupted
    OrphanLimit,     \* evaluations that go on after their timeout
    InitFailLimit,   \* initialize() calls that throw
    SleepLimit,      \* without Prompt: ticks that find a thread between two of its steps, or Forever for any number
    LaneLimit,       \* no new call starts while the lane holds this many emissions
    CallsPerTick     \* calls that start within one tick, or 0 for any number.  Time could not pass otherwise in a liveness
                     \* configuration with Prompt, where calls that overlap without end leave it no moment

VARIABLES
    fc,              \* the counters
    told             \* the health the delegate last reported by event

mcVars == <<vars, fc, told>>

MCInit ==
    /\ Init
    /\ fc = [turn |-> 0, event |-> 0, appError |-> 0, wayward |-> 0, interrupt |-> 0, goesOn |-> 0, initFail |-> 0,
             sleep |-> 0, burst |-> 0]
    /\ told = "READY"

Count(k, limit) == fc[k] < limit /\ fc' = [fc EXCEPT ![k] = @ + 1]
Free == UNCHANGED fc
Same == UNCHANGED <<fc, told>>

-----------------------------------------------------------------------------
(* What the environment chooses *)

\* The SDK's client does not reach a provider that is NOT_READY or FATAL.
MCProtect(c) ==
    /\ slot \notin {"NOT_READY", "FATAL"} /\ Len(laneQ) < LaneLimit
    /\ Protect(c)
    /\ IF CallsPerTick = 0 THEN Free ELSE Count("burst", CallsPerTick)
    /\ UNCHANGED told

\* A healthy or stale delegate answers well, one in ERROR fails or hangs.  A healthy one may answer with an application
\* error.  Anything else is wayward.
MCEvaluateReturn(c, o) ==
    /\ EvaluateReturn(c, o)
    /\ IF (dst = "ERROR") = (o = "failure") THEN (IF o = "reachable" THEN Count("appError", AppErrorLimit) ELSE Free)
       ELSE Count("wayward", WaywardLimit)
    /\ UNCHANGED told
MCEvaluateTimeout(c, goesOn) ==
    /\ EvaluateTimeout(c, goesOn)
    /\ IF goesOn THEN Count("goesOn", OrphanLimit)
       ELSE IF dst = "ERROR" THEN Free ELSE Count("wayward", WaywardLimit)
    /\ UNCHANGED told
MCEvaluateInterrupted(c) == EvaluateInterrupted(c) /\ Count("interrupt", InterruptLimit) /\ UNCHANGED told
MCOrphanReturn(c) == OrphanReturn(c) /\ Same

MCDoCheckDelegateState(t, a) ==
    /\ DoCheckDelegateState(t, a)
    /\ IF a = (IF PollsTell THEN dst ELSE "READY") THEN Free ELSE Count("wayward", WaywardLimit)
    /\ UNCHANGED told

MCDelegateTurns(h) == DelegateTurns(h) /\ Count("turn", TurnLimit) /\ UNCHANGED told
MCDelegateEmit(e, k) ==
    /\ IF TrueEvents THEN k = dst /\ told # dst ELSE k \in EmitKinds
    /\ DelegateEmit(e, k)
    /\ Count("event", EventLimit)
    /\ told' = k
MCInitDelegateReturn(ok) ==
    InitDelegateReturn(ok) /\ (IF ok THEN Free ELSE Count("initFail", InitFailLimit)) /\ UNCHANGED told
MCInitAgain == InitAgain /\ Same

\* A tick that changes nothing is left out, so that a state in which nothing else can happen counts as a deadlock.
MCTick ==
    /\ Tick(1)
    /\ IF Prompt \/ SleepLimit = Forever \/ (laneQ = << >> /\ \A t \in Threads : Resting(t))
       THEN fc' = [fc EXCEPT !.burst = 0]
       ELSE fc.sleep < SleepLimit /\ fc' = [fc EXCEPT !.burst = 0, !.sleep = @ + 1]
    /\ <<age, stamp, checkAge, callAge, fc>>' # <<age, stamp, checkAge, callAge, fc>>
    /\ UNCHANGED told

-----------------------------------------------------------------------------
(* What the wrapper's threads do by themselves, one name per step for the counterexamples *)

MCCheckDelegateState(t) == CheckDelegateState(t) /\ Same
MCCheckDelegateStateCas(t) == CheckDelegateStateCas(t) /\ Same
MCSignalRead(t) == SignalRead(t) /\ Same
MCSignalCas(t) == SignalCas(t) /\ Same
MCAcquireRead(c) == AcquireRead(c) /\ Same
MCAcquireCas(c) == AcquireCas(c) /\ Same
MCEvaluateStart(c) == EvaluateStart(c) /\ Same
MCRecordRead(c) == RecordRead(c) /\ Same
MCRecordCas(c) == RecordCas(c) /\ Same
MCEmitOwn(c) == EmitOwn(c) /\ Same
MCOnDelegateEvent(e) == OnDelegateEvent(e) /\ Same
MCIsClosed(e) == IsClosed(e) /\ Same
MCForward(e) == Forward(e) /\ Same
MCLaneDeliver == LaneDeliver /\ Same
MCInitBegin == InitBegin /\ Same
MCInitDelegateEnter == InitDelegateEnter /\ Same
MCInitReturn == InitReturn /\ Same
MCStopEnter(s) == StopEnter(s) /\ Same
MCStopLaneClose(s) == StopLaneClose(s) /\ Same
MCStopDrain(s) == StopDrain(s) /\ Same
MCStopDelegateEnter(s) == StopDelegateEnter(s) /\ Same
MCStopDelegateReturn(s) == StopDelegateReturn(s) /\ Same
MCStopSuper(s) == StopSuper(s) /\ Same

MCPollStep(t) ==
    \/ MCCheckDelegateState(t) \/ MCCheckDelegateStateCas(t) \/ MCSignalRead(t) \/ MCSignalCas(t)
    \/ \E a \in Answers : MCDoCheckDelegateState(t, a)
MCCallerStep(c) ==
    \/ MCPollStep(c) \/ MCAcquireRead(c) \/ MCAcquireCas(c) \/ MCEvaluateStart(c)
    \/ \E goesOn \in BOOLEAN : MCEvaluateTimeout(c, goesOn)
    \/ MCRecordRead(c) \/ MCRecordCas(c) \/ MCEmitOwn(c)
MCDelegateReturns(c) == \E o \in {"success", "reachable", "failure"} : MCEvaluateReturn(c, o)
MCCallbackStep(e) == MCOnDelegateEvent(e) \/ MCSignalRead(e) \/ MCSignalCas(e) \/ MCIsClosed(e) \/ MCForward(e)
MCInitStep ==
    \/ MCInitBegin \/ MCInitDelegateEnter \/ MCPollStep(Boot) \/ MCInitReturn
    \/ \E ok \in BOOLEAN : MCInitDelegateReturn(ok)
MCStopStep(s) ==
    \/ MCStopEnter(s) \/ MCStopLaneClose(s) \/ MCStopDrain(s)
    \/ MCStopDelegateEnter(s) \/ MCStopDelegateReturn(s) \/ MCStopSuper(s)
MCDone == Done /\ Same

MCNext ==
    \/ \E c \in Callers :
         \/ MCProtect(c) \/ MCCallerStep(c) \/ MCDelegateReturns(c) \/ MCEvaluateInterrupted(c) \/ MCOrphanReturn(c)
    \/ \E e \in Emitters : MCCallbackStep(e) \/ \E k \in EventKinds : MCDelegateEmit(e, k)
    \/ MCLaneDeliver
    \/ MCInitStep \/ MCInitAgain
    \/ \E s \in Stoppers : MCStopStep(s)
    \/ \E h \in Healths : MCDelegateTurns(h)
    \/ MCTick
    \/ MCDone

MCSpec == MCInit /\ [][MCNext]_mcVars

\* S2.  A delegate that has been healthy all along and has answered every call in time keeps a closed circuit.
HealthyStaysClosed ==
    fc.turn = 0 /\ fc.wayward = 0 /\ fc.goesOn = 0 /\ fc.initFail = 0 /\ fc.event = 0 => st.circuit.kind = "Closed"

-----------------------------------------------------------------------------
(* Safety: what tells two states apart *)

Symmetry == Permutations(Callers) \cup Permutations(Emitters) \cup Permutations(Stoppers)

\* The failure count matters while the circuit is closed.
Failures(s) == IF st.circuit.kind = "Closed" THEN s.failures ELSE 0
\* A permit or a read of an earlier epoch never becomes current again: the epoch only grows.
PermitView(c) == IF permit[c].epoch = st.epoch THEN permit[c].kind ELSE IF permit[c] = NoPermit THEN "none" ELSE "old"
SnapView(t) == IF snap[t] = NoSnap THEN None ELSE IF snap[t].epoch = st.epoch THEN Failures(snap[t]) ELSE None - 1
\* The time a thread read is stored only by a check of the gate, an opening of a closed or half-open circuit, or a probe.
StampView(t) ==
    IF pc[t] = "gateCas" \/ (pc[t] \in {"signalCas", "recordCas", "acquireCas"} /\ snap[t].epoch = st.epoch
                             /\ (st.circuit.kind # "Open" \/ pc[t] = "acquireCas") /\ op[t].kind \in {"none", "Trip"})
    THEN stamp[t] ELSE 0
View == <<st.circuit, Failures(st), age, lock, checkAge, gate, laneVars, lifeVars, pc, op, ev,
          [t \in Movers |-> <<SnapView(t), StampView(t)>>], [c \in Callers |-> PermitView(c)], callAge, result, orphan, dst,
          circuitGhosts, heard, owed, orderGhosts, logGhosts, fc, told>>

-----------------------------------------------------------------------------
(* Liveness *)

\* In place of base's Stored: a new epoch takes the least number that no thread holds.
MCStored(s) ==
    IF s.epoch = st.epoch THEN s
    ELSE LET held == {st.epoch} \cup {permit[c].epoch : c \in Callers} \cup {snap[t].epoch : t \in Movers}
         IN [s EXCEPT !.epoch = CHOOSE n \in 0..Cardinality(held) : n \notin held /\ \A m \in 0..(n - 1) : m \in held,
                      !.failures = IF s.circuit.kind = "Closed" THEN @ ELSE FailureThreshold]

\* Weak fairness per thread: an evaluation runs on its caller's thread (CircuitBreakerProvider.scala:319-341), a callback
\* on a thread of the delegate's emitter pool (EventProvider.java:109), the lane on its own (OrderedEmitter.scala:102),
\* initialize() and shutdown() on their callers'.  That getState(), initialize() and shutdown() of the delegate end is
\* part of those steps.  A delegate in ERROR need not end an evaluation: the timeout does.  Calls keep coming.
\* A thread that waits for emissionLock can be passed again and again by the others: taking a Java monitor needs strong
\* fairness, which a JVM does not promise but provides.  Under Prompt a tick waits for every thread to rest, and gets
\* its turn (SF).  No fairness for what the environment chooses: turns, events, interrupts.
MCFairness ==
    /\ \A c \in Callers : /\ WF_mcVars(MCProtect(c))
                          /\ WF_mcVars(MCCallerStep(c))
                          /\ WF_mcVars(dst # "ERROR" /\ MCDelegateReturns(c))
                          /\ SF_mcVars(MCRecordRead(c))
    /\ \A e \in Emitters : WF_mcVars(MCCallbackStep(e)) /\ SF_mcVars(MCOnDelegateEvent(e))
    /\ WF_mcVars(MCLaneDeliver)
    /\ WF_mcVars(MCInitStep)
    /\ \A s \in Stoppers : WF_mcVars(MCStopStep(s))
    /\ SF_mcVars(MCTick)
LiveSpec == MCSpec /\ MCFairness
=============================================================================
