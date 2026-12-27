-------------------------------- MODULE base --------------------------------
(***************************************************************************)
(* The multi-provider chain of zio-openfeature, commit eefde76b, with the  *)
(* OpenFeature Java SDK 1.23.0 and JDK 21.                                 *)
(*                                                                         *)
(* Category B (concurrent): one JVM object whose state is shared by the    *)
(* initializing thread, the SDK's initialization pool, the owner's threads,*)
(* one thread per member being shut down, the members' event threads, the  *)
(* chain's own event threads and the callers of evaluations.               *)
(*                                                                         *)
(* References.  A plain ":115" is a line of                                *)
(*   core/src/main/scala/zio/openfeature/internal/                         *)
(*     LongAwareMultiProvider.scala                                        *)
(* The other files are named:                                              *)
(*   EventProviderAccess.scala   core/src/main/scala/dev/openfeature/sdk/  *)
(*   MultiProvider.java, EventProvider.java, FirstMatchStrategy.java, ...  *)
(*                               the SDK's 1.23.0 sources                  *)
(*   AbstractExecutorService.java, FutureTask.java      JDK 21             *)
(* "D-n" is a row of the defect ledger in modeling-brief.md, Sec. 6.2.     *)
(*                                                                         *)
(* Granularity.  An action is one atomic step of the code: one             *)
(* compare-and-set, one read or write of a shared reference, one           *)
(* synchronized block.  The blocks on `lock` (:83-86, :115-118, :130-133,  *)
(* :139, :155, :166-177) never nest and call nothing that blocks, so each  *)
(* is one action and the lock itself needs no variable.                    *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    Listing,        \* positions in the chain's member list, 1..N (:61-62)
    MemberAt,       \* the instance at each position, named by the first position that holds it
    EventMember,    \* instances that extend EventProvider; the others send no events
    HeldElsewhere,  \* instances whose event channel something else holds at the start (:91-93)
    AttachThrows,   \* instances whose attach() throws something other than IllegalStateException
    Hangs,          \* instances whose shutdown() never returns
    NeedsInterrupt, \* instances whose shutdown() ends only once its thread is interrupted
    PoolSize,       \* threads of the SDK's initialization pool: min(processors, N) (MultiProvider.java:48, :141)
    Owner,          \* the owner's threads that call shutdown()
    OwnerWaits,     \* TRUE: the owner initializes again only after its own shutdown() calls have returned
    MemberAwaits,   \* TRUE: a member sends its next event once the chain's callback for the last one has ended
    Kinds,          \* the event kinds members send, a subset of EventKind
    Eval,           \* evaluations of a long flag
    ThreadOf,       \* the caller's thread of each evaluation
    DirectEval,     \* evaluations that call the provider directly, without an SDK client
    Strategy        \* "firstMatch" or "firstSuccessful"

N == Cardinality(Listing)

\* The distinct instances.  Each is named by its first listing, so their numeric order is the order of `groups`
\* (:226-229).
Member == {MemberAt[i] : i \in Listing}

ListingsOf(m) == {i \in Listing : MemberAt[i] = m}

\* The initializing thread calls shutdown() itself when a member fails (MultiProvider.java:159-166).
Own    == "own"
Caller == {Own} \cup Owner

EvalThread == {ThreadOf[e] : e \in Eval}

\* ProviderState.
Status == {"READY", "STALE", "ERROR", "NOT_READY", "FATAL"}

\* What a member can send.  "FATAL" is a PROVIDER_ERROR whose details carry the code PROVIDER_FATAL (:163), "CONFIG" a
\* PROVIDER_CONFIGURATION_CHANGED (:154).
EventKind == {"READY", "STALE", "ERROR", "FATAL", "CONFIG"}

\* What a member's getter can do: a value, the code FLAG_NOT_FOUND, a thrown FlagNotFoundError, another error code,
\* another exception.
Answer == {"value", "notFound", "notFoundThrown", "error", "thrown"}

\* The holder of a member's event channel, when it is not a position of this chain.
Free  == 0
Other == N + 1

None == "none"

ASSUME ListingIsAPrefix == Listing = 1..N /\ N >= 1
ASSUME MembersNamedByFirstListing ==
    \A i \in Listing : MemberAt[i] \in Listing /\ MemberAt[i] <= i /\ MemberAt[MemberAt[i]] = MemberAt[i]
ASSUME MemberSets ==
    /\ EventMember \subseteq Member
    /\ HeldElsewhere \subseteq EventMember
    /\ AttachThrows \subseteq EventMember
    /\ Hangs \subseteq Member
    /\ NeedsInterrupt \subseteq Member
ASSUME PoolSize \in Nat /\ PoolSize >= 1
ASSUME Own \notin Owner
ASSUME OwnerWaits \in BOOLEAN /\ MemberAwaits \in BOOLEAN
ASSUME Kinds \subseteq EventKind
ASSUME DirectEval \subseteq Eval
ASSUME Strategy \in {"firstMatch", "firstSuccessful"}

\* Ready-made values for MemberAt, which a configuration file cannot write out: `MemberAt <- Distinct`.
Distinct      == [i \in Listing |-> i]
FirstTwice    == [i \in Listing |-> IF i = 2 THEN 1 ELSE i]      \* 1,1,3
FirstAndLast  == [i \in Listing |-> IF i = N THEN 1 ELSE i]      \* 1,2,1
OwnThreads    == [e \in Eval |-> e]                              \* every evaluation on a thread of its own
OneThread     == [e \in Eval |-> "caller"]                       \* all on one thread, so they can only nest

----------------------------------------------------------------------------
VARIABLES
    \* The chain's own fields.
    shutDown,       \* :75, the once-per-initialization flag
    running,        \* :73, initialized and not shut down
    childStates,    \* :71, the members' statuses by position
    chainState,     \* :72, what getState answers (:139)
    attachedTo,     \* :74, positions whose channel the chain recorded as its own

    \* The members' event channels: one reference in each member (EventProvider.java:48).
    channel,        \* the position that holds it, Free, or Other

    \* The initializing thread (:81-119 and MultiProvider.java:130-172).
    initPc,
    initAt,         \* the position its loop has reached
    attachedNow,    \* :87, positions this call has attached
    initOut,        \* how the current cycle's call ended: "none" while it has not

    \* The SDK's initialization pool.
    task,           \* one task per position while the pool runs
    orphans,        \* cancelled calls that had already started: nothing waits for them

    \* The calls to shutdown() (:128-136, :224-260), one program counter per caller.
    shutPc,
    shutAt,         \* the position the detach pass has reached (:134)
    shutCycle,      \* the cycle in which the call was made
    thr,            \* per caller and instance, the thread that shuts the instance down
    failed,         \* positions whose shutdown() threw (`failures`, :233)
    interrupted,    \* :247

    \* The members.
    begun,          \* instances whose initialize() has been entered at least once
    up,             \* instances whose last lifecycle call to end was initialize()
    sent,           \* how many events each instance has sent; numbers its events

    \* Events.  Members and chain each use a cached pool that keeps no order (EventProvider.java:27-28), so each queue
    \* is a set from which any element may be taken.
    memberQueue,    \* tasks on the members' emitters: the chain's callback has not run yet
    applying,       \* callbacks that have left `lock` and still have to re-emit (:178-181, :156)
    chainQueue,     \* tasks on the chain's emitter
    ownerStatus,    \* the status the owner has from what the chain told it

    \* Evaluations of a long flag.
    evalPc,
    evalMeta,       \* the client metadata and hints the evaluation runs with (:280-282), named by whose they are
    answers,        \* what the members answered so far
    result,
    captured,       \* :184, per thread
    stack,          \* per thread, the evaluations in progress, innermost first

    \* History, for the properties only.  No action of the chain depends on these, with one exception: the pool
    \* (NeedsPoolThread) tells its own cancelled calls from an earlier pool's by `cycle`.
    cycle,          \* number of calls to initialize so far
    overtaken,      \* a shutdown() called in this cycle has returned (see ShutAbsorbed for the one exception)
    shutCalled,     \* a shutdown() was called in this cycle
    shutEntered,    \* <<cycle, position>>: that position's shutdown() was entered, for a call of that cycle
    shutEnded,      \* <<cycle, instance>>: a shutdown() of the instance has ended, for a call of that cycle
    lastReported,   \* per instance, the status it last reported: READY when its initialize() returns, then its events
    refused,        \* instances found held by something else in this cycle's attach loop
    viol            \* names of the rules a step has broken

chainVars  == <<shutDown, running, childStates, chainState, attachedTo>>
initVars   == <<initPc, initAt, attachedNow, initOut>>
poolVars   == <<task, orphans>>
shutVars   == <<shutPc, shutAt, shutCycle, thr, failed, interrupted>>
memberVars == <<begun, up, sent>>
eventVars  == <<memberQueue, applying, chainQueue, ownerStatus>>
evalVars   == <<evalPc, evalMeta, answers, result, captured, stack>>
ghostVars  == <<cycle, overtaken, shutCalled, shutEntered, shutEnded, lastReported, refused, viol>>

vars == <<chainVars, channel, initVars, poolVars, shutVars, memberVars, eventVars, evalVars, ghostVars>>

----------------------------------------------------------------------------
(* Helpers *)

Min(S) == CHOOSE x \in S : \A y \in S : x <= y

\* aggregateOf, :316-319: the first of FATAL, NOT_READY, ERROR, STALE that some member has, READY otherwise.
Aggregate(states) ==
    LET Has(s) == \E i \in Listing : states[i] = s
    IN  CASE Has("FATAL")                                                      -> "FATAL"
          [] ~Has("FATAL") /\ Has("NOT_READY")                                 -> "NOT_READY"
          [] ~Has("FATAL") /\ ~Has("NOT_READY") /\ Has("ERROR")                -> "ERROR"
          [] ~Has("FATAL") /\ ~Has("NOT_READY") /\ ~Has("ERROR") /\ Has("STALE") -> "STALE"
          [] OTHER                                                             -> "READY"

\* eventFor, :322-327.
EventFor(state) ==
    CASE state = "READY"               -> "READY"
      [] state = "STALE"               -> "STALE"
      [] state \in {"ERROR", "FATAL"}  -> "ERROR"
      [] OTHER                         -> None

\* The status an event stands for, as the SDK reads it (FeatureProviderStateManager.java:54-66).
StatusOf(event, fatalCode, current) ==
    CASE event = "READY"                -> "READY"
      [] event = "STALE"                -> "STALE"
      [] event = "ERROR" /\ fatalCode   -> "FATAL"
      [] event = "ERROR" /\ ~fatalCode  -> "ERROR"
      [] OTHER                          -> current

\* Whether position j still needs a thread of the pool: not picked up yet, running, or cancelled but still running.  A
\* cancelled task that had not started takes none: its worker finds it cancelled and goes on (FutureTask.java:164-182).
NeedsPoolThread(j) == task[j] \in {"queued", "running"} \/ <<cycle, j>> \in orphans

\* A fixed pool runs its tasks in submission order (MultiProvider.java:141, :144-150).
PoolReaches(i) == Cardinality({j \in Listing : j < i /\ NeedsPoolThread(j)}) < PoolSize

\* The current cycle's initialize has done its final block (:115-118).
PastFinal == initPc = "return" \/ (initPc = "idle" /\ initOut = "ok")

NoThread == [st |-> None, at |-> 0]

\* Some member's shutdown() that the chain started is running.
MemberShuttingDown == \E c \in Caller, m \in Member : thr[c][m].st = "in"

\* A step of a shutdown() that was called before the latest initialize.
OldStep(c, name) == IF shutCycle[c] < cycle THEN {name} ELSE {}

Flag(condition, name) == IF condition THEN {name} ELSE {}

\* The rules `viol` records, by the invariant that reads them.
OldShutdownSteps ==
    {"OldShutFlag", "OldShutClear", "OldShutUnrecord", "OldShutDetach", "OldShutStart", "OldMemberShutEnter",
     "OldMemberShutEnd"}
Rules ==
    {"ReemitAfterShutdown", "DeliverAfterShutdown", "InitAfterShutdown", "ShutTwice", "EarlyReturn", "CrossCycleEvent"}
        \cup OldShutdownSteps

----------------------------------------------------------------------------
(* initialize, :81-119, on the initializing thread.  One call at a time: the SDK keeps one state manager per          *)
(* registration (FeatureProviderStateManager.java:25-28) and the library refuses a second call while one runs.        *)

\* The owner's call reaches the chain.  Kept apart from InitReset: whatever runs in between is wiped out by the reset,
\* or meets the flag the previous cycle left set (D-4).
InitCall ==
    /\ initPc = "idle"
    /\ OwnerWaits => \A o \in Owner : shutPc[o] = "idle"
    /\ initPc' = "called"
    /\ initOut' = None
    /\ cycle' = cycle + 1
    /\ overtaken' = FALSE
    /\ shutCalled' = FALSE
    /\ refused' = {}
    \* Forget the earlier cycles whose shutdown calls have all returned: nothing can be compared with them any more.
    /\ LET live == {shutCycle[c] : c \in {d \in Caller : shutPc[d] /= "idle"}}
       IN  /\ shutEntered' = {p \in shutEntered : p[1] \in live}
           /\ shutEnded'   = {p \in shutEnded : p[1] \in live}
    /\ UNCHANGED <<chainVars, channel, initAt, attachedNow, poolVars, shutVars, memberVars, eventVars, evalVars,
                   lastReported, viol>>

\* :82
InitReset ==
    /\ initPc = "called"
    /\ shutDown' = FALSE
    /\ initPc' = "clear"
    /\ UNCHANGED <<running, childStates, chainState, attachedTo, channel, initAt, attachedNow, initOut, poolVars,
                   shutVars, memberVars, eventVars, evalVars, ghostVars>>

\* :83-86, one block on `lock`; then :87.
InitClear ==
    /\ initPc = "clear"
    /\ running' = FALSE
    /\ childStates' = [i \in Listing |-> "NOT_READY"]     \* setAll, :142-145
    /\ chainState' = "NOT_READY"
    /\ attachedNow' = {}
    /\ initPc' = "attach"
    /\ initAt' = 1
    /\ UNCHANGED <<shutDown, attachedTo, channel, initOut, poolVars, shutVars, memberVars, eventVars, evalVars,
                   ghostVars>>

\* The attach loop, :89-104, goes on with the next position or ends.
NextAttach(i) ==
    IF i < N THEN initPc' = "attach" /\ initAt' = i + 1
             ELSE initPc' = "start"  /\ initAt' = 0

\* :90, already recorded (initialized again without a shutdown): the member keeps its attachment.
InitKeep ==
    /\ initPc = "attach"
    /\ attachedTo[initAt]
    /\ NextAttach(initAt)
    /\ UNCHANGED <<chainVars, channel, attachedNow, initOut, poolVars, shutVars, memberVars, eventVars, evalVars,
                   ghostVars>>

\* :90 and :94-97.  The read at :90 and the attach at :96 are one action: only this thread ever sets a flag of
\* attachedTo, so a FALSE it reads stays FALSE until it attaches.
InitAttach ==
    /\ initPc = "attach"
    /\ LET i == initAt
           m == MemberAt[i]
       IN  /\ ~attachedTo[i]
           /\ m \notin AttachThrows
           /\ \/ /\ m \in EventMember
                 /\ channel[m] = Free                                   \* EventProvider.java:61, null -> this chain
                 /\ channel' = [channel EXCEPT ![m] = i]
              \/ /\ m \notin EventMember                                \* EventProviderAccess.scala:38, a no-op that
                 /\ UNCHANGED channel                                   \* returns normally and is recorded as well
    /\ initPc' = "record"
    /\ UNCHANGED <<chainVars, initAt, attachedNow, initOut, poolVars, shutVars, memberVars, eventVars, evalVars,
                   ghostVars>>

\* :98, the channel is held (EventProvider.java:61-62): the position counts as a member that sends no events.
InitAttachHeld ==
    /\ initPc = "attach"
    /\ LET i == initAt
           m == MemberAt[i]
       IN  /\ ~attachedTo[i]
           /\ m \in EventMember \ AttachThrows
           /\ channel[m] /= Free
           /\ refused' = IF channel[m] = Other THEN refused \cup {m} ELSE refused
           /\ NextAttach(i)
    /\ UNCHANGED <<chainVars, channel, attachedNow, initOut, poolVars, shutVars, memberVars, eventVars, evalVars,
                   cycle, overtaken, shutCalled, shutEntered, shutEnded, lastReported, viol>>

\* :105-109, attach throws something else: release what this call attached, then rethrow.  The SDK's initialize was
\* not reached, so nothing calls shutdown().
InitAttachThrow ==
    /\ initPc = "attach"
    /\ ~attachedTo[initAt]
    /\ MemberAt[initAt] \in AttachThrows
    /\ initPc' = IF attachedNow = {} THEN "throw" ELSE "undo"
    /\ initAt' = IF attachedNow = {} THEN 0 ELSE Min(attachedNow)
    /\ UNCHANGED <<chainVars, channel, attachedNow, initOut, poolVars, shutVars, memberVars, eventVars, evalVars,
                   ghostVars>>

\* :99-102.  Until this step the detach pass of a shutdown() does not see the channel just taken (D-5).
InitRecord ==
    /\ initPc = "record"
    /\ attachedTo' = [attachedTo EXCEPT ![initAt] = TRUE]
    /\ attachedNow' = attachedNow \cup {initAt}
    /\ NextAttach(initAt)
    /\ UNCHANGED <<shutDown, running, childStates, chainState, channel, initOut, poolVars, shutVars, memberVars,
                   eventVars, evalVars, ghostVars>>

\* `attachedNow.foreach(detach)`, :107, goes on with the next position or ends.
NextUndo(i) ==
    LET rest == {j \in attachedNow : j > i}
    IN  IF rest = {} THEN initPc' = "throw" /\ initAt' = 0
                     ELSE initPc' = "undo"  /\ initAt' = Min(rest)

\* detach, :147-148, first half: the compare-and-set.
InitUndoUnrecord ==
    /\ initPc = "undo"
    /\ attachedTo[initAt]
    /\ attachedTo' = [attachedTo EXCEPT ![initAt] = FALSE]
    /\ initPc' = "undoDetach"
    /\ UNCHANGED <<shutDown, running, childStates, chainState, channel, initAt, attachedNow, initOut, poolVars,
                   shutVars, memberVars, eventVars, evalVars, ghostVars>>

\* The same compare-and-set finding that a shutdown() was faster: nothing to release.
InitUndoSkip ==
    /\ initPc = "undo"
    /\ ~attachedTo[initAt]
    /\ NextUndo(initAt)
    /\ UNCHANGED <<chainVars, channel, attachedNow, initOut, poolVars, shutVars, memberVars, eventVars, evalVars,
                   ghostVars>>

\* detach, second half: EventProviderAccess.scala:45-48, EventProvider.java:69-71, unconditional.
InitUndoDetach ==
    /\ initPc = "undoDetach"
    /\ LET m == MemberAt[initAt]
       IN  channel' = IF m \in EventMember THEN [channel EXCEPT ![m] = Free] ELSE channel
    /\ NextUndo(initAt)
    /\ UNCHANGED <<chainVars, attachedNow, initOut, poolVars, shutVars, memberVars, eventVars, evalVars, ghostVars>>

\* :111, MultiProvider.java:141-154: one task per position, submitted in list order.  One action, because a task not
\* yet submitted and one not yet started look the same to everything else.
InitPoolStart ==
    /\ initPc = "start"
    /\ task' = [i \in Listing |-> "queued"]
    /\ initPc' = "await"
    /\ UNCHANGED <<chainVars, channel, initAt, attachedNow, initOut, orphans, shutVars, memberVars, eventVars,
                   evalVars, ghostVars>>

\* invokeAll has waited for every task (AbstractExecutorService.java:249-256) and none threw
\* (MultiProvider.java:154-158): the SDK's initialize returns to :115.
InitAllDone ==
    /\ initPc = "await"
    /\ \A i \in Listing : task[i] = "ok"
    /\ task' = [i \in Listing |-> None]
    /\ initPc' = "final"
    /\ UNCHANGED <<chainVars, channel, initAt, attachedNow, initOut, orphans, shutVars, memberVars, eventVars,
                   evalVars, ghostVars>>

\* The initializing thread calls the chain's shutdown() (MultiProvider.java:159-162), which starts at :129.
OwnShutdownCall ==
    /\ initPc' = "ownShut"
    /\ initAt' = 0
    /\ shutPc' = [shutPc EXCEPT ![Own] = "flag"]
    /\ shutCycle' = [shutCycle EXCEPT ![Own] = cycle]
    /\ shutCalled' = TRUE
    /\ task' = [i \in Listing |-> None]

\* The same wait, but a member's initialize() threw.  invokeAll waited for the others too, so no task runs any more.
InitSomeFailed ==
    /\ initPc = "await"
    /\ \A i \in Listing : task[i] \in {"ok", "failed"}
    /\ \E i \in Listing : task[i] = "failed"
    /\ OwnShutdownCall
    /\ UNCHANGED <<chainVars, channel, attachedNow, initOut, orphans, shutAt, thr, failed, interrupted, memberVars,
                   eventVars, evalVars, cycle, overtaken, shutEntered, shutEnded, lastReported, refused, viol>>

\* The initializing thread is interrupted while a task is still open: invokeAll stops waiting and cancels the tasks
\* (AbstractExecutorService.java:251-252, :257-259).  The SDK does this 3 s after api.shutdown().
InitInterrupted ==
    /\ initPc = "await"
    /\ \E i \in Listing : task[i] \in {"queued", "running"}
    /\ initPc' = "cancel"
    /\ initAt' = 1
    /\ UNCHANGED <<chainVars, channel, attachedNow, initOut, poolVars, shutVars, memberVars, eventVars, evalVars,
                   ghostVars>>

\* cancelAll, AbstractExecutorService.java:311-314: one future after the other, waiting for none.  A task that had not
\* started never will; one that runs is only interrupted, and its member may go on (FutureTask.java:164-182).
InitCancel ==
    /\ initPc = "cancel"
    /\ orphans' = IF task[initAt] = "running" THEN orphans \cup {<<cycle, initAt>>} ELSE orphans
    /\ IF initAt < N
       THEN /\ task' = [task EXCEPT ![initAt] = IF @ \in {"queued", "running"} THEN "cancelled" ELSE @]
            /\ initAt' = initAt + 1
            /\ UNCHANGED <<initPc, shutPc, shutCycle, shutCalled>>
       ELSE OwnShutdownCall                             \* `throw t`, then MultiProvider.java:159-162
    /\ UNCHANGED <<chainVars, channel, attachedNow, initOut, shutAt, thr, failed, interrupted, memberVars, eventVars,
                   evalVars, cycle, overtaken, shutEntered, shutEnded, lastReported, refused, viol>>

\* :115-118, one block on `lock`.  It does not look at `shutDown` (D-1).
\* ownerStatus becomes READY in the same step.  The SDK writes its own slot when the call returns, whatever events came
\* before (FeatureProviderStateManager.java:30-31), and does so for any provider: that gap is the SDK's, not the chain's.
InitFinal ==
    /\ initPc = "final"
    /\ childStates' = [i \in Listing |-> "READY"]
    /\ chainState' = "READY"
    /\ running' = TRUE
    /\ ownerStatus' = "READY"
    /\ initPc' = "return"
    /\ UNCHANGED <<shutDown, attachedTo, channel, initAt, attachedNow, initOut, poolVars, shutVars, memberVars,
                   memberQueue, applying, chainQueue, evalVars, ghostVars>>

\* The call returns.
InitReturn ==
    /\ initPc = "return"
    /\ initPc' = "idle"
    /\ initOut' = "ok"
    /\ attachedNow' = {}
    /\ UNCHANGED <<chainVars, channel, initAt, poolVars, shutVars, memberVars, eventVars, evalVars, ghostVars>>

\* The call throws: :108, or MultiProvider.java:166 after the chain's own shutdown().
InitThrow ==
    /\ initPc = "throw"
    /\ initPc' = "idle"
    /\ initOut' = "threw"
    /\ attachedNow' = {}
    /\ UNCHANGED <<chainVars, channel, initAt, poolVars, shutVars, memberVars, eventVars, evalVars, ghostVars>>

----------------------------------------------------------------------------
(* The members' initialize(), on the SDK's pool (MultiProvider.java:145-148).  A member listed twice has two tasks.   *)

MemberInitEnter(i) ==
    /\ task[i] = "queued"
    /\ PoolReaches(i)
    /\ task' = [task EXCEPT ![i] = "running"]
    /\ begun' = begun \cup {MemberAt[i]}
    /\ viol' = viol \cup Flag(<<cycle, MemberAt[i]>> \in shutEnded, "InitAfterShutdown")
    /\ UNCHANGED <<chainVars, channel, initVars, orphans, shutVars, up, sent, eventVars, evalVars, cycle, overtaken,
                   shutCalled, shutEntered, shutEnded, lastReported, refused>>

MemberInitReturn(i) ==
    /\ task[i] = "running"
    /\ task' = [task EXCEPT ![i] = "ok"]
    /\ up' = [up EXCEPT ![MemberAt[i]] = TRUE]
    \* The SDK reads a provider whose initialize() returned as READY, whatever it sent before.
    /\ lastReported' = [lastReported EXCEPT ![MemberAt[i]] = "READY"]
    /\ UNCHANGED <<chainVars, channel, initVars, orphans, shutVars, begun, sent, eventVars, evalVars, cycle,
                   overtaken, shutCalled, shutEntered, shutEnded, refused, viol>>

MemberInitThrow(i) ==
    /\ task[i] = "running"
    /\ task' = [task EXCEPT ![i] = "failed"]
    /\ UNCHANGED <<chainVars, channel, initVars, orphans, shutVars, memberVars, eventVars, evalVars, ghostVars>>

\* A cancelled call that had started and ignores the interrupt: the member comes up although nobody waits for it.
CancelledInitReturn(o) ==
    /\ o \in orphans
    /\ orphans' = orphans \ {o}
    /\ up' = [up EXCEPT ![MemberAt[o[2]]] = TRUE]
    /\ lastReported' = IF o[1] = cycle THEN [lastReported EXCEPT ![MemberAt[o[2]]] = "READY"] ELSE lastReported
    /\ UNCHANGED <<chainVars, channel, initVars, task, shutVars, begun, sent, eventVars, evalVars, cycle, overtaken,
                   shutCalled, shutEntered, shutEnded, refused, viol>>

\* The same call ended by the interrupt.
CancelledInitThrow(o) ==
    /\ o \in orphans
    /\ orphans' = orphans \ {o}
    /\ UNCHANGED <<chainVars, channel, initVars, task, shutVars, memberVars, eventVars, evalVars, ghostVars>>

----------------------------------------------------------------------------
(* shutdown(), :128-136, for any caller: the owner's threads, and the initializing thread itself.                     *)

\* The owner's call, at any point.  The initializing thread's call is OwnShutdownCall.
ShutCall(o) ==
    /\ shutPc[o] = "idle"
    /\ shutPc' = [shutPc EXCEPT ![o] = "flag"]
    /\ shutCycle' = [shutCycle EXCEPT ![o] = cycle]
    /\ shutCalled' = TRUE
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutAt, thr, failed, interrupted, memberVars, eventVars,
                   evalVars, cycle, overtaken, shutEntered, shutEnded, lastReported, refused, viol>>

\* The call ends.  A call made before the latest initialize no longer says anything about the chain, so it does not
\* count as a shutdown of this cycle.
ShutEnds(c, counts) ==
    /\ shutPc' = [shutPc EXCEPT ![c] = "idle"]
    /\ initPc' = IF c = Own THEN "throw" ELSE initPc
    /\ overtaken' = (overtaken \/ (counts /\ shutCycle[c] = cycle))
    /\ viol' = viol \cup Flag(MemberShuttingDown, "EarlyReturn")

\* :129, the compare-and-set wins.
ShutFlag(c) ==
    /\ shutPc[c] = "flag"
    /\ ~shutDown
    /\ shutDown' = TRUE
    /\ shutPc' = [shutPc EXCEPT ![c] = "clear"]
    /\ viol' = viol \cup OldStep(c, "OldShutFlag")
    /\ UNCHANGED <<running, childStates, chainState, attachedTo, channel, initVars, poolVars, shutAt, shutCycle, thr,
                   failed, interrupted, memberVars, eventVars, evalVars, cycle, overtaken, shutCalled, shutEntered,
                   shutEnded, lastReported, refused>>

\* :129, the flag is already set: the call returns at once, whatever the call that set it is still doing (D-6).
\* The owner may then take the chain for shut down.  Nobody learns that the initializing thread's own call was absorbed:
\* what the owner can rely on then is its own call, which set the flag and is still running or has returned.
ShutAbsorbed(c) ==
    /\ shutPc[c] = "flag"
    /\ shutDown
    /\ ShutEnds(c, c /= Own)
    /\ UNCHANGED <<chainVars, channel, initAt, attachedNow, initOut, poolVars, shutAt, shutCycle, thr, failed,
                   interrupted, memberVars, eventVars, evalVars, cycle, shutCalled, shutEntered, shutEnded,
                   lastReported, refused>>

\* :130-133, one block on `lock`.  The members' statuses stay as they are.
ShutClear(c) ==
    /\ shutPc[c] = "clear"
    /\ running' = FALSE
    /\ chainState' = "NOT_READY"
    /\ shutPc' = [shutPc EXCEPT ![c] = "detach"]
    /\ shutAt' = [shutAt EXCEPT ![c] = 1]
    /\ viol' = viol \cup OldStep(c, "OldShutClear")
    /\ UNCHANGED <<shutDown, childStates, attachedTo, channel, initVars, poolVars, shutCycle, thr, failed,
                   interrupted, memberVars, eventVars, evalVars, cycle, overtaken, shutCalled, shutEntered, shutEnded,
                   lastReported, refused>>

\* The detach pass, :134, goes on with the next position or ends.
NextDetach(c) ==
    IF shutAt[c] < N
    THEN shutPc' = [shutPc EXCEPT ![c] = "detach"] /\ shutAt' = [shutAt EXCEPT ![c] = @ + 1]
    ELSE shutPc' = [shutPc EXCEPT ![c] = "start"]  /\ shutAt' = [shutAt EXCEPT ![c] = 0]

\* detach, :147-148, first half: the compare-and-set.
ShutUnrecord(c) ==
    /\ shutPc[c] = "detach"
    /\ attachedTo[shutAt[c]]
    /\ attachedTo' = [attachedTo EXCEPT ![shutAt[c]] = FALSE]
    /\ shutPc' = [shutPc EXCEPT ![c] = "release"]
    /\ viol' = viol \cup OldStep(c, "OldShutUnrecord")
    /\ UNCHANGED <<shutDown, running, childStates, chainState, channel, initVars, poolVars, shutAt, shutCycle, thr,
                   failed, interrupted, memberVars, eventVars, evalVars, cycle, overtaken, shutCalled, shutEntered,
                   shutEnded, lastReported, refused>>

\* The compare-and-set finds the position unrecorded and leaves its channel alone, also when the attach loop has taken
\* it a moment ago (D-5).
ShutSkip(c) ==
    /\ shutPc[c] = "detach"
    /\ ~attachedTo[shutAt[c]]
    /\ NextDetach(c)
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutCycle, thr, failed, interrupted, memberVars, eventVars,
                   evalVars, ghostVars>>

\* detach, second half: EventProviderAccess.scala:45-48, EventProvider.java:69-71, unconditional.  Until this step the
\* member is unrecorded but its channel is still held, so a new cycle counts it as one that sends no events (D-19).
ShutDetach(c) ==
    /\ shutPc[c] = "release"
    /\ LET m == MemberAt[shutAt[c]]
       IN  channel' = IF m \in EventMember THEN [channel EXCEPT ![m] = Free] ELSE channel
    /\ NextDetach(c)
    /\ viol' = viol \cup OldStep(c, "OldShutDetach")
    /\ UNCHANGED <<chainVars, initVars, poolVars, shutCycle, thr, failed, interrupted, memberVars, eventVars,
                   evalVars, cycle, overtaken, shutCalled, shutEntered, shutEnded, lastReported, refused>>

----------------------------------------------------------------------------
(* shutDownMembers, :224-260: every distinct instance on a thread of its own, once per listing.                       *)

\* :237-246, one thread per instance, started in list order, all before the first wait.  With one distinct instance the
\* calls run on the caller's thread instead (:231): the same steps, except that no thread waits (see ShutInterrupt).
ShutStart(c) ==
    /\ shutPc[c] = "start"
    /\ LET waiting == {m \in Member : thr[c][m].st = None}
           m       == Min(waiting)
       IN  /\ thr' = [thr EXCEPT ![c][m] = [st |-> "started", at |-> m]]
           /\ shutPc' = IF waiting = {m} THEN [shutPc EXCEPT ![c] = "join"] ELSE shutPc
    /\ viol' = viol \cup OldStep(c, "OldShutStart")
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutAt, shutCycle, failed, interrupted, memberVars,
                   eventVars, evalVars, cycle, overtaken, shutCalled, shutEntered, shutEnded, lastReported, refused>>

\* :240 (or :231), the member's shutdown() is entered for the listing the thread has reached.
MemberShutEnter(c, m) ==
    /\ thr[c][m].st = "started"
    /\ thr' = [thr EXCEPT ![c][m].st = "in"]
    /\ LET entry == <<shutCycle[c], thr[c][m].at>>
       IN  /\ shutEntered' = shutEntered \cup {entry}
           /\ viol' = viol \cup OldStep(c, "OldMemberShutEnter") \cup Flag(entry \in shutEntered, "ShutTwice")
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutPc, shutAt, shutCycle, failed, interrupted, memberVars,
                   eventVars, evalVars, cycle, overtaken, shutCalled, shutEnded, lastReported, refused>>

\* The member's shutdown() ends, one way or the other: the instance is down, and its thread goes on with the instance's
\* next listing or ends.
MemberShutEnds(c, m) ==
    /\ thr[c][m].st = "in"
    /\ m \notin Hangs
    /\ m \in NeedsInterrupt => interrupted[c]
    /\ up' = [up EXCEPT ![m] = FALSE]
    /\ LET rest == {j \in ListingsOf(m) : j > thr[c][m].at}
       IN  thr' = [thr EXCEPT ![c][m] = IF rest = {} THEN [st |-> "ended", at |-> 0]
                                                     ELSE [st |-> "started", at |-> Min(rest)]]
    /\ shutEnded' = shutEnded \cup {<<shutCycle[c], m>>}
    /\ viol' = viol \cup OldStep(c, "OldMemberShutEnd")
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutPc, shutAt, shutCycle, interrupted, begun, sent,
                   eventVars, evalVars, cycle, overtaken, shutCalled, shutEntered, lastReported, refused>>

MemberShutReturn(c, m) ==
    /\ MemberShutEnds(c, m)
    /\ UNCHANGED failed

\* The failure is kept for the caller, by position (:240).
MemberShutThrow(c, m) ==
    /\ MemberShutEnds(c, m)
    /\ failed' = [failed EXCEPT ![c] = @ \cup {thr[c][m].at}]

\* :249-255, the waiting caller is interrupted: it passes the interrupt on to the threads still alive, once, and waits
\* on.  One action: each thread sees only its own interrupt.  With a single distinct instance there is no wait (:231).
ShutInterrupt(c) ==
    /\ shutPc[c] = "join"
    /\ Cardinality(Member) > 1
    /\ ~interrupted[c]
    /\ \E m \in Member : thr[c][m].st /= "ended"
    /\ interrupted' = [interrupted EXCEPT ![c] = TRUE]
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutPc, shutAt, shutCycle, thr, failed, memberVars,
                   eventVars, evalVars, ghostVars>>

\* Whether the call rethrows a member's failure (:258, :262-271, or :231).
ShutThrows(c) == failed[c] /= {}

\* :248-258, every member thread has ended: the call returns, with its interrupt flag restored (:257), or throws the
\* first failure.  After the initializing thread's own call the SDK logs that failure and rethrows the member's
\* (MultiProvider.java:163-166).
ShutReturn(c) ==
    /\ shutPc[c] = "join"
    /\ \A m \in Member : thr[c][m].st = "ended"
    /\ ShutEnds(c, TRUE)
    /\ thr' = [thr EXCEPT ![c] = [m \in Member |-> NoThread]]
    /\ failed' = [failed EXCEPT ![c] = {}]
    /\ interrupted' = [interrupted EXCEPT ![c] = FALSE]
    /\ UNCHANGED <<chainVars, channel, initAt, attachedNow, initOut, poolVars, shutAt, shutCycle, memberVars,
                   eventVars, evalVars, cycle, shutCalled, shutEntered, shutEnded, lastReported, refused>>

----------------------------------------------------------------------------
(* Events: member -> member's emitter -> the chain's callback -> the chain's emitter -> the owner.                    *)

\* The events of m whose callback has not ended.  This is what an emission's awaitable stands for: it wakes up once the
\* callback has returned (EventProvider.java:119-121), and the callback ignores the chain's own awaitable (:156, :179).
Unhandled(m) == {q \in memberQueue \cup applying : q.m = m}

\* EventProvider.java:97-109: the member reads its attachment once and submits a task that carries it.  Without one the
\* call does nothing (:101-103).  An attachment that is not this chain's hands the event to something else.
MemberEmit(m, kind) ==
    /\ m \in EventMember \cap begun
    /\ MemberAwaits => Unhandled(m) = {}
    /\ sent' = [sent EXCEPT ![m] = @ + 1]
    /\ memberQueue' = IF channel[m] \in Listing
                      THEN memberQueue \cup
                             {[m |-> m, n |-> sent[m] + 1, i |-> channel[m], kind |-> kind, cycle |-> cycle]}
                      ELSE memberQueue
    /\ lastReported' = IF kind = "CONFIG" THEN lastReported ELSE [lastReported EXCEPT ![m] = kind]
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, begun, up, applying, chainQueue, ownerStatus,
                   evalVars, cycle, overtaken, shutCalled, shutEntered, shutEnded, refused, viol>>

\* onChildEvent, :152-182.  The callback knows its position (:96) but not the cycle the event was sent in.

\* :155 or :167, the chain is not running: the event is dropped.
ChildDrop(q) ==
    /\ q \in memberQueue
    /\ ~running
    /\ memberQueue' = memberQueue \ {q}
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, applying, chainQueue, ownerStatus,
                   evalVars, ghostVars>>

\* :154-155, a configuration change while running: to be re-emitted as it is.
ChildConfig(q) ==
    /\ q \in memberQueue
    /\ q.kind = "CONFIG"
    /\ running
    /\ memberQueue' = memberQueue \ {q}
    /\ applying' = applying \cup {[m |-> q.m, n |-> q.n, event |-> "CONFIG", fatal |-> FALSE]}
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, chainQueue, ownerStatus, evalVars,
                   ghostVars>>

\* :160-177, a status event while running, one block on `lock`: the member's status, then the chain's.  Only a change
\* of the chain's status is to be re-emitted (:171, :178).
ChildApply(q) ==
    /\ q \in memberQueue
    /\ q.kind /= "CONFIG"
    /\ running
    /\ memberQueue' = memberQueue \ {q}
    /\ LET states == [childStates EXCEPT ![q.i] = q.kind]          \* :160-165, :169
           next   == Aggregate(states)                             \* :170
           event  == EventFor(next)                                \* :178
       IN  /\ childStates' = states
           /\ chainState' = next                                   \* :171-173, unchanged if equal
           /\ applying' = IF next /= chainState /\ event /= None
                          THEN applying \cup {[m |-> q.m, n |-> q.n, event |-> event, fatal |-> q.kind = "FATAL"]}
                          ELSE applying
    /\ viol' = viol \cup Flag(PastFinal /\ q.cycle < cycle /\ childStates[q.i] /= q.kind, "CrossCycleEvent")
    /\ UNCHANGED <<shutDown, running, attachedTo, channel, initVars, poolVars, shutVars, memberVars, chainQueue,
                   ownerStatus, evalVars, cycle, overtaken, shutCalled, shutEntered, shutEnded, lastReported, refused>>

\* :178-181 (or :156), outside `lock`: a task on the chain's own emitter, with the triggering member's details.  The
\* owner stays attached to the chain throughout, so the task is always submitted.
ChildEmit(q) ==
    /\ q \in applying
    /\ applying' = applying \ {q}
    /\ chainQueue' = chainQueue \cup {q}
    /\ viol' = viol \cup Flag(overtaken, "ReemitAfterShutdown")
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, memberQueue, ownerStatus, evalVars,
                   cycle, overtaken, shutCalled, shutEntered, shutEnded, lastReported, refused>>

\* EventProvider.java:109-117 on the chain's emitter, in any order.  shutdown() neither closes that emitter nor waits
\* for it (:123-126).
Deliver(q) ==
    /\ q \in chainQueue
    /\ chainQueue' = chainQueue \ {q}
    /\ ownerStatus' = StatusOf(q.event, q.fatal, ownerStatus)
    /\ viol' = viol \cup Flag(overtaken, "DeliverAfterShutdown")
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, memberQueue, applying, evalVars,
                   cycle, overtaken, shutCalled, shutEntered, shutEnded, lastReported, refused>>

\* Whatever else held a member's channel lets it go (:91-93).  The chain does not notice.
OtherRelease(m) ==
    /\ m \in EventMember
    /\ channel[m] = Other
    /\ channel' = [channel EXCEPT ![m] = Free]
    /\ UNCHANGED <<chainVars, initVars, poolVars, shutVars, memberVars, eventVars, evalVars, ghostVars>>

----------------------------------------------------------------------------
(* An evaluation of a long flag, on its caller's thread.  It touches none of the chain's status, and the chain does   *)
(* not stop it at a shutdown(): a member shut down meanwhile answers whatever it then answers.                        *)

Fallback == "fallback"      \* the metadata and hints used when nothing was captured (:281-282, :330-332)

Innermost(e) == stack[ThreadOf[e]] /= <<>> /\ Head(stack[ThreadOf[e]]) = e

\* A thread that runs an evaluation can start another only inside a member's getter.  The capture hook is the last
\* provider hook (:201-205), so no other hook of the chain runs between the capture and the getter.
CanStart(t) == IF stack[t] = <<>> THEN TRUE ELSE evalPc[Head(stack[t])] = "asked"

\* captureHook.before, :187-193.
EvalCapture(e) ==
    /\ e \notin DirectEval
    /\ evalPc[e] = "idle"
    /\ CanStart(ThreadOf[e])
    /\ captured' = [captured EXCEPT ![ThreadOf[e]] = e]
    /\ stack' = [stack EXCEPT ![ThreadOf[e]] = <<e>> \o @]
    /\ evalPc' = [evalPc EXCEPT ![e] = "captured"]
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, eventVars, evalMeta, answers, result,
                   ghostVars>>

\* :280-282, what was captured is read once, before the strategy runs.
EvalRead(e) ==
    /\ evalPc[e] = "captured"
    /\ Innermost(e)
    /\ evalMeta' = [evalMeta EXCEPT ![e] = IF captured[ThreadOf[e]] = None THEN Fallback ELSE captured[ThreadOf[e]]]
    /\ evalPc' = [evalPc EXCEPT ![e] = "ask"]
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, eventVars, answers, result, captured,
                   stack, ghostVars>>

\* The same read for a call that did not come through a client, so no hook ran.  Only on a thread that runs no other
\* evaluation: a member that calls its own chain from inside its getter would read the outer caller's capture, as it
\* would with the SDK's own getters.
EvalDirect(e) ==
    /\ e \in DirectEval
    /\ evalPc[e] = "idle"
    /\ stack[ThreadOf[e]] = <<>>
    /\ stack' = [stack EXCEPT ![ThreadOf[e]] = <<e>>]
    /\ evalMeta' = [evalMeta EXCEPT ![e] = IF captured[ThreadOf[e]] = None THEN Fallback ELSE captured[ThreadOf[e]]]
    /\ evalPc' = [evalPc EXCEPT ![e] = "ask"]
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, eventVars, answers, result, captured,
                   ghostVars>>

\* The strategy asks the next member (FirstMatchStrategy.java:43-46, FirstSuccessfulStrategy.java:34-37) through the
\* hook executor (:293-303): the member's own hooks see evalMeta[e], then its getter runs.
EvalAsk(e) ==
    /\ evalPc[e] = "ask"
    /\ Innermost(e)
    /\ evalPc' = [evalPc EXCEPT ![e] = "asked"]
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, eventVars, evalMeta, answers, result,
                   captured, stack, ghostVars>>

NoResult == [kind |-> None, at |-> 0]

\* What the strategy does with the answer of the member at position k: a result, or NoResult to ask the next one.
AfterAnswer(answer, k) ==
    IF Strategy = "firstMatch"
    THEN CASE answer \in {"value", "error"}     -> [kind |-> answer, at |-> k]    \* FirstMatchStrategy.java:48-55
           [] answer = "thrown"                 -> [kind |-> "thrown", at |-> k]  \* not caught at :58
           [] answer \in {"notFound", "notFoundThrown"} ->                        \* :56-61, then :65-69
                 IF k < N THEN NoResult ELSE [kind |-> "notFound", at |-> 0]
    ELSE CASE answer = "value"                  -> [kind |-> "value", at |-> k]   \* FirstSuccessfulStrategy.java:38-41
           [] answer /= "value"                 ->                                \* :42-47, then :50-55
                 IF k < N THEN NoResult ELSE [kind |-> "general", at |-> 0]

\* The evaluation is over: a client's still has to run finallyAfter, a direct one has no hooks.
EvalOver(e) ==
    IF e \in DirectEval
    THEN /\ evalPc' = [evalPc EXCEPT ![e] = "done"]
         /\ stack' = [stack EXCEPT ![ThreadOf[e]] = Tail(@)]
    ELSE /\ evalPc' = [evalPc EXCEPT ![e] = "finally"]
         /\ UNCHANGED stack

EvalAnswer(e, answer) ==
    /\ evalPc[e] = "asked"
    /\ Innermost(e)
    /\ answers' = [answers EXCEPT ![e] = Append(@, answer)]
    /\ LET after == AfterAnswer(answer, Len(answers[e]) + 1)
       IN  /\ result' = [result EXCEPT ![e] = after]
           /\ IF after = NoResult
              THEN evalPc' = [evalPc EXCEPT ![e] = "ask"] /\ UNCHANGED stack
              ELSE EvalOver(e)
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, eventVars, evalMeta, captured,
                   ghostVars>>

\* captureHook.finallyAfter, :194-198.  The SDK's client runs it also when the evaluation threw.
EvalFinally(e) ==
    /\ evalPc[e] = "finally"
    /\ Innermost(e)
    /\ captured' = [captured EXCEPT ![ThreadOf[e]] = None]
    /\ stack' = [stack EXCEPT ![ThreadOf[e]] = Tail(@)]
    /\ evalPc' = [evalPc EXCEPT ![e] = "done"]
    /\ UNCHANGED <<chainVars, channel, initVars, poolVars, shutVars, memberVars, eventVars, evalMeta, answers, result,
                   ghostVars>>

----------------------------------------------------------------------------
Init ==
    /\ shutDown = FALSE
    /\ running = FALSE
    /\ childStates = [i \in Listing |-> "NOT_READY"]
    /\ chainState = "NOT_READY"
    /\ attachedTo = [i \in Listing |-> FALSE]
    /\ channel = [m \in Member |-> IF m \in HeldElsewhere THEN Other ELSE Free]
    /\ initPc = "idle"
    /\ initAt = 0
    /\ attachedNow = {}
    /\ initOut = None
    /\ task = [i \in Listing |-> None]
    /\ orphans = {}
    /\ shutPc = [c \in Caller |-> "idle"]
    /\ shutAt = [c \in Caller |-> 0]
    /\ shutCycle = [c \in Caller |-> 0]
    /\ thr = [c \in Caller |-> [m \in Member |-> NoThread]]
    /\ failed = [c \in Caller |-> {}]
    /\ interrupted = [c \in Caller |-> FALSE]
    /\ begun = {}
    /\ up = [m \in Member |-> FALSE]
    /\ sent = [m \in Member |-> 0]
    /\ memberQueue = {}
    /\ applying = {}
    /\ chainQueue = {}
    /\ ownerStatus = "NOT_READY"
    /\ evalPc = [e \in Eval |-> "idle"]
    /\ evalMeta = [e \in Eval |-> None]
    /\ answers = [e \in Eval |-> <<>>]
    /\ result = [e \in Eval |-> NoResult]
    /\ captured = [t \in EvalThread |-> None]
    /\ stack = [t \in EvalThread |-> <<>>]
    /\ cycle = 0
    /\ overtaken = FALSE
    /\ shutCalled = FALSE
    /\ shutEntered = {}
    /\ shutEnded = {}
    /\ lastReported = [m \in Member |-> "NOT_READY"]
    /\ refused = {}
    /\ viol = {}

\* The steps of the initializing thread, except being called and being interrupted.
InitStep ==
    \/ InitReset \/ InitClear
    \/ InitKeep \/ InitAttach \/ InitAttachHeld \/ InitAttachThrow \/ InitRecord
    \/ InitUndoUnrecord \/ InitUndoSkip \/ InitUndoDetach
    \/ InitPoolStart \/ InitAllDone \/ InitSomeFailed \/ InitCancel
    \/ InitFinal \/ InitReturn \/ InitThrow

\* The steps of a thread inside shutdown(), except being called and being interrupted.
ShutStep(c) ==
    \/ ShutFlag(c) \/ ShutAbsorbed(c) \/ ShutClear(c)
    \/ ShutUnrecord(c) \/ ShutSkip(c) \/ ShutDetach(c)
    \/ ShutStart(c) \/ ShutReturn(c)

\* The steps of the emitter threads, members' and chain's.
EventStep ==
    \/ \E q \in memberQueue : ChildDrop(q) \/ ChildConfig(q) \/ ChildApply(q)
    \/ \E q \in applying : ChildEmit(q)
    \/ \E q \in chainQueue : Deliver(q)

\* The steps of an evaluation, except the member's answer.
EvalStep(e) == EvalCapture(e) \/ EvalRead(e) \/ EvalDirect(e) \/ EvalAsk(e) \/ EvalFinally(e)

Next ==
    \* The owner
    \/ InitCall
    \/ \E o \in Owner : ShutCall(o)
    \* The chain
    \/ InitStep
    \/ \E c \in Caller : ShutStep(c)
    \/ EventStep
    \* The members' lifecycle
    \/ \E i \in Listing : MemberInitEnter(i) \/ MemberInitReturn(i) \/ MemberInitThrow(i)
    \/ \E o \in orphans : CancelledInitReturn(o) \/ CancelledInitThrow(o)
    \/ \E c \in Caller, m \in Member : MemberShutEnter(c, m) \/ MemberShutReturn(c, m) \/ MemberShutThrow(c, m)
    \* Interrupts, and the channel's other holder
    \/ InitInterrupted
    \/ \E c \in Caller : ShutInterrupt(c)
    \/ \E m \in Member : OtherRelease(m)
    \* The members' events
    \/ \E m \in Member, kind \in Kinds : MemberEmit(m, kind)
    \* Evaluations
    \/ \E e \in Eval : EvalStep(e)
    \/ \E e \in Eval, answer \in Answer : EvalAnswer(e, answer)

Spec == Init /\ [][Next]_vars

----------------------------------------------------------------------------
(* Properties.  Names and meaning are those of modeling-brief.md, Sec. 5.                                             *)

\* No initialize, shutdown(), member call or event is in progress or queued.
AtRest ==
    /\ initPc = "idle"
    /\ \A c \in Caller : shutPc[c] = "idle"
    /\ orphans = {}
    /\ memberQueue = {} /\ applying = {} /\ chainQueue = {}

----------------------------------------------------------------------------
(* Contracts expected to hold: questions 4 and 5.                                                                      *)

\* The worst status by the documented precedence, stated apart from aggregateOf's search (docs/providers.md:187-189).
Severity == [READY |-> 0, STALE |-> 1, ERROR |-> 2, NOT_READY |-> 3, FATAL |-> 4]
Worst(states) ==
    CHOOSE s \in Status : /\ \E i \in Listing : states[i] = s
                          /\ \A i \in Listing : Severity[states[i]] <= Severity[s]

AggregateMatches == chainState = IF running THEN Worst(childStates) ELSE "NOT_READY"

\* A position that can send no events reads READY for as long as the chain runs: an instance that is not an
\* EventProvider, or one whose channel something else has held all along.
SilentMembersStayReady ==
    running => \A i \in Listing :
                  MemberAt[i] \notin EventMember \/ channel[MemberAt[i]] = Other => childStates[i] = "READY"

\* docs/providers.md:168-182.  The first answer that ends the search, or the strategy's own error if none does; no
\* member after it is asked.
EndsSearch(answer) ==
    IF Strategy = "firstMatch" THEN answer \notin {"notFound", "notFoundThrown"} ELSE answer = "value"
TableResult(given) ==
    LET ends == {k \in DOMAIN given : EndsSearch(given[k])}
    IN  IF ends /= {} THEN [kind |-> given[Min(ends)], at |-> Min(ends)]
                      ELSE [kind |-> IF Strategy = "firstMatch" THEN "notFound" ELSE "general", at |-> 0]
StrategyTable ==
    \A e \in Eval :
       result[e] /= NoResult =>
          /\ result[e] = TableResult(answers[e])
          /\ Len(answers[e]) = IF result[e].at = 0 THEN N ELSE result[e].at

\* What the members' hooks see from the first question on.
OwnClientMetadata ==
    \A e \in Eval : evalPc[e] \notin {"idle", "captured"} =>
                       evalMeta[e] = IF e \in DirectEval THEN Fallback ELSE e

----------------------------------------------------------------------------
(* Scenario 1: an initialize overtaken by a shutdown().                                                                *)

NotReadyAfterShutdown == overtaken => ~running /\ chainState /= "READY"

NoReemitAfterShutdown == "ReemitAfterShutdown" \notin viol

NoAttachmentAfterShutdown == overtaken => \A m \in Member : channel[m] \notin Listing

NoInitAfterShutdown == "InitAfterShutdown" \notin viol

\* The chain was shut down, or its initialize threw, and nothing was started since.  A shutdown() that was called
\* before the latest initialize does not count: that initialize was meant to win.
MemberNotLeftUp ==
    AtRest /\ (overtaken \/ initOut = "threw") => \A m \in Member : ~up[m]

ShutDownOncePerInit == "ShutTwice" \notin viol

ReinitShutsDownAgain ==
    AtRest /\ shutCalled => \A i \in Listing : <<cycle, i>> \in shutEntered

AttachmentHeldOrReleased ==
    initPc = "idle" /\ (\A c \in Caller : shutPc[c] = "idle") =>
       \A m \in Member : channel[m] \in Listing => attachedTo[channel[m]] /\ running

\* The premise formal/acquire makes for InitFails (README.md:41): "a failing chain has already shut itself down", so a
\* second call, which is absorbed, leaves nothing undone.  Stated for every state in which initialize has thrown, no
\* shutdown() runs and the flag would absorb the next one.
FailedInitHasShutDown ==
    initPc = "idle" /\ initOut = "threw" /\ shutDown /\ (\A c \in Caller : shutPc[c] = "idle") =>
       /\ orphans = {}
       /\ \A m \in Member : ~up[m] /\ channel[m] \notin Listing

----------------------------------------------------------------------------
(* Scenario 2: a shutdown() that counts as done before the members are down.                                           *)

ShutdownReturnsAfterMembers == "EarlyReturn" \notin viol

NoOldShutdownOnNewCycle == viol \cap OldShutdownSteps = {}

ReadyMeansMembersUp == AtRest /\ running => \A m \in Member : up[m]

----------------------------------------------------------------------------
(* Scenario 3: a status change and its re-emission are two steps.                                                      *)

NoDeliveryAfterShutdown == "DeliverAfterShutdown" \notin viol

LastEventMatchesState == AtRest /\ running => ownerStatus = chainState

----------------------------------------------------------------------------
(* Scenario 4: member events at the edge of an initialization.                                                         *)

\* To be checked with MemberAwaits: without it the SDK itself may hand over one member's events out of order.
MemberStatusFollowsEvents ==
    AtRest /\ running =>
       \A m \in Member : channel[m] \in Listing => childStates[channel[m]] = lastReported[m]

NoCrossCycleEvent == "CrossCycleEvent" \notin viol

----------------------------------------------------------------------------
(* Question 6 (and Scenarios 1, 2).                                                                                    *)

\* A member refused in this cycle's attach loop because something else held its channel stays silent by design, also
\* after that channel was released (docs/providers.md:197-199).
AttachedWhileRunning ==
    AtRest /\ running => \A m \in EventMember \ refused : channel[m] /= Free

----------------------------------------------------------------------------
(* Structure: true in every state, whatever the calls do.                                                              *)

TypeOK ==
    /\ shutDown \in BOOLEAN /\ running \in BOOLEAN
    /\ childStates \in [Listing -> Status]
    /\ chainState \in Status
    /\ attachedTo \in [Listing -> BOOLEAN]
    /\ channel \in [Member -> Listing \cup {Free, Other}]
    /\ initPc \in {"idle", "called", "clear", "attach", "record", "undo", "undoDetach", "start", "await", "cancel",
                   "ownShut", "throw", "final", "return"}
    /\ initAt \in Listing \cup {0}
    /\ attachedNow \subseteq Listing
    /\ initOut \in {None, "ok", "threw"}
    /\ task \in [Listing -> {None, "queued", "running", "ok", "failed", "cancelled"}]
    /\ orphans \subseteq (1..cycle) \X Listing
    /\ shutPc \in [Caller -> {"idle", "flag", "clear", "detach", "release", "start", "join"}]
    /\ shutAt \in [Caller -> Listing \cup {0}]
    /\ shutCycle \in [Caller -> 0..cycle]
    /\ thr \in [Caller -> [Member -> [st : {None, "started", "in", "ended"}, at : Listing \cup {0}]]]
    /\ failed \in [Caller -> SUBSET Listing]
    /\ interrupted \in [Caller -> BOOLEAN]
    /\ begun \subseteq Member
    /\ up \in [Member -> BOOLEAN]
    /\ sent \in [Member -> Nat]
    /\ \A q \in memberQueue : /\ q.m \in EventMember /\ q.n \in 1..sent[q.m] /\ MemberAt[q.i] = q.m
                              /\ q.kind \in Kinds /\ q.cycle \in 1..cycle
    /\ \A q \in applying \cup chainQueue : /\ q.m \in EventMember /\ q.n \in 1..sent[q.m]
                                           /\ q.event \in {"READY", "STALE", "ERROR", "CONFIG"} /\ q.fatal \in BOOLEAN
    /\ ownerStatus \in Status
    /\ evalPc \in [Eval -> {"idle", "captured", "ask", "asked", "finally", "done"}]
    /\ evalMeta \in [Eval -> Eval \cup {None, Fallback}]
    /\ \A e \in Eval : Len(answers[e]) <= N /\ \A k \in DOMAIN answers[e] : answers[e][k] \in Answer
    /\ captured \in [EvalThread -> Eval \cup {None}]
    /\ cycle \in Nat
    /\ overtaken \in BOOLEAN /\ shutCalled \in BOOLEAN
    /\ shutEntered \subseteq (0..cycle) \X Listing
    /\ shutEnded \subseteq (0..cycle) \X Member
    /\ lastReported \in [Member -> Status]
    /\ refused \subseteq EventMember
    /\ viol \subseteq Rules

\* A recorded position holds its member's channel, and so does one whose release is still pending: a channel is
\* released only by the thread whose compare-and-set cleared the record.
RecordedMeansHeld ==
    /\ \A i \in Listing : attachedTo[i] /\ MemberAt[i] \in EventMember => channel[MemberAt[i]] = i
    /\ \A c \in Caller : shutPc[c] = "release" /\ MemberAt[shutAt[c]] \in EventMember =>
                            channel[MemberAt[shutAt[c]]] = shutAt[c]
    /\ initPc = "undoDetach" /\ MemberAt[initAt] \in EventMember => channel[MemberAt[initAt]] = initAt

\* The initializing thread is inside shutdown() exactly while its initialize waits for that call.
OwnCallInsideInit == shutPc[Own] /= "idle" <=> initPc = "ownShut"

\* The pool's tasks and the threads that shut members down belong to a call in progress.
ThreadsBelongToCalls ==
    /\ (\E i \in Listing : task[i] /= None) => initPc \in {"await", "cancel"}
    /\ \A c \in Caller : (\E m \in Member : thr[c][m].st /= None) => shutPc[c] \in {"start", "join"}
    /\ \A c \in Caller : failed[c] /= {} \/ interrupted[c] => shutPc[c] \in {"start", "join"}

=============================================================================
