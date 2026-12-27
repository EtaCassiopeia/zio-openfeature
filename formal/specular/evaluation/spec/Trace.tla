--------------------------------- MODULE Trace --------------------------------
(***************************************************************************)
(* Trace validation for base.tla: replays one recorded run of the           *)
(* evaluation pipeline (instrumentation-spec.md) against base's actions.    *)
(*                                                                          *)
(* The run is one ndjson file in TraceProbe's line format                  *)
(* (core/src/test/scala/zio/openfeature/testkit/TraceProbe.scala:124-127):  *)
(* {"seq":n,"point":"<name>","arg":"",<"k":"v" string fields>}, written     *)
(* sorted by seq (TraceProbe.scala:118). seq is taken when the point is     *)
(* reached, so the file is one total order and one cursor l walks it.       *)
(*                                                                          *)
(* Replay is deterministic, so that a valid run has no dead branch (a dead  *)
(* branch fails PROPERTIES TraceMatched):                                   *)
(*  - every step a fiber takes with no point of its own (the hook-list      *)
(*    reads, the cache lookup and record, the cap check, the race, the call *)
(*    fiber's CAS and finalizer, the timer, the routing without a probe,    *)
(*    the tier, the block's close) is a silent step that fires as soon as   *)
(*    it is enabled, before the next line is consumed: the fiber runs it    *)
(*    right after its previous point;                                       *)
(*  - a fiber the recorder holds at a point ("hold":"true") takes no step   *)
(*    until the test's Resume line, except taking an interrupt;            *)
(*  - an API call the test makes (a mutator, a transaction or context       *)
(*    call, fork, join, an evaluation's start) takes effect at its own      *)
(*    line, which the test writes at the call: after waiting on whatever it *)
(*    waits on, so a step another fiber took before that line comes first.  *)
(* Lines with a "Setup" prefix give the constants; they come first.         *)
(***************************************************************************)
EXTENDS base, Json, IOUtils, TLC

JsonFile ==
    IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON
    ELSE "../traces/trace.ndjson"

RawLog == TLCEval(ndJsonDeserialize(JsonFile))

SetupPoints == {"SetupFiber", "SetupHook", "SetupApiHook", "SetupClientHook", "SetupKey", "SetupTx", "Setup"}

\* The run's lines, without the setup.
TraceLog == TLCEval(SelectSeq(RawLog, LAMBDA e : e.point \notin SetupPoints))

ASSUME Len(TraceLog) > 0

(***************************************************************************)
(* Line helpers                                                             *)
(***************************************************************************)
Fld(e, k, d) == IF k \in DOMAIN e THEN e[k] ELSE d
IsTrue(e, k) == Fld(e, k, "false") = "true"
\* Numbers in fields are strings (TraceProbe writes only strings).
Num(s) == CHOOSE i \in 0..64 : ToString(i) = s

SetupLines(p) == {RawLog[i] : i \in {j \in 1..Len(RawLog) : RawLog[j].point = p}}
SetupLine == CHOOSE e \in SetupLines("Setup") : TRUE

(***************************************************************************)
(* Constants derived from the trace (Trace.cfg substitutes them)            *)
(***************************************************************************)
TrFibers     == TLCEval({e.fiber : e \in SetupLines("SetupFiber")})
TrStart      == TLCEval({e.fiber : e \in {x \in SetupLines("SetupFiber") : IsTrue(x, "start")}})
TrHooks      == TLCEval({e.hook : e \in SetupLines("SetupHook")})
TrHookTypes  == TLCEval([h \in TrHooks |->
                    LET e == CHOOSE x \in SetupLines("SetupHook") : x.hook = h
                    IN {t \in FlagTypes : IsTrue(e, t)}])
TierList(p) ==
    LET ls == SetupLines(p)
        n  == Cardinality(ls)
    IN [i \in 1..n |-> (CHOOSE x \in ls : Num(x.pos) = i).hook]
TrApiHooks    == TLCEval(TierList("SetupApiHook"))
TrClientHooks == TLCEval(TierList("SetupClientHook"))
TrKeys       == TLCEval({e.key : e \in SetupLines("SetupKey")})
TrFlagTy     == TLCEval([k \in TrKeys |-> (CHOOSE x \in SetupLines("SetupKey") : x.key = k).ty])
\* Keys the TestFeatureProvider delegate holds; a read of another key is FLAG_NOT_FOUND.
TrPresent    == TLCEval({e.key : e \in {x \in SetupLines("SetupKey") : IsTrue(x, "present")}})
TrTxIds      == TLCEval({e.tx : e \in SetupLines("SetupTx")}
                        \cup {TraceLog[i].tx : i \in {j \in 1..Len(TraceLog) :
                                 TraceLog[j].point \in {"TxBegin", "TxRejected"}}})
TrOverrides  == TLCEval([t \in TrTxIds |-> [k \in TrKeys |->
                    IF \E x \in SetupLines("SetupTx") : x.tx = t /\ k \in DOMAIN x
                    THEN (CHOOSE x \in SetupLines("SetupTx") : x.tx = t /\ k \in DOMAIN x)[k]
                    ELSE "none"]])
TrCacheOn    == IsTrue(SetupLine, "cache")
TrMaxAbandoned == Num(SetupLine.maxAbandoned)
\* Every outcome the testkit's FaultyProvider can give a flag read (see Outcome).
TrOutcomes   == {"val", "notFound", "throw", "hang", "undec", "codedNR"}

\* Each fiber's program: its API-call lines in order (instrumentation-spec.md 1.3).
ProgPoints == {"EvalStart", "TxBegin", "TxRejected", "TxEnd", "CtxBegin", "CtxEnd", "Fork", "Join",
               "Await", "Observe", "AddApiHook", "AddHook", "ClearApiHooks", "ClearHooks",
               "SetGlobal", "SetClient", "Teardown"}
ProgLines(f) == SelectSeq(TraceLog, LAMBDA e : e.point \in ProgPoints /\ Fld(e, "fiber", NoVal) = f)
ToOp(e, i) ==
    CASE e.point = "EvalStart"     -> EvalOp(e.key, e.ty, e.tier, IsTrue(e, "timed"), IsTrue(e, "unint"))
      [] e.point = "TxBegin"       -> TxOpenOp(e.tx, e.policy, 0)
      [] e.point = "TxRejected"    -> TxOpenOp(e.tx, "Fail", i + 1)     \* resumes at the next call
      [] e.point = "TxEnd"         -> TxCloseOp
      [] e.point = "CtxBegin"      -> CtxOpenOp(e.ctx)
      [] e.point = "CtxEnd"        -> CtxCloseOp
      [] e.point = "Fork"          -> ForkOp(e.child)
      [] e.point = "Join"          -> JoinOp(e.child)
      [] e.point = "Await"         -> AwaitOp(e.child)
      [] e.point = "Observe"       -> ObserveOp
      [] e.point = "AddApiHook"    -> AddApiOp(e.hook)
      [] e.point = "AddHook"       -> AddClientOp(e.hook)
      [] e.point = "ClearApiHooks" -> ClearApiOp
      [] e.point = "ClearHooks"    -> ClearClientOp
      [] e.point = "SetGlobal"     -> SetGlobalOp(e.ctx)
      [] e.point = "SetClient"     -> SetClientOp(e.ctx)
      [] e.point = "Teardown"      -> TeardownOp
TrProg == TLCEval([f \in TrFibers |->
              LET pl == ProgLines(f) IN [i \in 1..Len(pl) |-> ToOp(pl[i], i)]])

(***************************************************************************)
(* The testkit's provider (testkit/.../FaultyProvider.scala)                *)
(***************************************************************************)
\* FaultyProvider's op for a flag read of type ty (FaultyProvider.scala:112-145).
OpOf(ty) == IF ty = "Bool" THEN "EvaluateBoolean" ELSE "EvaluateString"
ProvOps  == {"EvaluateString", "EvaluateBoolean"}

\* A scripted fault as a leaf outcome (modeling-brief.md 3.3). Succeed calls the
\* TestFeatureProvider delegate: the flag's value (or TYPE_MISMATCH for a read
\* as another type, base ProviderAnswer), or FLAG_NOT_FOUND for a key it does
\* not hold. HangUntilReleased calls the delegate once released. Throw of an
\* Error escapes the SDK's client (it catches Exception only): a failure at the
\* call site. ThrowNotReady throws the SDK's ProviderNotReadyError, which the
\* client catches and reports as the details' code: PROVIDER_NOT_READY.
Outcome(fault, k) ==
    CASE fault = "Succeed"           -> IF k \in TrPresent THEN "val" ELSE "notFound"
      [] fault = "Throw"             -> "throw"
      [] fault = "ThrowNotReady"     -> "codedNR"
      [] fault = "HangUntilReleased" -> "hang"
      [] fault = "WrongBox"          -> "undec"

(***************************************************************************)
(* Trace variables                                                          *)
(***************************************************************************)
VARIABLES
    l,           \* the cursor: the next line of TraceLog
    hc,          \* [Fibers -> BOOLEAN]: the caller fiber is held at a point
    hd,          \* [Fibers -> {"none","CallStarting","CallForked"}]: the call fiber D is held there
    mark,        \* [Fibers -> {"none","StatusGate"}]: the caller passed StatusGate, the check is next
    tScript,     \* [ProvOps -> Seq(fault)]: FaultyProvider's scripts (FaultyProvider.scala:178-183, :244-249)
    tCalls,      \* [ProvOps -> Nat]: calls entered (FaultyProvider.entered, :190)
    relPending,  \* fibers whose hung call a Release reached and that have not woken
    tTimer,      \* fibers whose timer a TestClock adjustment reached and that has not fired
    tres         \* [Fibers -> snapshot]: the result the fiber's last block close returned

traceVars == <<l, hc, hd, mark, tScript, tCalls, relPending, tTimer, tres>>
allVars   == <<vars, traceVars>>

NoSnap == [tx |-> NoVal, snap |-> [k \in Keys |-> NoEntry]]

logline == TraceLog[l]
IsLine(p) == l <= Len(TraceLog) /\ logline.point = p
LineFiber == logline.fiber
StepTrace == l' = l + 1

TraceInit ==
    /\ Init
    /\ l = 1
    /\ hc = [f \in Fibers |-> FALSE]
    /\ hd = [f \in Fibers |-> "none"]
    /\ mark = [f \in Fibers |-> "none"]
    /\ tScript = [o \in ProvOps |-> << "Succeed" >>]          \* no script: delegate (:244-246)
    /\ tCalls = [o \in ProvOps |-> 0]
    /\ relPending = {}
    /\ tTimer = {}
    /\ tres = [f \in Fibers |-> NoSnap]

(***************************************************************************)
(* Silent steps (no line): each fires as soon as it is enabled              *)
(***************************************************************************)

\* The next scripted fault of op is taken when a call enters (FaultyProvider.scala:244-249):
\* the head, and the last entry repeats.
TakeFault(op) ==
    /\ tScript' = [tScript EXCEPT ![op] = IF Len(@) > 1 THEN Tail(@) ELSE @]
    /\ tCalls' = [tCalls EXCEPT ![op] = @ + 1]
NextFault(op) == Head(tScript[op])

(***************************************************************************)
(* When the two hook-list reads run (OBS-1). HookPipeline.scala:27-28 have  *)
(* no point: they lie between ContextMerged and the next caller point, and  *)
(* an actor's mutation line can fall in that gap, before the reads or after *)
(* them. The hooks the evaluation runs later show the list it composed, so  *)
(* each read waits for the first step at which the refs agree with that     *)
(* list; with no evidence (no hook line before the evaluation ends) it runs *)
(* at once, as every other silent step does.                                *)
(***************************************************************************)
\* The index of f's next EvalEnd line at or after the cursor (one past the end if none).
NextEvalEnd(f) ==
    LET S == {i \in l..Len(TraceLog) : TraceLog[i].point = "EvalEnd" /\ Fld(TraceLog[i], "fiber", NoVal) = f}
    IN IF S = {} THEN Len(TraceLog) + 1 ELSE CHOOSE i \in S : \A j \in S : i <= j

\* f's remaining lines of this evaluation that show the list it composed.
StageLines(f) ==
    SelectSeq(SubSeq(TraceLog, l, NextEvalEnd(f) - 1),
              LAMBDA e : Fld(e, "fiber", NoVal) = f
                         /\ e.point \in {"BeforeHooks", "TransactionLookup", "HookFinally"})

\* The list those lines show. "exact": TransactionLookup comes first (no stage:
\* the list is empty, HookPipeline.scala:46), or the finally stage ran over every
\* hook in reverse (Hook.scala:228-231). "suffix": a finallyAfter died, so the
\* stage stopped early (D-9) and only the list's tail is known. "none": no evidence.
ObsList(f) ==
    LET sl  == StageLines(f)
        fin == SelectSeq(sl, LAMBDA e : e.point = "HookFinally")
        rev == [i \in 1..Len(fin) |-> fin[Len(fin) + 1 - i].hook]
    IN IF sl = << >> THEN [kind |-> "none", hs |-> << >>]
       ELSE IF Head(sl).point = "TransactionLookup" THEN [kind |-> "exact", hs |-> << >>]
       ELSE IF fin = << >> THEN [kind |-> "none", hs |-> << >>]
       ELSE IF \E i \in 1..Len(fin) : IsTrue(fin[i], "dies") THEN [kind |-> "suffix", hs |-> rev]
       ELSE [kind |-> "exact", hs |-> rev]

\* The API tier read now can start the list the evaluation shows.
ApiReadFits(f) ==
    LET o == ObsList(f)
        a == SelectSeq(apiHooks, LAMBDA h : ev[f].ty \in HookTypes[h])
    IN o.kind = "exact" => (Len(a) <= Len(o.hs) /\ SubSeq(o.hs, 1, Len(a)) = a)

\* The client tier read now completes the list the evaluation shows.
ClientReadFits(f) ==
    LET o  == ObsList(f)
        hs == Compose(ev[f].snapApi, clientHooks, ev[f].ty)
    IN CASE o.kind = "exact"  -> hs = o.hs
         [] o.kind = "suffix" -> Len(hs) >= Len(o.hs) /\ SubSeq(hs, Len(hs) - Len(o.hs) + 1, Len(hs)) = o.hs
         [] OTHER             -> TRUE

\* The caller's steps with no point. TakeInterrupt also runs while the caller is
\* held: an interrupt ends the hold's await (instrumentation-spec.md 3.4).
SilentCaller(f) ==
    \/ /\ ~hc[f]
       /\ \/ ReadApiHooks(f) /\ ApiReadFits(f)
          \/ ReadClientHooks(f) /\ ClientReadFits(f)
          \/ ServeOverride(f) \/ OverrideTypeMismatch(f)
          \/ CacheHit(f) \/ CacheHitNotServable(f) \/ CacheMiss(f)
          \/ CapReject(f) \/ CapPassStartRace(f)
          \/ RaceLeftWins(f) \/ RaceReturnLeft(f) \/ RaceRightWins(f) \/ RaceReturnRight(f)
          \/ AbandonCas1(f) \/ AbandonCas2(f)
          \/ UntimedReturn(f)
          \/ TxRecord(f)
          \/ ReturnWithoutHooks(f) \/ TypedFailureTypeMismatch(f) \/ TypedFailureOther(f)
          \/ AfterDefectHandler(f)
          \/ Serve(f)
          \/ TxRestore(f)
          \/ EndFiber(f)
       /\ UNCHANGED traceVars
    \* Evaluator.gated's status check after the StatusGate point (Evaluator.scala:106, :79-95).
    \/ /\ ~hc[f] /\ mark[f] = "StatusGate"
       /\ GateStatusPass(f) \/ GateStatusReject(f)
       /\ mark' = [mark EXCEPT ![f] = "none"]
       /\ UNCHANGED <<l, hc, hd, tScript, tCalls, relPending, tTimer, tres>>
    \* The untimed call's blocking thunk enters the provider (ProviderCalls.scala:43-44).
    \/ /\ ~hc[f] /\ At(f, "UntimedEnter")
       /\ LET op == OpOf(ev[f].ty) IN
          /\ UntimedEnter(f, Outcome(NextFault(op), ev[f].key))
          /\ TakeFault(op)
       /\ UNCHANGED <<l, hc, hd, mark, relPending, tTimer, tres>>
    \* transactionEither's close: the restore, then toResult (FeatureFlagsLive.scala:266-267).
    \/ /\ ~hc[f]
       /\ TxResult(f)
       /\ tres' = [tres EXCEPT ![f] = [tx |-> Head(scopes[f]).tx, snap |-> cache[Head(scopes[f]).tx]]]
       /\ UNCHANGED <<l, hc, hd, mark, tScript, tCalls, relPending, tTimer>>
    \* A Reuse body's close returns enclosing.toResult (FeatureFlagsLive.scala:260).
    \/ /\ ~hc[f]
       /\ TxCloseReuse(f)
       /\ tres' = [tres EXCEPT ![f] = [tx |-> Head(scopes[f]).tx, snap |-> cache[Head(scopes[f]).tx]]]
       /\ UNCHANGED <<l, hc, hd, mark, tScript, tCalls, relPending, tTimer>>
    \/ /\ TakeInterrupt(f) \/ TakeInterruptInRace(f)
       /\ hc' = [hc EXCEPT ![f] = FALSE]
       /\ mark' = [mark EXCEPT ![f] = "none"]
       /\ UNCHANGED <<l, hd, tScript, tCalls, relPending, tTimer, tres>>

\* The call fiber D. Its interrupt runs during a hold at CallStarting (interruptible)
\* but not at CallForked (inside .uninterruptible, Evaluator.scala:279).
SilentCallFiber(f) ==
    \/ /\ hd[f] = "none"
       /\ DCasRunning(f) \/ DCasSkipped(f) \/ DReturn(f) \/ DFin(f)
       /\ UNCHANGED traceVars
    \/ /\ hd[f] /= "CallForked"
       /\ DInterruptedAtStart(f) \/ DTakeInterrupt(f)
       /\ hd' = [hd EXCEPT ![f] = "none"]
       /\ UNCHANGED <<l, hc, mark, tScript, tCalls, relPending, tTimer, tres>>
    \* Inside the region, once the CallForked point (and its hold) is behind D:
    \* the provider is entered (Evaluator.scala:279; base DEnter needs InRegion).
    \/ /\ hd[f] = "none"
       /\ LET op == OpOf(cl[f].ty) IN
          /\ DEnter(f, Outcome(NextFault(op), cl[f].key))
          /\ TakeFault(op)
       /\ UNCHANGED <<l, hc, hd, mark, relPending, tTimer, tres>>

SilentRaceChild(f) == LStep(f) /\ UNCHANGED traceVars

\* A TestClock adjustment past the timeout wakes the timer (internal/Timeouts.scala:16).
SilentTimer(f) ==
    /\ f \in tTimer
    /\ TimerFire(f)
    /\ tTimer' = tTimer \ {f}
    /\ UNCHANGED <<l, hc, hd, mark, tScript, tCalls, relPending, tres>>

\* FaultyProvider.release unparks every call that entered before it (FaultyProvider.scala:226-231).
SilentWake(f) ==
    /\ f \in relPending
    /\ UntimedRelease(f) \/ DRelease(f)
    /\ relPending' = relPending \ {f}
    /\ UNCHANGED <<l, hc, hd, mark, tScript, tCalls, tTimer, tres>>

SilentAny ==
    \E f \in Fibers :
        \/ SilentCaller(f) \/ SilentCallFiber(f) \/ SilentRaceChild(f)
        \/ SilentTimer(f) \/ SilentWake(f)

(***************************************************************************)
(* Line wrappers: match the line, run the base action, check the post-state *)
(***************************************************************************)

\* A point's hold: the recorder holds the fiber after writing the line.
HoldCaller(f) == hc' = [hc EXCEPT ![f] = IsTrue(logline, "hold")]

\* The trace variables a wrapper leaves alone ("hc" when it sets the hold).
KeepTrace(except) ==
    /\ "hc" \notin except => UNCHANGED hc
    /\ UNCHANGED <<hd, tScript, tCalls, relPending, tTimer, tres>>
    /\ "mark" \notin except => UNCHANGED mark

\* --- the API calls (FeatureFlags) ---

\* ff.<type>/<type>Details/<type>OrDefault is called (Evaluator.scala:479-504):
\* the call's parameters are the line's; effectiveContext reads the global context (:66).
EvalStartLine ==
    /\ IsLine("EvalStart")
    /\ LET f == LineFiber IN
       /\ StartEval(f)
       /\ ev'[f].key = logline.key /\ ev'[f].ty = logline.ty /\ ev'[f].tier = logline.tier
       /\ ev'[f].timed = IsTrue(logline, "timed") /\ ev'[f].unint = IsTrue(logline, "unint")
    /\ KeepTrace({}) /\ StepTrace

\* The evaluation returned to the caller (an onExit on the call, so an interrupted
\* caller writes it too): its exit, the value served, the code where visible.
EvalEndLine ==
    /\ IsLine("EvalEnd")
    /\ LET f   == LineFiber
           out == ev[f].final
       IN /\ At(f, "EvDone")
          /\ CASE logline.exit = "success" ->
                     /\ out.kind \in {"val", "dflt"}
                     /\ out.val = logline.value
                     /\ "code" \in DOMAIN logline => out.code = logline.code
               [] logline.exit = "failure"   -> out.kind = "fail" /\ out.code = logline.code
               [] logline.exit = "die"       -> out.kind = "die"
               [] logline.exit = "interrupt" -> out.kind = "intr"
               [] OTHER                      -> FALSE
          /\ FinishEval(f)
    /\ KeepTrace({}) /\ StepTrace

\* The first effect inside transaction(...)'s body: a new state under locally
\* (FeatureFlagsLive.scala:262-266), or Reuse's enclosing state (:256-260).
TxBeginLine ==
    /\ IsLine("TxBegin")
    /\ LET f == LineFiber IN
       \/ /\ TxOpenFresh(f)
          /\ RefGet(txRef'[f], FrTxInit) = logline.tx
       \/ /\ TxOpenReuse(f)
          /\ logline.policy = "Reuse"
    /\ KeepTrace({}) /\ StepTrace

\* transaction(...) failed with NestedTransactionNotAllowed (FeatureFlagsLive.scala:252-255).
TxRejectedLine ==
    /\ IsLine("TxRejected")
    /\ TxOpenNestedFail(LineFiber)
    /\ KeepTrace({}) /\ StepTrace

\* transaction(...) returned: the entries of the result it returned, one field per
\* key ("<key>": the value or "none"; "<key>.coded": the entry carries an error code).
SnapMatches(s, e) ==
    \A k \in Keys :
        LET v == Fld(e, k, "none") IN
        IF v = "none" THEN ~s[k].has
        ELSE s[k].has /\ s[k].val = v /\ s[k].err = IsTrue(e, k \o ".coded")
TxEndLine ==
    /\ IsLine("TxEnd")
    /\ LET f == LineFiber IN
       /\ tres[f].tx /= NoVal
       /\ "tx" \in DOMAIN logline => tres[f].tx = logline.tx
       /\ SnapMatches(tres[f].snap, logline)
       /\ tres' = [tres EXCEPT ![f] = NoSnap]
    /\ UNCHANGED vars
    /\ UNCHANGED <<hc, hd, mark, tScript, tCalls, relPending, tTimer>>
    /\ StepTrace

\* The first effect inside withContext's body (FeatureFlagsLive.scala:237-240).
CtxBeginLine ==
    /\ IsLine("CtxBegin")
    /\ LET f == LineFiber IN
       /\ CtxOpen(f)
       /\ RefGet(ctxRef'[f], FrCtxInit) = logline.ctx
    /\ KeepTrace({}) /\ StepTrace

\* withContext returned: locally's restore has run (zio:FiberRef.scala:560-575).
CtxEndLine ==
    /\ IsLine("CtxEnd")
    /\ CtxClose(LineFiber)
    /\ KeepTrace({}) /\ StepTrace

\* Written immediately before .fork.
ForkLine ==
    /\ IsLine("Fork")
    /\ ForkChild(LineFiber)
    /\ CurOp(LineFiber).child = logline.child
    /\ KeepTrace({}) /\ StepTrace

\* Written after join returns.
JoinLine ==
    /\ IsLine("Join")
    /\ JoinChild(LineFiber)
    /\ KeepTrace({}) /\ StepTrace

\* Written after await returns: the child's exit.
AwaitLine ==
    /\ IsLine("Await")
    /\ LET f == LineFiber
           c == CurOp(f).child
       IN /\ AwaitChild(f)
          /\ (alive[c] = "interrupted") = (logline.exit = "interrupt")
    /\ KeepTrace({}) /\ StepTrace

\* inTransaction and transactionEvaluations (FeatureFlagsLive.scala:271-284),
\* written after they return.
ObserveLine ==
    /\ IsLine("Observe")
    /\ LET f   == LineFiber
           cur == RefGet(txRef[f], FrTxInit)
       IN /\ ObserveTx(f)
          /\ (cur /= FrTxInit) = IsTrue(logline, "inTx")
          /\ cur /= FrTxInit => SnapMatches(cache[cur], logline)
    /\ KeepTrace({}) /\ StepTrace

AddApiHookLine ==
    /\ IsLine("AddApiHook")
    /\ AddZioApiHook(LineFiber)
    /\ apiHooks'[Len(apiHooks')] = logline.hook
    /\ KeepTrace({}) /\ StepTrace
AddHookLine ==
    /\ IsLine("AddHook")
    /\ AddHook(LineFiber)
    /\ clientHooks'[Len(clientHooks')] = logline.hook
    /\ KeepTrace({}) /\ StepTrace
ClearApiHooksLine ==
    /\ IsLine("ClearApiHooks") /\ ClearZioApiHooks(LineFiber) /\ KeepTrace({}) /\ StepTrace
ClearHooksLine ==
    /\ IsLine("ClearHooks") /\ ClearHooks(LineFiber) /\ KeepTrace({}) /\ StepTrace
SetGlobalLine ==
    /\ IsLine("SetGlobal") /\ SetGlobalContext(LineFiber) /\ globalCtx' = logline.ctx
    /\ KeepTrace({}) /\ StepTrace
SetClientLine ==
    /\ IsLine("SetClient") /\ SetClientContext(LineFiber) /\ clientCtx' = logline.ctx
    /\ KeepTrace({}) /\ StepTrace
\* The FeatureFlags scope's close returned: teardown (FeatureFlagsLive.scala:1228-1261) as one step.
TeardownLine ==
    /\ IsLine("Teardown") /\ Teardown(LineFiber) /\ KeepTrace({}) /\ StepTrace

\* --- the probe points (internal/EvaluationProbe.scala:25-76) ---

\* Evaluator.scala:493, after effectiveContext's client and fiber-local reads (:67-70).
ContextMergedLine ==
    /\ IsLine("ContextMerged")
    /\ LET f == LineFiber IN
       /\ ReadClientContext(f)
       /\ HoldCaller(f)
    /\ KeepTrace({"hc"}) /\ StepTrace

\* HookPipeline.scala:69, the stage entered (finallyCtxRef made, onExit installed).
BeforeHooksLine ==
    /\ IsLine("BeforeHooks")
    /\ LET f == LineFiber IN
       /\ EnterHookStage(f)
       /\ HoldCaller(f)
    /\ KeepTrace({"hc"}) /\ StepTrace

\* Evaluator.scala:132, then transactionRef.get (fiber-local).
TransactionLookupLine ==
    /\ IsLine("TransactionLookup")
    /\ LET f == LineFiber IN
       /\ TransactionLookup(f)
       /\ HoldCaller(f)
    /\ KeepTrace({"hc"}) /\ StepTrace

\* Evaluator.scala:106: the point; the status check (:79-95) is the next step.
StatusGateLine ==
    /\ IsLine("StatusGate")
    /\ LET f == LineFiber IN
       /\ At(f, "GateStatus")
       /\ mark' = [mark EXCEPT ![f] = "StatusGate"]
       /\ HoldCaller(f)
    /\ UNCHANGED vars
    /\ UNCHANGED <<hd, tScript, tCalls, relPending, tTimer, tres>>
    /\ StepTrace

\* Evaluator.scala:274 on the call fiber D (it inherits the caller's tag).
CallStartingLine ==
    /\ IsLine("CallStarting")
    /\ LET f == LineFiber IN
       /\ DCallStarting(f)
       /\ hd' = [hd EXCEPT ![f] = IF IsTrue(logline, "hold") THEN "CallStarting" ELSE "none"]
    /\ UNCHANGED <<hc, mark, tScript, tCalls, relPending, tTimer, tres>>
    /\ StepTrace

\* Evaluator.scala:279 on D, the region's first effect (timed), or :303 on the
\* caller (untimed). Which thread wrote it follows from where each one is: D
\* right before the region, or the caller at the untimed call. (The caller's
\* evaluation may already have ended when its abandoned D gets there.)
CallForkedLine ==
    /\ IsLine("CallForked")
    /\ LET f == LineFiber IN
       \/ /\ DEnterRegion(f)
          /\ hd' = [hd EXCEPT ![f] = IF IsTrue(logline, "hold") THEN "CallForked" ELSE "none"]
          /\ UNCHANGED <<hc, mark, tScript, tCalls, relPending, tTimer, tres>>
       \/ /\ UntimedCallForked(f)
          /\ HoldCaller(f)
          /\ UNCHANGED <<hd, mark, tScript, tCalls, relPending, tTimer, tres>>
    /\ StepTrace

\* Evaluator.scala:247, the caller has the call's outcome.
CallReturnedLine ==
    /\ IsLine("CallReturned")
    /\ LET f == LineFiber IN
       /\ CallReturnedFailure(f) \/ CallReturnedUndecodable(f) \/ CallReturnedAnswer(f)
       /\ HoldCaller(f)
    /\ KeepTrace({"hc"}) /\ StepTrace

\* Evaluator.scala:417-420.
DecodedLine ==
    /\ IsLine("Decoded")
    /\ LET f == LineFiber IN
       /\ DecodedPromoteNotReady(f) \/ DecodedResolution(f)
       /\ HoldCaller(f)
    /\ KeepTrace({"hc"}) /\ StepTrace

\* Evaluator.scala:107 (no swap: the gate is assumed).
GateRecheckedLine ==
    /\ IsLine("GateRechecked")
    /\ LET f == LineFiber IN
       /\ GateRecheckPass(f)
       /\ HoldCaller(f)
    /\ KeepTrace({"hc"}) /\ StepTrace

\* HookPipeline.scala:122.
AfterHooksLine ==
    /\ IsLine("AfterHooks")
    /\ LET f == LineFiber IN
       /\ CleanResolution(f)
       /\ HoldCaller(f)
    /\ KeepTrace({"hc"}) /\ StepTrace

\* HookPipeline.scala:103 (a typed failure) or :111 (an error-coded resolution).
ErrorHooksLine ==
    /\ IsLine("ErrorHooks")
    /\ LET f == LineFiber IN
       /\ ErrorProbe(f) \/ CodedResolution(f)
       /\ HoldCaller(f)
    /\ KeepTrace({"hc"}) /\ StepTrace

\* HookPipeline.scala:146, in the stage's uninterruptible onExit.
FinallyAfterLine ==
    /\ IsLine("FinallyAfter")
    /\ LET f == LineFiber IN
       /\ FinallyProbe(f)
       /\ HoldCaller(f)
    /\ KeepTrace({"hc"}) /\ StepTrace

\* --- the trace hook's stage calls (Hook.scala:208-231, one line per hook call) ---

\* The hook at the stage's index is the line's; "dies" makes it die.
HookAt(f) == ev[f].hooks[ev[f].hi]

\* before: the merged context it is given carries the labels of the three
\* contexts read (Evaluator.scala:66-70): "g", "c", "s".
HookBeforeLine ==
    /\ IsLine("HookBefore")
    /\ LET f == LineFiber IN
       /\ At(f, "Before") /\ HookAt(f) = logline.hook
       /\ ev[f].snapG = logline.g /\ ev[f].snapC = logline.c /\ ev[f].scoped = logline.s
       /\ IF IsTrue(logline, "dies") THEN BeforeHookDefect(f) ELSE BeforeHook(f)
    /\ KeepTrace({}) /\ StepTrace

\* after: the resolution's value.
HookAfterLine ==
    /\ IsLine("HookAfter")
    /\ LET f == LineFiber IN
       /\ At(f, "After") /\ HookAt(f) = logline.hook
       /\ ev[f].eres.val = logline.value
       /\ IF IsTrue(logline, "dies") THEN AfterHookDefect(f) ELSE AfterHook(f)
    /\ KeepTrace({}) /\ StepTrace

\* error: the code of what it is given (a failure's toErrorCode, a resolution's
\* code, GENERAL for a defect).
ErrorCodeSeen(e) ==
    CASE e.route = "typed" -> ErrCode(e.efail)
      [] e.route = "coded" -> e.eres.code
      [] OTHER             -> "GENERAL"
HookErrorLine ==
    /\ IsLine("HookError")
    /\ LET f == LineFiber IN
       /\ At(f, "ErrorStage") /\ HookAt(f) = logline.hook
       /\ ErrorCodeSeen(ev[f]) = logline.code
       /\ IF IsTrue(logline, "dies") THEN ErrorHookDefect(f) ELSE ErrorHook(f)
    /\ KeepTrace({}) /\ StepTrace

\* finallyAfter: the details it is given ("dvalue"/"dcode", or "dnone").
DetailsMatch(d, e) ==
    IF IsTrue(e, "dnone") THEN d.kind = "None"
    ELSE /\ d.kind \in {"res", "TM", "GEN"}
         /\ d.val = e.dvalue
         /\ d.code = Fld(e, "dcode", "none")
HookFinallyLine ==
    /\ IsLine("HookFinally")
    /\ LET f == LineFiber IN
       /\ At(f, "Finally") /\ HookAt(f) = logline.hook
       /\ DetailsMatch(ev[f].fdetails, logline)
       /\ IF IsTrue(logline, "dies") THEN FinallyHookDefect(f) ELSE FinallyHook(f)
    /\ KeepTrace({}) /\ StepTrace

\* --- the environment the test drives ---

\* The recorder's hold at the fiber's last point is completed (written before completing it).
\* A hold at CallStarting is always D's; one at CallForked is D's when D is held there,
\* whether or not its caller's evaluation has ended meanwhile (a timeout or an interrupt
\* ends it while D stays held inside the region).
ResumeLine ==
    /\ IsLine("Resume")
    /\ LET f == LineFiber IN
       IF logline.at = "CallStarting" \/ (logline.at = "CallForked" /\ hd[f] = "CallForked")
       THEN /\ hd' = [hd EXCEPT ![f] = "none"] /\ UNCHANGED hc
       ELSE /\ hc' = [hc EXCEPT ![f] = FALSE] /\ UNCHANGED hd
    /\ UNCHANGED vars
    /\ UNCHANGED <<mark, tScript, tCalls, relPending, tTimer, tres>>
    /\ StepTrace

\* Written immediately before fiber.interruptFork(target): the target is parked at
\* a hold or in a call, so the interrupt reaches it where it is.
InterruptLine ==
    /\ IsLine("Interrupt")
    /\ InjectInterrupt(logline.target)
    /\ KeepTrace({}) /\ StepTrace

\* TestFeatureProvider.setFlag under the provider's lock (instrumentation-spec.md 3.3).
FlagChangeLine ==
    /\ IsLine("FlagChange")
    /\ ChangeFlag(logline.key)
    /\ provVal'[logline.key] = logline.value
    /\ KeepTrace({}) /\ StepTrace

\* Written immediately before FaultyProvider.release: every call hung so far wakes.
ReleaseLine ==
    /\ IsLine("Release")
    /\ relPending' = {f \in Fibers : ev[f].uhung \/ cl[f].hung}
    /\ UNCHANGED vars
    /\ UNCHANGED <<hc, hd, mark, tScript, tCalls, tTimer, tres>>
    /\ StepTrace

\* Written immediately before TestClock.adjust past the timeout.
ClockAdjustLine ==
    /\ IsLine("ClockAdjust")
    /\ tTimer' = {f \in Fibers : cl[f].timer = "Sleeping"}
    /\ UNCHANGED vars
    /\ UNCHANGED <<hc, hd, mark, tScript, tCalls, relPending, tres>>
    /\ StepTrace

\* FaultyProvider.script(op, faults*): one line per fault ("pos" 1 starts a new script).
ScriptLine ==
    /\ IsLine("Script")
    /\ logline.op \in ProvOps
    /\ tScript' = [tScript EXCEPT ![logline.op] =
                      IF Num(logline.pos) = 1 THEN << logline.fault >> ELSE Append(@, logline.fault)]
    /\ UNCHANGED vars
    /\ UNCHANGED <<hc, hd, mark, tCalls, relPending, tTimer, tres>>
    /\ StepTrace

\* The test reads Evaluator.abandonedCallCount (Evaluator.scala:34).
AbandonedLine ==
    /\ IsLine("Abandoned")
    /\ abandoned = Num(logline.n)
    /\ UNCHANGED vars
    /\ UNCHANGED <<hc, hd, mark, tScript, tCalls, relPending, tTimer, tres>>
    /\ StepTrace

\* The test reads FaultyProvider.entered(op) (FaultyProvider.scala:190).
EnteredLine ==
    /\ IsLine("Entered")
    /\ tCalls[logline.op] = Num(logline.n)
    /\ UNCHANGED vars
    /\ UNCHANGED <<hc, hd, mark, tScript, tCalls, relPending, tTimer, tres>>
    /\ StepTrace

LineStep ==
    \/ EvalStartLine \/ EvalEndLine
    \/ TxBeginLine \/ TxRejectedLine \/ TxEndLine \/ CtxBeginLine \/ CtxEndLine
    \/ ForkLine \/ JoinLine \/ AwaitLine \/ ObserveLine
    \/ AddApiHookLine \/ AddHookLine \/ ClearApiHooksLine \/ ClearHooksLine
    \/ SetGlobalLine \/ SetClientLine \/ TeardownLine
    \/ ContextMergedLine \/ BeforeHooksLine \/ TransactionLookupLine \/ StatusGateLine
    \/ CallStartingLine \/ CallForkedLine \/ CallReturnedLine \/ DecodedLine \/ GateRecheckedLine
    \/ AfterHooksLine \/ ErrorHooksLine \/ FinallyAfterLine
    \/ HookBeforeLine \/ HookAfterLine \/ HookErrorLine \/ HookFinallyLine
    \/ ResumeLine \/ InterruptLine \/ FlagChangeLine \/ ReleaseLine \/ ClockAdjustLine
    \/ ScriptLine \/ AbandonedLine \/ EnteredLine

\* Silent steps first: a line is consumed only once no silent step is enabled.
TraceNext ==
    \/ SilentAny
    \/ /\ ~ENABLED SilentAny
       /\ LineStep
    \/ /\ l > Len(TraceLog)
       /\ UNCHANGED allVars

TraceSpec == TraceInit /\ [][TraceNext]_allVars /\ WF_allVars(TraceNext)

TraceMatched == <>(l > Len(TraceLog))

TraceAlias ==
    [l     |-> l,
     len   |-> Len(TraceLog),
     line  |-> IF l <= Len(TraceLog) THEN logline ELSE [point |-> "DONE"],
     pc    |-> [f \in Fibers |-> ev[f].pc],
     cpc   |-> [f \in Fibers |-> cl[f].cpc],
     dpc   |-> [f \in Fibers |-> cl[f].dpc],
     held  |-> hc, heldD |-> hd]

=============================================================================
