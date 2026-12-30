-------------------------------- MODULE base --------------------------------
(***************************************************************************)
(* The Optimizely provider of zio-openfeature: its lifecycle, its events,  *)
(* its staleness watchdog and its shutdown, against the datafile poller,   *)
(* the OpenFeature Java SDK and the Optimizely Java SDK.                   *)
(*                                                                         *)
(* Category B (concurrent). Every thread has a program counter, and every  *)
(* action performs one access to state that another thread can see.        *)
(* Reads whose result only feeds the next step of the same thread are kept *)
(* apart from that step.                                                   *)
(*                                                                         *)
(* Source: EtaCassiopeia/zio-openfeature at f5621196, OpenFeature Java SDK *)
(* 1.23.0, Optimizely core-api and core-httpclient-impl 4.7.0.             *)
(*                                                                         *)
(* References in comments:                                                 *)
(*   P:114   line 114 of optimizely/src/main/scala/zio/openfeature/        *)
(*           optimizely/OptimizelyFeatureProvider.scala                    *)
(*   F:294   the same for OptimizelyProvider.scala                         *)
(*   O:58    optimizely/src/main/java/com/optimizely/ab/                   *)
(*           ObservingOptimizelyHttpClient.java                            *)
(*   Class:n line n of a class in the two SDKs' source jars                *)
(*   D-n, MC-n   rows of modeling-brief.md, sections 6.2 and 6.1           *)
(*                                                                         *)
(* A factory-built provider (Owning) owns its client and is single-use. A  *)
(* caller-managed one (fromOptimizelyClient, F:398) does not close the     *)
(* client and may start a new cycle after shutdown().                      *)
(***************************************************************************)
EXTENDS Integers, Sequences, FiniteSets, Bags, TLC

CONSTANTS
    InitCall,      \* calls of initialize(), each on a thread of its own
    DownCall,      \* calls of shutdown(), each on a thread of its own
    Evaluator,     \* evaluating threads, one evaluation each
    Tracker,       \* threads that call track() once
    Revision,      \* datafile revisions the service can serve
    NoRev,         \* no revision: null in the code
    Owning,        \* TRUE: factory-built (closeOnShutdown, configManager set)
    Watch,         \* TRUE: the staleness watchdog is configured (P:72)
    OverlapInits,  \* TRUE: a second initialize() may start while the first
                   \* one runs, once a shutdown() has begun (Java SDK alone);
                   \* FALSE: the library's rule (#619, #890)
    QueueCap       \* capacity of the event queue (BatchEventProcessor:248)

\* fromOptimizelyClient passes no StalenessConfig (F:398-399), so only a
\* factory-built provider has a watchdog.
ASSUME Watch => Owning
ASSUME NoRev \notin Revision
ASSUME QueueCap \in Nat \ {0}

NoHandle   == "none"     \* -1 in notificationHandle (P:86)
FirstLatch == "latch0"   \* the latch the constructor creates (P:88)

\* A latch is named by the initialize() that created it (P:121, P:127), a
\* handler by the initialize() that registered it (P:136).
Latch == {FirstLatch} \cup InitCall

\* The states that serve evaluations (P:481).
Serving == {"READY", "STALE"}

VARIABLES
    \* ---- The provider's atomics (P:84-96) and what two of them hold ----
    stateRef,            \* P:84
    lifecycle,           \* P:85
    notificationHandle,  \* P:86
    initLatchRef,        \* P:88
    initialRevisionRef,  \* P:93, the revision captured at READY
    watchdogRef,         \* P:96, TRUE while it holds an executor
    latchOpen,           \* the latches that have been counted down
    watchdog             \* the executor: none, published, scheduled, shut

providerVars == <<stateRef, lifecycle, notificationHandle, initLatchRef,
                  initialRevisionRef, watchdogRef, latchOpen, watchdog>>

VARIABLES
    \* ---- The Optimizely client ----
    handlers,         \* NotificationManager:38, in the order of registration
    projectConfig,    \* PollingProjectConfigManager:135, what decisions use
    optimizelyConfig, \* PollingProjectConfigManager:136, what
                      \* currentRevision() (P:219-221) reports
    configLatch,      \* PollingProjectConfigManager:60, opened by the first
                      \* datafile (:137) or the first blocking timeout (:163)
    eventQueue,       \* BatchEventProcessor:61
    consumer,         \* BatchEventProcessor:139-183: running or ended
    closed            \* the parts of the client that have been closed

clientVars == <<handlers, projectConfig, optimizelyConfig, configLatch,
                eventQueue, consumer, closed>>

VARIABLES
    \* ---- The OpenFeature Java SDK ----
    sdkState,         \* FeatureProviderStateManager:12, the SDK's copy
    sdkCall,          \* the registration that copy belongs to
    pool              \* EventProvider:109, events handed over, not delivered

sdkVars == <<sdkState, sdkCall, pool>>

VARIABLES
    \* ---- The fetch clock (P:552-564). Time is abstract: staleAfter has
    \*      passed since an event, or it has not. ----
    overdue,          \* since the last recorded success (what P:307-308 sees)
    reallyOverdue,    \* ghost: since the last usable answer
    clockAhead,       \* ghost: the recorded success is the later of the two
    rejectedStored    \* HttpProjectConfigManager:69 holds the Last-Modified
                      \* of a datafile that was rejected

clockVars == <<overdue, reallyOverdue, clockAhead, rejectedStored>>

VARIABLES
    \* ---- Ghosts: read by properties only, never by a guard ----
    cycle,            \* number of transitions into Initialized so far
    removals,         \* how often the provider had each handler removed
    announced,        \* the revision clients were last told about
    usableSinceStale, \* a usable answer came since a tick found the clock
                      \* overdue
    alarms            \* what went wrong on the way; see AlarmNames

ghostVars == <<cycle, removals, announced, usableSinceStale, alarms>>

VARIABLES
    \* ---- initialize(), one record per call ----
    ipc,              \* program counter
    iLatch,           \* initLatch (P:133), also captured by the handler
    iLoaded,          \* loaded (P:176)
    iTaken,           \* handle (P:225, P:240)
    iRev,             \* the revision read at P:191
    iCycle,           \* ghost: the cycle this call started, 0 if none
    iAfterDown,       \* ghost: the call started after a shutdown() returned
    iDownAfterLook,   \* ghost: a shutdown() began after the last look at
                      \* lifecycle
    iResult           \* how the call ended

initVars == <<ipc, iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
              iDownAfterLook, iResult>>

VARIABLES
    \* ---- shutdown() ----
    dpc,
    dLatch,           \* the latch read at P:256
    dTaken,           \* handle (P:258)
    dCycle            \* ghost: the cycle this call ends

downVars == <<dpc, dLatch, dTaken, dCycle>>

VARIABLES
    \* ---- The datafile poller, one thread per client
    \*      (PollingProjectConfigManager:205) ----
    ppc,
    pRev,             \* the parsed datafile on its way to setConfig
    pHandler,         \* the handler that is running
    pTodo,            \* handlers this send() still has to visit
    pSeen,            \* the handler map when send() started to iterate
    pCaptured         \* first argument of P:144

pollerVars == <<ppc, pRev, pHandler, pTodo, pSeen, pCaptured>>

VARIABLES
    \* ---- The watchdog's tick, one thread ----
    kpc,
    kReallyOverdue    \* ghost: reallyOverdue when the tick started

tickVars == <<kpc, kReallyOverdue>>

VARIABLES
    \* ---- Evaluations (decide, P:473-491) and track() (P:456-471) ----
    epc, eSaw, eResult,
    tpc, tResult

useVars == <<epc, eSaw, eResult, tpc, tResult>>

vars == <<providerVars, clientVars, sdkVars, clockVars, ghostVars, initVars,
          downVars, pollerVars, tickVars, useVars>>

-----------------------------------------------------------------------------
(* Domains *)

ProviderStates == {"NOT_READY", "READY", "STALE", "ERROR"}
Lifecycles     == {"Fresh", "Initialized", "ShutDown", "Failed"} \* P:597-601

InitPcs == {"idle", "casFresh", "readLifecycle", "casShutDown", "casFailed",
            "newLatch", "readLatch", "clearRevision", "addLock", "addPut",
            "storeHandle", "checkRegistered", "checkDatafile",
            "valid174", "inValid174", "openLatch", "await", "checkWaited",
            "valid188", "inValid188", "readRevision", "storeRevision",
            "storeReady", "checkReady", "undoReady", "resetClock",
            "publishWatchdog", "scheduleWatchdog", "checkWatchdog",
            "stopTake", "stopShut",
            "abortTake", "abortRemove", "abortState",
            "failStopTake", "failStopShut", "failTake", "failRemove",
            "failError", "failCas", "failNotReady",
            "returned", "threw", "done"}

\* How a call of initialize() can end. returnedOvertaken: a normal return by a
\* call that found its cycle shut down.
Returned       == {"returned", "returnedOvertaken"}
OwnErrors      == {"threwFailed", "threwShutDown"}
RawErrors      == {"threwRejected", "threwClosedClient", "threwInterrupted"}
InitResults    == {"none"} \cup Returned \cup OwnErrors \cup RawErrors

DownPcs == {"idle", "readLatch", "openLatch", "stopTake", "stopShut",
            "takeHandle", "remove", "putStop", "awaitConsumer",
            "closeHandler", "closeManager", "clearListeners",
            "closeExecutor", "closeCmab", "storeState", "done"}

PollerPcs == {"idle", "setProject", "setOptimizely", "send", "openLatch",
              "readCaptured", "readCurrent", "emit", "sendNext"}

TickPcs == {"idle", "clock", "casStale", "checkStale", "emitStale",
            "undoStale", "casReady", "checkReady", "emitReady", "undoReady"}

ClosedParts == {"eventProcessor", "eventHandler", "configManager",
                "eventExecutor", "cmabClient"}

EventTypes == {"CHANGED", "STALE", "READY"}

\* Things a property forbids that are visible in a step, not in a state. The
\* step records them here, and the property says that they never happen.
AlarmNames == {"falseReady",        \* NoFalseReady
               "lateSubmit",        \* NoEventAfterShutdown
               "lateDelivery",      \* NoDeliveryAfterShutdown
               "changeBeforeReady", \* ChangeNotBeforeReady
               "staleMissed",       \* StalenessHonest
               "dishonestRecovery", \* RecoveryHonest
               "handlerLatch",      \* LatchIsolation
               "crossLatch", "crossHandle", "crossLifecycle", "crossState",
               "crossRevision", "crossEvent"}   \* CycleIsolation

CrossAlarms == {"handlerLatch", "crossLatch", "crossHandle",
                "crossLifecycle", "crossState", "crossRevision",
                "crossEvent"}

-----------------------------------------------------------------------------
(* Helpers *)

InitOver(i) == ipc[i] \in {"idle", "done"}
DownOver(d) == dpc[d] \in {"idle", "done"}

\* HttpProjectConfigManager:161. From here on a read of the datafile polls on
\* the caller's thread through the closed HTTP client and throws a raw
\* IllegalStateException (PollingProjectConfigManager:158, :173). Between
\* stop() (:227) and this point such a read still answers, because getConfig
\* falls back to the stored datafile (:174), so the two need no separate stage.
ClientClosed == "configManager" \in closed

\* NotificationManager:72-83 holds its lock while the handlers run.
NotifyLockHeld == ppc \in {"openLatch", "readCaptured", "readCurrent",
                           "emit", "sendNext"}

\* P:219-221: any failure reads as null. The SDK first reads the project
\* config, which throws on a closed client (Optimizely:1248), and then answers
\* from the OptimizelyConfig (Optimizely:1254).
CurrentRevision == IF ClientClosed THEN NoRev ELSE optimizelyConfig

\* P:611-612
ShouldEmitConfigChange(initial, current) ==
    initial # NoRev /\ current # NoRev /\ current # initial

\* A shutdown() that ended cycle c, or a later one, has returned.
ShutdownReturned(c) == \E d \in DownCall : dpc[d] = "done" /\ dCycle[d] >= c

\* The SDK has announced READY for cycle c (FeatureProviderStateManager:31).
AnnouncedReady(c) == \E i \in InitCall : /\ iCycle[i] = c
                                         /\ ipc[i] = "done"
                                         /\ iResult[i] \in Returned

AlarmIf(cond, name) == IF cond THEN {name} ELSE {}

\* Did a call that belongs to cycle c touch a latch of another cycle, one that
\* was still closed? The constructor's latch belongs to the first cycle, whose
\* own calls are the only ones that can hold it.
ForeignLatch(l, c) == l # FirstLatch /\ l \notin latchOpen /\ iCycle[l] # c

ForeignHandle(h, c) == h # NoHandle /\ iCycle[h] # c

RemoveHandler(h) == SelectSeq(handlers, LAMBDA x : x # h)

GotoInit(i, from, to) == /\ ipc[i] = from
                         /\ ipc' = [ipc EXCEPT ![i] = to]

GotoDown(d, from, to) == /\ dpc[d] = from
                         /\ dpc' = [dpc EXCEPT ![d] = to]

\* The call leaves initialize() with this result. What the SDK makes of it is a
\* step of its own.
LeaveInit(i, from, result) ==
    /\ ipc[i] = from
    /\ ipc' = [ipc EXCEPT ![i] = IF result \in Returned THEN "returned"
                                                        ELSE "threw"]
    /\ iResult' = [iResult EXCEPT ![i] = result]

\* EventProvider:97-125, called at P:145, P:312 and P:320: the event goes to a
\* pool of threads, together with the listener of the current registration
\* (:98), and nobody awaits it.
Submit(type, c) == pool' = pool (+) SetToBag({[type |-> type, cyc |-> c,
                                               reg |-> sdkCall]})

SubmitAlarms(c) == AlarmIf(ShutdownReturned(c), "lateSubmit")
                   \cup AlarmIf(c # cycle, "crossEvent")

-----------------------------------------------------------------------------
(* initialize(), P:106-213 *)

\* When may a call start? The library starts none while an earlier one runs
\* (#619) and waits for an earlier shutdown() (#890, PR #1239). The Java SDK
\* does neither once the provider was replaced, which shuts it down on an
\* executor (ProviderRepository:277-318), and then registered again.
InitMayStart(i) ==
    IF OverlapInits
    THEN \/ \A j \in InitCall \ {i} : InitOver(j)
         \/ \E d \in DownCall : dpc[d] # "idle"
    ELSE /\ \A j \in InitCall \ {i} : InitOver(j)
         /\ \A d \in DownCall : DownOver(d)

\* The Java SDK calls initialize() only while its copy of the state says
\* NOT_READY (ProviderRepository:257), so a further call of its own comes from
\* a fresh registration, which has a copy of its own (:175,
\* FeatureProviderStateManager:12). The library repeats a failed start on the
\* copy that is there, and that one says ERROR until the retry ends
\* (ProviderStateAccess.scala:55-56, in core/src/main/scala/dev/openfeature/
\* sdk). An event of the failed start that is still on its way then meets the
\* same copy. It can only be a CHANGED, which leaves the copy alone: the
\* watchdog runs only after READY. After a shutdown() the library first sets
\* the copy that is there back to NOT_READY (:51-54).
SdkInitialize(i) ==
    /\ ipc[i] = "idle"
    /\ InitMayStart(i)
    /\ ipc' = [ipc EXCEPT ![i] = "casFresh"]
    /\ iAfterDown' = [iAfterDown EXCEPT ![i] =
                         \E d \in DownCall : dpc[d] = "done"]
    /\ \/ sdkState' = "NOT_READY"                     \* a fresh or reset copy
       \/ sdkState = "ERROR" /\ UNCHANGED sdkState    \* the library's retry
    /\ sdkCall' = i
    /\ UNCHANGED <<providerVars, clientVars, pool, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iDownAfterLook,
                   iResult, downVars, pollerVars, tickVars, useVars>>

\* P:114: compareAndSet(Fresh, Initialized), which starts a cycle. The first
\* cycle uses the latch the constructor made (P:88).
InitializeCasFresh(i) ==
    /\ ipc[i] = "casFresh"
    /\ IF lifecycle = "Fresh"
       THEN /\ lifecycle' = "Initialized"
            /\ cycle' = cycle + 1
            /\ iCycle' = [iCycle EXCEPT ![i] = cycle + 1]
            /\ ipc' = [ipc EXCEPT ![i] = "readLatch"]
       ELSE /\ ipc' = [ipc EXCEPT ![i] = "readLifecycle"]
            /\ UNCHANGED <<lifecycle, cycle, iCycle>>
    /\ UNCHANGED <<stateRef, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, removals, announced,
                   usableSinceStale, alarms, iLatch, iLoaded, iTaken, iRev,
                   iAfterDown, iDownAfterLook, iResult, downVars, pollerVars,
                   tickVars, useVars>>

\* P:115-119: read the lifecycle.
InitializeReadLifecycle(i) ==
    /\ ipc[i] = "readLifecycle"
    /\ \/ \* P:116-119: a factory-built provider that was shut down cannot be
          \* revived
          /\ lifecycle = "ShutDown"
          /\ Owning
          /\ LeaveInit(i, "readLifecycle", "threwShutDown")
       \/ \* P:120: a caller-managed one can
          /\ lifecycle = "ShutDown"
          /\ ~Owning
          /\ GotoInit(i, "readLifecycle", "casShutDown")
          /\ UNCHANGED iResult
       \/ \* P:124
          /\ lifecycle # "ShutDown"
          /\ GotoInit(i, "readLifecycle", "casFailed")
          /\ UNCHANGED iResult
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, downVars, pollerVars, tickVars, useVars>>

\* P:120: compareAndSet(ShutDown, Initialized), caller-managed only. If it
\* fails (P:123), another call has moved the lifecycle on and P:131 returns.
InitializeCasShutDown(i) ==
    /\ ipc[i] = "casShutDown"
    /\ IF lifecycle = "ShutDown"
       THEN /\ lifecycle' = "Initialized"
            /\ cycle' = cycle + 1
            /\ iCycle' = [iCycle EXCEPT ![i] = cycle + 1]
            /\ GotoInit(i, "casShutDown", "newLatch")
            /\ UNCHANGED iResult
       ELSE /\ LeaveInit(i, "casShutDown", "returned")
            /\ UNCHANGED <<lifecycle, cycle, iCycle>>
    /\ UNCHANGED <<stateRef, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, removals, announced,
                   usableSinceStale, alarms, iLatch, iLoaded, iTaken, iRev,
                   iAfterDown, iDownAfterLook, downVars, pollerVars, tickVars,
                   useVars>>

\* P:124: compareAndSet(Failed, Initialized), the retry after a failed start.
\* State stays ERROR during the retry (D-27). If the exchange fails (P:129),
\* P:131 returns normally: over Initialized that is the intended no-op
\* (P:107), over ShutDown a shutdown has overtaken this call (D-3).
InitializeCasFailed(i) ==
    /\ ipc[i] = "casFailed"
    /\ IF lifecycle = "Failed"
       THEN /\ lifecycle' = "Initialized"
            /\ cycle' = cycle + 1
            /\ iCycle' = [iCycle EXCEPT ![i] = cycle + 1]
            /\ GotoInit(i, "casFailed", "newLatch")
            /\ UNCHANGED iResult
       ELSE /\ LeaveInit(i, "casFailed",
                         IF lifecycle = "ShutDown" THEN "returnedOvertaken"
                                                   ELSE "returned")
            /\ UNCHANGED <<lifecycle, cycle, iCycle>>
    /\ UNCHANGED <<stateRef, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, removals, announced,
                   usableSinceStale, alarms, iLatch, iLoaded, iTaken, iRev,
                   iAfterDown, iDownAfterLook, downVars, pollerVars, tickVars,
                   useVars>>

\* P:121, P:127: a fresh latch, one step after the lifecycle.
InitializeNewLatch(i) ==
    /\ GotoInit(i, "newLatch", "readLatch")
    /\ initLatchRef' = i
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, ghostVars, iLatch, iLoaded,
                   iTaken, iRev, iCycle, iAfterDown, iDownAfterLook, iResult,
                   downVars, pollerVars, tickVars, useVars>>

\* P:133: the latch this call waits on and its handler opens. It is whatever
\* the reference holds now.
InitializeReadLatch(i) ==
    /\ GotoInit(i, "readLatch", "clearRevision")
    /\ iLatch' = [iLatch EXCEPT ![i] = initLatchRef]
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLoaded, iTaken, iRev, iCycle, iAfterDown, iDownAfterLook,
                   iResult, downVars, pollerVars, tickVars, useVars>>

\* P:134: forget the revision of the previous cycle.
InitializeClearRevision(i) ==
    /\ GotoInit(i, "clearRevision", "addLock")
    /\ initialRevisionRef' = NoRev
    /\ alarms' = alarms \cup AlarmIf(/\ iCycle[i] # cycle
                                     /\ initialRevisionRef # NoRev,
                                     "crossRevision")
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   watchdogRef, latchOpen, watchdog, clientVars, sdkVars,
                   clockVars, cycle, removals, announced, usableSinceStale,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, iResult, downVars, pollerVars, tickVars,
                   useVars>>

\* P:136, NotificationManager:53-63: the search for a duplicate takes the lock
\* that a running notification holds. There is never a duplicate, because each
\* call registers a new function object, so the branch P:150-153 (id <= 0)
\* cannot be reached and has no action here.
InitializeAddHandlerLock(i) ==
    /\ ~NotifyLockHeld
    /\ GotoInit(i, "addLock", "addPut")
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, iResult, downVars, pollerVars, tickVars,
                   useVars>>

\* P:136, NotificationManager:65-66: the handler enters the map after the lock
\* was released, so a notification that began meanwhile does not visit it.
InitializeAddHandlerPut(i) ==
    /\ GotoInit(i, "addPut", "storeHandle")
    /\ handlers' = Append(handlers, i)
    /\ UNCHANGED <<providerVars, projectConfig, optimizelyConfig, configLatch,
                   eventQueue, consumer, closed, sdkVars, clockVars,
                   ghostVars, iLatch, iLoaded, iTaken, iRev, iCycle,
                   iAfterDown, iDownAfterLook, iResult, downVars, pollerVars,
                   tickVars, useVars>>

\* P:154: remember the handle for whoever has to remove the handler. A handle
\* of another cycle that is still there is overwritten, and then nobody can
\* remove that handler any more (D-12, D-13).
InitializeStoreHandle(i) ==
    /\ GotoInit(i, "storeHandle", "checkRegistered")
    /\ notificationHandle' = i
    /\ alarms' = alarms \cup
                 AlarmIf(\/ iCycle[i] # cycle
                         \/ ForeignHandle(notificationHandle, iCycle[i]),
                         "crossHandle")
    /\ UNCHANGED <<stateRef, lifecycle, initLatchRef, initialRevisionRef,
                   watchdogRef, latchOpen, watchdog, clientVars, sdkVars,
                   clockVars, cycle, removals, announced, usableSinceStale,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, iResult, downVars, pollerVars, tickVars,
                   useVars>>

\* P:160-163: a shutdown() since the registration? Then abort.
\* P:169 is part of this step: a factory-built manager polls from construction
\* (F:499), start() on a running one only logs (PollingProjectConfigManager:
\* 194-197), and on a closed one it returns (:199-202).
InitializeCheckRegistered(i) ==
    /\ GotoInit(i, "checkRegistered",
                CASE lifecycle = "ShutDown"             -> "abortTake"
                  [] lifecycle # "ShutDown" /\ Owning   -> "checkDatafile"
                  [] lifecycle # "ShutDown" /\ ~Owning  -> "valid174")
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, iResult, downVars, pollerVars, tickVars,
                   useVars>>

\* P:174 for a factory-built provider: getCachedConfig, which never blocks
\* (PollingProjectConfigManager:109-111).
InitializeCheckDatafile(i) ==
    /\ GotoInit(i, "checkDatafile",
                IF projectConfig # NoRev THEN "openLatch" ELSE "await")
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, iResult, downVars, pollerVars, tickVars,
                   useVars>>

\* Optimizely.isValid, called at P:174 (caller-managed) and at P:188 (both).
\* Entering it reads whether the manager still runs
\* (PollingProjectConfigManager:158). On a closed client the call throws the
\* HTTP client's IllegalStateException, which nothing in initialize() catches
\* (D-5, D-7).
InitializeCallIsValid(i) ==
    /\ ipc[i] \in {"valid174", "valid188"}
    /\ IF ClientClosed
       THEN LeaveInit(i, ipc[i], "threwClosedClient")
       ELSE /\ GotoInit(i, ipc[i], IF ipc[i] = "valid174" THEN "inValid174"
                                                          ELSE "inValid188")
            /\ UNCHANGED iResult
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, downVars, pollerVars, tickVars, useVars>>

\* Where the answer of isValid leads.
\*   P:174: true opens the latch, false goes straight to the wait.
\*   P:188: true goes on to READY, false fails the start (P:209-212).
AfterIsValid(i, valid) ==
    CASE ipc[i] = "inValid174" -> IF valid THEN "openLatch" ELSE "await"
      [] ipc[i] = "inValid188" -> IF valid THEN "readRevision"
                                           ELSE "failStopTake"

\* PollingProjectConfigManager:160-170: the answer comes once the SDK's own
\* latch is open. The latch that shutdown() opens has no effect here (D-16).
InitializeIsValidAnswer(i) ==
    /\ ipc[i] \in {"inValid174", "inValid188"}
    /\ configLatch
    /\ GotoInit(i, ipc[i], AfterIsValid(i, projectConfig # NoRev))
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, iResult, downVars, pollerVars, tickVars,
                   useVars>>

\* PollingProjectConfigManager:161-163: the blocking timeout passes, and the
\* waiting thread opens the SDK's latch, for all later calls too. The thread
\* waits at P:174, P:188 or, after an interrupt, at P:191. A factory-built
\* provider waits only between :135 and :137, for a datafile that is already
\* stored (P:174). The whole timeout passes in that gap only if blockingTimeout
\* is set below the time that the SDK takes for :136. The configurations of
\* factory-built providers leave that out (MaxBlockingTimeout = 0).
SdkBlockingTimeout(i) ==
    /\ ipc[i] \in {"inValid174", "inValid188", "readRevision"}
    /\ ~ClientClosed \/ ipc[i] # "readRevision"
    /\ ~configLatch
    /\ configLatch' = TRUE
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   eventQueue, consumer, closed, sdkVars, clockVars,
                   ghostVars, initVars, downVars, pollerVars, tickVars,
                   useVars>>

\* P:174: initLatch.countDown()
InitializeOpenLatch(i) ==
    /\ GotoInit(i, "openLatch", "await")
    /\ latchOpen' = latchOpen \cup {iLatch[i]}
    /\ alarms' = alarms \cup AlarmIf(ForeignLatch(iLatch[i], iCycle[i]),
                                     "crossLatch")
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, watchdog, clientVars,
                   sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, iLatch, iLoaded, iTaken, iRev, iCycle,
                   iAfterDown, iDownAfterLook, iResult, downVars, pollerVars,
                   tickVars, useVars>>

\* P:176: initLatch.await returns true.
InitializeAwaitReleased(i) ==
    /\ iLatch[i] \in latchOpen
    /\ GotoInit(i, "await", "checkWaited")
    /\ iLoaded' = [iLoaded EXCEPT ![i] = TRUE]
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iTaken, iRev, iCycle, iAfterDown, iDownAfterLook,
                   iResult, downVars, pollerVars, tickVars, useVars>>

\* P:176: initWait passes and await returns false.
InitializeAwaitTimeout(i) ==
    /\ iLatch[i] \notin latchOpen
    /\ GotoInit(i, "await", "checkWaited")
    /\ iLoaded' = [iLoaded EXCEPT ![i] = FALSE]
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iTaken, iRev, iCycle, iAfterDown, iDownAfterLook,
                   iResult, downVars, pollerVars, tickVars, useVars>>

\* Fault: the initializing thread is interrupted while it waits.
InterruptInitialize(i) ==
    \/ \* P:176 throws InterruptedException. Nothing shared changes: the
       \* lifecycle stays Initialized and the handler stays registered (D-7).
       /\ LeaveInit(i, "await", "threwInterrupted")
       /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                      iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                      iDownAfterLook, downVars, pollerVars, tickVars, useVars>>
    \/ \* Inside isValid the SDK swallows the interrupt and answers from what
       \* it has (PollingProjectConfigManager:166-170). A second interrupt that
       \* hits the wait at P:191 as well is left out.
       /\ ipc[i] \in {"inValid174", "inValid188"}
       /\ ~configLatch
       /\ GotoInit(i, ipc[i], AfterIsValid(i, projectConfig # NoRev))
       /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                      iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                      iDownAfterLook, iResult, downVars, pollerVars, tickVars,
                      useVars>>

\* P:179-186: the shutdown check comes before the result of the wait.
InitializeCheckWaited(i) ==
    /\ GotoInit(i, "checkWaited",
                CASE lifecycle = "ShutDown"                  -> "abortTake"
                  [] lifecycle # "ShutDown" /\ ~iLoaded[i]   -> "failStopTake"
                  [] lifecycle # "ShutDown" /\ iLoaded[i]    -> "valid188")
    /\ iLoaded' = [iLoaded EXCEPT ![i] = FALSE]   \* not used any more
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iTaken, iRev, iCycle, iAfterDown, iDownAfterLook,
                   iResult, downVars, pollerVars, tickVars, useVars>>

\* P:191, first half: currentRevision() (P:219-221). It passes the SDK's latch
\* like isValid does (Optimizely:1248). That latch is still closed here only if
\* an interrupt cut the wait at P:188 short.
InitializeReadRevision(i) ==
    /\ configLatch \/ ClientClosed
    /\ GotoInit(i, "readRevision", "storeRevision")
    /\ iRev' = [iRev EXCEPT ![i] = CurrentRevision]
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iCycle, iAfterDown,
                   iDownAfterLook, iResult, downVars, pollerVars, tickVars,
                   useVars>>

\* P:191, second half: initialRevisionRef.set. From here on the handler may
\* emit, although READY has not been stored yet (D-31).
InitializeStoreRevision(i) ==
    /\ GotoInit(i, "storeRevision", "storeReady")
    /\ initialRevisionRef' = iRev[i]
    /\ iRev' = [iRev EXCEPT ![i] = NoRev]         \* not used any more
    /\ alarms' = alarms \cup AlarmIf(/\ iCycle[i] # cycle
                                     /\ initialRevisionRef # iRev[i],
                                     "crossRevision")
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   watchdogRef, latchOpen, watchdog, clientVars, sdkVars,
                   clockVars, cycle, removals, announced, usableSinceStale,
                   iLatch, iLoaded, iTaken, iCycle, iAfterDown,
                   iDownAfterLook, iResult, downVars, pollerVars, tickVars,
                   useVars>>

\* P:192: READY is stored first and checked afterwards (D-6). A client that
\* reads flags on READY sees the datafile served now.
InitializeStoreReady(i) ==
    /\ GotoInit(i, "storeReady", "checkReady")
    /\ stateRef' = "READY"
    /\ announced' = projectConfig
    /\ alarms' = alarms \cup AlarmIf(iCycle[i] # cycle /\ stateRef # "READY",
                                     "crossState")
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, cycle, removals,
                   usableSinceStale, iLatch, iLoaded, iTaken, iRev, iCycle,
                   iAfterDown, iDownAfterLook, iResult, downVars, pollerVars,
                   tickVars, useVars>>

\* P:196: the look at the lifecycle after READY.
InitializeCheckReady(i) ==
    /\ ipc[i] = "checkReady"
    /\ \/ \* P:196: overtaken, take READY back
          /\ lifecycle # "Initialized"
          /\ GotoInit(i, "checkReady", "undoReady")
          /\ UNCHANGED iResult
       \/ \* P:201: with a watchdog, go on to start it
          /\ lifecycle = "Initialized"
          /\ Watch
          /\ GotoInit(i, "checkReady", "resetClock")
          /\ UNCHANGED iResult
       \/ \* P:201: without one, done
          /\ lifecycle = "Initialized"
          /\ ~Watch
          /\ LeaveInit(i, "checkReady", "returned")
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, downVars, pollerVars, tickVars, useVars>>

\* P:196: stateRef.set(NOT_READY), then a normal return (D-3).
InitializeUndoReady(i) ==
    /\ LeaveInit(i, "undoReady", "returnedOvertaken")
    /\ stateRef' = "NOT_READY"
    /\ alarms' = alarms \cup AlarmIf(/\ iCycle[i] # cycle
                                     /\ stateRef # "NOT_READY", "crossState")
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, iLatch, iLoaded, iTaken, iRev, iCycle,
                   iAfterDown, iDownAfterLook, downVars, pollerVars, tickVars,
                   useVars>>

\* P:202: the fetch clock restarts, however old the datafile is (D-24). If
\* staleAfter had not passed yet, the model treats the reset as falling
\* together with the last usable answer, so a lag shorter than staleAfter is
\* not reported.
InitializeResetClock(i) ==
    /\ GotoInit(i, "resetClock", "publishWatchdog")
    /\ overdue' = FALSE
    /\ clockAhead' = (clockAhead \/ reallyOverdue)
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, reallyOverdue,
                   rejectedStored, ghostVars, iLatch, iLoaded, iTaken, iRev,
                   iCycle, iAfterDown, iDownAfterLook, iResult, downVars,
                   pollerVars, tickVars, useVars>>

\* P:203 -> P:281-284: the executor is created and published before anything is
\* scheduled on it (D-4). If another watchdog were published already, P:289
\* would drop the new executor; OneWatchdog says that this never happens.
StartWatchdogPublish(i) ==
    /\ ipc[i] = "publishWatchdog"
    /\ IF ~watchdogRef
       THEN /\ watchdogRef' = TRUE
            /\ watchdog' = "published"
            /\ GotoInit(i, "publishWatchdog", "scheduleWatchdog")
       ELSE /\ GotoInit(i, "publishWatchdog", "checkWatchdog")
            /\ UNCHANGED <<watchdogRef, watchdog>>
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, latchOpen, clientVars, sdkVars,
                   clockVars, ghostVars, iLatch, iLoaded, iTaken, iRev,
                   iCycle, iAfterDown, iDownAfterLook, iResult, downVars,
                   pollerVars, tickVars, useVars>>

\* P:287: scheduleWithFixedDelay. On an executor that stopWatchdog has shut it
\* throws RejectedExecutionException, which leaves initialize() (D-4).
StartWatchdogSchedule(i) ==
    /\ ipc[i] = "scheduleWatchdog"
    /\ IF watchdog = "shut"
       THEN /\ LeaveInit(i, "scheduleWatchdog", "threwRejected")
            /\ UNCHANGED watchdog
       ELSE /\ watchdog' = "scheduled"
            /\ GotoInit(i, "scheduleWatchdog", "checkWatchdog")
            /\ UNCHANGED iResult
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, clientVars,
                   sdkVars, clockVars, ghostVars, iLatch, iLoaded, iTaken,
                   iRev, iCycle, iAfterDown, iDownAfterLook, downVars,
                   pollerVars, tickVars, useVars>>

\* P:207: the last look at the lifecycle.
InitializeCheckWatchdog(i) ==
    /\ IF lifecycle # "Initialized"
       THEN /\ GotoInit(i, "checkWatchdog", "stopTake")
            /\ UNCHANGED iResult
       ELSE LeaveInit(i, "checkWatchdog", "returned")
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   iLatch, iLoaded, iTaken, iRev, iCycle, iAfterDown,
                   iDownAfterLook, downVars, pollerVars, tickVars, useVars>>

\* P:207 -> P:293: take the executor. If a shutdown() has taken it, there is
\* nothing to shut (P:294) and the call returns normally (D-3).
InitializeStopWatchdogTake(i) ==
    /\ watchdogRef' = FALSE
    /\ IF watchdogRef
       THEN /\ GotoInit(i, "stopTake", "stopShut")
            /\ UNCHANGED iResult
       ELSE LeaveInit(i, "stopTake", "returnedOvertaken")
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, latchOpen, watchdog, clientVars,
                   sdkVars, clockVars, ghostVars, iLatch, iLoaded, iTaken,
                   iRev, iCycle, iAfterDown, iDownAfterLook, downVars,
                   pollerVars, tickVars, useVars>>

\* P:207 -> P:294: shutdownNow. A running tick goes on.
InitializeStopWatchdogShut(i) ==
    /\ LeaveInit(i, "stopShut", "returnedOvertaken")
    /\ watchdog' = "shut"
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, clientVars,
                   sdkVars, clockVars, ghostVars, iLatch, iLoaded, iTaken,
                   iRev, iCycle, iAfterDown, iDownAfterLook, downVars,
                   pollerVars, tickVars, useVars>>

-----------------------------------------------------------------------------
(* abortForShutdown(), P:224-231, called at P:161 and P:180 *)

\* P:225-226: getAndSet(-1).
AbortForShutdownTakeHandle(i) ==
    /\ GotoInit(i, "abortTake",
                IF notificationHandle # NoHandle THEN "abortRemove"
                                                 ELSE "abortState")
    /\ iTaken' = [iTaken EXCEPT ![i] = notificationHandle]
    /\ notificationHandle' = NoHandle
    /\ alarms' = alarms \cup AlarmIf(ForeignHandle(notificationHandle,
                                                   iCycle[i]), "crossHandle")
    /\ UNCHANGED <<stateRef, lifecycle, initLatchRef, initialRevisionRef,
                   watchdogRef, latchOpen, watchdog, clientVars, sdkVars,
                   clockVars, cycle, removals, announced, usableSinceStale,
                   iLatch, iLoaded, iRev, iCycle, iAfterDown, iDownAfterLook,
                   iResult, downVars, pollerVars, tickVars, useVars>>

\* P:227: remove the handler. This takes no lock (NotificationManager:90-93),
\* so a handler that is running goes on.
AbortForShutdownRemove(i) ==
    /\ GotoInit(i, "abortRemove", "abortState")
    /\ handlers' = RemoveHandler(iTaken[i])
    /\ removals' = [removals EXCEPT ![iTaken[i]] = @ + 1]
    /\ iTaken' = [iTaken EXCEPT ![i] = NoHandle]
    /\ UNCHANGED <<providerVars, projectConfig, optimizelyConfig, configLatch,
                   eventQueue, consumer, closed, sdkVars, clockVars, cycle,
                   announced, usableSinceStale, alarms, iLatch, iLoaded, iRev,
                   iCycle, iAfterDown, iDownAfterLook, iResult, downVars,
                   pollerVars, tickVars, useVars>>

\* P:230, then the normal return at P:162 or P:181 (D-3).
AbortForShutdownStoreState(i) ==
    /\ LeaveInit(i, "abortState", "returnedOvertaken")
    /\ stateRef' = "NOT_READY"
    /\ alarms' = alarms \cup AlarmIf(/\ iCycle[i] # cycle
                                     /\ stateRef # "NOT_READY", "crossState")
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, iLatch, iLoaded, iTaken, iRev, iCycle,
                   iAfterDown, iDownAfterLook, downVars, pollerVars, tickVars,
                   useVars>>

-----------------------------------------------------------------------------
(* failInitialize(), P:238-249, called at P:184 and P:210 *)

\* P:239 -> P:293
FailInitializeStopWatchdogTake(i) ==
    /\ GotoInit(i, "failStopTake",
                IF watchdogRef THEN "failStopShut" ELSE "failTake")
    /\ watchdogRef' = FALSE
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, latchOpen, watchdog, clientVars,
                   sdkVars, clockVars, ghostVars, iLatch, iLoaded, iTaken,
                   iRev, iCycle, iAfterDown, iDownAfterLook, iResult,
                   downVars, pollerVars, tickVars, useVars>>

\* P:239 -> P:294
FailInitializeStopWatchdogShut(i) ==
    /\ GotoInit(i, "failStopShut", "failTake")
    /\ watchdog' = "shut"
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, clientVars,
                   sdkVars, clockVars, ghostVars, iLatch, iLoaded, iTaken,
                   iRev, iCycle, iAfterDown, iDownAfterLook, iResult,
                   downVars, pollerVars, tickVars, useVars>>

\* P:240-241
FailInitializeTakeHandle(i) ==
    /\ GotoInit(i, "failTake",
                IF notificationHandle # NoHandle THEN "failRemove"
                                                 ELSE "failError")
    /\ iTaken' = [iTaken EXCEPT ![i] = notificationHandle]
    /\ notificationHandle' = NoHandle
    /\ alarms' = alarms \cup AlarmIf(ForeignHandle(notificationHandle,
                                                   iCycle[i]), "crossHandle")
    /\ UNCHANGED <<stateRef, lifecycle, initLatchRef, initialRevisionRef,
                   watchdogRef, latchOpen, watchdog, clientVars, sdkVars,
                   clockVars, cycle, removals, announced, usableSinceStale,
                   iLatch, iLoaded, iRev, iCycle, iAfterDown, iDownAfterLook,
                   iResult, downVars, pollerVars, tickVars, useVars>>

\* P:242
FailInitializeRemove(i) ==
    /\ GotoInit(i, "failRemove", "failError")
    /\ handlers' = RemoveHandler(iTaken[i])
    /\ removals' = [removals EXCEPT ![iTaken[i]] = @ + 1]
    /\ iTaken' = [iTaken EXCEPT ![i] = NoHandle]
    /\ UNCHANGED <<providerVars, projectConfig, optimizelyConfig, configLatch,
                   eventQueue, consumer, closed, sdkVars, clockVars, cycle,
                   announced, usableSinceStale, alarms, iLatch, iLoaded, iRev,
                   iCycle, iAfterDown, iDownAfterLook, iResult, downVars,
                   pollerVars, tickVars, useVars>>

\* P:246: ERROR first, then the transition.
FailInitializeStoreError(i) ==
    /\ GotoInit(i, "failError", "failCas")
    /\ stateRef' = "ERROR"
    /\ alarms' = alarms \cup AlarmIf(iCycle[i] # cycle /\ stateRef # "ERROR",
                                     "crossState")
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, iLatch, iLoaded, iTaken, iRev, iCycle,
                   iAfterDown, iDownAfterLook, iResult, downVars, pollerVars,
                   tickVars, useVars>>

\* P:247: compareAndSet(Initialized, Failed). It asks for Initialized, not for
\* whose Initialized it is (D-12). On success P:248 throws.
FailInitializeCasFailed(i) ==
    /\ ipc[i] = "failCas"
    /\ IF lifecycle = "Initialized"
       THEN /\ lifecycle' = "Failed"
            /\ LeaveInit(i, "failCas", "threwFailed")
            /\ alarms' = alarms \cup AlarmIf(iCycle[i] # cycle,
                                             "crossLifecycle")
       ELSE /\ GotoInit(i, "failCas", "failNotReady")
            /\ UNCHANGED <<lifecycle, alarms, iResult>>
    /\ UNCHANGED <<stateRef, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, iLatch, iLoaded, iTaken, iRev, iCycle,
                   iAfterDown, iDownAfterLook, downVars, pollerVars, tickVars,
                   useVars>>

\* P:247, the exchange was refused: NOT_READY, then P:248 throws.
FailInitializeStoreNotReady(i) ==
    /\ LeaveInit(i, "failNotReady", "threwFailed")
    /\ stateRef' = "NOT_READY"
    /\ alarms' = alarms \cup AlarmIf(/\ iCycle[i] # cycle
                                     /\ stateRef # "NOT_READY", "crossState")
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, iLatch, iLoaded, iTaken, iRev, iCycle,
                   iAfterDown, iDownAfterLook, downVars, pollerVars, tickVars,
                   useVars>>

-----------------------------------------------------------------------------
(* What the SDK makes of the outcome, FeatureProviderStateManager:29-44 *)

\* :31: READY after any normal return. The alarm leaves out two cases that are
\* not this provider's fault: a shutdown() that began after the call's last
\* look at the lifecycle, and a no-op return while another call still
\* initializes (P:107-108; callers must not overlap the calls, #619).
SdkInitializeReturned(i) ==
    /\ GotoInit(i, "returned", "done")
    /\ sdkState' = IF sdkCall = i THEN "READY" ELSE sdkState
    /\ iDownAfterLook' = [iDownAfterLook EXCEPT ![i] = FALSE]
    /\ alarms' = alarms \cup
                 AlarmIf(/\ stateRef \notin Serving
                         /\ ~iDownAfterLook[i]
                         /\ \A j \in InitCall \ {i} : InitOver(j),
                         "falseReady")
    /\ UNCHANGED <<providerVars, clientVars, sdkCall, pool, clockVars, cycle,
                   removals, announced, usableSinceStale, iLatch, iLoaded,
                   iTaken, iRev, iCycle, iAfterDown, iResult, downVars,
                   pollerVars, tickVars, useVars>>

\* :32-44: ERROR after an exception.
SdkInitializeThrew(i) ==
    /\ GotoInit(i, "threw", "done")
    /\ sdkState' = IF sdkCall = i THEN "ERROR" ELSE sdkState
    /\ UNCHANGED <<providerVars, clientVars, sdkCall, pool, clockVars,
                   ghostVars, iLatch, iLoaded, iTaken, iRev, iCycle,
                   iAfterDown, iDownAfterLook, iResult, downVars, pollerVars,
                   tickVars, useVars>>

-----------------------------------------------------------------------------
(* shutdown(), P:251-269. Nothing makes a second call wait for the first or
   skip its work (D-19). *)

\* P:254: from here on a shutdown has happened.
ShutdownStoreLifecycle(d) ==
    /\ GotoDown(d, "idle", "readLatch")
    /\ lifecycle' = "ShutDown"
    /\ dCycle' = [dCycle EXCEPT ![d] = cycle]
    /\ iDownAfterLook' = [i \in InitCall |->
                             iDownAfterLook[i] \/ ipc[i] = "returned"]
    /\ UNCHANGED <<stateRef, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, ghostVars, ipc, iLatch,
                   iLoaded, iTaken, iRev, iCycle, iAfterDown, iResult, dLatch,
                   dTaken, pollerVars, tickVars, useVars>>

\* P:256, first half: read the reference. A new cycle may have replaced the
\* latch by now (D-13).
ShutdownReadLatch(d) ==
    /\ GotoDown(d, "readLatch", "openLatch")
    /\ dLatch' = [dLatch EXCEPT ![d] = initLatchRef]
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, dTaken, dCycle, pollerVars, tickVars, useVars>>

\* P:256, second half: countDown(), which ends the wait at P:176.
ShutdownOpenLatch(d) ==
    /\ GotoDown(d, "openLatch", "stopTake")
    /\ latchOpen' = latchOpen \cup {dLatch[d]}
    /\ alarms' = alarms \cup AlarmIf(ForeignLatch(dLatch[d], dCycle[d]),
                                     "crossLatch")
    /\ dLatch' = [dLatch EXCEPT ![d] = FirstLatch]   \* not used any more
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, watchdog, clientVars,
                   sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, initVars, dTaken, dCycle, pollerVars,
                   tickVars, useVars>>

\* P:257 -> P:293
ShutdownStopWatchdogTake(d) ==
    /\ GotoDown(d, "stopTake",
                IF watchdogRef THEN "stopShut" ELSE "takeHandle")
    /\ watchdogRef' = FALSE
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, latchOpen, watchdog, clientVars,
                   sdkVars, clockVars, ghostVars, initVars, dLatch, dTaken,
                   dCycle, pollerVars, tickVars, useVars>>

\* P:257 -> P:294: shutdownNow does not wait for a running tick (D-8).
ShutdownStopWatchdogShut(d) ==
    /\ GotoDown(d, "stopShut", "takeHandle")
    /\ watchdog' = "shut"
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, clientVars,
                   sdkVars, clockVars, ghostVars, initVars, dLatch, dTaken,
                   dCycle, pollerVars, tickVars, useVars>>

\* What follows the handle: the client of a factory-built provider (P:264), or
\* straight the state (P:268).
AfterHandle == IF Owning THEN "putStop" ELSE "storeState"

\* P:258-259
ShutdownTakeHandle(d) ==
    /\ GotoDown(d, "takeHandle",
                IF notificationHandle # NoHandle THEN "remove"
                                                 ELSE AfterHandle)
    /\ dTaken' = [dTaken EXCEPT ![d] = notificationHandle]
    /\ notificationHandle' = NoHandle
    /\ alarms' = alarms \cup AlarmIf(ForeignHandle(notificationHandle,
                                                   dCycle[d]), "crossHandle")
    /\ UNCHANGED <<stateRef, lifecycle, initLatchRef, initialRevisionRef,
                   watchdogRef, latchOpen, watchdog, clientVars, sdkVars,
                   clockVars, cycle, removals, announced, usableSinceStale,
                   initVars, dLatch, dCycle, pollerVars, tickVars, useVars>>

\* P:261: a handler that is running goes on (NotificationManager:90-93, D-9).
ShutdownRemove(d) ==
    /\ GotoDown(d, "remove", AfterHandle)
    /\ handlers' = RemoveHandler(dTaken[d])
    /\ removals' = [removals EXCEPT ![dTaken[d]] = @ + 1]
    /\ dTaken' = [dTaken EXCEPT ![d] = NoHandle]
    /\ UNCHANGED <<providerVars, projectConfig, optimizelyConfig, configLatch,
                   eventQueue, consumer, closed, sdkVars, clockVars, cycle,
                   announced, usableSinceStale, alarms, initVars, dLatch,
                   dCycle, pollerVars, tickVars, useVars>>

\* P:265 -> Optimizely:204 -> BatchEventProcessor:104: put(SHUTDOWN_SIGNAL)
\* blocks while the queue is full, and no timeout covers it (D-19).
CloseEventProcessorPutStop(d) ==
    /\ GotoDown(d, "putStop", "awaitConsumer")
    /\ Len(eventQueue) < QueueCap
    /\ eventQueue' = Append(eventQueue, "stop")
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, consumer, closed, sdkVars, clockVars,
                   ghostVars, initVars, dLatch, dTaken, dCycle, pollerVars,
                   tickVars, useVars>>

\* BatchEventProcessor:106: the consumer has ended.
CloseEventProcessorStopped(d) ==
    /\ consumer = "ended"
    /\ GotoDown(d, "awaitConsumer", "closeHandler")
    /\ closed' = closed \cup {"eventProcessor"}
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, eventQueue, consumer, sdkVars, clockVars,
                   ghostVars, initVars, dLatch, dTaken, dCycle, pollerVars,
                   tickVars, useVars>>

\* BatchEventProcessor:106, :110-111: closeTimeout passes first.
CloseEventProcessorTimeout(d) ==
    /\ consumer = "running"
    /\ GotoDown(d, "awaitConsumer", "closeHandler")
    /\ closed' = closed \cup {"eventProcessor"}
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, eventQueue, consumer, sdkVars, clockVars,
                   ghostVars, initVars, dLatch, dTaken, dCycle, pollerVars,
                   tickVars, useVars>>

\* BatchEventProcessor:114 -> AsyncEventHandler:191-224: waits for requests in
\* flight, at most twice closeTimeout, and then closes the HTTP client that
\* events and CMAB share (F:521-531).
CloseEventHandler(d) ==
    /\ GotoDown(d, "closeHandler", "closeManager")
    /\ closed' = closed \cup {"eventHandler"}
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, eventQueue, consumer, sdkVars, clockVars,
                   ghostVars, initVars, dLatch, dTaken, dCycle, pollerVars,
                   tickVars, useVars>>

\* Optimizely:206 -> HttpProjectConfigManager:156-168: polling stops and the
\* datafile HTTP client closes. State is still READY (D-17, D-18).
CloseConfigManager(d) ==
    /\ GotoDown(d, "closeManager", "clearListeners")
    /\ closed' = closed \cup {"configManager"}
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, eventQueue, consumer, sdkVars, clockVars,
                   ghostVars, initVars, dLatch, dTaken, dCycle, pollerVars,
                   tickVars, useVars>>

\* Optimizely:207: clearAllNotificationListeners.
CloseClearListeners(d) ==
    /\ GotoDown(d, "clearListeners", "closeExecutor")
    /\ handlers' = <<>>
    /\ UNCHANGED <<providerVars, projectConfig, optimizelyConfig, configLatch,
                   eventQueue, consumer, closed, sdkVars, clockVars,
                   ghostVars, initVars, dLatch, dTaken, dCycle, pollerVars,
                   tickVars, useVars>>

\* P:266, F:294-301: first owned resource, the event processor's executor.
CloseEventExecutor(d) ==
    /\ GotoDown(d, "closeExecutor", "closeCmab")
    /\ closed' = closed \cup {"eventExecutor"}
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, eventQueue, consumer, sdkVars, clockVars,
                   ghostVars, initVars, dLatch, dTaken, dCycle, pollerVars,
                   tickVars, useVars>>

\* P:266, F:294-297: second owned resource, the HTTP client shared with CMAB,
\* which matters when an event handler was injected (F:521-524).
CloseCmabClient(d) ==
    /\ GotoDown(d, "closeCmab", "storeState")
    /\ closed' = closed \cup {"cmabClient"}
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, eventQueue, consumer, sdkVars, clockVars,
                   ghostVars, initVars, dLatch, dTaken, dCycle, pollerVars,
                   tickVars, useVars>>

\* P:268: NOT_READY comes last, whatever cycle is current by now (D-13). The
\* return follows without another shared access, so it is the same step. The
\* SDK calls shutdown() on the provider itself (ProviderRepository:311) and
\* leaves its copy of the state as it is. Only the library resets that copy,
\* before it initializes again (SdkInitialize).
ShutdownStoreState(d) ==
    /\ GotoDown(d, "storeState", "done")
    /\ stateRef' = "NOT_READY"
    /\ alarms' = alarms \cup AlarmIf(/\ dCycle[d] # cycle
                                     /\ stateRef # "NOT_READY", "crossState")
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, initVars, dLatch, dTaken, dCycle,
                   pollerVars, tickVars, useVars>>

-----------------------------------------------------------------------------
(* The datafile poller: fetch, publish, notify. Its HTTP client is wrapped
   only when the watchdog is on (F:479), and then every answer below 400
   restarts the fetch clock, before the body is read (O:58-61). *)

\* The clock after a usable answer. Recorded success and usable answer fall
\* together.
UsableAnswer ==
    IF Watch
    THEN /\ overdue' = FALSE
         /\ reallyOverdue' = FALSE
         /\ clockAhead' = FALSE
         /\ usableSinceStale' = TRUE
    ELSE UNCHANGED <<overdue, reallyOverdue, clockAhead, usableSinceStale>>

\* The clock after an answer below 400 that brings no usable datafile (D-2).
UnusableAnswer ==
    IF Watch
    THEN /\ overdue' = FALSE
         /\ clockAhead' = TRUE
         /\ UNCHANGED <<reallyOverdue, usableSinceStale>>
    ELSE UNCHANGED <<overdue, reallyOverdue, clockAhead, usableSinceStale>>

\* O:58-61, HttpProjectConfigManager:110-117 and :133-138: a 200 whose datafile
\* the SDK accepts. The same revision again ends in setConfig without a
\* notification (PollingProjectConfigManager:125-127).
ExecuteUsable(r) ==
    /\ ppc = "idle"
    /\ ~ClientClosed
    /\ UsableAnswer
    /\ rejectedStored' = FALSE
    /\ IF r = projectConfig
       THEN UNCHANGED <<ppc, pRev>>
       ELSE /\ ppc' = "setProject"
            /\ pRev' = r
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, cycle, removals,
                   announced, alarms, initVars, downVars, pHandler, pTodo,
                   pSeen, pCaptured, tickVars, useVars>>

\* O:58-61, HttpProjectConfigManager:105-108: a 304. It vouches for the
\* datafile whose Last-Modified was stored last. After a rejected datafile that
\* is the rejected one, and the answer is worth nothing (D-2).
ExecuteNotModified ==
    /\ ppc = "idle"
    /\ ~ClientClosed
    /\ projectConfig # NoRev \/ rejectedStored
    /\ IF rejectedStored THEN UnusableAnswer ELSE UsableAnswer
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, rejectedStored, cycle,
                   removals, announced, alarms, initVars, downVars,
                   pollerVars, tickVars, useVars>>

\* O:58-61: any other answer below 400: truncated, invalid, HTML, a 204, a
\* redirect without a target, or a connection that drops after the head. The
\* SDK publishes nothing (HttpProjectConfigManager:118-119, :139-140). If the
\* answer was a 2xx with a Last-Modified, that is stored first (:113-116).
ExecuteUnusable(stored) ==
    /\ ppc = "idle"
    /\ ~ClientClosed
    /\ UnusableAnswer
    /\ rejectedStored' = (rejectedStored \/ stored)
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, cycle, removals,
                   announced, alarms, initVars, downVars, pollerVars,
                   tickVars, useVars>>

\* O:57-58: an error status, or no answer at all. Nothing is published and the
\* clock is left alone.
ExecuteFailed ==
    /\ ppc = "idle"
    /\ ~ClientClosed
    /\ UNCHANGED vars

\* A close meets a fetch whose body has not been read: the request ends with an
\* exception (PollingProjectConfigManager:226, :238, HttpProjectConfigManager:
\* 161, :139-140). One that has parsed its datafile goes on instead.
PollAborted ==
    /\ ppc = "setProject"
    /\ ClientClosed
    /\ ppc' = "idle"
    /\ pRev' = NoRev
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pHandler, pTodo, pSeen, pCaptured,
                   tickVars, useVars>>

\* PollingProjectConfigManager:135: decisions use the new datafile from here.
SetConfigProject ==
    /\ ppc = "setProject"
    /\ ppc' = "setOptimizely"
    /\ projectConfig' = pRev
    /\ UNCHANGED <<providerVars, handlers, optimizelyConfig, configLatch,
                   eventQueue, consumer, closed, sdkVars, clockVars,
                   ghostVars, initVars, downVars, pRev, pHandler, pTodo,
                   pSeen, pCaptured, tickVars, useVars>>

\* PollingProjectConfigManager:136-137: currentRevision() reports the new
\* revision only now, after the OptimizelyConfig was computed. The SDK's latch
\* opens right after it. Nobody can tell the two apart: whoever reads :136
\* passed the latch first.
SetConfigOptimizely ==
    /\ ppc = "setOptimizely"
    /\ ppc' = "send"
    /\ optimizelyConfig' = pRev
    /\ configLatch' = TRUE
    /\ UNCHANGED <<providerVars, handlers, projectConfig, eventQueue,
                   consumer, closed, sdkVars, clockVars, ghostVars, initVars,
                   downVars, pRev, pHandler, pTodo, pSeen, pCaptured,
                   tickVars, useVars>>

\* PollingProjectConfigManager:145, NotificationManager:72-76: take the lock
\* and run the first handler, if there is one.
SendBegin ==
    /\ ppc = "send"
    /\ IF handlers = <<>>
       THEN /\ ppc' = "idle"
            /\ pRev' = NoRev
            /\ UNCHANGED <<pHandler, pTodo, pSeen>>
       ELSE /\ ppc' = "openLatch"
            /\ pHandler' = Head(handlers)
            /\ pTodo' = Tail(handlers)
            /\ pSeen' = handlers
            /\ UNCHANGED pRev
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pCaptured, tickVars, useVars>>

\* P:143: the handler opens the latch its call read at P:133.
HandlerOpenLatch ==
    /\ ppc = "openLatch"
    /\ ppc' = "readCaptured"
    /\ latchOpen' = latchOpen \cup {iLatch[pHandler]}
    /\ alarms' = alarms \cup AlarmIf(ForeignLatch(iLatch[pHandler],
                                                  iCycle[pHandler]),
                                     "handlerLatch")
    /\ UNCHANGED <<stateRef, lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, watchdog, clientVars,
                   sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, initVars, downVars, pRev, pHandler,
                   pTodo, pSeen, pCaptured, tickVars, useVars>>

\* P:144, first argument: initialRevisionRef.get().
HandlerReadCaptured ==
    /\ ppc = "readCaptured"
    /\ ppc' = "readCurrent"
    /\ pCaptured' = initialRevisionRef
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pRev, pHandler, pTodo, pSeen, tickVars,
                   useVars>>

\* P:144, second argument, and the comparison (P:611-612).
HandlerReadCurrent ==
    /\ ppc = "readCurrent"
    /\ ppc' = IF ShouldEmitConfigChange(pCaptured, CurrentRevision)
              THEN "emit" ELSE "sendNext"
    /\ pCaptured' = NoRev                         \* not used any more
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pRev, pHandler, pTodo, pSeen, tickVars,
                   useVars>>

\* P:145: emitted without a look at the lifecycle (D-9, D-14).
HandlerEmit ==
    /\ ppc = "emit"
    /\ ppc' = "sendNext"
    /\ Submit("CHANGED", iCycle[pHandler])
    /\ announced' = pRev
    /\ alarms' = alarms \cup SubmitAlarms(iCycle[pHandler])
    /\ UNCHANGED <<providerVars, clientVars, sdkState, sdkCall, clockVars,
                   cycle, removals, usableSinceStale, initVars, downVars,
                   pRev, pHandler, pTodo, pSeen, pCaptured, tickVars, useVars>>

\* NotificationManager:74-83: the next handler, or the end and the lock's
\* release. If the map changed since the iteration began, the iterator throws
\* and the remaining handlers are not called.
SendNext ==
    /\ ppc = "sendNext"
    /\ IF pTodo # <<>> /\ handlers = pSeen
       THEN /\ ppc' = "openLatch"
            /\ pHandler' = Head(pTodo)
            /\ pTodo' = Tail(pTodo)
            /\ UNCHANGED <<pRev, pSeen>>
       ELSE /\ ppc' = "idle"
            /\ pHandler' = NoHandle
            /\ pTodo' = <<>>
            /\ pSeen' = <<>>
            /\ pRev' = NoRev
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pCaptured, tickVars, useVars>>

-----------------------------------------------------------------------------
(* The watchdog's tick, P:303-324. One executor thread, so one tick at a
   time. Its events belong to the current cycle: only a factory-built provider
   has a watchdog, and that one starts no cycle after READY. *)

\* A tick that began while no usable answer had come for staleAfter, and still
\* none has, must not leave READY behind.
TickAlarms(newState) ==
    AlarmIf(/\ kReallyOverdue
            /\ reallyOverdue
            /\ lifecycle = "Initialized"
            /\ newState = "READY", "staleMissed")

\* P:306. After shutdownNow no new tick starts.
TickReadLifecycle ==
    /\ kpc = "idle"
    /\ watchdog = "scheduled"
    /\ lifecycle = "Initialized"      \* otherwise the tick does nothing
    /\ kpc' = "clock"
    /\ kReallyOverdue' = reallyOverdue
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, useVars>>

\* P:307-308
TickReadClock ==
    /\ kpc = "clock"
    /\ kpc' = IF overdue THEN "casStale" ELSE "casReady"
    /\ usableSinceStale' = (usableSinceStale /\ ~overdue)
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, cycle,
                   removals, announced, alarms, initVars, downVars,
                   pollerVars, kReallyOverdue, useVars>>

\* P:310: compareAndSet(READY, STALE)
TickCasStale ==
    /\ kpc = "casStale"
    /\ IF stateRef = "READY"
       THEN /\ stateRef' = "STALE"
            /\ kpc' = "checkStale"
            /\ UNCHANGED kReallyOverdue
       ELSE /\ kpc' = "idle"
            /\ kReallyOverdue' = FALSE
            /\ UNCHANGED stateRef
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, ghostVars, initVars,
                   downVars, pollerVars, useVars>>

\* P:311: the check, one step before the event (D-8).
TickCheckStale ==
    /\ kpc = "checkStale"
    /\ kpc' = IF lifecycle = "Initialized" THEN "emitStale" ELSE "undoStale"
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, kReallyOverdue, useVars>>

\* P:312
TickEmitStale ==
    /\ kpc = "emitStale"
    /\ kpc' = "idle"
    /\ kReallyOverdue' = FALSE
    /\ Submit("STALE", cycle)
    /\ alarms' = alarms \cup SubmitAlarms(cycle)
    /\ UNCHANGED <<providerVars, clientVars, sdkState, sdkCall, clockVars,
                   cycle, removals, announced, usableSinceStale, initVars,
                   downVars, pollerVars, useVars>>

\* P:314: compareAndSet(STALE, NOT_READY)
TickUndoStale ==
    /\ kpc = "undoStale"
    /\ kpc' = "idle"
    /\ kReallyOverdue' = FALSE
    /\ stateRef' = IF stateRef = "STALE" THEN "NOT_READY" ELSE stateRef
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, ghostVars, initVars,
                   downVars, pollerVars, useVars>>

\* P:318: compareAndSet(STALE, READY)
TickCasReady ==
    /\ kpc = "casReady"
    /\ IF stateRef = "STALE"
       THEN /\ stateRef' = "READY"
            /\ kpc' = "checkReady"
            /\ alarms' = alarms \cup AlarmIf(~usableSinceStale,
                                             "dishonestRecovery")
            /\ UNCHANGED kReallyOverdue
       ELSE /\ kpc' = "idle"
            /\ kReallyOverdue' = FALSE
            /\ alarms' = alarms \cup TickAlarms(stateRef)
            /\ UNCHANGED stateRef
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, cycle, removals, announced,
                   usableSinceStale, initVars, downVars, pollerVars, useVars>>

\* P:319
TickCheckReady ==
    /\ kpc = "checkReady"
    /\ kpc' = IF lifecycle = "Initialized" THEN "emitReady" ELSE "undoReady"
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, kReallyOverdue, useVars>>

\* P:320
TickEmitReady ==
    /\ kpc = "emitReady"
    /\ kpc' = "idle"
    /\ kReallyOverdue' = FALSE
    /\ Submit("READY", cycle)
    /\ alarms' = alarms \cup SubmitAlarms(cycle) \cup TickAlarms(stateRef)
    /\ UNCHANGED <<providerVars, clientVars, sdkState, sdkCall, clockVars,
                   cycle, removals, announced, usableSinceStale, initVars,
                   downVars, pollerVars, useVars>>

\* P:321: compareAndSet(READY, NOT_READY)
TickUndoReady ==
    /\ kpc = "undoReady"
    /\ kpc' = "idle"
    /\ kReallyOverdue' = FALSE
    /\ stateRef' = IF stateRef = "READY" THEN "NOT_READY" ELSE stateRef
    /\ UNCHANGED <<lifecycle, notificationHandle, initLatchRef,
                   initialRevisionRef, watchdogRef, latchOpen, watchdog,
                   clientVars, sdkVars, clockVars, ghostVars, initVars,
                   downVars, pollerVars, useVars>>

-----------------------------------------------------------------------------
(* The SDK's emitter pool, EventProvider:109-122 *)

\* A pool thread delivers any submitted event, in no fixed order: first the
\* SDK's copy of the state (FeatureProviderStateManager:54-66), then the
\* handlers. The event goes to the registration that was current when it was
\* submitted (EventProvider:98).
Deliver(ev) ==
    /\ ev \in BagToSet(pool)
    /\ pool' = pool (-) SetToBag({ev})
    /\ sdkState' = IF ev.reg = sdkCall /\ ev.type \in {"STALE", "READY"}
                   THEN ev.type ELSE sdkState
    /\ alarms' = alarms
                 \cup AlarmIf(ShutdownReturned(ev.cyc), "lateDelivery")
                 \cup AlarmIf(ev.type = "CHANGED" /\ ~AnnouncedReady(ev.cyc),
                              "changeBeforeReady")
    /\ UNCHANGED <<providerVars, clientVars, sdkCall, clockVars, cycle,
                   removals, announced, usableSinceStale, initVars, downVars,
                   pollerVars, tickVars, useVars>>

-----------------------------------------------------------------------------
(* Evaluations: decide(), P:473-491 *)

\* P:478-481: the state gate.
DecideReadState(e) ==
    /\ epc[e] = "idle"
    /\ eSaw' = [eSaw EXCEPT ![e] = stateRef]
    /\ IF stateRef \in Serving
       THEN /\ epc' = [epc EXCEPT ![e] = "isValid"]
            /\ UNCHANGED eResult
       ELSE /\ epc' = [epc EXCEPT ![e] = "done"]
            /\ eResult' = [eResult EXCEPT ![e] = "notReady"]
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, tickVars, tpc, tResult>>

\* P:483: Try(isValid).getOrElse(false). A closed client throws, which counts
\* as not ready.
DecideIsValid(e) ==
    /\ epc[e] = "isValid"
    /\ IF ~ClientClosed /\ projectConfig # NoRev
       THEN /\ epc' = [epc EXCEPT ![e] = "decide"]
            /\ UNCHANGED eResult
       ELSE /\ epc' = [epc EXCEPT ![e] = "done"]
            /\ eResult' = [eResult EXCEPT ![e] = "notReady"]
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, tickVars, eSaw, tpc,
                   tResult>>

\* P:485-486: createUserContext(...).decide(...). It reads the datafile again
\* (Optimizely:1571, :1467). If the client closed since P:483, the exception's
\* text becomes the error, which maps to GENERAL (P:533, D-18).
DecideDecide(e) ==
    /\ epc[e] = "decide"
    /\ IF ClientClosed
       THEN /\ epc' = [epc EXCEPT ![e] = "done"]
            /\ eResult' = [eResult EXCEPT ![e] = "general"]
       ELSE /\ epc' = [epc EXCEPT ![e] = "impression"]
            /\ eResult' = [eResult EXCEPT ![e] = "value"]
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, tickVars, eSaw, tpc,
                   tResult>>

\* BatchEventProcessor:118-129: accepted unless the executor is shut or the
\* queue is full. A refused event is only logged.
QueueAccepts == "eventExecutor" \notin closed /\ Len(eventQueue) < QueueCap

\* The decision's impression.
DecideImpression(e) ==
    /\ epc[e] = "impression"
    /\ epc' = [epc EXCEPT ![e] = "done"]
    /\ eventQueue' = IF QueueAccepts THEN Append(eventQueue, "event")
                                     ELSE eventQueue
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, consumer, closed, sdkVars, clockVars,
                   ghostVars, initVars, downVars, pollerVars, tickVars, eSaw,
                   eResult, tpc, tResult>>

-----------------------------------------------------------------------------
(* track(), P:456-471 *)

\* P:461-464: the state gate throws the documented ProviderNotReadyError.
TrackReadState(t) ==
    /\ tpc[t] = "idle"
    /\ IF stateRef \in Serving
       THEN /\ tpc' = [tpc EXCEPT ![t] = "readConfig"]
            /\ UNCHANGED tResult
       ELSE /\ tpc' = [tpc EXCEPT ![t] = "done"]
            /\ tResult' = [tResult EXCEPT ![t] = "notReady"]
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, tickVars, epc, eSaw,
                   eResult>>

\* P:466: getProjectConfig, outside any Try. On a closed client its raw
\* exception leaves track() (D-17).
TrackReadConfig(t) ==
    /\ tpc[t] = "readConfig"
    /\ IF ClientClosed
       THEN /\ tpc' = [tpc EXCEPT ![t] = "done"]
            /\ tResult' = [tResult EXCEPT ![t] = "raw"]
       ELSE /\ tpc' = [tpc EXCEPT ![t] = "trackEvent"]
            /\ UNCHANGED tResult
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, tickVars, epc, eSaw,
                   eResult>>

\* P:468-470, Optimizely:397: the SDK reads the datafile once more.
TrackEvent(t) ==
    /\ tpc[t] = "trackEvent"
    /\ IF ClientClosed
       THEN /\ tpc' = [tpc EXCEPT ![t] = "done"]
            /\ tResult' = [tResult EXCEPT ![t] = "raw"]
       ELSE /\ tpc' = [tpc EXCEPT ![t] = "offer"]
            /\ UNCHANGED tResult
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, tickVars, epc, eSaw,
                   eResult>>

\* Optimizely:424, BatchEventProcessor:118-129: queue the conversion and return
\* normally, whatever becomes of it. It is lost if it was refused, if the
\* consumer has ended, or if it stands behind a stop signal, where the consumer
\* ends before it gets there (:162-165).
TrackOffer(t) ==
    /\ tpc[t] = "offer"
    /\ tpc' = [tpc EXCEPT ![t] = "done"]
    /\ tResult' = [tResult EXCEPT ![t] =
                      IF /\ QueueAccepts
                         /\ consumer = "running"
                         /\ \A n \in 1..Len(eventQueue) :
                               eventQueue[n] # "stop"
                      THEN "queued" ELSE "lost"]
    /\ eventQueue' = IF QueueAccepts THEN Append(eventQueue, "event")
                                     ELSE eventQueue
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, consumer, closed, sdkVars, clockVars,
                   ghostVars, initVars, downVars, pollerVars, tickVars, epc,
                   eSaw, eResult>>

-----------------------------------------------------------------------------
(* The event processor's consumer, BatchEventProcessor:139-183 *)

\* :152-173: take the next item. The stop signal ends the loop for good; events
\* go to the event handler, which does not block.
ConsumeItem ==
    /\ consumer = "running"
    /\ eventQueue # <<>>
    /\ eventQueue' = Tail(eventQueue)
    /\ consumer' = IF Head(eventQueue) = "stop" THEN "ended" ELSE "running"
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, closed, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, tickVars, useVars>>

\* :175-176: the executor was shut with shutdownNow (F:300-301) before the
\* consumer reached the stop signal.
ConsumerInterrupted ==
    /\ consumer = "running"
    /\ "eventExecutor" \in closed
    /\ consumer' = "ended"
    /\ UNCHANGED <<providerVars, handlers, projectConfig, optimizelyConfig,
                   configLatch, eventQueue, closed, sdkVars, clockVars,
                   ghostVars, initVars, downVars, pollerVars, tickVars,
                   useVars>>

-----------------------------------------------------------------------------
(* The environment *)

\* staleAfter passes. While the recorded success is the last usable answer,
\* both deadlines pass at the same moment. Otherwise the one of the usable
\* answer passes first and the recorded one later.
\* Time assumption (analysis-report.md, section 6): staleAfter is longer than
\* the way from P:202 back to the SDK, so the deadline does not pass there.
DeadlinePasses ==
    /\ Watch
    /\ ~overdue
    /\ \A i \in InitCall : ipc[i] \notin {"publishWatchdog",
                                          "scheduleWatchdog", "checkWatchdog",
                                          "stopTake", "stopShut", "returned"}
    /\ IF clockAhead /\ ~reallyOverdue
       THEN /\ reallyOverdue' = TRUE
            /\ UNCHANGED <<overdue, clockAhead>>
       ELSE /\ overdue' = TRUE
            /\ reallyOverdue' = TRUE
            /\ clockAhead' = FALSE
    /\ UNCHANGED <<providerVars, clientVars, sdkVars, rejectedStored,
                   ghostVars, initVars, downVars, pollerVars, tickVars,
                   useVars>>

\* Fault, caller-managed only: the owner closes the client under the provider
\* (Optimizely:203-212). isValid throws from then on (D-7).
OwnerClosesClient ==
    /\ ~Owning
    /\ ~ClientClosed
    /\ closed' = ClosedParts
    /\ handlers' = <<>>
    /\ UNCHANGED <<providerVars, projectConfig, optimizelyConfig, configLatch,
                   eventQueue, consumer, sdkVars, clockVars, ghostVars,
                   initVars, downVars, pollerVars, tickVars, useVars>>

-----------------------------------------------------------------------------
(* Initial states and next-state relation *)

\* A provider that was just constructed (P:84-96) over a client whose poller
\* has not answered yet.
Init ==
    /\ stateRef = "NOT_READY"
    /\ lifecycle = "Fresh"
    /\ notificationHandle = NoHandle
    /\ initLatchRef = FirstLatch
    /\ initialRevisionRef = NoRev
    /\ watchdogRef = FALSE
    /\ latchOpen = {}
    /\ watchdog = "none"
    /\ handlers = <<>>
    /\ projectConfig = NoRev
    /\ optimizelyConfig = NoRev
    /\ configLatch = FALSE
    /\ eventQueue = <<>>
    /\ consumer = "running"
    /\ closed = {}
    /\ sdkState = "NOT_READY"
    /\ sdkCall = NoHandle
    /\ pool = EmptyBag
    /\ overdue = FALSE
    /\ reallyOverdue = FALSE
    /\ clockAhead = FALSE
    /\ rejectedStored = FALSE
    /\ cycle = 0
    /\ removals = [i \in InitCall |-> 0]
    /\ announced = NoRev
    /\ usableSinceStale = TRUE
    /\ alarms = {}
    /\ ipc = [i \in InitCall |-> "idle"]
    /\ iLatch = [i \in InitCall |-> FirstLatch]
    /\ iLoaded = [i \in InitCall |-> FALSE]
    /\ iTaken = [i \in InitCall |-> NoHandle]
    /\ iRev = [i \in InitCall |-> NoRev]
    /\ iCycle = [i \in InitCall |-> 0]
    /\ iAfterDown = [i \in InitCall |-> FALSE]
    /\ iDownAfterLook = [i \in InitCall |-> FALSE]
    /\ iResult = [i \in InitCall |-> "none"]
    /\ dpc = [d \in DownCall |-> "idle"]
    /\ dLatch = [d \in DownCall |-> FirstLatch]
    /\ dTaken = [d \in DownCall |-> NoHandle]
    /\ dCycle = [d \in DownCall |-> 0]
    /\ ppc = "idle"
    /\ pRev = NoRev
    /\ pHandler = NoHandle
    /\ pTodo = <<>>
    /\ pSeen = <<>>
    /\ pCaptured = NoRev
    /\ kpc = "idle"
    /\ kReallyOverdue = FALSE
    /\ epc = [e \in Evaluator |-> "idle"]
    /\ eSaw = [e \in Evaluator |-> "none"]
    /\ eResult = [e \in Evaluator |-> "none"]
    /\ tpc = [t \in Tracker |-> "idle"]
    /\ tResult = [t \in Tracker |-> "none"]

\* A provider that is READY on revision r after one undisturbed initialize().
\* Every state it describes is reachable from Init; it saves configurations
\* about serving, fetching and closing the way there.
ServingInit(i, r) ==
    /\ stateRef = "READY"
    /\ lifecycle = "Initialized"
    /\ notificationHandle = i
    /\ initLatchRef = FirstLatch
    /\ initialRevisionRef = r
    /\ watchdogRef = Watch
    /\ latchOpen = {FirstLatch}
    /\ watchdog = IF Watch THEN "scheduled" ELSE "none"
    /\ handlers = <<i>>
    /\ projectConfig = r
    /\ optimizelyConfig = r
    /\ configLatch = TRUE
    /\ eventQueue = <<>>
    /\ consumer = "running"
    /\ closed = {}
    /\ sdkState = "READY"
    /\ sdkCall = i
    /\ pool = EmptyBag
    /\ overdue = FALSE
    /\ reallyOverdue = FALSE
    /\ clockAhead = FALSE
    /\ rejectedStored = FALSE
    /\ cycle = 1
    /\ removals = [j \in InitCall |-> 0]
    /\ announced = r
    /\ usableSinceStale = TRUE
    /\ alarms = {}
    /\ ipc = [j \in InitCall |-> IF j = i THEN "done" ELSE "idle"]
    /\ iLatch = [j \in InitCall |-> FirstLatch]
    /\ iLoaded = [j \in InitCall |-> FALSE]
    /\ iTaken = [j \in InitCall |-> NoHandle]
    /\ iRev = [j \in InitCall |-> NoRev]
    /\ iCycle = [j \in InitCall |-> IF j = i THEN 1 ELSE 0]
    /\ iAfterDown = [j \in InitCall |-> FALSE]
    /\ iDownAfterLook = [j \in InitCall |-> FALSE]
    /\ iResult = [j \in InitCall |-> IF j = i THEN "returned" ELSE "none"]
    /\ dpc = [d \in DownCall |-> "idle"]
    /\ dLatch = [d \in DownCall |-> FirstLatch]
    /\ dTaken = [d \in DownCall |-> NoHandle]
    /\ dCycle = [d \in DownCall |-> 0]
    /\ ppc = "idle"
    /\ pRev = NoRev
    /\ pHandler = NoHandle
    /\ pTodo = <<>>
    /\ pSeen = <<>>
    /\ pCaptured = NoRev
    /\ kpc = "idle"
    /\ kReallyOverdue = FALSE
    /\ epc = [e \in Evaluator |-> "idle"]
    /\ eSaw = [e \in Evaluator |-> "none"]
    /\ eResult = [e \in Evaluator |-> "none"]
    /\ tpc = [t \in Tracker |-> "idle"]
    /\ tResult = [t \in Tracker |-> "none"]

\* The steps a thread takes by itself once its call has begun. Starting a call,
\* timeouts, faults and the service's answers are separate, so that MC.tla can
\* bound them.
InitThread(i) ==
    \/ InitializeCasFresh(i)
    \/ InitializeReadLifecycle(i)
    \/ InitializeCasShutDown(i)
    \/ InitializeCasFailed(i)
    \/ InitializeNewLatch(i)
    \/ InitializeReadLatch(i)
    \/ InitializeClearRevision(i)
    \/ InitializeAddHandlerLock(i)
    \/ InitializeAddHandlerPut(i)
    \/ InitializeStoreHandle(i)
    \/ InitializeCheckRegistered(i)
    \/ InitializeCheckDatafile(i)
    \/ InitializeCallIsValid(i)
    \/ InitializeIsValidAnswer(i)
    \/ InitializeOpenLatch(i)
    \/ InitializeAwaitReleased(i)
    \/ InitializeCheckWaited(i)
    \/ InitializeReadRevision(i)
    \/ InitializeStoreRevision(i)
    \/ InitializeStoreReady(i)
    \/ InitializeCheckReady(i)
    \/ InitializeUndoReady(i)
    \/ InitializeResetClock(i)
    \/ StartWatchdogPublish(i)
    \/ StartWatchdogSchedule(i)
    \/ InitializeCheckWatchdog(i)
    \/ InitializeStopWatchdogTake(i)
    \/ InitializeStopWatchdogShut(i)
    \/ AbortForShutdownTakeHandle(i)
    \/ AbortForShutdownRemove(i)
    \/ AbortForShutdownStoreState(i)
    \/ FailInitializeStopWatchdogTake(i)
    \/ FailInitializeStopWatchdogShut(i)
    \/ FailInitializeTakeHandle(i)
    \/ FailInitializeRemove(i)
    \/ FailInitializeStoreError(i)
    \/ FailInitializeCasFailed(i)
    \/ FailInitializeStoreNotReady(i)
    \/ SdkInitializeReturned(i)
    \/ SdkInitializeThrew(i)

DownThread(d) ==
    \/ ShutdownReadLatch(d)
    \/ ShutdownOpenLatch(d)
    \/ ShutdownStopWatchdogTake(d)
    \/ ShutdownStopWatchdogShut(d)
    \/ ShutdownTakeHandle(d)
    \/ ShutdownRemove(d)
    \/ CloseEventProcessorPutStop(d)
    \/ CloseEventProcessorStopped(d)
    \/ CloseEventHandler(d)
    \/ CloseConfigManager(d)
    \/ CloseClearListeners(d)
    \/ CloseEventExecutor(d)
    \/ CloseCmabClient(d)
    \/ ShutdownStoreState(d)

\* What the poller does with an answer it already has.
PollerThread ==
    \/ PollAborted
    \/ SetConfigProject
    \/ SetConfigOptimizely
    \/ SendBegin
    \/ HandlerOpenLatch
    \/ HandlerReadCaptured
    \/ HandlerReadCurrent
    \/ HandlerEmit
    \/ SendNext

TickThread ==
    \/ TickReadLifecycle
    \/ TickReadClock
    \/ TickCasStale
    \/ TickCheckStale
    \/ TickEmitStale
    \/ TickUndoStale
    \/ TickCasReady
    \/ TickCheckReady
    \/ TickEmitReady
    \/ TickUndoReady

EvalThread(e) ==
    \/ DecideReadState(e)
    \/ DecideIsValid(e)
    \/ DecideDecide(e)
    \/ DecideImpression(e)

TrackThread(t) ==
    \/ TrackReadState(t)
    \/ TrackReadConfig(t)
    \/ TrackEvent(t)
    \/ TrackOffer(t)

ConsumerThread == ConsumeItem \/ ConsumerInterrupted

PoolThread == \E ev \in BagToSet(pool) : Deliver(ev)

\* Answers of the remote service.
ServiceAnswers ==
    \/ \E r \in Revision : ExecuteUsable(r)
    \/ ExecuteNotModified
    \/ \E stored \in BOOLEAN : ExecuteUnusable(stored)
    \/ ExecuteFailed

Next ==
    \/ \E i \in InitCall : \/ SdkInitialize(i)
                           \/ InitThread(i)
                           \/ InitializeAwaitTimeout(i)
                           \/ SdkBlockingTimeout(i)
                           \/ InterruptInitialize(i)
    \/ \E d \in DownCall : \/ ShutdownStoreLifecycle(d)
                           \/ DownThread(d)
                           \/ CloseEventProcessorTimeout(d)
    \/ ServiceAnswers
    \/ PollerThread
    \/ TickThread
    \/ PoolThread
    \/ \E e \in Evaluator : EvalThread(e)
    \/ \E t \in Tracker : TrackThread(t)
    \/ ConsumerThread
    \/ DeadlinePasses
    \/ OwnerClosesClient

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Structural invariants *)

OptRev == Revision \cup {NoRev}
OptHandle == InitCall \cup {NoHandle}

TypeOK ==
    /\ stateRef \in ProviderStates
    /\ lifecycle \in Lifecycles
    /\ notificationHandle \in OptHandle
    /\ initLatchRef \in Latch
    /\ initialRevisionRef \in OptRev
    /\ watchdogRef \in BOOLEAN
    /\ latchOpen \subseteq Latch
    /\ watchdog \in {"none", "published", "scheduled", "shut"}
    /\ \A n \in 1..Len(handlers) : handlers[n] \in InitCall
    /\ projectConfig \in OptRev
    /\ optimizelyConfig \in OptRev
    /\ configLatch \in BOOLEAN
    /\ \A n \in 1..Len(eventQueue) : eventQueue[n] \in {"event", "stop"}
    /\ Len(eventQueue) <= QueueCap
    /\ consumer \in {"running", "ended"}
    /\ closed \subseteq ClosedParts
    /\ sdkState \in ProviderStates
    /\ sdkCall \in OptHandle
    /\ \A ev \in BagToSet(pool) : /\ ev.type \in EventTypes
                                  /\ ev.cyc \in 1..Cardinality(InitCall)
                                  /\ ev.reg \in InitCall
    /\ overdue \in BOOLEAN
    /\ reallyOverdue \in BOOLEAN
    /\ clockAhead \in BOOLEAN
    /\ rejectedStored \in BOOLEAN
    /\ cycle \in 0..Cardinality(InitCall)
    /\ removals \in [InitCall -> Nat]
    /\ announced \in OptRev
    /\ usableSinceStale \in BOOLEAN
    /\ alarms \subseteq AlarmNames
    /\ ipc \in [InitCall -> InitPcs]
    /\ iLatch \in [InitCall -> Latch]
    /\ iLoaded \in [InitCall -> BOOLEAN]
    /\ iTaken \in [InitCall -> OptHandle]
    /\ iRev \in [InitCall -> OptRev]
    /\ iCycle \in [InitCall -> 0..Cardinality(InitCall)]
    /\ iAfterDown \in [InitCall -> BOOLEAN]
    /\ iDownAfterLook \in [InitCall -> BOOLEAN]
    /\ iResult \in [InitCall -> InitResults]
    /\ dpc \in [DownCall -> DownPcs]
    /\ dLatch \in [DownCall -> Latch]
    /\ dTaken \in [DownCall -> OptHandle]
    /\ dCycle \in [DownCall -> 0..Cardinality(InitCall)]
    /\ ppc \in PollerPcs
    /\ pRev \in OptRev
    /\ pHandler \in OptHandle
    /\ pCaptured \in OptRev
    /\ kpc \in TickPcs
    /\ kReallyOverdue \in BOOLEAN
    /\ epc \in [Evaluator -> {"idle", "isValid", "decide", "impression",
                              "done"}]
    /\ eSaw \in [Evaluator -> ProviderStates \cup {"none"}]
    /\ eResult \in [Evaluator -> {"none", "value", "notReady", "general"}]
    /\ tpc \in [Tracker -> {"idle", "readConfig", "trackEvent", "offer",
                            "done"}]
    /\ tResult \in [Tracker -> {"none", "queued", "lost", "notReady", "raw"}]

\* A provider that serves has a datafile, and no evaluation, track() or handler
\* can block inside the SDK: either the SDK's latch is open, or the client is
\* closed and a read of the datafile throws instead of waiting
\* (PollingProjectConfigManager:158). The second case needs an interrupt that
\* P:188 swallowed and lasts from P:192 to P:196.
ServingHasDatafile ==
    stateRef \in Serving => /\ projectConfig # NoRev
                            /\ configLatch \/ ClientClosed

\* The recorded success is never older than the last usable answer.
ClockOrder == /\ overdue => reallyOverdue
              /\ overdue => ~clockAhead
              /\ reallyOverdue /\ ~overdue => clockAhead
              /\ ~Watch => ~overdue /\ ~reallyOverdue /\ ~clockAhead

\* One executor per provider is enough for the model: startWatchdog runs only
\* after READY, and a factory-built provider reaches READY once. The branch
\* P:289 is therefore never taken.
OneWatchdog ==
    /\ \A i \in InitCall :
          ipc[i] = "publishWatchdog" => watchdog = "none" /\ ~watchdogRef
    /\ watchdogRef => watchdog \in {"published", "scheduled"}

\* The poller stores the project config first and the OptimizelyConfig second.
PublishOrder ==
    ppc # "setOptimizely" => projectConfig = optimizelyConfig

\* A handler the provider knows or the SDK holds was registered by a call that
\* started a cycle.
HandlersHaveCycles ==
    /\ \A n \in 1..Len(handlers) : iCycle[handlers[n]] # 0
    /\ notificationHandle # NoHandle => iCycle[notificationHandle] # 0
    /\ pHandler # NoHandle => iCycle[pHandler] # 0

-----------------------------------------------------------------------------
(* Properties of modeling-brief.md, section 5. The comment names the scenario
   or question and what the brief expects. *)

\* No initialize(), shutdown(), notification or tick is running, and the pool
\* is empty.
Quiescent ==
    /\ \A i \in InitCall : InitOver(i)
    /\ \A d \in DownCall : DownOver(d)
    /\ ppc = "idle"
    /\ kpc = "idle"
    /\ pool = EmptyBag

\* ---- Standard safety: the documented contract that is expected to hold ----

\* Questions 2 and 3: the state ends NOT_READY.
EndsNotReady ==
    Quiescent /\ lifecycle = "ShutDown" => stateRef = "NOT_READY"

\* Question 3, Scenario 2: no handler left, and each one removed exactly once.
\* Expected to fail with overlapping cycles (D-12).
HandlerRemovedOnce ==
    Quiescent /\ lifecycle \in {"ShutDown", "Failed"} =>
        /\ handlers = <<>>
        /\ \A i \in InitCall : iCycle[i] # 0 => removals[i] = 1

\* Question 3: no watchdog executor left running.
NoWatchdogLeak ==
    Quiescent /\ lifecycle \in {"ShutDown", "Failed"} =>
        watchdog \in {"none", "shut"}

\* Question 3: a factory-built provider refuses initialize() after shutdown().
LaterInitThrows ==
    Owning =>
        \A i \in InitCall : iAfterDown[i] /\ iResult[i] # "none"
                                => iResult[i] = "threwShutDown"

\* Question 6: STALE still serves.
StaleServes ==
    \A e \in Evaluator :
        epc[e] = "done" /\ eSaw[e] = "STALE" /\ ~ClientClosed
            => eResult[e] = "value"

\* Question 7: the event processor stops before the event handler closes, that
\* before the datafile manager and the event executor do, and nothing else
\* closes the shared HTTP client before the handler's first close returned.
CloseOrder ==
    /\ "eventHandler" \in closed => "eventProcessor" \in closed
    /\ "configManager" \in closed => "eventHandler" \in closed
    /\ "eventExecutor" \in closed => {"eventHandler", "configManager"}
                                        \subseteq closed
    /\ "cmabClient" \in closed => "eventHandler" \in closed

\* Question 4, MC-7: a handler never opens the latch of another cycle.
LatchIsolation == "handlerLatch" \notin alarms

\* ---- Scenario 1: a shutdown overtakes initialize() ----

\* D-6: between the return of shutdown() and the next cycle the state is
\* neither READY nor STALE.
NeverReadyAfterShutdown ==
    lifecycle = "ShutDown" /\ ShutdownReturned(cycle)
        => stateRef \notin Serving

\* D-3: a call that finds its cycle shut down ends with an exception.
OvertakenInitThrows ==
    \A i \in InitCall : iResult[i] # "returnedOvertaken"

\* D-3, D-7: the SDK writes READY only over a provider that serves.
NoFalseReady == "falseReady" \notin alarms

\* D-4, D-5: only the provider's own errors leave initialize(). The parts
\* separate the defects D-4, D-5 and D-7, for runs after the first
\* counterexample.
NoRejectedExecution == \A i \in InitCall : iResult[i] # "threwRejected"
NoClosedClientError == \A i \in InitCall : iResult[i] # "threwClosedClient"
NoInterruptedError  == \A i \in InitCall : iResult[i] # "threwInterrupted"
NoRawException == /\ NoRejectedExecution
                  /\ NoClosedClientError
                  /\ NoInterruptedError

\* D-16: once shutdown() has passed P:256, no initialize() of the cycle it
\* ended sits in a wait that only a timeout or a datafile can end. A datafile
\* that is being stored right now does end it.
WaitReleasedByShutdown ==
    \A i \in InitCall, d \in DownCall :
        /\ iCycle[i] # 0
        /\ dCycle[d] = iCycle[i]
        /\ dpc[d] \notin {"idle", "readLatch", "openLatch"}
        => /\ ~(ipc[i] = "await" /\ iLatch[i] \notin latchOpen)
           /\ ~(/\ ipc[i] \in {"inValid174", "inValid188"}
                /\ ~configLatch
                /\ ppc # "setOptimizely")

\* ---- Scenario 2: two cycles share one set of atomics ----

\* D-12, D-13, D-14: no step of one cycle changes the latch, handle, state,
\* lifecycle or captured revision of another cycle, or emits in it. The parts,
\* LatchIsolation among them, separate the effects, for runs after the first
\* counterexample.
NoCrossLatch     == "crossLatch" \notin alarms
NoCrossHandle    == "crossHandle" \notin alarms
NoCrossLifecycle == "crossLifecycle" \notin alarms
NoCrossState     == "crossState" \notin alarms
NoCrossRevision  == "crossRevision" \notin alarms
NoCrossEvent     == "crossEvent" \notin alarms
CycleIsolation   == alarms \cap CrossAlarms = {}

\* ---- Scenario 3: a failure that failInitialize does not handle ----

\* D-7: after initialize() threw, the next call can start over.
RetryNotSilent ==
    \A i \in InitCall :
        /\ iResult[i] \in OwnErrors \cup RawErrors
        /\ iCycle[i] # 0
        /\ iCycle[i] = cycle
        => lifecycle \in {"Failed", "ShutDown"}

\* ---- Scenario 4: events ----

\* D-8, D-9: nothing is emitted after shutdown() returned.
NoEventAfterShutdown == "lateSubmit" \notin alarms

\* D-10: nothing is delivered after shutdown() returned.
NoDeliveryAfterShutdown == "lateDelivery" \notin alarms

\* D-11: once everything is quiet, the SDK's copy equals the provider's state.
SdkStateFollows ==
    Quiescent /\ lifecycle = "Initialized" /\ stateRef \in Serving
        => sdkState = stateRef

\* D-31: the SDK announces READY before it delivers a change.
ChangeNotBeforeReady == "changeBeforeReady" \notin alarms

\* ---- Scenario 5: the change gate ----

\* D-1: while the provider serves, and neither a publication nor an
\* initialize() is under way, the clients know the served revision. During a
\* shutdown() the handler is gone, so the property asks only while Initialized.
EveryServedChangeAnnounced ==
    /\ stateRef \in Serving
    /\ lifecycle = "Initialized"
    /\ ppc = "idle"
    /\ \A i \in InitCall : InitOver(i)
    => announced = projectConfig

\* ---- Scenario 6: what counts as a successful fetch ----

\* D-2, D-24: a tick that starts while no usable answer has come for staleAfter
\* does not leave READY.
StalenessHonest == "staleMissed" \notin alarms

\* D-2: STALE turns to READY only after a usable answer.
RecoveryHonest == "dishonestRecovery" \notin alarms

\* ---- Scenario 7: serving while closing, and closing twice ----

\* D-18: every evaluation answers from a valid datafile or PROVIDER_NOT_READY.
\* It never throws: both SDK calls are inside a Try (P:483, P:485).
EvaluationAnswer ==
    \A e \in Evaluator : eResult[e] \in {"none", "value", "notReady"}

\* D-17: a track() that returns has queued its conversion while somebody would
\* still send it; otherwise it throws ProviderNotReadyError. The parts separate
\* its two effects.
TrackNotLost         == \A t \in Tracker : tResult[t] # "lost"
TrackDocumentedError == \A t \in Tracker : tResult[t] # "raw"
TrackHonest == TrackNotLost /\ TrackDocumentedError

\* D-19 as a safety property, beside ShutdownTerminates: no shutdown() blocks
\* on a full queue that nobody drains any more.
NoStuckClose ==
    ~ \E d \in DownCall : /\ dpc[d] = "putStop"
                          /\ Len(eventQueue) = QueueCap
                          /\ consumer = "ended"

\* D-19, liveness: every shutdown() returns.
ShutdownTerminates ==
    \A d \in DownCall : dpc[d] # "idle" ~> dpc[d] = "done"

=============================================================================
