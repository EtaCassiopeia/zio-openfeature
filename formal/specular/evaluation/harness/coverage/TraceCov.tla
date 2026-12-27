------------------------------ MODULE TraceCov ------------------------------
(***************************************************************************)
(* Coverage only (harness/validate_traces.py), never a verdict: Trace.tla's *)
(* step relation with each step labelled in `took` by every action of base  *)
(* Next whose formula the step satisfies (base.tla:1242-1295), evaluated on *)
(* the step's own pre- and post-state, and the full match reported as a     *)
(* violation of CovNotDone, so that TLC dumps an accepting behaviour (BFS:  *)
(* a shortest one) for harness/coverage.py.  Run only on traces that        *)
(* Trace.cfg accepted; the step relation is Trace.tla's, unchanged.         *)
(***************************************************************************)
EXTENDS Trace

VARIABLE took

\* The 90 actions of Next with a fiber parameter (base.tla, ProgramStep .. FaultStep); ChangeFlag(k)
\* and Terminated are the other two.
FiberActs == {
    "StartEval",
    "TxOpenFresh",
    "TxOpenNestedFail",
    "TxOpenReuse",
    "TxRestore",
    "TxResult",
    "TxCloseReuse",
    "CtxOpen",
    "CtxClose",
    "ForkChild",
    "JoinChild",
    "AwaitChild",
    "ObserveTx",
    "AddZioApiHook",
    "AddHook",
    "ClearZioApiHooks",
    "ClearHooks",
    "SetGlobalContext",
    "SetClientContext",
    "Teardown",
    "EndFiber",
    "ReadClientContext",
    "ReadApiHooks",
    "ReadClientHooks",
    "EnterHookStage",
    "BeforeHook",
    "TransactionLookup",
    "ServeOverride",
    "OverrideTypeMismatch",
    "CacheHit",
    "CacheHitNotServable",
    "CacheMiss",
    "GateStatusPass",
    "GateStatusReject",
    "UntimedCallForked",
    "UntimedReturn",
    "CapReject",
    "CapPassStartRace",
    "RaceLeftWins",
    "RaceReturnLeft",
    "RaceRightWins",
    "RaceReturnRight",
    "AbandonCas1",
    "AbandonCas2",
    "CallReturnedFailure",
    "CallReturnedUndecodable",
    "CallReturnedAnswer",
    "DecodedPromoteNotReady",
    "DecodedResolution",
    "GateRecheckPass",
    "TxRecord",
    "ReturnWithoutHooks",
    "TypedFailureTypeMismatch",
    "TypedFailureOther",
    "ErrorProbe",
    "CodedResolution",
    "CleanResolution",
    "ErrorHook",
    "AfterHook",
    "AfterDefectHandler",
    "FinallyProbe",
    "FinallyHook",
    "Serve",
    "FinishEval",
    "TakeInterrupt",
    "TakeInterruptInRace",
    "DInterruptedAtStart",
    "DCallStarting",
    "DTakeInterrupt",
    "DCasRunning",
    "DCasSkipped",
    "DEnterRegion",
    "DReturn",
    "DFin",
    "LForkD",
    "LInterruptedAtStart",
    "LJoinDone",
    "LInterrupted",
    "TimerFire",
    "UntimedEnter",
    "DEnter",
    "UntimedRelease",
    "DRelease",
    "BeforeHookDefect",
    "AfterHookDefect",
    "ErrorHookDefect",
    "FinallyHookDefect",
    "GateStatusFlake",
    "GateRecheckFlake",
    "InjectInterrupt"
}

Holds(a, f) ==
    CASE a = "StartEval" -> StartEval(f)
      [] a = "TxOpenFresh" -> TxOpenFresh(f)
      [] a = "TxOpenNestedFail" -> TxOpenNestedFail(f)
      [] a = "TxOpenReuse" -> TxOpenReuse(f)
      [] a = "TxRestore" -> TxRestore(f)
      [] a = "TxResult" -> TxResult(f)
      [] a = "TxCloseReuse" -> TxCloseReuse(f)
      [] a = "CtxOpen" -> CtxOpen(f)
      [] a = "CtxClose" -> CtxClose(f)
      [] a = "ForkChild" -> ForkChild(f)
      [] a = "JoinChild" -> JoinChild(f)
      [] a = "AwaitChild" -> AwaitChild(f)
      [] a = "ObserveTx" -> ObserveTx(f)
      [] a = "AddZioApiHook" -> AddZioApiHook(f)
      [] a = "AddHook" -> AddHook(f)
      [] a = "ClearZioApiHooks" -> ClearZioApiHooks(f)
      [] a = "ClearHooks" -> ClearHooks(f)
      [] a = "SetGlobalContext" -> SetGlobalContext(f)
      [] a = "SetClientContext" -> SetClientContext(f)
      [] a = "Teardown" -> Teardown(f)
      [] a = "EndFiber" -> EndFiber(f)
      [] a = "ReadClientContext" -> ReadClientContext(f)
      [] a = "ReadApiHooks" -> ReadApiHooks(f)
      [] a = "ReadClientHooks" -> ReadClientHooks(f)
      [] a = "EnterHookStage" -> EnterHookStage(f)
      [] a = "BeforeHook" -> BeforeHook(f)
      [] a = "TransactionLookup" -> TransactionLookup(f)
      [] a = "ServeOverride" -> ServeOverride(f)
      [] a = "OverrideTypeMismatch" -> OverrideTypeMismatch(f)
      [] a = "CacheHit" -> CacheHit(f)
      [] a = "CacheHitNotServable" -> CacheHitNotServable(f)
      [] a = "CacheMiss" -> CacheMiss(f)
      [] a = "GateStatusPass" -> GateStatusPass(f)
      [] a = "GateStatusReject" -> GateStatusReject(f)
      [] a = "UntimedCallForked" -> UntimedCallForked(f)
      [] a = "UntimedReturn" -> UntimedReturn(f)
      [] a = "CapReject" -> CapReject(f)
      [] a = "CapPassStartRace" -> CapPassStartRace(f)
      [] a = "RaceLeftWins" -> RaceLeftWins(f)
      [] a = "RaceReturnLeft" -> RaceReturnLeft(f)
      [] a = "RaceRightWins" -> RaceRightWins(f)
      [] a = "RaceReturnRight" -> RaceReturnRight(f)
      [] a = "AbandonCas1" -> AbandonCas1(f)
      [] a = "AbandonCas2" -> AbandonCas2(f)
      [] a = "CallReturnedFailure" -> CallReturnedFailure(f)
      [] a = "CallReturnedUndecodable" -> CallReturnedUndecodable(f)
      [] a = "CallReturnedAnswer" -> CallReturnedAnswer(f)
      [] a = "DecodedPromoteNotReady" -> DecodedPromoteNotReady(f)
      [] a = "DecodedResolution" -> DecodedResolution(f)
      [] a = "GateRecheckPass" -> GateRecheckPass(f)
      [] a = "TxRecord" -> TxRecord(f)
      [] a = "ReturnWithoutHooks" -> ReturnWithoutHooks(f)
      [] a = "TypedFailureTypeMismatch" -> TypedFailureTypeMismatch(f)
      [] a = "TypedFailureOther" -> TypedFailureOther(f)
      [] a = "ErrorProbe" -> ErrorProbe(f)
      [] a = "CodedResolution" -> CodedResolution(f)
      [] a = "CleanResolution" -> CleanResolution(f)
      [] a = "ErrorHook" -> ErrorHook(f)
      [] a = "AfterHook" -> AfterHook(f)
      [] a = "AfterDefectHandler" -> AfterDefectHandler(f)
      [] a = "FinallyProbe" -> FinallyProbe(f)
      [] a = "FinallyHook" -> FinallyHook(f)
      [] a = "Serve" -> Serve(f)
      [] a = "FinishEval" -> FinishEval(f)
      [] a = "TakeInterrupt" -> TakeInterrupt(f)
      [] a = "TakeInterruptInRace" -> TakeInterruptInRace(f)
      [] a = "DInterruptedAtStart" -> DInterruptedAtStart(f)
      [] a = "DCallStarting" -> DCallStarting(f)
      [] a = "DTakeInterrupt" -> DTakeInterrupt(f)
      [] a = "DCasRunning" -> DCasRunning(f)
      [] a = "DCasSkipped" -> DCasSkipped(f)
      [] a = "DEnterRegion" -> DEnterRegion(f)
      [] a = "DReturn" -> DReturn(f)
      [] a = "DFin" -> DFin(f)
      [] a = "LForkD" -> LForkD(f)
      [] a = "LInterruptedAtStart" -> LInterruptedAtStart(f)
      [] a = "LJoinDone" -> LJoinDone(f)
      [] a = "LInterrupted" -> LInterrupted(f)
      [] a = "TimerFire" -> TimerFire(f)
      [] a = "UntimedEnter" -> \E o \in ProvOutcomes : UntimedEnter(f, o)
      [] a = "DEnter" -> \E o \in ProvOutcomes : DEnter(f, o)
      [] a = "UntimedRelease" -> UntimedRelease(f)
      [] a = "DRelease" -> DRelease(f)
      [] a = "BeforeHookDefect" -> BeforeHookDefect(f)
      [] a = "AfterHookDefect" -> AfterHookDefect(f)
      [] a = "ErrorHookDefect" -> ErrorHookDefect(f)
      [] a = "FinallyHookDefect" -> FinallyHookDefect(f)
      [] a = "GateStatusFlake" -> GateStatusFlake(f)
      [] a = "GateRecheckFlake" -> GateRecheckFlake(f)
      [] a = "InjectInterrupt" -> InjectInterrupt(f)

NoTook == [acts |-> {}, kind |-> "init", point |-> "", fiber |-> ""]

CovInit == TraceInit /\ took = NoTook

\* kind "line": the step consumed line l (its point and fiber); "silent": a step with no line.
CovNext ==
    /\ l <= Len(TraceLog)
    /\ TraceNext
    /\ took' = [acts  |-> {<<a, f>> \in FiberActs \X Fibers : Holds(a, f)}
                          \cup {<<"ChangeFlag", k>> : k \in {k2 \in Keys : ChangeFlag(k2)}},
                kind  |-> IF l' > l THEN "line" ELSE "silent",
                point |-> IF l' > l THEN logline.point ELSE "",
                fiber |-> IF l' > l /\ "fiber" \in DOMAIN logline THEN logline.fiber ELSE ""]

\* Violated once every line is matched: the dumped trace is the accepting behaviour.
CovNotDone == l <= Len(TraceLog)
=============================================================================
