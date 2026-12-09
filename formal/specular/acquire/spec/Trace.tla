-------------------------------- MODULE Trace --------------------------------
(* Does a recorded fromAcquireAsync run take steps base.tla allows, in that order, and end as the run observed?

   The supplied AcquireTrace.tla's protocol, kept so its fixtures and driver (formal/acquire/validate.py,
   trace_labels.py) work unchanged: a trace is a sequence of action labels, one per step, derived from the probe points a
   run recorded (instrumentation-spec.md). Each label enables only its action, which advances the cursor `i`; the last
   label, End, carries what the run observed. The trace is accepted when some behaviour reaches its end: TLC reports
   TraceNotDone violated (validate.py reads that as acceptance, "No error has been found" as rejection).

   On top of AcquireTrace's labels: those of base.tla's new actions, a check of the post-state on every step (Post), and
   End's observations of the fresh fallback. A field a label does not carry is not checked: the supplied fixtures carry
   none of the new ones. ReleaseBegins has no probe point in main code; it is taken silently right before the release's
   first recorded step, unless the trace records it (a test-side observation of the fresh fallback's finalizer). *)
EXTENDS base, Json, IOUtils, Sequences, TLC

CONSTANT TraceFile  \* Trace.cfg: "../traces/trace.ndjson"; validate.py's cfg names each run's file

JsonFile == IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON ELSE TraceFile

Trace == ndJsonDeserialize(JsonFile)

VARIABLE i

traceVars == <<allVars, i>>

Next1 == IF i < Len(Trace) THEN Trace[i + 1].action ELSE "END"
Step == Trace[i + 1]

(* The label carries field f. *)
Has(f) == f \in DOMAIN Step

(* A step of the trace: its label's action, then the post-state the label says. *)
Lib(label, A) == Next1 = label /\ A /\ i' = i + 1

(* The step is the attempt in progress's: the run numbers its attempts in the order they start. *)
InProgress == att = Step.attempt

(* An observation the run made, `n`, of the model's `v`; a negative `n`, or no field, is one it did not make. *)
Observed(n, v) == n < 0 \/ n = v
ObservedFlag(n, b) == n < 0 \/ (n = 1) = b
\* IF, not \/: inside an action TLC evaluates every disjunct, and Step[f] of an absent field is an error.
ObservedField(f, v) == IF Has(f) THEN Observed(Step[f], v) ELSE TRUE
ObservedFieldFlag(f, b) == IF Has(f) THEN ObservedFlag(Step[f], b) ELSE TRUE

(* What became of attempt a's scope: the accepted or rejected-at-once attempt's is the candidate, any other its own. *)
ClosedOf(a) == IF ab[a].st = "none" THEN closed ELSE ab[a].scopeClosed
\* The candidate's includes the documented non-owning exceptions after this layer closed it, the API owner's shutdown and
\* the SDK's after a user swap, which the model allows (ghost): base.tla's AnyShutAfterClose.
ShutAfterCloseOf(a) == IF ab[a].st = "none" THEN AnyShutAfterClose ELSE ab[a].shutAfterClose

(* A shutdown the label says reached the stack, or not (`stack`: 1, 0, or absent). *)
StackStep(f) == ObservedFieldFlag(f, stackShut' /\ ~stackShut)

-----------------------------------------------------------------------------
(* Post-states, by label. Each names what the action wrote that the trace identifies. *)

Post(label) ==
    CASE label = "AttemptOk"              -> realFrom' = Step.attempt /\ owned' = "real"
      [] label = "VerifyFails"            -> realFrom' = Step.attempt /\ closed' /\ pc' = "failed"
      [] label = "Timeout"                -> ab'[Step.attempt].st = "running"
      [] label = "AcquireFails"           -> ab'[Step.attempt].scopeClosed /\ ~ab'[Step.attempt].provider
      [] label = "LateArrive"             -> ab'[Step.attempt].provider /\ ab'[Step.attempt].scopeClosed
      [] label = "LateFail"               -> ~ab'[Step.attempt].provider /\ ab'[Step.attempt].scopeClosed
      [] label = "Compose"                -> composed' /\ owned' = "stack" /\ fb'.scope /= "none"
      [] label = "InitOk"                 -> pc' = "initialized"
      [] label = "InitFails"              -> stackShut' /\ closed' /\ owned' = "none"
      [] label = "SwitchOk"               -> serving' /\ owned' = "none"
      [] label = "SwitchRefused"          -> stackShut' /\ closed' /\ ~serving'
      [] label = "FixRelease1"            -> rel' = 1 /\ pc' \in Stopped
      [] label = "FixRelease2"            -> rel' = 2 /\ StackStep("stack")
      [] label = "FixRelease3"            -> rel' = 3 /\ owned' = "none"
      [] label = "VerifyRejects"          -> rej'[Step.attempt] = "releasing"
      [] label = "RejectReleased"         -> rej'[Step.attempt] = "released" /\ ab'[Step.attempt].scopeClosed
      [] label = "TimeoutDuringRelease"   -> rej'[Step.attempt] = "releasing" /\ (att' /= att \/ pc' = "failed")
      [] label = "InterruptDuringRelease" -> rel' = 1 /\ pc' = "interrupted" /\ rej'[Step.attempt] = "releasing"
      [] label = "RejectReleasedLate"     -> rej'[Step.attempt] = "released" /\ ab'[Step.attempt].scopeClosed
      [] label = "ComposeThrows"          -> pc' = "failed" /\ closed' /\ fb'.shuts = 1 /\ ~composed'
      [] label = "ReleaseBegins"          -> relBegun'
      [] label = "ApiShutdownElapsed"     -> rel' = 2 /\ sdkPending'
      [] label = "UserSwapAway"           -> swappedAway'
      [] label = "SdkShutDownRuns"        -> ~sdkPending' /\ StackStep("stack")
      [] label = "UserShutdown"           -> instDown' = "self" /\ StackStep("stack")
      [] label = "OwnerTearsDown"         -> apiDown' /\ StackStep("stack")
                                             /\ ObservedFieldFlag("retired", instDown' = "retired" /\ instDown = "no")
      [] OTHER                            -> TRUE

Checked(label, A) == Lib(label, A /\ Post(label))

(* The release is over, and the outcome is the one the run observed. *)
Ended ==
    /\ Finished
    /\ Observed(Step.shuts, shutdowns)
    /\ \A a \in Attempts : Observed(Step.abShuts[a], ab[a].shuts)
    /\ Observed(Step.stack, IF stackShut THEN 1 ELSE 0)
    /\ ObservedFlag(Step.closed, ClosedOf(Step.resource))
    /\ ObservedFlag(Step.shutAfterClose, ShutAfterCloseOf(Step.resource))
    \* the fresh fallback, observed by the test through its own counters and finalizer
    /\ ObservedField("fbShuts", fb.shuts)
    /\ ObservedFieldFlag("fbClosed", fb.scope = "closed")
    /\ ObservedFieldFlag("fbShutAfterClose", AnyFbShutAfterClose)
    /\ UNCHANGED allVars

-----------------------------------------------------------------------------

TInit == BaseInit /\ i = 0

(* The trace records the release's first step itself. *)
RecordsReleaseStart == \E k \in 1..Len(Trace) : Trace[k].action = "ReleaseBegins"

(* No probe point marks the release's start in main code: taken just before its first recorded step. *)
SilentReleaseBegins ==
    /\ ~RecordsReleaseStart
    /\ Next1 \in {"FixRelease1", "InterruptDuringRelease"}
    /\ ReleaseBegins
    /\ UNCHANGED i

TraceStep ==
    \* Acquire's actions, as AcquireTrace.tla takes them
    \/ Checked("AttemptOk", InProgress /\ ExtAttemptOk)
    \/ Checked("VerifyFails", InProgress /\ ExtVerifyFails)
    \/ Checked("Timeout", InProgress /\ ExtTimeout)
    \/ Checked("AcquireFails", InProgress /\ ExtAcquireFails)
    \/ Checked("LateArrive", ExtLateArrive(Step.attempt))
    \/ Checked("LateFail", ExtLateFail(Step.attempt))
    \/ Checked("Compose", ExtCompose)
    \/ Checked("InitOk", ExtInitOk)
    \/ Checked("InitFails", ExtInitFails)
    \/ Checked("SwitchOk", ExtSwitchOk)
    \/ Checked("SwitchRefused", ExtSwitchRefused)
    \/ Checked("FixRelease1", ExtFixRelease1)
    \/ Checked("FixRelease2", ExtFixRelease2)
    \* What the release shut down is what the run held.
    \/ Checked("FixRelease3", ExtFixRelease3 /\ owned = Step.owned)
    \* base.tla's
    \/ Checked("VerifyRejects", InProgress /\ VerifyRejects)
    \/ Checked("RejectReleased", InProgress /\ RejectReleased)
    \/ Checked("TimeoutDuringRelease", InProgress /\ TimeoutDuringRelease)
    \/ Checked("InterruptDuringRelease", InProgress /\ InterruptDuringRelease)
    \/ Checked("RejectReleasedLate", RejectReleasedLate(Step.attempt))
    \/ Checked("ComposeThrows", ComposeThrows)
    \/ Checked("ReleaseBegins", ReleaseBegins)
    \/ Checked("ApiShutdownElapsed", ApiShutdownElapsed)
    \/ Checked("UserSwapAway", UserSwapAway)
    \/ Checked("SdkShutDownRuns", SdkShutDownRuns)
    \/ Checked("UserShutdown", UserShutdown)
    \/ Checked("OwnerTearsDown", OwnerTearsDown)
    \/ Lib("End", Ended)
    \/ SilentReleaseBegins

TraceSpec == TInit /\ [][TraceStep]_traceVars

(* Violated exactly when some behaviour of the model matches the whole trace: the acceptance test. *)
TraceNotDone == i < Len(Trace)

(* The usual form of the same question, checked as a property by Trace.cfg. Without fairness every behaviour may stop
   short, so the property is checked under TraceFairSpec: weak fairness on TraceStep makes a behaviour go on while some
   label can be taken. It then holds exactly when every behaviour that follows the labels takes all of them, which is
   stricter than the supplied protocol's "some behaviour" (TraceNotDone, TraceCheck.tla's TraceAccepted). *)
TraceMatched == <>(i = Len(Trace))

TraceFairSpec == TInit /\ [][TraceStep]_traceVars /\ WF_traceVars(TraceStep)

(* The run's constants, from its first label, so that one config serves every run (Trace.cfg, TraceCheck.cfg). *)
RunOwning == Trace[1].owning
RunUserShuts == Trace[1].userShuts
RunMaxAttempts == Trace[1].attempts
=============================================================================
