------------------------------ MODULE TraceCheck ------------------------------
(* Trace.tla's acceptance test in the form the trace-validation tools use: one config for every run, and TLC's
   "No error has been found" exactly when the run is accepted.

     run_trace_validation(spec_file="TraceCheck.tla", config_file="TraceCheck.cfg",
                          trace_file="../traces/labels/<run>.ndjson", work_dir=<this directory>)

   A run is accepted, as in Trace.tla, when some behaviour of base.tla takes every label of the run, in order, and ends
   as the run observed. The supplied protocol (trace_selftest.py) asks TLC for that behaviour as a violation of
   TraceNotDone, with the run's constants written into a config per run. Here:

   - the constants are read from the run's first label: TraceCheck.cfg substitutes RunOwning for Owning, and so on;
   - TLC explores every behaviour that follows the labels (INIT TInit, NEXT TraceStep), and the postcondition
     TraceAccepted holds when the deepest of them took the last label. The search is breadth first and each step takes
     one label, except SilentReleaseBegins: in a run that does not record ReleaseBegins, every behaviour takes it once,
     just before the first FixRelease1 or InterruptDuringRelease. So the depth of the search says how many labels the
     deepest behaviour took.

   The label files are trace_labels_ext.py's labels for the recorded runs, as harness/export_labels.py writes them.
   harness/check_trace_tool.py checks that this module gives the supplied protocol's verdict on every recorded run, the
   supplied fixtures and label-smoke/.

   The usual property, <>(i = Len(Trace)) under weak fairness (TraceCheckFairSpec with PROPERTIES TraceMatched), asks
   instead that every behaviour take every label. It gives the same verdicts on all of them today
   (check_trace_tool.py --property), but it would reject a run as soon as base.tla made a choice that only a later
   label rules out. *)
EXTENDS Trace

\* RunOwning, RunUserShuts, RunMaxAttempts: Trace.tla's, which Trace.cfg substitutes the same way.

ReleaseLabels == {k \in 1..Len(Trace) : Trace[k].action \in {"FixRelease1", "InterruptDuringRelease"}}

(* Every behaviour that takes label FirstRelease takes the silent ReleaseBegins just before it. *)
Silent == ~RecordsReleaseStart /\ ReleaseLabels /= {}
FirstRelease == CHOOSE k \in ReleaseLabels : \A j \in ReleaseLabels : k <= j

(* The labels the deepest behaviour took, from the depth d of the search (the initial state is at depth 1). *)
Taken(d) == IF Silent /\ d - 1 >= FirstRelease THEN d - 2 ELSE d - 1

TraceAccepted ==
    LET taken == Taken(TLCGet("stats").diameter) IN
    \/ taken = Len(Trace)
    \/ PrintT(<<"no behaviour of base.tla takes label", taken + 1, Trace[taken + 1]>>) /\ FALSE

TraceCheckFairSpec == TraceFairSpec  \* Trace.tla's; Trace.cfg checks TraceMatched under it
=============================================================================
