------------------------------- MODULE Trace -------------------------------
(***************************************************************************)
(* Trace validation for base.tla: one recorded run of the real provider.   *)
(* instrumentation-spec.md says where every record comes from.             *)
(*                                                                         *)
(* Category B. A record belongs to a logical thread (tid): one call of     *)
(* initialize() or shutdown(), one evaluation, one track(), the poller,    *)
(* the watchdog, a thread of the SDK's emitter pool, the event consumer,   *)
(* or the test. Each of them is sequential. The record's event is the name *)
(* of an action of base, and the code took that step within [start, end].  *)
(* Only the intervals order the records of different threads; TLC looks    *)
(* for an order that base can take.                                        *)
(*                                                                         *)
(* A record shows what happened in two parts:                              *)
(*   args   what the operation itself read or returned, compared in the    *)
(*          step                                                           *)
(*   state  what the step wrote, read again afterwards, within             *)
(*          [end, read]. Another thread may write in between, so this look *)
(*          has a place of its own in the order.                           *)
(*                                                                         *)
(* Every action of base has an event of the same name, except              *)
(* DeadlinePasses: time leaves no record, and passes in a silent step.     *)
(***************************************************************************)
EXTENDS base, Json, IOUtils

JsonFile == IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON
                                       ELSE "../out/traces/trace.ndjson"

Lines == ndJsonDeserialize(JsonFile)
TraceLog == SelectSeq(Lines, LAMBDA r : r.tag = "trace")
ConfigLine ==
    LET found == SelectSeq(Lines, LAMBDA r : r.tag = "config") IN
    IF found # <<>> THEN found[1]
    ELSE Assert(FALSE, <<"TRACE REFUSED:", "no config line", JsonFile>>)

-----------------------------------------------------------------------------
(* The constants of base, taken from the trace. Trace.cfg substitutes them. *)

\* TLC evaluates this once. A definition that a cfg substitutes for a constant
\* is evaluated at every use, so those below only read this record.
Given ==
    LET log == TraceLog
        config == ConfigLine
        Of(name) == {n \in DOMAIN log : log[n].event = name}
        Tids(name) == {log[n].tid : n \in Of(name)}
    IN [inits     |-> Tids("SdkInitialize"),
        downs     |-> Tids("ShutdownStoreLifecycle"),
        evals     |-> Tids("DecideReadState"),
        tracks    |-> Tids("TrackReadState"),
        revisions |-> {log[n].args.revision : n \in Of("ExecuteUsable")},
        owning    |-> config.owning,
        watch     |-> config.watch,
        overlap   |-> config.overlapInits,
        queueCap  |-> config.queueCap]

TrInitCall     == Given.inits
TrDownCall     == Given.downs
TrEvaluator    == Given.evals
TrTracker      == Given.tracks
TrRevision     == Given.revisions
TrOwning       == Given.owning
TrWatch        == Given.watch
TrOverlapInits == Given.overlap
TrQueueCap     == Given.queueCap

-----------------------------------------------------------------------------
(* What a record of each event has: whose thread it is on, the fields of
   args and the fields of state. A run is refused when a record lacks one, or
   has one that is not compared, so no comparison is skipped unnoticed.

   A look has to be over before the thread takes its next step. A later look
   would hold that step back here, although another thread may have seen it
   already. After SetConfigProject and SdkBlockingTimeout the SDK leaves no
   room for a look, so the thread's next record shows what they wrote. *)

Group(who, names, args, state) ==
    [n \in names |-> [who |-> who, args |-> args, state |-> state]]

\* The fetch clock exists only with a watchdog (F:310-321).
Clock == IF Watch THEN {"overdue"} ELSE {}

Schema ==
    \* ---- initialize() ----
    Group("init", {"SdkInitialize", "SdkInitializeReturned"},
          {}, {"sdkState"}) @@
    Group("init", {"SdkInitializeThrew"}, {"outcome"}, {"sdkState"}) @@
    Group("init", {"InitializeCasFresh", "InitializeCasShutDown",
                   "InitializeCasFailed", "FailInitializeCasFailed"},
          {"won"}, {"lifecycle"}) @@
    Group("init", {"InitializeReadLifecycle", "InitializeCheckRegistered",
                   "InitializeCheckDatafile", "InitializeCheckWaited",
                   "InitializeCheckReady", "InitializeCheckWatchdog"},
          {"saw"}, {}) @@
    Group("init", {"InitializeNewLatch"}, {}, {"initLatchRef"}) @@
    Group("init", {"InitializeReadLatch"}, {"latch"}, {}) @@
    Group("init", {"InitializeClearRevision", "InitializeStoreRevision"},
          {}, {"initialRevisionRef"}) @@
    Group("init", {"InitializeAddHandlerLock", "InitializeAwaitReleased",
                   "InitializeAwaitTimeout", "InterruptInitialize",
                   "SdkBlockingTimeout"}, {}, {}) @@
    Group("init", {"InitializeAddHandlerPut"}, {}, {"handlers"}) @@
    Group("init", {"InitializeStoreHandle"}, {}, {"notificationHandle"}) @@
    Group("init", {"InitializeCallIsValid"}, {"threw"}, {}) @@
    Group("init", {"InitializeIsValidAnswer"},
          {"valid"}, {"configLatch"}) @@
    Group("init", {"InitializeOpenLatch"}, {"latch"}, {"latchOpen"}) @@
    Group("init", {"InitializeReadRevision"}, {"revision"}, {}) @@
    Group("init", {"InitializeStoreReady", "InitializeUndoReady",
                   "AbortForShutdownStoreState", "FailInitializeStoreError",
                   "FailInitializeStoreNotReady"}, {}, {"stateRef"}) @@
    Group("init", {"InitializeResetClock"}, {}, {"overdue"}) @@
    Group("init", {"StartWatchdogPublish"}, {"won"}, {"watchdogRef"}) @@
    Group("init", {"StartWatchdogSchedule"},
          {"threw"}, {"watchdogShut"}) @@
    Group("init", {"InitializeStopWatchdogTake",
                   "FailInitializeStopWatchdogTake"},
          {"had"}, {"watchdogRef"}) @@
    Group("init", {"InitializeStopWatchdogShut",
                   "FailInitializeStopWatchdogShut"},
          {}, {"watchdogShut"}) @@
    Group("init", {"AbortForShutdownTakeHandle", "FailInitializeTakeHandle"},
          {"took"}, {"notificationHandle"}) @@
    Group("init", {"AbortForShutdownRemove", "FailInitializeRemove"},
          {"removed"}, {"handlers"}) @@
    \* ---- shutdown() ----
    Group("down", {"ShutdownStoreLifecycle"}, {}, {"lifecycle"}) @@
    Group("down", {"ShutdownReadLatch"}, {"latch"}, {}) @@
    Group("down", {"ShutdownOpenLatch"}, {"latch"}, {"latchOpen"}) @@
    Group("down", {"ShutdownStopWatchdogTake"},
          {"had"}, {"watchdogRef"}) @@
    Group("down", {"ShutdownStopWatchdogShut"}, {}, {"watchdogShut"}) @@
    Group("down", {"ShutdownTakeHandle"},
          {"took"}, {"notificationHandle"}) @@
    Group("down", {"ShutdownRemove"}, {"removed"}, {"handlers"}) @@
    Group("down", {"CloseEventProcessorPutStop"}, {}, {"eventQueue"}) @@
    Group("down", {"CloseEventProcessorStopped"},
          {}, {"consumer", "closed"}) @@
    Group("down", {"CloseEventProcessorTimeout", "CloseEventHandler",
                   "CloseConfigManager", "CloseEventExecutor",
                   "CloseCmabClient"}, {}, {"closed"}) @@
    Group("down", {"CloseClearListeners"}, {}, {"handlers"}) @@
    Group("down", {"ShutdownStoreState"}, {}, {"stateRef"}) @@
    \* ---- the poller ----
    Group("poller", {"ExecuteUsable"},
          {"revision", "rejectedStored"}, Clock) @@
    Group("poller", {"ExecuteNotModified"}, {"rejectedStored"}, Clock) @@
    Group("poller", {"ExecuteUnusable"},
          {"stored", "rejectedStored"}, Clock) @@
    Group("poller", {"ExecuteFailed"}, {"rejectedStored"}, {}) @@
    Group("poller", {"PollAborted", "SetConfigProject", "HandlerEmit"},
          {}, {}) @@
    Group("poller", {"SetConfigOptimizely"},
          {}, {"projectConfig", "optimizelyConfig", "configLatch"}) @@
    Group("poller", {"SendBegin", "SendNext"}, {"next"}, {}) @@
    Group("poller", {"HandlerOpenLatch"},
          {"handler", "latch"}, {"latchOpen"}) @@
    Group("poller", {"HandlerReadCaptured"}, {"captured"}, {}) @@
    Group("poller", {"HandlerReadCurrent"}, {"current"}, {}) @@
    \* ---- the watchdog ----
    Group("watchdog", {"TickReadLifecycle", "TickEmitStale",
                       "TickEmitReady"}, {}, {}) @@
    Group("watchdog", {"TickReadClock"}, {"overdue"}, {}) @@
    Group("watchdog", {"TickCasStale", "TickUndoStale", "TickCasReady",
                       "TickUndoReady"}, {"won"}, {"stateRef"}) @@
    Group("watchdog", {"TickCheckStale", "TickCheckReady"}, {"saw"}, {}) @@
    \* ---- the emitter pool ----
    Group("pool", {"Deliver"}, {"type", "reg"}, {"sdkState"}) @@
    \* ---- evaluations and track() ----
    Group("eval", {"DecideReadState"}, {"saw"}, {}) @@
    Group("eval", {"DecideIsValid"}, {"valid"}, {}) @@
    Group("eval", {"DecideDecide"}, {"outcome"}, {}) @@
    Group("eval", {"DecideImpression"}, {}, {"eventQueue"}) @@
    Group("track", {"TrackReadState"}, {"saw"}, {}) @@
    Group("track", {"TrackReadConfig", "TrackEvent"}, {"threw"}, {}) @@
    Group("track", {"TrackOffer"}, {}, {"eventQueue"}) @@
    \* ---- the event consumer ----
    Group("consumer", {"ConsumeItem"},
          {"item"}, {"eventQueue", "consumer"}) @@
    Group("consumer", {"ConsumerInterrupted"}, {}, {"consumer"}) @@
    \* ---- the test. Observe is no action: a look at rest, at any fields ----
    Group("test", {"OwnerClosesClient"}, {}, {"handlers", "closed"}) @@
    Group("test", {"Observe"}, {}, {})

\* The one argument that a record may have or not: see MatchInitialize.
Optional(event) == IF event = "InterruptInitialize" THEN {"valid"} ELSE {}

\* What a look can show: see ValidatePostState. A record may show more of it
\* than Schema asks for.
StateFields ==
    {"stateRef", "lifecycle", "notificationHandle", "initLatchRef",
     "initialRevisionRef", "watchdogRef", "watchdogShut", "handlers",
     "projectConfig", "optimizelyConfig", "configLatch", "eventQueue",
     "consumer", "overdue", "sdkState", "latchOpen", "latchClosed", "closed"}

Fits(who, tid) ==
    CASE who = "init"  -> tid \in InitCall
      [] who = "down"  -> tid \in DownCall
      [] who = "eval"  -> tid \in Evaluator
      [] who = "track" -> tid \in Tracker
      [] who \in {"poller", "watchdog", "consumer"} -> tid = who
      [] OTHER -> TRUE

-----------------------------------------------------------------------------
(* The trace by threads *)

Threads == LET log == TraceLog IN {log[n].tid : n \in DOMAIN log}

\* The records of each thread, in the order it made them.
traces == LET log == TraceLog IN
          [t \in Threads |-> SelectSeq(log, LAMBDA r : r.tid = t)]

FieldsOf(r, part) == IF part \in DOMAIN r THEN DOMAIN r[part] ELSE {}
HasLook(r) == FieldsOf(r, "state") # {}
LastTime(r) == IF HasLook(r) THEN r.read ELSE r.end

Unknown == LET log == TraceLog IN
           {log[n].event : n \in DOMAIN log} \ DOMAIN Schema
Malformed ==
    LET log == TraceLog
        WellFormed(r) ==
            LET needed == Schema[r.event]
                args   == FieldsOf(r, "args")
                state  == FieldsOf(r, "state")
            IN /\ Fits(needed.who, r.tid)
               /\ needed.args \subseteq args
               /\ args \subseteq needed.args \cup Optional(r.event)
               /\ needed.state \subseteq state
               /\ state \subseteq StateFields
               /\ HasLook(r) => "read" \in DOMAIN r
    IN {log[n] : n \in {m \in DOMAIN log : ~WellFormed(log[m])}}
\* The times of a thread never go back.
Disordered ==
    {t \in Threads :
        \E n \in DOMAIN traces[t] :
            \/ traces[t][n].start > traces[t][n].end
            \/ traces[t][n].end > LastTime(traces[t][n])
            \/ n > 1 /\ LastTime(traces[t][n - 1]) > traces[t][n].end}

Refuse(why, what) == PrintT(<<"TRACE REFUSED:", why, what>>) /\ FALSE

ASSUME TraceLog # <<>> \/ Refuse("no records", JsonFile)
ASSUME Unknown = {} \/ Refuse("events without an action", Unknown)
ASSUME Malformed = {} \/ Refuse("wrong thread or wrong fields", Malformed)
ASSUME Disordered = {} \/ Refuse("times go back on threads", Disordered)
\* TraceMatched reads a register of the one worker, and TLC's queue.
ASSUME TLCGet("config").worker = 1 \/ Refuse("more than one worker", "")

-----------------------------------------------------------------------------

VARIABLES
    pc,    \* each thread's next record
    due,   \* the threads whose record has taken its step and has not shown
           \* its state yet
    l      \* one more than the number of records consumed

traceVars == <<pc, due, l>>

Logline(t) == traces[t][pc[t]]

ThreadsWithEvents == {t \in Threads : pc[t] <= Len(traces[t])}

\* The interval of what a thread does next: the step, or the look after it.
From(t) == IF t \in due THEN Logline(t).end ELSE Logline(t).start
Until(t) == IF t \in due THEN Logline(t).read ELSE Logline(t).end

\* The threads that may go on: nobody else's next step or look was over before
\* theirs began.
ViablePIDs == {t \in ThreadsWithEvents :
                  ~ \E u \in ThreadsWithEvents \ {t} : Until(u) < From(t)}

-----------------------------------------------------------------------------
(* The step of a record: the action of base with its name, and args against
   what the action reads. *)

IsRegistered(h) == \E n \in DOMAIN handlers : handlers[n] = h

MatchInitialize(i, r) ==
    LET a == r.args IN
    CASE r.event = "SdkInitialize"             -> SdkInitialize(i)
      [] r.event = "InitializeCasFresh"        ->
            InitializeCasFresh(i) /\ a.won = (lifecycle = "Fresh")
      [] r.event = "InitializeReadLifecycle"   ->
            InitializeReadLifecycle(i) /\ a.saw = lifecycle
      [] r.event = "InitializeCasShutDown"     ->
            InitializeCasShutDown(i) /\ a.won = (lifecycle = "ShutDown")
      [] r.event = "InitializeCasFailed"       ->
            InitializeCasFailed(i) /\ a.won = (lifecycle = "Failed")
      [] r.event = "InitializeNewLatch"        -> InitializeNewLatch(i)
      [] r.event = "InitializeReadLatch"       ->
            InitializeReadLatch(i) /\ a.latch = initLatchRef
      [] r.event = "InitializeClearRevision"   -> InitializeClearRevision(i)
      [] r.event = "InitializeAddHandlerLock"  -> InitializeAddHandlerLock(i)
      [] r.event = "InitializeAddHandlerPut"   -> InitializeAddHandlerPut(i)
      [] r.event = "InitializeStoreHandle"     -> InitializeStoreHandle(i)
      [] r.event = "InitializeCheckRegistered" ->
            InitializeCheckRegistered(i) /\ a.saw = lifecycle
      [] r.event = "InitializeCheckDatafile"   ->
            InitializeCheckDatafile(i) /\ a.saw = projectConfig
      [] r.event = "InitializeCallIsValid"     ->
            InitializeCallIsValid(i) /\ a.threw = ClientClosed
      [] r.event = "InitializeIsValidAnswer"   ->
            InitializeIsValidAnswer(i) /\ a.valid = (projectConfig # NoRev)
      [] r.event = "SdkBlockingTimeout"        -> SdkBlockingTimeout(i)
      [] r.event = "InitializeOpenLatch"       ->
            InitializeOpenLatch(i) /\ a.latch = iLatch[i]
      [] r.event = "InitializeAwaitReleased"   -> InitializeAwaitReleased(i)
      [] r.event = "InitializeAwaitTimeout"    -> InitializeAwaitTimeout(i)
      \* It has `valid` when the interrupt hit isValid, not the wait at P:176.
      [] r.event = "InterruptInitialize"       ->
            /\ InterruptInitialize(i)
            /\ IF "valid" \in FieldsOf(r, "args")
               THEN ipc[i] # "await" /\ a.valid = (projectConfig # NoRev)
               ELSE ipc[i] = "await"
      [] r.event = "InitializeCheckWaited"     ->
            InitializeCheckWaited(i) /\ a.saw = lifecycle
      [] r.event = "InitializeReadRevision"    ->
            InitializeReadRevision(i) /\ a.revision = CurrentRevision
      [] r.event = "InitializeStoreRevision"   -> InitializeStoreRevision(i)
      [] r.event = "InitializeStoreReady"      -> InitializeStoreReady(i)
      [] r.event = "InitializeCheckReady"      ->
            InitializeCheckReady(i) /\ a.saw = lifecycle
      [] r.event = "InitializeUndoReady"       -> InitializeUndoReady(i)
      [] r.event = "InitializeResetClock"      -> InitializeResetClock(i)
      [] r.event = "StartWatchdogPublish"      ->
            StartWatchdogPublish(i) /\ a.won = ~watchdogRef
      [] r.event = "StartWatchdogSchedule"     ->
            StartWatchdogSchedule(i) /\ a.threw = (watchdog = "shut")
      [] r.event = "InitializeCheckWatchdog"   ->
            InitializeCheckWatchdog(i) /\ a.saw = lifecycle
      [] r.event = "InitializeStopWatchdogTake" ->
            InitializeStopWatchdogTake(i) /\ a.had = watchdogRef
      [] r.event = "InitializeStopWatchdogShut" ->
            InitializeStopWatchdogShut(i)
      [] r.event = "AbortForShutdownTakeHandle" ->
            AbortForShutdownTakeHandle(i) /\ a.took = notificationHandle
      [] r.event = "AbortForShutdownRemove"    ->
            AbortForShutdownRemove(i) /\ a.removed = IsRegistered(iTaken[i])
      [] r.event = "AbortForShutdownStoreState" ->
            AbortForShutdownStoreState(i)
      [] r.event = "FailInitializeStopWatchdogTake" ->
            FailInitializeStopWatchdogTake(i) /\ a.had = watchdogRef
      [] r.event = "FailInitializeStopWatchdogShut" ->
            FailInitializeStopWatchdogShut(i)
      [] r.event = "FailInitializeTakeHandle"  ->
            FailInitializeTakeHandle(i) /\ a.took = notificationHandle
      [] r.event = "FailInitializeRemove"      ->
            FailInitializeRemove(i) /\ a.removed = IsRegistered(iTaken[i])
      [] r.event = "FailInitializeStoreError"  -> FailInitializeStoreError(i)
      [] r.event = "FailInitializeCasFailed"   ->
            /\ FailInitializeCasFailed(i)
            /\ a.won = (lifecycle = "Initialized")
      [] r.event = "FailInitializeStoreNotReady" ->
            FailInitializeStoreNotReady(i)
      [] r.event = "SdkInitializeReturned"     -> SdkInitializeReturned(i)
      [] r.event = "SdkInitializeThrew"        ->
            SdkInitializeThrew(i) /\ a.outcome = iResult[i]

MatchShutdown(d, r) ==
    LET a == r.args IN
    CASE r.event = "ShutdownStoreLifecycle"   -> ShutdownStoreLifecycle(d)
      [] r.event = "ShutdownReadLatch"        ->
            ShutdownReadLatch(d) /\ a.latch = initLatchRef
      [] r.event = "ShutdownOpenLatch"        ->
            ShutdownOpenLatch(d) /\ a.latch = dLatch[d]
      [] r.event = "ShutdownStopWatchdogTake" ->
            ShutdownStopWatchdogTake(d) /\ a.had = watchdogRef
      [] r.event = "ShutdownStopWatchdogShut" -> ShutdownStopWatchdogShut(d)
      [] r.event = "ShutdownTakeHandle"       ->
            ShutdownTakeHandle(d) /\ a.took = notificationHandle
      [] r.event = "ShutdownRemove"           ->
            ShutdownRemove(d) /\ a.removed = IsRegistered(dTaken[d])
      [] r.event = "CloseEventProcessorPutStop" ->
            CloseEventProcessorPutStop(d)
      [] r.event = "CloseEventProcessorStopped" ->
            CloseEventProcessorStopped(d)
      [] r.event = "CloseEventProcessorTimeout" ->
            CloseEventProcessorTimeout(d)
      [] r.event = "CloseEventHandler"        -> CloseEventHandler(d)
      [] r.event = "CloseConfigManager"       -> CloseConfigManager(d)
      [] r.event = "CloseClearListeners"      -> CloseClearListeners(d)
      [] r.event = "CloseEventExecutor"       -> CloseEventExecutor(d)
      [] r.event = "CloseCmabClient"          -> CloseCmabClient(d)
      [] r.event = "ShutdownStoreState"       -> ShutdownStoreState(d)

\* The request carries the Last-Modified that the poll before stored
\* (HttpProjectConfigManager:178-180), so it shows rejectedStored.
MatchPoller(r) ==
    LET a == r.args IN
    CASE r.event = "ExecuteUsable"       ->
            ExecuteUsable(a.revision) /\ a.rejectedStored = rejectedStored
      [] r.event = "ExecuteNotModified"  ->
            ExecuteNotModified /\ a.rejectedStored = rejectedStored
      [] r.event = "ExecuteUnusable"     ->
            ExecuteUnusable(a.stored) /\ a.rejectedStored = rejectedStored
      [] r.event = "ExecuteFailed"       ->
            ExecuteFailed /\ a.rejectedStored = rejectedStored
      [] r.event = "PollAborted"         -> PollAborted
      [] r.event = "SetConfigProject"    -> SetConfigProject
      [] r.event = "SetConfigOptimizely" -> SetConfigOptimizely
      [] r.event = "SendBegin"           -> SendBegin /\ a.next = pHandler'
      [] r.event = "HandlerOpenLatch"    ->
            /\ HandlerOpenLatch
            /\ a.handler = pHandler
            /\ a.latch = iLatch[pHandler]
      [] r.event = "HandlerReadCaptured" ->
            HandlerReadCaptured /\ a.captured = initialRevisionRef
      [] r.event = "HandlerReadCurrent"  ->
            HandlerReadCurrent /\ a.current = CurrentRevision
      [] r.event = "HandlerEmit"         -> HandlerEmit
      [] r.event = "SendNext"            -> SendNext /\ a.next = pHandler'

MatchTick(r) ==
    LET a == r.args IN
    CASE r.event = "TickReadLifecycle" -> TickReadLifecycle
      [] r.event = "TickReadClock"     -> TickReadClock /\ a.overdue = overdue
      [] r.event = "TickCasStale"      ->
            TickCasStale /\ a.won = (stateRef = "READY")
      [] r.event = "TickCheckStale"    -> TickCheckStale /\ a.saw = lifecycle
      [] r.event = "TickEmitStale"     -> TickEmitStale
      [] r.event = "TickUndoStale"     ->
            TickUndoStale /\ a.won = (stateRef = "STALE")
      [] r.event = "TickCasReady"      ->
            TickCasReady /\ a.won = (stateRef = "STALE")
      [] r.event = "TickCheckReady"    -> TickCheckReady /\ a.saw = lifecycle
      [] r.event = "TickEmitReady"     -> TickEmitReady
      [] r.event = "TickUndoReady"     ->
            TickUndoReady /\ a.won = (stateRef = "READY")

MatchDecide(e, r) ==
    LET a == r.args IN
    CASE r.event = "DecideReadState"  -> DecideReadState(e) /\ a.saw = stateRef
      [] r.event = "DecideIsValid"    ->
            DecideIsValid(e) /\ a.valid = (epc'[e] = "decide")
      [] r.event = "DecideDecide"     ->
            DecideDecide(e) /\ a.outcome = eResult'[e]
      [] r.event = "DecideImpression" -> DecideImpression(e)

MatchTrack(t, r) ==
    LET a == r.args IN
    CASE r.event = "TrackReadState"  -> TrackReadState(t) /\ a.saw = stateRef
      [] r.event = "TrackReadConfig" ->
            TrackReadConfig(t) /\ a.threw = ClientClosed
      [] r.event = "TrackEvent"      -> TrackEvent(t) /\ a.threw = ClientClosed
      [] r.event = "TrackOffer"      -> TrackOffer(t)

MatchEvent(t, logline) ==
    LET who == Schema[logline.event].who IN
    CASE who = "init"     -> MatchInitialize(t, logline)
      [] who = "down"     -> MatchShutdown(t, logline)
      [] who = "poller"   -> MatchPoller(logline)
      [] who = "watchdog" -> MatchTick(logline)
      [] who = "eval"     -> MatchDecide(t, logline)
      [] who = "track"    -> MatchTrack(t, logline)
      [] logline.event = "Deliver" ->
            \E ev \in BagToSet(pool) : /\ ev.type = logline.args.type
                                       /\ ev.reg = logline.args.reg
                                       /\ Deliver(ev)
      [] logline.event = "ConsumeItem" ->
            ConsumeItem /\ logline.args.item = Head(eventQueue)
      [] logline.event = "ConsumerInterrupted" -> ConsumerInterrupted
      [] logline.event = "OwnerClosesClient"   -> OwnerClosesClient
      [] logline.event = "Observe"             -> UNCHANGED vars

-----------------------------------------------------------------------------
(* The look after a step: what the code shows of the variable it wrote *)

Elements(seq) == {seq[n] : n \in DOMAIN seq}

\* The registration whose copy of the state a record shows.
RegistrationOf(t, r) ==
    CASE Schema[r.event].who = "init" -> t
      [] r.event = "Deliver"          -> r.args.reg
      [] OTHER                        -> sdkCall

\* base has the copy of the latest registration only. The library can set it
\* back to NOT_READY once a shutdown() has returned (ProviderStateAccess.scala:
\* 53, FeatureProviderStateManager:47-51). base leaves this out, because
\* nothing in it reads the copy of a registration that is over.
SdkStateIs(shown) ==
    \/ shown = sdkState
    \/ shown = "NOT_READY" /\ ShutdownReturned(iCycle[sdkCall])

ValidatePostState(t, r) ==
    \A field \in DOMAIN r.state :
        LET shown == r.state[field] IN
        CASE field = "stateRef"           -> shown = stateRef
          [] field = "lifecycle"          -> shown = lifecycle
          [] field = "notificationHandle" -> shown = notificationHandle
          [] field = "initLatchRef"       -> shown = initLatchRef
          [] field = "initialRevisionRef" -> shown = initialRevisionRef
          [] field = "watchdogRef"        -> shown = watchdogRef
          [] field = "watchdogShut"       -> shown = (watchdog = "shut")
          [] field = "handlers"           -> shown = handlers
          [] field = "projectConfig"      -> shown = projectConfig
          [] field = "optimizelyConfig"   -> shown = optimizelyConfig
          [] field = "configLatch"        -> shown = configLatch
          [] field = "eventQueue"         -> shown = eventQueue
          [] field = "consumer"           -> shown = consumer
          [] field = "overdue"            -> shown = overdue
          [] field = "sdkState"           ->
                RegistrationOf(t, r) = sdkCall => SdkStateIs(shown)
          \* Latches and parts never go back, so each list has those that were
          \* seen open, and closed.
          [] field = "latchOpen"   -> Elements(shown) \subseteq latchOpen
          [] field = "latchClosed" -> Elements(shown) \cap latchOpen = {}
          [] field = "closed"      -> Elements(shown) \subseteq closed

-----------------------------------------------------------------------------

\* Registers of the worker: the most records that any behaviour has consumed,
\* what the threads would have done next there, and whether that was printed.
ASSUME TLCSet(0, 0) /\ TLCSet(1, {}) /\ TLCSet(2, FALSE)

Remember ==
    IF TLCGet(0) < l' - 1
    THEN /\ TLCSet(0, l' - 1)
         /\ TLCSet(1, {<<t, Logline(t).event>> : t \in ViablePIDs}')
    ELSE TRUE

Consume(t) == /\ pc' = [pc EXCEPT ![t] = @ + 1]
              /\ l' = l + 1

TakeStep(t) ==
    /\ t \notin due
    /\ \E logline \in {Logline(t)} :
          /\ MatchEvent(t, logline)
          /\ IF HasLook(logline)
             THEN due' = due \cup {t} /\ UNCHANGED <<pc, l>>
             ELSE Consume(t) /\ UNCHANGED due
    /\ Remember

ShowState(t) ==
    /\ t \in due
    /\ ValidatePostState(t, Logline(t))
    /\ due' = due \ {t}
    /\ Consume(t)
    /\ UNCHANGED vars
    /\ Remember

\* staleAfter passes just before the tick that finds it over (P:308): nothing
\* else looks at the clock. If the recorded success is later than the last
\* usable answer, its deadline is the second of two such steps.
SilentDeadlinePasses ==
    /\ "watchdog" \in ThreadsWithEvents \ due
    /\ Logline("watchdog").event = "TickReadClock"
    /\ Logline("watchdog").args.overdue
    /\ DeadlinePasses
    /\ UNCHANGED traceVars

TraceInit == /\ Init
             /\ pc = [t \in Threads |-> 1]
             /\ due = {}
             /\ l = 1

TraceNext ==
    \/ \E t \in ViablePIDs : TakeStep(t) \/ ShowState(t)
    \/ SilentDeadlinePasses
    \/ ThreadsWithEvents = {} /\ UNCHANGED <<vars, traceVars>>

TraceSpec == TraceInit /\ [][TraceNext]_<<vars, traceVars>>

-----------------------------------------------------------------------------

Rejected ==
    /\ TLCGet(2) \/ /\ PrintT(<<"TRACE REJECTED: records consumed", TLCGet(0),
                                "of", Len(TraceLog), "- next", TLCGet(1)>>)
                    /\ TLCSet(2, TRUE)
    /\ FALSE

\* Some behaviour consumes the whole trace. An order of overlapping records
\* that did not happen ends early, by design, so <>(ThreadsWithEvents = {})
\* would reject every trace in which the order matters. This property fails in
\* one place only: in the last state of the search, when none is left in TLC's
\* queue and no behaviour has got to the end. It is nested so that TLC checks
\* it after the successors of a state are known, and not as an invariant.
TraceMatched ==
    [](ThreadsWithEvents # {} =>
          [](TLCGet(0) = Len(TraceLog) \/ TLCGet("queue") > 0 \/ Rejected))

=============================================================================
