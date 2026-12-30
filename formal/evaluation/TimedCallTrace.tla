--------------------------- MODULE TimedCallTrace ---------------------------
(* Does the record of a run's timed provider calls take steps TimedCall allows?  The same run as EvaluationTrace,
   where a whole call is one step.  Lines the test provider and the probe write are steps or checks; the rest of
   TimedCall's steps are silent. *)
EXTENDS TimedCall, Json, Sequences, TLC

CONSTANT TraceFile

Trace == ndJsonDeserialize(TraceFile)

VARIABLES
    i,
    ph,         \* per call, the last point it reached
    due,        \* calls whose timer may have fired
    intr,       \* calls whose caller was sent an interrupt
    act

NextLabel == IF i < Len(Trace) THEN Trace[i + 1].action ELSE "END"
Step == Trace[i + 1]
C == Step.c

Line(label, A, name) ==
    /\ NextLabel = label
    /\ A
    /\ i' = i + 1
    /\ act' = name

Same == UNCHANGED <<due, intr>>
At(p) == ph' = [ph EXCEPT ![C] = p]

\* What the caller was told, against what became of its wait.
OutcomeFits ==
    CASE Step.why = "timeout" -> caller[C] = "left"
      [] Step.why = "rejected" -> caller[C] = "rejected"
      [] Step.exit = "interrupt" -> caller[C] \in {"left", "answered"}
      [] OTHER -> caller[C] = "answered"

Count == Step.n = count /\ UNCHANGED vars

Quiescent ==
    /\ \A c \in Calls : fiber[c] \in {"none", "ended"} /\ caller[c] \in Gone \cup {"idle"}
    /\ Step.n = count
    /\ UNCHANGED vars

Lines ==
    \/ Line("Gate", UNCHANGED vars, "-") /\ At("gate") /\ Same
    \/ Line("CallStarting", fiber[C] = "forked" /\ UNCHANGED vars, "-") /\ At("starting") /\ Same
    \/ Line("CallForked", state[C] = "Running" /\ UNCHANGED vars, "-") /\ At("forked") /\ Same
    \/ Line("ProviderEnter", Enter(C), "Enter") /\ UNCHANGED ph /\ Same
    \/ Line("Release", Release(C), "Release") /\ UNCHANGED ph /\ Same
    \/ Line("ProviderReturn", Return(C), "Return") /\ UNCHANGED ph /\ Same
    \/ Line("CallReturned", caller[C] \in Gone /\ UNCHANGED vars, "-") /\ UNCHANGED ph /\ Same
    \/ Line("CallEnd", OutcomeFits /\ UNCHANGED vars, "-") /\ UNCHANGED ph /\ Same
    \/ Line("Abandoned", Count, "-") /\ UNCHANGED ph /\ Same
    \/ Line("TimerDue", UNCHANGED vars, "-") /\ due' = due \cup {C} /\ UNCHANGED <<ph, intr>>
    \/ Line("Interrupt", UNCHANGED vars, "-") /\ intr' = intr \cup {C} /\ UNCHANGED <<ph, due>>
    \/ Line("End", Quiescent, "-") /\ UNCHANGED ph /\ Same

Quietly(name) == act' = name /\ UNCHANGED <<i, ph, due, intr>>

Silent(c) ==
    \/ ph[c] = "gate" /\ Begin(c) /\ Quietly("Begin")
    \/ ph[c] = "starting" /\ StartCall(c) /\ Quietly("StartCall")
    \/ ph[c] = "starting" /\ Cut(c) /\ Quietly("Cut")
    \/ ph[c] = "gate" /\ NeverRuns(c) /\ Quietly("NeverRuns")
    \/ End(c) /\ Quietly("End")
    \/ Decrement(c) /\ Quietly("Decrement")
    \/ Answer(c) /\ Quietly("Answer")
    \/ c \in due /\ Timeout(c) /\ Quietly("Timeout")
    \/ c \in intr /\ Interrupt(c) /\ Quietly("Interrupt")
    \/ Abandon(c) /\ Quietly("Abandon")
    \/ Increment(c) /\ Quietly("Increment")

TInit ==
    /\ Init /\ i = 0 /\ act = "-"
    /\ ph = [c \in Calls |-> ""] /\ due = {} /\ intr = {}

TraceStep == Lines \/ \E c \in Calls : Silent(c)

TraceSpec == TInit /\ [][TraceStep]_<<vars, i, ph, due, intr, act>>

TraceNotDone == i < Len(Trace)
=============================================================================
