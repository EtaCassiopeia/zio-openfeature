------------------------------ MODULE Deferred ------------------------------
(***************************************************************************)
(* Module A of the modeling brief: one DeferredProvider instance, the      *)
(* delegate it builds, the registrations that initialize it, and the       *)
(* threads that shut it down, evaluate through it or read it.              *)
(*                                                                         *)
(* One action is one atomic step of one thread: one access to a shared     *)
(* cell, or the start or the end of a call that may block or throw.  The   *)
(* variables are declared and explained in module State.                   *)
(*                                                                         *)
(* Code cited as FILE:line, commit f5621196 and Java SDK 1.23.0:           *)
(*   DP   extras/src/main/scala/zio/openfeature/extras/                    *)
(*        DeferredProvider.scala                                           *)
(*   MP   core/src/main/scala/zio/openfeature/internal/ManagedProvider.scala *)
(*   LM   the same directory, LongAwareMultiProvider.scala                 *)
(*   EB   the same directory, EventBridge.scala                            *)
(*   SM   FeatureProviderStateManager.java                                 *)
(*   PR   ProviderRepository.java                                          *)
(*   API  OpenFeatureAPI.java                                              *)
(*   CL   OpenFeatureClient.java                                           *)
(*                                                                         *)
(* The SDK and the delegate are the environment: the module says what they *)
(* do, and no property is about them alone.                                *)
(***************************************************************************)
EXTENDS State, Naturals, Sequences, FiniteSets

CONSTANTS
    Domains,         \* registrations that initialize the instance: domains, or chains or wrappers over it
    SharedManager,   \* TRUE: one state manager for all of them, as for two domains of one API (PR:171-180);
                     \* FALSE: one each, as for two chains, two wrappers, or an instance bound again (PR:173-175)
    Stoppers,        \* callers of shutdown(): a replacement (PR:277-286), api.shutdown() (PR:372-377), a layer's release
    Evals,           \* evaluations
    EvalPaths,       \* which way they come: "client" (CL:183-213), "direct" (a chain or a wrapper calls the getter)
    Readers,         \* threads that make two reads of the provider itself, one after the other
    ConstructModes,  \* how construct() may end: "returns", "throws"
    StartModes,      \* how the delegate's initialize() may behave: "returns", "throws",
                     \* "untilReleased" (blocks, and something outside may end it at any time or never),
                     \* "untilShutdown" (blocks until the delegate's own shutdown() is called)
    StopModes        \* how the delegate's shutdown() may behave: "returns", "throws", "blocks"

-----------------------------------------------------------------------------
(* Helpers *)

Managers      == IF SharedManager THEN {"shared"} ELSE Domains
ManagerOf(d)  == IF SharedManager THEN "shared" ELSE d

StopStarted   == \E s \in Stoppers : sPc[s] # "idle"
StopReturned  == \E s \in Stoppers : sPc[s] = "done"

\* The steps between a won claim and the end of initialize().
ConstructionPcs == {"construct", "start", "starting", "publish", "teardown", "stopping"}
\* initialize() of the instance has ended for d: what follows is the SDK's.
EndedPcs        == {"ret", "fail", "clear", "handlers", "done"}
Ended(d)        == cPc[d] \in EndedPcs /\ outcome[d] # "none"

NewEval == [pc |-> "idle", mgr |-> "none", hooks |-> "none", answer |-> "none", late |-> FALSE]

DeferredInit ==
    /\ st = "NotStarted"                                    \* DP:48
    /\ dPhase = "none" /\ dStartMode = "none" /\ dStopMode = "none"
    /\ dStop = "none" /\ dShutdowns = 0
    /\ slot = [d \in Domains |-> "none"]
    /\ mState = [m \in Managers |-> "NOT_READY"]            \* SM:12
    /\ mInited = [m \in Managers |-> FALSE]                 \* SM:11
    /\ readyRan = [d \in Domains |-> {}]
    /\ cPc = [d \in Domains |-> "idle"]
    /\ outcome = [d \in Domains |-> "none"]
    /\ claimer = "none"
    /\ overtaken = FALSE
    /\ startedLate = FALSE
    /\ sPc = [s \in Stoppers |-> "idle"]
    /\ sResult = [s \in Stoppers |-> "none"]
    /\ interrupted = FALSE
    /\ ev = [e \in Evals |-> NewEval]
    /\ seen = [r \in Readers |-> <<>>]

-----------------------------------------------------------------------------
(* The SDK's registration and init task, up to the call of initialize().   *)

\* setProvider puts the manager of the instance into the slot, a new one if there is none, and hands the start to the
\* init executor.  Core's wrapper (MP:1055-1088) passes the same calls on and needs no step of its own.  For a chain or
\* a wrapper over the instance the manager is that of the chain or wrapper, whose own initialize() ends when the call
\* into the instance does (LM:230).
Bind(d) ==
    /\ InDeferred
    /\ cPc[d] = "idle"
    /\ slot' = [slot EXCEPT ![d] = ManagerOf(d)]            \* PR:171-180, PR:183-185
    /\ cPc' = [cPc EXCEPT ![d] = "check"]                   \* PR:191-194
    /\ UNCHANGED <<st, delegateVars, mState, mInited, readyRan, outcome, claimer, overtaken, startedLate, stopVars,
                   observerVars>>

InitCheck(d) ==
    /\ InDeferred
    /\ cPc[d] = "check"
    /\ cPc' = [cPc EXCEPT ![d] =
                 IF mState[slot[d]] = "NOT_READY" THEN "guard"   \* PR:257
                 ELSE "done"]                                    \* neither a start nor handlers (PR:261)
    /\ UNCHANGED <<st, delegateVars, sdkVars, outcome, claimer, overtaken, startedLate, stopVars, observerVars>>

InitGuard(d) ==
    /\ InDeferred
    /\ cPc[d] = "guard"
    /\ mInited' = [mInited EXCEPT ![slot[d]] = TRUE]        \* isInitialized.getAndSet(true) (SM:26)
    /\ cPc' = [cPc EXCEPT ![d] =
                 IF mInited[slot[d]] THEN "handlers"        \* returns without a call (SM:27), and afterInit runs (PR:259)
                 ELSE "claim"]                              \* provider.initialize(...) (SM:30)
    /\ UNCHANGED <<st, delegateVars, slot, mState, readyRan, outcome, claimer, overtaken, startedLate, stopVars,
                   observerVars>>

-----------------------------------------------------------------------------
(* doInitialize (DP:66-85)                                                 *)

Claim(d) ==
    /\ InDeferred
    /\ cPc[d] = "claim"
    /\ IF st = "NotStarted"                                 \* compareAndSet(NotStarted, Constructing) (DP:67)
       THEN /\ st' = "Constructing"
            /\ claimer' = d
            /\ cPc' = [cPc EXCEPT ![d] = "construct"]       \* construct() begins (DP:71)
       ELSE /\ cPc' = [cPc EXCEPT ![d] = "lose"]            \* DP:85
            /\ UNCHANGED <<st, claimer>>
    /\ UNCHANGED <<delegateVars, sdkVars, outcome, overtaken, startedLate, stopVars, observerVars>>

LosingRead(d) ==
    /\ InDeferred
    /\ cPc[d] = "lose"
    /\ IF st = "Shutdown"                                   \* stateRef.get() == Shutdown (DP:85)
       THEN /\ outcome' = [outcome EXCEPT ![d] = "fatal"]   \* throw shutDownError (DP:85, DP:96-97)
            /\ cPc' = [cPc EXCEPT ![d] = "fail"]
       ELSE /\ outcome' = [outcome EXCEPT ![d] = "ok"]      \* returns normally, Constructing or Active alike (DP:62, DP:85)
            /\ cPc' = [cPc EXCEPT ![d] = "ret"]
    /\ UNCHANGED <<st, delegateVars, sdkVars, claimer, overtaken, startedLate, stopVars, observerVars>>

ConstructEnd(d) ==
    /\ InDeferred
    /\ cPc[d] = "construct"
    /\ "returns" \in ConstructModes
    /\ dPhase' = "built"                                    \* only this thread knows the delegate (DP:70-71)
    /\ cPc' = [cPc EXCEPT ![d] = "start"]
    /\ UNCHANGED <<st, dStartMode, dStopMode, dStop, dShutdowns, sdkVars, outcome, claimer, overtaken, startedLate,
                   stopVars, observerVars>>

ConstructThrow(d) ==
    /\ InDeferred
    /\ cPc[d] = "construct"
    /\ "throws" \in ConstructModes \/ interrupted
    /\ st' = "Shutdown"                                     \* DP:72
    /\ outcome' = [outcome EXCEPT ![d] = "error"]           \* throw t, whatever the cell held before (DP:72)
    /\ cPc' = [cPc EXCEPT ![d] = "fail"]
    /\ UNCHANGED <<delegateVars, sdkVars, claimer, overtaken, startedLate, stopVars, observerVars>>

\* The delegate's initialize() begins.  Nothing reads the cell between DP:71 and here.
StartDelegate(d) ==
    /\ InDeferred
    /\ cPc[d] = "start"
    /\ \E mode \in StartModes : dStartMode' = mode
    /\ dPhase' = "starting"                                 \* runDelegateInit(delegate) (DP:75, DP:99-103)
    /\ startedLate' = StopReturned                          \* history: it began after shutdown() had returned
    /\ cPc' = [cPc EXCEPT ![d] = "starting"]
    /\ UNCHANGED <<st, dStopMode, dStop, dShutdowns, sdkVars, outcome, claimer, overtaken, stopVars, observerVars>>

DelegateUp(d) ==
    /\ InDeferred
    /\ cPc[d] = "starting"
    /\ \/ dStartMode \in {"returns", "untilReleased"}
       \/ dStartMode = "untilShutdown" /\ dShutdowns > 0    \* only its own shutdown() ends the wait
    /\ dPhase' = "up"                                       \* the call at DP:75 returns
    /\ cPc' = [cPc EXCEPT ![d] = "publish"]
    /\ UNCHANGED <<st, dStartMode, dStopMode, dStop, dShutdowns, sdkVars, outcome, claimer, overtaken, startedLate,
                   stopVars, observerVars>>

\* The throw is seen by this thread only, so it and the store of DP:78 are one step.
DelegateFails(d) ==
    /\ InDeferred
    /\ cPc[d] = "starting"
    /\ dStartMode = "throws" \/ interrupted
    /\ dPhase' = "failed"                                   \* DP:76-77
    /\ st' = "Shutdown"                                     \* DP:78
    /\ outcome' = [outcome EXCEPT ![d] = "error"]           \* the delegate's own exception is rethrown (DP:79, DP:93)
    /\ cPc' = [cPc EXCEPT ![d] = "teardown"]
    /\ UNCHANGED <<dStartMode, dStopMode, dStop, dShutdowns, sdkVars, claimer, overtaken, startedLate, stopVars,
                   observerVars>>

Publish(d) ==
    /\ InDeferred
    /\ cPc[d] = "publish"
    /\ IF st = "Constructing"                               \* compareAndSet(Constructing, Active(delegate)) (DP:83)
       THEN /\ st' = "Active"
            /\ outcome' = [outcome EXCEPT ![d] = "ok"]
            /\ cPc' = [cPc EXCEPT ![d] = "ret"]
       ELSE /\ outcome' = [outcome EXCEPT ![d] = "fatal"]   \* shutDownError (DP:84, DP:96-97)
            /\ cPc' = [cPc EXCEPT ![d] = "teardown"]
            /\ UNCHANGED st
    /\ UNCHANGED <<delegateVars, sdkVars, claimer, overtaken, startedLate, stopVars, observerVars>>

\* shutDownAfter (DP:90-94), reached from DP:79 and DP:84: the delegate's shutdown() runs on the init thread, and only
\* then does initialize() throw.
TeardownStart(d) ==
    /\ InDeferred
    /\ cPc[d] = "teardown"
    /\ \E mode \in StopModes : dStopMode' = mode
    /\ dShutdowns' = dShutdowns + 1                         \* delegate.shutdown() (DP:91)
    /\ dStop' = "running"
    /\ cPc' = [cPc EXCEPT ![d] = "stopping"]
    /\ UNCHANGED <<st, dPhase, dStartMode, sdkVars, outcome, claimer, overtaken, startedLate, stopVars, observerVars>>

TeardownEnd(d) ==
    /\ InDeferred
    /\ cPc[d] = "stopping"
    /\ dStopMode \in {"returns", "throws"} \/ interrupted   \* a throw is added as suppressed (DP:92)
    /\ dStop' = "done"
    /\ cPc' = [cPc EXCEPT ![d] = "fail"]                    \* throw cause (DP:79, DP:84, DP:93)
    /\ UNCHANGED <<st, dPhase, dStartMode, dStopMode, dShutdowns, sdkVars, outcome, claimer, overtaken, startedLate,
                   stopVars, observerVars>>

-----------------------------------------------------------------------------
(* What the SDK does with the end of initialize().                         *)

StoreReady(d) ==
    /\ InDeferred
    /\ cPc[d] = "ret"
    /\ mState' = [mState EXCEPT ![slot[d]] = "READY"]       \* a normal return means ready (SM:31)
    /\ cPc' = [cPc EXCEPT ![d] = "handlers"]
    /\ UNCHANGED <<st, delegateVars, slot, mInited, readyRan, outcome, claimer, overtaken, startedLate, stopVars,
                   observerVars>>

StoreFailed(d) ==
    /\ InDeferred
    /\ cPc[d] = "fail"
    /\ mState' = [mState EXCEPT ![slot[d]] =
                    IF outcome[d] = "fatal" THEN "FATAL"    \* PROVIDER_FATAL (SM:33-34)
                    ELSE "ERROR"]                           \* SM:36, SM:41
    /\ cPc' = [cPc EXCEPT ![d] = "clear"]
    /\ UNCHANGED <<st, delegateVars, slot, mInited, readyRan, outcome, claimer, overtaken, startedLate, stopVars,
                   observerVars>>

ClearInited(d) ==
    /\ InDeferred
    /\ cPc[d] = "clear"
    /\ mInited' = [mInited EXCEPT ![slot[d]] = FALSE]       \* SM:38, SM:42
    /\ cPc' = [cPc EXCEPT ![d] = "done"]                    \* afterError, no READY handlers (PR:262-274)
    /\ UNCHANGED <<st, delegateVars, slot, mState, readyRan, outcome, claimer, overtaken, startedLate, stopVars,
                   observerVars>>

\* What the READY handlers of domain x meet.  Core drops a READY for a slot whose manager still says NOT_READY
\* (EB:251-282): that early call is the SDK's (SM:26-28 with PR:258-259) and no finding.
HandlersMeet(x) ==
    IF mState[slot[x]] # "READY" THEN "managerNotReady"
    ELSE IF StopStarted THEN "stopped"
    ELSE IF st = "Active" THEN "serving"
    ELSE "notServing"

\* emitReady runs the handlers of every domain bound to the instance (PR:259, API:303-308, API:524-549).
ReadyHandlers(d) ==
    /\ InDeferred
    /\ cPc[d] = "handlers"
    /\ readyRan' = [x \in Domains |->
                      IF slot[x] = slot[d] THEN readyRan[x] \cup {HandlersMeet(x)} ELSE readyRan[x]]
    /\ cPc' = [cPc EXCEPT ![d] = "done"]
    /\ UNCHANGED <<st, delegateVars, slot, mState, mInited, outcome, claimer, overtaken, startedLate, stopVars,
                   observerVars>>

-----------------------------------------------------------------------------
(* shutdown() (DP:113-119)                                                 *)

ShutdownSwap(s) ==
    /\ InDeferred
    /\ sPc[s] = "idle"
    /\ st' = "Shutdown"                                     \* getAndSet(Shutdown) (DP:114)
    /\ overtaken' = (overtaken \/ st = "Constructing")      \* history: the init thread is left to clean up (DP:116-118)
    /\ sPc' = [sPc EXCEPT ![s] =
                 IF st = "Active" THEN "call"               \* DP:115
                 ELSE "return"]                             \* NotStarted, Constructing, Shutdown: nothing (DP:118)
    /\ UNCHANGED <<delegateVars, sdkVars, cPc, outcome, claimer, startedLate, sResult, interrupted, observerVars>>

ShutdownDelegateStart(s) ==
    /\ InDeferred
    /\ sPc[s] = "call"
    /\ \E mode \in StopModes : dStopMode' = mode
    /\ dShutdowns' = dShutdowns + 1                         \* delegate.shutdown() (DP:115)
    /\ dStop' = "running"
    /\ sPc' = [sPc EXCEPT ![s] = "stopping"]
    /\ UNCHANGED <<st, dPhase, dStartMode, sdkVars, callerVars, sResult, interrupted, observerVars>>

ShutdownDelegateEnd(s) ==
    /\ InDeferred
    /\ sPc[s] = "stopping"
    /\ dStopMode \in {"returns", "throws"} \/ interrupted
    /\ dStop' = "done"
    /\ sResult' = [sResult EXCEPT ![s] =
                     IF dStopMode = "returns" THEN "ok" ELSE "threw"]   \* a throw reaches the caller (DP:115)
    /\ sPc' = [sPc EXCEPT ![s] = "return"]
    /\ UNCHANGED <<st, dPhase, dStartMode, dStopMode, dShutdowns, sdkVars, callerVars, interrupted, observerVars>>

ShutdownReturn(s) ==
    /\ InDeferred
    /\ sPc[s] = "return"
    /\ sResult' = [sResult EXCEPT ![s] = IF @ = "none" THEN "ok" ELSE @]
    /\ sPc' = [sPc EXCEPT ![s] = "done"]                    \* DP:119
    /\ UNCHANGED <<st, delegateVars, sdkVars, callerVars, interrupted, observerVars>>

\* Fault.  api.shutdown() submits the provider's shutdown() (PR:373-377), waits for its tasks, and after 3 s interrupts
\* them (PR:380-382): a call that blocks in construct(), or in the delegate's initialize() or shutdown(), then throws.
\* At most once: a repository shuts down once (PR:353-355).
Interrupt ==
    /\ InDeferred
    /\ ~interrupted
    /\ StopStarted
    /\ interrupted' = TRUE
    /\ UNCHANGED <<st, delegateVars, sdkVars, callerVars, sPc, sResult, observerVars>>

-----------------------------------------------------------------------------
(* An evaluation, through the SDK client (four steps) or directly (two).   *)

EvalState(e, d) ==
    /\ InDeferred
    /\ "client" \in EvalPaths
    /\ ev[e].pc = "idle"
    /\ slot[d] # "none"
    /\ ev' = [ev EXCEPT ![e].pc = "hooks",
                        ![e].mgr = mState[slot[d]],         \* the manager and its state, read once (CL:184-187)
                        ![e].late = StopReturned]           \* history: shutdown() had returned before it began
    /\ UNCHANGED <<st, delegateVars, sdkVars, callerVars, stopVars, seen>>

EvalHooks(e) ==
    /\ InDeferred
    /\ ev[e].pc = "hooks"
    /\ ev' = [ev EXCEPT ![e].pc = "answer",
                        ![e].hooks = IF st = "Active" THEN "delegate" ELSE "empty"]   \* CL:192, DP:127-131
    /\ UNCHANGED <<st, delegateVars, sdkVars, callerVars, stopVars, seen>>

EvalAnswer(e) ==
    /\ InDeferred
    /\ ev[e].pc = "answer"
    /\ ev' = [ev EXCEPT ![e] =
                IF ev[e].mgr = "NOT_READY"                  \* CL:205-207
                THEN [@ EXCEPT !.pc = "done", !.answer = "notReady"]
                ELSE IF ev[e].mgr = "FATAL"                 \* CL:208-210
                THEN [@ EXCEPT !.pc = "done", !.answer = "fatal"]
                ELSE IF st = "Active"                       \* CL:212-213, then delegateOr's read (DP:137-138)
                THEN [@ EXCEPT !.pc = "delegate"]
                ELSE [@ EXCEPT !.pc = "done", !.answer = "notReady"]]                 \* DP:139
    /\ UNCHANGED <<st, delegateVars, sdkVars, callerVars, stopVars, seen>>

\* A chain or a wrapper calls the getter without the manager's check.
EvalDirect(e) ==
    /\ InDeferred
    /\ "direct" \in EvalPaths
    /\ ev[e].pc = "idle"
    /\ ev' = [ev EXCEPT ![e] =
                IF st = "Active"                            \* DP:137-138
                THEN [@ EXCEPT !.pc = "delegate", !.late = StopReturned]
                ELSE [@ EXCEPT !.pc = "done", !.answer = "notReady", !.late = StopReturned]]   \* DP:139
    /\ UNCHANGED <<st, delegateVars, sdkVars, callerVars, stopVars, seen>>

\* f(delegate) (DP:138): the delegate read one step earlier may have been told to shut down meanwhile.
EvalDelegate(e) ==
    /\ InDeferred
    /\ ev[e].pc = "delegate"
    /\ ev' = [ev EXCEPT ![e].pc = "done", ![e].answer = "delegate"]
    /\ UNCHANGED <<st, delegateVars, sdkVars, callerVars, stopVars, seen>>

\* getState (DP:56-60), isDomainScoped (DP:107-111), track (DP:121-125), getProviderHooks (DP:127-131) and a getter
\* (DP:136-140) each read the cell once and answer as the delegate or as not ready.  A delegate that is in the cell is
\* taken to report READY; it may stop doing so once a shutdown() has begun, which HandOverConsistent allows for.  The
\* SDK calls track whatever its manager says (CL:259-264).
ReadCalls == {"getState", "isDomainScoped", "track", "getProviderHooks", "getEvaluation"}

View == IF st = "Active" THEN "up"
        ELSE IF StopStarted THEN "stopped"                  \* not ready, and a shutdown() has begun
        ELSE "down"

Read(r, call) ==
    /\ InDeferred
    /\ call \in ReadCalls
    /\ Len(seen[r]) < 2
    /\ seen' = [seen EXCEPT ![r] = Append(@, View)]
    /\ UNCHANGED <<st, delegateVars, sdkVars, callerVars, stopVars, ev>>

-----------------------------------------------------------------------------
\* Everything but the fault that a configuration may have to bound.
DeferredSteps ==
    \/ \E d \in Domains :
         \/ Bind(d) \/ InitCheck(d) \/ InitGuard(d) \/ Claim(d) \/ LosingRead(d)
         \/ ConstructEnd(d) \/ ConstructThrow(d) \/ StartDelegate(d) \/ DelegateUp(d) \/ DelegateFails(d)
         \/ Publish(d) \/ TeardownStart(d) \/ TeardownEnd(d)
         \/ StoreReady(d) \/ StoreFailed(d) \/ ClearInited(d) \/ ReadyHandlers(d)
    \/ \E s \in Stoppers :
         ShutdownSwap(s) \/ ShutdownDelegateStart(s) \/ ShutdownDelegateEnd(s) \/ ShutdownReturn(s)
    \/ \E e \in Evals, d \in Domains : EvalState(e, d)
    \/ \E e \in Evals : EvalHooks(e) \/ EvalAnswer(e) \/ EvalDirect(e) \/ EvalDelegate(e)
    \/ \E r \in Readers, call \in ReadCalls : Read(r, call)

DeferredNext == DeferredSteps \/ Interrupt

\* Every call that has begun has ended: a state without another step that is not at rest is stuck.
DeferredAtRest ==
    /\ \A d \in Domains : cPc[d] \in {"idle", "done"}
    /\ \A s \in Stoppers : sPc[s] \in {"idle", "done"}
    /\ \A e \in Evals : ev[e].pc \in {"idle", "done"}

(* Weak fairness, thread by thread, for the liveness properties below.  Fair: the steps of the init thread           *)
(* (DP:67-85 and the SDK's own, SM:26-44, PR:257-259), which includes the return of construct() (DP:71), the end of  *)
(* a delegate's initialize() in the modes that end, and the end of a delegate's shutdown() that does not block; the  *)
(* steps of a shutdown() that has begun (DP:114-119).  Not fair, because nothing has to make them happen: that a     *)
(* registration, a shutdown() or an evaluation begins, that construct() throws, that something outside releases a    *)
(* start ("untilReleased"), and an interrupt.                                                                        *)
FairInitStep(d) ==
    \/ InitCheck(d) \/ InitGuard(d) \/ Claim(d) \/ LosingRead(d)
    \/ ConstructEnd(d) \/ StartDelegate(d)
    \/ dStartMode # "untilReleased" /\ DelegateUp(d)
    \/ dStartMode = "throws" /\ DelegateFails(d)
    \/ Publish(d) \/ TeardownStart(d)
    \/ dStopMode # "blocks" /\ TeardownEnd(d)
    \/ StoreReady(d) \/ StoreFailed(d) \/ ClearInited(d) \/ ReadyHandlers(d)

FairStopStep(s) ==
    \/ ShutdownDelegateStart(s)
    \/ dStopMode # "blocks" /\ ShutdownDelegateEnd(s)
    \/ ShutdownReturn(s)

DeferredFairness ==
    /\ \A d \in Domains : WF_vars(FairInitStep(d))
    /\ \A s \in Stoppers : WF_vars(FairStopStep(s))

-----------------------------------------------------------------------------
(* Structure *)

DeferredTypeOK ==
    /\ st \in {"NotStarted", "Constructing", "Active", "Shutdown"}
    /\ dPhase \in {"none", "built", "starting", "up", "failed"}
    /\ dStartMode \in StartModes \cup {"none"}
    /\ dStopMode \in StopModes \cup {"none"}
    /\ dStop \in {"none", "running", "done"}
    /\ dShutdowns \in Nat
    /\ slot \in [Domains -> Managers \cup {"none"}]
    /\ mState \in [Managers -> {"NOT_READY", "READY", "ERROR", "FATAL"}]
    /\ mInited \in [Managers -> BOOLEAN]
    /\ readyRan \in [Domains -> SUBSET {"managerNotReady", "stopped", "serving", "notServing"}]
    /\ cPc \in [Domains -> {"idle", "check", "guard", "claim", "lose"} \cup ConstructionPcs \cup EndedPcs]
    /\ outcome \in [Domains -> {"none", "ok", "fatal", "error"}]
    /\ claimer \in Domains \cup {"none"}
    /\ overtaken \in BOOLEAN /\ startedLate \in BOOLEAN /\ interrupted \in BOOLEAN
    /\ sPc \in [Stoppers -> {"idle", "call", "stopping", "return", "done"}]
    /\ sResult \in [Stoppers -> {"none", "ok", "threw"}]
    /\ ev \in [Evals -> [pc : {"idle", "hooks", "answer", "delegate", "done"},
                         mgr : {"none", "NOT_READY", "READY", "ERROR", "FATAL"},
                         hooks : {"none", "delegate", "empty"},
                         answer : {"none", "notReady", "fatal", "delegate"},
                         late : BOOLEAN]]
    /\ \A r \in Readers : Len(seen[r]) <= 2 /\ \A i \in 1..Len(seen[r]) : seen[r][i] \in {"up", "down", "stopped"}

\* construct() runs at most once: only the call that won the CAS of DP:67 is ever inside DP:70-84.
OneConstruction == \A d \in Domains : cPc[d] \in ConstructionPcs => claimer = d

\* The cell offers a delegate only when it has started and nobody has told it to shut down (DP:83, DP:114).
ActiveIsServing == st = "Active" => dPhase = "up" /\ dShutdowns = 0

\* Shutdown is never left: DP:67 and DP:83 replace other states only.
ShutdownIsFinal == [][st = "Shutdown" => st' = "Shutdown"]_vars

-----------------------------------------------------------------------------
(* Contracts, by the names of the brief's section 5 *)

\* The delegate's shutdown() is started at most once.
AtMostOneShutdown == dShutdowns <= 1

\* Once every caller has finished and the cell is Shutdown, a delegate that was built has been shut down exactly once.
BuiltDelegateDownAtRest ==
    (/\ \A d \in Domains : cPc[d] \in {"idle", "done"}
     /\ \A s \in Stoppers : sPc[s] \in {"idle", "done"}
     /\ st = "Shutdown"
     /\ dPhase # "none")
    => dShutdowns = 1

\* An evaluation that starts after shutdown() has returned never reaches the delegate.
NoEvaluationAfterShutdown == \A e \in Evals : ev[e].late => ev[e].pc # "delegate" /\ ev[e].answer # "delegate"

\* A thread that saw the provider as ready sees it as not ready afterwards only if a shutdown() has begun.
HandOverConsistent == \A r \in Readers : seen[r] # <<"up", "down">>

\* Until a shutdown() starts, a manager that reports READY has a serving instance behind it.
ReadyImpliesServing == ~StopStarted => \A m \in Managers : mState[m] = "READY" => st = "Active"

\* The same, only once no init task is running: a false READY that lasts.  The second question of MC-7.
SettledReadyServes ==
    (/\ ~StopStarted
     /\ \A d \in Domains : cPc[d] \in {"idle", "done"})
    => \A m \in Managers : mState[m] = "READY" => st = "Active"

\* Until a shutdown() starts, READY handlers of a domain whose manager reports READY run only while the instance serves.
ReadyHandlersOnlyWhenServing == \A d \in Domains : "notServing" \notin readyRan[d]

\* An evaluation through the client that the delegate answered also ran with the delegate's hooks.
HooksMatchAnswer ==
    \A e \in Evals : ev[e].answer = "delegate" /\ ev[e].hooks # "none" => ev[e].hooks = "delegate"

\* A call that claimed the construction and was overtaken by shutdown() ends with FatalError (DP:33-35).
OvertakenInitIsFatal == \A d \in Domains : claimer = d /\ overtaken /\ Ended(d) => outcome[d] = "fatal"

\* The delegate's initialize() does not start after shutdown() has returned.
NoInitAfterShutdown == ~startedLate

\* A delegate that was built is told to stop once the cell is Shutdown (DP:30-31).
BuiltDelegateEventuallyShutDown == (st = "Shutdown" /\ dPhase # "none") ~> (dShutdowns > 0)

\* A start that failed, or that a shutdown() overtook, is reported: the initialize() call ends (DP:76-79, DP:83-84).
FailedStart           == dPhase = "failed" \/ (dPhase = "up" /\ overtaken)
FailedStartIsReported == FailedStart ~> (\E d \in Domains : claimer = d /\ Ended(d))

=============================================================================
