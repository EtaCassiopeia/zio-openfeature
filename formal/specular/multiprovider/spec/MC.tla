--------------------------------- MODULE MC ---------------------------------
(***************************************************************************)
(* Model checking wrapper for base.tla.                                    *)
(*                                                                         *)
(* Bounded: what the environment starts or injects - the owner's calls,    *)
(* the members' events, failures and interrupts.  Not bounded: whatever    *)
(* reacts to them - the chain's own steps, the pool, the member threads,   *)
(* the emitters and the evaluations, of which there are finitely many.     *)
(*                                                                         *)
(* The counters are part of the state.  A view without them would drop a   *)
(* state with budget left when the same state without budget came first.   *)
(***************************************************************************)
EXTENDS base

CONSTANTS
    MaxCycle,           \* calls to initialize
    ReinitWays,         \* what may precede a further call: "failure", "shutdown", "running" (see ReinitWay)
    OneAtATime,         \* TRUE: nothing overlaps - the owner calls and the members send only when the chain is at rest
    MaxShutdown,        \* the owner's calls to shutdown()
    ShutWindows,        \* where initialize may be when the owner calls shutdown(), as a set of initPc values
    MaxEvents,          \* events per member
    MaxInitFail,        \* members' initialize() calls that throw
    MaxInitInterrupt,   \* interrupts of the initializing thread
    MaxShutFail,        \* members' shutdown() calls that throw
    MaxShutInterrupt,   \* interrupts of a thread waiting in shutdown()
    MaxRelease          \* channels let go by whatever else held them

VARIABLE fc             \* how often each bounded step was taken

mcVars == <<vars, fc>>

\* Checked and counted in the same step.
Take(what, limit) == fc[what] < limit /\ fc' = [fc EXCEPT ![what] = @ + 1]

----------------------------------------------------------------------------
(* Bounded: the owner's calls and the members' events *)

\* How the chain comes to be initialized again (brief, Sec. 3.1 item 6): after a failure, in which it has shut itself
\* down; after the owner's shutdown(); or with neither, as a swap's rollback does.
ReinitWay == IF initOut = "threw" THEN "failure" ELSE IF shutCalled THEN "shutdown" ELSE "running"

MCInitCall ==
    /\ OneAtATime => AtRest
    /\ cycle < MaxCycle
    /\ cycle > 0 => ReinitWay \in ReinitWays
    /\ InitCall
    /\ UNCHANGED fc

\* The windows of question 1, and two more.  Only the call is confined to them: once made, its steps interleave with
\* initialize as they like.
NoInitialize  == {"idle"}
BeforeReset   == {"called"}                         \* before :82
Attaching     == {"clear", "attach", "record"}      \* :83-104
MembersStart  == {"start", "await"}                 \* during super.initialize, :111
BeforeFinal   == {"final"}                          \* before :115
OwnShutdown   == {"ownShut"}                        \* while the failing chain shuts itself down
AnyMoment     == {"idle", "called", "clear", "attach", "record", "undo", "undoDetach", "start", "await", "cancel",
                  "ownShut", "throw", "final", "return"}

MCShutCall(o) ==
    /\ OneAtATime => AtRest
    /\ initPc \in ShutWindows
    /\ ShutCall(o)
    /\ Take("shutdown", MaxShutdown)

MCMemberEmit(m, kind) ==
    /\ OneAtATime => AtRest
    /\ sent[m] < MaxEvents
    /\ MemberEmit(m, kind)
    /\ UNCHANGED fc

(* Bounded: failures and interrupts *)

MCMemberInitThrow(i)    == MemberInitThrow(i)    /\ Take("initFail", MaxInitFail)
MCInitInterrupted       == InitInterrupted       /\ Take("initInterrupt", MaxInitInterrupt)
MCMemberShutThrow(c, m) == MemberShutThrow(c, m) /\ Take("shutFail", MaxShutFail)
MCShutInterrupt(c)      == ShutInterrupt(c)      /\ Take("shutInterrupt", MaxShutInterrupt)
MCOtherRelease(m)       == OtherRelease(m)       /\ Take("release", MaxRelease)

----------------------------------------------------------------------------
(* Not bounded.  One wrapper per action, so that a counterexample names the action.  Where the action ranges over a   *)
(* set of the state itself, the wrapper holds the quantifier: TLC would otherwise name the step after MCNext.          *)

MCInitReset             == InitReset             /\ UNCHANGED fc
MCInitClear             == InitClear             /\ UNCHANGED fc
MCInitKeep              == InitKeep              /\ UNCHANGED fc
MCInitAttach            == InitAttach            /\ UNCHANGED fc
MCInitAttachHeld        == InitAttachHeld        /\ UNCHANGED fc
MCInitAttachThrow       == InitAttachThrow       /\ UNCHANGED fc
MCInitRecord            == InitRecord            /\ UNCHANGED fc
MCInitUndoUnrecord      == InitUndoUnrecord      /\ UNCHANGED fc
MCInitUndoSkip          == InitUndoSkip          /\ UNCHANGED fc
MCInitUndoDetach        == InitUndoDetach        /\ UNCHANGED fc
MCInitPoolStart         == InitPoolStart         /\ UNCHANGED fc
MCInitAllDone           == InitAllDone           /\ UNCHANGED fc
MCInitSomeFailed        == InitSomeFailed        /\ UNCHANGED fc
MCInitCancel            == InitCancel            /\ UNCHANGED fc
MCInitFinal             == InitFinal             /\ UNCHANGED fc
MCInitReturn            == InitReturn            /\ UNCHANGED fc
MCInitThrow             == InitThrow             /\ UNCHANGED fc

MCMemberInitEnter(i)    == MemberInitEnter(i)    /\ UNCHANGED fc
MCMemberInitReturn(i)   == MemberInitReturn(i)   /\ UNCHANGED fc
MCCancelledInitReturn   == (\E o \in orphans : CancelledInitReturn(o)) /\ UNCHANGED fc
MCCancelledInitThrow    == (\E o \in orphans : CancelledInitThrow(o))  /\ UNCHANGED fc

MCShutFlag(c)           == ShutFlag(c)           /\ UNCHANGED fc
MCShutAbsorbed(c)       == ShutAbsorbed(c)       /\ UNCHANGED fc
MCShutClear(c)          == ShutClear(c)          /\ UNCHANGED fc
MCShutUnrecord(c)       == ShutUnrecord(c)       /\ UNCHANGED fc
MCShutSkip(c)           == ShutSkip(c)           /\ UNCHANGED fc
MCShutDetach(c)         == ShutDetach(c)         /\ UNCHANGED fc
MCShutStart(c)          == ShutStart(c)          /\ UNCHANGED fc
MCShutReturn(c)         == ShutReturn(c)         /\ UNCHANGED fc
MCMemberShutEnter(c, m) == MemberShutEnter(c, m) /\ UNCHANGED fc
MCMemberShutReturn(c, m) == MemberShutReturn(c, m) /\ UNCHANGED fc

MCChildDrop             == (\E q \in memberQueue : ChildDrop(q))    /\ UNCHANGED fc
MCChildConfig           == (\E q \in memberQueue : ChildConfig(q))  /\ UNCHANGED fc
MCChildApply            == (\E q \in memberQueue : ChildApply(q))   /\ UNCHANGED fc
MCChildEmit             == (\E q \in applying : ChildEmit(q))       /\ UNCHANGED fc
MCDeliver               == (\E q \in chainQueue : Deliver(q))       /\ UNCHANGED fc

MCEvalCapture(e)        == EvalCapture(e)        /\ UNCHANGED fc
MCEvalRead(e)           == EvalRead(e)           /\ UNCHANGED fc
MCEvalDirect(e)         == EvalDirect(e)         /\ UNCHANGED fc
MCEvalAsk(e)            == EvalAsk(e)            /\ UNCHANGED fc
MCEvalAnswer(e, answer) == EvalAnswer(e, answer) /\ UNCHANGED fc
MCEvalFinally(e)        == EvalFinally(e)        /\ UNCHANGED fc

\* Nothing is left to do.  With this step a deadlock report means a call that can never end.
Done ==
    /\ AtRest
    /\ \A e \in Eval : evalPc[e] \in {"idle", "done"}
    /\ UNCHANGED mcVars

----------------------------------------------------------------------------
MCInit ==
    /\ Init
    /\ fc = [shutdown |-> 0, initFail |-> 0, initInterrupt |-> 0, shutFail |-> 0, shutInterrupt |-> 0, release |-> 0]

MCNext ==
    \/ MCInitCall
    \/ \E o \in Owner : MCShutCall(o)
    \/ \E m \in Member, kind \in Kinds : MCMemberEmit(m, kind)
    \/ \E i \in Listing : MCMemberInitThrow(i)
    \/ MCInitInterrupted
    \/ \E c \in Caller, m \in Member : MCMemberShutThrow(c, m)
    \/ \E c \in Caller : MCShutInterrupt(c)
    \/ \E m \in Member : MCOtherRelease(m)
    \/ MCInitReset \/ MCInitClear
    \/ MCInitKeep \/ MCInitAttach \/ MCInitAttachHeld \/ MCInitAttachThrow \/ MCInitRecord
    \/ MCInitUndoUnrecord \/ MCInitUndoSkip \/ MCInitUndoDetach
    \/ MCInitPoolStart \/ MCInitAllDone \/ MCInitSomeFailed \/ MCInitCancel
    \/ MCInitFinal \/ MCInitReturn \/ MCInitThrow
    \/ \E i \in Listing : MCMemberInitEnter(i) \/ MCMemberInitReturn(i)
    \/ MCCancelledInitReturn \/ MCCancelledInitThrow
    \/ \E c \in Caller : \/ MCShutFlag(c) \/ MCShutAbsorbed(c) \/ MCShutClear(c)
                         \/ MCShutUnrecord(c) \/ MCShutSkip(c) \/ MCShutDetach(c)
                         \/ MCShutStart(c) \/ MCShutReturn(c)
    \/ \E c \in Caller, m \in Member : MCMemberShutEnter(c, m) \/ MCMemberShutReturn(c, m)
    \/ MCChildDrop \/ MCChildConfig \/ MCChildApply \/ MCChildEmit \/ MCDeliver
    \/ \E e \in Eval : MCEvalCapture(e) \/ MCEvalRead(e) \/ MCEvalDirect(e) \/ MCEvalAsk(e) \/ MCEvalFinally(e)
    \/ \E e \in Eval, answer \in Answer : MCEvalAnswer(e, answer)
    \/ Done

MCSpec == MCInit /\ [][MCNext]_mcVars

----------------------------------------------------------------------------
(* Reduction *)

\* Two evaluations on threads of their own are interchangeable.  Members are not: their order decides everything.
EvalSymmetry == Permutations(Eval)

\* A smaller set of answers for configurations that check an evaluation next to everything else: `Answer <- TwoAnswers`.
TwoAnswers == {"value", "notFound"}

\* For configurations that enable no property reading the history variables left out here: no step depends on them, so
\* leaving them out loses nothing.  cycle and shutCalled stay, MCInitCall reads them.
NoHistoryView ==
    <<chainVars, channel, initVars, poolVars, shutVars, memberVars, eventVars, evalVars, cycle, shutCalled, fc>>

----------------------------------------------------------------------------
(* Liveness, Scenario 5 *)

\* A thread inside shutdown() keeps running: :129-136 and :226-246 block on nothing, and its wait (:248-256) goes on
\* once the member threads have ended.  Each member thread was started (:244) and runs its calls one after the other
\* (:240).  No fairness for throws, interrupts, or the owner's calls.
ShutdownThreadStep(c) == ShutStep(c) /\ UNCHANGED fc
MemberThreadStep(c, m) == (MemberShutEnter(c, m) \/ MemberShutReturn(c, m)) /\ UNCHANGED fc

Fairness ==
    /\ \A c \in Caller : WF_mcVars(ShutdownThreadStep(c))
    /\ \A c \in Caller, m \in Member : WF_mcVars(MemberThreadStep(c, m))

LiveSpec == MCSpec /\ Fairness

\* Once a call has set the flag, every distinct member's shutdown() is entered, even if another's never returns.
EveryMemberShutdownStarts ==
    \A c \in Caller, m \in Member : (shutPc[c] = "clear") ~> (thr[c][m].st = "in")

\* A call ends if every member's does (Hangs = {} and NeedsInterrupt = {}).
ShutdownEnds == \A c \in Caller : (shutPc[c] /= "idle") ~> (shutPc[c] = "idle")

\* An interrupt of the waiting caller reaches the members' calls that need it to end (:253), and the call then ends.
InterruptedShutdownEnds == \A c \in Caller : interrupted[c] ~> (shutPc[c] = "idle")

\* Their premises, to be checked as invariants that TLC must report violated.
NeverSetsFlag     == \A c \in Caller : shutPc[c] /= "clear"
NeverHangs        == \A c \in Caller, m \in Hangs : thr[c][m].st /= "in"
NeverShutsDown    == \A c \in Caller : shutPc[c] = "idle"
NeverInterrupted  == \A c \in Caller, m \in NeedsInterrupt : ~(interrupted[c] /\ thr[c][m].st = "in")

----------------------------------------------------------------------------
(* Questions the brief asks beyond "is the property violated".  Each is an invariant whose violation answers yes.      *)

\* MC-2: can a member stay up although the chain's initialize threw?
NotLeftUpByFailure == ~(AtRest /\ initOut = "threw" /\ \E m \in Member : up[m])

\* MC-6: which steps of an old shutdown() land in a new cycle?
NoOldFlag      == "OldShutFlag" \notin viol
NoOldClear     == "OldShutClear" \notin viol
NoOldUnrecord  == "OldShutUnrecord" \notin viol
NoOldDetach    == "OldShutDetach" \notin viol
NoOldStart     == "OldShutStart" \notin viol
NoOldEnter     == "OldMemberShutEnter" \notin viol
NoOldEnd       == "OldMemberShutEnd" \notin viol

\* The hunts report a shortest counterexample, which is not always the case a finding is about.  These ask for that case.

\* MC-1 (D-1): a chain whose shutdown() has returned re-emits a member's event because the final block has set `running`
\* again.  (A callback caught between its lock and its emit, which is MC-8, finds `running` FALSE.)  A step property.
NoReemitWhileRunningAgain ==
    [][~(overtaken /\ running /\ "ReemitAfterShutdown" \in (viol' \ viol))]_mcVars

\* MC-2 (D-3): a member still queued behind another one starts although shutdown() has returned.  A step property.
NoQueuedInitAfterShutdown ==
    [][~(overtaken /\ "InitAfterShutdown" \in (viol' \ viol) /\ \E i \in Listing : task[i] = "ok")]_mcVars

\* MC-3 (D-4), first use: a shutdown() that has returned leaves no trace, because :82 cleared the flag it had set.
NoErasedShutdown == ~(AtRest /\ cycle = 1 /\ overtaken /\ running /\ ~shutDown /\ \A m \in Member : up[m])

\* MC-5 (D-6): the owner's call has returned while the failing chain's own call still shuts a member down.
OwnerWaitsForMembers == ~(overtaken /\ \E m \in Member : thr[Own][m].st = "in")

\* MC-6 (D-19) over a whole earlier cycle: its shutdown() takes down a member that the new cycle runs with.
NoOldShutdownDownsNewCycle ==
    ~(AtRest /\ cycle = 2 /\ running /\ \E m \in Member : ~up[m] /\ <<1, m>> \in shutEnded)
\* The same when all that is left of the old call is one member's slow shutdown(): what a caller that gives up waiting
\* for the first shutdown() after some seconds can meet.
NoSlowShutdownDownsNewCycle ==
    NoOldShutdownDownsNewCycle \/ viol \cap OldShutdownSteps /= {"OldMemberShutEnd"}

\* MC-7 (D-7): the owner is left with a milder status than the chain's.
NoMilderStatusForGood == ~(AtRest /\ running /\ Severity[ownerStatus] < Severity[chainState])
\* The same with READY against ERROR, which within two events per member takes two members.
NoReadyWhileError == ~(AtRest /\ running /\ ownerStatus = "READY" /\ chainState = "ERROR")

\* MC-8 (D-10) after a shutdown(): a re-emission of the first cycle is the owner's last status in the second.  For a
\* configuration in which only a shutdown() leads to the second cycle.  One event in all, so no other finding fits.
NoLateStatusAfterRetry == ~(AtRest /\ cycle = 2 /\ running /\ sent[2] = 0 /\ ownerStatus /= chainState)

\* MC-9 (D-8): a member that reported FATAL or ERROR after its own initialize() had returned reads READY for good.
NoFatalLost ==
    ~(AtRest /\ running /\ \E m \in Member : lastReported[m] = "FATAL" /\ channel[m] \in Listing
                                                                    /\ childStates[channel[m]] = "READY")
NoErrorLost ==
    ~(AtRest /\ running /\ \E m \in Member : lastReported[m] = "ERROR" /\ channel[m] \in Listing
                                                                    /\ childStates[channel[m]] = "READY")

=============================================================================
