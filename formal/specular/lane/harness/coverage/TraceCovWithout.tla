--------------------------- MODULE TraceCovWithout ---------------------------
(***************************************************************************)
(* Coverage only (harness/validate_traces.py, the forced-action phase).    *)
(* Does a run force the base.tla action named by Forbidden?  NextWithout   *)
(* is Trace.tla's relation (through TraceCov) with every step that is an   *)
(* instance of that action removed (TraceCov's tags).  With INVARIANT      *)
(* CovNotDone:                                                             *)
(*   - violated: some behaviour that never takes the action still consumes *)
(*     every label, so the run does not force it;                          *)
(*   - "No error has been found": no such behaviour exists.  Every         *)
(*     explanation of the run takes the action, so the code's step ran     *)
(*     (as far as base.tla maps code to steps).                            *)
(* This is what lets a silent step count without a record of its own: the *)
(* records the code did write cannot be matched without it.                *)
(***************************************************************************)
EXTENDS TraceCov

CONSTANT Forbidden

NextWithout == CovNext /\ Forbidden \notin took'

=============================================================================
