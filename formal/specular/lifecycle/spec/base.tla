-------------------------------- MODULE base --------------------------------
(***************************************************************************)
(* The supplied provider-lifecycle model (Lifecycle.tla, adopted          *)
(* unchanged), extended with the Scenario supplement of the BYOM Phase 2  *)
(* brief (../modeling-brief.md, Sec. 2 and 4).  Lifecycle.tla takes both  *)
(* of the library's bounded waits on the SDK's queued shutdown as guards, *)
(* models shutdown as one step, folds a rollback's wait into one step and *)
(* has one instance.  This module adds the branches those choices leave   *)
(* out:                                                                   *)
(*                                                                         *)
(*   - Admit's wait elapsing with the SDK's shutdown still queued          *)
(*     (Scenario 1);                                                       *)
(*   - a shutdown() still running (StillShuttingDown, Scenario 2);         *)
(*   - a rollback whose wait times out, and the orphan watcher's own       *)
(*     elapsed wait (Scenario 3);                                          *)
(*   - the SDK's queued shutdowns a sibling instance leaves, and the       *)
(*     owner's teardown (Scenario 4).                                      *)
(*                                                                         *)
(* Nothing of Lifecycle is redefined.  ExtNext lists Lifecycle's actions,  *)
(* each with the frame of the new variables (Kept), adds the new actions,  *)
(* and strengthens two guards: a swap start needs ~running[p], and         *)
(* SdkShutDownOld(p) reaches the provider only when its current cycle is   *)
(* not already shut down (shuts[p] = 0); SdkShutDownOldAbsorbed covers the *)
(* other case.  Both strengthened guards hold on every behaviour of        *)
(* Lifecycle's Spec (running stays FALSE there; ShutDownAtMostOnce), so    *)
(* with the new actions disabled ExtNext allows exactly Lifecycle's steps. *)
(*                                                                         *)
(* Source paths are relative to source/core/src/main/scala/zio/openfeature *)
(* (FFL = FeatureFlagsLive.scala; internal/X.scala written X.scala).      *)
(***************************************************************************)
EXTENDS Lifecycle

VARIABLES
    running,     \* a shutdown() call reached the provider and has not returned: ManagedProvider.shutDownRunning
                 \* (ManagedProvider.scala:175).  Only a call that hangs stays running past the step that made it.
    sibPending,  \* the SDK has queued a shutdown of the provider decided for a sibling instance's slot (another slot of
                 \* this API), keyed by that slot's old state manager; none of this instance's guards sees it
    apiTornBy    \* ghost: who tore the API down: "none", "self" (this instance) or "sibling" (the API's owner)

extVars == << running, sibPending, apiTornBy >>
allVars == << vars, extVars >>

ExtTypeInv ==
    /\ TypeInv
    /\ running \in [All -> BOOLEAN]
    /\ sibPending \in [All -> BOOLEAN]
    /\ apiTornBy \in {"none", "self", "sibling"}

-----------------------------------------------------------------------------
(* Frames *)

\* A shutdown() that reaches a provider whose current registration's shutdown hangs keeps running after the step that
\* made it: the library abandons the call at its bound (ProviderRegistration.failedProviderShutdownTimeout,
\* OrphanedProviders.scala:170-186); the SDK's executor never does.  Every shutdown site counts a call that reaches the
\* provider in `shuts` (CallShutdowns, Lifecycle.tla:264-268), so this reads the calls off `shuts`.
RunningNext ==
    running' = [p \in All |-> running[p] \/ (shuts'[p] > shuts[p] /\ shutBehaviour[p] = "hangs")]

\* A Lifecycle action, unchanged, with the frame of the new variables.
Kept(A) == A /\ RunningNext /\ UNCHANGED << sibPending, apiTornBy >>

\* CallShutdowns (Lifecycle.tla:264-268) with the wrapper's once-per-cycle shutdown: a call on a provider whose current
\* cycle is already shut down returns without reaching it (ManagedProvider.scala:232-233), so it is neither counted nor
\* given an outcome.  `shuts` then counts the calls that reach the provider, as Lifecycle's comment on it says.  Every
\* cfg of this suite substitutes it for Lifecycle's (CallShutdowns <- CallShutdownsAbsorbing), so the supplied
\* actions' shutdown sites (SwapRollback, SwapRollbackRefused, OrphanResolved, TearDown) absorb too.  On Lifecycle's
\* behaviours no call meets a shut-down cycle (ShutDownAtMostOnce), so there the two are the same.
CallShutdownsAbsorbing(S) ==
    LET reached == {p \in S : shuts[p] = 0} IN
    /\ shuts' = [p \in All |-> shuts[p] + (IF p \in reached THEN 1 ELSE 0)]
    /\ shutOutcome' = [p \in All |-> IF p \in reached THEN ShutOutcomeOf(shutBehaviour[p]) ELSE shutOutcome[p]]

-----------------------------------------------------------------------------
(* Scenario 1 and 2: Admit (FFL.scala:944-976, LifecycleState.scala:343-372) *)

\* The refusals Admit makes before it looks at the SDK's shutdown, in its order: Closed (LifecycleState.scala:349),
\* StillInitializing (351), PendingOrphan (352-354), HeldBy (355-359); and the swap's own preconditions
\* (Lifecycle.tla:289-293, without its guard ~oldPending[p], which is the wait).
AdmitGuards(p) ==
    /\ lock = "free" /\ ~shutDown /\ ~closed /\ ~Settling
    /\ p # bound /\ inits[p] = 0
    /\ ~\E q \in All : prevOf[q] = p /\ inits[q] > 0
    /\ ~\E o \in orphans : o.prev = p

\* SwapStart's effects (Lifecycle.tla:294-301): FFL.scala:788-808, the gate up, NotReady, the generation moves.
StartSwapTo(p) ==
    /\ swaps < MaxSwaps
    /\ swaps' = swaps + 1
    /\ lock' = "swap"
    /\ gate' = TRUE
    /\ status' = "NotReady"
    /\ swap' = [new |-> p, prev |-> installed, phase |-> "bind", before |-> status, settled |-> "NONE"]
    /\ installed' = p
    /\ UNCHANGED << pending, orphans, bridgeOn, shutDown, closed, sdkVars, owns >>

\* Admit asked for AwaitSdkShutDown(p) (LifecycleState.scala:363-371: an entry (holder -> p) whose holder returned
\* normally while p's cycle is not shut down, ProviderRegistration.scala:192-193), and the wait elapsed
\* (ManagedProvider.awaitShutDown, ManagedProvider.scala:201-211, bounded by OrphanedProviders.SdkShutDownWait = 3 s)
\* with the SDK's task still queued and no shutdown of p running: SdkShutDownAwaited(p, stillRunning = false) refuses
\* nothing and drops the entry (LifecycleState.scala:309-312, FFL.scala:964-972), and the swap proceeds.  The guards
\* runSwap adds (FFL.scala:769-786: unheldWithShutdownQueued, ProviderRegistration.scala:480-494) need the holder still
\* initializing (FFL.scala:523-528), which it is not, so they pass.  A fault: the SDK's executor delayed past the bound.
SwapStartAdmitElapsed(p) ==
    /\ AdmitGuards(p)
    /\ oldPending[p] /\ shuts[p] = 0
    /\ ~running[p]
    /\ StartSwapTo(p)

\* Admit with p's cycle already shut down (the orphan watcher shut it down when its own wait elapsed:
\* OrphanResolvedWaitElapsed): the entry is released (shutDownFinished, ProviderRegistration.scala:192-193,
\* ManagedProvider.scala:196), so Admit does not wait at all (LifecycleState.scala:363-371), although the SDK's shutdown
\* of p's earlier registration is still queued.  A shutdown of p still running keeps the entry unreleased: the wait,
\* then StillShuttingDown.
SwapStartReleased(p) ==
    /\ AdmitGuards(p)
    /\ oldPending[p] /\ shuts[p] >= 1
    /\ ~running[p]
    /\ StartSwapTo(p)

\* A shutdown() that hung returns after all (ManagedProvider.scala:246-258 completes lastEnded).  No fairness: a provider
\* call may hang forever.
ShutdownReturnsLate(p) ==
    /\ running[p]
    /\ running' = [running EXCEPT ![p] = FALSE]
    /\ UNCHANGED << vars, sibPending, apiTornBy >>

\* The SDK's executor runs a shutdown it queued for a provider whose wrapper cycle is already shut down: the wrapper's
\* shutdown() returns without reaching the provider (once per cycle, ManagedProvider.scala:232-233).  Lifecycle's
\* SdkShutDownOld(p) is the case shuts[p] = 0, where the call reaches the provider in whatever cycle it is in: a
\* provider bound again since the SDK decided the shutdown (the decision is per state manager) is reached under its new
\* registration (ManagedProvider.scala:227-249).
SdkShutDownOldAbsorbed(p) ==
    /\ oldPending[p] /\ shuts[p] >= 1
    /\ oldPending' = [oldPending EXCEPT ![p] = FALSE]
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, swaps,
                    bound, sdk, inits, ran, prevOf, events, emitted, shuts, shutBehaviour, shutOutcome, twoInits, dead >>

-----------------------------------------------------------------------------
(* Scenario 3: the rollback's own wait times out, and the watcher's wait   *)

\* rollBack (FFL.scala:362-433): the failed swap registers the previous provider again (restoreSdkRegistration,
\* FFL.scala:331-349), which starts its initialize(), and the rollback's bounded wait times out (stillHolds:
\* TimeoutException, FFL.scala:366-370).  The restored registration is recorded as replacing the failed provider
\* (replacedBy, FFL.scala:536-541); an owner records the failed provider as an orphan watched against the restored
\* registration, a non-owner leaves it to the API's owner (recordOrphan, FFL.scala:1013-1043); the swap fails with
\* status Error.  The restored provider's initialize() still runs, as a timed-out swap's does (SwapTimeout), so it is
\* `pending`.  The guards are SwapRollback's (Lifecycle.tla:407-409).
SwapRollbackTimeout ==
    /\ swap # None /\ swap.phase = "wait"
    /\ sdk[swap.new] \in {"ERROR", "FATAL"} /\ ~ran[swap.new]
    /\ ~(pending = swap.prev /\ sdk[swap.prev] = "NOT_READY")
    /\ LET prev == swap.prev
           failed == swap.new IN
       /\ twoInits' = (twoInits \/ inits[prev] > 0)
       /\ installed' = prev
       /\ bound' = prev
       /\ prevOf' = [prevOf EXCEPT ![prev] = failed]
       /\ inits' = [inits EXCEPT ![prev] = @ + 1]
       /\ ran' = [ran EXCEPT ![prev] = FALSE]
       /\ dead' = [dead EXCEPT ![prev] = FALSE]
       /\ sdk' = [sdk EXCEPT ![prev] = "NOT_READY"]
       /\ status' = "Error"
       /\ pending' = prev
       /\ orphans' = Freeze(orphans, prev) \cup (IF owns THEN {Watch(failed, prev)} ELSE {})
    /\ swap' = Outcome("NONE")
    /\ UNCHANGED << lock, gate, bridgeOn, shutDown, closed, events, emitted, shuts, oldPending, shutBehaviour,
                    shutOutcome, swaps, owns >>

\* OrphanedProviders.settle, Some(true) (OrphanedProviders.scala:110-136): the watched registration returned normally;
\* the watcher waits SdkShutDownWait for the SDK's shutdown of the previous provider (awaitShutDown, line 129) and, when
\* that elapses with no shutdown in this cycle (shutDownInCycle false, line 130), shuts it down itself (shutDown,
\* OrphanedProviders.scala:170-186); the entry is dropped (OrphanDropped, line 154).  The SDK's task stays queued.  A
\* fault: the SDK's executor delayed past the bound.  Lifecycle's OrphanResolved takes the wait as the guard
\* Released(o) => ~oldPending[o.prev] (Lifecycle.tla:562).
OrphanResolvedWaitElapsed(o) ==
    /\ o \in orphans
    /\ View(o) \in {"READY", "STALE", "ERROR", "FATAL"} /\ Released(o)
    /\ oldPending[o.prev] /\ shuts[o.prev] = 0
    /\ orphans' = orphans \ {o}
    /\ CallShutdown(o.prev)
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, bridgeOn, shutDown, closed,
                    bound, sdk, inits, ran, prevOf, events, emitted, oldPending, shutBehaviour, twoInits, dead, swaps,
                    owns >>

-----------------------------------------------------------------------------
(* The API teardown with the wrapper's once-per-cycle shutdown             *)

\* TearDown (Lifecycle.tla:574-582) reaches each provider once; a provider whose current cycle is already shut down (a
\* late SDK shutdown or the watcher reached it) is not reached again (ManagedProvider.scala:232-233).  On Lifecycle's
\* behaviours every provider in TearDownShuts has shuts = 0 (ShutDownAtMostOnce), so this is TearDown there.  The SDK's
\* executor runs every shutdown it queued, a sibling's included.
TearDownShutsExt == {p \in TearDownShuts : shuts[p] = 0}

TearDownExt ==
    /\ ~Settling
    /\ CallShutdowns(TearDownShutsExt)
    /\ oldPending' = [p \in All |-> FALSE]
    /\ inits' = [p \in All |-> 0]
    /\ orphans' = {}

\* ShutdownDone (Lifecycle.tla:600-607) with TearDownExt: FFL.scala:1119-1161, teardown(tearDownApi = ownsApi).
ExtShutdownDone ==
    /\ lock = "shutdown"
    /\ IF shutDown \/ closed \/ ~owns
         THEN UNCHANGED << shuts, shutOutcome, oldPending, inits, orphans, sibPending, apiTornBy >>
         ELSE /\ TearDownExt
              /\ sibPending' = [p \in All |-> FALSE]
              /\ apiTornBy' = "self"
    /\ status' = "NotReady"
    /\ shutDown' = TRUE
    /\ lock' = "free"
    /\ RunningNext
    /\ UNCHANGED << installed, gate, swap, pending, bridgeOn, closed,
                    bound, sdk, ran, prevOf, events, emitted, shutBehaviour, twoInits, dead, swaps, owns >>

\* ScopeClose (Lifecycle.tla:610-618) with TearDownExt: FeatureFlagsFactories.scala:66-84, the scope finalizer.
ExtScopeClose ==
    /\ lock = "free" /\ ~closed
    /\ closed' = TRUE
    /\ bridgeOn' = FALSE
    /\ IF shutDown \/ ~owns
         THEN UNCHANGED << shuts, shutOutcome, oldPending, inits, orphans, sibPending, apiTornBy >>
         ELSE /\ TearDownExt
              /\ sibPending' = [p \in All |-> FALSE]
              /\ apiTornBy' = "self"
    /\ RunningNext
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, shutDown,
                    bound, sdk, ran, prevOf, events, emitted, shutBehaviour, twoInits, dead, swaps, owns >>

-----------------------------------------------------------------------------
(* Scenario 4: a sibling instance on the same OpenFeatureAPI               *)
(* (../modeling-brief-siblings.md)                                         *)

\* A sibling instance, in another slot of this API, swapped off provider x and its new registration's initialize()
\* returned: the SDK decided x's shutdown for that slot's old state manager and queued it on its executor
\* (ProviderRepository.shutDownOld), and the sibling's swap ended and released its swap-off claim (FFL.scala:784,
\* ApiInstances.scala:86-91).  Its registration's outcome completed in ManagedProvider.runAttempt
\* (ManagedProvider.scala:304-326) before the SDK thread got to shutDownOld, so `initializing` is false
\* (ProviderRegistration.scala:187) and unheldWithShutdownQueued (ProviderRegistration.scala:480-494) lets this instance
\* bind x.  This instance has never registered x (sdk[x] = "NONE"), so nothing it records names x, and is not swapping
\* to it (x # installed): while the sibling holds x the registry refuses this instance's swap to it (formal/registry).
\* A fault (an environment step), counter-bounded in MC.
SiblingMovesOff(x) ==
    /\ x \in Providers /\ sdk[x] = "NONE" /\ x # installed /\ ~sibPending[x]
    /\ ~shutDown /\ ~closed /\ apiTornBy = "none"
    /\ sibPending' = [sibPending EXCEPT ![x] = TRUE]
    /\ UNCHANGED << vars, running, apiTornBy >>

\* The SDK's executor runs that shutdown.  It reaches x's wrapper (one per provider, shared by every binding,
\* ManagedProvider.scala:20-37) in whatever cycle it is in: when this instance has bound x since, x's cycle never ended
\* and the call reaches the provider this instance now serves (ManagedProvider.scala:227-249).  Otherwise it ends the
\* sibling's registration, which this instance does not track.
SdkShutDownSibling(x) ==
    /\ sibPending[x]
    /\ sibPending' = [sibPending EXCEPT ![x] = FALSE]
    /\ IF x = bound /\ shuts[x] = 0 THEN CallShutdown(x) ELSE UNCHANGED << shuts, shutOutcome >>
    /\ RunningNext
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, swaps,
                    bound, sdk, inits, ran, prevOf, events, emitted, oldPending, shutBehaviour, twoInits, dead,
                    apiTornBy >>

\* The API's owner, another instance, shuts down or closes.  It retires this instance first
\* (ApiInstances.retireSiblings, FFL.scala:1119-1126: retire = teardown(tearDownApi = false), under this instance's swap
\* lock, so not during a swap), then tears the API down (ProviderRegistration.boundedApiShutdown,
\* FeatureFlagsFactories.scala:75-81, FFL.scala:1128-1161): every provider bound on it, and every shutdown the SDK
\* queued.  Only for an instance that does not own its API: one owner per API (two owners are outside the model).
SiblingOwnerTearDown ==
    /\ ~owns /\ lock = "free" /\ ~shutDown /\ ~closed /\ apiTornBy = "none"
    /\ status' = "NotReady"
    /\ shutDown' = TRUE
    /\ bridgeOn' = FALSE
    /\ TearDownExt
    /\ sibPending' = [p \in All |-> FALSE]
    /\ apiTornBy' = "sibling"
    /\ RunningNext
    /\ UNCHANGED << installed, lock, gate, swap, pending, closed, owns, swaps,
                    bound, sdk, ran, prevOf, events, emitted, shutBehaviour, twoInits, dead >>

-----------------------------------------------------------------------------
(* Next *)

\* The steps that react to state already there: Lifecycle's actions with the new frame, and the new reactive ones.
ExtReactiveNext ==
    \/ \E p \in All : Kept(SwapStart(p) /\ ~running[p])
    \/ \E p \in All : SwapStartReleased(p) /\ UNCHANGED extVars
    \/ Kept(SdkBind)
    \/ Kept(SdkBindFail)
    \/ Kept(SwapRollbackUnbound)
    \/ \E p \in All : Kept(SdkInitOk(p)) \/ Kept(SdkInitFail(p))
    \/ \E p \in All : Kept(SdkShutDownOld(p) /\ shuts[p] = 0)
    \/ \E p \in All : SdkShutDownOldAbsorbed(p) /\ UNCHANGED extVars
    \/ Kept(SwapDone)
    \/ Kept(SwapTimeout)
    \/ Kept(SwapFailNoRollback)
    \/ \E ok, early \in BOOLEAN, r \in {"READY", "STALE", "ERROR", "FATAL"} : Kept(SwapRollback(ok, r, early))
    \/ Kept(SwapRollbackRefused)
    \/ Kept(SwapReconcile)
    \/ Kept(CallerInterrupt)
    \/ \E p \in All, e \in {"READY", "STALE", "ERROR", "FATAL"} : Kept(Emit(p, e))
    \/ \E p \in All : Kept(EmitStaleWhileStarting(p))
    \/ \E p \in All : Kept(Die(p))
    \/ \E ev \in events : Kept(Deliver(ev))
    \/ \E o \in orphans : Kept(OrphanResolved(o))
    \/ Kept(ShutdownStart)
    \/ ExtShutdownDone
    \/ ExtScopeClose
    \/ \E p \in All : ShutdownReturnsLate(p)
    \/ \E x \in All : SdkShutDownSibling(x)

\* The steps that inject a fault the brief's fault model names (Sec. 3.3); MC.tla bounds each with a counter.
ExtFaultNext ==
    \/ \E p \in All : SwapStartAdmitElapsed(p) /\ UNCHANGED extVars
    \/ SwapRollbackTimeout /\ UNCHANGED extVars
    \/ \E o \in orphans : Kept(OrphanResolvedWaitElapsed(o))
    \/ \E x \in Providers : SiblingMovesOff(x)
    \/ SiblingOwnerTearDown

ExtLifecycleNext == ExtReactiveNext \/ ExtFaultNext

ExtNext ==
    \/ ExtLifecycleNext /\ UNCHANGED evals
    \/ EvalNext /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns,
                                swaps, sdkVars, extVars >>

ExtInit ==
    /\ Init
    /\ running = [p \in All |-> FALSE]
    /\ sibPending = [p \in All |-> FALSE]
    /\ apiTornBy = "none"

ExtSpec == ExtInit /\ [][ExtNext]_allVars

-----------------------------------------------------------------------------
(* Fairness and progress: FairSpec (Lifecycle.tla:707-717) for ExtNext     *)

\* The library's own swap steps; the rollback's timeout is one of them, enabled while the restored provider's call runs
\* (its bounded wait, ProviderRegistration.scala:203-240).
ExtLibrarySwapStep == Kept(LibrarySwapStep) \/ (SwapRollbackTimeout /\ UNCHANGED extVars)

ExtFairSpec ==
    /\ ExtSpec
    /\ WF_allVars(ExtLibrarySwapStep /\ UNCHANGED evals)
    /\ WF_allVars(ExtShutdownDone /\ UNCHANGED evals)
    /\ WF_allVars((\E ev \in events : Kept(Deliver(ev))) /\ UNCHANGED evals)
    \* the watcher acts on a resolved watch, its bounded wait included (OrphanedProviders.scala:110-160)
    /\ WF_allVars((\E o \in orphans : Kept(OrphanResolved(o)) \/ Kept(OrphanResolvedWaitElapsed(o))) /\ UNCHANGED evals)
    /\ WF_allVars(Kept(FinishStarting) /\ UNCHANGED evals)
    \* the SDK's executor runs every shutdown it queued
    /\ WF_allVars((\E p \in All : Kept(SdkShutDownOld(p) /\ shuts[p] = 0) \/ (SdkShutDownOldAbsorbed(p) /\ UNCHANGED extVars))
                  /\ UNCHANGED evals)
    /\ WF_allVars((\E x \in All : SdkShutDownSibling(x)) /\ UNCHANGED evals)

-----------------------------------------------------------------------------
(* Invariants of the supplement (brief Sec. 5)                             *)

\* Priority question 2: no live instance's bound provider has a shutdown() still running.
BoundNotShuttingDown == (~shutDown /\ ~closed) => ~running[bound]

\* Priority questions 1, 3, 4: idle and live, the instance never reports a serving status for a provider whose
\* registration has been shut down (the user-visible consequence of a late shutdown reaching it).
ServedNotShutDown == (swap = None /\ ~shutDown /\ ~closed /\ status \in {"Ready", "Stale"}) => shuts[installed] = 0

\* Priority question 3: one orphan entry per provider, so each is settled or torn down once (the watcher's claimed CAS,
\* OrphanedProviders.scala:110-116, and resolveAll, 101-105).
OrphanEntryUnique == \A p \in All : Cardinality({o \in orphans : o.prev = p}) <= 1

\* Priority question 4: only an owner tears the API down (FFL.scala:1119-1121, FeatureFlagsFactories.scala:75-81) ...
OnlyOwnerTearsDown == apiTornBy = "self" => owns

\* ... and the owner's teardown comes after it retired this non-owner (ApiInstances.retireSiblings).
RetiredBeforeTearDown == apiTornBy = "sibling" => (shutDown /\ ~owns)

-----------------------------------------------------------------------------
(* Witnesses: expected VIOLATED (MC_witness.cfg, TLC -continue), showing   *)
(* each new branch is reachable.                                           *)

NoAdmitElapsedSwap == ~(swap # None /\ swap.phase = "bind" /\ oldPending[swap.new] /\ shuts[swap.new] = 0)
NoStillShuttingDownRefusal == ~\E p \in All : AdmitGuards(p) /\ running[p] /\ swaps < MaxSwaps
NoRollbackTimeout == ~(swap # None /\ swap.phase = "reconcile" /\ pending = swap.prev /\ bound = swap.prev
                       /\ inits[swap.prev] > 0)
NoWatcherSelfShutdown == ~\E p \in All : oldPending[p] /\ shuts[p] >= 1
NoSiblingQueued == ~\E x \in All : sibPending[x] /\ x = bound
=============================================================================
