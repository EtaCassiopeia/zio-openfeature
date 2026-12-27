------------------------------- MODULE Trace -------------------------------
(***************************************************************************)
(* Trace validation for base.tla: could the model have done what a         *)
(* recorded run of the chain did?  instrumentation-spec.md defines the     *)
(* records.                                                                *)
(*                                                                         *)
(* Order.  The log has one sequence number (TraceProbe.scala), so there is *)
(* one cursor, not the interval per thread that is usual for concurrent    *)
(* code.  The number is exact: the recorder takes it together with the     *)
(* chain's status and the members' flags under one lock, and holds that    *)
(* lock across the recorded effect if the effect cannot block.  A call     *)
(* that can block has a record before it and another one after it.         *)
(*                                                                         *)
(* What is recorded.  Only what a test sees without touching the main      *)
(* code: the calls to the chain and to its members, the events, getState,  *)
(* and by reflection the chain's fields.  The chain's own steps show where *)
(* the chain runs code of the test right after them, on the same thread    *)
(* (instrumentation-spec.md, 2.3).  That is exact only while the test      *)
(* holds the other threads, so each log says whether it has these records. *)
(* Every other step is silent.  A silent step is always the next step of a *)
(* thread inside a recorded call, or the handling of a recorded event, so  *)
(* between two records there are few.  TLC tries their orders, and the     *)
(* state in the records that follow rules out the wrong ones.              *)
(*                                                                         *)
(* Runs with one worker, breadth first: TLC's defaults (see Stuck).        *)
(***************************************************************************)
EXTENDS base, Json, IOUtils

JsonFile == IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON ELSE "../out/traces/trace.ndjson"

TraceLog == ndJsonDeserialize(JsonFile)

Records(point) == {k \in 1..Len(TraceLog) : TraceLog[k].point = point}

\* Every value in the log is a string, except the sequence number.
Num(s)      == CHOOSE n \in 0..Len(TraceLog) : ToString(n) = s
BoolName(b) == IF b THEN "true" ELSE "false"

----------------------------------------------------------------------------
(* The setting of the run, which Trace.cfg substitutes for the constants of base.tla.  The log starts with one Member *)
(* record per position of the chain's list, in list order, and a Begin record.                                         *)

TrListing == {Num(TraceLog[k].arg) : k \in Records("Member")}
Begin     == TraceLog[Cardinality(TrListing) + 1]

MembersWhose(field, value) == {Num(TraceLog[i].member) : i \in {j \in TrListing : TraceLog[j][field] = value}}

TrMemberAt      == [i \in TrListing |-> Num(TraceLog[i].member)]
TrEventMember   == MembersWhose("kind", "events")
TrHeldElsewhere == MembersWhose("holder", "other")
TrAttachThrows  == MembersWhose("attach", "throws")
TrPoolSize      == Num(Begin.pool)
TrStrategy      == Begin.strategy

\* Whether the records also carry the chain's private fields, which a test can read only by reflection.
Internals == Begin.internals = "read"

HeaderSays(field, value) == field \in DOMAIN Begin /\ Begin[field] = value

\* Whether the recorder tells apart what a caller and a member cannot: a shutdown() that was absorbed and an initialize()
\* that was cancelled have records of their own, and so has the read of what was captured for an evaluation.
OutcomesNamed == HeaderSays("outcomes", "named")

\* Whether the chain's own steps have records.  A step that always has one is then never silent.
StepsRecorded == HeaderSays("steps", "recorded")

\* The callers and evaluations that occur.
TrOwner      == {TraceLog[k].arg : k \in Records("ShutCall")}
TrDirectEval == {TraceLog[k].arg : k \in Records("EvalDirect")}
TrEval       == {TraceLog[k].arg : k \in Records("EvalCapture")} \cup TrDirectEval
TrThreadOf   ==
    [e \in TrEval |->
        TraceLog[CHOOSE k \in Records("EvalCapture") \cup Records("EvalDirect") : TraceLog[k].arg = e].thread]

ASSUME HeaderComesFirst ==
    /\ \A i \in TrListing : TraceLog[i].point = "Member" /\ TraceLog[i].arg = ToString(i)
    /\ Records("Begin") = {Cardinality(TrListing) + 1}
    /\ Begin.internals \in {"read", "unread"}
    /\ "outcomes" \in DOMAIN Begin => Begin.outcomes = "named"
    /\ "steps" \in DOMAIN Begin => Begin.steps \in {"recorded", "silent"}
ASSUME InSequence == \A k \in 2..Len(TraceLog) : TraceLog[k - 1].seq < TraceLog[k].seq

----------------------------------------------------------------------------
VARIABLES
    l,          \* the next record to match, by its line in the log
    absorbed,   \* owner threads whose absorbed shutdown() has returned, but not yet recorded that it has
    steps       \* the length of this behaviour

traceVars == <<vars, l, absorbed, steps>>

Step == TraceLog[l]
Is(point) == l <= Len(TraceLog) /\ Step.point = point

\* The member a record is about.
Arg == Num(Step.arg)

\* TLC's registers: the furthest any behaviour has come, as a value of l, and the length of the longest one.  Each worker
\* has registers of its own, so there may be only one.
ASSUME TLCSet(1, 1) /\ TLCSet(2, 0)
ASSUME OneWorkerBreadthFirst == TLCGet("config").worker = 1 /\ TLCGet("config").mode = "bfs"

Count ==
    /\ steps' = steps + 1
    /\ IF l' > TLCGet(1) THEN TLCSet(1, l') ELSE TRUE
    /\ IF steps' > TLCGet(2) THEN TLCSet(2, steps') ELSE TRUE

----------------------------------------------------------------------------
(* What every record after the header carries, read under the recorder's lock: getState, whether each member is up,    *)
(* who holds its channel and, if Internals, the chain's private fields.  All of it is compared with the state that the *)
(* record's step leaves.  The fields of single records are compared in their wrappers.                                 *)

HolderName(h) == IF h = Free THEN "free" ELSE IF h = Other THEN "other" ELSE "chain"

ValidatePostState ==
    /\ Step.state = chainState'                                                       \* :139
    /\ \A m \in Member : Step["up" \o ToString(m)] = BoolName(up'[m])
    /\ \A m \in EventMember : Step["holder" \o ToString(m)] = HolderName(channel'[m])  \* EventProvider.java:48
    /\ Internals =>
          /\ Step.running = BoolName(running')                                           \* :73
          /\ Step.shutDown = BoolName(shutDown')                                         \* :75
          /\ \A i \in Listing :
                /\ Step["child" \o ToString(i)] = childStates'[i]                        \* :71
                /\ Step["attached" \o ToString(i)] = BoolName(attachedTo'[i])            \* :74

ConsumeWith(newAbsorbed) ==
    /\ ValidatePostState
    /\ l' = l + 1
    /\ absorbed' = newAbsorbed
    /\ Count

Consume == ConsumeWith(absorbed)

----------------------------------------------------------------------------
(* Recorded steps, one wrapper per record. *)

\* The initializing thread.
TInitCall        == Is("InitCall")        /\ InitCall        /\ Consume
TInitAttach      == Is("InitAttach")      /\ InitAttach      /\ MemberAt[initAt] = Arg /\ Consume
TInitAttachHeld  == Is("InitAttachHeld")  /\ InitAttachHeld  /\ MemberAt[initAt] = Arg /\ Consume
TInitAttachThrow == Is("InitAttachThrow") /\ InitAttachThrow /\ MemberAt[initAt] = Arg /\ Consume
TInitUndoDetach  == Is("InitUndoDetach")  /\ InitUndoDetach  /\ MemberAt[initAt] = Arg /\ Consume
TInitInterrupt   == Is("InitInterrupt")   /\ InitInterrupted /\ Consume
TInitReturn      == Is("InitReturn")      /\ InitReturn      /\ Consume
TInitThrow       == Is("InitThrow")       /\ InitThrow       /\ Consume

\* Its steps between these.
TInitReset        == Is("InitReset")        /\ InitReset        /\ Consume
TInitClear        == Is("InitClear")        /\ InitClear        /\ Consume
TInitKeep         == Is("InitKeep")         /\ InitKeep         /\ MemberAt[initAt] = Arg /\ Consume
TInitRecord       == Is("InitRecord")       /\ InitRecord       /\ MemberAt[initAt] = Arg /\ Consume
TInitUndoUnrecord == Is("InitUndoUnrecord") /\ InitUndoUnrecord /\ MemberAt[initAt] = Arg /\ Consume
TInitUndoSkip     == Is("InitUndoSkip")     /\ InitUndoSkip     /\ MemberAt[initAt] = Arg /\ Consume
TInitPoolStart    == Is("InitPoolStart")    /\ InitPoolStart    /\ Consume
TInitAllDone      == Is("InitAllDone")      /\ InitAllDone      /\ Consume
TInitSomeFailed   == Is("InitSomeFailed")   /\ InitSomeFailed   /\ Consume
TInitCancel       == Is("InitCancel")       /\ InitCancel       /\ MemberAt[initAt] = Arg /\ Consume
TInitFinal        == Is("InitFinal")        /\ InitFinal        /\ Consume

\* The members' initialize().  A member cannot tell whether its call was cancelled: unless the recorder names the
\* outcome, both cases have one record.
CancelledReturnOf(m) == \E o \in orphans : MemberAt[o[2]] = m /\ CancelledInitReturn(o)
CancelledThrowOf(m)  == \E o \in orphans : MemberAt[o[2]] = m /\ CancelledInitThrow(o)
TMemberInitEnter  == Is("MemberInitEnter") /\ (\E i \in ListingsOf(Arg) : MemberInitEnter(i)) /\ Consume
TMemberInitReturn ==
    /\ Is("MemberInitReturn")
    /\ \/ \E i \in ListingsOf(Arg) : MemberInitReturn(i)
       \/ ~OutcomesNamed /\ CancelledReturnOf(Arg)
    /\ Consume
TMemberInitThrow ==
    /\ Is("MemberInitThrow")
    /\ \/ \E i \in ListingsOf(Arg) : MemberInitThrow(i)
       \/ ~OutcomesNamed /\ CancelledThrowOf(Arg)
    /\ Consume
TCancelledInitReturn == Is("CancelledInitReturn") /\ CancelledReturnOf(Arg) /\ Consume
TCancelledInitThrow  == Is("CancelledInitThrow")  /\ CancelledThrowOf(Arg)  /\ Consume

\* The calls to shutdown().  A caller cannot tell whether its call was absorbed: unless the recorder names the outcome,
\* both cases have one record.  The record comes after the return.  If a new initialize has reset the flag in between,
\* the absorbed call can only have ended before that (SShutAbsorbed), and the record is all that is left of it.
TShutCall == Is("ShutCall") /\ ShutCall(Step.arg) /\ Consume
AbsorbedCall(o) ==
    /\ Step.error = "" /\ Step.interrupted = "false"
    /\ \/ ShutAbsorbed(o) /\ Consume
       \/ o \in absorbed /\ UNCHANGED vars /\ ConsumeWith(absorbed \ {o})
TShutReturn ==
    /\ Is("ShutReturn")
    /\ Step.arg \in Owner
    /\ LET o == Step.arg
       IN  \/ /\ ShutReturn(o)
              /\ Step.error = IF ShutThrows(o) THEN ToString(MemberAt[Min(failed[o])]) ELSE ""   \* :258, :262-271
              /\ Step.interrupted = BoolName(interrupted[o])                                     \* :257
              /\ Consume
           \/ ~OutcomesNamed /\ AbsorbedCall(o)
TShutAbsorbed  == Is("ShutAbsorbed") /\ Step.arg \in Owner /\ AbsorbedCall(Step.arg)
TShutInterrupt == Is("ShutInterrupt") /\ Step.arg \in Caller /\ ShutInterrupt(Step.arg) /\ Consume
ByCaller       == Step.caller \in Caller /\ Arg \in Member
AtItsPosition  == MemberAt[shutAt[Step.caller]] = Arg
TShutDetach    == Is("ShutDetach")   /\ ByCaller /\ ShutDetach(Step.caller)   /\ AtItsPosition /\ Consume

\* Their steps between these.
TShutFlag      == Is("ShutFlag")     /\ Step.arg \in Caller /\ ShutFlag(Step.arg)  /\ Consume
TShutClear     == Is("ShutClear")    /\ Step.arg \in Caller /\ ShutClear(Step.arg) /\ Consume
TShutUnrecord  == Is("ShutUnrecord") /\ ByCaller /\ ShutUnrecord(Step.caller) /\ AtItsPosition /\ Consume
TShutSkip      == Is("ShutSkip")     /\ ByCaller /\ ShutSkip(Step.caller)     /\ AtItsPosition /\ Consume
TShutStart     ==
    /\ Is("ShutStart")
    /\ ByCaller
    /\ thr[Step.caller][Arg].st = None
    /\ ShutStart(Step.caller)
    /\ thr'[Step.caller][Arg].st = "started"
    /\ Consume

\* The members' shutdown().
TMemberShutEnter  == Is("MemberShutEnter")  /\ ByCaller /\ MemberShutEnter(Step.caller, Arg)  /\ Consume
TMemberShutReturn == Is("MemberShutReturn") /\ ByCaller /\ MemberShutReturn(Step.caller, Arg) /\ Consume
TMemberShutThrow  == Is("MemberShutThrow")  /\ ByCaller /\ MemberShutThrow(Step.caller, Arg)  /\ Consume

\* Events.  Each is known by its member and that member's count.
About(q) == Step.arg = ToString(q.m) /\ Step.n = ToString(q.n)

TMemberEmit ==
    /\ Is("MemberEmit")
    /\ Arg \in EventMember
    /\ MemberEmit(Arg, Step.kind)
    /\ Step.n = ToString(sent'[Arg])
    /\ Consume
TChildDrop   == Is("ChildDrop")   /\ (\E q \in memberQueue : About(q) /\ ChildDrop(q))   /\ Consume
TChildConfig == Is("ChildConfig") /\ (\E q \in memberQueue : About(q) /\ ChildConfig(q)) /\ Consume
TChildApply  == Is("ChildApply")  /\ (\E q \in memberQueue : About(q) /\ ChildApply(q))  /\ Consume
TChildEmit   == Is("ChildEmit")   /\ (\E q \in applying : About(q) /\ ChildEmit(q))      /\ Consume
TDeliver ==
    /\ Is("Deliver")
    /\ \E q \in chainQueue : /\ About(q)
                             /\ Step.event = q.event
                             /\ Step.fatal = BoolName(q.fatal)
                             /\ Deliver(q)
    /\ Consume
TOtherRelease == Is("OtherRelease") /\ Arg \in Member /\ OtherRelease(Arg) /\ Consume

\* Evaluations.
E == Step.arg
IsEval(point) == Is(point) /\ E \in Eval
\* What the chain keeps for the evaluating thread after the step (:184).
CapturedMatches == "captured" \in DOMAIN Step => Step.captured = captured'[ThreadOf[E]]
ConsumeEval     == CapturedMatches /\ Consume
TEvalCapture == IsEval("EvalCapture") /\ EvalCapture(E) /\ ConsumeEval
TEvalRead    == IsEval("EvalRead")    /\ EvalRead(E)    /\ ConsumeEval
TEvalDirect  == IsEval("EvalDirect")  /\ EvalDirect(E)  /\ ConsumeEval
TEvalAsk     ==
    /\ IsEval("EvalAsk")
    /\ EvalAsk(E)
    /\ Step.member = ToString(MemberAt[Len(answers[E]) + 1])
    /\ Step.meta = evalMeta[E]
    /\ ConsumeEval
TEvalAnswer  == IsEval("EvalAnswer")  /\ EvalAnswer(E, Step.answer) /\ ConsumeEval
ResultMatches == Step.result = result[E].kind /\ Step.at = ToString(result[E].at)
TEvalFinally == IsEval("EvalFinally") /\ EvalFinally(E) /\ ResultMatches /\ ConsumeEval

\* Records of no step: what the test saw at that point.
TBegin       == Is("Begin")       /\ UNCHANGED vars /\ Consume
TObserve     == Is("Observe")     /\ UNCHANGED vars /\ Consume
\* Every call has returned and every expected event has arrived.  A re-emission that the code has lost shows here.
TQuiet       ==
    /\ Is("Quiet")
    /\ AtRest /\ \A e \in Eval : evalPc[e] \in {"idle", "done"}
    /\ UNCHANGED vars
    /\ Consume
TEmitHandled ==
    /\ Is("EmitHandled")
    /\ Arg \in EventMember /\ Num(Step.n) \in 1..sent[Arg]
    /\ \A q \in memberQueue \cup applying : ~About(q)
    /\ UNCHANGED vars
    /\ Consume
TEvalReturn  == IsEval("EvalReturn")  /\ evalPc[E] = "done" /\ ResultMatches /\ UNCHANGED vars /\ ConsumeEval

----------------------------------------------------------------------------
(* Silent steps: what the chain does without a record.  Each has its place in the program of a thread that is inside a *)
(* recorded call, so the program counters bound them.                                                                  *)

Silent == l <= Len(TraceLog) /\ UNCHANGED <<l, absorbed>> /\ Count

\* A step that always has a record of its own where the chain's steps are recorded.
Unrecorded == ~StepsRecorded /\ Silent

\* A member that is not an EventProvider has no attach() and detach() to record (EventProviderAccess.scala:38, :47).
NoChannelAt(i) == MemberAt[i] \notin EventMember

SInitReset       == InitReset       /\ Silent
SInitClear       == InitClear       /\ Unrecorded
SInitKeep        == InitKeep        /\ Unrecorded
SInitAttach      == initPc = "attach" /\ NoChannelAt(initAt) /\ InitAttach /\ Silent
SInitRecord      == InitRecord      /\ Unrecorded
SInitUndoUnrecord == InitUndoUnrecord /\ Unrecorded
SInitUndoSkip    == InitUndoSkip    /\ Silent
SInitUndoDetach  == initPc = "undoDetach" /\ NoChannelAt(initAt) /\ InitUndoDetach /\ Silent
SInitPoolStart   == InitPoolStart   /\ Unrecorded
SInitAllDone     == InitAllDone     /\ Silent
SInitSomeFailed  == InitSomeFailed  /\ Unrecorded
SInitCancel      == InitCancel      /\ Unrecorded
SInitFinal       == InitFinal       /\ Unrecorded

SShutFlag(c)     == ShutFlag(c)     /\ Silent
SShutClear(c)    == ShutClear(c)    /\ Silent
SShutUnrecord(c) == ShutUnrecord(c) /\ Unrecorded
SShutSkip(c)     == ShutSkip(c)     /\ Silent
SShutDetach(c)   == shutPc[c] = "release" /\ NoChannelAt(shutAt[c]) /\ ShutDetach(c) /\ Silent
\* With one distinct member the calls run on the caller's thread (:231), and no thread is started that could show.
SShutStart(c)    == ShutStart(c)    /\ IF Cardinality(Member) = 1 THEN Silent ELSE Unrecorded

\* The end of the SDK's own call to shutdown(), which only the SDK sees (MultiProvider.java:159-166).
SOwnShutReturn   == ShutReturn(Own)   /\ Silent
SOwnShutAbsorbed == ShutAbsorbed(Own) /\ Silent

\* An owner's absorbed call ends before its record if a new initialize is about to reset the flag it met.
SShutAbsorbed(o) ==
    /\ l <= Len(TraceLog)
    /\ initPc = "called"
    /\ ShutAbsorbed(o)
    /\ absorbed' = absorbed \cup {o}
    /\ UNCHANGED l
    /\ Count

SChildDrop       == (\E q \in memberQueue : ChildDrop(q))   /\ Unrecorded
SChildConfig     == (\E q \in memberQueue : ChildConfig(q)) /\ Unrecorded
SChildApply      == (\E q \in memberQueue : ChildApply(q))  /\ Unrecorded

\* Handing the event to the chain's emitter matters to nothing but its delivery and the end of its callback.
SChildEmit       ==
    /\ Is("Deliver") \/ Is("EmitHandled")
    /\ \E q \in applying : About(q) /\ ChildEmit(q)
    /\ Unrecorded

SEvalRead(e)     == EvalRead(e)     /\ ~OutcomesNamed /\ Silent

----------------------------------------------------------------------------
TraceStep ==
    \/ TBegin \/ TObserve \/ TQuiet
    \/ TInitCall \/ TInitAttach \/ TInitAttachHeld \/ TInitAttachThrow \/ TInitUndoDetach
    \/ TInitInterrupt \/ TInitReturn \/ TInitThrow
    \/ TInitReset \/ TInitClear \/ TInitKeep \/ TInitRecord \/ TInitUndoUnrecord \/ TInitUndoSkip
    \/ TInitPoolStart \/ TInitAllDone \/ TInitSomeFailed \/ TInitCancel \/ TInitFinal
    \/ TMemberInitEnter \/ TMemberInitReturn \/ TMemberInitThrow
    \/ TCancelledInitReturn \/ TCancelledInitThrow
    \/ TShutCall \/ TShutReturn \/ TShutAbsorbed \/ TShutInterrupt \/ TShutDetach
    \/ TShutFlag \/ TShutClear \/ TShutUnrecord \/ TShutSkip \/ TShutStart
    \/ TMemberShutEnter \/ TMemberShutReturn \/ TMemberShutThrow
    \/ TMemberEmit \/ TEmitHandled \/ TDeliver \/ TOtherRelease
    \/ TChildDrop \/ TChildConfig \/ TChildApply \/ TChildEmit
    \/ TEvalCapture \/ TEvalRead \/ TEvalDirect \/ TEvalAsk \/ TEvalAnswer \/ TEvalFinally \/ TEvalReturn
    \/ SInitReset \/ SInitClear \/ SInitKeep \/ SInitAttach \/ SInitRecord
    \/ SInitUndoUnrecord \/ SInitUndoSkip \/ SInitUndoDetach
    \/ SInitPoolStart \/ SInitAllDone \/ SInitSomeFailed \/ SInitCancel \/ SInitFinal
    \/ \E c \in Caller : \/ SShutFlag(c) \/ SShutClear(c) \/ SShutUnrecord(c) \/ SShutSkip(c)
                         \/ SShutDetach(c) \/ SShutStart(c)
    \/ SOwnShutReturn \/ SOwnShutAbsorbed
    \/ \E o \in Owner : SShutAbsorbed(o)
    \/ SChildDrop \/ SChildConfig \/ SChildApply \/ SChildEmit
    \/ \E e \in Eval : SEvalRead(e)

(***************************************************************************)
(* A log is accepted if one behaviour matches all of it.  Silent steps     *)
(* taken in a wrong order get stuck before the end, also for a good log,   *)
(* and TraceMatched asks every behaviour to reach the end.  So a stuck     *)
(* behaviour waits for the others:                                         *)
(*   - once another one has matched more, it is of no interest and leaves  *)
(*     (l is then past the end by two);                                    *)
(*   - once it is longer than any that still takes real steps, there are   *)
(*     none left: breadth-first search completes the shorter behaviours    *)
(*     first.  If none has matched more, the log is rejected.  The         *)
(*     behaviour stays where it is, and TraceMatched is violated with l at *)
(*     the first record that no behaviour could match.                     *)
(***************************************************************************)
Stuck ==
    /\ l <= Len(TraceLog)
    /\ ~ENABLED TraceStep
    /\ \/ l < TLCGet(1) /\ l' = Len(TraceLog) + 2
       \/ l >= TLCGet(1) /\ steps <= TLCGet(2) /\ UNCHANGED l
    /\ steps' = steps + 1
    /\ UNCHANGED <<vars, absorbed>>

TraceInit ==
    /\ Init
    /\ l = Cardinality(Listing) + 1     \* the Begin record
    /\ absorbed = {}
    /\ steps = 0

TraceNext == TraceStep \/ Stuck

TraceSpec == TraceInit /\ [][TraceNext]_traceVars /\ WF_traceVars(TraceNext)

TraceMatched == <>(l > Len(TraceLog))

=============================================================================
