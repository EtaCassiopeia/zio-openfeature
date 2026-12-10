--------------------------------- MODULE MCX ---------------------------------
(***************************************************************************)
(* Bug-hunting continuation wrapper over MC.tla (validation-workflow, Bug  *)
(* Hunting: "disable that property or filter the known counterexample").   *)
(*                                                                         *)
(* A hunt run disables an invariant once an analysed finding breaks it,    *)
(* which also hides any other mechanism that would break it.  Two ghost    *)
(* flags filter out only the analysed mechanism, so the rest of the        *)
(* invariant stays checked:                                                *)
(*   - dropMP: a drop while bound (base.tla's dropB) in a step where the  *)
(*     extras wrapper had not been shut down.  D-1's drops all need its    *)
(*     one-shot shutdown to have run (xshut).                              *)
(*   - lastSW: which step changed the status last.  D-6 is the reconcile's *)
(*     apply of a read the slot has since moved on from (LibReconcileApply,*)
(*     the step that leaves lpc = "recapply").                             *)
(* base.tla and MC.tla are unchanged; the ghosts only observe.             *)
(***************************************************************************)
EXTENDS MC

VARIABLES
    dropMP,  \* a state-changing event dropped while its chain is bound, the extras wrapper not shut down
    lastSW   \* the step that changed the status last: "none", "recon" (the reconcile's apply) or "other"

MCXInit == MCInit /\ dropMP = FALSE /\ lastSW = "none"

MCXNext ==
    /\ MCNext
    /\ dropMP' = (dropMP \/ (~dropB /\ dropB' /\ ~xshut))
    /\ lastSW' = IF status' = status THEN lastSW
                 ELSE IF lpc = "recapply" /\ lpc' /= "recapply" THEN "recon" ELSE "other"

\* The ghosts decide the filtered invariants, so they are part of the view (the fault counters still are not).
MCXView == <<vars, dropMP, lastSW>>

\* I6 without D-1: no state-changing event is dropped while its chain holds the slot, other than by an extras wrapper
\* installed again after its one-shot shutdown.
NoDropWhileBoundNotD1 == ~dropMP

\* I9 without D-6: everything quiet, the status is the slot's unless the reconcile's apply wrote it last.
StatusFollowsSlotWhenQuietNotD6 ==
    (Quiet /\ status /= "Fatal" /\ lastSW /= "recon") => status = StatusOf(SlotState)

=============================================================================
