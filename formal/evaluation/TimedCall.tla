----------------------------- MODULE TimedCall -----------------------------
(***************************************************************************)
(* Evaluator's timed provider call: the race against the timer, the        *)
(* caller's interruption and the count of abandoned calls                  *)
(* (internal/TimedCall.scala, internal/Timeouts.scala).                    *)
(***************************************************************************)
EXTENDS Integers, FiniteSets

CONSTANTS
    Calls,
    Uninterruptible,    \* the calls whose caller is in an uninterruptible region
    Cap                 \* maxAbandonedCalls

VARIABLES
    caller,     \* per call, where its caller is
    state,      \* per call, TimedCall.State
    fiber,      \* per call, its disconnected fiber
    hung,       \* per call, the provider has not answered and may never
    count,      \* abandonedCalls
    killed      \* per call, its fiber has been sent an interrupt

vars == <<caller, state, fiber, hung, count, killed>>

Init ==
    /\ caller = [c \in Calls |-> "idle"] /\ state = [c \in Calls |-> "NotStarted"]
    /\ fiber = [c \in Calls |-> "none"] /\ hung = [c \in Calls |-> FALSE]
    /\ count = 0 /\ killed = [c \in Calls |-> FALSE]

Cl(c, v) == caller' = [caller EXCEPT ![c] = v]
Fb(c, v) == fiber' = [fiber EXCEPT ![c] = v]

\* The cap is read, then the call's fiber is forked.
Begin(c) ==
    /\ caller[c] = "idle"
    /\ IF count >= Cap THEN Cl(c, "rejected") /\ UNCHANGED fiber ELSE Cl(c, "waiting") /\ Fb(c, "forked")
    /\ UNCHANGED <<state, hung, count, killed>>

(* The call's fiber *)
StartCall(c) ==
    /\ fiber[c] = "forked"
    /\ IF state[c] = "NotStarted"
       THEN state' = [state EXCEPT ![c] = "Running"] /\ Fb(c, "started")
       ELSE Fb(c, "ending") /\ UNCHANGED state
    /\ UNCHANGED <<caller, hung, count, killed>>

Enter(c) ==
    /\ fiber[c] = "started" /\ Fb(c, "inProvider")
    /\ \E h \in BOOLEAN : hung' = [hung EXCEPT ![c] = h]
    /\ UNCHANGED <<caller, state, count, killed>>

\* The interrupt lands before the uninterruptible region: the provider is not called, the finalizer runs.
Cut(c) ==
    /\ fiber[c] = "started" /\ killed[c] /\ Fb(c, "ending")
    /\ UNCHANGED <<caller, state, hung, count, killed>>

\* Interrupted before its first instruction: neither start nor the finalizer runs.
NeverRuns(c) ==
    /\ fiber[c] = "forked" /\ killed[c] /\ Fb(c, "ended")
    /\ UNCHANGED <<caller, state, hung, count, killed>>

Release(c) == hung[c] /\ hung' = [hung EXCEPT ![c] = FALSE] /\ UNCHANGED <<caller, state, fiber, count, killed>>

Return(c) ==
    /\ fiber[c] = "inProvider" /\ ~hung[c] /\ Fb(c, "ending")
    /\ UNCHANGED <<caller, state, hung, count, killed>>

End(c) ==
    /\ fiber[c] = "ending"
    /\ IF state[c] = "Running" THEN state' = [state EXCEPT ![c] = "Done"] /\ Fb(c, "ended")
       ELSE Fb(c, IF state[c] = "Abandoned" THEN "decrement" ELSE "ended") /\ UNCHANGED state
    /\ UNCHANGED <<caller, hung, count, killed>>

Decrement(c) ==
    /\ fiber[c] = "decrement" /\ count' = count - 1 /\ Fb(c, "ended")
    /\ UNCHANGED <<caller, state, hung, killed>>

(* The caller *)
Answer(c) ==
    /\ caller[c] = "waiting" /\ fiber[c] = "ended" /\ ~killed[c] /\ Cl(c, "answered")
    /\ UNCHANGED <<state, fiber, hung, count, killed>>

Leave(c) ==
    /\ Cl(c, "abandoning") /\ killed' = [killed EXCEPT ![c] = TRUE]
    /\ UNCHANGED <<state, fiber, hung, count>>

\* The race waits for the answer or the timer in any region; only an interruptible caller can be interrupted.
Timeout(c) == caller[c] = "waiting" /\ Leave(c)
Interrupt(c) == caller[c] = "waiting" /\ c \notin Uninterruptible /\ Leave(c)

\* TimedCall.abandon: one change of state, then the count.
Abandon(c) ==
    /\ caller[c] = "abandoning"
    /\ state' = [state EXCEPT ![c] = CASE @ = "NotStarted" -> "Skipped" [] @ = "Running" -> "Abandoned" [] OTHER -> @]
    /\ Cl(c, IF state[c] = "Running" THEN "increment" ELSE "left")
    /\ UNCHANGED <<fiber, hung, count, killed>>

Increment(c) ==
    /\ caller[c] = "increment" /\ count' = count + 1 /\ Cl(c, "left")
    /\ UNCHANGED <<state, fiber, hung, killed>>

CallerStep(c) == Begin(c) \/ Answer(c) \/ Timeout(c) \/ Abandon(c) \/ Increment(c)
FiberStep(c) == StartCall(c) \/ Enter(c) \/ Cut(c) \/ NeverRuns(c) \/ Return(c) \/ End(c) \/ Decrement(c)

Next == \E c \in Calls : CallerStep(c) \/ FiberStep(c) \/ Interrupt(c) \/ Release(c)

\* The timer fires, but the provider need never answer: Release is unfair.
Spec == Init /\ [][Next]_vars
             /\ \A c \in Calls : WF_vars(CallerStep(c)) /\ WF_vars(FiberStep(c)) /\ WF_vars(Timeout(c))

-----------------------------------------------------------------------------
Gone == {"left", "rejected", "answered"}

CountedWhileAbandoned == \A c \in Calls : caller[c] = "left" /\ fiber[c] = "inProvider" => state[c] = "Abandoned"
CountIsAbandoned ==
    count = Cardinality({c \in Calls : state[c] = "Abandoned" /\ caller[c] = "left"})
            - Cardinality({c \in Calls : state[c] = "Abandoned" /\ fiber[c] = "ended"})
NoDrift == (\A c \in Calls : fiber[c] \in {"none", "ended"} /\ caller[c] \in Gone \cup {"idle"}) => count = 0
SkippedNeverCalled == \A c \in Calls : state[c] = "Skipped" => fiber[c] /= "inProvider"
BoundedWait == \A c \in Calls : caller[c] = "waiting" ~> caller[c] \in Gone

\* Expected to fail (mutants.py): BoundedWait is about something only if such a wait is reachable.
NoUninterruptibleWaitOnAHungCall == \A c \in Uninterruptible : ~(caller[c] = "waiting" /\ hung[c])
=============================================================================
