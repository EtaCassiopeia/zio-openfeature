---------------------------------- MODULE MC ----------------------------------
(***************************************************************************)
(* Model-checking wrapper for base.tla. Fault-injection actions are         *)
(* counter-bounded; the deterministic and reactive steps (the program, the  *)
(* pipeline, the call fiber D, the race child L, the timer, a provider's    *)
(* non-hanging answer) are not.                                             *)
(*                                                                          *)
(* One spec, one setup per configuration (modeling-brief.md section 3.1):   *)
(* ProgName selects the fibers, programs, hooks and transaction setup. The  *)
(* bounds follow the guidance: at most 3 fibers (2 evaluating plus 1 actor  *)
(* or opener), at most 2 hooks per tier, at most 2 flag keys, 1 transaction *)
(* plus 1 nested, at most 1 interruption.                                   *)
(***************************************************************************)
EXTENDS base, TLC

CONSTANTS
    ProgName,         \* which setup (see Setups)
    MaxIntr,          \* external interruptions (fault)
    IntrTargets,      \* fibers that may be interrupted
    MaxDefects,       \* hook defects (fault)
    DefectStages,     \* SUBSET {"before", "after", "error", "finally"}
    MaxFlagChanges,   \* provider value changes (fault)
    MaxGateFlakes,    \* assumed gate failures (fault)
    MaxHangs          \* provider calls that hang until released, or forever (fault)

VARIABLE faults
mcVars == <<vars, faults>>

AllTypes == [h \in {"h1", "h2"} |-> {"Str", "Bool"}]
NoOverrides(ts) == [t \in ts |-> [k \in {"k1", "k2"} |-> "none"]]

(***************************************************************************)
(* Setups. Program indices: skip is the index right after the matching     *)
(* close.                                                                   *)
(***************************************************************************)
Setups == [
  \* MC.cfg: an opener with its own read and a forked reader of one key, an
  \* actor adding a hook and a global context, one hook per tier.
  baseline |-> [
    fibers |-> {"P", "A", "X"}, start |-> {"P", "X"},
    prog |-> [f \in {"P", "A", "X"} |->
        IF f = "P" THEN << TxOpenOp("T1", "Fail", 6), ForkOp("A"),
                           EvalOp("k1", "Str", "total", FALSE, FALSE), JoinOp("A"), TxCloseOp >>
        ELSE IF f = "A" THEN << EvalOp("k1", "Str", "typed", FALSE, FALSE) >>
        ELSE << AddClientOp("h2"), SetGlobalOp("g1") >>],
    hooks |-> {"h1", "h2"}, api |-> << "h1" >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val", "notFound"}, maxAbandoned |-> 1],

  \* Scenario 1 (D-1, MC-1): two fibers forked inside one block read one key.
  txcache |-> [
    fibers |-> {"P", "A", "B"}, start |-> {"P"},
    prog |-> [f \in {"P", "A", "B"} |->
        IF f = "P" THEN << TxOpenOp("T1", "Fail", 7), ForkOp("A"), ForkOp("B"),
                           JoinOp("A"), JoinOp("B"), TxCloseOp >>
        ELSE << EvalOp("k1", "Str", "total", FALSE, FALSE) >>],
    hooks |-> {"h1", "h2"}, api |-> << >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val"}, maxAbandoned |-> 1],

  \* Scenario 1 (D-2, MC-2): one key read as String, as Boolean, as String.
  txcross |-> [
    fibers |-> {"P"}, start |-> {"P"},
    prog |-> [f \in {"P"} |->
        << TxOpenOp("T1", "Fail", 6),
           EvalOp("k1", "Str", "total", FALSE, FALSE),
           EvalOp("k1", "Bool", "total", FALSE, FALSE),
           EvalOp("k1", "Str", "total", FALSE, FALSE), TxCloseOp >>],
    hooks |-> {"h1", "h2"}, api |-> << >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val"}, maxAbandoned |-> 1],

  \* Scenario 2 (D-3, D-4, MC-3, MC-4): P opens T1 (an override for k1) and a
  \* scoped context and forks C inside both; F, inside its own T2, joins C.
  txscope |-> [
    fibers |-> {"P", "C", "F"}, start |-> {"P", "F"},
    prog |-> [f \in {"P", "C", "F"} |->
        IF f = "P" THEN << TxOpenOp("T1", "Fail", 6), CtxOpenOp("cP"), ForkOp("C"),
                           CtxCloseOp, TxCloseOp >>
        ELSE IF f = "C" THEN << EvalOp("k1", "Str", "total", FALSE, FALSE), ObserveOp >>
        ELSE << TxOpenOp("T2", "Fail", 6), JoinOp("C"),
                EvalOp("k1", "Str", "total", FALSE, FALSE), ObserveOp, TxCloseOp >>],
    hooks |-> {"h1", "h2"}, api |-> << >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1", "T2"},
    overrides |-> [t \in {"T1", "T2"} |-> [k \in {"k1", "k2"} |-> IF t = "T1" /\ k = "k1" THEN "Str" ELSE "none"]],
    cacheOn |-> TRUE, outcomes |-> {"val"}, maxAbandoned |-> 1],

  \* Scenario 2 (MC-5): forked siblings nest under Reuse and Fail; the opener
  \* does not join them, so they run inside or after the block.
  txnested |-> [
    fibers |-> {"P", "A", "B"}, start |-> {"P"},
    prog |-> [f \in {"P", "A", "B"} |->
        IF f = "P" THEN << TxOpenOp("T1", "Fail", 5), ForkOp("A"), ForkOp("B"), TxCloseOp >>
        ELSE IF f = "A" THEN << TxOpenOp("T2", "Reuse", 4), EvalOp("k1", "Str", "total", FALSE, FALSE), TxCloseOp >>
        ELSE << TxOpenOp("T2", "Fail", 4), EvalOp("k1", "Str", "total", FALSE, FALSE), TxCloseOp >>],
    hooks |-> {"h1", "h2"}, api |-> << >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1", "T2"}, overrides |-> NoOverrides({"T1", "T2"}), cacheOn |-> TRUE,
    outcomes |-> {"val"}, maxAbandoned |-> 1],

  \* Scenario 2 (guidance Q2, the join after the block): P forks C1 and C2
  \* inside a transaction and a scoped context and awaits both inside the
  \* blocks; after both blocks P joins C1, observes, joins C2, reads k1 and
  \* observes. C2 runs its own withContext, so its locally restore rewrites
  \* C2's head entry (zio:FiberRefs.scala:300-304); C1 writes neither ref.
  txjoin |-> [
    fibers |-> {"P", "C1", "C2"}, start |-> {"P"},
    prog |-> [f \in {"P", "C1", "C2"} |->
        IF f = "P" THEN << TxOpenOp("T1", "Fail", 9), CtxOpenOp("cP"), ForkOp("C1"), ForkOp("C2"),
                           AwaitOp("C1"), AwaitOp("C2"), CtxCloseOp, TxCloseOp,
                           JoinOp("C1"), ObserveOp, JoinOp("C2"),
                           EvalOp("k1", "Str", "total", FALSE, FALSE), ObserveOp >>
        ELSE IF f = "C1" THEN << EvalOp("k1", "Str", "total", FALSE, FALSE) >>
        ELSE << CtxOpenOp("cC"), EvalOp("k1", "Str", "total", FALSE, FALSE), CtxCloseOp >>],
    hooks |-> {"h1", "h2"}, api |-> << >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val"}, maxAbandoned |-> 1],

  \* Scenario 3 (D-5, D-6, MC-6): an actor moves h1 from the API tier to the
  \* client tier, sets both contexts and tears down while two evaluations run.
  hooks |-> [
    fibers |-> {"E1", "E2", "X"}, start |-> {"E1", "E2", "X"},
    prog |-> [f \in {"E1", "E2", "X"} |->
        IF f = "X" THEN << ClearApiOp, AddClientOp("h1"), SetGlobalOp("g1"), SetClientOp("c1"), TeardownOp >>
        ELSE IF f = "E1" THEN << EvalOp("k1", "Str", "total", FALSE, FALSE) >>
        ELSE << EvalOp("k1", "Str", "typed", FALSE, FALSE) >>],
    hooks |-> {"h1", "h2"}, api |-> << "h1" >>, client |-> << "h2" >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val"}, maxAbandoned |-> 1],

  \* Scenario 4 (D-9, D-11, MC-7, MC-9; D-8): one evaluation, one hook per tier,
  \* every leaf outcome, hook defects, one interruption.
  routing |-> [
    fibers |-> {"E1"}, start |-> {"E1"},
    prog |-> [f \in {"E1"} |-> << EvalOp("k1", "Str", "total", FALSE, FALSE) >>],
    hooks |-> {"h1", "h2"}, api |-> << "h1" >>, client |-> << "h2" >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val", "notFound", "throw", "undec"}, maxAbandoned |-> 1],

  \* Scenario 4 (D-10, MC-8): a forked reader reads one key twice inside a
  \* block, with one client hook whose after may die.
  txrecord |-> [
    fibers |-> {"P", "A"}, start |-> {"P"},
    prog |-> [f \in {"P", "A"} |->
        IF f = "P" THEN << TxOpenOp("T1", "Fail", 5), ForkOp("A"), JoinOp("A"), TxCloseOp >>
        ELSE << EvalOp("k1", "Str", "total", FALSE, FALSE), EvalOp("k1", "Str", "total", FALSE, FALSE) >>],
    hooks |-> {"h1", "h2"}, api |-> << >>, client |-> << "h1" >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val"}, maxAbandoned |-> 1],

  \* Scenario 5 (D-13, MC-10; the cap): two timed evaluations.
  call |-> [
    fibers |-> {"E1", "E2"}, start |-> {"E1", "E2"},
    prog |-> [f \in {"E1", "E2"} |-> << EvalOp("k1", "Str", "total", TRUE, FALSE) >>],
    hooks |-> {"h1", "h2"}, api |-> << >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val", "hang"}, maxAbandoned |-> 1],

  \* Scenario 5 liveness (D-14, MC-12): one timed evaluation in an
  \* uninterruptible region.
  callUnint |-> [
    fibers |-> {"E1"}, start |-> {"E1"},
    prog |-> [f \in {"E1"} |-> << EvalOp("k1", "Str", "total", TRUE, TRUE) >>],
    hooks |-> {"h1", "h2"}, api |-> << >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val", "hang"}, maxAbandoned |-> 1],

  \* Scenario 5 liveness control: the same evaluation, interruptible.
  callControl |-> [
    fibers |-> {"E1"}, start |-> {"E1"},
    prog |-> [f \in {"E1"} |-> << EvalOp("k1", "Str", "total", TRUE, FALSE) >>],
    hooks |-> {"h1", "h2"}, api |-> << >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val", "hang"}, maxAbandoned |-> 1],

  \* MC-11: two timed evaluations inside one block (awaited, so either may be
  \* interrupted), an API hook, the opener adding a client hook meanwhile.
  mc11 |-> [
    fibers |-> {"P", "E1", "E2"}, start |-> {"P"},
    prog |-> [f \in {"P", "E1", "E2"} |->
        IF f = "P" THEN << TxOpenOp("T1", "Fail", 8), ForkOp("E1"), ForkOp("E2"), AddClientOp("h2"),
                           AwaitOp("E1"), AwaitOp("E2"), TxCloseOp >>
        ELSE << EvalOp("k1", "Str", "total", TRUE, FALSE) >>],
    hooks |-> {"h1", "h2"}, api |-> << "h1" >>, client |-> << >>, types |-> AllTypes,
    keys |-> {"k1"}, flagTy |-> [k \in {"k1", "k2"} |-> "Str"],
    txIds |-> {"T1"}, overrides |-> NoOverrides({"T1"}), cacheOn |-> TRUE,
    outcomes |-> {"val", "throw", "hang"}, maxAbandoned |-> 1]
]

S == Setups[ProgName]

MCFibers          == S.fibers
MCStartAlive      == S.start
MCProg            == S.prog
MCHooks           == S.hooks
MCInitApiHooks    == S.api
MCInitClientHooks == S.client
MCHookTypes       == S.types
MCKeys            == S.keys
MCFlagTy          == [k \in S.keys |-> S.flagTy[k]]
MCTxIds           == S.txIds
MCTxOverrides     == [t \in S.txIds |-> [k \in S.keys |-> S.overrides[t][k]]]
MCCacheOn         == S.cacheOn
MCProvOutcomes    == S.outcomes
MCMaxAbandoned    == S.maxAbandoned

(***************************************************************************)
(* Counter-bounded fault wrappers                                           *)
(***************************************************************************)
Bump(c) == faults' = [faults EXCEPT ![c] = @ + 1]

MCBeforeHookDefect(f) ==
    /\ faults.defect < MaxDefects /\ "before" \in DefectStages
    /\ BeforeHookDefect(f) /\ Bump("defect")
MCAfterHookDefect(f) ==
    /\ faults.defect < MaxDefects /\ "after" \in DefectStages
    /\ AfterHookDefect(f) /\ Bump("defect")
MCErrorHookDefect(f) ==
    /\ faults.defect < MaxDefects /\ "error" \in DefectStages
    /\ ErrorHookDefect(f) /\ Bump("defect")
MCFinallyHookDefect(f) ==
    /\ faults.defect < MaxDefects /\ "finally" \in DefectStages
    /\ FinallyHookDefect(f) /\ Bump("defect")
MCGateStatusFlake(f) ==
    /\ faults.gate < MaxGateFlakes /\ GateStatusFlake(f) /\ Bump("gate")
MCGateRecheckFlake(f) ==
    /\ faults.gate < MaxGateFlakes /\ GateRecheckFlake(f) /\ Bump("gate")
MCInjectInterrupt(f) ==
    /\ faults.intr < MaxIntr /\ f \in IntrTargets
    /\ InjectInterrupt(f) /\ Bump("intr")
MCChangeFlag(k) ==
    /\ faults.flag < MaxFlagChanges /\ ChangeFlag(k) /\ Bump("flag")

\* A provider call hangs until released, or forever (fault); a hang may be
\* released (environment, FaultyProvider.release).
MCProviderHang(f) ==
    /\ "hang" \in ProvOutcomes /\ faults.hang < MaxHangs
    /\ (UntimedEnter(f, "hang") \/ DEnter(f, "hang"))
    /\ Bump("hang")
MCProviderRelease(f) ==
    /\ (UntimedRelease(f) \/ DRelease(f))
    /\ UNCHANGED faults

\* Every non-fault step of the caller fiber f: its program, its pipeline, and
\* entering the provider with a non-hanging outcome on the untimed path.
CallerStep(f) ==
    /\ \/ ProgramStep(f) \/ PipelineStep(f)
       \/ \E o \in ProvOutcomes \ {"hang"} : UntimedEnter(f, o)
    /\ UNCHANGED faults
\* The call fiber D: its own steps, and entering the provider with a
\* non-hanging outcome.
DFiberStep(f) ==
    /\ \/ DStep(f)
       \/ \E o \in ProvOutcomes \ {"hang"} : DEnter(f, o)
    /\ UNCHANGED faults
LFiberStep(f) == LStep(f) /\ UNCHANGED faults
TimerStep(f)  == TimerFire(f) /\ UNCHANGED faults

MCNext ==
    \/ \E f \in Fibers :
          \/ CallerStep(f) \/ DFiberStep(f) \/ LFiberStep(f) \/ TimerStep(f)
          \/ MCProviderHang(f) \/ MCProviderRelease(f)
          \/ MCBeforeHookDefect(f) \/ MCAfterHookDefect(f) \/ MCErrorHookDefect(f) \/ MCFinallyHookDefect(f)
          \/ MCGateStatusFlake(f) \/ MCGateRecheckFlake(f)
          \/ MCInjectInterrupt(f)
    \/ \E k \in Keys : MCChangeFlag(k)
    \/ (Terminated /\ UNCHANGED faults)

MCInit ==
    /\ Init
    /\ faults = [intr |-> 0, defect |-> 0, flag |-> 0, gate |-> 0, hang |-> 0]

MCSpec == MCInit /\ [][MCNext]_mcVars

FaultsOK ==
    /\ faults.intr <= MaxIntr /\ faults.defect <= MaxDefects /\ faults.flag <= MaxFlagChanges
    /\ faults.gate <= MaxGateFlakes /\ faults.hang <= MaxHangs

(***************************************************************************)
(* Liveness (BoundedWait, Scenario 5, D-14, MC-12)                          *)
(***************************************************************************)

\* Weak fairness per thread on its non-fault steps:
\*  - the caller fiber runs on the ZIO scheduler while it has a step to take;
\*  - D is forked onto the runtime (zio:ZIO.scala:493-501) and its provider call
\*    runs on the blocking pool (ProviderCalls.scala:43-44); a provider that has
\*    answered returns (DReturn is disabled while hung, so this fairness never
\*    makes a hung call return);
\*  - L is a race child started by raceFibersWith (zio:ZIO.scala:1435-1484);
\*  - the timer's sleep(d) completes (internal/Timeouts.scala:16).
\* No fairness on faults: interrupts, defects, flag changes, gate flakes, a
\* hang, or the release of a hang (a hung provider may never return).
Fairness ==
    \A f \in Fibers :
        /\ WF_mcVars(CallerStep(f))
        /\ WF_mcVars(DFiberStep(f))
        /\ WF_mcVars(LFiberStep(f))
        /\ WF_mcVars(TimerStep(f))

LiveSpec == MCSpec /\ Fairness

\* modeling-brief.md section 5: [](cPc[f] = Racing => <>(cPc[f] = Done)).
BoundedWait == \A f \in Fibers : (cl[f].cpc = "Racing") ~> (cl[f].cpc = "Done")

\* Premise check for the liveness runs: run with this as an INVARIANT instead
\* of the PROPERTY; TLC must report it violated, or BoundedWait holds vacuously.
NoRaceStarted == \A f \in Fibers : cl[f].cpc /= "Racing"

=============================================================================
