------------------------- MODULE RollbackRefusedReach -------------------------
(***************************************************************************)
(* Coverage only: can base.tla refuse a rollback at all?  LibRollbackRefused *)
(* is enabled exactly when a failed swap's rollback finds the SDK still     *)
(* owing the previous wrapper a shutdown.  NoRefusal is the negation; TLC   *)
(* holding it over MC.tla's configurations means no harness run can reach   *)
(* the action through the model's own steps (harness/trace-coverage.md,     *)
(* LibRollbackRefused).  Run from harness/coverage with                     *)
(* -DTLA-Library=<spec dir>; see harness/INSTRUMENTATION.md.                *)
(***************************************************************************)
EXTENDS MC

NoRefusal == ~(lpc = "rollback" /\ Owed(prev))

=============================================================================
