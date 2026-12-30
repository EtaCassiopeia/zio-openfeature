------------------------------- MODULE Trace -------------------------------
(***************************************************************************)
(* Trace validation for base.tla: one run of the real                      *)
(* CircuitBreakerProvider, recorded without a change to its code           *)
(* (instrumentation-spec.md).                                              *)
(*                                                                         *)
(* Category B.  A record has a logical thread (tid) and an interval        *)
(* [start, end].  A caller, a callback of the delegate's emitter, the      *)
(* wrapper's lane, initialize(), a shutdown() call and the test's clock    *)
(* are each one logical thread, whatever JVM threads they run on: each is  *)
(* sequential.  TLC searches for an order of the records that the          *)
(* intervals allow and base.tla can take.                                  *)
(*                                                                         *)
(*   - A STEP record is one action of base, of the same name, taken inside *)
(*     its interval.                                                       *)
(*   - A CHECK record takes no step: it states what the code showed.  The  *)
(*     most telling one is State, a snapshot of stateRef with its epoch.   *)
(*   - A SILENT step has no record.  A WATCHED run, one recorded under a   *)
(*     debugger, has none that the code takes.  In any other run the test  *)
(*     side cannot see a compareAndSet, a read of stateRef that does not   *)
(*     go on to read the Ticker, nor the taking of emissionLock.  The      *)
(*     records of its own thread bound such a step, and the epochs of the  *)
(*     snapshots count it.                                                 *)
(*                                                                         *)
(* The deadlines run on the test's Ticker, so time passes in Tick records  *)
(* only.  The evaluation timeout runs on ZIO's clock: a trace has          *)
(* EvalTicks = 0, and an EvaluateTimeout record says when it struck.       *)
(*                                                                         *)
(* Acceptance is existential: a trace is accepted when SOME behaviour      *)
(* consumes every record.  Orders that did not happen end early, by        *)
(* design, so a temporal <>(all consumed) over all behaviours would reject *)
(* accepted traces.  Trace.cfg therefore checks the POSTCONDITION          *)
(* TraceMatched.  Run it with one worker (TLC's default): the              *)
(* postcondition reads that worker's register.                             *)
(***************************************************************************)
EXTENDS base, Json, IOUtils

\* The trace: the JSON environment variable, else the default location.
JsonFile == IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON ELSE "../traces/trace.ndjson"

Lines == ndJsonDeserialize(JsonFile)
TraceLog == SelectSeq(Lines, LAMBDA r : r.tag = "trace")
\* The first line, with "tag": "config": the run's configuration, durations in ticks of the test's clock, -1 for infinite.
Config == SelectSeq(Lines, LAMBDA r : r.tag = "config")[1]
Watched == "watched" \in DOMAIN Config /\ Config.watched

-----------------------------------------------------------------------------
(* Constants computed from the trace (Trace.cfg substitutes them) *)

\* `log` is bound once in each of these: before TLC has evaluated its constants, each mention of TraceLog reads the file again.
Tids(name) == LET log == TraceLog IN {log[n].tid : n \in {m \in DOMAIN log : log[m].event = name}}
TrForever == 2000000000                    \* above any number of ticks
Ticks(n) == IF n < 0 THEN TrForever ELSE n

\* TLC evaluates a constant definition once, but one that Trace.cfg substitutes for a constant each time it is used: so
\* those only read this record.
Given ==
    [callers |-> Tids("Protect"), emitters |-> Tids("DelegateEmit"), stoppers |-> Tids("StopEnter"),
     threshold |-> Config.failureThreshold, successes |-> Config.halfOpenMaxCalls, policy |-> Config.stalePolicy,
     reset |-> Ticks(Config.resetTicks), probe |-> Ticks(Config.probeTicks), interval |-> Ticks(Config.intervalTicks),
     eval |-> IF Config.evalTimeout THEN 0 ELSE TrForever]

TrCallers          == Given.callers
TrEmitters         == Given.emitters
TrStoppers         == Given.stoppers
TrFailureThreshold == Given.threshold
TrHalfOpenMaxCalls == Given.successes
TrStalePolicy      == Given.policy
TrResetTicks       == Given.reset
TrEvalTicks        == Given.eval
TrProbeTicks       == Given.probe
TrIntervalTicks    == Given.interval

-----------------------------------------------------------------------------

Tracks == LET log == TraceLog IN {log[n].tid : n \in DOMAIN log}
\* Each logical thread's records, in its own order.
Traces == LET log == TraceLog IN [t \in Tracks |-> SelectSeq(log, LAMBDA r : r.tid = t)]

VARIABLES cur,     \* each thread's next record
          used,    \* how many records have been consumed
          clock    \* the test's clock, in ticks since the start

tvars == <<vars, cur, used, clock>>

Left(t) == t \in Tracks /\ cur[t] <= Len(Traces[t])
NextRecord(t) == Traces[t][cur[t]]

\* The threads that may take their next record: no other thread's next record ended before theirs started.
Viable ==
    LET left == {t \in Tracks : Left(t)}
        ends == {NextRecord(t).end : t \in left}
        first == CHOOSE e \in ends : \A f \in ends : e <= f
    IN {t \in left : NextRecord(t).start <= first}

-----------------------------------------------------------------------------
(* The fields every record of an event has, besides tag, event, tid, start and end *)

\* In every run ...
Shown ==
    "Protect" :> {} @@ "CheckDelegateState" :> {"at"} @@ "DoCheckDelegateState" :> {"answer"} @@
    "EvaluateStart" :> {} @@ "EvaluateReturn" :> {"outcome"} @@ "EvaluateTimeout" :> {"goesOn"} @@
    "EvaluateInterrupted" :> {} @@ "OrphanReturn" :> {"of"} @@ "EmitOwn" :> {"accepted"} @@ "Return" :> {} @@
    "DelegateEmit" :> {"kind"} @@ "EmitDropped" :> {} @@ "Forward" :> {"accepted"} @@ "CallbackEnd" :> {} @@
    "LaneDeliver" :> {"kind"} @@ "DelegateTurns" :> {"health"} @@ "Tick" :> {"n"} @@
    "InitBegin" :> {"refused"} @@ "InitDelegateEnter" :> {} @@ "InitDelegateReturn" :> {"ok"} @@ "InitReturn" :> {"status"} @@
    "StopEnter" :> {"first"} @@ "StopLaneClose" :> {} @@ "StopDrain" :> {} @@ "StopDelegateEnter" :> {} @@
    "StopDelegateReturn" :> {} @@ "StopSuper" :> {} @@ "StopEnd" :> {} @@
    "State" :> {"circuit", "since", "failures", "epoch"} @@ "Status" :> {"is"} @@
    "Evaluating" :> {"n"}

\* ... in one that is not watched, where a read of stateRef has a record only if it goes on to the Ticker ...
ShownUnwatched == "SignalRead" :> {"at"} @@ "AcquireRead" :> {"at", "takes"} @@ "RecordRead" :> {"at"}

\* ... and in a watched one.  `at` is there when the code reads the Ticker, `to` and `now` when the compareAndSet succeeded.
ShownWatched ==
    "CheckDelegateState" :> {"at", "last"} @@ "CheckDelegateStateCas" :> {"won"} @@
    "SignalRead" :> {"read", "via", "locked"} @@ "SignalCas" :> {"won", "locked"} @@
    "AcquireRead" :> {"read"} @@ "AcquireCas" :> {"won"} @@
    "RecordRead" :> {"read", "via", "permit", "locked"} @@ "RecordCas" :> {"won", "locked"} @@
    "OnDelegateEvent" :> {"kind", "locked"} @@ "IsClosed" :> {"read", "locked"} @@
    "EmitOwn" :> {"accepted", "kind"} @@ "Forward" :> {"accepted", "kind"} @@ "LaneDeliver" :> {"kind", "status"} @@
    "StopEnter" :> {"first", "shutdownRan", "attached"} @@
    "StopLaneClose" :> {"laneOpen"}

Needed == (IF Watched THEN ShownWatched ELSE ShownUnwatched) @@ Shown

Unknown == LET log == TraceLog IN {log[n].event : n \in DOMAIN log} \ DOMAIN Needed
Partial == LET log == TraceLog IN {n \in DOMAIN log : log[n].event \in DOMAIN Needed
                                                      /\ ~(Needed[log[n].event] \subseteq DOMAIN log[n])}
ASSUME Unknown = {} \/ PrintT(<<"TRACE: events Trace.tla does not know", Unknown>>)
ASSUME Partial = {} \/ (PrintT(<<"TRACE: records without all their fields", Partial>>) /\ FALSE)

-----------------------------------------------------------------------------
(* What a record shows, against the state *)

\* Wherever a record has the field, it has this value.
Agrees(r, field, value) == field \in DOMAIN r => r[field] = value

\* The time stored in the circuit, against base's age.  An age stops at its deadline.
SinceMatches(since) ==
    LET limit == IF st.circuit.kind = "Open" THEN ResetTicks ELSE ProbeTicks IN
    (st.circuit.kind = "Open" \/ st.circuit.probing) /\ limit # Forever =>
        IF age < limit THEN clock - age = since ELSE clock - since >= limit

\* What stateRef holds: the circuit, its time, consecutiveFailures and the epoch.
Holds(s) ==
    /\ st.circuit = s.circuit /\ st.failures = s.failures /\ st.epoch = s.epoch
    /\ SinceMatches(s.since)

\* What lastStateCheckAt holds, -1 for never.
LastCheckIs(last) ==
    IF checkAge = None THEN last = -1
    ELSE last # -1 /\ (IntervalTicks # Forever =>
                          IF checkAge < IntervalTicks THEN clock - checkAge = last ELSE clock - last >= IntervalTicks)

\* `at` is what the thread read from the Ticker.  The code reads it after what it sets the time against: stateRef (CB:153
\* and :173, :192 and :290, :310 and :318) or lastStateCheckAt (CBP:452 and :453).  base takes the two reads as one step.  In
\* a trace that is the first of them, and the clock may have gone on before the second, by the ticks begun within the record.
RECURSIVE Total(_)
Total(ticks) == IF ticks = << >> THEN 0 ELSE Head(ticks).n + Total(Tail(ticks))
ClockBy(end) == Total(SelectSeq(TraceLog, LAMBDA k : k.event = "Tick" /\ k.start <= end))
ReadsClock(r) == r.at = clock \/ (clock < r.at /\ r.at <= ClockBy(r.end))

\* The record has `at` if and only if the code reads the Ticker there.
TickerRead(r, does) == ("at" \in DOMAIN r) = does /\ ("at" \in DOMAIN r => ReadsClock(r))
\* trip on a circuit that is not open (CB:318).
SignalReadsTicker(t) == op[t].kind = "Trip" /\ st.circuit.kind # "Open"
\* recordFailure when it opens the circuit (CB:290).
RecordReadsTicker(c) ==
    /\ result[c].outcome = "failure" /\ permit[c].epoch = st.epoch
    /\ Breaker!RecordNext("failure", st).circuit.kind = "Open"

\* The method of CircuitBreaker behind an operation or an outcome.
SignalMethod(o) ==
    CASE o.kind = "Trip" -> "trip"
      [] o.kind = "ToHalfOpen" -> "transitionToHalfOpen"
      [] o.openers = {"Polled"} -> "resetIfOpenedBy"
      [] OTHER -> "reset"
RecordMethod(outcome) ==
    CASE outcome = "success" -> "recordSuccess" [] outcome = "reachable" -> "recordReachable" [] OTHER -> "recordFailure"

\* base's compareAndSet compares values and the code's references (base.tla, Wins).  Where the value has been left and come
\* back, the code loses and reads again.  Only the closed failure count can do that, so acquire never meets it.
LosesToAnEqual(t, from, to) ==
    /\ pc[t] = from /\ Wins(t)
    /\ Forget(t) /\ Goto(t, to)
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, op, ev, callVars, dst, circuitGhosts, heard, owed,
                   orderGhosts, logGhosts>>

\* The deadline of the slot passes between acquire's two reads.  The thread goes on to its compareAndSet.  Where the circuit
\* is still what it read, base has it read both later, with the same result.  This step is for the rest, where that
\* compareAndSet loses.  The poll's gate needs none like it: only a thread that finds the interval over changes
\* lastStateCheckAt, so just before that base can have the other one read both.
LateForSlot(r, t) ==
    /\ pc[t] = "acquire" /\ st.circuit.kind # "Closed" /\ ProbeFrom(st.circuit) = None
    /\ Passed(age + (r.at - clock), IF st.circuit.kind = "Open" THEN ResetTicks ELSE ProbeTicks)
    /\ Remember(t) /\ Goto(t, "acquireCas")
    /\ UNCHANGED <<breakerVars, lock, gateVars, laneVars, lifeVars, op, ev, callVars, dst, circuitGhosts, heard, owed,
                   orderGhosts, logGhosts>>

\* The compareAndSet `cas` of t: `won` is what it returned, `to` what it left in stateRef.
Swapped(r, t, cas, from, to) ==
    IF r.won THEN Wins(t) /\ cas /\ Holds(r.to)'
    ELSE IF Wins(t) THEN LosesToAnEqual(t, from, to) ELSE cas

-----------------------------------------------------------------------------
(* Step records: one action of base each, with the fields the code showed *)

Step(r) ==
    LET t == r.tid IN
    CASE r.event = "Protect"              -> Protect(t)
      \* CBP:452-453.  With an infinite interval the code reads both too, and base has no step for it.
      [] r.event = "CheckDelegateState"   -> /\ ReadsClock(r)
                                             /\ Watched => LastCheckIs(r.last)
                                             /\ IF pc[t] = "acquire" /\ IntervalTicks = Forever THEN UNCHANGED vars
                                                ELSE CheckDelegateState(t)
      [] r.event = "CheckDelegateStateCas" -> /\ r.won = gate[t] /\ CheckDelegateStateCas(t)
                                              /\ r.won => LastCheckIs(r.now)'
      \* getState() answers the delegate's health, or what is no health: it throws, or says NOT_READY or null.
      [] r.event = "DoCheckDelegateState" -> DoCheckDelegateState(t, r.answer) /\ r.answer \in {dst, "THROWS", "OTHER"}
      \* `via` is the method of the breaker, `locked` whether the thread holds emissionLock.
      [] r.event = "SignalRead"           -> /\ SignalRead(t) /\ TickerRead(r, SignalReadsTicker(t))
                                             /\ Watched => /\ Holds(r.read) /\ r.via = SignalMethod(op[t])
                                                           /\ r.locked = (lock = t)
      [] r.event = "SignalCas"            -> /\ r.locked = (lock = t)
                                             /\ Swapped(r, t, SignalCas(t), "signalCas", "signal")
      \* `at` is the last read: the one of probeFrom (CB:173, :179) when it finds no probe to admit, else the one for
      \* probeStartNanos (CB:160).  `takes`: the thread went on to the compareAndSet.
      [] r.event = "AcquireRead"          -> /\ Watched => Holds(r.read)
                                             /\ TickerRead(r, st.circuit.kind # "Closed")
                                             /\ AcquireRead(t) \/ ("at" \in DOMAIN r /\ LateForSlot(r, t))
                                             /\ "at" \in DOMAIN r => r.takes = (pc'[t] = "acquireCas")
      \* The time it stores is the one the thread has just read.
      [] r.event = "AcquireCas"           -> /\ r.won = Wins(t) /\ AcquireCas(t)
                                             /\ r.won => Holds(r.to)' /\ r.to.since = Traces[t][cur[t] - 1].at
      [] r.event = "EvaluateStart"        -> EvaluateStart(t)
      [] r.event = "EvaluateReturn"       -> EvaluateReturn(t, r.outcome)
      [] r.event = "EvaluateTimeout"      -> EvaluateTimeout(t, r.goesOn)
      [] r.event = "EvaluateInterrupted"  -> EvaluateInterrupted(t)
      [] r.event = "OrphanReturn"         -> OrphanReturn(r.of)
      \* `via` shows how the code has sorted the outcome, `permit` the epoch it asks about.
      [] r.event = "RecordRead"           -> /\ RecordRead(t) /\ TickerRead(r, RecordReadsTicker(t))
                                             /\ Watched => /\ Holds(r.read) /\ r.via = RecordMethod(result[t].outcome)
                                                           /\ r.permit = permit[t].epoch /\ r.locked = Locks(t)
      [] r.event = "RecordCas"            -> /\ r.locked = (lock = t)
                                             /\ Swapped(r, t, RecordCas(t), "recordCas", "record")
      \* `kind` is what enqueue was given, `accepted` whether the lane's executor took it.
      [] r.event = "EmitOwn"              -> /\ Agrees(r, "kind", ev[t].kind)
                                             /\ EmitOwn(t) /\ r.accepted = (laneQ' # laneQ)
      [] r.event = "DelegateEmit"         -> DelegateEmit(t, r.kind)
      [] r.event = "OnDelegateEvent"      -> r.kind = ev[t].kind /\ OnDelegateEvent(t) /\ r.locked = (lock' = t)
      [] r.event = "IsClosed"             -> Holds(r.read) /\ r.locked = (lock = t) /\ IsClosed(t)
      [] r.event = "Forward"              -> /\ Agrees(r, "kind", ev[t].kind)
                                             /\ Forward(t) /\ r.accepted = (laneQ' # laneQ)
      \* `kind` is the event the SDK was given, `status` what it reports once it has applied it.
      [] r.event = "LaneDeliver"          -> LaneDeliver /\ Head(laneQ).kind = r.kind /\ Agrees(r, "status", slot')
      [] r.event = "DelegateTurns"        -> DelegateTurns(r.health)
      [] r.event = "Tick"                 -> Tick(r.n)
      [] r.event = "InitBegin"            -> /\ InitBegin /\ r.refused = (pc'[Boot] = "refused")
                                             /\ Agrees(r, "attached", attached') /\ Agrees(r, "status", slot')
      [] r.event = "InitDelegateEnter"    -> InitDelegateEnter
      [] r.event = "InitDelegateReturn"   -> InitDelegateReturn(r.ok)
      [] r.event = "InitReturn"           -> InitReturn /\ slot' = r.status
      \* `first`: this call does the work.
      [] r.event = "StopEnter"            -> /\ StopEnter(t) /\ r.first = (pc'[t] = "close")
                                             /\ Agrees(r, "shutdownRan", shutdownRan') /\ Agrees(r, "attached", attached')
      [] r.event = "StopLaneClose"        -> StopLaneClose(t) /\ Agrees(r, "laneOpen", laneOpen')
      [] r.event = "StopDrain"            -> StopDrain(t)
      [] r.event = "StopDelegateEnter"    -> StopDelegateEnter(t)
      [] r.event = "StopDelegateReturn"   -> StopDelegateReturn(t)
      [] r.event = "StopSuper"            -> StopSuper(t)
      [] OTHER                            -> FALSE

-----------------------------------------------------------------------------
(* Check records: no step, a condition on the state *)

Check(r) ==
    /\ CASE r.event = "State"       -> Holds(r)
         \* The call has returned.
         [] r.event = "Return"      -> pc[r.tid] = "idle"
         [] r.event = "CallbackEnd" -> pc[r.tid] = "idle"
         \* emit() returned Awaitable.FINISHED (EP:101).
         [] r.event = "EmitDropped" -> ~attached
         [] r.event = "StopEnd"     -> StopReturned(r.tid)
         \* client.getProviderState.
         [] r.event = "Status"      -> slot = r.is
         \* The evaluations the delegate has, those that a timeout has abandoned included.
         [] r.event = "Evaluating"  -> r.n = Cardinality(orphan) + Cardinality({c \in Callers : pc[c] = "evaluating"})
         [] OTHER                   -> FALSE
    /\ UNCHANGED vars

-----------------------------------------------------------------------------
(* Silent steps, between the records that bound them *)

\* A thread takes them only while it has records left, so none goes past the end of its last one.
SilentStep(t) ==
    /\ Left(t)
       \* No code of the wrapper's: the library gets ready to initialize again, and without an interval there is no gate.
    /\ \/ t = Boot /\ NextRecord(t).event = "InitBegin" /\ InitAgain
       \/ t = Boot /\ IntervalTicks = 0 /\ CheckDelegateState(t)
       \/ /\ ~Watched
          /\ \/ t \in Callers \cup {Boot} /\ CheckDelegateStateCas(t)
             \/ t \in Movers /\ ~SignalReadsTicker(t) /\ SignalRead(t)
             \/ t \in Movers /\ SignalCas(t)
             \/ t \in Callers /\ st.circuit.kind = "Closed" /\ AcquireRead(t)
             \/ t \in Callers /\ (Wins(t) => ProbeFrom(st.circuit) # None) /\ AcquireCas(t)
             \/ t \in Callers /\ ~RecordReadsTicker(t) /\ RecordRead(t)
             \/ t \in Callers /\ RecordCas(t)
                \* The code reads again, which a record shows if that read goes on to the Ticker.
             \/ t \in Callers /\ NextRecord(t).event = "RecordRead" /\ LosesToAnEqual(t, "recordCas", "record")
             \/ t \in Emitters /\ (OnDelegateEvent(t) \/ IsClosed(t))
                \* A closed lane has no executor to be seen at.
             \/ ~laneOpen /\ ((t \in Emitters /\ Forward(t)) \/ (t \in Callers /\ EmitOwn(t)))

-----------------------------------------------------------------------------

TraceEnd == used = Len(TraceLog)

\* Register 0: the most records any behaviour consumed.
ASSUME TLCSet(0, 0)

TraceInit == Init /\ cur = [t \in Tracks |-> 1] /\ used = 0 /\ clock = 0

\* The record is bound by a quantifier, not a LET: inside a prime a LET would mean the record after it.
Consume(t) ==
    /\ \E r \in {NextRecord(t)} :
          /\ clock' = IF r.event = "Tick" THEN clock + r.n ELSE clock
          /\ Step(r) \/ Check(r)
    /\ cur' = [cur EXCEPT ![t] = @ + 1]
    /\ used' = used + 1
    /\ IF TLCGet(0) < used' THEN TLCSet(0, used') ELSE TRUE

TraceNext ==
    IF TraceEnd THEN UNCHANGED tvars
    ELSE \/ \E t \in Viable : Consume(t)
         \/ \E t \in Tracks : SilentStep(t) /\ UNCHANGED <<cur, used, clock>>

TraceSpec == TraceInit /\ [][TraceNext]_tvars

TraceMatched ==
    LET most == TLCGet(0) IN
    \/ Len(TraceLog) > 0 /\ most >= Len(TraceLog)
    \/ PrintT(<<"TRACE REJECTED: records consumed", most, "of", Len(TraceLog)>>) /\ FALSE

\* What a rejected trace got stuck on: add it to Trace.cfg's INVARIANTS with Stuck set to the count printed above, and
\* TLC shows a state that consumed that many records.
CONSTANT Stuck
NotStuck == used < Stuck

\* What must hold on every real run.  The Scenario invariants are left out: the code breaks them (D-1 to D-6).
TraceInvariants ==
    /\ TypeOK /\ OneShutdownRuns
    /\ AtMostOneProbe /\ StaleOutcomeIgnored /\ StaleFlag
    /\ OneEmissionPerTransition /\ EmittedInDecisionOrder /\ ReemitInReceivedOrder

\* For confirming a finding: the whole trace is consumed in a state that breaks its invariant.  Add one to Trace.cfg's
\* INVARIANTS and expect it violated.
EndClosedIsReported       == TraceEnd => ClosedIsReported               \* D-1, D-2
EndOpenIsReported         == TraceEnd => OpenIsReported                 \* D-3
EndInterruptedNeverCounts == TraceEnd => InterruptedNeverCounts         \* D-4
EndInitClosesItsOwnTrip   == TraceEnd => InitClosesItsOwnTrip           \* D-5
EndShutdownWaits          == TraceEnd => ShutdownWaits                  \* D-6: the trace ends while the first call runs
EndNothingForwardedLate   == TraceEnd => NothingForwardedAfterShutdown  \* D-6
=============================================================================
