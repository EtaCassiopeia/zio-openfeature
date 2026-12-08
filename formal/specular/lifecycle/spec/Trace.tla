------------------------------- MODULE Trace -------------------------------
(***************************************************************************)
(* Trace validation for base.tla: the supplied TraceValidation.tla's       *)
(* label-driven check, lifted to the Scenario supplement.                  *)
(*                                                                         *)
(* A trace is a run's sequence of action labels: trace_labels.py's output  *)
(* for the run's lifecycle probe points, plus the supplement's fields      *)
(* (instrumentation-spec.md, "Conversion").  Library steps are enabled     *)
(* only as the trace's next label and advance the cursor i; the SDK's      *)
(* steps stay free where TraceValidation.tla leaves them free.  The        *)
(* helpers (Next1, Step, Env, Record, Named, Took, CalledOld, Candidates,  *)
(* PinInits, PinShuts, Recorded, DeliveredLater, Dropped, WroteStatus,     *)
(* Refusable, TInit, Unnamed) are TraceValidation.tla's, unchanged; the    *)
(* step relation is rebuilt here so every step carries the supplement's    *)
(* variables (base.tla extVars) and reaches its actions:                   *)
(*   SwapStart            plain (not while a shutdown() still runs), or    *)
(*                        released (SwapStartReleased), or, when the label *)
(*                        says admit = "elapsed", SwapStartAdmitElapsed    *)
(*   SwapRollbackTimeout  a new label: the rollback's own wait timed out   *)
(*   OrphanResolved       when the label says selfShut, the watcher's      *)
(*                        elapsed wait too (OrphanResolvedWaitElapsed)     *)
(*   SdkShutDownOld       reaching the provider, or absorbed by a cycle    *)
(*                        already shut down (no record)                    *)
(*   ShutdownReturnsLate  its own label (a hung shutdown() returning after *)
(*                        a setProvider the run saw refused because of     *)
(*                        it); free before a SwapStart label in a run that *)
(*                        has no such label                                *)
(*   SwapRefused          a check, no step: a setProvider the run saw      *)
(*                        refused (StillShuttingDown, or Closed)           *)
(*   SiblingMovesOff, SdkShutDownSibling, SiblingOwnerTearDown             *)
(*                        labels of a run of several instances on one API, *)
(*                        projected onto the instance its Begin names      *)
(*                        (instrumentation-spec.md, Sec. 3.3)              *)
(*   EvalRead, EvalCheck, EvalCall, EvalReturn                             *)
(*                        labels of the evaluations a run records (the     *)
(*                        test's EvaluationProbe), one slot per evaluation *)
(*                                                                         *)
(* Acceptance is existential, as TraceValidation.tla's TraceNotDone: the   *)
(* trace is accepted when SOME behaviour consumes every label.  The SDK's  *)
(* free steps leave dead branches, so a universal temporal property        *)
(* (<>(i = Len(Trace)) under PROPERTIES) would reject accepted traces;     *)
(* Trace.cfg checks the POSTCONDITION TraceMatched instead, over TLC       *)
(* registers set by TraceNext.  TLC prints "No error has been found" for   *)
(* an accepted trace and "Postcondition TraceMatched ... is false", with   *)
(* the furthest label reached, for a rejected one.  Run with one worker    *)
(* (the default): the postcondition reads worker 0's registers.            *)
(***************************************************************************)
EXTENDS base, TraceValidation, IOUtils

\* The providers a run names: q1, q2, ... (trace_labels.py), at most eight.
CONSTANTS Q1, Q2, Q3, Q4, Q5, Q6, Q7, Q8
QSeq == << Q1, Q2, Q3, Q4, Q5, Q6, Q7, Q8 >>

\* The labels file: the JSON environment variable, else the default location.
JsonFile == IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON ELSE "../traces/trace.labels.ndjson"

-----------------------------------------------------------------------------
(* Per-trace bounds: validate.py's, computed from the trace itself         *)
(* (Trace.cfg substitutes them for Lifecycle's constants).                 *)

TrSwaps == Cardinality({k \in 1..Len(Trace) : Trace[k].action = "SwapStart"})

\* The deliveries the run recorded, those the swap's gate dropped included.
TrDeliveries ==
    LET F[k \in 0..Len(Trace)] ==
          IF k = 0 THEN 0 ELSE F[k - 1] + Len(Trace[k].dropped) + (IF Trace[k].action = "Deliver" THEN 1 ELSE 0)
    IN F[Len(Trace)]

\* Only the shutdown behaviours the run observed: a hang is a teardown call that never returned, or a call a refused
\* setProvider waited on and that returned only after it (SwapRefused, ShutdownReturnsLate).
TrBehaviours ==
    {"ok"} \cup (IF \E k \in 1..Len(Trace) : Trace[k].threw > 0 THEN {"throws"} ELSE {})
           \cup (IF \/ \E k \in 1..Len(Trace) : Trace[k].shuts > Trace[k].returned /\ Trace[k].returned >= 0
                    \/ \E k \in 1..Len(Trace) : Trace[k].action \in {"SwapRefused", "ShutdownReturnsLate"}
                 THEN {"hangs"} ELSE {})

\* The evaluation slots the run names: its evaluation labels' `eval` field (1, 2, ...), else none.
TrEvalSlots == {Trace[k].eval : k \in {j \in 1..Len(Trace) : "eval" \in DOMAIN Trace[j]}}
TrEvals == IF TrEvalSlots = {} THEN 0 ELSE CHOOSE x \in TrEvalSlots : \A y \in TrEvalSlots : y <= x

\* A run that names its providers may name more of them than it swaps.
TrNamed(k) == \E j \in 1..Len(Trace) : Trace[j].provider = "q" \o ToString(k) \/ Trace[j].watch = "q" \o ToString(k)
TrCount ==
    LET named == {k \in 1..Len(QSeq) : TrNamed(k)}
        top == IF named = {} THEN 0 ELSE CHOOSE x \in named : \A y \in named : y <= x
    IN IF top > TrSwaps THEN top ELSE TrSwaps
TrProviders == {QSeq[k] : k \in 1..TrCount}

-----------------------------------------------------------------------------
(* The supplement's label fields *)

\* A field of the next label, or `d` when the label (an older conversion) does not carry it.
Field(f, d) == IF f \in DOMAIN Step THEN Step[f] ELSE d

\* Admit's bounded wait for the SDK's shutdown of the provider elapsed before that shutdown ran (Scenario 1).
AdmitElapsed == Field("admit", "") = "elapsed"

\* The watcher shut the entry's provider down itself after its wait for the SDK's shutdown elapsed (Scenario 3).
SelfShut == Field("selfShut", FALSE) = TRUE

\* An evaluation label's slot, and what the run read there (instrumentation-spec.md, Sec. 3.4).
EvalSlot == Field("eval", 0)
EvalOutcome == Field("outcome", "")

-----------------------------------------------------------------------------
(* ValidatePostState: what the run recorded about a library step, checked  *)
(* against the state the model's step leaves (primed), and the state it    *)
(* started from where the record is about that.                            *)

\* The teardown called shutdown() on no more providers than the run counted, nor more of each behaviour: the providers
\* whose count the step raised (TraceValidation.tla TornDown, over the post-state; the absorbing CallShutdowns raises
\* only a cycle's first call).
TornDownPost(tearsDown) ==
    LET reached == {p \in All : shuts'[p] > shuts[p]} IN
    \/ Step.shuts < 0
    \/ ~tearsDown
    \/ /\ Cardinality(reached) <= Step.shuts
       /\ Cardinality({p \in reached : shutBehaviour[p] = "throws"}) <= Step.threw
       /\ Cardinality({p \in reached : shutBehaviour[p] = "hangs"}) <= Step.shuts - Step.returned
       /\ Cardinality({p \in reached : shutBehaviour[p] = "ok"}) <= Step.returned - Step.threw

ValidatePostState ==
    CASE Next1 = "SwapStart"           -> Named(installed', Step.provider) /\ status' = "NotReady"
      [] Next1 = "SdkBind"             -> bound' = swap.new /\ sdk'[swap.new] = "NOT_READY"
      [] Next1 = "SwapDone"            -> swap'.settled = Step.state /\ status' = StatusOf(Step.state)
      [] Next1 = "SwapTimeout"         -> status' = "Error" /\ pending' = swap.new
      [] Next1 = "SwapFailNoRollback"  -> status' = "Error"
      [] Next1 = "SwapRollback"        -> installed' = swap.prev /\ bound' = swap.prev
                                          /\ (Step.ok => sdk'[swap.prev] = Step.state)
      [] Next1 = "SwapRollbackTimeout" -> installed' = swap.prev /\ bound' = swap.prev /\ pending' = swap.prev
                                          /\ status' = "Error" /\ inits'[swap.prev] > 0
      [] Next1 = "SwapRollbackRefused" -> installed' = swap.new /\ status' = "Error"
      [] Next1 = "SwapRollbackUnbound" -> installed' = swap.prev
      [] Next1 = "SwapReconcile"       -> WroteStatus /\ lock' = "free" /\ ~gate'
      [] Next1 = "Deliver"             -> WroteStatus
      [] Next1 = "OrphanResolved"      -> Cardinality(orphans') = Cardinality(orphans) - 1
      [] Next1 = "ShutdownStart"       -> status' = "ShuttingDown" /\ lock' = "shutdown"
      [] Next1 = "ShutdownDone"        -> status' = "NotReady" /\ shutDown' /\ lock' = "free"
                                          /\ TornDownPost(~(shutDown \/ closed \/ ~owns))
      [] Next1 = "ScopeClose"          -> closed' /\ TornDownPost(~(shutDown \/ ~owns))
      \* The call returned (ShutdownReturned): ManagedProvider.shutDownRunning is false again.
      [] Next1 = "ShutdownReturnsLate" -> \A p \in All : Named(p, Step.provider) => ~running'[p]
      \* The sibling's swap off x ended with its new registration initialized: the SDK has x's shutdown decided.
      [] Next1 = "SiblingMovesOff"     -> \A x \in All : Named(x, Step.provider) => sibPending'[x]
      \* The SDK's executor ran it, and the call reached x (the wrapper records only a call that reaches the provider).
      [] Next1 = "SdkShutDownSibling"  -> \A x \in All : Named(x, Step.provider) => ~sibPending'[x]
                                                                                  /\ shuts'[x] = shuts[x] + 1
      \* The owner retired this instance (its ShutdownStart..ShutdownDone, the status it wrote last) and tore the API
      \* down: the teardown's counts are this instance's providers' shutdown() calls in that window.
      [] Next1 = "SiblingOwnerTearDown" -> WroteStatus /\ shutDown' /\ TornDownPost(TRUE)
      \* Evaluator.gated (Evaluator.scala:103-118): StatusGate, after the generation read; CallForked, past the
      \* status check; AfterHooks or ErrorHooks, past the re-check.  `gen`, `by`, `provider` and `swap` are the
      \* instance's record (lifecycleSnapshot) and the SDK's binding (sdkBound), read at those points.
      [] Next1 = "EvalRead"            -> evals'[EvalSlot].phase = "read" /\ evals'[EvalSlot].gen0 = Step.gen
      [] Next1 = "EvalCheck"           -> evals'[EvalSlot].phase = EvalOutcome
      [] Next1 = "EvalCall"            -> evals'[EvalSlot].phase = "called" /\ Named(evals'[EvalSlot].by, Step.provider)
      [] Next1 = "EvalReturn"          -> /\ evals'[EvalSlot].phase = EvalOutcome
                                          /\ EvalOutcome = "returned" =>
                                               /\ Named(evals'[EvalSlot].instRet, Step.provider)
                                               /\ evals'[EvalSlot].swapRet = Step.swap
      [] OTHER                         -> TRUE

\* A library step: the trace's next label, its action, and what the run recorded about it.
TrLib(label, A) == Next1 = label /\ A /\ ValidatePostState /\ i' = i + 1 /\ took' = label

-----------------------------------------------------------------------------
(* The step relation: TraceValidation.tla's TraceStep with the supplement *)

\* TraceValidation.tla NeedsInit, and the rollback timeout, which reads the failed provider's ERROR as SwapRollback does.
TrNeedsInit == NeedsInit \/ Next1 = "SwapRollbackTimeout"

\* Admit's three outcomes that start a swap.  The plain one: no shutdown() of p still runs (else StillShuttingDown,
\* LifecycleState.scala:309-312).
SwapStartAdmitted(p) ==
    \/ Kept(SwapStart(p) /\ ~running[p])
    \/ SwapStartReleased(p) /\ UNCHANGED extVars
    \/ AdmitElapsed /\ SwapStartAdmitElapsed(p) /\ UNCHANGED extVars

TrSwapNext ==
    Next1 = "SwapStart" /\ \E p \in (IF Step.provider # "" THEN All ELSE IF Unnamed THEN Candidates ELSE Providers) :
        /\ TrLib("SwapStart", Named(p, Step.provider) /\ SwapStartAdmitted(p))
        /\ seen' = seen \cup ({p} \cap Providers)

TrPlainNext ==
    \/ TrLib("SdkBind", Kept(SdkBind))
    \/ TrLib("SwapDone", Kept(SwapDone))
    \/ TrLib("SwapTimeout", Kept(SwapTimeout))
    \/ TrLib("SwapFailNoRollback", Kept(SwapFailNoRollback))
    \/ Next1 = "SwapRollbackUnbound" /\ Env("SdkBindFail", Kept(SdkBindFail) /\ Refusable)
    \/ TrLib("SwapRollbackUnbound", Kept(SwapRollbackUnbound))
    \/ TrLib("SwapReconcile", Kept(SwapReconcile))
    \* No probe point records an interrupt of the caller, so the model's own steps for it are free.
    \/ Env("CallerInterrupt", Kept(CallerInterrupt))
    \/ \E early \in BOOLEAN, r \in {"READY", "STALE", "ERROR", "FATAL"} :
         TrLib("SwapRollback", Kept(SwapRollback(Step.ok, r, early)))
    \/ TrLib("SwapRollbackTimeout", SwapRollbackTimeout /\ UNCHANGED extVars)
    \/ TrLib("SwapRollbackRefused", Kept(SwapRollbackRefused))
    \/ \E ev \in events : TrLib("Deliver", Recorded(ev.e) /\ Kept(DeliverToBridge(ev)))
    \/ \E o \in orphans :
         TrLib("OrphanResolved", /\ Named(o.prev, Step.provider) /\ Named(o.watch, Step.watch)
                                 /\ \/ Kept(OrphanResolved(o))
                                    \/ SelfShut /\ Kept(OrphanResolvedWaitElapsed(o)))
    \/ TrLib("ShutdownStart", Kept(ShutdownStart))
    \/ TrLib("ShutdownDone", ExtShutdownDone)
    \/ TrLib("ScopeClose", ExtScopeClose)
    \/ TrNeedsInit /\ \E p \in All : Env("EmitStaleWhileStarting", Kept(EmitStaleWhileStarting(p)))
    \/ /\ Next1 = "Deliver" /\ ~\E ev \in events : ev.p = bound /\ Recorded(ev.e)
       /\ \E e \in {"READY", "STALE", "ERROR", "FATAL"} : Recorded(e) /\ Env("Emit", Kept(Emit(bound, e)))
    \* TraceValidation.tla: a step that must write a given status may read an emit the run delivers later, or (a
    \* reconcile) one the swap's gate dropped.
    \/ /\ Next1 = "Deliver" /\ Step.status # ""
       /\ \E e \in {"READY", "STALE", "ERROR", "FATAL"} :
            (Recorded(e) \/ DeliveredLater(e)) /\ Env("Emit", Kept(Emit(bound, e)))
    \/ /\ Next1 = "SwapReconcile" /\ Step.status # ""
       /\ \E e \in {"READY", "STALE", "ERROR", "FATAL"} :
            (DeliveredLater(e) \/ Dropped(e)) /\ Env("Emit", Kept(Emit(bound, e)))

TrInitNext ==
    \/ \E p \in All : Record("InitOutcome", /\ Named(p, Step.provider)
                                           /\ owed' = [owed EXCEPT ![p][Step.ok] = @ + 1]
                                           /\ UNCHANGED << vars, extVars >>)
    \/ /\ PinInits \/ TrNeedsInit
       /\ \E p \in All : \/ Env("SdkInitOk", Kept(SdkInitOk(p))) /\ Took(p, TRUE)
                         \/ Env("SdkInitFail", Kept(SdkInitFail(p))) /\ Took(p, FALSE)

\* The SDK's executor runs a shutdown it queued: reaching the provider (recorded, ShutDownOld), or absorbed by a cycle
\* the wrapper already shut down (not recorded: the wrapper records a cycle's first call only).  The step comes before
\* a label that reads it: a swap's admission and a refused one's (SwapStart, SwapRefused), the watcher's settle, and a
\* teardown, this instance's or its owner's (ShutdownDone, ScopeClose, SiblingOwnerTearDown).
TrShutNext ==
    \/ \E p \in All : Record("ShutDownOld", /\ Named(p, Step.provider)
                                           /\ called' = [called EXCEPT ![p] = @ + 1]
                                           /\ UNCHANGED << vars, extVars >>)
    \/ /\ Next1 \in {"SwapStart", "SwapRefused", "OrphanResolved", "ShutdownDone", "ScopeClose", "SiblingOwnerTearDown"}
       /\ \E p \in All :
            \/ Env("SdkShutDownOld", Kept(SdkShutDownOld(p) /\ shuts[p] = 0)) /\ CalledOld(p)
            \/ (Env("SdkShutDownOldAbsorbed", SdkShutDownOldAbsorbed(p) /\ UNCHANGED extVars) /\ UNCHANGED called)

\* A run that records a hung shutdown() returning late (its ShutdownReturnsLate labels) pins the step to them.
PinLate == \E k \in 1..Len(Trace) : Trace[k].action = "ShutdownReturnsLate"

\* A shutdown() that outlived its bound returns: free before a swap, whose Admit reads it, in a run that does not pin it.
TrLateNext == ~PinLate /\ Next1 = "SwapStart" /\ \E p \in All : Env("ShutdownReturnsLate", ShutdownReturnsLate(p))

\* What the run saw of its setProvider calls and hung shutdowns.  A refusal is no step (Lifecycle has none): a check
\* that Admit refuses there, Closed (LifecycleState.scala:345) or StillShuttingDown (a shutdown() of p still running,
\* FFL.scala:964-972).  A late return is the step ShutdownReturnsLate.
TrRefusedNext ==
    \/ \E p \in All : Record("SwapRefused", /\ Named(p, Step.provider)
                                            /\ IF Field("refusal", "") = "Closed" THEN shutDown \/ closed
                                               ELSE AdmitGuards(p) /\ running[p]
                                            /\ UNCHANGED << vars, extVars >>)
    \/ \E p \in All : TrLib("ShutdownReturnsLate", Named(p, Step.provider) /\ ShutdownReturnsLate(p))

\* A run of several instances on one API, projected onto the instance its Begin names: a sibling's steps that reach it.
TrSiblingNext ==
    \/ \E x \in Providers : TrLib("SiblingMovesOff", Named(x, Step.provider) /\ SiblingMovesOff(x))
    \/ \E x \in All : TrLib("SdkShutDownSibling", Named(x, Step.provider) /\ SdkShutDownSibling(x))
    \/ TrLib("SiblingOwnerTearDown", SiblingOwnerTearDown)

\* The evaluations the run records, one slot each: Lifecycle.tla's EvalNext, a step only at its label.
TrEvalNext ==
    /\ EvalSlot \in 1..MaxEvals
    /\ \/ TrLib("EvalRead", EvalRead(EvalSlot))
       \/ TrLib("EvalCheck", EvalCheck(EvalSlot))
       \/ TrLib("EvalCall", EvalCall(EvalSlot))
       \/ TrLib("EvalReturn", EvalReturn(EvalSlot))
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, swaps,
                    sdkVars, extVars >>

TrStep ==
    \/ /\ \/ TrSwapNext /\ UNCHANGED << owed, called >>
          \/ TrPlainNext /\ UNCHANGED << seen, owed, called >>
          \/ TrInitNext /\ UNCHANGED << seen, called >>
          \/ TrShutNext /\ UNCHANGED << seen, owed >>
          \/ TrLateNext /\ UNCHANGED << seen, owed, called >>
          \/ TrRefusedNext /\ UNCHANGED << seen, owed, called >>
          \/ TrSiblingNext /\ UNCHANGED << seen, owed, called >>
       /\ UNCHANGED evals
    \/ TrEvalNext /\ UNCHANGED << seen, owed, called >>

-----------------------------------------------------------------------------
(* Init, Next, acceptance *)

\* Register 42: some behaviour consumed every label.  Register 43: the most labels any behaviour consumed.
ASSUME TraceRegistersCleared == TLCSet(42, FALSE) /\ TLCSet(43, 0)

TraceInit ==
    /\ TInit
    /\ running = [p \in All |-> FALSE]
    /\ sibPending = [p \in All |-> FALSE]
    /\ apiTornBy = "none"

TraceNext ==
    /\ TrStep
    /\ i' > TLCGet(43) => TLCSet(43, i')
    \* the whole trace matched: accept, and stop exploring (TLC still evaluates the POSTCONDITION)
    /\ i' = Len(Trace) => TLCSet(42, TRUE) /\ TLCSet("exit", TRUE)

traceVars == << vars, extVars, i, seen, owed, called, took >>

TraceSpecExt == TraceInit /\ [][TraceNext]_traceVars

\* Every variable but the history variable `took`.
TraceView == << vars, extVars, i, seen, owed, called >>

\* The POSTCONDITION: some behaviour consumed every label.  On rejection it prints how far the best one got.
TraceMatched ==
    LET ok == Len(Trace) = 0 \/ TLCGet(42) = TRUE
        got == TLCGet(43)
    IN /\ ~ok => PrintT(<< "TRACE REJECTED: labels matched", got, "of", Len(Trace), "; next label",
                           IF got < Len(Trace) THEN Trace[got + 1].action ELSE "END" >>)
       /\ ok
=============================================================================
