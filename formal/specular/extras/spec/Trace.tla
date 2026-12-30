------------------------------- MODULE Trace -------------------------------
(***************************************************************************)
(* Trace validation for base.tla: one recorded run of DeferredProvider, of *)
(* HoconProvider or of DelegateEventChannel.  instrumentation-spec.md says *)
(* how a run is recorded and where each field is read.                     *)
(*                                                                         *)
(* Category B.  A record has a logical thread (tid) and an interval        *)
(* [start, end] in which its step lies.  A logical thread is one           *)
(* sequential piece of work, whatever JVM threads it runs on: the init     *)
(* task of one domain, one call of shutdown() or of reload(), one          *)
(* evaluation.  TLC searches for an order of the records that the          *)
(* intervals allow and base.tla can take.                                  *)
(*                                                                         *)
(*   - A STEP record is one action of base, of the same name.  The action  *)
(*     is called as it stands, and every field of the record is compared.  *)
(*   - A LOOK (Saw...) takes no step.  It is a read of one shared cell,    *)
(*     with an interval of its own: a cell read after a step's interval    *)
(*     may already hold what another thread wrote.                         *)
(*   - A SILENT step has no record.  Only steps inside the code of the SDK *)
(*     or of Typesafe Config may be silent, and the trace's config line    *)
(*     has to name them.                                                   *)
(*                                                                         *)
(* Acceptance is existential: a trace is accepted when SOME behaviour      *)
(* consumes every record.  Orders that did not happen end early, by        *)
(* design, so a temporal <>(all consumed) over all behaviours would reject *)
(* good traces whose intervals overlap.  Trace.cfg therefore checks the    *)
(* POSTCONDITION TraceMatched.  Run it with one worker (TLC's default):    *)
(* the postcondition reads that worker's register.                         *)
(***************************************************************************)
EXTENDS base, Json, IOUtils, TLC

\* The trace: the JSON environment variable, else the default location.
JsonFile == IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON ELSE "../out/traces/trace.ndjson"

Lines == ndJsonDeserialize(JsonFile)
TraceLog == SelectSeq(Lines, LAMBDA r : r.tag = "trace")

\* The run's settings, on the line with "tag": "config".
ConfigLines == SelectSeq(Lines, LAMBDA r : r.tag = "config")
Setting(name, default) ==
    IF Len(ConfigLines) > 0 /\ name \in DOMAIN ConfigLines[1] THEN ConfigLines[1][name] ELSE default

Fails(what, which) == PrintT("TRACE: " \o what \o ": " \o ToString(which)) /\ FALSE

\* The class the run is about.
ASSUME Setting("component", "none") \in {"deferred", "hocon", "channel"}
       \/ Fails("the config line has to name the component", Setting("component", "none"))

\* The actions that this trace leaves out.
MaySilent == {"Bind", "InitCheck", "InitGuard", "ClearInited",                                    \* the SDK
              "CopyProps", "PublishProps", "EnterCache", "ReadOverrides", "LastCheck", "PutAndLeave"}  \* Typesafe Config
Silent == LET names == Setting("silent", <<>>) IN {names[n] : n \in DOMAIN names}
Recorded == {TraceLog[n].event : n \in DOMAIN TraceLog}
ASSUME Silent \subseteq MaySilent \/ Fails("these actions may not be silent", Silent \ MaySilent)
ASSUME Silent \cap Recorded = {} \/ Fails("named as silent, but recorded", Silent \cap Recorded)

-----------------------------------------------------------------------------
(* Constants computed from the trace (Trace.cfg substitutes them) *)

Of(events) == {n \in DOMAIN TraceLog : TraceLog[n].event \in events}
Tids(events) == {TraceLog[n].tid : n \in Of(events)}
Values(field) == {TraceLog[n][field] : n \in {k \in DOMAIN TraceLog : field \in DOMAIN TraceLog[k]}}
Most(event, chs) ==
    LET counts == {Cardinality({n \in Of({event}) : TraceLog[n].ch = c}) : c \in chs} \cup {0}
    IN CHOOSE k \in counts : \A j \in counts : j <= k

LoadEvents   == {"CopyProps", "PublishProps", "EnterCache", "ReadFile", "ReadOverrides", "LastCheck", "PutAndLeave",
                 "SawLoaded"}
ReloadEvents == {"Install", "StoreStateReady", "StoreStateError", "ReturnFromReload", "AbandonReload"}

\* TLC evaluates a constant definition once, but one that Trace.cfg substitutes for a constant each time it is used: so
\* those only read this record.
Given ==
    [components |-> {Setting("component", "none")},
     domains |-> Tids({"Bind", "InitCheck", "InitGuard", "Claim", "LosingRead", "ConstructEnd", "ConstructThrow",
                       "StartDelegate", "DelegateUp", "DelegateFails", "Publish", "TeardownStart", "TeardownEnd",
                       "StoreReady", "StoreFailed", "ClearInited"}) \cup Values("domain"),
     shared |-> Setting("sharedManager", FALSE),
     stoppers |-> Tids({"ShutdownSwap", "ShutdownDelegateStart", "ShutdownDelegateEnd", "ShutdownReturn"}),
     evals |-> Tids({"EvalState", "EvalHooks", "EvalAnswer", "EvalDirect", "EvalDelegate"}),
     readers |-> Tids({"Read"}),
     reloads |-> Tids(ReloadEvents),
     others |-> Tids(LoadEvents) \ Tids(ReloadEvents),
     hevals |-> Tids({"EvalPresent", "EvalRead", "SawAnswer"}),
     channels |-> Values("ch"),
     emissions |-> Tids({"EmitRead", "CallbackStart"}),
     attaches |-> Most("AttachTake", Values("ch")),
     detaches |-> Most("DetachClear", Values("ch"))]

TrComponents    == Given.components
TrDomains       == Given.domains
TrSharedManager == Given.shared
TrStoppers      == Given.stoppers
TrEvals         == Given.evals
TrReaders       == Given.readers
TrReloads       == Given.reloads
TrOthers        == Given.others
TrHEvals        == Given.hevals
TrChannels      == Given.channels
TrEmissions     == Given.emissions
TrMaxAttaches   == Given.attaches
TrMaxDetaches   == Given.detaches

\* base.tla uses these two strings for "nobody" and for the manager that several domains share.
ASSUME LET ids == Tids(Recorded) \cup Values("domain") \cup Values("ch")
       IN {"none", "shared"} \cap ids = {} \/ Fails("these names are taken", {"none", "shared"} \cap ids)

-----------------------------------------------------------------------------
(* The fields of each record, besides tag, event, tid, start and end.  No check below is conditional, so a record that *)
(* lacks a field stops TLC here, and so does a field that nothing compares.                                            *)

Shown ==
    \* DeferredProvider and the SDK around it
    "Bind" :> {"manager"} @@ "InitCheck" :> {"state"} @@ "InitGuard" :> {"was"} @@ "Claim" :> {"won"} @@
    "LosingRead" :> {"shutdown"} @@ "ConstructEnd" :> {} @@ "ConstructThrow" :> {"cell"} @@ "StartDelegate" :> {"mode"} @@
    "DelegateUp" :> {} @@ "DelegateFails" :> {"cell"} @@ "Publish" :> {"won"} @@ "TeardownStart" :> {"mode", "calls"} @@
    "TeardownEnd" :> {"threw"} @@ "StoreReady" :> {"state"} @@ "StoreFailed" :> {"state"} @@ "ClearInited" :> {"inited"} @@
    "ReadyHandlers" :> {"domain", "state", "serves"} @@ "ShutdownSwap" :> {"was"} @@
    "ShutdownDelegateStart" :> {"mode", "calls"} @@ "ShutdownDelegateEnd" :> {"threw"} @@ "ShutdownReturn" :> {"threw"} @@
    "Interrupt" :> {"thread"} @@ "EvalState" :> {"domain", "refused"} @@ "EvalHooks" :> {"hooks"} @@
    "EvalAnswer" :> {"answer"} @@ "EvalDirect" :> {"answer"} @@ "EvalDelegate" :> {"answer"} @@ "Read" :> {"call", "ready"} @@
    \* HoconProvider and Typesafe Config
    "ChangeFile" :> {"v", "c"} @@ "ChangeProperty" :> {"pv"} @@ "CopyProps" :> {"pv"} @@ "PublishProps" :> {} @@
    "EnterCache" :> {"found"} @@ "ReadFile" :> {"v", "c"} @@ "ReadOverrides" :> {"pv"} @@ "LastCheck" :> {"adopted"} @@
    "PutAndLeave" :> {"put"} @@ "Install" :> {"cfg"} @@ "StoreStateReady" :> {"state"} @@ "StoreStateError" :> {"state"} @@
    "ReturnFromReload" :> {"ok"} @@ "AbandonReload" :> {} @@ "EvalPresent" :> {"present"} @@ "EvalRead" :> {"code", "v"} @@
    \* DelegateEventChannel and the delegate's emitter
    "AttachTake" :> {"ch", "result"} @@ "AttachMark" :> {"ch", "flag"} @@ "DetachClear" :> {"ch", "was"} @@
    "DetachRelease" :> {"ch", "holder"} @@ "DetachReturn" :> {"ch"} @@ "EmitRead" :> {"to"} @@ "CallbackStart" :> {"ch"} @@
    \* Looks
    "SawCall" :> {} @@ "SawLoaded" :> {"cfg"} @@ "SawCell" :> {"cell"} @@ "SawManager" :> {"domain", "state"} @@
    "SawDelegate" :> {"calls"} @@ "SawOutcome" :> {"outcome"} @@ "SawConfig" :> {"cfg"} @@ "SawState" :> {"state"} @@
    "SawPublished" :> {"pv"} @@ "SawAnswer" :> {"code", "v"} @@
    "SawAttachment" :> {"holder"} @@ "SawFlag" :> {"ch", "flag"}

Envelope == {"tag", "event", "tid", "start", "end"}
\* "ns" is for people: the raw times.
Allowed == Envelope \cup {"ns"}

ASSUME Recorded \subseteq DOMAIN Shown \/ Fails("events Trace.tla does not know", Recorded \ DOMAIN Shown)
ASSUME LET bad == {n \in DOMAIN TraceLog : LET r == TraceLog[n] IN
                      ~(Envelope \cup Shown[r.event] \subseteq DOMAIN r /\ DOMAIN r \subseteq Allowed \cup Shown[r.event])}
       IN bad = {} \/ Fails("records that lack a field, or have one that nothing compares", {TraceLog[n] : n \in bad})
ASSUME LET bad == {n \in DOMAIN TraceLog : TraceLog[n].start > TraceLog[n].end}
       IN bad = {} \/ Fails("records that end before they start", {TraceLog[n] : n \in bad})

-----------------------------------------------------------------------------

Threads == {TraceLog[n].tid : n \in DOMAIN TraceLog}
\* Each logical thread's records, in its own order: the order of the file.
Traces == [t \in Threads |-> SelectSeq(TraceLog, LAMBDA r : r.tid = t)]
\* By when each record must have been taken.  A later record of the same thread may have a tighter interval.
Deadlines ==
    [t \in Threads |-> [i \in DOMAIN Traces[t] |->
        LET ends == {Traces[t][j].end : j \in i..Len(Traces[t])} IN CHOOSE e \in ends : \A f \in ends : e <= f]]

VARIABLES cur,     \* each thread's next record
          used,    \* how many records have been consumed
          broken   \* the Scenario invariants this order has broken so far, by name

tvars == <<vars, cur, used, broken>>

Begun(t) == t \in Threads /\ cur[t] > 1
Left(t) == t \in Threads /\ cur[t] <= Len(Traces[t])
NextRecord(t) == Traces[t][cur[t]]

\* The threads that may take their next record: none has one that had to be taken before theirs started.
Viable ==
    LET left == {t \in Threads : Left(t)}
        ends == {Deadlines[t][cur[t]] : t \in left}
        first == CHOOSE e \in ends : \A f \in ends : e <= f
    IN {t \in left : NextRecord(t).start <= first}

-----------------------------------------------------------------------------
(* Step records: one action of base each, with what the code showed.  Whether the action wrote the right value is      *)
(* asked of the primed variable; what an atomic operation returned, of the unprimed one.                               *)

\* A call that an interrupt can end.
Blocked(t) ==
    \/ t \in Domains /\ cPc[t] \in {"construct", "starting", "stopping"}
    \/ t \in Stoppers /\ sPc[t] = "stopping"

\* One run of the READY handlers of one domain; tid names the run.  The SDK starts the handlers of all domains of the
\* instance together (PR:259, API:524-549), which is the action, and runs each domain's as a task of its own.  So the
\* first record takes the step, and the records of the other domains find it taken.  `state` is what the domain's
\* manager reports to the handler, `serves` whether the instance answers from its delegate, read in this order.
HandlersRan(r) ==
    LET started == {d \in Domains : cPc[d] = "handlers" /\ slot[d] = slot[r.domain]}
    IN /\ slot[r.domain] # "none"
       /\ mState[slot[r.domain]] = r.state /\ (st = "Active") = r.serves
       /\ IF started # {} THEN \E d \in started : ReadyHandlers(d)
          ELSE readyRan[r.domain] # {} /\ UNCHANGED vars

\* What the getter's caller got, or "delegate" if the getter goes on to the delegate.
Answered(e) == IF ev'[e].pc = "delegate" THEN "delegate" ELSE ev'[e].answer

DeferredStep(r) ==
    LET t == r.tid IN
    CASE r.event = "Bind"           -> Bind(t) /\ slot'[t] = r.manager
      [] r.event = "InitCheck"      -> InitCheck(t) /\ mState[slot[t]] = r.state
      [] r.event = "InitGuard"      -> InitGuard(t) /\ mInited[slot[t]] = r.was
      [] r.event = "Claim"          -> Claim(t) /\ (st = "NotStarted") = r.won
      [] r.event = "LosingRead"     -> LosingRead(t) /\ (st = "Shutdown") = r.shutdown
      [] r.event = "ConstructEnd"   -> ConstructEnd(t)
      [] r.event = "ConstructThrow" -> ConstructThrow(t) /\ st' = r.cell
      \* `mode` is an argument: how the test's delegate is set to behave in this call.
      [] r.event = "StartDelegate"  -> StartDelegate(t) /\ dStartMode' = r.mode
      [] r.event = "DelegateUp"     -> DelegateUp(t)
      [] r.event = "DelegateFails"  -> DelegateFails(t) /\ st' = r.cell
      [] r.event = "Publish"        -> Publish(t) /\ (st = "Constructing") = r.won
      [] r.event = "TeardownStart"  -> TeardownStart(t) /\ dStopMode' = r.mode /\ dShutdowns' = r.calls
      [] r.event = "TeardownEnd"    -> TeardownEnd(t) /\ (dStopMode # "returns") = r.threw
      [] r.event = "StoreReady"     -> StoreReady(t) /\ mState'[slot[t]] = r.state
      [] r.event = "StoreFailed"    -> StoreFailed(t) /\ mState'[slot[t]] = r.state
      [] r.event = "ClearInited"    -> ClearInited(t) /\ mInited'[slot[t]] = r.inited
      [] r.event = "ReadyHandlers"  -> HandlersRan(r)
      [] r.event = "ShutdownSwap"   -> ShutdownSwap(t) /\ st = r.was
      [] r.event = "ShutdownDelegateStart" ->
             ShutdownDelegateStart(t) /\ dStopMode' = r.mode /\ dShutdowns' = r.calls
      [] r.event = "ShutdownDelegateEnd"   -> ShutdownDelegateEnd(t) /\ (sResult'[t] = "threw") = r.threw
      [] r.event = "ShutdownReturn" -> ShutdownReturn(t) /\ (sResult'[t] = "threw") = r.threw
      [] r.event = "Interrupt"      -> Interrupt /\ Blocked(r.thread)
      \* `refused`: the client answered without calling the provider's getter (CL:205-210).
      [] r.event = "EvalState"      -> EvalState(t, r.domain) /\ (ev'[t].mgr \in {"NOT_READY", "FATAL"}) = r.refused
      [] r.event = "EvalHooks"      -> EvalHooks(t) /\ ev'[t].hooks = r.hooks
      [] r.event = "EvalAnswer"     -> EvalAnswer(t) /\ Answered(t) = r.answer
      [] r.event = "EvalDirect"     -> EvalDirect(t) /\ Answered(t) = r.answer
      [] r.event = "EvalDelegate"   -> EvalDelegate(t) /\ Answered(t) = r.answer
      [] r.event = "Read"           -> Read(t, r.call) /\ (st = "Active") = r.ready
      [] OTHER                      -> FALSE

HoconStep(r) ==
    LET t == r.tid IN
    CASE r.event = "ChangeFile"       -> ChangeFile(r.c) /\ file'.v = r.v
      [] r.event = "ChangeProperty"   -> ChangeProperty /\ prop' = r.pv
      [] r.event = "CopyProps"        -> CopyProps(t) /\ copy'[t] = r.pv
      [] r.event = "PublishProps"     -> PublishProps(t)
      \* `found`: the entry a hit returned, or NoConfig.
      [] r.event = "EnterCache"       -> EnterCache(t) /\ r.found = IF cacheLock' = t THEN NoConfig ELSE result'[t]
      [] r.event = "ReadFile"         -> ReadFile(t) /\ parsed'[t] = [v |-> r.v, c |-> r.c]
      [] r.event = "ReadOverrides"    -> ReadOverrides(t) /\ over'[t] = r.pv
      [] r.event = "LastCheck"        -> LastCheck(t) /\ (cacheTok' # cacheTok) = r.adopted
      [] r.event = "PutAndLeave"      -> PutAndLeave(t) /\ cacheLoad' = r.put
      [] r.event = "Install"          -> Install(t) /\ cfg' = r.cfg
      [] r.event = "StoreStateReady"  -> StoreStateReady(t) /\ pstate' = r.state
      [] r.event = "StoreStateError"  -> StoreStateError(t) /\ pstate' = r.state
      [] r.event = "ReturnFromReload" -> ReturnFromReload(t) /\ (rOutcome[t] = "ok") = r.ok
      [] r.event = "AbandonReload"    -> AbandonReload(t)
      [] r.event = "EvalPresent"      -> EvalPresent(t) /\ (hev'[t].pc = "second") = r.present
      [] r.event = "EvalRead"         -> EvalRead(t) /\ hev'[t].answer = [code |-> r.code, v |-> r.v]
      [] OTHER                        -> FALSE

ChannelStep(r) ==
    CASE r.event = "AttachTake"    -> AttachTake(r.ch) /\ r.result = IF aPc'[r.ch] = "mark" THEN "took" ELSE aLast'[r.ch]
      [] r.event = "AttachMark"    -> AttachMark(r.ch) /\ attached'[r.ch] = r.flag
      [] r.event = "DetachClear"   -> DetachClear(r.ch) /\ attached[r.ch] = r.was
      \* Read before the monitor is left: another channel may hold the delegate by then, but not this one.
      [] r.event = "DetachRelease" -> DetachRelease(r.ch) /\ r.holder # r.ch
      [] r.event = "DetachReturn"  -> DetachReturn(r.ch)
      \* `to`: the channel that got the callback, or "none" for an event that was dropped.
      [] r.event = "EmitRead"      -> EmitRead(r.tid) /\ em'[r.tid].to.ch = r.to
      [] r.event = "CallbackStart" -> CallbackStart(r.tid) /\ em[r.tid].to.ch = r.ch
      [] OTHER                     -> FALSE

Step(r) ==
    CASE component = "deferred" -> DeferredStep(r)
      [] component = "hocon"    -> HoconStep(r)
      [] component = "channel"  -> ChannelStep(r)

-----------------------------------------------------------------------------
(* Looks: no step, a condition on the state *)

Look(r) ==
    \* The call that the thread stands for begins.  Needed where its first step is silent: nothing else would say how
    \* early that step can have been.
    CASE r.event = "SawCall"       -> IF r.tid \in Domains THEN cPc[r.tid] = "idle"
                                      ELSE r.tid \in Loaders /\ rPc[r.tid] = "idle"
      \* What ConfigFactory.load() returned, NoConfig if it threw.
      [] r.event = "SawLoaded"     -> rPc[r.tid] \in {"loaded", "failed", "done"} /\ result[r.tid] = r.cfg
      [] r.event = "SawCell"       -> st = r.cell                                     \* stateRef (DP:48)
      [] r.event = "SawManager"    -> slot[r.domain] # "none" /\ mState[slot[r.domain]] = r.state  \* the SDK's state
      [] r.event = "SawDelegate"   -> dShutdowns = r.calls                            \* the delegate's own count
      [] r.event = "SawOutcome"    -> Ended(r.tid) /\ outcome[r.tid] = r.outcome      \* how initialize() ended
      [] r.event = "SawConfig"     -> cfg = r.cfg                                     \* configRef (HP:29)
      [] r.event = "SawState"      -> pstate = r.state                                \* getState (HP:45)
      [] r.event = "SawPublished"  -> snap.pv = r.pv                                  \* the published copy (CI:323)
      [] r.event = "SawAnswer"     -> hev[r.tid].pc = "done" /\ hev[r.tid].answer = [code |-> r.code, v |-> r.v]
      [] r.event = "SawAttachment" -> attachment.ch = r.holder                        \* the delegate's cell (EP:48)
      [] r.event = "SawFlag"       -> attached[r.ch] = r.flag                         \* attached (DC:22)
      [] OTHER                     -> FALSE

-----------------------------------------------------------------------------
(* Silent steps, between the records that bound them.  Each belongs to one thread and is enabled only at that thread's *)
(* program counter, so it happens at most once per call.  One that is the first step of its thread waits for SawCall.  *)

\* Something that is still to come needs d's init task to go on: a record of its own, or a run of READY handlers that it
\* may have started.
Awaited(d) ==
    \/ Left(d)
    \/ \E t \in Threads : Left(t) /\ NextRecord(t).event = "ReadyHandlers" /\ slot[NextRecord(t).domain] = slot[d]

SilentStep ==
    \/ \E d \in Domains : Awaited(d) /\ \/ "Bind" \in Silent /\ Begun(d) /\ Bind(d)
                                        \/ "InitCheck" \in Silent /\ InitCheck(d)
                                        \/ "InitGuard" \in Silent /\ InitGuard(d)
    \* The last step of a failed start.  Only another domain's InitGuard can tell whether it has happened.
    \/ "ClearInited" \in Silent /\ \E d \in Domains : ClearInited(d)
    \* A loader's next record cannot come before the steps that lead to it.  The last record of a load is SawLoaded, or
    \* what reload() does with the result.
    \/ \E r \in Loaders : Begun(r) /\ Left(r) /\
                                  \/ "CopyProps" \in Silent /\ CopyProps(r)
                                  \/ "PublishProps" \in Silent /\ PublishProps(r)
                                  \/ "EnterCache" \in Silent /\ EnterCache(r)
                                  \/ "ReadOverrides" \in Silent /\ ReadOverrides(r)
                                  \/ "LastCheck" \in Silent /\ LastCheck(r)
                                  \/ "PutAndLeave" \in Silent /\ PutAndLeave(r)

-----------------------------------------------------------------------------

TraceEnd == used = Len(TraceLog)

\* A failed start whose last step is silent.  Nothing has to follow it, so it is taken after the last record if need be.
Pending == "ClearInited" \in Silent /\ \E d \in Domains : cPc[d] = "clear"

\* Register 0: the most records any behaviour consumed.
ASSUME TLCSet(0, 0)

\* The Scenario invariants of base that the current state breaks.  The code breaks each of them on some run.
Breaks ==
    LET Name(holds, name) == IF holds THEN {} ELSE {name}
    IN UNION {Name(NoMissingAsGeneral, "NoMissingAsGeneral"), Name(AnswerFromOneConfig, "AnswerFromOneConfig"),
              Name(ConfigNeverOlder, "ConfigNeverOlder"), Name(ReloadSeesFileChange, "ReloadSeesFileChange"),
              Name(ReloadSeesPropertyChange, "ReloadSeesPropertyChange"),
              Name(LastReturnedSuccessIsReady, "LastReturnedSuccessIsReady"),
              Name(NoOlderFailureOverSuccess, "NoOlderFailureOverSuccess"),
              Name(ReadyImpliesServing, "ReadyImpliesServing"), Name(SettledReadyServes, "SettledReadyServes"),
              Name(ReadyHandlersOnlyWhenServing, "ReadyHandlersOnlyWhenServing"),
              Name(HooksMatchAnswer, "HooksMatchAnswer"), Name(OvertakenInitIsFatal, "OvertakenInitIsFatal"),
              Name(NoInitAfterShutdown, "NoInitAfterShutdown"), Name(NoEventAfterDetach, "NoEventAfterDetach")}

TraceInit == Init /\ cur = [t \in Threads |-> 1] /\ used = 0 /\ broken = {}

Consume(t) ==
    /\ cur' = [cur EXCEPT ![t] = @ + 1]
    /\ used' = used + 1
    /\ IF TLCGet(0) < used' THEN TLCSet(0, used') ELSE TRUE

\* A look that holds is taken at once.  It changes nothing but its own cursor, so an order that takes it later is still
\* there with the look moved forward, and no other thread has to wait longer.
TraceNext ==
    IF TraceEnd /\ ~Pending THEN UNCHANGED tvars
    ELSE LET able == Viable
             looks == {t \in able : Look(NextRecord(t))}
         IN /\ IF looks # {}
               THEN Consume(CHOOSE t \in looks : TRUE) /\ UNCHANGED vars
               ELSE \/ \E t \in able : Step(NextRecord(t)) /\ Consume(t)
                    \/ SilentStep /\ UNCHANGED <<cur, used>>
            /\ broken' = broken \cup Breaks'

TraceSpec == TraceInit /\ [][TraceNext]_tvars

TraceMatched ==
    LET most == TLCGet(0) IN
    \/ Len(TraceLog) > 0 /\ most >= Len(TraceLog)
    \/ PrintT(<<"TRACE REJECTED: records consumed", most, "of", Len(TraceLog)>>) /\ FALSE

\* What a rejected trace got stuck on: add it to Trace.cfg's INVARIANTS with Stuck set to the count printed above, and
\* TLC shows a state that consumed that many records.
CONSTANT Stuck
NotStuck == used < Stuck

\* What must hold on every real run: MC.cfg's invariants.  Those that the code breaks are in Breaks instead.
TraceInvariants ==
    /\ TypeOK
    /\ OneConstruction /\ ActiveIsServing
    /\ AtMostOneShutdown /\ BuiltDelegateDownAtRest /\ NoEvaluationAfterShutdown /\ HandOverConsistent
    /\ CacheLockHeld /\ ServedConfigIsWhole
    /\ LastStoredSuccessIsReady /\ FailedReloadKeepsConfig
    /\ ChannelMonitorHeld /\ DetachedMeansGone
    /\ OneOwner /\ LoserNeverDetachesWinner /\ ExactlyOneWins

\* For confirming a finding.  Added to the INVARIANTS it always holds, and prints the Scenario invariants that each
\* accepted order broke on its way: a finding that is in every line does not depend on how TLC orders the records.
ShowBroken == TraceEnd /\ ~Pending => PrintT("BROKEN " \o ToString(broken))

\* For D-8 and D-11, which are calls that never end: violated when the trace ends in the middle of a call into the
\* instance.  What the SDK does before and after such a call does not count.
EveryCallEnded ==
    TraceEnd => /\ \A d \in Domains : cPc[d] \notin {"claim", "lose"} \cup ConstructionPcs
                /\ \A s \in Stoppers : sPc[s] \in {"idle", "done"}

=============================================================================
