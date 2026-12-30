------------------------------- MODULE MCRows -------------------------------
(***************************************************************************)
(* Filters for bug hunting. TLC stops at the shortest way to break a       *)
(* property. Where one property can be broken in several ways, each filter *)
(* asks about one of them, so that every way gets a counterexample of its  *)
(* own. Nothing here changes a step of the model. This module adds         *)
(* properties to MC.tla, and one constraint that leaves out some runs      *)
(* (DeadlineBeforeStart).                                                  *)
(***************************************************************************)
EXTENDS MC

New(name) == name \in alarms' \ alarms

InitStep == ipc' # ipc
DownStep == dpc' # dpc

-----------------------------------------------------------------------------
(* OvertakenInitThrows: the five places where initialize() notices the
   shutdown and then returns normally (D-3) *)

NoSilentReturn131 ==
    [][\A i \in InitCall : ~(/\ ipc[i] = "casFailed"
                             /\ iResult'[i] = "returnedOvertaken")]_vars
NoSilentReturn160 ==
    [][\A i \in InitCall : ~(/\ ipc[i] = "checkRegistered"
                             /\ ipc'[i] = "abortTake")]_vars
NoSilentReturn179 ==
    [][\A i \in InitCall : ~(/\ ipc[i] = "checkWaited"
                             /\ ipc'[i] = "abortTake")]_vars
NoSilentReturn196 ==
    [][\A i \in InitCall : ~(/\ ipc[i] = "checkReady"
                             /\ ipc'[i] = "undoReady")]_vars
NoSilentReturn207 ==
    [][\A i \in InitCall : ~(/\ ipc[i] = "checkWatchdog"
                             /\ ipc'[i] = "stopTake")]_vars

-----------------------------------------------------------------------------
(* NeverReadyAfterShutdown breaks through READY (D-6). This asks whether STALE
   can show after the shutdown as well. *)

NeverStaleAfterShutdown ==
    lifecycle = "ShutDown" /\ ShutdownReturned(cycle) => stateRef # "STALE"

-----------------------------------------------------------------------------
(* RetryNotSilent by its trigger (D-7) *)

RetryNotSilentAfter(result) ==
    \A i \in InitCall :
        /\ iResult[i] = result
        /\ iCycle[i] # 0
        /\ iCycle[i] = cycle
        => lifecycle \in {"Failed", "ShutDown"}

RetryAfterInterrupt    == RetryNotSilentAfter("threwInterrupted")
RetryAfterClosedClient == RetryNotSilentAfter("threwClosedClient")

-----------------------------------------------------------------------------
(* CycleIsolation by the call that steps out of its cycle *)

\* D-13: a shutdown() that is still running touches the cycle after it.
ShutdownLeavesHandle == [][DownStep => ~New("crossHandle")]_vars  \* P:258
ShutdownLeavesState  == [][DownStep => ~New("crossState")]_vars   \* P:268

\* D-13, the lasting damage: P:268 takes READY away from a cycle that runs, and
\* initialize() does nothing from then on (P:131).
ShutdownLeavesReady ==
    [][DownStep /\ lifecycle = "Initialized" /\ stateRef = "READY"
       => stateRef' = "READY"]_vars

\* D-12: an initialize() that goes on in the cycle after its own.
InitLeavesHandle     == [][InitStep => ~New("crossHandle")]_vars  \* P:154, ...
InitLeavesState      == [][InitStep => ~New("crossState")]_vars   \* P:192, ...

-----------------------------------------------------------------------------
(* NoEventAfterShutdown by the thread that emits *)

\* D-9: the notification handler, P:145.
HandlerNotLate   == [][ppc = "emit" /\ ppc' # ppc => ~New("lateSubmit")]_vars
\* D-8: the watchdog, P:312 and P:320.
TickStaleNotLate ==
    [][kpc = "emitStale" /\ kpc' # kpc => ~New("lateSubmit")]_vars
TickReadyNotLate ==
    [][kpc = "emitReady" /\ kpc' # kpc => ~New("lateSubmit")]_vars

\* D-10: nothing was emitted late, and still an event is delivered late.
SubmittedInTimeDeliveredInTime ==
    "lateDelivery" \in alarms => "lateSubmit" \in alarms

-----------------------------------------------------------------------------
(* SdkStateFollows: the second way to a wrong copy. A registration that finds
   the provider running returns at P:131, and the SDK writes READY over STALE. *)

ReturnMeansReady ==
    [][\A i \in InitCall : ~(/\ ipc[i] = "returned" /\ ipc'[i] = "done"
                             /\ sdkCall = i
                             /\ stateRef = "STALE")]_vars

-----------------------------------------------------------------------------
(* EveryServedChangeAnnounced by the way there *)

ChangeOnItsWay == \E ev \in BagToSet(pool) : ev.type = "CHANGED"

\* D-1, A -> B -> A: the change to B was announced, the change back is not.
WayBackAnnounced == ChangeOnItsWay => EveryServedChangeAnnounced

\* Null was captured at P:191, so no later change is announced.
NullNeverCaptured == EveryServedChangeAnnounced \/ initialRevisionRef # NoRev

\* The same in the second cycle: the blocking timeout passed during the first
\* start, so P:174 of the retry does not wait at all.
RetryCapturesRevision == NullNeverCaptured \/ cycle < 2

-----------------------------------------------------------------------------
(* StalenessHonest and RecoveryHonest when the SDK has stored the
   Last-Modified of a rejected datafile, which later 304s vouch for (D-2) *)

StalenessHonestAfterRejected == rejectedStored => StalenessHonest
RecoveryHonestAfterRejected  == rejectedStored => RecoveryHonest

-----------------------------------------------------------------------------
(* StalenessHonest through the restart of the clock at P:202 (D-24). An
   ACTION_CONSTRAINT that keeps only the runs in which staleAfter passes before
   initialize() starts, not in the instant between P:196 and P:202. *)

DeadlineBeforeStart ==
    reallyOverdue' /\ ~reallyOverdue => \A i \in InitCall : ipc[i] = "idle"

=============================================================================
