--------------------------------- MODULE MC ---------------------------------
(***************************************************************************)
(* Model checking wrapper for base.tla.                                    *)
(*                                                                         *)
(* Bounded are the actions that bring something in from outside: new       *)
(* datafiles, unusable answers, deadlines and timeouts, an interrupt, and  *)
(* a client that its owner closes. Steps that react to the state are not   *)
(* bounded. Each action keeps a wrapper of its own, so that a              *)
(* counterexample shows its name.                                          *)
(*                                                                         *)
(* There is no VIEW that leaves the counters out: a state reached first    *)
(* with a used-up counter would then hide the same state with budget left, *)
(* and behaviour would be missed without a word.                           *)
(***************************************************************************)
EXTENDS base

CONSTANTS
    StartServing,        \* TRUE: start with a provider that is READY
    MaxPublish,          \* answers that bring a different revision
    MaxUnusable,         \* unusable answers below 400
    MaxDeadline,         \* passings of staleAfter
    MaxInitTimeout,      \* waits that initWait ends (P:176)
    MaxBlockingTimeout,  \* waits that the SDK's blocking timeout ends
    MaxCloseTimeout,     \* waits that closeTimeout ends
    MaxInterrupt,        \* interrupts of the initializing thread
    MaxOwnerClose,       \* closes of a caller-managed client by its owner
    BadAnswers           \* liveness only: what a service that has gone bad
                         \* for good answers, a subset of {failed, unusable}

VARIABLES
    used,     \* how often each bounded action has happened
    service   \* liveness only: any, or from some point on bad or good

mcVars == <<used, service>>
allVars == <<vars, mcVars>>

Kinds == {"publish", "unusable", "deadline", "initTimeout",
          "blockingTimeout", "closeTimeout", "interrupt", "ownerClose"}

\* The check and the count belong to the same step as the action.
Spend(kind, limit) == /\ used[kind] < limit
                      /\ used' = [used EXCEPT ![kind] = @ + 1]
                      /\ UNCHANGED service

-----------------------------------------------------------------------------
(* Bounded actions *)

\* A different revision is workload. The served revision again only restarts
\* the clock, so it needs no bound.
MCExecuteUsable(r) ==
    /\ ExecuteUsable(r)
    /\ IF r = projectConfig THEN UNCHANGED mcVars
                            ELSE Spend("publish", MaxPublish)

MCExecuteUnusable(stored) ==
    ExecuteUnusable(stored) /\ Spend("unusable", MaxUnusable)

\* After a rejected datafile a 304 is an unusable answer as well.
MCExecuteNotModified ==
    /\ ExecuteNotModified
    /\ IF rejectedStored THEN Spend("unusable", MaxUnusable)
                         ELSE UNCHANGED mcVars

MCDeadlinePasses == DeadlinePasses /\ Spend("deadline", MaxDeadline)

MCInitializeAwaitTimeout(i) ==
    InitializeAwaitTimeout(i) /\ Spend("initTimeout", MaxInitTimeout)

MCSdkBlockingTimeout(i) ==
    SdkBlockingTimeout(i) /\ Spend("blockingTimeout", MaxBlockingTimeout)

MCCloseEventProcessorTimeout(d) ==
    CloseEventProcessorTimeout(d) /\ Spend("closeTimeout", MaxCloseTimeout)

MCInterruptInitialize(i) ==
    InterruptInitialize(i) /\ Spend("interrupt", MaxInterrupt)

MCOwnerClosesClient ==
    OwnerClosesClient /\ Spend("ownerClose", MaxOwnerClose)

-----------------------------------------------------------------------------
(* Unbounded actions, grouped by thread *)

\* Starts of calls. Each call happens once, so the constants bound them.
MCSdkInitialize(i) == SdkInitialize(i) /\ UNCHANGED mcVars
MCShutdownStoreLifecycle(d) ==
    ShutdownStoreLifecycle(d) /\ UNCHANGED mcVars

\* EventProvider:109-122
MCDeliver(ev) == Deliver(ev) /\ UNCHANGED mcVars

\* initialize(), abortForShutdown(), failInitialize(), P:106-249
MCInitializeCasFresh(i) == InitializeCasFresh(i) /\ UNCHANGED mcVars
MCInitializeReadLifecycle(i) == InitializeReadLifecycle(i) /\ UNCHANGED mcVars
MCInitializeCasShutDown(i) == InitializeCasShutDown(i) /\ UNCHANGED mcVars
MCInitializeCasFailed(i) == InitializeCasFailed(i) /\ UNCHANGED mcVars
MCInitializeNewLatch(i) == InitializeNewLatch(i) /\ UNCHANGED mcVars
MCInitializeReadLatch(i) == InitializeReadLatch(i) /\ UNCHANGED mcVars
MCInitializeClearRevision(i) == InitializeClearRevision(i) /\ UNCHANGED mcVars
MCInitializeAddHandlerLock(i) ==
    InitializeAddHandlerLock(i) /\ UNCHANGED mcVars
MCInitializeAddHandlerPut(i) == InitializeAddHandlerPut(i) /\ UNCHANGED mcVars
MCInitializeStoreHandle(i) == InitializeStoreHandle(i) /\ UNCHANGED mcVars
MCInitializeCheckRegistered(i) ==
    InitializeCheckRegistered(i) /\ UNCHANGED mcVars
MCInitializeCheckDatafile(i) == InitializeCheckDatafile(i) /\ UNCHANGED mcVars
MCInitializeCallIsValid(i) == InitializeCallIsValid(i) /\ UNCHANGED mcVars
MCInitializeIsValidAnswer(i) == InitializeIsValidAnswer(i) /\ UNCHANGED mcVars
MCInitializeOpenLatch(i) == InitializeOpenLatch(i) /\ UNCHANGED mcVars
MCInitializeAwaitReleased(i) == InitializeAwaitReleased(i) /\ UNCHANGED mcVars
MCInitializeCheckWaited(i) == InitializeCheckWaited(i) /\ UNCHANGED mcVars
MCInitializeReadRevision(i) == InitializeReadRevision(i) /\ UNCHANGED mcVars
MCInitializeStoreRevision(i) == InitializeStoreRevision(i) /\ UNCHANGED mcVars
MCInitializeStoreReady(i) == InitializeStoreReady(i) /\ UNCHANGED mcVars
MCInitializeCheckReady(i) == InitializeCheckReady(i) /\ UNCHANGED mcVars
MCInitializeUndoReady(i) == InitializeUndoReady(i) /\ UNCHANGED mcVars
MCInitializeResetClock(i) == InitializeResetClock(i) /\ UNCHANGED mcVars
MCStartWatchdogPublish(i) == StartWatchdogPublish(i) /\ UNCHANGED mcVars
MCStartWatchdogSchedule(i) == StartWatchdogSchedule(i) /\ UNCHANGED mcVars
MCInitializeCheckWatchdog(i) == InitializeCheckWatchdog(i) /\ UNCHANGED mcVars
MCInitializeStopWatchdogTake(i) ==
    InitializeStopWatchdogTake(i) /\ UNCHANGED mcVars
MCInitializeStopWatchdogShut(i) ==
    InitializeStopWatchdogShut(i) /\ UNCHANGED mcVars
MCAbortForShutdownTakeHandle(i) ==
    AbortForShutdownTakeHandle(i) /\ UNCHANGED mcVars
MCAbortForShutdownRemove(i) == AbortForShutdownRemove(i) /\ UNCHANGED mcVars
MCAbortForShutdownStoreState(i) ==
    AbortForShutdownStoreState(i) /\ UNCHANGED mcVars
MCFailInitializeStopWatchdogTake(i) ==
    FailInitializeStopWatchdogTake(i) /\ UNCHANGED mcVars
MCFailInitializeStopWatchdogShut(i) ==
    FailInitializeStopWatchdogShut(i) /\ UNCHANGED mcVars
MCFailInitializeTakeHandle(i) ==
    FailInitializeTakeHandle(i) /\ UNCHANGED mcVars
MCFailInitializeRemove(i) == FailInitializeRemove(i) /\ UNCHANGED mcVars
MCFailInitializeStoreError(i) ==
    FailInitializeStoreError(i) /\ UNCHANGED mcVars
MCFailInitializeCasFailed(i) == FailInitializeCasFailed(i) /\ UNCHANGED mcVars
MCFailInitializeStoreNotReady(i) ==
    FailInitializeStoreNotReady(i) /\ UNCHANGED mcVars
MCSdkInitializeReturned(i) == SdkInitializeReturned(i) /\ UNCHANGED mcVars
MCSdkInitializeThrew(i) == SdkInitializeThrew(i) /\ UNCHANGED mcVars

MCInitThread(i) ==
    \/ MCInitializeCasFresh(i)
    \/ MCInitializeReadLifecycle(i)
    \/ MCInitializeCasShutDown(i)
    \/ MCInitializeCasFailed(i)
    \/ MCInitializeNewLatch(i)
    \/ MCInitializeReadLatch(i)
    \/ MCInitializeClearRevision(i)
    \/ MCInitializeAddHandlerLock(i)
    \/ MCInitializeAddHandlerPut(i)
    \/ MCInitializeStoreHandle(i)
    \/ MCInitializeCheckRegistered(i)
    \/ MCInitializeCheckDatafile(i)
    \/ MCInitializeCallIsValid(i)
    \/ MCInitializeIsValidAnswer(i)
    \/ MCInitializeOpenLatch(i)
    \/ MCInitializeAwaitReleased(i)
    \/ MCInitializeCheckWaited(i)
    \/ MCInitializeReadRevision(i)
    \/ MCInitializeStoreRevision(i)
    \/ MCInitializeStoreReady(i)
    \/ MCInitializeCheckReady(i)
    \/ MCInitializeUndoReady(i)
    \/ MCInitializeResetClock(i)
    \/ MCStartWatchdogPublish(i)
    \/ MCStartWatchdogSchedule(i)
    \/ MCInitializeCheckWatchdog(i)
    \/ MCInitializeStopWatchdogTake(i)
    \/ MCInitializeStopWatchdogShut(i)
    \/ MCAbortForShutdownTakeHandle(i)
    \/ MCAbortForShutdownRemove(i)
    \/ MCAbortForShutdownStoreState(i)
    \/ MCFailInitializeStopWatchdogTake(i)
    \/ MCFailInitializeStopWatchdogShut(i)
    \/ MCFailInitializeTakeHandle(i)
    \/ MCFailInitializeRemove(i)
    \/ MCFailInitializeStoreError(i)
    \/ MCFailInitializeCasFailed(i)
    \/ MCFailInitializeStoreNotReady(i)
    \/ MCSdkInitializeReturned(i)
    \/ MCSdkInitializeThrew(i)

\* shutdown(), P:251-269
MCShutdownReadLatch(d) == ShutdownReadLatch(d) /\ UNCHANGED mcVars
MCShutdownOpenLatch(d) == ShutdownOpenLatch(d) /\ UNCHANGED mcVars
MCShutdownStopWatchdogTake(d) ==
    ShutdownStopWatchdogTake(d) /\ UNCHANGED mcVars
MCShutdownStopWatchdogShut(d) ==
    ShutdownStopWatchdogShut(d) /\ UNCHANGED mcVars
MCShutdownTakeHandle(d) == ShutdownTakeHandle(d) /\ UNCHANGED mcVars
MCShutdownRemove(d) == ShutdownRemove(d) /\ UNCHANGED mcVars
MCCloseEventProcessorPutStop(d) ==
    CloseEventProcessorPutStop(d) /\ UNCHANGED mcVars
MCCloseEventProcessorStopped(d) ==
    CloseEventProcessorStopped(d) /\ UNCHANGED mcVars
MCCloseEventHandler(d) == CloseEventHandler(d) /\ UNCHANGED mcVars
MCCloseConfigManager(d) == CloseConfigManager(d) /\ UNCHANGED mcVars
MCCloseClearListeners(d) == CloseClearListeners(d) /\ UNCHANGED mcVars
MCCloseEventExecutor(d) == CloseEventExecutor(d) /\ UNCHANGED mcVars
MCCloseCmabClient(d) == CloseCmabClient(d) /\ UNCHANGED mcVars
MCShutdownStoreState(d) == ShutdownStoreState(d) /\ UNCHANGED mcVars

MCDownThread(d) ==
    \/ MCShutdownReadLatch(d)
    \/ MCShutdownOpenLatch(d)
    \/ MCShutdownStopWatchdogTake(d)
    \/ MCShutdownStopWatchdogShut(d)
    \/ MCShutdownTakeHandle(d)
    \/ MCShutdownRemove(d)
    \/ MCCloseEventProcessorPutStop(d)
    \/ MCCloseEventProcessorStopped(d)
    \/ MCCloseEventHandler(d)
    \/ MCCloseConfigManager(d)
    \/ MCCloseClearListeners(d)
    \/ MCCloseEventExecutor(d)
    \/ MCCloseCmabClient(d)
    \/ MCShutdownStoreState(d)

\* publication and the handler, P:136-146
MCPollAborted == PollAborted /\ UNCHANGED mcVars
MCSetConfigProject == SetConfigProject /\ UNCHANGED mcVars
MCSetConfigOptimizely == SetConfigOptimizely /\ UNCHANGED mcVars
MCSendBegin == SendBegin /\ UNCHANGED mcVars
MCHandlerOpenLatch == HandlerOpenLatch /\ UNCHANGED mcVars
MCHandlerReadCaptured == HandlerReadCaptured /\ UNCHANGED mcVars
MCHandlerReadCurrent == HandlerReadCurrent /\ UNCHANGED mcVars
MCHandlerEmit == HandlerEmit /\ UNCHANGED mcVars
MCSendNext == SendNext /\ UNCHANGED mcVars

MCPollerThread ==
    \/ MCPollAborted
    \/ MCSetConfigProject
    \/ MCSetConfigOptimizely
    \/ MCSendBegin
    \/ MCHandlerOpenLatch
    \/ MCHandlerReadCaptured
    \/ MCHandlerReadCurrent
    \/ MCHandlerEmit
    \/ MCSendNext

\* the watchdog's tick, P:303-324
MCTickReadLifecycle == TickReadLifecycle /\ UNCHANGED mcVars
MCTickReadClock == TickReadClock /\ UNCHANGED mcVars
MCTickCasStale == TickCasStale /\ UNCHANGED mcVars
MCTickCheckStale == TickCheckStale /\ UNCHANGED mcVars
MCTickEmitStale == TickEmitStale /\ UNCHANGED mcVars
MCTickUndoStale == TickUndoStale /\ UNCHANGED mcVars
MCTickCasReady == TickCasReady /\ UNCHANGED mcVars
MCTickCheckReady == TickCheckReady /\ UNCHANGED mcVars
MCTickEmitReady == TickEmitReady /\ UNCHANGED mcVars
MCTickUndoReady == TickUndoReady /\ UNCHANGED mcVars

MCTickThread ==
    \/ MCTickReadLifecycle
    \/ MCTickReadClock
    \/ MCTickCasStale
    \/ MCTickCheckStale
    \/ MCTickEmitStale
    \/ MCTickUndoStale
    \/ MCTickCasReady
    \/ MCTickCheckReady
    \/ MCTickEmitReady
    \/ MCTickUndoReady

\* decide(), P:473-491
MCDecideReadState(e) == DecideReadState(e) /\ UNCHANGED mcVars
MCDecideIsValid(e) == DecideIsValid(e) /\ UNCHANGED mcVars
MCDecideDecide(e) == DecideDecide(e) /\ UNCHANGED mcVars
MCDecideImpression(e) == DecideImpression(e) /\ UNCHANGED mcVars

MCEvalThread(e) ==
    \/ MCDecideReadState(e)
    \/ MCDecideIsValid(e)
    \/ MCDecideDecide(e)
    \/ MCDecideImpression(e)

\* track(), P:456-471
MCTrackReadState(t) == TrackReadState(t) /\ UNCHANGED mcVars
MCTrackReadConfig(t) == TrackReadConfig(t) /\ UNCHANGED mcVars
MCTrackEvent(t) == TrackEvent(t) /\ UNCHANGED mcVars
MCTrackOffer(t) == TrackOffer(t) /\ UNCHANGED mcVars

MCTrackThread(t) ==
    \/ MCTrackReadState(t)
    \/ MCTrackReadConfig(t)
    \/ MCTrackEvent(t)
    \/ MCTrackOffer(t)

\* BatchEventProcessor:139-183
MCConsumeItem == ConsumeItem /\ UNCHANGED mcVars
MCConsumerInterrupted == ConsumerInterrupted /\ UNCHANGED mcVars

MCConsumerThread ==
    \/ MCConsumeItem
    \/ MCConsumerInterrupted

-----------------------------------------------------------------------------
(* Specification for the safety configurations *)

MCInit ==
    /\ IF StartServing
       THEN \E i \in InitCall : ServingInit(i, CHOOSE r \in Revision : TRUE)
       ELSE Init
    /\ used = [k \in Kinds |-> 0]
    /\ service = "any"

\* ExecuteFailed changes nothing (O:57-58), so leaving it out loses nothing.
MCNext ==
    \/ \E i \in InitCall : \/ MCSdkInitialize(i)
                           \/ MCInitThread(i)
                           \/ MCInitializeAwaitTimeout(i)
                           \/ MCSdkBlockingTimeout(i)
                           \/ MCInterruptInitialize(i)
    \/ \E d \in DownCall : \/ MCShutdownStoreLifecycle(d)
                           \/ MCDownThread(d)
                           \/ MCCloseEventProcessorTimeout(d)
    \/ \E r \in Revision : MCExecuteUsable(r)
    \/ MCExecuteNotModified
    \/ \E stored \in BOOLEAN : MCExecuteUnusable(stored)
    \/ MCPollerThread
    \/ MCTickThread
    \/ \E ev \in BagToSet(pool) : MCDeliver(ev)
    \/ \E e \in Evaluator : MCEvalThread(e)
    \/ \E t \in Tracker : MCTrackThread(t)
    \/ MCConsumerThread
    \/ MCDeadlinePasses
    \/ MCOwnerClosesClient

MCSpec == MCInit /\ [][MCNext]_allVars

\* Only for configurations whose sets are model values, and never for a
\* liveness property.
MCSymmetry == Permutations(InitCall) \cup Permutations(DownCall)
              \cup Permutations(Evaluator) \cup Permutations(Tracker)

MCTypeOK ==
    /\ TypeOK
    /\ used \in [Kinds -> Nat]
    /\ service \in {"any", "bad", "good", "goodSeen"}

-----------------------------------------------------------------------------
(* Liveness, Scenario 7: every shutdown() returns *)

\* Fairness: each caller's own steps P:254-268, which include the timed waits
\* BatchEventProcessor:106 and AsyncEventHandler:199-206, and the consumer
\* loop BatchEventProcessor:139-183. MaxCloseTimeout has to be at least the
\* number of callers, or the bound would take the timeout away from a wait that
\* the code always ends.
LiveSpecClose ==
    /\ MCSpec
    /\ \A d \in DownCall :
          WF_allVars(MCDownThread(d) \/ MCCloseEventProcessorTimeout(d))
    /\ WF_allVars(MCConsumerThread)

\* Premise check: has to be violated, or ShutdownTerminates holds vacuously.
NoShutdownCalled == \A d \in DownCall : dpc[d] = "idle"

-----------------------------------------------------------------------------
(* Liveness, Scenario 6: STALE comes, and goes again *)

\* The service answers anything until it turns bad or good for good.
ServiceTurnsBad ==
    /\ service = "any"
    /\ service' = "bad"
    /\ UNCHANGED <<vars, used>>

ServiceTurnsGood ==
    /\ service = "any"
    /\ service' = "good"
    /\ UNCHANGED <<vars, used>>

\* goodSeen: a usable answer has come since the service turned good.
AfterGoodAnswer == IF service = "any" THEN "any" ELSE "goodSeen"

LiveExecuteUsable(r) ==
    /\ service # "bad"
    /\ ExecuteUsable(r)
    /\ service' = AfterGoodAnswer
    /\ UNCHANGED used

LiveExecuteNotModified ==
    /\ ExecuteNotModified
    /\ IF rejectedStored
       THEN /\ \/ service = "any"
               \/ service = "bad" /\ "unusable" \in BadAnswers
            /\ UNCHANGED mcVars
       ELSE /\ service # "bad"
            /\ service' = AfterGoodAnswer
            /\ UNCHANGED used

LiveExecuteUnusable(stored) ==
    /\ \/ service = "any"
       \/ service = "bad" /\ "unusable" \in BadAnswers
    /\ ExecuteUnusable(stored)
    /\ UNCHANGED mcVars

LiveAnswer ==
    \/ \E r \in Revision : LiveExecuteUsable(r)
    \/ LiveExecuteNotModified
    \/ \E stored \in BOOLEAN : LiveExecuteUnusable(stored)

\* Time assumption: staleAfter is at least the polling interval (F:310-321, by
\* default three times as long), so between two answers of a service that is
\* well again the deadline does not pass.
LiveDeadlinePasses ==
    /\ service # "goodSeen"
    /\ DeadlinePasses
    /\ UNCHANGED mcVars

\* The deadline and the answers are not counted here: a property about "from
\* some point on" must not end because a counter ran out. The state space stays
\* finite because these configurations replace Submit by NoSubmit.
LiveServiceNext ==
    \/ ServiceTurnsBad
    \/ ServiceTurnsGood
    \/ LiveAnswer
    \/ LiveDeadlinePasses
    \/ MCPollerThread
    \/ MCTickThread

\* The state of the provider does not depend on its events. Without them the
\* pool cannot grow.
NoSubmit(type, c) == pool' = pool

\* Fairness: the watchdog's executor runs the tick again after every run
\* (P:287), the poller polls at a fixed rate (PollingProjectConfigManager:205)
\* and finishes what it has begun, and time passes.
LiveSpecService ==
    /\ MCInit
    /\ [][LiveServiceNext]_allVars
    /\ WF_allVars(MCTickThread)
    /\ WF_allVars(MCPollerThread)
    /\ WF_allVars(LiveAnswer)
    /\ WF_allVars(LiveDeadlinePasses)

\* Question 5, D-2: if no usable answer comes from some point on, a READY
\* provider becomes STALE.
StaleEventually ==
    (service = "bad" /\ stateRef = "READY" /\ lifecycle = "Initialized")
        ~> (stateRef # "READY" \/ lifecycle # "Initialized")

\* Question 5: if usable answers come from some point on, a STALE provider
\* becomes READY.
RecoversEventually ==
    (/\ service \in {"good", "goodSeen"}
     /\ stateRef = "STALE"
     /\ lifecycle = "Initialized")
        ~> (stateRef = "READY" \/ lifecycle # "Initialized")

\* Premise checks: have to be violated.
NeverBadWhileReady == ~(service = "bad" /\ stateRef = "READY")
NeverGoodWhileStale ==
    ~(service \in {"good", "goodSeen"} /\ stateRef = "STALE")

=============================================================================
