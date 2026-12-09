------------------------------- MODULE Trace -------------------------------
(***************************************************************************)
(* Trace validation for base.tla: the supplied RegistryTrace.tla's         *)
(* label-driven check (adopted unchanged), lifted to base.tla's history    *)
(* variables and to Specular's file contract.                              *)
(*                                                                         *)
(* A trace is a run's sequence of action labels: trace_labels.py's output  *)
(* for the probe points every instance records (instrumentation-spec.md,   *)
(* "Conversion"; trace_to_labels.py writes it with the run's constants on  *)
(* every label).  RegistryTrace.tla's TraceStep enables each Registry      *)
(* action only as the trace's next label and advances the cursor i; it     *)
(* checks the run's own decisions (a failure's shutdown, a retry's release *)
(* of the provider it replaced, a timed-out swap's orphan record) and, at  *)
(* the End label, how often each provider's shutdown() ran.  TraceNext     *)
(* adds base.tla's update of `rebound` and `sdkHits` for the action the    *)
(* label names (ExtNext's own: Bind, SdkRuns, SdkShot, Kept).              *)
(* Since Round 1 (changelog.md) the labels are the harness's labeler      *)
(* extension's (harness/trace_labels_ext.py), a superset of the supplied  *)
(* trace_labels.py's.                                                      *)
(*                                                                         *)
(* Acceptance is existential, as RegistryTrace.tla's TraceNotDone and      *)
(* validate.py have it: the trace is accepted when SOME behaviour consumes *)
(* every label.  Trace.cfg checks the POSTCONDITION TraceMatched over TLC  *)
(* registers set by TraceNext, not a temporal property, which a dead       *)
(* branch stuttering short of the end would violate.  TLC prints "No error *)
(* has been found" for an accepted trace, and "TRACE REJECTED: labels      *)
(* matched <k> of <n>; next label <action>" with "Postcondition            *)
(* TraceMatched ... is false" for a rejected one.  Run with one worker:    *)
(* the postcondition reads worker 0's registers.                           *)
(***************************************************************************)
EXTENDS base, RegistryTrace, IOUtils, TLC

\* The labels file: the JSON environment variable, else the smoke-test fixture beside this module.
JsonFile ==
    IF "JSON" \in DOMAIN IOEnv THEN IOEnv.JSON
    ELSE "trace-fixtures/registry-retry-with-another-provider-shuts-the-first-on-success.labels.ndjson"

-----------------------------------------------------------------------------
(* Per-trace bounds: validate.py's, read from the run's constants, which    *)
(* trace_labels.py puts on every label (Trace.cfg substitutes them).        *)

TrConstants == Trace[1].constants
TrSet(s) == {s[k] : k \in DOMAIN s}
TrInstances == TrSet(TrConstants.instances)
TrDomains == TrSet(TrConstants.domains)
TrProviders == TrSet(TrConstants.providers)
TrSwaps == TrConstants.swaps

-----------------------------------------------------------------------------
(* base.tla's history variables, for the action the next label names *)

TrObserve ==
    CASE Next1 \in {"Create", "SwapStart"} -> Bind(Step.provider)
      [] Next1 = "SwapFail"                -> Bind(prior[Step.instance])
      [] Next1 = "Complete"                -> SdkRuns(bound[domainOf[Step.instance]])
      [] Next1 = "InitSettle"              -> IF Step.ok THEN SdkRuns(Step.provider) ELSE Kept
      [] Next1 = "SdkShutOld"              -> SdkShot(Step.provider)
      [] OTHER                             -> Kept

-----------------------------------------------------------------------------
(* Init, Next, acceptance *)

\* Register 42: some behaviour consumed every label.  Register 43: the most labels any behaviour consumed.
ASSUME TraceRegistersCleared == TLCSet(42, FALSE) /\ TLCSet(43, 0)

TraceInit ==
    /\ TInit
    /\ rebound = {}
    /\ sdkHits = {}

TraceNext ==
    /\ TraceStep
    /\ TrObserve
    /\ i' > TLCGet(43) => TLCSet(43, i')
    \* the whole trace matched: accept, and stop exploring (TLC still evaluates the POSTCONDITION)
    /\ i' = Len(Trace) => TLCSet(42, TRUE) /\ TLCSet("exit", TRUE)

traceAllVars == << allVars, traceVars >>

TraceSpecExt == TraceInit /\ [][TraceNext]_traceAllVars

\* The POSTCONDITION: some behaviour consumed every label.  On rejection it prints how far the best one got.
TraceMatched ==
    LET ok == Len(Trace) = 0 \/ TLCGet(42) = TRUE
        got == TLCGet(43)
    IN /\ ~ok => PrintT(<< "TRACE REJECTED: labels matched", got, "of", Len(Trace), "; next label",
                           IF got < Len(Trace) THEN Trace[got + 1].action ELSE "END" >>)
       /\ ok
=============================================================================
