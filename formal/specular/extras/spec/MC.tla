---------------------------------- MODULE MC ----------------------------------
(***************************************************************************)
(* Model checking of base.tla: the faults are bounded, nothing else is.    *)
(*                                                                         *)
(* The faults are a change of the file or of a system property, a reload() *)
(* whose fiber is interrupted, and the interrupt of the SDK's threads.     *)
(* The state of base.tla already counts each of them, so a limit here is   *)
(* checked and used up in one step without a counter of its own: file.v    *)
(* and prop are the numbers of changes, rOutcome shows the abandoned       *)
(* reloads, and `interrupted` is set once.                                 *)
(*                                                                         *)
(* How the delegate's calls end is not a fault that is injected on top: it *)
(* is what the code has to cope with, and ConstructModes, StartModes and   *)
(* StopModes choose from it.                                               *)
(*                                                                         *)
(* MC.cfg          the invariants that hold on the code as it is           *)
(* MC_hunt_*.cfg   one mechanism of the brief each; _c<n> continues past a *)
(*                 violation that an earlier one stops at, with the        *)
(*                 invariant switched off or its cause left out            *)
(* MC_hunt_*_live.cfg   the two liveness properties                        *)
(***************************************************************************)
EXTENDS base, TLC

CONSTANTS
    FileLimit,       \* changes of the file
    PropLimit,       \* changes of a system property
    AbandonLimit,    \* reloads whose fiber is interrupted
    InterruptLimit   \* 1 if api.shutdown() may interrupt the SDK's threads, else 0

MCChangeFile(c) == file.v < FileLimit /\ ChangeFile(c)

MCChangeProperty == prop < PropLimit /\ ChangeProperty

MCAbandonReload(r) == Cardinality({q \in Reloads : rOutcome[q] = "abandoned"}) < AbandonLimit /\ AbandonReload(r)

MCInterrupt == InterruptLimit > 0 /\ Interrupt

MCNext ==
    \/ DeferredSteps
    \/ MCInterrupt
    \/ HoconSteps
    \/ \E c \in Contents : MCChangeFile(c)
    \/ MCChangeProperty
    \/ \E r \in Reloads : MCAbandonReload(r)
    \/ ChannelNext
    \/ Done

MCSpec == Init /\ [][MCNext]_vars

\* The fairness, and the code that justifies it, is in Deferred.tla.  No fault action is fair.
LiveSpec == MCSpec /\ DeferredFairness

\* The threads of one kind are alike.  For safety only.
Symmetry ==
    UNION {Permutations(S) : S \in {Domains, Evals, Readers, Reloads, HEvals, Channels, Emissions}}

-----------------------------------------------------------------------------
(* Premise checks.  Each says that the premise of a property never comes true; put in place of the property, it has  *)
(* to be violated, or the property holds for nothing.                                                                *)

\* BuiltDelegateEventuallyShutDown
NoBuiltDelegateToStop == ~(st = "Shutdown" /\ dPhase # "none")

\* FailedStartIsReported
NoFailedStart == ~FailedStart

-----------------------------------------------------------------------------
(* Action constraints for continuation runs: each leaves out one cause of a violation, to see whether there is       *)
(* another.                                                                                                          *)

\* Without D-5: the copies of the system properties are published in the order in which they were taken.
CopiesPublishedInOrder == snap'.pv >= snap.pv

\* Without D-4: no load adopts a copy that somebody publishes while it runs.
NoAdoptionDuringALoad == cacheTok' = cacheTok \/ cacheLock = "none"

\* Without D-1 and D-2: no reload() takes the flag away from an evaluation that is between its two reads.
FlagStaysBetweenTheReads == (\E e \in HEvals : hev[e].pc = "second") => Present(cfg')

=============================================================================
