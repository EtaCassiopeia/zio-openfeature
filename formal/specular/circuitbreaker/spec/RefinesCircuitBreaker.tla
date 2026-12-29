------------------------ MODULE RefinesCircuitBreaker ------------------------
(***************************************************************************)
(* The adapter between base.tla and the supplied CircuitBreaker.tla, which *)
(* stays unchanged: every step of base that moves the breaker is a step of *)
(* CircuitBreaker, and every other step leaves its variables alone.  So    *)
(* its properties carry over to the breaker inside the wrapper.            *)
(*                                                                         *)
(* A caller's poll, a callback of the delegate and a failed initialize()   *)
(* are three of CircuitBreaker's signals.  Its two elapsed flags are what  *)
(* base's ages say.  A call that polls first is one arrival there, so this *)
(* module adds the arrival as a step of its own, and counts arrivals and   *)
(* signals as CircuitBreaker does.                                         *)
(*                                                                         *)
(* Left out: shutdown(), which does not touch the breaker, and the lane's  *)
(* deliveries, on which no step here waits.  RefinesCircuitBreaker.cfg     *)
(* names the threads by strings, because CircuitBreaker calls its clock    *)
(* "clock" and TLC compares strings with strings only.                     *)
(***************************************************************************)
EXTENDS base

CONSTANTS MaxCalls, MaxSignals     \* CircuitBreaker's budgets

VARIABLES
    arrived,    \* callers whose call has arrived at acquire()
    calls, signals

refineVars == <<vars, arrived, calls, signals>>

Signalling == {"signal", "signalCas"}
\* The signal that stands for a thread's trips and resets: a caller's poll is a signal of its own.
SignalOf(t) == IF t \in Callers THEN t \o " polls" ELSE t
SignalIds == {SignalOf(t) : t \in Movers}
Mover(s) == CHOOSE t \in Movers : SignalOf(t) = s

CallerPc(c) ==
    CASE pc[c] = "acquire" -> IF c \in arrived THEN "CAcquireRead" ELSE "CArrive"
      [] pc[c] = "acquireCas" -> "CAcquireCas"
      [] pc[c] \in {"evaluate", "evaluating"} -> "CEvaluate"
      [] pc[c] = "record" -> "CRecordRead"
      [] pc[c] = "recordCas" -> "CRecordCas"
      [] OTHER -> "CArrive"
SignalPc(t) == CASE pc[t] = "signal" -> "SRead" [] pc[t] = "signalCas" -> "SCas" [] OTHER -> "SArrive"

Supplied == INSTANCE CircuitBreaker WITH
    Signals              <- SignalIds,
    MaxDeaths            <- 0,
    resetElapsed         <- st.circuit.kind = "Open" /\ Passed(age, ResetTicks),
    probeElapsed         <- Probing /\ Passed(age, ProbeTicks),
    permit               <- [c \in Callers |-> [kind |-> permit[c].kind, epoch |-> permit[c].epoch, generation |-> permit[c].epoch]],
    deaths               <- 0,
    generation           <- st.epoch,
    probesInFlight       <- probes,
    staleOutcomesApplied <- IF lateOutcome THEN 1 ELSE 0,
    pc                   <- [p \in Callers \cup SignalIds \cup {"clock"} |->
                               IF p = "clock" THEN "CTick" ELSE IF p \in Callers THEN CallerPc(p) ELSE SignalPc(Mover(p))],
    snap                 <- [c \in Callers |-> IF pc[c] \in {"acquireCas", "recordCas"} THEN snap[c] ELSE NoSnap],
    outcome              <- [c \in Callers |-> result[c].outcome],
    sigSnap              <- [s \in SignalIds |-> IF pc[Mover(s)] = "signalCas" THEN snap[Mover(s)] ELSE NoSnap],
    op                   <- [s \in SignalIds |-> op[Mover(s)]]

RInit == Init /\ arrived = {} /\ calls = 0 /\ signals = 0

Arrive(c) ==
    /\ pc[c] = "acquire" /\ c \notin arrived
    /\ calls < MaxCalls
    /\ arrived' = arrived \cup {c}
    /\ calls' = calls + 1
    /\ UNCHANGED <<vars, signals>>

\* The threads that start a trip or a reset in this step: one at most.
Starting == {t \in Movers : pc[t] \notin Signalling /\ pc'[t] = "signal"}

BaseStep ==
    \/ \E c \in Callers :
         \/ Protect(c)
         \/ (pc[c] = "acquire" => c \in arrived) /\ CallerStep(c)
         \/ EvaluateInterrupted(c)
         \/ \E o \in {"success", "reachable", "failure"} : EvaluateReturn(c, o)
         \/ EvaluateTimeout(c, FALSE)
    \/ \E t \in Callers \cup {Boot}, a \in Answers : DoCheckDelegateState(t, a)
    \/ \E e \in Emitters : CallbackStep(e) \/ \E k \in {"READY", "STALE", "ERROR"} : DelegateEmit(e, k)
    \/ InitStep \/ InitAgain \/ \E ok \in BOOLEAN : InitDelegateReturn(ok)
    \/ Tick(1)

RNext ==
    \/ \E c \in Callers : Arrive(c)
    \/ /\ BaseStep
       /\ signals' = signals + Cardinality(Starting) /\ signals' <= MaxSignals
       /\ arrived' = {c \in arrived : pc'[c] \in {"acquire", "acquireCas"}}
       /\ UNCHANGED calls

RSpec == RInit /\ [][RNext]_refineVars

\* A time read before a compareAndSet may be old when it is stored.  CircuitBreaker's flags start afresh with each
\* circuit, so a time already past its deadline would be two of its steps in one: such states are left out.
FreshStamps == \A t \in Movers : ~Passed(stamp[t], ResetTicks) /\ ~Passed(stamp[t], ProbeTicks)

ImplementsCircuitBreaker == Supplied!Init /\ [][Supplied!Next]_(Supplied!vars)
=============================================================================
