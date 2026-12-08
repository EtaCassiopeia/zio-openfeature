--------------------------------- MODULE MC ---------------------------------
(***************************************************************************)
(* Model-checking wrapper for base.tla.  The supplement's fault actions    *)
(* (base.tla ExtFaultNext: the brief's fault model, Sec. 3.3) are each     *)
(* bounded by a counter that is checked and incremented in the same step;  *)
(* the reactive steps (base.tla ExtReactiveNext: Lifecycle's actions and   *)
(* the new reactive ones) pass through unbounded.  Lifecycle's own faults  *)
(* stay bounded by its constants (MaxSwaps, MaxEvents, Behaviours,         *)
(* AllowDeath).  No VIEW: the counters stay in the state, so a state       *)
(* reached with a fault to spare is not merged with one that spent it.     *)
(*                                                                         *)
(* Every cfg substitutes CallShutdowns <- CallShutdownsAbsorbing           *)
(* (base.tla: the wrapper's once-per-cycle shutdown).                      *)
(***************************************************************************)
EXTENDS base

CONSTANTS
    MaxAdmitElapsed,      \* Admit waits that elapse with the SDK's shutdown still queued (Scenario 1)
    MaxRollbackTimeouts,  \* rollbacks whose own wait times out (Scenario 3)
    MaxWatcherElapsed,    \* orphan-watcher waits that elapse with the SDK's shutdown still queued (Scenario 3)
    MaxSiblingMoves,      \* sibling swaps off a provider whose SDK shutdown then stays queued (Scenario 4)
    MaxSiblingTearDowns   \* teardowns of the API by its owner, another instance (Scenario 4)

ASSUME MCConstantsOK ==
    {MaxAdmitElapsed, MaxRollbackTimeouts, MaxWatcherElapsed, MaxSiblingMoves, MaxSiblingTearDowns} \subseteq Nat

VARIABLE faults

mcVars == << allVars, faults >>

FaultKeys == {"admitElapsed", "rollbackTimeout", "watcherElapsed", "siblingMove", "siblingTearDown"}

Bump(k) == faults' = [faults EXCEPT ![k] = @ + 1]

-----------------------------------------------------------------------------
(* Counter-bounded fault wrappers *)

MCSwapStartAdmitElapsed ==
    /\ faults["admitElapsed"] < MaxAdmitElapsed
    /\ \E p \in All : SwapStartAdmitElapsed(p)
    /\ UNCHANGED extVars
    /\ Bump("admitElapsed")

MCSwapRollbackTimeout ==
    /\ faults["rollbackTimeout"] < MaxRollbackTimeouts
    /\ SwapRollbackTimeout
    /\ UNCHANGED extVars
    /\ Bump("rollbackTimeout")

MCOrphanResolvedWaitElapsed ==
    /\ faults["watcherElapsed"] < MaxWatcherElapsed
    /\ \E o \in orphans : Kept(OrphanResolvedWaitElapsed(o))
    /\ Bump("watcherElapsed")

MCSiblingMovesOff ==
    /\ faults["siblingMove"] < MaxSiblingMoves
    /\ \E x \in Providers : SiblingMovesOff(x)
    /\ Bump("siblingMove")

MCSiblingOwnerTearDown ==
    /\ faults["siblingTearDown"] < MaxSiblingTearDowns
    /\ SiblingOwnerTearDown
    /\ Bump("siblingTearDown")

MCFaultNext ==
    \/ MCSwapStartAdmitElapsed
    \/ MCSwapRollbackTimeout
    \/ MCOrphanResolvedWaitElapsed
    \/ MCSiblingMovesOff
    \/ MCSiblingOwnerTearDown

-----------------------------------------------------------------------------
(* Init, Next, Spec *)

MCLifecycleNext == (ExtReactiveNext /\ UNCHANGED faults) \/ MCFaultNext

MCNext ==
    \/ MCLifecycleNext /\ UNCHANGED evals
    \/ EvalNext /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns,
                                swaps, sdkVars, extVars, faults >>

MCInit == ExtInit /\ faults = [k \in FaultKeys |-> 0]

MCSpec == MCInit /\ [][MCNext]_mcVars

-----------------------------------------------------------------------------
(* Liveness: base.tla ExtFairSpec over the MC wrappers.  The bounded waits *)
(* are library steps and get fairness (a bounded fault, once spent, is     *)
(* disabled); providers get none; ShutdownReturnsLate gets none.           *)

MCLibrarySwapStep == (Kept(LibrarySwapStep) /\ UNCHANGED faults) \/ MCSwapRollbackTimeout

MCWatcherStep == ((\E o \in orphans : Kept(OrphanResolved(o))) /\ UNCHANGED faults) \/ MCOrphanResolvedWaitElapsed

MCSdkQueuedShutdown ==
    /\ \E p \in All : Kept(SdkShutDownOld(p) /\ shuts[p] = 0) \/ (SdkShutDownOldAbsorbed(p) /\ UNCHANGED extVars)
    /\ UNCHANGED faults

MCLiveSpec ==
    /\ MCSpec
    /\ WF_mcVars(MCLibrarySwapStep /\ UNCHANGED evals)
    /\ WF_mcVars(ExtShutdownDone /\ UNCHANGED << evals, faults >>)
    /\ WF_mcVars((\E ev \in events : Kept(Deliver(ev))) /\ UNCHANGED << evals, faults >>)
    /\ WF_mcVars(MCWatcherStep /\ UNCHANGED evals)
    /\ WF_mcVars(Kept(FinishStarting) /\ UNCHANGED << evals, faults >>)
    /\ WF_mcVars(MCSdkQueuedShutdown /\ UNCHANGED evals)
    /\ WF_mcVars((\E x \in All : SdkShutDownSibling(x)) /\ UNCHANGED << evals, faults >>)

\* The counters' type, for the cfgs' structural invariants.
MCTypeInv == ExtTypeInv /\ faults \in [FaultKeys -> Nat]

-----------------------------------------------------------------------------
(* Witnesses in one run (MC_witness.cfg): each new branch must be reached. *)
(* WitnessRecord is an invariant that always holds and records, in TLC     *)
(* registers, each base.tla witness predicate it sees violated;            *)
(* WitnessesReached, the POSTCONDITION, fails naming the branches never    *)
(* reached.  Run with -workers 1: the postcondition reads worker 0's       *)
(* registers.                                                              *)

WitnessRegister ==
    [ NoAdmitElapsedSwap         |-> 51,
      NoStillShuttingDownRefusal |-> 52,
      NoRollbackTimeout          |-> 53,
      NoWatcherSelfShutdown      |-> 54,
      NoSiblingQueued            |-> 55 ]

ASSUME WitnessRegistersCleared == \A w \in DOMAIN WitnessRegister : TLCSet(WitnessRegister[w], FALSE)

WitnessRecord ==
    /\ ~NoAdmitElapsedSwap         => TLCSet(WitnessRegister["NoAdmitElapsedSwap"], TRUE)
    /\ ~NoStillShuttingDownRefusal => TLCSet(WitnessRegister["NoStillShuttingDownRefusal"], TRUE)
    /\ ~NoRollbackTimeout          => TLCSet(WitnessRegister["NoRollbackTimeout"], TRUE)
    /\ ~NoWatcherSelfShutdown      => TLCSet(WitnessRegister["NoWatcherSelfShutdown"], TRUE)
    /\ ~NoSiblingQueued            => TLCSet(WitnessRegister["NoSiblingQueued"], TRUE)
    \* every branch reached: stop exploring (TLC still evaluates the POSTCONDITION)
    /\ (\A w \in DOMAIN WitnessRegister : TLCGet(WitnessRegister[w]) = TRUE) => TLCSet("exit", TRUE)

WitnessesReached ==
    LET missing == {w \in DOMAIN WitnessRegister : TLCGet(WitnessRegister[w]) # TRUE} IN
    /\ missing # {} => PrintT(<< "witnesses never reached", missing >>)
    /\ missing = {}
=============================================================================
