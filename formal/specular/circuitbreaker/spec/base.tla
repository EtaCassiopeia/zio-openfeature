-------------------------------- MODULE base --------------------------------
(***************************************************************************)
(* CircuitBreakerProvider: the breaker that CircuitBreaker.tla models,     *)
(* with what that model leaves out: durations, the evaluation and its      *)
(* timeout, the poll of the delegate's getState() on the callers' threads, *)
(* the delegate's events, the wrapper's own emissions, emissionLock, the   *)
(* lane up to the status the SDK reports, initialize() and shutdown().     *)
(*                                                                         *)
(* CircuitBreaker.tla is kept unchanged beside this module.  What an       *)
(* operation makes of a state (RecordNext, TripNext, ResetNext,            *)
(* ToHalfOpenNext) is its own, and every read and compareAndSet is a step  *)
(* here as there; RefinesCircuitBreaker.tla checks that each step of this  *)
(* module is a step of that one, or none.                                  *)
(*                                                                         *)
(* Time is a number of ticks since each moment the code stores.  The       *)
(* breaker's deadlines use the Ticker and the evaluation timeout ZIO's     *)
(* clock (CBP:352-360); both run at one rate here.                         *)
(*                                                                         *)
(* Line references:                                                        *)
(*   CB   extras/src/main/scala/zio/openfeature/extras/CircuitBreaker.scala*)
(*   CBP  .../extras/CircuitBreakerProvider.scala                          *)
(*   DC   .../extras/DelegateEventChannel.scala                            *)
(*   OE   core/src/main/scala/zio/openfeature/internal/OrderedEmitter.scala*)
(*   PSA  core/src/main/scala/dev/openfeature/sdk/ProviderStateAccess.scala*)
(*   EP   OpenFeature Java SDK 1.23.0, dev/openfeature/sdk/EventProvider   *)
(*   SM   the same, FeatureProviderStateManager                            *)
(*                                                                         *)
(* Assumed, not modelled: the lane delivers what it accepted, one emission *)
(* at a time in the order of enqueue (formal/lane's SlotOrderFollowsReceipt*)
(* and NoDrop); ZIO's raceFirst keeps the first result and drops the other.*)
(***************************************************************************)
EXTENDS Integers, Sequences, FiniteSets, TLC

CONSTANTS
    Callers,           \* threads that evaluate a flag, one call after another
    Emitters,          \* threads of the delegate's emitter pool, each with one callback at a time
    Stoppers,          \* threads that call shutdown() on the wrapper, once each
    NoOne,             \* no thread
    FailureThreshold,  \* config.failureThreshold
    HalfOpenMaxCalls,  \* config.halfOpenMaxCalls
    StalePolicy,       \* config.stalePolicy: "Open", "HalfOpen" or "Ignore"
    ResetTicks,        \* config.resetTimeout, in ticks, or Forever
    EvalTicks,         \* config.evaluationTimeout
    ProbeTicks,        \* evaluationTimeout + ProbeTimeoutMargin (CBP:102)
    IntervalTicks,     \* config.stateCheckInterval; 0 polls before every call
    Prompt,            \* TRUE: time stands still while a thread is between two of its steps
    StartInitialized,  \* TRUE: initialize() has returned before the behaviour starts
    TrackOrder         \* TRUE: number the delegate's emissions, for ReemitInReceivedOrder

None == -1
Forever == 1000                             \* a duration that never passes (Duration.Infinity)
Boot == "init"                              \* the thread that calls initialize()
Movers == Callers \cup Emitters \cup {Boot} \* the threads that may move the circuit
Threads == Movers \cup Stoppers

Passed(a, limit) == limit # Forever /\ a >= limit
\* An age stops at the deadline it is compared with.
Aged(a, n, limit) == IF limit = Forever THEN 0 ELSE IF a + n >= limit THEN limit ELSE a + n
Longest == LET limits == {ResetTicks, ProbeTicks, IntervalTicks} \ {Forever}
           IN IF limits = {} THEN Forever ELSE CHOOSE x \in limits : \A y \in limits : y <= x

\* The supplied model, for its constant operators only.  Its variables get dummies here and their meaning in
\* RefinesCircuitBreaker.tla.
Breaker == INSTANCE CircuitBreaker WITH
    Signals <- {}, MaxCalls <- 0, MaxDeaths <- 0, MaxSignals <- 0,
    st <- 0, resetElapsed <- 0, probeElapsed <- 0, permit <- 0, calls <- 0, deaths <- 0, signals <- 0, generation <- 0,
    probesInFlight <- 0, staleOutcomesApplied <- 0, staleAllowed <- 0, pc <- 0, snap <- 0, outcome <- 0, sigSnap <- 0,
    op <- 0

NoSnap == Breaker!NoSnap
NoOp == Breaker!NoOp
Permit(kind, epoch) == [kind |-> kind, epoch |-> epoch]
NoPermit == Permit("none", None)
\* `by`: "answer", "timeout" or "interrupt".
Result(outcome, by) == [outcome |-> outcome, by |-> by]
NoResult == Result("none", "none")
\* `id` tells the delegate's emissions apart when TrackOrder is on.  The breaker's own have 0.
Event(kind, id) == [kind |-> kind, id |-> id]
NoEvent == Event("none", 0)
EventKinds == {"READY", "STALE", "ERROR", "CONFIG"}

\* onDelegateEvent's operation for an event (CBP:205-218).
EventOp(kind) ==
    CASE kind = "ERROR" -> Breaker!Op("Trip", "External", FALSE, {})
      [] kind = "READY" -> Breaker!Op("Reset", "none", FALSE, {"External", "Polled"})
      [] kind = "STALE" /\ StalePolicy = "Open" -> Breaker!Op("Trip", "External", TRUE, {})
      [] kind = "STALE" /\ StalePolicy = "HalfOpen" -> Breaker!Op("ToHalfOpen", "none", FALSE, {})
      [] OTHER -> NoOp

\* doCheckDelegateState's operation for an answer of getState() (CBP:462-473).  FATAL is as ERROR; "THROWS" is an
\* exception; "OTHER" is NOT_READY or null.
Answers == {"READY", "STALE", "ERROR", "THROWS", "OTHER"}
PollOp(answer) ==
    CASE answer \in {"ERROR", "THROWS"} -> Breaker!Op("Trip", "Polled", FALSE, {})
      [] answer = "READY" -> Breaker!Op("Reset", "none", FALSE, {"Polled"})
      [] answer = "STALE" /\ StalePolicy = "Open" -> Breaker!Op("Trip", "Polled", TRUE, {})
      [] answer = "STALE" /\ StalePolicy = "HalfOpen" -> Breaker!Op("ToHalfOpen", "none", FALSE, {})
      [] OTHER -> NoOp

VARIABLES
    \* the breaker
    st,             \* stateRef (CB:135): circuit, failures and epoch, as in CircuitBreaker.tla
    age,            \* ticks since the time in the circuit: sinceNanos when open, probeStartNanos while probing
    \* the wrapper
    lock,           \* the thread inside emissionLock (CBP:201), or NoOne
    checkAge,       \* ticks since lastStateCheckAt (CBP:444); None: never checked
    attached,       \* the wrapper holds the delegate's event channel (DC:22)
    shutdownRan,    \* CBP:250
    laneOpen,       \* the lane takes emissions (OE:97-106)
    laneQ,          \* emissions the lane has taken and not delivered
    \* the threads
    pc,
    snap,           \* the state a thread read, for its compareAndSet
    stamp,          \* ticks since the thread read the ticker for the time it will store
    gate,           \* lastStateCheckAt is still what the thread read
    op,             \* the trip or reset the thread is making
    ev,             \* the event the thread has for the lane
    permit,         \* what the caller's evaluation was admitted under
    callAge,        \* ticks since that evaluation started
    result,         \* its outcome, and what produced it
    orphan,         \* callers whose timed-out evaluation is still running in the delegate
    \* the delegate and the SDK
    dst,            \* the delegate's health: "READY", "STALE" or "ERROR"
    dinit, dshut,   \* its initialize() and shutdown(): "none", "running" or "done"
    slot,           \* the status the SDK reports for the wrapper (SM:12)
    \* ghosts: the circuit
    probes,         \* the probes in the half-open slot
    staleAllowed,   \* a stale trip opened this circuit, and no worse trip has landed since
    outdated,       \* callers whose permit is of an earlier circuit
    lateOutcome,    \* an outcome changed the state when its permit was outdated
    interruptCounted,  \* an interrupted call changed the state as a failure of the delegate
    liveTaken,      \* a probe's slot was taken over while its call had still to be recorded
    openedBy,       \* what opened the circuit: "failures", "event", "poll" or "init"; "none" when it is not open
    \* ghosts: the emissions
    heard,          \* the last event a callback of the delegate brought
    owed,           \* openings by failures and closings by a probe, less the emissions made for them
    decided,        \* threads with an emission decided and not yet in the lane, in the order of the decisions
    disorder,       \* an emission entered the lane before one that was decided earlier
    emitted, ended, before, sent,  \* with TrackOrder: emissions so far; those whose callback has returned; pairs of one
                    \* whose callback had returned when the other's took the lock; those delivered, in order
    sentLate,       \* an emission was delivered after a shutdown() call had returned
    initLate        \* the delegate's initialize() was called after its shutdown() had ended

breakerVars   == <<st, age>>
readVars      == <<snap, stamp>>
gateVars      == <<checkAge, gate>>
callVars      == <<permit, callAge, result, orphan>>
laneVars      == <<laneOpen, laneQ, slot>>
lifeVars      == <<attached, shutdownRan, dinit, dshut, initLate>>
circuitGhosts == <<probes, staleAllowed, outdated, lateOutcome, interruptCounted, liveTaken, openedBy>>
orderGhosts   == <<decided, disorder>>
logGhosts     == <<emitted, ended, before, sent, sentLate>>
vars == <<breakerVars, lock, gateVars, laneVars, lifeVars, pc, readVars, op, ev, callVars, dst,
          circuitGhosts, heard, owed, orderGhosts, logGhosts>>

Init ==
    /\ st = Breaker!Init0 /\ age = 0
    /\ lock = NoOne
    /\ checkAge = IF StartInitialized THEN 0 ELSE None      \* initialize() ends with a poll (CBP:232)
    /\ gate = [t \in Callers \cup {Boot} |-> FALSE]
    /\ attached = StartInitialized /\ shutdownRan = FALSE
    /\ laneOpen = TRUE /\ laneQ = << >>
    /\ slot = IF StartInitialized THEN "READY" ELSE "NOT_READY"
    /\ pc = [t \in Threads |-> IF t = Boot THEN (IF StartInitialized THEN "ready" ELSE "new")
                               ELSE IF t \in Stoppers THEN "new" ELSE "idle"]
    /\ snap = [t \in Movers |-> NoSnap] /\ stamp = [t \in Movers |-> 0]
    /\ op = [t \in Movers |-> NoOp]
    /\ ev = [t \in Callers \cup Emitters |-> NoEvent]
    /\ permit = [c \in Callers |-> NoPermit] /\ callAge = [c \in Callers |-> 0]
    /\ result = [c \in Callers |-> NoResult] /\ orphan = {}
    /\ dst = "READY" /\ dinit = (IF StartInitialized THEN "done" ELSE "none") /\ dshut = "none"
    /\ probes = 0 /\ staleAllowed = FALSE /\ outdated = {} /\ lateOutcome = FALSE
    /\ interruptCounted = FALSE /\ liveTaken = FALSE /\ openedBy = "none"
    /\ heard = "none" /\ owed = [k \in {"READY", "STALE"} |-> 0] /\ decided = << >> /\ disorder = FALSE
    /\ emitted = 0 /\ ended = {} /\ before = {} /\ sent = << >> /\ sentLate = FALSE /\ initLate = FALSE

Goto(t, label) == pc' = [pc EXCEPT ![t] = label]

-----------------------------------------------------------------------------
(* compareAndSet on stateRef *)

\* What a compareAndSet that succeeds leaves in stateRef.  The liveness configurations replace this with MC.tla's
\* MCStored, which uses an epoch number again once no thread holds it.
Stored(s) == s

\* The compareAndSet succeeds.  It compares values, as CircuitBreaker.tla does; the code compares references.  They
\* differ only when the closed failure count has left the value that was read and come back to it, and then the code
\* reads again and decides the same.
Wins(t) == st = snap[t]

Remember(t) == snap' = [snap EXCEPT ![t] = st] /\ stamp' = [stamp EXCEPT ![t] = 0]
Forget(t) == snap' = [snap EXCEPT ![t] = NoSnap] /\ stamp' = [stamp EXCEPT ![t] = 0]

\* The age of the time in a circuit that t writes.  An open circuit that stays open keeps its sinceNanos (CB:313,
\* :315).  Otherwise it is the time t read before its compareAndSet (CB:160, :290, :318).
NewAge(t, c) ==
    IF c.kind = "Open" THEN (IF st.circuit.kind = "Open" THEN age ELSE Aged(stamp[t], 0, ResetTicks))
    ELSE IF c.probing THEN Aged(stamp[t], 0, ProbeTicks)
    ELSE 0

\* Every permit handed out so far is of an earlier circuit once the circuit has moved.
Outdate(moved) == outdated' = IF moved THEN {c \in Callers : permit[c] # NoPermit} ELSE outdated

-----------------------------------------------------------------------------
(* The lane, as the wrapper uses it *)

\* lane.enqueue (CBP:219, :478, :481).  Once the lane is closed it does nothing (OE:47-59).
Enqueue(t) ==
    /\ laneQ' = IF laneOpen THEN Append(laneQ, ev[t]) ELSE laneQ
    /\ disorder' = (disorder \/ Head(decided) # t)
    /\ decided' = SelectSeq(decided, LAMBDA u : u # t)

StopReturned(s) == pc[s] \in {"returned", "skipped"}

\* The lane's thread emits on the wrapper and waits until the SDK has applied it (OE:111-113): the status follows the
\* event (SM:54-66).
LaneDeliver ==
    /\ laneQ # << >>
    /\ LET x == Head(laneQ) IN
       /\ slot' = IF x.kind = "CONFIG" THEN slot ELSE x.kind
       /\ sent' = IF x.id = 0 THEN sent ELSE Append(sent, x.id)
    /\ laneQ' = Tail(laneQ)
    /\ sentLate' = (sentLate \/ \E s \in Stoppers : StopReturned(s))
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneOpen, lifeVars, pc, readVars, op, ev, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, emitted, ended, before>>

-----------------------------------------------------------------------------
(* The poll of the delegate's state (CBP:448-473), before an evaluation and at the end of initialize() *)

PollEnd(t) == IF t = Boot THEN "initOk" ELSE "acquire"

\* protect (CBP:319-320).  When no poll can ever fall due, the read of the gate is left out: it changes nothing.
Protect(c) ==
    /\ pc[c] = "idle"
    /\ Goto(c, IF IntervalTicks = 0 THEN "getState"
               ELSE IF IntervalTicks = Forever /\ checkAge # None THEN "acquire" ELSE "gate")
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, readVars, op, ev, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* checkDelegateState reads lastStateCheckAt and the ticker (CBP:452-454).
CheckDelegateState(t) ==
    /\ pc[t] = "gate"
    /\ IF IntervalTicks = 0 THEN Goto(t, "getState") /\ UNCHANGED <<gate, stamp>>
       ELSE IF checkAge = None \/ Passed(checkAge, IntervalTicks)
       THEN Goto(t, "gateCas") /\ gate' = [gate EXCEPT ![t] = TRUE] /\ stamp' = [stamp EXCEPT ![t] = 0]
       ELSE Goto(t, PollEnd(t)) /\ UNCHANGED <<gate, stamp>>
    /\ UNCHANGED <<breakerVars, lock, checkAge, laneVars, lifeVars, snap, op, ev, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* lastStateCheckAt.compareAndSet (CBP:454): the winner polls, a loser goes on without.
CheckDelegateStateCas(t) ==
    /\ pc[t] = "gateCas"
    /\ IF gate[t]
       THEN /\ checkAge' = Aged(stamp[t], 0, IntervalTicks)
            /\ gate' = [u \in DOMAIN gate |-> FALSE]
            /\ Goto(t, "getState")
       ELSE /\ Goto(t, PollEnd(t))
            /\ UNCHANGED <<checkAge, gate>>
    /\ stamp' = [stamp EXCEPT ![t] = 0]
    /\ UNCHANGED <<breakerVars, lock, laneVars, lifeVars, snap, op, ev, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* underlying.getState answers, or throws (CBP:439, :463).  What the answer calls for comes later, step by step.
DoCheckDelegateState(t, answer) ==
    /\ pc[t] = "getState"
    /\ op' = [op EXCEPT ![t] = PollOp(answer)]
    /\ Goto(t, IF PollOp(answer) = NoOp THEN PollEnd(t) ELSE "signal")
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, readVars, ev, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

-----------------------------------------------------------------------------
(* trip, reset, resetIfOpenedBy and transitionToHalfOpen (CB:307-360), by a poll, an event or a failed initialize() *)

\* Where the thread goes once its operation is done.
AfterSignal(t) ==
    IF t \in Callers THEN "acquire"
    ELSE IF t = Boot THEN (IF op[t].reason = "External" THEN "initFailed" ELSE "initOk")
    ELSE IF ev[t].kind = "READY" THEN "isClosed" ELSE "forward"

SignalDone(t) ==
    /\ Goto(t, AfterSignal(t))
    /\ op' = [op EXCEPT ![t] = NoOp]
    /\ decided' = IF AfterSignal(t) = "forward" THEN Append(decided, t) ELSE decided

\* The read (CB:310, :334, :350).  An operation that has nothing to change returns.
SignalRead(t) ==
    /\ pc[t] = "signal"
    /\ IF Breaker!SignalNext(op[t], st).circuit = st.circuit
       THEN /\ SignalDone(t)
            /\ staleAllowed' = IF op[t].kind = "Trip" THEN staleAllowed /\ op[t].stale ELSE staleAllowed
            /\ UNCHANGED readVars
       ELSE /\ Remember(t)
            /\ Goto(t, "signalCas")
            /\ UNCHANGED <<op, decided, staleAllowed>>
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, ev, callVars, dst, probes, outdated, lateOutcome,
                   interruptCounted, liveTaken, openedBy, heard, owed, disorder, logGhosts>>

\* The compareAndSet (CB:313, :315, :318, :337, :353).  When it fails the operation starts again.
SignalCas(t) ==
    /\ pc[t] = "signalCas"
    /\ Forget(t)
    /\ IF Wins(t)
       THEN LET s == Breaker!SignalNext(op[t], st)
                by == IF t = Boot /\ op[t].reason = "External" THEN "init" ELSE IF t \in Emitters THEN "event" ELSE "poll"
            IN /\ st' = Stored(s)
               /\ age' = NewAge(t, s.circuit)
               /\ SignalDone(t)
               /\ probes' = 0
               /\ staleAllowed' =
                    (op[t].kind = "Trip" /\ IF st.circuit.kind = "Open" THEN staleAllowed /\ op[t].stale ELSE op[t].stale)
               /\ openedBy' = IF s.circuit.kind = "Open" THEN by ELSE "none"
               /\ Outdate(TRUE)
       ELSE /\ Goto(t, "signal")
            /\ UNCHANGED <<breakerVars, op, decided, probes, staleAllowed, openedBy, outdated>>
    /\ UNCHANGED <<lock, gateVars, laneVars, lifeVars, ev, callVars, dst, lateOutcome, interruptCounted, liveTaken,
                   heard, owed, disorder, logGhosts>>

-----------------------------------------------------------------------------
(* acquire (CB:152-181) *)

\* probeFrom: the success count a probe starts from, or None when this circuit admits no probe now.
ProbeFrom(c) ==
    IF c.kind = "Open" THEN (IF Passed(age, ResetTicks) THEN 0 ELSE None)
    ELSE IF ~c.probing THEN c.successes
    ELSE IF Passed(age, ProbeTicks) THEN c.successes
    ELSE None

\* The read (CB:153).  A closed circuit admits on it (CB:155); one that admits a probe goes to the compareAndSet;
\* any other rejects the call (CBP:324-339).
AcquireRead(c) ==
    /\ pc[c] = "acquire"
    /\ IF st.circuit.kind = "Closed"
       THEN /\ permit' = [permit EXCEPT ![c] = Permit("call", st.epoch)]
            /\ Goto(c, "evaluate")
            /\ UNCHANGED readVars
       ELSE /\ IF ProbeFrom(st.circuit) = None THEN Goto(c, "idle") /\ UNCHANGED readVars
               ELSE Goto(c, "acquireCas") /\ Remember(c)
            /\ UNCHANGED permit
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, op, ev, callAge, result, orphan, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* The compareAndSet that takes the slot (CB:161).  A caller that loses it decides again (CB:164).
AcquireCas(c) ==
    /\ pc[c] = "acquireCas"
    /\ Forget(c)
    /\ IF Wins(c)
       THEN LET probe == Breaker!HalfOpen(ProbeFrom(st.circuit), TRUE)
                occupied == st.circuit.probing
            IN /\ st' = Stored(Breaker!Transition(st, probe, st.failures))
               /\ age' = NewAge(c, probe)
               /\ permit' = [permit EXCEPT ![c] = Permit("probe", st'.epoch)]
               /\ Goto(c, "evaluate")
               /\ probes' = IF occupied /\ Passed(age, ProbeTicks) THEN probes ELSE probes + 1
               /\ liveTaken' = (liveTaken \/ (occupied /\ \E d \in Callers : permit[d] = Permit("probe", st.epoch)))
               /\ staleAllowed' = FALSE /\ openedBy' = "none"
               /\ Outdate(TRUE)
       ELSE /\ Goto(c, "acquire")
            /\ UNCHANGED <<breakerVars, permit, probes, liveTaken, staleAllowed, openedBy, outdated>>
    /\ UNCHANGED <<lock, gateVars, laneVars, lifeVars, op, ev, callAge, result, orphan, dst, lateOutcome,
                   interruptCounted, heard, owed, orderGhosts, logGhosts>>

-----------------------------------------------------------------------------
(* The evaluation (CBP:345-397) *)

\* The delegate's get*Evaluation is called, and the timeout starts with it (CBP:352-366).
EvaluateStart(c) ==
    /\ pc[c] = "evaluate"
    /\ Goto(c, "evaluating")
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, readVars, op, ev, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

EvaluateEnds(c, r) ==
    /\ pc[c] = "evaluating"
    /\ Goto(c, "record")
    /\ result' = [result EXCEPT ![c] = r]
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, readVars, op, ev, permit, callAge, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* The delegate answers, with a value ("success"), an application error ("reachable") or any other error ("failure"),
\* returned or thrown (CBP:371-376, :401-427), before the timeout has.
EvaluateReturn(c, outcome) == EvaluateEnds(c, Result(outcome, "answer")) /\ UNCHANGED orphan

\* The timeout comes first (CBP:358-359).  The delegate is interrupted and may go on regardless (goesOn).
EvaluateTimeout(c, goesOn) ==
    /\ Passed(callAge[c], EvalTicks)
    /\ EvaluateEnds(c, Result("failure", "timeout"))
    /\ goesOn => c \notin orphan
    /\ orphan' = IF goesOn THEN orphan \cup {c} ELSE orphan

\* The caller's thread is interrupted while it waits in runtime.unsafe.run (CBP:366): the InterruptedException goes the
\* way of every other Throwable (CBP:391-396).
EvaluateInterrupted(c) == EvaluateEnds(c, Result("failure", "interrupt")) /\ UNCHANGED orphan

\* The delegate ends an evaluation that had timed out.  The race is over, so no one records this.
OrphanReturn(c) ==
    /\ c \in orphan
    /\ orphan' = orphan \ {c}
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, pc, readVars, op, ev, permit, callAge, result, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* Success and failure are recorded under emissionLock (CBP:372, :375, :392), a reachable answer without (CBP:373, :383).
Locks(c) == result[c].outcome # "reachable"

\* The call has been recorded: its permit is spent.
Spend(c) ==
    /\ permit' = [permit EXCEPT ![c] = NoPermit]
    /\ result' = [result EXCEPT ![c] = NoResult]
    /\ callAge' = [callAge EXCEPT ![c] = 0]

\* recordSuccess, recordReachable or recordFailure reads stateRef, checks the permit (CB:191-194) and decides
\* (CB:207-298).  Taking the lock is part of this step: nothing happens between the two that another thread could see.
RecordRead(c) ==
    /\ pc[c] = "record"
    /\ Locks(c) => lock \in {NoOne, c}
    /\ IF permit[c].epoch = st.epoch /\ Breaker!RecordNext(result[c].outcome, st) # st
       THEN /\ Remember(c)
            /\ lock' = IF Locks(c) THEN c ELSE lock
            /\ Goto(c, "recordCas")
            /\ UNCHANGED <<permit, result, callAge, outdated>>
       ELSE /\ Spend(c) /\ outdated' = outdated \ {c}
            /\ lock' = IF lock = c THEN NoOne ELSE lock
            /\ Goto(c, "idle")
            /\ UNCHANGED readVars
    /\ UNCHANGED <<breakerVars, gateVars, laneVars, lifeVars, op, ev, orphan, dst, probes, staleAllowed, lateOutcome,
                   interruptCounted, liveTaken, openedBy, heard, owed, orderGhosts, logGhosts>>

\* The compareAndSet (CB:217, :222, :225, :254, :258, :285, :288).  It reports an opening (didOpen, CB:292) or a closing
\* (didClose, CB:223), which the caller then announces under the same lock.
RecordCas(c) ==
    /\ pc[c] = "recordCas"
    /\ Forget(c)
    /\ IF Wins(c)
       THEN LET s == Breaker!RecordNext(result[c].outcome, st)
                moved == s.circuit # st.circuit
                says == IF s.circuit.kind = "Open" THEN "STALE"
                        ELSE IF moved /\ s.circuit.kind = "Closed" THEN "READY"
                        ELSE "none"
            IN /\ st' = Stored(s)
               /\ age' = NewAge(c, s.circuit)
               /\ Spend(c)
               /\ outdated' = IF moved THEN {d \in Callers \ {c} : permit[d] # NoPermit} ELSE outdated \ {c}
               /\ lateOutcome' = (lateOutcome \/ c \in outdated)
               /\ interruptCounted' = (interruptCounted \/ result[c] = Result("failure", "interrupt"))
               /\ probes' = 0 /\ staleAllowed' = FALSE
               /\ openedBy' = IF s.circuit.kind = "Open" THEN "failures" ELSE "none"
               /\ IF says = "none"
                  THEN /\ Goto(c, "idle")
                       /\ lock' = IF lock = c THEN NoOne ELSE lock
                       /\ UNCHANGED <<ev, decided, owed>>
                  ELSE /\ Goto(c, "emit")
                       /\ ev' = [ev EXCEPT ![c] = Event(says, 0)]
                       /\ decided' = Append(decided, c)
                       /\ owed' = [owed EXCEPT ![says] = @ + 1]
                       /\ UNCHANGED lock
       ELSE /\ Goto(c, "record")
            /\ UNCHANGED <<breakerVars, lock, ev, permit, result, callAge, outdated, lateOutcome, interruptCounted, probes,
                           staleAllowed, openedBy, decided, owed>>
    /\ UNCHANGED <<gateVars, laneVars, lifeVars, op, orphan, dst, liveTaken, heard, disorder, logGhosts>>

\* emitReady or emitStale (CBP:477-481), and the end of the synchronized block.
EmitOwn(c) ==
    /\ pc[c] = "emit"
    /\ Enqueue(c)
    /\ owed' = [owed EXCEPT ![ev[c].kind] = @ - 1]
    /\ ev' = [ev EXCEPT ![c] = NoEvent]
    /\ lock' = NoOne
    /\ Goto(c, "idle")
    /\ UNCHANGED <<breakerVars, gateVars, laneOpen, slot, lifeVars, readVars, op, callVars, dst, circuitGhosts, heard,
                   logGhosts>>

-----------------------------------------------------------------------------
(* The delegate's events (CBP:203-220) *)

\* emit() on the delegate.  The SDK reads the attachment here (EP:99) and runs the callback on its pool at any later
\* time (EP:109-117), also when the channel has been detached meanwhile.  While detached, emit() does nothing (EP:101).
DelegateEmit(e, kind) ==
    /\ pc[e] = "idle"
    /\ attached
    /\ Goto(e, "received")
    /\ emitted' = IF TrackOrder THEN emitted + 1 ELSE 0
    /\ ev' = [ev EXCEPT ![e] = Event(kind, emitted')]
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, readVars, op, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, ended, before, sent, sentLate>>

\* onDelegateEvent takes emissionLock and picks the breaker's operation (CBP:204-218).
OnDelegateEvent(e) ==
    /\ pc[e] = "received"
    /\ lock = NoOne
    /\ lock' = e
    /\ heard' = ev[e].kind
    /\ before' = IF TrackOrder THEN before \cup {<<d, ev[e].id>> : d \in ended} ELSE before
    /\ op' = [op EXCEPT ![e] = EventOp(ev[e].kind)]
    /\ IF EventOp(ev[e].kind) = NoOp THEN Goto(e, "forward") /\ decided' = Append(decided, e)
       ELSE Goto(e, "signal") /\ UNCHANGED decided
    /\ UNCHANGED <<breakerVars, gateVars, laneVars, lifeVars, readVars, ev, callVars, dst, circuitGhosts, owed, disorder,
                   emitted, ended, sent, sentLate>>

\* The callback returns.
CallbackEnd(e) ==
    /\ Goto(e, "idle")
    /\ ev' = [ev EXCEPT ![e] = NoEvent]
    /\ ended' = IF TrackOrder THEN ended \cup {ev[e].id} ELSE ended
    /\ lock' = NoOne

\* breaker.isClosed, read again after reset() (CBP:209).  A READY that finds the circuit not closed is held for good.
IsClosed(e) ==
    /\ pc[e] = "isClosed"
    /\ IF st.circuit.kind = "Closed"
       THEN Goto(e, "forward") /\ decided' = Append(decided, e) /\ UNCHANGED <<ev, ended, lock>>
       ELSE CallbackEnd(e) /\ UNCHANGED decided
    /\ UNCHANGED <<breakerVars, gateVars, laneVars, lifeVars, readVars, op, callVars, dst, circuitGhosts, heard, owed,
                   disorder, emitted, before, sent, sentLate>>

\* lane.enqueue (CBP:219), and the end of the synchronized block.
Forward(e) ==
    /\ pc[e] = "forward"
    /\ Enqueue(e)
    /\ CallbackEnd(e)
    /\ UNCHANGED <<breakerVars, gateVars, laneOpen, slot, lifeVars, readVars, op, callVars, dst, circuitGhosts, heard, owed,
                   emitted, before, sent, sentLate>>

-----------------------------------------------------------------------------
(* initialize() (CBP:222-240), as the SDK calls it (SM:25-45) *)

\* Refused once shutdown() has run, else the delegate's channel is taken: one step under lifecycleLock (CBP:226-229).
\* The refusal is a FatalError, which the SDK reports as FATAL (SM:33-34).
InitBegin ==
    /\ pc[Boot] = "new"
    /\ IF shutdownRan THEN Goto(Boot, "refused") /\ slot' = "FATAL" /\ UNCHANGED attached
       ELSE Goto(Boot, "call") /\ attached' = TRUE /\ UNCHANGED slot
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneOpen, laneQ, shutdownRan, dinit, dshut, initLate, readVars, op, ev,
                   callVars, dst, circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* underlying.initialize(...) is called (CBP:231), outside the lock ...
InitDelegateEnter ==
    /\ pc[Boot] = "call"
    /\ dinit' = "running"
    /\ initLate' = (initLate \/ dshut = "done")
    /\ Goto(Boot, "initializing")
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, attached, shutdownRan, dshut, readVars, op, ev, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* ... and returns, to the poll (CBP:232), or throws an Exception, which trips the breaker (CBP:236-238).
InitDelegateReturn(ok) ==
    /\ pc[Boot] = "initializing"
    /\ dinit' = "done"
    /\ Goto(Boot, IF ok THEN "gate" ELSE "signal")
    /\ op' = IF ok THEN op ELSE [op EXCEPT ![Boot] = Breaker!Op("Trip", "External", FALSE, {})]
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, attached, shutdownRan, dshut, initLate, readVars, ev, callVars,
                   dst, circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* The SDK records READY or ERROR when initialize() has returned or thrown (SM:31, :36, :41), whatever events said.
\* An event delivered before that is overwritten.  That happens with setProvider, which initializes on a thread of its
\* own.  setProviderAndWait holds the API's write lock meanwhile, and an emission waits for it (EP:112).
InitReturn ==
    /\ pc[Boot] \in {"initOk", "initFailed"}
    /\ slot' = IF pc[Boot] = "initOk" THEN "READY" ELSE "ERROR"
    /\ Goto(Boot, IF pc[Boot] = "initOk" THEN "ready" ELSE "failed")
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneOpen, laneQ, lifeVars, readVars, op, ev, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

\* The library's registry initializes the same provider again when its slot is in ERROR (PSA:52-53).
InitAgain ==
    /\ pc[Boot] = "failed" /\ slot = "ERROR"
    /\ Goto(Boot, "new")
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, readVars, op, ev, callVars, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

-----------------------------------------------------------------------------
(* shutdown() (CBP:256-261) *)

StopRest == <<breakerVars, lock, gateVars, slot, readVars, op, ev, callVars, dst, circuitGhosts, heard, owed, orderGhosts,
              logGhosts>>

\* Under lifecycleLock the first call sets shutdownRan and detaches the delegate's channel (CBP:257, DC:36-42).  Any
\* later call returns at once, whatever the first is still doing.
StopEnter(s) ==
    /\ pc[s] = "new"
    /\ IF shutdownRan THEN Goto(s, "skipped") /\ UNCHANGED <<shutdownRan, attached>>
       ELSE Goto(s, "close") /\ shutdownRan' = TRUE /\ attached' = FALSE
    /\ UNCHANGED <<laneOpen, laneQ, dinit, dshut, initLate, StopRest>>

\* lane.close() (CBP:258): the lane takes nothing more (OE:78-84) ...
StopLaneClose(s) ==
    /\ pc[s] = "close"
    /\ laneOpen' = FALSE
    /\ Goto(s, "drain")
    /\ UNCHANGED <<laneQ, lifeVars, StopRest>>

\* ... and close() waits until it has delivered what it had taken (OE:85-94, 3 s at most; formal/lane's NoDrop).
StopDrain(s) ==
    /\ pc[s] = "drain"
    /\ laneQ = << >>
    /\ Goto(s, "delegate")
    /\ UNCHANGED <<laneOpen, laneQ, lifeVars, StopRest>>

\* underlying.shutdown() is called (CBP:259) ...
StopDelegateEnter(s) ==
    /\ pc[s] = "delegate"
    /\ dshut' = "running"
    /\ Goto(s, "stopping")
    /\ UNCHANGED <<laneOpen, laneQ, attached, shutdownRan, dinit, initLate, StopRest>>

\* ... and returns or throws, after any time.
StopDelegateReturn(s) ==
    /\ pc[s] = "stopping"
    /\ dshut' = "done"
    /\ Goto(s, "super")
    /\ UNCHANGED <<laneOpen, laneQ, attached, shutdownRan, dinit, initLate, StopRest>>

\* super.shutdown() (CBP:260, EP:78-89) stops the wrapper's own emitter, which has nothing left; the call returns.
StopSuper(s) ==
    /\ pc[s] = "super"
    /\ Goto(s, "returned")
    /\ UNCHANGED <<laneOpen, laneQ, lifeVars, StopRest>>

-----------------------------------------------------------------------------
(* The delegate's health, and time *)

DelegateTurns(health) ==
    /\ dst # health
    /\ dst' = health
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, pc, readVars, op, ev, callVars, circuitGhosts, heard, owed,
                   orderGhosts, logGhosts>>

\* A thread that is not in the middle of its steps: it is idle or done, or the delegate has it and may take its time.
Resting(t) ==
    IF t \in Callers THEN pc[t] = "idle" \/ (pc[t] = "evaluating" /\ ~Passed(callAge[t], EvalTicks))
    ELSE pc[t] \in {"idle", "new", "initializing", "ready", "failed", "refused", "stopping", "returned", "skipped"}

\* n ticks pass, for every age.
Tick(n) ==
    /\ Prompt => laneQ = << >> /\ \A t \in Threads : Resting(t)
    /\ age' = IF st.circuit.kind = "Open" THEN Aged(age, n, ResetTicks)
              ELSE IF st.circuit.probing THEN Aged(age, n, ProbeTicks) ELSE 0
    /\ stamp' = [t \in Movers |-> IF pc[t] \in {"gateCas", "signalCas", "acquireCas", "recordCas"}
                                  THEN Aged(stamp[t], n, Longest) ELSE 0]
    /\ checkAge' = IF checkAge = None THEN None ELSE Aged(checkAge, n, IntervalTicks)
    /\ callAge' = [c \in Callers |-> IF pc[c] = "evaluating" THEN Aged(callAge[c], n, EvalTicks) ELSE 0]
    /\ UNCHANGED <<st, lock, gate, laneVars, lifeVars, pc, snap, op, ev, permit, result, orphan, dst,
                   circuitGhosts, heard, owed, orderGhosts, logGhosts>>

-----------------------------------------------------------------------------
\* The steps each thread takes by itself.  What the delegate and the environment choose is a parameter of its action.
PollStep(t) == CheckDelegateState(t) \/ CheckDelegateStateCas(t) \/ SignalRead(t) \/ SignalCas(t)
CallerStep(c) ==
    PollStep(c) \/ AcquireRead(c) \/ AcquireCas(c) \/ EvaluateStart(c) \/ RecordRead(c) \/ RecordCas(c) \/ EmitOwn(c)
CallbackStep(e) == OnDelegateEvent(e) \/ SignalRead(e) \/ SignalCas(e) \/ IsClosed(e) \/ Forward(e)
InitStep == InitBegin \/ InitDelegateEnter \/ PollStep(Boot) \/ InitReturn
StopStep(s) ==
    StopEnter(s) \/ StopLaneClose(s) \/ StopDrain(s) \/ StopDelegateEnter(s) \/ StopDelegateReturn(s) \/ StopSuper(s)

\* Every thread has ended.  It matters only without callers, whose calls never end; TLC's deadlock check then reports any
\* other state without a step, one in which some thread waits forever.
Finished ==
    /\ laneQ = << >>
    /\ \A t \in Threads : pc[t] \in {"idle", "ready", "failed", "refused", "returned", "skipped"}
Done == Finished /\ UNCHANGED vars

Next ==
    \/ \E c \in Callers :
         \/ Protect(c) \/ CallerStep(c) \/ EvaluateInterrupted(c) \/ OrphanReturn(c)
         \/ \E o \in {"success", "reachable", "failure"} : EvaluateReturn(c, o)
         \/ \E goesOn \in BOOLEAN : EvaluateTimeout(c, goesOn)
    \/ \E t \in Callers \cup {Boot}, a \in Answers : DoCheckDelegateState(t, a)
    \/ \E e \in Emitters : CallbackStep(e) \/ \E k \in EventKinds : DelegateEmit(e, k)
    \/ LaneDeliver
    \/ InitStep \/ InitAgain \/ \E ok \in BOOLEAN : InitDelegateReturn(ok)
    \/ \E s \in Stoppers : StopStep(s)
    \/ \E h \in {"READY", "STALE", "ERROR"} : DelegateTurns(h)
    \/ Tick(1)
    \/ Done

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Structural *)

CallerPcs == {"idle", "gate", "gateCas", "getState", "signal", "signalCas", "acquire", "acquireCas", "evaluate",
              "evaluating", "record", "recordCas", "emit"}
EmitterPcs == {"idle", "received", "signal", "signalCas", "isClosed", "forward"}
BootPcs == {"new", "call", "initializing", "gate", "gateCas", "getState", "signal", "signalCas", "initOk", "initFailed",
            "ready", "failed", "refused"}
StopperPcs == {"new", "close", "drain", "delegate", "stopping", "super", "returned", "skipped"}

Circuits ==
    {Breaker!Closed} \cup {Breaker!Open(r, s) : r \in {"Failures", "External", "Polled"}, s \in BOOLEAN}
    \cup {Breaker!HalfOpen(n, p) : n \in 0..(HalfOpenMaxCalls - 1), p \in BOOLEAN}

TypeOK ==
    /\ st.circuit \in Circuits /\ st.failures \in Nat /\ st.epoch \in Nat
    /\ st.circuit.kind = "Closed" => st.failures < FailureThreshold
    /\ lock \in Movers \cup {NoOne}
    /\ \A c \in Callers : /\ pc[c] \in CallerPcs
                          /\ (permit[c] # NoPermit) <=> (pc[c] \in {"evaluate", "evaluating", "record", "recordCas"})
                          /\ pc[c] = "emit" => lock = c /\ ev[c].kind \in {"READY", "STALE"}
    /\ \A e \in Emitters : pc[e] \in EmitterPcs /\ (pc[e] \notin {"idle", "received"} => lock = e)
    /\ pc[Boot] \in BootPcs
    /\ \A s \in Stoppers : pc[s] \in StopperPcs
    /\ \A t \in Movers : (snap[t] # NoSnap) <=> (pc[t] \in {"signalCas", "acquireCas", "recordCas"})
    /\ dst \in {"READY", "STALE", "ERROR"} /\ slot \in {"NOT_READY", "READY", "STALE", "ERROR", "FATAL"}
    /\ dinit \in {"none", "running", "done"} /\ dshut \in {"none", "running", "done"}
    /\ \A n \in DOMAIN laneQ : laneQ[n].kind \in EventKinds

\* One shutdown() call does the work, and the wrapper holds the delegate's channel only before it.
OneShutdownRuns ==
    /\ \A s, t \in Stoppers : pc[s] \notin {"new", "skipped"} /\ pc[t] \notin {"new", "skipped"} => s = t
    /\ shutdownRan => ~attached

-----------------------------------------------------------------------------
(* The five properties of formal/circuitbreaker, over the wrapper's steps and in real time *)

Probing == st.circuit.kind = "HalfOpen" /\ st.circuit.probing
CurrentProbes == {c \in Callers : permit[c].kind = "probe" /\ c \notin outdated}

AtMostOneProbe ==
    /\ probes = (IF Probing THEN 1 ELSE 0)
    /\ Cardinality(CurrentProbes) <= 1
    /\ CurrentProbes # {} => Probing

StaleOutcomeIgnored == ~lateOutcome

StaleFlag == st.circuit.kind = "Open" => (st.circuit.stale <=> staleAllowed)

ReasonStep ==
    LET o == st.circuit
        n == st'.circuit
        \* The delegate's READY event did it, and not a poll.
        eventReset == \E e \in Emitters : pc[e] = "signalCas" /\ pc'[e] # "signalCas" /\ op[e].kind = "Reset"
    IN  /\ (o.kind = "Open" /\ n.kind = "Closed") => o.reason # "Failures" /\ (o.reason = "External" => eventReset)
        /\ (o.kind = "Open" /\ n.kind = "HalfOpen") =>
              (n.probing => Passed(age, ResetTicks)) /\ (~n.probing => o.reason # "Failures")
        /\ (o.kind = "Open" /\ n.kind = "Open") => n.reason = o.reason \/ (o.reason = "Polled" /\ n.reason = "External")
ReasonRespected == [][ReasonStep]_st

\* Liveness: every probe slot is freed, whatever became of the probe.
SlotFreed == Probing ~> ~Probing

-----------------------------------------------------------------------------
(* The wrapper *)

\* S2.  An outcome that has changed the state is spent: its call cannot change the state again.
OutcomeCountsOnce ==
    [][\A c \in Callers : pc[c] = "recordCas" /\ pc'[c] # "recordCas" /\ Wins(c) => permit'[c] = NoPermit]_vars

\* S4.  Each opening by failures and each closing by a probe is announced once, and nothing else is: what is owed is
\* what the threads about to emit hold.
OneEmissionPerTransition ==
    \A k \in {"READY", "STALE"} : owed[k] = Cardinality({c \in Callers : pc[c] = "emit" /\ ev[c].kind = k})

\* S4.  Emissions enter the lane in the order they were decided, the breaker's own and the delegate's together.
EmittedInDecisionOrder == ~disorder

\* S4.  An event whose callback had returned when another's took the lock is delivered before it.
ReemitInReceivedOrder ==
    \A m, n \in DOMAIN sent : m < n => <<sent[n], sent[m]>> \notin before

\* S6.  Nothing is delivered once a shutdown() call has returned.
NothingForwardedAfterShutdown == ~sentLate

(* Scenario invariants *)

\* S1.  With no thread overtaken by the clock (Prompt), a probe keeps its slot until its outcome is recorded: the
\* takeover meets only probes that are gone (CBP:99-102).
NoLiveTakeover == ~liveTaken

\* S2.  A caller that gives up says nothing about the delegate: an interrupted call does not count as its failure.
InterruptedNeverCounts == ~interruptCounted

\* Nothing is on its way: no thread that could still emit, and an empty lane.
Quiet == laneQ = << >> /\ ~shutdownRan /\ \A t \in Movers : pc[t] \in {"idle", "evaluating", "ready"}

\* S3.  "The status a CircuitBreakerProvider reports must follow its circuit" (BreakerEmissionOrderSpec): once nothing is on
\* its way, a circuit that rejects calls is not reported as READY ...
OpenIsReported == Quiet /\ st.circuit.kind # "Closed" => slot # "READY"

\* ... and a closed one over a healthy delegate is, unless the last the delegate said by event is that it is not.
ClosedIsReported == Quiet /\ st.circuit.kind = "Closed" /\ dst = "READY" /\ heard \in {"none", "READY"} => slot = "READY"

\* S3.  A READY enters the lane only while the circuit is closed.
ReadySentWhenClosed ==
    [][\A t \in Callers \cup Emitters :
         pc[t] \in {"emit", "forward"} /\ pc'[t] = "idle" /\ ev[t].kind = "READY" => st.circuit.kind = "Closed"]_vars

\* S5.  An initialize() that succeeded is not left behind an earlier one's trip.
InitClosesItsOwnTrip == pc[Boot] = "ready" => ~(st.circuit.kind = "Open" /\ openedBy = "init")

\* S6.  A shutdown() call that has returned means the delegate's own shutdown has ended, whoever ran it.
ShutdownWaits == \A s \in Stoppers : StopReturned(s) => dshut = "done"

\* S6.  The delegate is never initialized after its shutdown.
NoInitAfterShutdown == ~initLate

(* Liveness, for a delegate that stays healthy from some time on *)

\* S2, S3.  The circuit closes.
Recovers == <>[](dst = "READY") => []<>(st.circuit.kind = "Closed")
\* S3.  The status becomes READY and stays so.
StatusRecovers == <>[](dst = "READY") => <>[](slot = "READY")
\* S6.  A shutdown() call returns.
ShutdownReturns == \A s \in Stoppers : (pc[s] = "close") ~> StopReturned(s)

-----------------------------------------------------------------------------
(* Reachability witnesses: each is expected to be violated, which shows that the steps it names happen *)

NoLostCas == \A t \in Movers : pc[t] \in {"signalCas", "acquireCas", "recordCas"} => Wins(t)
NoLostGate == \A t \in DOMAIN gate : pc[t] = "gateCas" => gate[t]
NoOutdatedOutcome == \A c \in Callers : pc[c] = "record" => c \notin outdated
NoTimedOutProbe == \A c \in Callers : ~(result[c].by = "timeout" /\ permit[c].kind = "probe" /\ c \notin outdated)
NoOrphanAcrossTakeover == ~(liveTaken /\ orphan # {})
NoTakeover == ~liveTaken
NoOldStamp == \A t \in Movers : pc[t] = "signalCas" => stamp[t] = 0
NoHeldReady == [][\A e \in Emitters : ~(pc[e] = "isClosed" /\ pc'[e] = "idle")]_vars
NoOwnAndForwarded == \A m, n \in DOMAIN laneQ : ~(laneQ[m].id = 0 /\ laneQ[n].id # 0)
NoEventAfterClose == \A e \in Emitters : ~(pc[e] = "forward" /\ ~laneOpen)
NoPollDuringProbe == \A c \in Callers : ~(pc[c] = "getState" /\ Probing)
NoRefusedInit == pc[Boot] # "refused"
NoOpenCircuit == st.circuit.kind # "Open"
NoSkippedShutdown == \A s \in Stoppers : pc[s] # "skipped"

\* base.cfg's bound.  MC.tla needs none: it collapses the numbers that grow.
Bounded == st.epoch <= 3 /\ st.failures <= FailureThreshold + 1 /\ Len(laneQ) <= 2
=============================================================================
