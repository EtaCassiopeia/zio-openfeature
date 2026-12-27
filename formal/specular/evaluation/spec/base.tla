--------------------------------- MODULE base ---------------------------------
(***************************************************************************)
(* The evaluation pipeline of one FeatureFlagsLive instance, zio-openfeature *)
(* at 91bf199: the context and hook-list reads, the hook stages and their   *)
(* routing, the transaction cache and its two FiberRefs, and the timed      *)
(* provider call with its abandoned-call state machine.                     *)
(*                                                                          *)
(* Category B (concurrent runtime). Each user fiber runs a fixed program    *)
(* (constant Prog). An evaluation is a per-fiber program counter (ev[f].pc) *)
(* split at the atomic units of modeling-brief.md section 1.4. A timed call *)
(* adds three more fibers per evaluation, folded into cl[f]: the race's     *)
(* left child L (disconnect), its daemon D (the provider call) and the      *)
(* timer R.                                                                  *)
(*                                                                          *)
(* Citations: paths are relative to core/src/main/scala/zio/openfeature/    *)
(* unless stated; "zio:" cites ZIO 2.1.27 sources (zio_3-2.1.27-sources).   *)
(* Out of scope and assumed (guidance): the gate's internals (one step that *)
(* answers or fails ProviderNotReady), value decoding (servable iff same    *)
(* type), ClientEvaluator (a leaf), the swap/shutdown protocol beyond       *)
(* teardown's clears, registry propagation, events, Java SDK hooks.         *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets, ZioFiberRefs

CONSTANTS
    Fibers,           \* user fibers (strings)
    Hooks,            \* hook ids
    Keys,             \* flag keys
    TxIds,            \* transaction states (one per TransactionState.make)
    Prog,             \* [Fibers -> Seq(Op)]: each fiber's program
    StartAlive,       \* fibers running at Init; the others start when forked
    InitApiHooks,     \* zioApiHooksRef at Init (Seq(Hooks))
    InitClientHooks,  \* hooksRef at Init (Seq(Hooks))
    HookTypes,        \* [Hooks -> SUBSET FlagTypes]: supportedFlagTypes (stable, D-7 is CR)
    FlagTy,           \* [Keys -> FlagTypes]: the type the provider serves the key as
    TxOverrides,      \* [TxIds -> [Keys -> {"none"} \cup FlagTypes]]: the override's value type
    CacheOn,          \* TransactionState.cacheEvaluations (Transaction.scala:69)
    ProvOutcomes,     \* the leaf outcomes the provider may give (section 3.3)
    MaxAbandoned      \* maxAbandonedCalls (Evaluator.scala:256)

FlagTypes   == {"Str", "Bool"}
ProvValues  == {"v1", "v2"}        \* the provider's current value of a key
OverrideVal == "ov"                \* every override's value
DefaultVal  == "dflt"              \* the caller's default
GlobalEmpty == "g0"                \* EvaluationContext.empty in globalContextRef
ClientEmpty == "c0"                \* EvaluationContext.empty in clientContextRef
FrTxInit    == "None"              \* transactionRef's initial value (FeatureFlagsState.scala:33)
FrCtxInit   == "e"                 \* fiberContextRef's initial value (FeatureFlagsState.scala:32)
NoVal       == "-"

(***************************************************************************)
(* Programs. One uniform record shape per op, so that TLC compares like     *)
(* with like.                                                               *)
(***************************************************************************)
Op(kind, key, ty, tier, timed, unint, tx, pol, skip, child, val, hook) ==
    [op |-> kind, key |-> key, ty |-> ty, tier |-> tier, timed |-> timed,
     unint |-> unint, tx |-> tx, pol |-> pol, skip |-> skip, child |-> child,
     val |-> val, hook |-> hook]

\* ff.<type>/ff.<type>Details (typed tier) or ff.<type>OrDefault (total tier);
\* timed = an evaluation timeout applies (Evaluator.scala:487-491);
\* unint = the caller runs it inside an uninterruptible region (D-14).
EvalOp(k, ty, tier, timed, unint) == Op("eval", k, ty, tier, timed, unint, NoVal, NoVal, 0, NoVal, NoVal, NoVal)
\* transaction(...) / transactionEither(...): skip is the program index right
\* after the matching TxCloseOp (where a NestedTransactionNotAllowed resumes).
TxOpenOp(t, pol, skip) == Op("txOpen", NoVal, NoVal, NoVal, FALSE, FALSE, t, pol, skip, NoVal, NoVal, NoVal)
TxCloseOp           == Op("txClose", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, NoVal, NoVal)
CtxOpenOp(v)        == Op("ctxOpen", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, v, NoVal)
CtxCloseOp          == Op("ctxClose", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, NoVal, NoVal)
ForkOp(c)           == Op("fork", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, c, NoVal, NoVal)
JoinOp(c)           == Op("join", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, c, NoVal, NoVal)
AwaitOp(c)          == Op("await", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, c, NoVal, NoVal)
ObserveOp           == Op("observe", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, NoVal, NoVal)
AddApiOp(h)         == Op("addApi", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, NoVal, h)
AddClientOp(h)      == Op("addClient", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, NoVal, h)
ClearApiOp          == Op("clearApi", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, NoVal, NoVal)
ClearClientOp       == Op("clearClient", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, NoVal, NoVal)
SetGlobalOp(v)      == Op("setGlobal", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, v, NoVal)
SetClientOp(v)      == Op("setClient", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, v, NoVal)
TeardownOp          == Op("teardown", NoVal, NoVal, NoVal, FALSE, FALSE, NoVal, NoVal, 0, NoVal, NoVal, NoVal)

(***************************************************************************)
(* Records                                                                  *)
(***************************************************************************)
\* A transaction cache entry, TransactionState.Cached (Transaction.scala:115):
\* ty is the type the entry was read as (the wire box), err whether the
\* recorded resolution carries an error code (Transaction.scala:93).
NoEntry == [has |-> FALSE, val |-> NoVal, ty |-> NoVal, err |-> FALSE, src |-> NoVal]
Entry(v, ty, err, src) == [has |-> TRUE, val |-> v, ty |-> ty, err |-> err, src |-> src]

\* An outcome inside the pipeline: kind "ok" (a FlagResolution, code "none" or
\* an ErrorCode), "fail" (a typed EvaluationError, err), "undec" (the provider
\* answered a value that does not decode, Evaluator.scala:328-332), "intr".
Res(kind, v, code, err) == [kind |-> kind, val |-> v, code |-> code, err |-> err]
NoRes == Res("none", NoVal, "none", "none")

\* The pipeline's exit cause (Cause: Fail/Die/Interrupt nodes) or success.
Cz(ok, fail, die, intr, err) == [ok |-> ok, fail |-> fail, die |-> die, intr |-> intr, err |-> err]
CzNone    == Cz(FALSE, FALSE, FALSE, FALSE, "none")
CzOk      == Cz(TRUE, FALSE, FALSE, FALSE, "none")
CzFail(e) == Cz(FALSE, TRUE, FALSE, FALSE, e)
CzDie     == Cz(FALSE, FALSE, TRUE, FALSE, "none")
CzIntr    == Cz(FALSE, FALSE, FALSE, TRUE, "none")

\* What a caller gets: a value, the default with a code, a typed failure, a
\* defect, or an interruption.
Out(kind, v, code) == [kind |-> kind, val |-> v, code |-> code]
NoOut == Out("none", NoVal, "none")

\* finallyAfter's details (HookPipeline.scala:145): Some(resolution) on a
\* success exit, else the third slot of finallyCtxRef.
Det(kind, v, code) == [kind |-> kind, val |-> v, code |-> code]
NoDet == Det("unset", NoVal, "none")

Ran0 == [b |-> 0, a |-> 0, e |-> 0, fi |-> 0]

IdleEv ==
    [pc |-> "Idle", key |-> NoVal, ty |-> NoVal, tier |-> NoVal, timed |-> FALSE, unint |-> FALSE,
     snapG |-> NoVal, snapC |-> NoVal, seenCtx |-> {}, tornCtx |-> FALSE, scoped |-> NoVal,
     snapApi |-> << >>, snapClient |-> << >>, seenHooks |-> {}, tornHooks |-> FALSE,
     hooks |-> << >>, composed |-> FALSE, nohooks |-> FALSE, hi |-> 0, ran |-> << >>,
     tx |-> NoVal, txMiss |-> FALSE,
     eres |-> NoRes, efail |-> "none", answered |-> FALSE,
     slot |-> "None", route |-> "none", cz |-> CzNone,
     errStarted |-> FALSE, stageEntered |-> FALSE,
     intrPending |-> FALSE, interrupted |-> FALSE,
     bdefect |-> FALSE, adefect |-> FALSE, edefect |-> FALSE, fdefect |-> FALSE,
     fdetails |-> NoDet,
     callStarted |-> FALSE, entered |-> FALSE, uout |-> NoVal, uhung |-> FALSE,
     callRes |-> NoRes, passedRecheck |-> FALSE, recorded |-> FALSE, recVal |-> NoVal,
     final |-> NoOut]

\* Per-evaluation timed call (Evaluator.scala:252-301). call is the per-call
\* AtomicInteger (FeatureFlagsLive.scala:1310-1314); cpc the caller's race
\* steps; L, D and the timer are the race's fibers.
IdleCall ==
    [call |-> "None", cpc |-> "None", cmode |-> "none", win |-> "None",
     lState |-> "None", lIntr |-> FALSE, timer |-> "None",
     dpc |-> "None", dIntr |-> FALSE, dUnint |-> FALSE,
     out |-> NoVal, hung |-> FALSE, dExit |-> NoRes,
     started |-> FALSE, entered |-> FALSE, abDone |-> FALSE,
     key |-> NoVal, ty |-> NoVal]

VARIABLES
    apiHooks,     \* state.zioApiHooksRef (FeatureFlagsLive.scala:755-762)
    clientHooks,  \* state.hooksRef (FeatureFlagsLive.scala:743-750)
    globalCtx,    \* state.globalContextRef (FeatureFlagsState.scala:30)
    clientCtx,    \* state.clientContextRef (FeatureFlagsState.scala:31)
    status,       \* "Ready" | "ShuttingDown": what the assumed gate reads (Evaluator.scala:79-95)
    provVal,      \* [Keys -> ProvValues]: the provider's current value
    cache,        \* [TxIds -> [Keys -> Entry]]: TransactionState.evaluated (Transaction.scala:67)
    blockState,   \* [TxIds -> {"unopened","open","closed"}]: the transaction block
    result,       \* [TxIds -> [Keys -> Entry]]: the toResult snapshot (Transaction.scala:99-106)
    abandoned,    \* Evaluator.abandonedCalls (Evaluator.scala:31)
    alive,        \* [Fibers -> {"unborn","running","done","interrupted"}]
    pi,           \* [Fibers -> Nat]: index of the fiber's next program op
    txRef,        \* [Fibers -> Seq(StackEntry)]: transactionRef's per-fiber stack
    ctxRef,       \* [Fibers -> Seq(StackEntry)]: fiberContextRef's per-fiber stack
    scopes,       \* [Fibers -> Seq(scope)]: open locally/Reuse scopes of the program;
                  \* a scope keeps the legit set from before its block (.legit)
    legitTx,      \* [Fibers -> SUBSET]: tx values f may hold: inherited by fork, or set by
                  \* a block of f that has not ended (FiberIsolation)
    legitCtx,     \* [Fibers -> SUBSET]: the same for scoped contexts
    ev,           \* [Fibers -> evaluation record]
    cl,           \* [Fibers -> timed-call record]
    servedLog,    \* clean values served to callers inside a transaction
    recLog,       \* records into a transaction, with what their caller was served
    lateUses,     \* uses of a transaction whose block is not open (NoTxAfterBlock)
    nestLog       \* nested transaction decisions (NestedPolicyConformance)

hookVars == <<apiHooks, clientHooks>>
ctxVars  == <<globalCtx, clientCtx>>
envVars  == <<status, provVal>>
txVars   == <<cache, blockState, result>>
progVars == <<alive, pi, scopes>>
refVars  == <<txRef, ctxRef, legitTx, legitCtx>>
histVars == <<servedLog, recLog, lateUses, nestLog>>
vars == <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, ev, cl, histVars>>

\* Only ev changes.
EvOnly == UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, cl, histVars>>
\* Only cl changes.
ClOnly == UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, ev, histVars>>

(***************************************************************************)
(* Helpers                                                                  *)
(***************************************************************************)
Alive(f)   == alive[f] = "running"
HasOp(f)   == pi[f] <= Len(Prog[f])
CurOp(f)   == Prog[f][pi[f]]
AtOp(f, k) == Alive(f) /\ ev[f].pc = "Idle" /\ HasOp(f) /\ CurOp(f).op = k
At(f, p)   == Alive(f) /\ ev[f].pc = p
Step(f)    == pi' = [pi EXCEPT ![f] = @ + 1]

\* zio:internal/FiberRuntime.scala:1110 drains the inbox before every step and
\* :327-332 replaces the current effect when the fiber is interruptible: at an
\* interruptible step boundary with an interrupt pending, the next step of the
\* caller is the interruption (TakeInterrupt), not its normal step.
Proceeds(f) == ~ev[f].intrPending \/ ev[f].unint

\* HookPipeline.scala:34: (apiHooks ++ currentHooks ++ extraHooks)
\* .filter(_.supportedFlagTypes.contains(flagType)); extraHooks is Nil.
Compose(api, client, ty) == SelectSeq(api \o client, LAMBDA h : ty \in HookTypes[h])

\* The innermost transaction-related scope of the program, if any.
TxScopes(f) == SelectSeq(scopes[f], LAMBDA s : s.kind \in {"tx", "txRestored", "reuse"})

\* FeatureFlagError.toErrorCode (FeatureFlagError.scala:138-153).
ErrCode(e) ==
    CASE e = "TM"       -> "TYPE_MISMATCH"        \* :140 TypeMismatch
      [] e = "OTM"      -> "TYPE_MISMATCH"        \* :152 OverrideTypeMismatch
      [] e = "NotReady" -> "PROVIDER_NOT_READY"   \* :144 ProviderNotReady
      [] OTHER          -> "GENERAL"              \* :147 ProviderError (throw, timeout, cap)

\* The provider's answer to a read of key k as type ty (the leaf).
\* "val": the flag's current value, or TYPE_MISMATCH for a read as another
\* type (section 3.3); a released hang answers like "val".
ProviderAnswer(k, ty, o) ==
    CASE o \in {"val", "hang"} ->
              IF ty = FlagTy[k] THEN Res("ok", provVal[k], "none", "none")
              ELSE Res("ok", DefaultVal, "TYPE_MISMATCH", "none")
      [] o = "notFound" -> Res("ok", DefaultVal, "FLAG_NOT_FOUND", "none")
      [] o = "codedNR"  -> Res("ok", DefaultVal, "PROVIDER_NOT_READY", "none")
      [] o = "throw"    -> Res("fail", NoVal, "none", "PE")
      [] o = "undec"    -> Res("undec", NoVal, "none", "none")

\* FeatureFlags.totalResolution (FeatureFlags.scala:312-360) over the
\* pipeline's exit z and its resolution r.
TotalServed(z, r) ==
    IF z.intr /\ ~z.fail /\ ~z.die THEN Out("intr", NoVal, "none")      \* :324 isInterruptedOnly
    ELSE IF z.fail THEN Out("dflt", DefaultVal, ErrCode(z.err))          \* :326-329 failureOption
    ELSE IF z.die THEN Out("dflt", DefaultVal, "GENERAL")                \* :330-341 a defect
    ELSE IF r.code /= "none" THEN Out("dflt", DefaultVal, r.code)        \* :347-356 an error code
    ELSE Out("val", r.val, "none")                                       \* :357-358 clean

\* Evaluator.evaluateWithDetails (Evaluator.scala:455-474): the typed tier.
\* A cause with a Fail surfaces that failure in the error channel.
TypedServed(z, r) ==
    IF z.intr /\ ~z.fail /\ ~z.die THEN Out("intr", NoVal, "none")
    ELSE IF z.fail THEN Out("fail", NoVal, ErrCode(z.err))
    ELSE IF z.die THEN Out("die", NoVal, "none")
    ELSE IF r.code /= "none" THEN Out("fail", NoVal, r.code)             \* :469-471 promoted
    ELSE Out("val", r.val, "none")                                       \* :472

\* finallyAfter's details as the total tier would serve them.
DetailsAsServed(d) ==
    CASE d.kind = "res" /\ d.code = "none" -> Out("val", d.val, "none")
      [] d.kind = "res"                    -> Out("dflt", DefaultVal, d.code)
      [] d.kind = "TM"                     -> Out("dflt", DefaultVal, "TYPE_MISMATCH")
      [] d.kind = "GEN"                    -> Out("dflt", DefaultVal, "GENERAL")
      [] OTHER                             -> Out("none", NoVal, "none")

SlotDetails(s) ==
    CASE s = "TM"  -> Det("TM", DefaultVal, "TYPE_MISMATCH")   \* HookPipeline.scala:98-101
      [] s = "GEN" -> Det("GEN", DefaultVal, "GENERAL")        \* HookPipeline.scala:126-129
      [] OTHER     -> Det("None", NoVal, "none")               \* HookPipeline.scala:68, :90

\* The `error` stage's completion (HookPipeline.scala:70-140) given the route
\* and whether a hook's error died (defect).
ErrorStageExit(e, defect) ==
    CASE e.route = "typed" ->
              \* tapBoth f(e) *> failCause(c) (zio:ZIO.scala:2058-2062): a defect in f
              \* replaces the typed failure (D-11a)
              IF defect THEN CzDie ELSE CzFail(e.efail)
      [] e.route = "coded" ->
              \* tapBoth g(a).as(a): a defect in g replaces the resolution (D-11b)
              IF defect THEN CzDie ELSE CzOk
      [] OTHER ->
              \* before/after defect: refailCause(cause [++ errCause]) (:80-83, :132-135)
              CzDie

UnwindTarget(e) == IF e.stageEntered THEN "FinallyProbe" ELSE "Serve"

\* The pc's at which the caller takes a pending interrupt (all pipeline steps
\* except the uninterruptible onExit cleanup FinallyProbe/Finally, the
\* blocking provider thunk UntimedInProvider, and EvDone). The race is
\* handled by TakeInterruptInRace.
InterruptiblePCs ==
    {"ReadClientCtx", "ReadApiHooks", "ReadClientHooks", "EnterStage", "Before",
     "TxLookup", "TxPath", "GateStatus", "UntimedCall", "UntimedEnter", "CapCheck",
     "CallReturned", "Decoded", "GateRecheck", "TxRecord", "EvalReturned",
     "ErrorProbe", "ErrorStage", "After", "AfterDefect", "Serve"}

StagePCs == {"Before", "TxLookup", "TxPath", "GateStatus", "UntimedCall", "UntimedEnter",
             "UntimedInProvider", "CapCheck", "Racing", "CallReturned", "Decoded",
             "GateRecheck", "TxRecord", "EvalReturned", "ErrorProbe", "ErrorStage",
             "After", "AfterDefect", "FinallyProbe", "Finally", "Serve", "EvDone"}

\* Scenario 3 history: a mutation adds the new state of both refs to the
\* seen set of every evaluation that is between its two reads.
NoteHooks(e, a, c) == IF e.pc = "ReadClientHooks" THEN [e EXCEPT !.seenHooks = @ \cup {<<a, c>>}] ELSE e
NoteCtx(e, g, c)   == IF e.pc = "ReadClientCtx" THEN [e EXCEPT !.seenCtx = @ \cup {<<g, c>>}] ELSE e

(***************************************************************************)
(* Init                                                                     *)
(***************************************************************************)
Init ==
    /\ apiHooks = InitApiHooks
    /\ clientHooks = InitClientHooks
    /\ globalCtx = GlobalEmpty
    /\ clientCtx = ClientEmpty
    /\ status = "Ready"
    /\ provVal = [k \in Keys |-> "v1"]
    /\ cache = [t \in TxIds |-> [k \in Keys |-> NoEntry]]
    /\ blockState = [t \in TxIds |-> "unopened"]
    /\ result = [t \in TxIds |-> [k \in Keys |-> NoEntry]]
    /\ abandoned = 0
    /\ alive = [f \in Fibers |-> IF f \in StartAlive THEN "running" ELSE "unborn"]
    /\ pi = [f \in Fibers |-> 1]
    /\ txRef = [f \in Fibers |-> << >>]     \* FiberRef.make: no entry, the initial value
    /\ ctxRef = [f \in Fibers |-> << >>]
    /\ scopes = [f \in Fibers |-> << >>]
    /\ legitTx = [f \in Fibers |-> {FrTxInit}]
    /\ legitCtx = [f \in Fibers |-> {FrCtxInit}]
    /\ ev = [f \in Fibers |-> IdleEv]
    /\ cl = [f \in Fibers |-> IdleCall]
    /\ servedLog = {}
    /\ recLog = {}
    /\ lateUses = {}
    /\ nestLog = {}

(***************************************************************************)
(* Program steps: the client API around evaluations                         *)
(***************************************************************************)

\* FeatureFlagsLive.transactionEither (FeatureFlagsLive.scala:242-269), not nested.
TxOpenFresh(f) ==
    /\ AtOp(f, "txOpen")
    /\ RefGet(txRef[f], FrTxInit) = FrTxInit                     \* :251 read; :262 None
    /\ LET t   == CurOp(f).tx
           new == RefUpdateAs(txRef[f], f, t)                    \* :266 locally's set (zio:FiberRef.scala:532-539)
       IN /\ blockState[t] = "unopened"
          /\ blockState' = [blockState EXCEPT ![t] = "open"]     \* :265 TransactionState.make
          /\ txRef' = [txRef EXCEPT ![f] = new]
          \* zio:FiberRef.scala:560-575: the restore uses the entry captured before the set
          /\ scopes' = [scopes EXCEPT ![f] = << [kind |-> "tx", tx |-> t, saved |-> SavedOf(txRef[f], new),
                                                 legit |-> legitTx[f]] >> \o @]
          /\ legitTx' = [legitTx EXCEPT ![f] = @ \cup {t}]
    /\ Step(f)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, cache, result, abandoned, alive, ctxRef, legitCtx, ev, cl, histVars>>

\* :252-255 nested under Fail: fails with NestedTransactionNotAllowed before
\* the body runs; the program resumes after the matching close.
TxOpenNestedFail(f) ==
    /\ AtOp(f, "txOpen")
    /\ CurOp(f).pol = "Fail"
    /\ LET cur == RefGet(txRef[f], FrTxInit) IN                  \* :251
       /\ cur /= FrTxInit                                        \* :252 Some(enclosing)
       /\ pi' = [pi EXCEPT ![f] = CurOp(f).skip]
       /\ nestLog' = nestLog \cup {[f |-> f, tx |-> cur, pol |-> "Fail",
                                    open |-> blockState[cur] = "open",
                                    legit |-> cur \in legitTx[f], outcome |-> "rejected"]}
       /\ lateUses' = IF blockState[cur] = "open" THEN lateUses
                      ELSE lateUses \cup {[tx |-> cur, f |-> f, use |-> "nested"]}
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, alive, scopes, refVars, ev, cl, servedLog, recLog>>

\* :256-260 nested under Reuse: no new state, no locally; the body runs under
\* the enclosing state.
TxOpenReuse(f) ==
    /\ AtOp(f, "txOpen")
    /\ CurOp(f).pol = "Reuse"
    /\ LET cur == RefGet(txRef[f], FrTxInit) IN                  \* :251
       /\ cur /= FrTxInit                                        \* :252
       /\ scopes' = [scopes EXCEPT ![f] = << [kind |-> "reuse", tx |-> cur, saved |-> "noop",
                                              legit |-> legitTx[f]] >> \o @]
       /\ nestLog' = nestLog \cup {[f |-> f, tx |-> cur, pol |-> "Reuse",
                                    open |-> blockState[cur] = "open",
                                    legit |-> cur \in legitTx[f], outcome |-> "reused"]}
       /\ lateUses' = IF blockState[cur] = "open" THEN lateUses
                      ELSE lateUses \cup {[tx |-> cur, f |-> f, use |-> "nested"]}
    /\ Step(f)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, alive, refVars, ev, cl, servedLog, recLog>>

\* :266 locally's restore, under uninterruptibleMask (zio:FiberRef.scala:560-575).
\* The block has ended for f: f may again hold only what it could before it.
TxRestore(f) ==
    /\ AtOp(f, "txClose")
    /\ scopes[f] /= << >> /\ Head(scopes[f]).kind = "tx"
    /\ LET s == Head(scopes[f]) IN
       /\ txRef' = [txRef EXCEPT ![f] = Restore(@, f, s.saved)]
       /\ scopes' = [scopes EXCEPT ![f] = << [s EXCEPT !.kind = "txRestored"] >> \o Tail(@)]
       /\ legitTx' = [legitTx EXCEPT ![f] = s.legit]
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, alive, pi, ctxRef, legitCtx, ev, cl, histVars>>

\* :267 txState.toResult(result): the snapshot (Transaction.scala:99-106).
TxResult(f) ==
    /\ AtOp(f, "txClose")
    /\ scopes[f] /= << >> /\ Head(scopes[f]).kind = "txRestored"
    /\ LET t == Head(scopes[f]).tx IN
       /\ result' = [result EXCEPT ![t] = cache[t]]
       /\ blockState' = [blockState EXCEPT ![t] = "closed"]
    /\ scopes' = [scopes EXCEPT ![f] = Tail(@)]
    /\ Step(f)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, cache, abandoned, alive, refVars, ev, cl, histVars>>

\* :260 enclosing.toResult after a Reuse body: a read of the enclosing state.
TxCloseReuse(f) ==
    /\ AtOp(f, "txClose")
    /\ scopes[f] /= << >> /\ Head(scopes[f]).kind = "reuse"
    /\ scopes' = [scopes EXCEPT ![f] = Tail(@)]
    /\ Step(f)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, alive, refVars, ev, cl, histVars>>

\* FeatureFlagsLive.withContext (FeatureFlagsLive.scala:237-240): get, then
\* locally(current.merge(ctx)); the op's val labels the merged context.
CtxOpen(f) ==
    /\ AtOp(f, "ctxOpen")
    /\ LET v   == CurOp(f).val
           new == RefUpdateAs(ctxRef[f], f, v)                   \* :239 locally's set
       IN /\ ctxRef' = [ctxRef EXCEPT ![f] = new]
          /\ scopes' = [scopes EXCEPT ![f] = << [kind |-> "ctx", tx |-> NoVal, saved |-> SavedOf(ctxRef[f], new),
                                                 legit |-> legitCtx[f]] >> \o @]
          /\ legitCtx' = [legitCtx EXCEPT ![f] = @ \cup {v}]
    /\ Step(f)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, alive, txRef, legitTx, ev, cl, histVars>>

\* :239 locally's restore (zio:FiberRef.scala:560-575). When f had an entry
\* before the block, the restore is setFiberRef(old), which rewrites f's own
\* head entry (zio:FiberRefs.scala:300-304): a parent joining f later takes
\* that value unless the parent wrote the head (zio:FiberRefs.scala:196-208).
CtxClose(f) ==
    /\ AtOp(f, "ctxClose")
    /\ scopes[f] /= << >> /\ Head(scopes[f]).kind = "ctx"
    /\ ctxRef' = [ctxRef EXCEPT ![f] = Restore(@, f, Head(scopes[f]).saved)]
    /\ scopes' = [scopes EXCEPT ![f] = Tail(@)]
    /\ legitCtx' = [legitCtx EXCEPT ![f] = Head(scopes[f]).legit]
    /\ Step(f)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, alive, txRef, legitTx, ev, cl, histVars>>

\* ZIO fork: the child's FiberRefs are forkAs(parent) (zio:FiberRefs.scala:105-135),
\* identity for both refs (FeatureFlagsState.scala:32-33).
ForkChild(p) ==
    /\ AtOp(p, "fork")
    /\ LET c == CurOp(p).child IN
       /\ alive[c] = "unborn"
       /\ alive' = [alive EXCEPT ![c] = "running"]
       /\ txRef' = [txRef EXCEPT ![c] = RefForkAs(txRef[p])]
       /\ ctxRef' = [ctxRef EXCEPT ![c] = RefForkAs(ctxRef[p])]
       /\ legitTx' = [legitTx EXCEPT ![c] = {FrTxInit, RefGet(txRef[p], FrTxInit)}]
       /\ legitCtx' = [legitCtx EXCEPT ![c] = {FrCtxInit, RefGet(ctxRef[p], FrCtxInit)}]
    /\ Step(p)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, scopes, ev, cl, histVars>>

\* Fiber#join = await.unexit <* inheritAll (zio:Fiber.scala:212-213): the
\* joiner's FiberRefs become joinAs(joiner)(child) (zio:FiberRefs.scala:181-245).
\* inheritAll runs only on a successful child; programs join only children
\* that cannot be interrupted, and use AwaitOp otherwise.
JoinChild(j) ==
    /\ AtOp(j, "join")
    /\ LET c == CurOp(j).child IN
       /\ alive[c] = "done"
       /\ txRef' = [txRef EXCEPT ![j] = RefJoinAs(j, txRef[j], txRef[c], FrTxInit)]
       /\ ctxRef' = [ctxRef EXCEPT ![j] = RefJoinAs(j, ctxRef[j], ctxRef[c], FrCtxInit)]
    /\ Step(j)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, alive, scopes, legitTx, legitCtx, ev, cl, histVars>>

\* Fiber#await: waits for the child's exit; no inheritAll.
AwaitChild(j) ==
    /\ AtOp(j, "await")
    /\ alive[CurOp(j).child] \in {"done", "interrupted"}
    /\ Step(j)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, alive, scopes, refVars, ev, cl, histVars>>

\* inTransaction / transactionEvaluations (FeatureFlagsLive.scala:271-284): a
\* read of the fiber's own transactionRef, then of the state's cache.
ObserveTx(f) ==
    /\ AtOp(f, "observe")
    /\ LET cur == RefGet(txRef[f], FrTxInit) IN
       lateUses' = IF cur /= FrTxInit /\ blockState[cur] /= "open"
                   THEN lateUses \cup {[tx |-> cur, f |-> f, use |-> "observe"]}
                   ELSE lateUses
    /\ Step(f)
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, alive, scopes, refVars, ev, cl, servedLog, recLog, nestLog>>

\* addZioApiHook (FeatureFlagsLive.scala:755-756): one Ref.update.
AddZioApiHook(f) ==
    /\ AtOp(f, "addApi")
    /\ apiHooks' = Append(apiHooks, CurOp(f).hook)
    /\ ev' = [g \in Fibers |-> NoteHooks(ev[g], apiHooks', clientHooks)]
    /\ Step(f)
    /\ UNCHANGED <<clientHooks, ctxVars, envVars, txVars, abandoned, alive, scopes, refVars, cl, histVars>>

\* addHook (FeatureFlagsLive.scala:743-744): one Ref.update.
AddHook(f) ==
    /\ AtOp(f, "addClient")
    /\ clientHooks' = Append(clientHooks, CurOp(f).hook)
    /\ ev' = [g \in Fibers |-> NoteHooks(ev[g], apiHooks, clientHooks')]
    /\ Step(f)
    /\ UNCHANGED <<apiHooks, ctxVars, envVars, txVars, abandoned, alive, scopes, refVars, cl, histVars>>

\* clearZioApiHooks (FeatureFlagsLive.scala:761-762): one Ref.set.
ClearZioApiHooks(f) ==
    /\ AtOp(f, "clearApi")
    /\ apiHooks' = << >>
    /\ ev' = [g \in Fibers |-> NoteHooks(ev[g], << >>, clientHooks)]
    /\ Step(f)
    /\ UNCHANGED <<clientHooks, ctxVars, envVars, txVars, abandoned, alive, scopes, refVars, cl, histVars>>

\* clearHooks (FeatureFlagsLive.scala:749-750): one Ref.set.
ClearHooks(f) ==
    /\ AtOp(f, "clearClient")
    /\ clientHooks' = << >>
    /\ ev' = [g \in Fibers |-> NoteHooks(ev[g], apiHooks, << >>)]
    /\ Step(f)
    /\ UNCHANGED <<apiHooks, ctxVars, envVars, txVars, abandoned, alive, scopes, refVars, cl, histVars>>

\* setGlobalContext (FeatureFlagsLive.scala:225-226).
SetGlobalContext(f) ==
    /\ AtOp(f, "setGlobal")
    /\ globalCtx' = CurOp(f).val
    /\ ev' = [g \in Fibers |-> NoteCtx(ev[g], globalCtx', clientCtx)]
    /\ Step(f)
    /\ UNCHANGED <<hookVars, clientCtx, envVars, txVars, abandoned, alive, scopes, refVars, cl, histVars>>

\* setClientContext (FeatureFlagsLive.scala:231-232).
SetClientContext(f) ==
    /\ AtOp(f, "setClient")
    /\ clientCtx' = CurOp(f).val
    /\ ev' = [g \in Fibers |-> NoteCtx(ev[g], globalCtx, clientCtx')]
    /\ Step(f)
    /\ UNCHANGED <<hookVars, globalCtx, envVars, txVars, abandoned, alive, scopes, refVars, cl, histVars>>

\* teardown (FeatureFlagsLive.scala:1228-1261) as one environment step, per the
\* guidance: ShutdownStarted makes the gate reject (:1239), then the four
\* clears (:1243-1246: client hooks, API hooks, global and client contexts).
Teardown(f) ==
    /\ AtOp(f, "teardown")
    /\ status' = "ShuttingDown"
    /\ clientHooks' = << >>
    /\ apiHooks' = << >>
    /\ globalCtx' = GlobalEmpty
    /\ clientCtx' = ClientEmpty
    /\ ev' = [g \in Fibers |-> NoteCtx(NoteHooks(ev[g], << >>, << >>), GlobalEmpty, ClientEmpty)]
    /\ Step(f)
    /\ UNCHANGED <<provVal, txVars, abandoned, alive, scopes, refVars, cl, histVars>>

\* The program has ended (every scope it opened is closed).
EndFiber(f) ==
    /\ Alive(f) /\ ev[f].pc = "Idle" /\ ~HasOp(f)
    /\ scopes[f] = << >>
    /\ alive' = [alive EXCEPT ![f] = "done"]
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, pi, scopes, refVars, ev, cl, histVars>>

(***************************************************************************)
(* The evaluation pipeline (Evaluator.evaluateResolution, Evaluator.scala:  *)
(* 479-504, then HookPipeline.runWithHooks, HookPipeline.scala:18-48)       *)
(***************************************************************************)

\* Evaluator.effectiveContext (Evaluator.scala:64-77), first read: global (:66).
StartEval(f) ==
    /\ AtOp(f, "eval")
    /\ LET op == CurOp(f) IN
       ev' = [ev EXCEPT ![f] = [IdleEv EXCEPT
                 !.pc = "ReadClientCtx", !.key = op.key, !.ty = op.ty, !.tier = op.tier,
                 !.timed = op.timed, !.unint = op.unint,
                 !.snapG = globalCtx,                                   \* :66
                 !.seenCtx = {<<globalCtx, clientCtx>>}]]
    /\ EvOnly

\* Evaluator.scala:67 the client context; :68-70 ContextSource, fiberContextRef
\* and transactionRef are fiber-local (no other fiber can change them between
\* the reads); then the ContextMerged probe (:493).
ReadClientContext(f) ==
    /\ At(f, "ReadClientCtx") /\ Proceeds(f)
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT
                 !.pc = "ReadApiHooks",
                 !.snapC = clientCtx,                                             \* :67
                 !.tornCtx = <<ev[f].snapG, clientCtx>> \notin ev[f].seenCtx,
                 !.scoped = RefGet(ctxRef[f], FrCtxInit)]]                        \* :69
    /\ EvOnly

\* HookPipeline.scala:27 state.zioApiHooksRef.get.
ReadApiHooks(f) ==
    /\ At(f, "ReadApiHooks") /\ Proceeds(f)
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.pc = "ReadClientHooks", !.snapApi = apiHooks,
                                         !.seenHooks = {<<apiHooks, clientHooks>>}]]
    /\ EvOnly

\* HookPipeline.scala:28 state.hooksRef.get, then the compose of :34 (pure);
\* :46 an empty list runs evaluate directly, without the hook stage.
ReadClientHooks(f) ==
    /\ At(f, "ReadClientHooks") /\ Proceeds(f)
    /\ LET e  == ev[f]
           hs == Compose(e.snapApi, clientHooks, e.ty)
       IN ev' = [ev EXCEPT ![f] = [e EXCEPT
                    !.snapClient = clientHooks,
                    !.tornHooks = <<e.snapApi, clientHooks>> \notin e.seenHooks,
                    !.hooks = hs, !.composed = TRUE,
                    !.ran = [i \in 1..Len(hs) |-> Ran0],
                    !.nohooks = (hs = << >>),
                    !.pc = IF hs = << >> THEN "TxLookup" ELSE "EnterStage"]]
    /\ EvOnly

\* HookPipeline.scala:68 Ref.make(finallyCtxRef); the outer onExit (:143) is
\* installed around the stage; then the BeforeHooks probe (:69).
EnterHookStage(f) ==
    /\ At(f, "EnterStage") /\ Proceeds(f)
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.pc = "Before", !.hi = 1, !.stageEntered = TRUE]]
    /\ EvOnly

\* FeatureHook.compose's before (Hook.scala:208-216): a foldLeft in order. After
\* the last hook: finallyCtxRef.set (HookPipeline.scala:90) and evaluate (:91).
BeforeHook(f) ==
    /\ At(f, "Before") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT
                 !.ran[e.hi].b = 1,
                 !.hi = IF e.hi = Len(e.hooks) THEN e.hi ELSE e.hi + 1,
                 !.pc = IF e.hi = Len(e.hooks) THEN "TxLookup" ELSE "Before"]]
    /\ EvOnly

\* Fault: the hook's before dies (Hook.scala:126-132). The fold stops; the
\* foldCauseZIO failure branch (HookPipeline.scala:75-79) runs the error stage
\* over all hooks with the original context. No ErrorHooks probe (OBS-5).
BeforeHookDefect(f) ==
    /\ At(f, "Before") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT
                 !.ran[e.hi].b = 1, !.bdefect = TRUE,
                 !.route = "beforeDefect", !.errStarted = TRUE,
                 !.pc = "ErrorStage", !.hi = Len(e.hooks)]]
    /\ EvOnly

\* Evaluator.evaluateFlag (Evaluator.scala:120-135): the TransactionLookup probe
\* and transactionRef.get (:132), a read of the fiber's own value.
TransactionLookup(f) ==
    /\ At(f, "TxLookup") /\ Proceeds(f)
    /\ LET t == RefGet(txRef[f], FrTxInit) IN
       ev' = [ev EXCEPT ![f] = [@ EXCEPT !.tx = t,
                                         !.pc = IF t = FrTxInit THEN "GateStatus"   \* :134 gated(evaluateFromClient)
                                                ELSE "TxPath"]]                      \* :133 evaluateWithTransaction
    /\ EvOnly

\* evaluateWithTransaction (Evaluator.scala:137-197): an override that decodes
\* (:146-149) is recorded again (:150-152; Transaction.scala:76-80).
ServeOverride(f) ==
    /\ At(f, "TxPath") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       /\ TxOverrides[e.tx][e.key] = e.ty                                      \* :146-149 Right(decoded)
       /\ cache' = [cache EXCEPT ![e.tx][e.key] = Entry(OverrideVal, e.ty, FALSE, "override")]   \* :152 record
       /\ ev' = [ev EXCEPT ![f] = [e EXCEPT !.eres = Res("ok", OverrideVal, "none", "none"),
                                            !.answered = TRUE, !.pc = "EvalReturned"]]
       /\ lateUses' = IF blockState[e.tx] = "open" THEN lateUses
                      ELSE lateUses \cup {[tx |-> e.tx, f |-> f, use |-> "override"]}
    /\ UNCHANGED <<hookVars, ctxVars, envVars, blockState, result, abandoned, progVars, refVars, cl, servedLog, recLog, nestLog>>

\* :154-156 an override that does not decode: OverrideTypeMismatch, no record.
OverrideTypeMismatch(f) ==
    /\ At(f, "TxPath") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       /\ TxOverrides[e.tx][e.key] \notin {"none", e.ty}
       /\ ev' = [ev EXCEPT ![f] = [e EXCEPT !.efail = "OTM", !.pc = "EvalReturned"]]
    /\ EvOnly

\* :159-187 no override; getCachedEvaluation (:162; Transaction.scala:92-94, one
\* Ref.get) gives an entry without an error code that is servable (:173-175).
CacheHit(f) ==
    /\ At(f, "TxPath") /\ Proceeds(f)
    /\ LET e == ev[f]
           c == cache[e.tx][e.key]
       IN /\ TxOverrides[e.tx][e.key] = "none"                                 \* :159
          /\ CacheOn /\ c.has /\ ~c.err                                        \* Transaction.scala:93
          /\ c.ty = e.ty                                                        \* :174 servableAs + decode
          /\ ev' = [ev EXCEPT ![f] = [e EXCEPT !.eres = Res("ok", c.val, "none", "none"),
                                               !.answered = TRUE, !.pc = "EvalReturned"]]  \* :177-187
          /\ lateUses' = IF blockState[e.tx] = "open" THEN lateUses
                         ELSE lateUses \cup {[tx |-> e.tx, f |-> f, use |-> "hit"]}
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, cl, servedLog, recLog, nestLog>>

\* :188-191 a usable entry cached as another type: not servable, so the read
\* goes to the provider through evaluateAndCache.
CacheHitNotServable(f) ==
    /\ At(f, "TxPath") /\ Proceeds(f)
    /\ LET e == ev[f]
           c == cache[e.tx][e.key]
       IN /\ TxOverrides[e.tx][e.key] = "none"
          /\ CacheOn /\ c.has /\ ~c.err
          /\ c.ty /= e.ty                                                       \* :175 Left
          /\ ev' = [ev EXCEPT ![f] = [e EXCEPT !.txMiss = TRUE, !.pc = "GateStatus"]]
    /\ EvOnly

\* :193-194 no usable entry (or cacheEvaluations is off, Transaction.scala:94):
\* evaluateAndCache (:221-232).
CacheMiss(f) ==
    /\ At(f, "TxPath") /\ Proceeds(f)
    /\ LET e == ev[f]
           c == cache[e.tx][e.key]
       IN /\ TxOverrides[e.tx][e.key] = "none"
          /\ (~CacheOn \/ ~c.has \/ c.err)
          /\ ev' = [ev EXCEPT ![f] = [e EXCEPT !.txMiss = TRUE, !.pc = "GateStatus"]]
    /\ EvOnly

\* Evaluator.gated (Evaluator.scala:103-117), assumed: the StatusGate probe
\* (:106) and checkProviderStatus (:79-95) passes.
GateStatusPass(f) ==
    /\ At(f, "GateStatus") /\ Proceeds(f)
    /\ status = "Ready"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.pc = IF ev[f].timed THEN "CapCheck" ELSE "UntimedCall"]]
    /\ EvOnly

\* :83-84 during a teardown the status is ShuttingDown: ProviderNotReady.
GateStatusReject(f) ==
    /\ At(f, "GateStatus") /\ Proceeds(f)
    /\ status = "ShuttingDown"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.efail = "NotReady", !.pc = "EvalReturned"]]
    /\ EvOnly

\* Fault (assumed gate): NotReady/Fatal or a swap in progress (:80-94).
GateStatusFlake(f) ==
    /\ At(f, "GateStatus") /\ Proceeds(f)
    /\ status = "Ready"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.efail = "NotReady", !.pc = "EvalReturned"]]
    /\ EvOnly

(* ---- Untimed call: timed's None branch (Evaluator.scala:303) ---- *)

\* :303 probe CallForked on the caller.
UntimedCallForked(f) ==
    /\ At(f, "UntimedCall") /\ Proceeds(f)
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.callStarted = TRUE, !.pc = "UntimedEnter"]]
    /\ EvOnly

\* ProviderCalls.blocking (internal/ProviderCalls.scala:43-44) = attemptBlocking:
\* ZIO.blocking shifts to the blocking executor first (zio:ZIO.scala:4480-4505,
\* yieldNow), an interruptible boundary after CallForked; then the blocking
\* thunk enters the provider.
UntimedEnter(f, o) ==
    /\ At(f, "UntimedEnter") /\ Proceeds(f)
    /\ o \in ProvOutcomes
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.entered = TRUE, !.uout = o, !.uhung = (o = "hang"),
                                         !.pc = "UntimedInProvider"]]
    /\ EvOnly

\* The blocking thunk returns; the fiber cannot take an interrupt inside it.
UntimedReturn(f) ==
    /\ At(f, "UntimedInProvider")
    /\ ~ev[f].uhung
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.callRes = ProviderAnswer(ev[f].key, ev[f].ty, ev[f].uout),
                                         !.pc = "CallReturned"]]
    /\ EvOnly

\* Environment: FaultyProvider.release ends a HangUntilReleased.
UntimedRelease(f) ==
    /\ At(f, "UntimedInProvider")
    /\ ev[f].uhung
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.uhung = FALSE]]
    /\ EvOnly

(* ---- Timed call: timed's Some branch (Evaluator.scala:251-302) ---- *)

\* :253-256 the cap check: rejectAbandoned (:306-311) fails the call.
CapReject(f) ==
    /\ At(f, "CapCheck") /\ Proceeds(f)
    /\ abandoned >= MaxAbandoned
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.callRes = Res("fail", NoVal, "none", "PE"), !.pc = "CallReturned"]]
    /\ EvOnly

\* :264 a new call state; :270-294 failAfter = raceFirst (internal/Timeouts.scala:15-16):
\* raceFibersWith forks L (the disconnected call) and the timer with the caller's
\* runtime flags (zio:ZIO.scala:1459-1461), so both are interruptible iff the
\* caller is. Model limit: one call record per fiber, so a fiber starts a new
\* timed call only once its previous call fiber has ended.
CapPassStartRace(f) ==
    /\ At(f, "CapCheck") /\ Proceeds(f)
    /\ abandoned < MaxAbandoned
    /\ cl[f].dpc \in {"None", "End"}
    /\ cl' = [cl EXCEPT ![f] = [IdleCall EXCEPT
                 !.call = "NotStarted", !.cpc = "Racing", !.lState = "Starting",
                 !.timer = "Sleeping", !.dUnint = ev[f].unint,
                 !.key = ev[f].key, !.ty = ev[f].ty]]
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.pc = "Racing"]]
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, histVars>>

\* The race's left child L runs disconnect (zio:ZIO.scala:493-501): forkDaemon D
\* inside uninterruptibleMask, then restore(join).
LForkD(f) ==
    /\ cl[f].lState = "Starting"
    /\ ~(cl[f].lIntr /\ ~cl[f].dUnint)
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.lState = "Joining", !.dpc = "Start"]]
    /\ ClOnly

\* L interrupted before its first step: D is never forked.
LInterruptedAtStart(f) ==
    /\ cl[f].lState = "Starting"
    /\ cl[f].lIntr /\ ~cl[f].dUnint
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.lState = "Interrupted"]]
    /\ ClOnly

\* zio:ZIO.scala:497-498 restore(fiber.join) returns D's exit; the first child
\* to finish wins the race (zio:ZIO.scala:1435-1484).
LJoinDone(f) ==
    /\ cl[f].lState = "Joining"
    /\ cl[f].dpc = "End"
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.lState = "Done",
                                         !.win = IF cl[f].win = "None" THEN "L" ELSE cl[f].win]]
    /\ ClOnly

\* zio:ZIO.scala:497-498 the join is interrupted: onInterrupt(fiber.interruptAsFork)
\* sends the interrupt to D and does not wait for it.
LInterrupted(f) ==
    /\ cl[f].lState = "Joining"
    /\ cl[f].lIntr /\ ~cl[f].dUnint
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.lState = "Interrupted", !.dIntr = TRUE]]
    /\ ClOnly

\* internal/Timeouts.scala:16 ZIO.sleep(d) *> ZIO.fail(error): the timer wins if first.
TimerFire(f) ==
    /\ cl[f].timer = "Sleeping"
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.timer = "Fired",
                                         !.win = IF cl[f].win = "None" THEN "R" ELSE cl[f].win]]
    /\ ClOnly

\* D interrupted before its first instruction: it never registers the ensuring
\* finalizer (Evaluator.scala:258-261).
DInterruptedAtStart(f) ==
    /\ cl[f].dpc = "Start"
    /\ cl[f].dIntr /\ ~cl[f].dUnint
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.dpc = "End", !.dExit = Res("intr", NoVal, "none", "none")]]
    /\ ClOnly

\* D's first steps: ensuring (Evaluator.scala:285, onExit zio:ZIO.scala:1123-1139)
\* registers the finalizer; the CallStarting probe (:274).
DCallStarting(f) ==
    /\ cl[f].dpc = "Start"
    /\ ~(cl[f].dIntr /\ ~cl[f].dUnint)
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.dpc = "Cas"]]
    /\ ClOnly

\* D takes the interrupt at a step boundary before the uninterruptible region
\* (zio:internal/FiberRuntime.scala:318-345, :1110): before the CAS, or after a
\* successful CAS and before .uninterruptible (:279) is entered.
DTakeInterrupt(f) ==
    /\ cl[f].dpc \in {"Cas", "PreRegion"}
    /\ cl[f].dIntr /\ ~cl[f].dUnint
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.dpc = "Fin", !.dExit = Res("intr", NoVal, "none", "none")]]
    /\ ClOnly

\* Evaluator.scala:278 compareAndSet(NotStarted, Running) succeeds.
DCasRunning(f) ==
    /\ cl[f].dpc = "Cas"
    /\ ~(cl[f].dIntr /\ ~cl[f].dUnint)
    /\ cl[f].call = "NotStarted"
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.call = "Running", !.dpc = "PreRegion"]]
    /\ ClOnly

\* :278 the CAS fails (the caller skipped the call): :280 ZIO.interrupt.
DCasSkipped(f) ==
    /\ cl[f].dpc = "Cas"
    /\ ~(cl[f].dIntr /\ ~cl[f].dUnint)
    /\ cl[f].call /= "NotStarted"
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.dpc = "Fin", !.dExit = Res("intr", NoVal, "none", "none")]]
    /\ ClOnly

\* :279 (probe CallForked *> effect).uninterruptible: entering the region takes
\* no interrupt (zio:internal/FiberRuntime.scala:1253-1267). The CallForked
\* probe is the region's first effect, so from here D takes no interrupt until
\* the provider has returned: an interrupt sent now (disconnect's
\* interruptAsFork, zio:ZIO.scala:497-498) waits for the region's end.
DEnterRegion(f) ==
    /\ cl[f].dpc = "PreRegion"
    /\ ~(cl[f].dIntr /\ ~cl[f].dUnint)
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.dpc = "InRegion", !.started = TRUE]]
    /\ ClOnly

\* Inside the region, after the probe: effect calls the provider
\* (ProviderCalls.scala:43-44) with outcome o, whatever interrupt is pending.
DEnter(f, o) ==
    /\ cl[f].dpc = "InRegion"
    /\ o \in ProvOutcomes
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.dpc = "InProvider", !.entered = TRUE,
                                         !.out = o, !.hung = (o = "hang")]]
    /\ ClOnly

\* The provider returns (ProviderCalls.scala:43-44); a hung call never does.
DReturn(f) ==
    /\ cl[f].dpc = "InProvider"
    /\ ~cl[f].hung
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.dpc = "Fin",
                                         !.dExit = ProviderAnswer(cl[f].key, cl[f].ty, cl[f].out)]]
    /\ ClOnly

\* Environment: FaultyProvider.release ends a HangUntilReleased.
DRelease(f) ==
    /\ cl[f].dpc = "InProvider"
    /\ cl[f].hung
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.hung = FALSE]]
    /\ ClOnly

\* :285-290 the finalizer, one ZIO.succeed on D: CAS(Running, Done), else if
\* the call is Abandoned, decrement.
DFin(f) ==
    /\ cl[f].dpc = "Fin"
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.dpc = "End",
                                         !.call = IF cl[f].call = "Running" THEN "Done" ELSE cl[f].call]]
    /\ abandoned' = IF cl[f].call = "Abandoned" THEN abandoned - 1 ELSE abandoned
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, progVars, refVars, ev, histVars>>

\* raceFirst (zio:ZIO.scala:1399-1404): L won, loser.interrupt *> exit. An
\* interruptible timer is interrupted at once; an uninterruptible one (D-14) is
\* waited for until it fires.
RaceLeftWins(f) ==
    /\ At(f, "Racing") /\ Proceeds(f)
    /\ cl[f].cpc = "Racing" /\ cl[f].win = "L"
    /\ IF cl[f].dUnint /\ cl[f].timer = "Sleeping"
       THEN /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.cpc = "AwaitR"]]
            /\ UNCHANGED ev
       ELSE /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.cpc = "Done", !.cmode = "answer",
                                                 !.timer = IF cl[f].timer = "Sleeping" THEN "Interrupted" ELSE cl[f].timer]]
            /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.callRes = cl[f].dExit, !.pc = "CallReturned"]]
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, histVars>>

\* The uninterruptible timer has fired; L's exit is returned.
RaceReturnLeft(f) ==
    /\ At(f, "Racing") /\ Proceeds(f)
    /\ cl[f].cpc = "AwaitR" /\ cl[f].timer \in {"Fired", "Interrupted"}
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.cpc = "Done", !.cmode = "answer"]]
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.callRes = cl[f].dExit, !.pc = "CallReturned"]]
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, histVars>>

\* The timer won: loser.interrupt interrupts L and waits for it to end.
RaceRightWins(f) ==
    /\ At(f, "Racing") /\ Proceeds(f)
    /\ cl[f].cpc = "Racing" /\ cl[f].win = "R"
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.cpc = "AwaitL",
                                         !.lIntr = cl[f].lState \in {"Starting", "Joining"}]]
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, ev, histVars>>

\* L has ended: failAfter fails with the TimeoutException; tapError (:295-297)
\* runs abandon.
RaceReturnRight(f) ==
    /\ At(f, "Racing") /\ Proceeds(f)
    /\ cl[f].cpc = "AwaitL" /\ cl[f].lState \in {"Done", "Interrupted"}
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.cpc = "Ab1", !.cmode = "timeout"]]
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, ev, histVars>>

\* abandon (Evaluator.scala:265-269), first CAS: Running -> Abandoned and the
\* increment (the brief's section 3.2 keeps the transient negative count out).
\* The two CASes run in one ZIO.succeed on the caller, but D runs on another
\* thread and may interleave between them.
AbandonCas1(f) ==
    /\ At(f, "Racing")
    /\ cl[f].cpc = "Ab1"
    /\ IF cl[f].call = "Running"
       THEN /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.call = "Abandoned", !.cpc = "Done", !.abDone = TRUE]]   \* :266-267
            /\ abandoned' = abandoned + 1
            /\ ev' = [ev EXCEPT ![f] = IF cl[f].cmode = "timeout"
                                       THEN [@ EXCEPT !.callRes = Res("fail", NoVal, "none", "PE"), !.pc = "CallReturned"]
                                       ELSE [@ EXCEPT !.pc = UnwindTarget(ev[f])]]
       ELSE /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.cpc = "Ab2"]]                                          \* :268 else
            /\ UNCHANGED <<abandoned, ev>>
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, progVars, refVars, histVars>>

\* abandon's second CAS (:268): NotStarted -> Skipped. Then the timeout's
\* failure (timeout mode) or the rest of the unwinding (interrupt mode).
AbandonCas2(f) ==
    /\ At(f, "Racing")
    /\ cl[f].cpc = "Ab2"
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.call = IF cl[f].call = "NotStarted" THEN "Skipped" ELSE cl[f].call,
                                         !.cpc = "Done", !.abDone = TRUE]]
    /\ ev' = [ev EXCEPT ![f] = IF cl[f].cmode = "timeout"
                               THEN [@ EXCEPT !.callRes = Res("fail", NoVal, "none", "PE"), !.pc = "CallReturned"]
                               ELSE [@ EXCEPT !.pc = UnwindTarget(ev[f])]]
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, histVars>>

(* ---- After the call (Evaluator.scala:246-247 withTimeout, :314-334) ---- *)

\* :247 probe CallReturned; a failure is classified (:323 ProviderError); the
\* flatMap (:324) and the Decoded probe are skipped.
CallReturnedFailure(f) ==
    /\ At(f, "CallReturned") /\ Proceeds(f)
    /\ ev[f].callRes.kind = "fail"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.efail = "PE", !.pc = "GateRecheck"]]
    /\ EvOnly

\* :325-332 the provider answered a value that is not a valid A: TypeMismatch.
CallReturnedUndecodable(f) ==
    /\ At(f, "CallReturned") /\ Proceeds(f)
    /\ ev[f].callRes.kind = "undec"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.efail = "TM", !.answered = TRUE, !.pc = "GateRecheck"]]
    /\ EvOnly

\* :325-327 a resolution (clean or error-coded).
CallReturnedAnswer(f) ==
    /\ At(f, "CallReturned") /\ Proceeds(f)
    /\ ev[f].callRes.kind = "ok"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.pc = "Decoded"]]
    /\ EvOnly

\* :417-420 probe Decoded; PROVIDER_NOT_READY is promoted to ProviderNotReady.
DecodedPromoteNotReady(f) ==
    /\ At(f, "Decoded") /\ Proceeds(f)
    /\ ev[f].callRes.code = "PROVIDER_NOT_READY"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.efail = "NotReady", !.pc = "GateRecheck"]]
    /\ EvOnly

\* :418, :423-424 the resolution goes on.
DecodedResolution(f) ==
    /\ At(f, "Decoded") /\ Proceeds(f)
    /\ ev[f].callRes.code /= "PROVIDER_NOT_READY"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.eres = ev[f].callRes, !.answered = TRUE, !.pc = "GateRecheck"]]
    /\ EvOnly

\* gated (Evaluator.scala:106-116): probe GateRechecked (:107); no swap since
\* the check: the exit stands. A resolution read in a transaction is then
\* recorded (:229-231).
GateRecheckPass(f) ==
    /\ At(f, "GateRecheck") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT !.passedRecheck = TRUE,
                                         !.pc = IF e.txMiss /\ e.efail = "none" THEN "TxRecord" ELSE "EvalReturned"]]
    /\ EvOnly

\* Fault (assumed gate): :108-113 an answered exit (success or a typed failure)
\* after a swap started: ProviderNotReady(NotReady).
GateRecheckFlake(f) ==
    /\ At(f, "GateRecheck") /\ Proceeds(f)
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.passedRecheck = TRUE, !.efail = "NotReady",
                                         !.eres = NoRes, !.answered = FALSE, !.pc = "EvalReturned"]]
    /\ EvOnly

\* evaluateAndCache (Evaluator.scala:228-231): FlagEvaluation.evaluated, then
\* record, one Ref.update (Transaction.scala:76-80) replacing the key's entry.
TxRecord(f) ==
    /\ At(f, "TxRecord") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       /\ cache' = [cache EXCEPT ![e.tx][e.key] = Entry(e.eres.val, e.ty, e.eres.code /= "none", "provider")]
       /\ ev' = [ev EXCEPT ![f] = [e EXCEPT !.recorded = TRUE, !.recVal = e.eres.val, !.pc = "EvalReturned"]]
       /\ lateUses' = IF blockState[e.tx] = "open" THEN lateUses
                      ELSE lateUses \cup {[tx |-> e.tx, f |-> f, use |-> "record"]}
    /\ UNCHANGED <<hookVars, ctxVars, envVars, blockState, result, abandoned, progVars, refVars, cl, servedLog, recLog, nestLog>>

(* ---- Routing (HookPipeline.scala:86-140) ---- *)

\* HookPipeline.scala:46 no hooks: evaluate's outcome is the pipeline's.
ReturnWithoutHooks(f) ==
    /\ At(f, "EvalReturned") /\ Proceeds(f)
    /\ ev[f].nohooks
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.cz = IF ev[f].efail /= "none" THEN CzFail(ev[f].efail) ELSE CzOk,
                                         !.pc = "Serve"]]
    /\ EvOnly

\* tapBoth's failure handler (:93-103): a TypeMismatch first sets the slot to
\* the served TYPE_MISMATCH resolution (:98-101).
TypedFailureTypeMismatch(f) ==
    /\ At(f, "EvalReturned") /\ Proceeds(f)
    /\ ~ev[f].nohooks /\ ev[f].efail = "TM"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.slot = "TM", !.route = "typed", !.pc = "ErrorProbe"]]
    /\ EvOnly

\* :102 any other typed failure: ZIO.unit.
TypedFailureOther(f) ==
    /\ At(f, "EvalReturned") /\ Proceeds(f)
    /\ ~ev[f].nohooks /\ ev[f].efail \notin {"none", "TM"}
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.route = "typed", !.pc = "ErrorProbe"]]
    /\ EvOnly

\* :103 probe ErrorHooks, then composedHook.error.
ErrorProbe(f) ==
    /\ At(f, "ErrorProbe") /\ Proceeds(f)
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.errStarted = TRUE, !.pc = "ErrorStage", !.hi = Len(ev[f].hooks)]]
    /\ EvOnly

\* :108-116 an error-coded resolution: probe ErrorHooks (:111), the error stage.
CodedResolution(f) ==
    /\ At(f, "EvalReturned") /\ Proceeds(f)
    /\ ~ev[f].nohooks /\ ev[f].efail = "none" /\ ev[f].eres.code /= "none"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.route = "coded", !.errStarted = TRUE,
                                         !.pc = "ErrorStage", !.hi = Len(ev[f].hooks)]]
    /\ EvOnly

\* :117-122 a clean resolution: probe AfterHooks (:122), the after stage.
CleanResolution(f) ==
    /\ At(f, "EvalReturned") /\ Proceeds(f)
    /\ ~ev[f].nohooks /\ ev[f].efail = "none" /\ ev[f].eres.code = "none"
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.route = "clean", !.pc = "After", !.hi = Len(ev[f].hooks)]]
    /\ EvOnly

\* FeatureHook.compose's error (Hook.scala:223-226): foreachDiscard over the
\* hooks in reverse; at the end the handler's completion (ErrorStageExit).
ErrorHook(f) ==
    /\ At(f, "ErrorStage") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT
                 !.ran[e.hi].e = 1,
                 !.hi = IF e.hi = 1 THEN e.hi ELSE e.hi - 1,
                 !.cz = IF e.hi = 1 THEN ErrorStageExit(e, FALSE) ELSE e.cz,
                 !.pc = IF e.hi = 1 THEN "FinallyProbe" ELSE "ErrorStage"]]
    /\ EvOnly

\* Fault: the hook's error dies; foreachDiscard stops at the first defect
\* (Hook.scala:223-226, D-9); the handler's completion with the defect.
ErrorHookDefect(f) ==
    /\ At(f, "ErrorStage") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT !.ran[e.hi].e = 1, !.edefect = TRUE,
                                         !.cz = ErrorStageExit(e, TRUE), !.pc = "FinallyProbe"]]
    /\ EvOnly

\* FeatureHook.compose's after (Hook.scala:218-221): reverse order; at the end
\* tapBoth's g returns the resolution (HookPipeline.scala:92, :122).
AfterHook(f) ==
    /\ At(f, "After") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT
                 !.ran[e.hi].a = 1,
                 !.hi = IF e.hi = 1 THEN e.hi ELSE e.hi - 1,
                 !.cz = IF e.hi = 1 THEN CzOk ELSE e.cz,
                 !.pc = IF e.hi = 1 THEN "FinallyProbe" ELSE "After"]]
    /\ EvOnly

\* Fault: the hook's after dies; the stage stops (Hook.scala:218-221).
AfterHookDefect(f) ==
    /\ At(f, "After") /\ Proceeds(f)
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT !.ran[e.hi].a = 1, !.adefect = TRUE, !.pc = "AfterDefect"]]
    /\ EvOnly

\* catchAllCause (HookPipeline.scala:123-131): slot := ERROR/GENERAL (:126-129),
\* then the error stage over all hooks (:130-131). No ErrorHooks probe (OBS-5).
AfterDefectHandler(f) ==
    /\ At(f, "AfterDefect") /\ Proceeds(f)
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.slot = "GEN", !.route = "afterDefect", !.errStarted = TRUE,
                                         !.pc = "ErrorStage", !.hi = Len(ev[f].hooks)]]
    /\ EvOnly

\* The outer onExit cleanup (HookPipeline.scala:143-147), uninterruptible
\* (zio:ZIO.scala:1123-1139): finallyCtxRef.get, the details (:145), the
\* FinallyAfter probe (:146).
FinallyProbe(f) ==
    /\ At(f, "FinallyProbe")
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT
                 !.fdetails = IF e.cz.ok THEN Det("res", e.eres.val, e.eres.code) ELSE SlotDetails(e.slot),
                 !.pc = "Finally", !.hi = Len(e.hooks)]]
    /\ EvOnly

\* FeatureHook.compose's finallyAfter (Hook.scala:228-231): reverse order.
FinallyHook(f) ==
    /\ At(f, "Finally")
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT
                 !.ran[e.hi].fi = 1,
                 !.hi = IF e.hi = 1 THEN e.hi ELSE e.hi - 1,
                 !.pc = IF e.hi = 1 THEN "Serve" ELSE "Finally"]]
    /\ EvOnly

\* Fault: the hook's finallyAfter dies; the stage stops (D-9). onExit
\* (zio:ZIO.scala:1123-1139): after a success the cleanup's defect replaces it
\* (:1137); after a failure it is combined (:1131).
FinallyHookDefect(f) ==
    /\ At(f, "Finally")
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT !.ran[e.hi].fi = 1, !.fdefect = TRUE,
                                         !.cz = IF e.cz.ok THEN CzDie ELSE [e.cz EXCEPT !.die = TRUE],
                                         !.pc = "Serve"]]
    /\ EvOnly

\* The tier: evaluateWithDetails (Evaluator.scala:461-473) or totalResolution
\* (FeatureFlags.scala:312-360). History for the transaction invariants.
Serve(f) ==
    /\ At(f, "Serve") /\ Proceeds(f)
    /\ LET e   == ev[f]
           out == IF e.tier = "typed" THEN TypedServed(e.cz, e.eres) ELSE TotalServed(e.cz, e.eres)
       IN /\ ev' = [ev EXCEPT ![f] = [e EXCEPT !.final = out, !.pc = "EvDone"]]
          /\ servedLog' = IF e.tx \in TxIds /\ out.kind = "val"
                          THEN servedLog \cup {[tx |-> e.tx, key |-> e.key, val |-> out.val, f |-> f,
                                                inBlock |-> blockState[e.tx] = "open"]}
                          ELSE servedLog
          /\ recLog' = IF e.recorded
                       THEN recLog \cup {[tx |-> e.tx, key |-> e.key, val |-> e.recVal,
                                          err |-> e.eres.code /= "none", f |-> f,
                                          servedClean |-> out.kind = "val",
                                          servedVal |-> IF out.kind = "val" THEN out.val ELSE NoVal,
                                          interrupted |-> e.interrupted]}
                       ELSE recLog
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, cl, lateUses, nestLog>>

\* The evaluation returned to the program. An interrupted caller's fiber ends:
\* its run loop's final exit interrupts the race's children
\* (zio:internal/FiberRuntime.scala:431-441).
FinishEval(f) ==
    /\ At(f, "EvDone")
    /\ ev' = [ev EXCEPT ![f] = IdleEv]
    /\ IF ev[f].interrupted
       THEN /\ alive' = [alive EXCEPT ![f] = "interrupted"]
            /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT
                         !.lIntr = cl[f].lIntr \/ cl[f].lState \in {"Starting", "Joining"},
                         !.timer = IF cl[f].timer = "Sleeping" THEN "Interrupted" ELSE cl[f].timer]]
            /\ UNCHANGED pi
       ELSE /\ pi' = [pi EXCEPT ![f] = @ + 1]
            /\ UNCHANGED <<alive, cl>>
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, scopes, refVars, histVars>>

(* ---- Interruption ---- *)

\* Fault: an external interrupt is sent to an evaluating caller (Fiber#interrupt).
\* Only callers with no open locally scope are interrupted, so their fiber ends
\* with the evaluation.
InjectInterrupt(f) ==
    /\ Alive(f)
    /\ ev[f].pc \notin {"Idle", "EvDone"}
    /\ ~ev[f].intrPending /\ ~ev[f].interrupted
    /\ scopes[f] = << >>
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.intrPending = TRUE]]
    /\ EvOnly

\* The interrupt takes effect at an interruptible step boundary
\* (zio:internal/FiberRuntime.scala:318-345): it replaces the current effect,
\* the foldCauseZIO/tapBoth/catchAllCause handlers are skipped (:1313-1345), and
\* the finalizers run: the stage's onExit (HookPipeline.scala:143) when it was
\* installed, else none.
TakeInterrupt(f) ==
    /\ Alive(f)
    /\ ev[f].intrPending /\ ~ev[f].unint
    /\ ev[f].pc \in InterruptiblePCs
    /\ LET e == ev[f] IN
       ev' = [ev EXCEPT ![f] = [e EXCEPT !.intrPending = FALSE, !.interrupted = TRUE, !.cz = CzIntr,
                                         !.pc = IF e.pc = "Serve" THEN "Serve" ELSE UnwindTarget(e)]]
    /\ EvOnly

\* An interrupt while the caller waits in the race: .onInterrupt(abandon)
\* (Evaluator.scala:300) runs first; the race's children are interrupted only
\* at the caller's final exit (FinishEval).
TakeInterruptInRace(f) ==
    /\ At(f, "Racing")
    /\ ev[f].intrPending /\ ~ev[f].unint
    /\ cl[f].cpc \in {"Racing", "AwaitR", "AwaitL"}
    /\ cl' = [cl EXCEPT ![f] = [@ EXCEPT !.cpc = "Ab1", !.cmode = "interrupt"]]
    /\ ev' = [ev EXCEPT ![f] = [@ EXCEPT !.intrPending = FALSE, !.interrupted = TRUE, !.cz = CzIntr]]
    /\ UNCHANGED <<hookVars, ctxVars, envVars, txVars, abandoned, progVars, refVars, histVars>>

(* ---- Environment ---- *)

\* Fault: the provider's value for k changes between two calls
\* (docs/transactions.md:59-60).
ChangeFlag(k) ==
    /\ provVal' = [provVal EXCEPT ![k] = IF @ = "v1" THEN "v2" ELSE "v1"]
    /\ UNCHANGED <<hookVars, ctxVars, status, txVars, abandoned, progVars, refVars, ev, cl, histVars>>

\* Every fiber has ended and every call fiber has ended.
Quiescent ==
    /\ \A f \in Fibers : alive[f] \in {"unborn", "done", "interrupted"}
    /\ \A f \in Fibers : /\ cl[f].dpc \in {"None", "End"}
                         /\ cl[f].lState \in {"None", "Done", "Interrupted"}
                         /\ cl[f].timer /= "Sleeping"

Terminated == Quiescent /\ UNCHANGED vars

(***************************************************************************)
(* Next                                                                     *)
(***************************************************************************)
ProgramStep(f) ==
    \/ StartEval(f)
    \/ TxOpenFresh(f) \/ TxOpenNestedFail(f) \/ TxOpenReuse(f)
    \/ TxRestore(f) \/ TxResult(f) \/ TxCloseReuse(f)
    \/ CtxOpen(f) \/ CtxClose(f)
    \/ ForkChild(f) \/ JoinChild(f) \/ AwaitChild(f)
    \/ ObserveTx(f)
    \/ AddZioApiHook(f) \/ AddHook(f) \/ ClearZioApiHooks(f) \/ ClearHooks(f)
    \/ SetGlobalContext(f) \/ SetClientContext(f) \/ Teardown(f)
    \/ EndFiber(f)

\* The caller's pipeline steps that are not faults.
PipelineStep(f) ==
    \/ ReadClientContext(f) \/ ReadApiHooks(f) \/ ReadClientHooks(f)
    \/ EnterHookStage(f) \/ BeforeHook(f)
    \/ TransactionLookup(f)
    \/ ServeOverride(f) \/ OverrideTypeMismatch(f) \/ CacheHit(f) \/ CacheHitNotServable(f) \/ CacheMiss(f)
    \/ GateStatusPass(f) \/ GateStatusReject(f)
    \/ UntimedCallForked(f) \/ UntimedReturn(f)
    \/ CapReject(f) \/ CapPassStartRace(f)
    \/ RaceLeftWins(f) \/ RaceReturnLeft(f) \/ RaceRightWins(f) \/ RaceReturnRight(f)
    \/ AbandonCas1(f) \/ AbandonCas2(f)
    \/ CallReturnedFailure(f) \/ CallReturnedUndecodable(f) \/ CallReturnedAnswer(f)
    \/ DecodedPromoteNotReady(f) \/ DecodedResolution(f)
    \/ GateRecheckPass(f)
    \/ TxRecord(f)
    \/ ReturnWithoutHooks(f) \/ TypedFailureTypeMismatch(f) \/ TypedFailureOther(f) \/ ErrorProbe(f)
    \/ CodedResolution(f) \/ CleanResolution(f)
    \/ ErrorHook(f) \/ AfterHook(f) \/ AfterDefectHandler(f)
    \/ FinallyProbe(f) \/ FinallyHook(f)
    \/ Serve(f) \/ FinishEval(f)
    \/ TakeInterrupt(f) \/ TakeInterruptInRace(f)

\* The call fiber D, the race's left child L and the timer.
DStep(f) ==
    \/ DInterruptedAtStart(f) \/ DCallStarting(f) \/ DTakeInterrupt(f)
    \/ DCasRunning(f) \/ DCasSkipped(f) \/ DEnterRegion(f) \/ DReturn(f) \/ DFin(f)
LStep(f) == LForkD(f) \/ LInterruptedAtStart(f) \/ LJoinDone(f) \/ LInterrupted(f)

\* The provider's choice of outcome when a call enters it, and its release.
ProviderStep(f) ==
    \/ \E o \in ProvOutcomes : UntimedEnter(f, o) \/ DEnter(f, o)
    \/ UntimedRelease(f) \/ DRelease(f)

FaultStep(f) ==
    \/ BeforeHookDefect(f) \/ AfterHookDefect(f) \/ ErrorHookDefect(f) \/ FinallyHookDefect(f)
    \/ GateStatusFlake(f) \/ GateRecheckFlake(f)
    \/ InjectInterrupt(f)

Next ==
    \/ \E f \in Fibers :
          \/ ProgramStep(f) \/ PipelineStep(f) \/ DStep(f) \/ LStep(f) \/ TimerFire(f)
          \/ ProviderStep(f) \/ FaultStep(f)
    \/ \E k \in Keys : ChangeFlag(k)
    \/ Terminated

Spec == Init /\ [][Next]_vars

(***************************************************************************)
(* base.cfg's setup (a .cfg cannot write sequences or functions): an        *)
(* opener P reads k1 untimed inside one block and forks A, which reads k1   *)
(* typed and timed; one API hook. Every action of Next is unbounded; the    *)
(* faults are finite per evaluation, ChangeFlag toggles between two values. *)
(***************************************************************************)
BaseFibers     == {"P", "A"}
BaseStart      == {"P"}
BaseProg       == [f \in BaseFibers |->
                     IF f = "P" THEN << TxOpenOp("T1", "Fail", 6), ForkOp("A"),
                                        EvalOp("k1", "Str", "total", FALSE, FALSE), JoinOp("A"), TxCloseOp >>
                     ELSE << EvalOp("k1", "Str", "typed", TRUE, FALSE) >>]
BaseHooks      == {"h1"}
BaseApiHooks   == << "h1" >>
BaseClientHooks == << >>
BaseHookTypes  == [h \in BaseHooks |-> FlagTypes]
BaseKeys       == {"k1"}
BaseFlagTy     == [k \in BaseKeys |-> "Str"]
BaseTxIds      == {"T1"}
BaseOverrides  == [t \in BaseTxIds |-> [k \in BaseKeys |-> "none"]]
BaseOutcomes   == {"val", "throw"}

(***************************************************************************)
(* Invariants                                                               *)
(***************************************************************************)

EvDone(f) == ev[f].pc = "EvDone"
Defected(e) == e.bdefect \/ e.adefect \/ e.edefect \/ e.fdefect
NHooks(e) == Len(e.hooks)

(* ---- Structural / type ---- *)

TypeOK ==
    /\ \A f \in Fibers : alive[f] \in {"unborn", "running", "done", "interrupted"}
    /\ \A f \in Fibers : pi[f] \in 1..(Len(Prog[f]) + 1)
    /\ \A t \in TxIds : blockState[t] \in {"unopened", "open", "closed"}
    /\ status \in {"Ready", "ShuttingDown"}
    /\ \A k \in Keys : provVal[k] \in ProvValues
    /\ abandoned \in Nat
    /\ \A f \in Fibers : ev[f].pc \in
          {"Idle", "ReadClientCtx", "ReadApiHooks", "ReadClientHooks", "EnterStage", "Before",
           "TxLookup", "TxPath", "GateStatus", "UntimedCall", "UntimedEnter", "UntimedInProvider",
           "CapCheck", "Racing", "CallReturned", "Decoded", "GateRecheck", "TxRecord",
           "EvalReturned", "ErrorProbe", "ErrorStage", "After", "AfterDefect",
           "FinallyProbe", "Finally", "Serve", "EvDone"}
    /\ \A f \in Fibers : cl[f].call \in {"None", "NotStarted", "Running", "Done", "Abandoned", "Skipped"}
    /\ \A f \in Fibers : cl[f].dpc \in {"None", "Start", "Cas", "PreRegion", "InRegion", "InProvider", "Fin", "End"}
    /\ \A f \in Fibers : cl[f].cpc \in {"None", "Racing", "AwaitR", "AwaitL", "Ab1", "Ab2", "Done"}
    /\ \A f \in Fibers : ev[f].slot \in {"None", "TM", "GEN"}
    /\ \A f \in Fibers : Len(ev[f].ran) = Len(ev[f].hooks)

\* The stage index stays inside the composed list while a stage runs.
HookIndexInRange ==
    \A f \in Fibers :
        ev[f].pc \in {"Before", "ErrorStage", "After", "Finally"} => ev[f].hi \in 1..NHooks(ev[f])

\* The abandoned count is exactly the calls that are Abandoned and whose call
\* fiber has not run its finalizer (one increment, one decrement).
AbandonedAccounting ==
    abandoned = Cardinality({f \in Fibers : cl[f].call = "Abandoned" /\ cl[f].dpc /= "End"})

(* ---- Scenario 1: transaction cache ---- *)

\* Within one transaction, every read of k that is served a clean value is
\* served the same value (docs/transactions.md:3-4, :57-60).
TxReadConsistency ==
    \A s1, s2 \in servedLog : (s1.tx = s2.tx /\ s1.key = s2.key) => s1.val = s2.val

\* Once a block has ended and no evaluation under it is in flight: every clean
\* value the block was served is what result shows for the key, and every clean
\* entry in result was served to a reader (or recorded by an evaluation that was
\* interrupted after GateRechecked, EvaluationInterruptionSpec.scala:183-185).
ResultMatchesServed ==
    \A t \in TxIds :
        (blockState[t] = "closed" /\ \A f \in Fibers : ev[f].tx /= t) =>
            /\ \A s \in servedLog :
                   (s.tx = t /\ s.inBlock) =>
                       (result[t][s.key].has /\ ~result[t][s.key].err /\ result[t][s.key].val = s.val)
            /\ \A k \in Keys :
                   (result[t][k].has /\ ~result[t][k].err) =>
                       \/ \E s \in servedLog : s.tx = t /\ s.key = k /\ s.val = result[t][k].val
                       \/ \E r \in recLog : r.tx = t /\ r.key = k /\ r.val = result[t][k].val /\ r.interrupted

\* MC-8 (D-10): a clean record is what its own caller was served, unless that
\* caller was interrupted after GateRechecked.
RecordMatchesServed ==
    \A r \in recLog : (~r.err /\ ~r.interrupted) => (r.servedClean /\ r.servedVal = r.val)

(* ---- Scenario 2: FiberRefs ---- *)

\* No fiber is served from, records into, observes, or nests in a
\* transaction whose block is not open.
NoTxAfterBlock == lateUses = {}

\* A fiber holds a transaction (or a scoped context) only if it inherited it
\* by fork, or set it in a block of its own that has not ended: the scope is
\* "the block, on this fiber and the fibers it forks" (docs/context.md:60;
\* docs/transactions.md:113-114, docs/architecture.md:53-54, :58).
FiberIsolation ==
    \A f \in Fibers :
        alive[f] /= "unborn" =>
            /\ RefGet(txRef[f], FrTxInit) \in legitTx[f]
            /\ RefGet(ctxRef[f], FrCtxInit) \in legitCtx[f]

\* In an open block, Fail fails before the body runs and Reuse runs the body
\* under the enclosing transaction (docs/transactions.md:99-114).
NestedPolicyConformance ==
    /\ \A n \in nestLog : (n.open /\ n.legit) =>
           ((n.pol = "Fail") = (n.outcome = "rejected"))
    /\ \A f \in Fibers :
           LET ts == TxScopes(f) IN
           (ts /= << >> /\ Head(ts).kind = "reuse" /\ blockState[Head(ts).tx] = "open"
            /\ Head(ts).tx \in legitTx[f] /\ ev[f].tx /= NoVal) => ev[f].tx = Head(ts).tx

(* ---- Scenario 3: snapshot ---- *)

\* Every stage runs over the list composed from the evaluation's two reads
\* (an evaluation interrupted before HookPipeline.scala:34 composed none).
HookSnapshotStable ==
    \A f \in Fibers :
        (ev[f].pc \in StagePCs /\ ev[f].composed) =>
            /\ ev[f].hooks = Compose(ev[f].snapApi, ev[f].snapClient, ev[f].ty)
            /\ Len(ev[f].ran) = NHooks(ev[f])

\* (snapApi, snapClient) was registered at one instant between the two reads.
NoTornHookRead == \A f \in Fibers : ~ev[f].tornHooks

\* (snapG, snapC) was set at one instant between the two reads.
NoTornContextRead == \A f \in Fibers : ~ev[f].tornCtx

(* ---- Scenario 4: stage routing ---- *)

\* The project's rules (HookOrderPropertySpec.scala:103-123, docs/hooks.md:84-92).
StageRouting ==
    \A f \in Fibers :
        LET e == ev[f]
            n == NHooks(e)
        IN /\ \A i \in 1..n : e.ran[i].b <= 1 /\ e.ran[i].a <= 1 /\ e.ran[i].e <= 1 /\ e.ran[i].fi <= 1
           /\ \A i, j \in 1..n : (i < j /\ e.ran[j].b = 1) => e.ran[i].b = 1     \* before in order
           /\ \A i, j \in 1..n : (i < j /\ e.ran[i].a = 1) => e.ran[j].a = 1     \* after in reverse
           /\ \A i, j \in 1..n : (i < j /\ e.ran[i].e = 1) => e.ran[j].e = 1     \* error in reverse
           /\ \A i, j \in 1..n : (i < j /\ e.ran[i].fi = 1) => e.ran[j].fi = 1   \* finallyAfter in reverse
           \* after only on a clean resolution
           /\ \A i \in 1..n : e.ran[i].a = 1 => e.route \in {"clean", "afterDefect"}
           \* error only on a typed failure, an error code, or a before/after defect
           /\ \A i \in 1..n : e.ran[i].e = 1 => e.route \in {"typed", "coded", "beforeDefect", "afterDefect"}
           \* finallyAfter last
           /\ \A i \in 1..n : e.ran[i].fi = 1 => e.pc \in {"Finally", "Serve", "EvDone"}

\* An evaluation that entered the hook stage ends with one finallyAfter per
\* hook (EvaluationInterruptionSpec.scala:16, per hook).
FinallyOncePerHook ==
    \A f \in Fibers :
        (EvDone(f) /\ ev[f].stageEntered) => \A i \in 1..NHooks(ev[f]) : ev[f].ran[i].fi = 1

\* When the error stage runs, every hook gets error (spec 4.4.4); an external
\* interruption may cut it short.
ErrorReachesAll ==
    \A f \in Fibers :
        (EvDone(f) /\ ev[f].errStarted /\ ~ev[f].interrupted) =>
            \A i \in 1..NHooks(ev[f]) : ev[f].ran[i].e = 1

\* finallyAfter's details are what the total tier serves; the pinned exception
\* is None when no answer was obtained (HookErrorRoutingSpec.scala:261-286).
\* Interrupted evaluations (pinned: None) and a finallyAfter defect (which
\* happens after the details were handed over) are out of the comparison.
FinallyDetailsMatchServed ==
    \A f \in Fibers :
        LET e == ev[f] IN
        (EvDone(f) /\ e.stageEntered /\ ~e.interrupted /\ ~e.fdefect) =>
            IF e.answered THEN DetailsAsServed(e.fdetails) = TotalServed(e.cz, e.eres)
            ELSE e.fdetails.kind = "None"

\* A typed failure or an error-coded resolution stays part of the final
\* outcome (HookPipeline.scala:73-74). An after defect replaces a clean
\* resolution by design (spec 4.4.8); a finallyAfter defect is D-9's.
OriginalOutcomeKept ==
    \A f \in Fibers :
        LET e == ev[f] IN
        (EvDone(f) /\ e.stageEntered /\ ~e.interrupted /\ ~e.fdefect) =>
            /\ e.route = "typed" => (e.cz.fail /\ e.cz.err = e.efail)
            /\ e.route = "coded" => e.cz.ok

\* after and error together at most once per hook. Violated by design after an
\* after defect (spec 4.4.5); checked only to characterise D-8.
OutcomeOncePerHook ==
    \A f \in Fibers : \A i \in 1..NHooks(ev[f]) : ev[f].ran[i].a + ev[f].ran[i].e <= 1

(* ---- Scenarios 4 and 5: interruption and the call ---- *)

\* EvaluationInterruptionSpec.scala:14-18 for every evaluation: an interrupted
\* caller (no hook defects) ends Interrupted, never Die; finallyAfter runs once
\* iff the stage was entered; the provider is entered iff the call started
\* (CallForked; on the timed path D's CallForked is inside the region, and
\* only the step from the probe to the provider lies between them); the cache
\* gains the key only after GateRechecked; no abandoned call stays counted
\* once every call has returned.
\* The suite states and tests this for timed evaluations (:105). On the untimed
\* path CallForked (Evaluator.scala:303) comes before ZIO.blocking's shift,
\* where an interrupt still stops the call (R-2, OBS-8): there the provider is
\* never entered without the call having started, and is entered whenever the
\* call started and the caller was not interrupted (bug hunting, s4_routing).
InterruptContract ==
    /\ \A f \in Fibers :
           LET e == ev[f] IN
           (EvDone(f) /\ e.interrupted /\ ~Defected(e)) =>
               /\ e.cz = CzIntr /\ e.final.kind = "intr"
               /\ \A i \in 1..NHooks(e) : e.ran[i].fi = (IF e.stageEntered THEN 1 ELSE 0)
    /\ \A f \in Fibers : (EvDone(f) /\ ~ev[f].timed) =>
           /\ ev[f].entered => ev[f].callStarted
           /\ ~ev[f].interrupted => (ev[f].callStarted = ev[f].entered)
    /\ \A f \in Fibers : cl[f].dpc /= "InRegion" => cl[f].started = cl[f].entered
    /\ \A f \in Fibers : ev[f].recorded => ev[f].passedRecheck
    /\ (\A f \in Fibers : cl[f].dpc \in {"None", "End"}) => abandoned = 0

\* Once a caller's abandon has finished, a call that is in the provider, or
\* inside the uninterruptible region on its way there, and has not returned is
\* Abandoned and counted (Evaluator.scala:258-263, :275-277).
CountedWhileAbandoned ==
    \A f \in Fibers : (cl[f].abDone /\ cl[f].dpc \in {"InRegion", "InProvider"}) => cl[f].call = "Abandoned"

\* With no call in flight, abandoned = 0 (#633).
NoCounterDrift ==
    (\A f \in Fibers : cl[f].dpc \in {"None", "End"} /\ cl[f].cpc \notin {"Ab1", "Ab2"}) => abandoned = 0

=============================================================================
