------------------------------ MODULE TraceCov ------------------------------
(***************************************************************************)
(* Coverage only (harness/validate_traces.py): Trace.tla's step relation   *)
(* without the early exit, with the full match reported as a violation of  *)
(* CovNotDone, so that   TLC dumps the accepting behaviour (BFS: a         *)
(* shortest one) and the script can name the action each step took.  The  *)
(* verdict itself is Trace.cfg's POSTCONDITION TraceMatched; this module   *)
(* is run only on traces that Trace.cfg accepted.                          *)
(***************************************************************************)
EXTENDS Trace

CovNext == TrStep

CovNotDone == i < Len(Trace)

\* Bug witnesses: the relation restricted to steps whose post-state keeps one invariant (base.tla:357-371,
\* Lifecycle.tla:787).  When no restricted behaviour consumes every label, every behaviour that explains the run
\* breaks the invariant.
CovNextServedNotShutDown == TrStep /\ ServedNotShutDown'
CovNextBoundNotShutDown == TrStep /\ BoundNotShutDown'
CovNextBoundNotShuttingDown == TrStep /\ BoundNotShuttingDown'
CovNextOrphanEntryUnique == TrStep /\ OrphanEntryUnique'
=============================================================================
