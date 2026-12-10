------------------------------- MODULE Trace -------------------------------
(***************************************************************************)
(* Trace validation for base.tla (instrumentation-spec.md).                *)
(*                                                                         *)
(* A trace is one run's records in TraceProbe's sequence order, converted  *)
(* to labels (instrumentation-spec.md, 1.3): the run's existing            *)
(* LifecycleProbe points (no new main-code instrumentation) and the        *)
(* harness's own records (ProviderEmit, SlotSeen, EvalOutcome,             *)
(* ClockAdvance).                                                          *)
(*                                                                         *)
(* A record is not always at its step.  The points sit where the code has  *)
(* them, and several are a few statements before or after the step they    *)
(* mark, with other threads able to run in between:                        *)
(*   - ApplySignal is recorded before its serialized step, and a test hold *)
(*     there can delay the step for a whole swap;                          *)
(*   - SdkBind is recorded after the register call returned, while the     *)
(*     SDK's init task may already have started;                           *)
(*   - SwapReconcile is recorded before the slot read;                     *)
(*   - AcquireSwitched is recorded after the switch.                       *)
(* So:                                                                     *)
(*   - a step whose record is next to it on its own thread is LABELLED: it *)
(*     happens at the record, and ValidatePostState checks the record's    *)
(*     fields against the state it leaves;                                 *)
(*   - any other step is SILENT, and the records around it are CHECKS on   *)
(*     the state at their position, which pin the window it ran in;        *)
(*   - an ApplySignal record of a handler or of the reconcile is noted     *)
(*     (hrec, rrec), and its serialized step runs silently afterwards.     *)
(* Steps with no record at all are silent too:                             *)
(*   - the lane thread, the SDK emitter task, the delegate's emitter task  *)
(*     and the MP callback's enqueue;                                      *)
(*   - the SDK's skipped init;                                             *)
(*   - the SDK's steps once the wrapper's initialize() returned (FPSM's    *)
(*     state write, afterInit/afterError, shutDownOld), after InitReturned;*)
(*   - endCycle's steps after the target.                                  *)
(* The model's budgets bound the silent environment steps: MaxEmit and     *)
(* MaxEval are the trace's own counts.                                     *)
(*                                                                         *)
(* Acceptance is existential, as in formal/lifecycle's TraceValidation:    *)
(* the trace is accepted when SOME behaviour consumes every label.  Silent *)
(* steps leave dead branches, so Trace.cfg checks the POSTCONDITION        *)
(* TraceMatched over TLC registers instead of a temporal property, and     *)
(* also lists TraceMatchedProp for engines that require one.               *)
(*                                                                         *)
(* Run with one worker: the postcondition reads worker 0's registers.      *)
(***************************************************************************)
EXTENDS base, Json, IOUtils, TLC

\* The labels file: the JSON environment variable, else the default location.
JsonFile == IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON ELSE "../traces/trace.ndjson"

TraceLog == ndJsonDeserialize(JsonFile)

-----------------------------------------------------------------------------
(* Per-trace constants, computed from the trace (Trace.cfg substitutes them) *)

Labels(a) == {k \in 1..Len(TraceLog) : TraceLog[k].action = a}

\* The delegates that emitted, and the largest count of emissions one of them made.
TrEmitBy == {TraceLog[k].provider : k \in Labels("ProviderEmit")} \cap {"x", "y", "c"}
TrMaxEmit ==
    LET counts == {Cardinality({k \in Labels("ProviderEmit") : TraceLog[k].provider = d}) : d \in TrEmitBy}
    IN IF counts = {} THEN 0 ELSE CHOOSE n \in counts : \A m \in counts : m <= n

\* Model events by label event name; a PROVIDER_ERROR whose errorCode is PROVIDER_FATAL is FATAL.
EvOf(lbl) ==
    CASE lbl.event = "PROVIDER_READY" -> "READY"
      [] lbl.event = "PROVIDER_STALE" -> "STALE"
      [] lbl.event = "PROVIDER_ERROR" /\ "fatal" \in DOMAIN lbl /\ lbl.fatal = TRUE -> "FATAL"
      [] OTHER -> "ERROR"
TrEmitEvents == {EvOf(TraceLog[k]) : k \in Labels("ProviderEmit")}

TrMaxEval == Cardinality(Labels("EvalOutcome")) + Cardinality(Labels("ClockAdvance"))

\* The run's script: its swaps in order (y installs b; x installs a back), and the fromAcquireAsync switch.
OpOf(k) == IF TraceLog[k].action = "AcquireSwitched" THEN "switch_c"
           ELSE IF TraceLog[k].provider = "y" THEN "swap_b" ELSE "swap_a"
ScriptIdx == {k \in 1..Len(TraceLog) : TraceLog[k].action \in {"SwapStart", "AcquireSwitched"}}
TrScript ==
    LET RECURSIVE Build(_)
        Build(S) == IF S = {} THEN << >>
                    ELSE LET k == CHOOSE i \in S : \A j \in S : i <= j IN << OpOf(k) >> \o Build(S \ {k})
    IN Build(ScriptIdx)

\* The extras wrapper the run built (the converter writes it on the Begin label).
TrXKind == IF Labels("Begin") /= {} /\ "xkind" \in DOMAIN TraceLog[CHOOSE k \in Labels("Begin") : TRUE]
           THEN TraceLog[CHOOSE k \in Labels("Begin") : TRUE].xkind ELSE "none"

-----------------------------------------------------------------------------

VARIABLES
    l,      \* the next label to match
    hrec,   \* admitted handler tasks whose ApplySignal is recorded; their serialized step has not run
    rrec    \* the reconcile's ApplySignal is recorded; its serialized step has not run

tvars == <<vars, l, hrec, rrec>>

\* Register 0: the furthest label any behaviour of this worker matched.
ASSUME TLCSet(0, 0)

Step == TraceLog[l]
Has(f) == f \in DOMAIN Step

\* The wrapper a converted provider name stands for.  "y" is b's delegate.  These are a's: "x"; "X", the extras wrapper
\* (CachingProvider(<x>) or CircuitBreakerProvider(<x>), CachingProvider.scala:157-159,
\* CircuitBreakerProvider.scala:170-172); and "c", the acquired stack.  An MP reports its current delegate's name
\* (ManagedProvider.scala:444).
WrapperOf(name) == IF name = "y" THEN "b" ELSE "a"

\* A label's model status (StatusWritten carries ProviderStatus names; SwapSucceeded's `settled` is converted to one).
StatusName(s) == CASE s = "Ready" -> "Ready" [] s = "Error" -> "Error" [] s = "Stale" -> "Stale"
                   [] s = "Fatal" -> "Fatal" [] OTHER -> "NotReady"

\* The signal an event's handler applies as `own` (EventBridge.scala:197-200, :241-266).
OwnSig(e) == CASE e = "READY" -> "EventReady" [] e = "STALE" -> "EventStale"
               [] e = "FATAL" -> "EventError(true)" [] e = "ERROR" -> "EventError(false)"

\* The signal the reconcile derives from the state it read (FeatureFlagsLive.scala:1127-1140); NOT_READY applies none.
ReadSig(s) == CASE s = "READY" -> "EventReady" [] s = "STALE" -> "EventStale" [] s = "ERROR" -> "EventError(false)"
                [] s = "FATAL" -> "EventError(true)" [] OTHER -> "none"

EventSignals == {"EventReady", "EventStale", "EventError(false)", "EventError(true)"}
\* Every ApplySignal argument a lane run records (ProviderStatusMachine.Signal, by its head).  RollbackUnbound,
\* ShutdownStarted and ShutdownCompleted are out of the model (a registration refused before it bound; the instance's
\* own shutdown, which the converter cuts off).
KnownSignals == EventSignals \cup {"SwapStarted", "SwapSucceeded", "RollbackSucceeded", "SwapFailed", "InitTimeout"}

IsSignal(s) == Step.action = "ApplySignal" /\ Step.signal = s

\* Records that carry nothing the model checks beyond their order.
OrderOnly == {"Begin", "InitReturned", "LateReady", "SwapSkipped", "AwaitSdkShutDown", "Watchdog",
              "AcquireAttemptStart", "AcquireAccepted", "AcquireComposed", "AcquireStackInit",
              "OrphanRecorded", "OrphanResolved", "OrphanDropped", "FailedRegistration", "FailDecided",
              "RegistryInsert", "RegistryComplete"}

KnownActions == OrderOnly \cup
    {"ProviderEmit", "InitEntering", "InitOutcome", "ProviderShutDown", "ShutdownReturned", "DeliverEvent",
     "SwapTimeout", "RollbackRefused", "EvalOutcome", "ClockAdvance", "ApplySignal", "SwapStart", "SwapBind",
     "SdkBind", "SwapRollback", "RollbackBind", "GateDown", "SwapReconcile", "SwapDone", "AcquireSwitched",
     "InitEntered", "StatusWritten", "SlotSeen"}

-----------------------------------------------------------------------------
(* Labelled steps: the step happens at its record. *)

Advance == l' = l + 1

\* ProviderEmit (harness): a testkit provider is about to call emit, on its own thread.
TDelegateEmit == Step.action = "ProviderEmit" /\ DelegateEmit(Step.provider, EvOf(Step))

\* InitEntering (ManagedProvider.scala:266, :271): the SDK's init task passed its NOT_READY check
\* (ProviderRepository.java:257) and called the wrapper's initialize(): the init branch of SdkInitCheck.  It carries no
\* provider; the InitOutcome that follows does.
TSdkInitCheck ==
    /\ Step.action = "InitEntering"
    /\ \E i \in inits : mst[i.m] = "NOT_READY" /\ SdkInitCheck(i)

\* InitOutcome (:380; :362 for a cancelled call, refused without InitEntered): initialize() returned or threw.  The
\* SDK writes the slot only after the wrapper returns (InitReturned, :390): SdkInitPublish, silent.
TSdkInitReturn ==
    /\ Step.action = "InitOutcome"
    /\ \E i \in irun : i.w = WrapperOf(Step.provider)
                       /\ IF Step.ok THEN SdkInitReturnOk(i) ELSE SdkInitReturnFail(i)

\* ProviderShutDown (:312): the cycle's first shutdown() captured it (a later call records nothing: silent).
\* ShutdownReturned (:316): target.shutdown() returned; the converter copies the provider from its ProviderShutDown.
TProviderShutDown ==
    /\ Step.action = "ProviderShutDown"
    /\ \E w \in shuts : w = WrapperOf(Step.provider) /\ ~down[w] /\ SdkShutRun(w)
TEndCycleTarget ==
    /\ Step.action = "ShutdownReturned"
    /\ \E w \in W : (Has("provider") => w = WrapperOf(Step.provider)) /\ EndCycleTarget(w)

\* DeliverEvent (EventBridge.scala:225) on the handler thread, then the identity check (:251, :265, :204).
TBridgeCheck ==
    /\ Step.action = "DeliverEvent"
    /\ \E h \in htasks :
          /\ h.st = "new" /\ h.name = Step.provider
          \* the label carries no fatal flag: a FATAL is delivered as PROVIDER_ERROR
          /\ \/ EvOf(Step) = h.ev.e
             \/ h.ev.e = "FATAL" /\ Step.event = "PROVIDER_ERROR"
          /\ BridgeCheck(h)

\* The swap's failure steps: the deadline (SwapTimeout, FeatureFlagsLive.scala:849), the failed attempt's status
\* (ApplySignal SwapFailed, :883), the refused rollback (RollbackRefused, :406).  A rollback's own failure or
\* timeout records none of these (:419-427): silent.
TLibSettleTimeout == Step.action = "SwapTimeout" /\ ~rb /\ LibSettleTimeout
TLibSettleFail == IsSignal("SwapFailed") /\ lpc = "settle" /\ ~rb /\ LibSettleFail
TLibRollbackRefused == Step.action = "RollbackRefused" /\ LibRollbackRefused

\* Breaker outcomes the harness drives: an evaluation's outcome, and the TestClock step past the reset timeout.
TCBEval == Step.action = "EvalOutcome" /\ IF Step.ok THEN CBProbeOk ELSE CBEvalFail
TCBTimeout == Step.action = "ClockAdvance" /\ CBTimeout

LabelledStep ==
    \/ TDelegateEmit \/ TSdkInitCheck \/ TSdkInitReturn \/ TProviderShutDown \/ TEndCycleTarget \/ TBridgeCheck
    \/ TLibSettleTimeout \/ TLibSettleFail \/ TLibRollbackRefused \/ TCBEval \/ TCBTimeout

\* ValidatePostState: what the record carries, against the state the labelled step leaves.
ValidatePostState ==
    CASE Step.action = "ProviderEmit"     -> emits'[Step.provider] = emits[Step.provider] + 1
      [] Step.action = "InitEntering"     -> irun' /= irun
      [] Step.action = "InitOutcome"      -> attempt'[WrapperOf(Step.provider)] = IF Step.ok THEN "ok" ELSE "err"
      [] Step.action = "ProviderShutDown" -> down'[WrapperOf(Step.provider)]
      [] Step.action = "ShutdownReturned" -> \E w \in W : ecyc[w] = "target" /\ ecyc'[w] \in {"close", "xdrain"}
      [] Step.action = "SwapTimeout"      -> status' = "Error" /\ lpc' = "gatedown"
      [] Step.action = "ApplySignal"      -> status' = "Error" /\ lpc' \in {"rollback", "gatedown"}  \* SwapFailed
      [] Step.action = "RollbackRefused"  -> lpc' = "gatedown" /\ prev' = "none"
      [] Step.action = "EvalOutcome"      -> evals' = evals + 1
      [] Step.action = "ClockAdvance"     -> brk' = "half"
      [] OTHER                            -> TRUE   \* DeliverEvent: checked by the match (event, provider name)

-----------------------------------------------------------------------------
(* Recorded steps: an ApplySignal of an event signal (EventBridge.scala:69, :89) is made before its serialized   *)
(* step, which runs silently later (SilentStep): a handler past its identity check, or the reconcile that read   *)
(* that state.                                                                                                    *)

TRecorded ==
    /\ Step.action = "ApplySignal" /\ Step.signal \in EventSignals
    /\ \/ \E h \in htasks : /\ h.st = "adm" /\ h \notin hrec /\ OwnSig(h.ev.e) = Step.signal
                            /\ hrec' = hrec \cup {h} /\ UNCHANGED rrec
       \/ lpc = "recapply" /\ ~rrec /\ ReadSig(recon) = Step.signal /\ rrec' = TRUE /\ UNCHANGED hrec
    /\ UNCHANGED vars

-----------------------------------------------------------------------------
(* Check labels: no step; a condition on the state at the record's position. *)

CheckOnly ==
    /\ \/ Step.action = "SwapStart" /\ lpc = "idle" /\ Op \in {"swap_b", "swap_a"}
                                    /\ Target(Op) = WrapperOf(Step.provider)
       \* FeatureFlagsLive.scala:825, before the register call: the gate is up (the step at :814 ran).
       \/ Step.action = "SwapBind" /\ lpc = "bind" /\ ~rb
       \* :835 / :349, after the register call returned: the bind (or the reclaim's second half) ran.
       \/ Step.action = "SdkBind" /\ lpc = "settle" /\ ~rb /\ SlotProv = inst
       \/ Step.action = "RollbackBind" /\ lpc = "settle" /\ rb /\ SlotProv = inst
       \* :884, after the failed attempt's status and before the rollback's admission (:346, :398-409).
       \/ Step.action = "SwapRollback" /\ lpc = "rollback"
       \* :896 / :431: the settle read the slot before the record, so its step has run.
       \/ IsSignal("SwapSucceeded") /\ lpc = "gatedown" /\ ~rb /\ status = StatusName(Step.settled)
       \/ IsSignal("RollbackSucceeded") /\ lpc = "gatedown" /\ rb /\ status = StatusName(Step.settled)
       \* :850: a timed-out swap's status, after SwapTimeout.
       \/ IsSignal("SwapFailed") /\ lpc = "gatedown" /\ ~rb /\ status = "Error"
       \* :807, before the gate step at :814; and the async build's watchdog (:618), a no-op once ever Ready.
       \/ IsSignal("SwapStarted") \/ IsSignal("InitTimeout")
       \* :906, before the gate step; :912/:918/:923, after it and before the slot read; :926, the swap's very end.
       \/ Step.action = "GateDown" /\ lpc = "gatedown" /\ gate
       \/ Step.action = "SwapReconcile" /\ lpc = "recread" /\ ~gate
       \/ Step.action = "SwapDone" /\ lpc = "idle"
       \* FeatureFlagsFactories.scala:760, after switchProvider returned.
       \/ Step.action = "AcquireSwitched" /\ Step.ok = TRUE /\ lpc = "idle" /\ cur["a"] = "c" /\ swDone
       \/ Step.action = "InitEntered" /\ \E w \in W : attempt[w] = "entered"
       \* EventBridge.scala:73, after the transition; a test-side API handler's read of the slot.
       \/ Step.action = "StatusWritten" /\ status = StatusName(Step.status)
       \/ Step.action = "SlotSeen" /\ SlotState = Step.state
       \/ Step.action \in OrderOnly
    /\ UNCHANGED <<vars, hrec, rrec>>

-----------------------------------------------------------------------------
(* Silent steps.  Each runs only while labels remain; the budgets bound them. *)

SilentEnv ==
    \/ \E t \in dtasks : DelegateTask(t)
    \/ \E q \in mpq : MPEnqueue(q)
    \/ \E q \in cbq : CBEnqueue(q)
    \/ \E k \in 1..nl : LaneEmit(k)
    \/ \E t \in etasks : EmitterRun(t)
    \* the SDK skips initialize() (no InitEntering), its steps after initialize() returned, a second shutdown() of a
    \* cycle, endCycle after the target
    \/ \E i \in inits : mst[i.m] /= "NOT_READY" /\ SdkInitCheck(i)
    \/ \E r \in ipub : SdkInitPublish(r)
    \/ \E w \in shuts : down[w] /\ SdkShutRun(w)
    \/ \E w \in W : EndCycleXDrain(w) \/ EndCycleClose(w) \/ EndCycleDetach(w)

\* The library's steps whose records are checks around them (CheckOnly), and the steps with no record.
SilentLib ==
    \/ LibSwapStart \/ LibBind \/ LibReclaim \/ LibRollback \/ LibSettleOk
    \/ rb /\ (LibSettleFail \/ LibSettleTimeout)
    \/ LibGateDown \/ LibReconcileRead \/ LibSwitchName \/ LibSwitchTo \/ LibSkipOp

SilentStep ==
    \/ (SilentEnv \/ SilentLib) /\ UNCHANGED <<hrec, rrec>>
    \* a recorded handler's serialized step
    \/ \E h \in hrec : BridgeApply(h) /\ hrec' = hrec \ {h} /\ UNCHANGED rrec
    \* the reconcile's serialized step: recorded, or nothing to apply (no record)
    \/ /\ lpc = "recapply" /\ (rrec \/ ReadSig(recon) = "none")
       /\ LibReconcileApply /\ rrec' = FALSE /\ UNCHANGED hrec

-----------------------------------------------------------------------------

Unknown ==
    \/ Step.action \notin KnownActions
    \/ Step.action = "ApplySignal" /\ Step.signal \notin KnownSignals

TraceInit == Init /\ l = 1 /\ hrec = {} /\ rrec = FALSE

TraceNext ==
    \/ /\ l <= Len(TraceLog)
       /\ \/ LabelledStep /\ ValidatePostState /\ Advance /\ UNCHANGED <<hrec, rrec>>
          \/ TRecorded /\ Advance
          \/ CheckOnly /\ Advance
          \/ SilentStep /\ UNCHANGED l
          \/ Unknown /\ PrintT(<<"TRACE: unknown label", l, Step>>) /\ FALSE
       \* Registers for the postcondition: the furthest label matched on this behaviour.
       /\ IF TLCGet(0) < l' - 1 THEN TLCSet(0, l' - 1) ELSE TRUE
    \/ l > Len(TraceLog) /\ UNCHANGED tvars

TraceSpec == TraceInit /\ [][TraceNext]_tvars

\* The view drops nothing: the trace position and the recorded applies are part of the state.
TraceView == tvars

\* Accepted when some behaviour consumed every label (worker 0's register).
TraceMatched ==
    LET reached == TLCGet(0) IN
    IF reached >= Len(TraceLog) THEN TRUE
    ELSE PrintT(<<"TRACE REJECTED: labels matched", reached, "of", Len(TraceLog), "; next label",
                  TraceLog[reached + 1].action>>) /\ FALSE

\* The temporal form, for engines that need PROPERTIES: every behaviour that stops short of the end fails it, so it
\* is meaningful only for a trace with no dead branches.
TraceMatchedProp == <>(l > Len(TraceLog))

\* Safety invariants that hold on every real execution (no fault injection): the structural ones.  The Scenario
\* invariants are model-checking properties, not trace checks.
TraceInvariants == TypeOK /\ WritesOnlyOwnManager /\ LaneFifo /\ NoLaneWaitUnderWriteLock

\* Confirmation (instrumentation-spec.md, 3.6): the run's whole trace is matched, ending in a state the finding's
\* invariant rejects.  A confirmation run adds one of these to Trace.cfg's INVARIANT line and expects it violated.
\* Both observables are pinned by labels: status (StatusWritten), the installed wrapper (SwapStart), the FATAL's
\* source (ProviderEmit), the slot (SlotSeen).
TraceEnd == l > Len(TraceLog)
EndNoStaleFatal == TraceEnd => NoStaleFatal                        \* D-5
EndStatusFollowsSlot == TraceEnd => StatusFollowsSlotWhenQuiet     \* D-6

=============================================================================
