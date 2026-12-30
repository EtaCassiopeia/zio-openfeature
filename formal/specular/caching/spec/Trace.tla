------------------------------- MODULE Trace -------------------------------
(***************************************************************************)
(* Trace validation for base.tla: one run of the real CachingProvider,     *)
(* recorded from the test side only (instrumentation-spec.md).             *)
(*                                                                         *)
(* Category B.  A record has a logical thread (tid) and an interval        *)
(* [start, end].  An evaluation, a callback of the delegate's emitter, the *)
(* wrapper's lane, a direct invalidateAll, a shutdown() and an             *)
(* initialize() call are each one logical thread, whatever JVM threads     *)
(* they run on: each is sequential.  TLC searches for an order of the      *)
(* records that the intervals allow and base.tla can take.                 *)
(*                                                                         *)
(*   - A STEP record is one action of base, of the same name, taken inside *)
(*     its interval.                                                       *)
(*   - A CHECK record takes no step: it states what the code showed.       *)
(*   - A SILENT step has no record.  The records around it bound it.  In a *)
(*     `full` trace (the harness's) only an entry's expiry is silent, and  *)
(*     every record carries all the fields of its row in Shown.            *)
(*                                                                         *)
(* Acceptance is existential: a trace is accepted when SOME behaviour      *)
(* consumes every record.  Orders that did not happen end early, by        *)
(* design, so a temporal <>(all consumed) over all behaviours would reject *)
(* accepted traces.  Trace.cfg therefore checks the POSTCONDITION          *)
(* TraceMatched.  Run it with one worker (TLC's default): the              *)
(* postcondition reads that worker's register.                             *)
(***************************************************************************)
EXTENDS base, Json, IOUtils

\* The trace: the JSON environment variable, else the default location.
JsonFile == IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON ELSE "../out/traces/trace.ndjson"

Lines == ndJsonDeserialize(JsonFile)
TraceLog == SelectSeq(Lines, LAMBDA r : r.tag = "trace")

\* The run's settings: an optional line with "tag": "config".
ConfigLines == SelectSeq(Lines, LAMBDA r : r.tag = "config")
Setting(name, default) ==
    IF Len(ConfigLines) > 0 /\ name \in DOMAIN ConfigLines[1] THEN ConfigLines[1][name] ELSE default

Expires == Setting("expires", FALSE)   \* the ttl is short enough for an entry to expire during the run
Evicts  == Setting("evicts", FALSE)    \* maxEntries is small enough for this key to be evicted during the run
\* Every step but Expire has a record.  FALSE for the older recordings in trace-fixtures/, which leave out the steps of
\* SilentStep and some of the fields.
Full    == Setting("full", FALSE)
\* The wrapper had been initialized before the recording began; else the run records its initialize() calls, if any.
Attached == Setting("attached", FALSE)

-----------------------------------------------------------------------------
(* Constants computed from the trace (Trace.cfg substitutes them) *)

Records(name) == {n \in DOMAIN TraceLog : TraceLog[n].event = name}
Tids(name) == {TraceLog[n].tid : n \in Records(name)}

\* TLC evaluates a constant definition once, but one that Trace.cfg substitutes for a constant each time it is used: so
\* those only read this record.
Given ==
    [callers |-> Tids("CStart"), directs |-> Tids("DirectBump"), stoppers |-> Tids("StopStart"),
     initers |-> Tids("InitStart"), emits |-> Cardinality(Records("DelegateEmit")),
     kinds |-> {TraceLog[n].kind : n \in Records("DelegateEmit")}, changes |-> Cardinality(Records("Change")),
     attached |-> Attached]

TrCallers       == Given.callers
TrMaxEmits      == Given.emits
TrEmitKinds     == Given.kinds
TrMaxChanges    == Given.changes
TrDirects       == Given.directs
TrStoppers      == Given.stoppers
TrIniters       == Given.initers
TrStartAttached == Given.attached

-----------------------------------------------------------------------------

Threads == {TraceLog[n].tid : n \in DOMAIN TraceLog}
\* Each logical thread's records, in its own order.
Traces == [t \in Threads |-> SelectSeq(TraceLog, LAMBDA r : r.tid = t)]

VARIABLES cur,     \* each thread's next record
          used,    \* how many records have been consumed
          broken   \* the Scenario invariants this order has broken so far, by name

tvars == <<vars, cur, used, broken>>

Left(t) == cur[t] <= Len(Traces[t])
NextRecord(t) == Traces[t][cur[t]]
Begun(t) == cur[t] > 1

\* The threads that may take their next record: no other thread's next record ended before theirs started.
Viable ==
    LET left == {t \in Threads : Left(t)}
        ends == {NextRecord(t).end : t \in left}
        first == CHOOSE e \in ends : \A f \in ends : e <= f
    IN {t \in left : NextRecord(t).start <= first}

-----------------------------------------------------------------------------
(* The fields of a full trace's records, besides tag, event, tid, start and end *)

Answer == {"res", "pv", "by"}
Shown ==
    "Change" :> {"pv"} @@ "DelegateEmit" :> {"n", "kind", "says"} @@ "EmitDropped" :> {} @@
    "EvReceive" :> {"n", "kind"} @@ "EvBump" :> {"n", "from", "upto"} @@ "EvClear" :> {"n"} @@
    "EvEnqueue" :> {"n", "accepted"} @@ "LaneSend" :> {"n", "kind"} @@ "CStart" :> {"gen", "upto"} @@
    "CGet" :> {"saw", "of"} @@ "CExpired" :> {"removed"} @@ "CEval" :> Answer @@ "CWrite" :> (Answer \cup {"was"}) @@
    "CAwait" :> Answer @@ "CTail" :> (Answer \cup {"drops", "was"}) @@ "CInterrupted" :> {"was"} @@
    "CRetry" :> {"was"} @@ "CRetryEval" :> Answer @@ "EvalEnd" :> {"res", "pv", "ran"} @@ "Evict" :> {"gen", "was"} @@
    "DirectBump" :> {"from", "upto"} @@ "DirectClear" :> {} @@ "StopStart" :> {} @@
    "StopEnter" :> {"first", "released", "ran"} @@ "StopLaneClose" :> {"open"} @@ "StopDrain" :> {"queue"} @@
    "StopBump" :> {"from", "upto"} @@ "StopClear" :> {} @@ "StopDelegateEnter" :> {"down"} @@
    "StopDelegateReturn" :> {"down"} @@ "StopSuper" :> {"down"} @@ "StopEnd" :> {} @@ "InitStart" :> {} @@
    "InitAttach" :> {"refused", "took"} @@ "InitDelegateEnter" :> {"ready", "down"} @@
    "InitDelegateReturn" :> {"ready"} @@ "InitEnd" :> {"refused"} @@ "Probe" :> {"gen", "held"} @@
    "Entry" :> {"gen", "is"} @@ "Channel" :> {"attached"} @@ "Queue" :> {"queue"}

Partial == {n \in DOMAIN TraceLog : /\ TraceLog[n].event \in DOMAIN Shown
                                    /\ ~(Shown[TraceLog[n].event] \subseteq DOMAIN TraceLog[n])}
ASSUME Full => (Partial = {} \/ (PrintT(<<"TRACE: records without all their fields", Partial>>) /\ FALSE))

Has(r, f) == f \in DOMAIN r
Is(r, f, v) == Has(r, f) => r[f] = v

-----------------------------------------------------------------------------
(* Step records: one action of base each, with the fields the code showed *)

\* What cache.get reads from the map (CGet's four cases).
Reads(c) == LET entry == map[ck[c]] IN IF entry.st = "complete" /\ entry.old THEN "old" ELSE entry.st

\* An entry as a record names it: a pending one by whose lookup it waits for, a complete one by who evaluated it.
Entry(k) ==
    [st |-> map[k].st, of |-> CASE map[k].st = "absent" -> "none" [] map[k].st = "pending" -> map[k].owner
                                [] map[k].st = "complete" -> map[k].exit.by]

\* The outcome in hand is the one the record names: which kind, of which version, from whose evaluation.
Is3(r, x) == Is(r, "res", x.res) /\ Is(r, "pv", x.pv) /\ Is(r, "by", x.by)

\* `from` was read once the thread's previous step had ended, `upto` right before it cleared the map.
Bumped(r) == Has(r, "from") => epoch' \in (r.from + 1)..r.upto

Step(r) ==
    CASE r.event = "Change"             -> Change /\ pv' = r.pv
      \* `n` numbers the emissions in the order of their emit() calls; `says` is the delegate's version at the call.
      [] r.event = "DelegateEmit"       -> DelegateEmit(r.n, r.kind) /\ (r.kind = "config" => em'[r.n].says = r.says)
      \* `kind` is the event the wrapper was called back with, or its handlers were given.
      [] r.event = "EvReceive"          -> Is(r, "kind", em[r.n].kind) /\ EvReceive(r.n)
      [] r.event = "EvBump"             -> EvBump(r.n) /\ Bumped(r)
      [] r.event = "EvClear"            -> EvClear(r.n)
      \* Whether the lane's executor took the event.
      [] r.event = "EvEnqueue"          -> EvEnqueue(r.n) /\ Is(r, "accepted", laneQ' # laneQ)
      [] r.event = "LaneSend"           -> LaneSend /\ sent'[Len(sent')] = r.n /\ Is(r, "kind", em[r.n].kind)
      \* `gen` and `upto` are currentGeneration before the call and once its key is built, or both the key's own.
      [] r.event = "CStart"             -> CStart(r.tid) /\ ck'[r.tid] \in r.gen..r.upto
      [] r.event = "CGet"               -> Reads(r.tid) = r.saw /\ Is(r, "of", Entry(ck[r.tid]).of) /\ CGet(r.tid)
      \* Whether map.remove(k, value) found the value it had read.
      [] r.event = "CExpired"           -> Is(r, "removed", Reads(r.tid) = "old") /\ CExpired(r.tid)
      [] r.event = "CEval"              -> CEval(r.tid, r.res) /\ Is3(r, got'[r.tid])
      \* What it wrote, and the entry it replaced.
      [] r.event = "CWrite"             -> Is(r, "was", Entry(ck[r.tid])) /\ CWrite(r.tid) /\ Is3(r, got[r.tid])
      [] r.event = "CAwait"             -> CAwait(r.tid) /\ Is3(r, got'[r.tid])
      \* The result the caller holds: its own, a hit's or the joined lookup's.  `drops`: it called cache.invalidate.
      [] r.event = "CTail"              -> /\ Is3(r, got[r.tid]) /\ Is(r, "drops", got[r.tid].res # "ok")
                                           /\ got[r.tid].res # "ok" => Is(r, "was", Entry(ck[r.tid]))
                                           /\ CTail(r.tid)
      [] r.event = "CInterrupted"       -> Is(r, "was", Entry(ck[r.tid])) /\ CInterrupted(r.tid)
      [] r.event = "CRetry"             -> Is(r, "was", Entry(ck[r.tid])) /\ CRetry(r.tid)
      [] r.event = "CRetryEval"         -> CRetryEval(r.tid, r.res) /\ Is3(r, got'[r.tid])
      [] r.event = "Evict"              -> r.was = Entry(r.gen) /\ Evict(r.gen)
      [] r.event = "DirectBump"         -> DirectBump(r.tid) /\ Bumped(r)
      [] r.event = "DirectClear"        -> DirectClear(r.tid)
      \* `first`: this call does the work.  `released`: it detached the delegate's channel.  `ran`: shutdownRan after it.
      [] r.event = "StopEnter"          -> /\ StopEnter(r.tid)
                                           /\ IF Full THEN /\ r.first = (spc'[r.tid] # "skipped")
                                                           /\ r.released = (attached' # attached) /\ r.ran = shutdownRan'
                                              ELSE attached /\ ~attached'
      [] r.event = "StopLaneClose"      -> StopLaneClose(r.tid) /\ laneOpen' = r.open
      [] r.event = "StopDrain"          -> StopDrain(r.tid) /\ laneQ' = r.queue
      [] r.event = "StopBump"           -> StopBump(r.tid) /\ Bumped(r)
      [] r.event = "StopClear"          -> StopClear(r.tid)
      \* `down`: the provider's emitter has terminated, which is what the SDK's shutdown() does; `ready`: its state.
      [] r.event = "StopDelegateEnter"  -> Is(r, "down", dshut = "done") /\ StopDelegateEnter(r.tid)
      [] r.event = "StopDelegateReturn" -> StopDelegateReturn(r.tid) /\ Is(r, "down", dshut' = "done")
      [] r.event = "StopSuper"          -> StopSuper(r.tid) /\ r.down          \* the wrapper's own emitter
      \* `took`: it attached the delegate's channel.
      [] r.event = "InitAttach"         -> /\ InitAttach(r.tid)
                                           /\ IF Full THEN /\ r.refused = (ipc'[r.tid] = "refused")
                                                           /\ r.took = (attached' # attached)
                                              ELSE ~attached /\ attached'
      [] r.event = "InitDelegateEnter"  -> /\ Is(r, "ready", dinit = "done") /\ Is(r, "down", dshut = "done")
                                           /\ InitDelegateEnter(r.tid)
      [] r.event = "InitDelegateReturn" -> InitDelegateReturn(r.tid) /\ Is(r, "ready", dinit' = "done")
      [] OTHER                          -> FALSE

StepEvents == {"Change", "DelegateEmit", "EvReceive", "EvBump", "EvClear", "EvEnqueue", "LaneSend", "CStart", "CGet",
               "CExpired", "CEval", "CWrite", "CAwait", "CTail", "CInterrupted", "CRetry", "CRetryEval", "Evict",
               "DirectBump", "DirectClear", "StopEnter", "StopLaneClose", "StopDrain", "StopBump", "StopClear",
               "StopDelegateEnter", "StopDelegateReturn", "StopSuper", "InitAttach", "InitDelegateEnter",
               "InitDelegateReturn"}

-----------------------------------------------------------------------------
(* Check records: no step, a condition on the state *)

\* CachingProvider.probe: zio-cache's `contains` for this flag under epoch k, pending or complete and not expired.
Held(k) == map[k].st = "pending" \/ (map[k].st = "complete" /\ ~map[k].old)

\* The calling thread was interrupted while it waited for another's lookup, and threw.  What became of its fiber is in
\* the fiber's own records, which may still be to come: ZIO's run waits for the fiber (RT:145), but a second interrupt
\* cuts that wait short, and attemptBlockingInterrupt (a circuit breaker's evaluation timeout) goes on interrupting.
Interrupted(c) == joined[c] # NoOne /\ ~ran[c] /\ cpc[c] \in {"await", "tail", "retry", "ret"}

Check(r) ==
    /\ CASE r.event = "EvalEnd"     -> IF r.res = "interrupted" THEN Interrupted(r.tid) /\ ~r.ran
                                       ELSE /\ Returned(r.tid) /\ got[r.tid].res = r.res /\ got[r.tid].pv = r.pv
                                            /\ ran[r.tid] = r.ran
         [] r.event = "EmitDropped" -> ~attached                     \* emit() returned Awaitable.FINISHED
         [] r.event = "StopStart"   -> spc[r.tid] = "enter"
         [] r.event = "StopEnd"     -> StopReturned(r.tid)
         [] r.event = "InitStart"   -> ipc[r.tid] = "attach"
         [] r.event = "InitEnd"     -> ipc[r.tid] = IF r.refused THEN "refused" ELSE "ret"
         \* currentGeneration, and whether the key is held under that epoch.
         [] r.event = "Probe"       -> epoch = r.gen /\ (Held(epoch) <=> r.held)
         [] r.event = "Entry"       -> r.is = Entry(r.gen)           \* zio-cache's map under one epoch
         [] r.event = "Channel"     -> r.attached = attached         \* the delegate's attachment
         \* The lane's executor queue.  Its thread may have taken the next event and not yet handed it on.
         [] r.event = "Queue"       -> laneQ = r.queue \/ (laneQ # << >> /\ Tail(laneQ) = r.queue)
         [] OTHER                   -> FALSE
    /\ UNCHANGED vars

CheckEvents == {"EvalEnd", "EmitDropped", "StopStart", "StopEnd", "InitStart", "InitEnd", "Probe", "Entry", "Channel",
                "Queue"}

-----------------------------------------------------------------------------
(* Silent steps, between the records that bound them *)

\* A record that can be next needs the entry under epoch k expired.  Expiring it any earlier would only take choices away.
Lapsed(k) ==
    \E t \in Viable : LET r == NextRecord(t) IN
        \/ r.event = "CGet" /\ r.saw = "old" /\ ck[t] = k
        \/ r.event = "Probe" /\ ~r.held /\ epoch = k

SilentStep ==
    \/ \E k \in Epochs : Expires /\ Lapsed(k) /\ Expire(k)
    \/ /\ ~Full
       \* Between the detach and the invalidation, and after the delegate's shutdown(): the lane and super.shutdown().
       /\ \/ \E s \in Stoppers : Begun(s) /\ (StopLaneClose(s) \/ StopDrain(s) \/ StopSuper(s))
          \* A later shutdown() call, a refused initialize(), or one that finds the channel taken.
          \/ \E s \in Stoppers : Begun(s) /\ ~attached /\ StopEnter(s)
          \/ \E i \in Initers : Begun(i) /\ (shutdownRan \/ attached) /\ InitAttach(i)
          \/ \E k \in Epochs : Evicts /\ Evict(k)

-----------------------------------------------------------------------------

Unknown == {TraceLog[n].event : n \in DOMAIN TraceLog} \ (StepEvents \cup CheckEvents)
ASSUME Unknown = {} \/ PrintT(<<"TRACE: events Trace.tla does not know", Unknown>>)

TraceEnd == used = Len(TraceLog)

\* Register 0: the most records any behaviour consumed.
ASSUME TLCSet(0, 0)

\* The Scenario invariants of base that the current state breaks.  The code breaks each of them on some run (D-1 to D-5).
Breaks ==
    LET Name(holds, name) == IF holds THEN {} ELSE {name}
    IN Name(SingleFlight, "SingleFlight") \cup Name(CachedReadsNeverGoBack, "CachedReadsNeverGoBack")
       \cup Name(NoCacheAcrossShutdown, "NoCacheAcrossShutdown") \cup Name(ShutdownWaits, "ShutdownWaits")
       \cup Name(NothingReemittedAfterShutdown, "NothingReemittedAfterShutdown")
       \cup Name(NoInitAfterShutdown, "NoInitAfterShutdown")

TraceInit == Init /\ cur = [t \in Threads |-> 1] /\ used = 0 /\ broken = {}

Consume(t) ==
    /\ Step(NextRecord(t)) \/ Check(NextRecord(t))
    /\ cur' = [cur EXCEPT ![t] = @ + 1]
    /\ used' = used + 1
    /\ IF TLCGet(0) < used' THEN TLCSet(0, used') ELSE TRUE

\* A joiner's wake-up, the end of an evaluation that keeps its result, and its return touch only their own caller and
\* depend on nothing that can still change: they commute with every other step, so one is taken as soon as it can be.
Own(t) ==
    LET r == NextRecord(t) IN
    \/ r.event = "CAwait" /\ cpc[t] = "await" /\ promise[joined[t]] # NoExit
    \/ r.event = "CTail" /\ cpc[t] = "tail" /\ got[t].res = "ok"
    \/ r.event = "EvalEnd" /\ Returned(t)

TraceNext ==
    IF TraceEnd THEN UNCHANGED tvars
    ELSE LET able == Viable
             own == {t \in able : Own(t)}
         IN /\ IF own # {}
               THEN Consume(CHOOSE t \in own : TRUE)
               ELSE \/ \E t \in able : Consume(t)
                    \/ SilentStep /\ UNCHANGED <<cur, used>>
            /\ broken' = broken \cup Breaks'

TraceSpec == TraceInit /\ [][TraceNext]_tvars

\* What TLC tells states apart by.  Once an evaluation's records are all consumed, only its answer and what the End*
\* checks below ask of it matter; without this, each order its first steps could have had would multiply the states of
\* the rest of the trace.  `received` is read by one of base's witnesses only.
TraceView ==
    <<delegateVars, em, laneOpen, laneQ, sent, sentLate, cacheVars, directVars, stopVars, initVars, cpc, late, cur, broken,
      [c \in Callers |-> IF Returned(c) /\ ~Left(c)
                         THEN <<ran[c], got[c], got[c].pv >= newest[c]>>
                         ELSE <<ran[c], got[c], ck[c], joined[c], floor[c], newest[c]>>]>>

TraceMatched ==
    LET most == TLCGet(0) IN
    \/ Len(TraceLog) > 0 /\ most >= Len(TraceLog)
    \/ PrintT(<<"TRACE REJECTED: records consumed", most, "of", Len(TraceLog)>>) /\ FALSE

\* What a rejected trace got stuck on: add it to Trace.cfg's INVARIANTS with Stuck set to the count printed above, and
\* TLC shows a state that consumed that many records.
CONSTANT Stuck
NotStuck == used < Stuck

\* What must hold on every real run.  The Scenario invariants are left out: the code breaks them (D-1 to D-5).
TraceInvariants ==
    /\ TypeOK /\ OneShutdownRuns
    /\ NoStaleAfterInvalidate /\ NoCachedFailure /\ JoinersGetARun
    /\ InvalidateBeforeReemit /\ ReemitInReceivedOrder

\* For confirming a finding: the whole trace is consumed in a state that breaks its invariant.  Add one to Trace.cfg's
\* INVARIANTS and expect it violated.
EndReadsNeverGoBack      == TraceEnd => CachedReadsNeverGoBack         \* D-1, D-2
EndNothingReemittedLate  == TraceEnd => NothingReemittedAfterShutdown  \* D-3
EndNoLateInit            == TraceEnd => NoInitAfterShutdown            \* D-4
EndNoCacheAcrossShutdown == TraceEnd => NoCacheAcrossShutdown          \* D-5

\* The stronger form, over every order the trace allows: added to the INVARIANTS (it always holds), it prints the Scenario
\* invariants that each order broke on its way to the end.
ShowBroken == TraceEnd => PrintT(<<"BROKEN", broken>>)
=============================================================================
