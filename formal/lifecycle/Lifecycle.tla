----------------------------- MODULE Lifecycle -----------------------------
(***************************************************************************)
(* The provider-lifecycle protocol of zio-openfeature's FeatureFlagsLive,  *)
(* with the OpenFeature Java SDK (1.23.0) as its environment.             *)
(*                                                                         *)
(* The library: setProvider's swap (gate, outcome, rollback), the event   *)
(* bridge (status from the SDK's state for the slot), the providers a     *)
(* timed-out swap leaves behind (OrphanedProviders), shutdown and the     *)
(* scope close.  The SDK: it binds a new provider to the slot before      *)
(* initialize(), queues the previous one's shutdown only after a          *)
(* successful initialize() and runs it later on its executor, sets a      *)
(* provider's state when it emits an event, and                           *)
(* delivers events to the bridge later, in any order, and only for the    *)
(* provider bound to the slot.                                            *)
(*                                                                         *)
(* Action names follow the lifecycle probe points (internal/LifecycleProbe);*)
(* README.md maps each action to the code.  Time is not modelled: a       *)
(* timeout is an action that is enabled while an initialize() runs.       *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets, TLC

CONSTANTS
    P0,          \* the provider the instance is built with
    Providers,   \* providers setProvider can install besides P0
    MaxSwaps,    \* how many swaps may start in one behaviour
    MaxEvents,   \* how many events providers may emit in one behaviour
    MaxEvals,    \* how many evaluations may run in one behaviour; 0 leaves evaluation out
    AllowDeath,  \* whether a provider may stop working without reporting it (Die); TRUE only in Witness.cfg
    Behaviours,  \* what a provider's shutdown() may do: a subset of {"ok", "throws", "hangs"} holding "ok"
    Branches,    \* the optional branches the behaviours may take: a subset of BranchNames ({} leaves them all out)
    None

All == {P0} \cup Providers

\* The branches a cfg can turn on, each a fault or another instance's step that the default cfgs leave out:
\*   "watcherElapsed":  the orphan watcher's bounded wait for the SDK's shutdown elapses (OrphanResolvedWaitElapsed);
\*   "rollbackTimeout": a rollback's own wait times out (SwapRollbackTimeout);
\*   "lateReturn":      a shutdown() that hung returns after all (ShutdownReturnsLate);
\*   "sibling":         a sibling instance on the API swaps off a provider (SiblingMovesOff, SdkShutDownSibling);
\*   "ownerTearDown":   the API's owner, another instance, retires this one and tears the API down;
\*   "build":           behaviours start inside a synchronous build, before its seed (InitBuilding, BuildSeed).
BranchNames == {"watcherElapsed", "rollbackTimeout", "lateReturn", "sibling", "ownerTearDown", "build"}

Statuses == {"NotReady", "Ready", "Stale", "Error", "Fatal", "ShuttingDown"}
SdkStates == {"NONE", "NOT_READY", "READY", "STALE", "ERROR", "FATAL"}
Signals == {"READY", "STALE", "ERROR", "FATAL"}
ShutOutcomes == {"none", "ok", "threw", "timedOut"}

\* The values of the record-valued variables, for TypeInv.
SwapRec == [new : All, prev : All, phase : {"bind", "wait", "unbound", "reconcile"}, before : Statuses,
            settled : SdkStates]
OrphanRec == [prev : All, watch : All, frozen : {"LIVE"} \cup SdkStates, ran : BOOLEAN]
EventRec == [p : All, e : Signals]
EvalRec == [phase : {"idle", "read", "checked", "called", "returned", "refused"}, gen0 : Nat,
            by : All \cup {None}, instRet : All \cup {None}, swapRet : BOOLEAN]

\* What the proofs (LifecycleProofs.tla) need of the constants; TLC checks it too.  None is a model value: no provider
\* and no swap.
ASSUME ConstantsOK ==
    /\ P0 \notin Providers /\ None \notin All /\ None \notin SwapRec
    /\ IsFiniteSet(Providers)
    /\ MaxSwaps \in Nat /\ MaxEvents \in Nat /\ MaxEvals \in Nat /\ AllowDeath \in BOOLEAN
    /\ Behaviours \subseteq {"ok", "throws", "hangs"} /\ "ok" \in Behaviours
    /\ Branches \subseteq BranchNames

VARIABLES
    \* The library
    status,      \* the instance's provider status
    installed,   \* the provider the instance reports (providerRef)
    lock,        \* who holds the swap lock: "free", "swap" or "shutdown"
    gate,        \* swapInProgress: bridge events do not move the status
    swap,        \* the swap in flight, or None
    pending,     \* the provider the last timed-out swap installed, or None
    orphans,     \* providers a swap left behind, each watched against a registration of the provider that replaced it
    bridgeOn,    \* the bridge's handlers are registered
    shutDown,    \* shutdownCompleted: the final NotReady
    closed,      \* the scope has closed
    owns,        \* the instance owns its API (ownsApi): it records orphans and tears the API down
    building,    \* a synchronous build has registered P0 and waits on its initialize(); the status is not seeded yet
    \* The SDK
    bound,       \* the provider bound to the instance's slot
    sdk,         \* the SDK state of each provider's current registration ("NONE": never registered)
    inits,       \* how many initialize() calls are running, per provider
    ran,         \* whether the provider's current registration's initialize() returned (the SDK dispatched its READY)
    prevOf,      \* the provider the slot held when this one was bound (for shutDownOld)
    events,      \* emitted events not yet delivered to the bridge
    emitted,     \* events emitted so far (bounded by MaxEvents)
    shuts,       \* how many times each provider's current registration was shut down
    oldPending,  \* the SDK has queued this provider's shutdown (shutDownOld) on its executor, and it has not run yet
    shutBehaviour, \* ghost: what the provider's current registration's shutdown() does, fixed when it is registered
    shutOutcome, \* ghost: how the last shutdown() call on the provider's current registration ended ("none": no call).
                 \* Nothing in the library reads either: a throw is logged and a hang is left behind at the bound.
    twoInits,    \* a provider's initialize() was entered while an earlier call ran
    dead,        \* ghost: the provider's current registration stopped working without reporting it.  Nothing in the
                 \* library reads it: the library learns a provider's health only from the SDK's state and events.
    running,     \* a shutdown() call reached the provider and has not returned (ManagedProvider.shutDownRunning).  Per
                 \* provider object, so it outlives a new registration.  Only a call that hangs stays running.
    sibPending,  \* the SDK has queued a shutdown of the provider for a sibling instance's slot on this API (that slot's
                 \* old registration), and it has not run yet; none of this instance's own records names it
    swaps,       \* how many swaps have started
    \* The evaluators
    evals        \* each evaluation slot's progress through Evaluator.gated

vars == << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, building,
           bound, sdk, inits, ran, prevOf, events, emitted, shuts, oldPending, shutBehaviour, shutOutcome, twoInits,
           dead, running, sibPending, swaps, evals >>
sdkVars == << bound, sdk, inits, ran, prevOf, events, emitted, shuts, oldPending, shutBehaviour, shutOutcome, twoInits,
              dead, running, sibPending >>

Used == {p \in All : sdk[p] # "NONE"}

\* Every variable's type: the proofs' first invariant (LifecycleProofs.tla).
TypeInv ==
    /\ status \in Statuses
    /\ installed \in All
    /\ lock \in {"free", "swap", "shutdown"}
    /\ gate \in BOOLEAN
    /\ swap \in {None} \cup SwapRec
    /\ pending \in All \cup {None}
    /\ orphans \subseteq OrphanRec /\ IsFiniteSet(orphans)
    /\ bridgeOn \in BOOLEAN /\ shutDown \in BOOLEAN /\ closed \in BOOLEAN /\ owns \in BOOLEAN
    /\ building \in BOOLEAN
    /\ bound \in All
    /\ sdk \in [All -> SdkStates]
    /\ inits \in [All -> Nat]
    /\ ran \in [All -> BOOLEAN]
    /\ prevOf \in [All -> All \cup {None}]
    /\ events \subseteq EventRec
    /\ emitted \in Nat
    /\ shuts \in [All -> Nat]
    /\ oldPending \in [All -> BOOLEAN]
    /\ shutBehaviour \in [All -> Behaviours]
    /\ shutOutcome \in [All -> ShutOutcomes]
    /\ twoInits \in BOOLEAN
    /\ dead \in [All -> BOOLEAN]
    /\ running \in [All -> BOOLEAN]
    /\ sibPending \in [All -> BOOLEAN]
    /\ swaps \in Nat
    /\ evals \in [1..MaxEvals -> EvalRec]

-----------------------------------------------------------------------------
(* The status machine (ProviderStatusMachine) for the signals the bridge  *)
(* applies.  Events never move Fatal or ShuttingDown.                     *)

Apply(s, signal) ==
    CASE signal = "READY" ->
            IF s \in {"NotReady", "Stale", "Error"} THEN "Ready" ELSE s
      [] signal = "STALE" ->
            IF s \in {"NotReady", "Ready", "Error"} THEN "Stale" ELSE s
      [] signal = "ERROR" ->
            IF s \in {"NotReady", "Ready", "Stale"} THEN "Error" ELSE s
      [] signal = "FATAL" ->
            IF s \in {"Fatal", "ShuttingDown"} THEN s ELSE "Fatal"
      [] OTHER -> s

(* The status the SDK's state for the installed provider corresponds to.  *)
(* NOT_READY: the async build's provider still starting (P0's first       *)
(* registration, the only one bound with no previous provider), NotReady; *)
(* a timed-out swap's, Error.                                             *)
Matches(s, state) ==
    CASE state = "READY"     -> s = "Ready"
      [] state = "STALE"     -> s = "Stale"
      [] state = "ERROR"     -> s = "Error"
      [] state = "FATAL"     -> s = "Fatal"
      [] state = "NOT_READY" -> s = IF bound = P0 /\ prevOf[P0] = None THEN "NotReady" ELSE "Error"
      [] OTHER               -> FALSE

(* The status a swap or rollback ends in for a provider that settled in   *)
(* `state` (ProviderStatusMachine.statusOf).                              *)
StatusOf(state) ==
    CASE state = "STALE" -> "Stale"
      [] state = "ERROR" -> "Error"
      [] state = "FATAL" -> "Fatal"
      [] OTHER           -> "Ready"

-----------------------------------------------------------------------------
(* Evaluation (Evaluator.gated) *)

\* swapGeneration: SwapStart moves it, and only SwapStart, so it is the count of swaps started.  In the code the swap's
\* start writes the gate, then the status, then the generation, under the swap lock and before the SDK registration;
\* the model takes the three in one step.  That loses no evaluation outcome: an evaluation that reads the new
\* generation finds the gate already up, and one that reads the old generation with the status already NotReady is
\* refused at the check.  The generation's job is the swap that starts and ends inside one evaluation's window, which
\* the gate alone cannot see; for that it only has to move while the gate is up, so its place relative to the SDK
\* registration does not matter (README.md, "Evaluation").
Gen == swaps

\* An evaluation: `phase` "idle", "read" (the generation read), "checked" (past the status check), "called" (the SDK
\* answered), then "returned" or "refused".  `gen0`: the generation it read; `inst0`: the provider installed then;
\* `by`: the provider the SDK's call reached.  At its return, `instRet` and `swapRet` record the provider installed and
\* whether a swap was in flight, for the invariants.
EvalIdle == [phase |-> "idle", gen0 |-> 0, by |-> None, instRet |-> None, swapRet |-> FALSE]

-----------------------------------------------------------------------------
\* The state after the build, with `events0` the build's events not yet delivered.
InitWith(events0) ==
    /\ status = "Ready"
    /\ installed = P0
    /\ lock = "free"
    /\ gate = FALSE
    /\ swap = None
    /\ pending = None
    /\ orphans = {}
    /\ bridgeOn = TRUE
    /\ shutDown = FALSE
    /\ closed = FALSE
    /\ owns \in BOOLEAN
    /\ building = FALSE
    /\ bound = P0
    /\ sdk = [p \in All |-> IF p = P0 THEN "READY" ELSE "NONE"]
    /\ inits = [p \in All |-> 0]
    /\ ran = [p \in All |-> p = P0]
    /\ prevOf = [p \in All |-> None]
    /\ events = events0
    /\ emitted = 0
    /\ shuts = [p \in All |-> 0]
    /\ oldPending = [p \in All |-> FALSE]
    /\ shutBehaviour \in [All -> Behaviours]
    /\ shutOutcome = [p \in All |-> "none"]
    /\ twoInits = FALSE
    /\ dead = [p \in All |-> FALSE]
    /\ running = [p \in All |-> FALSE]
    /\ sibPending = [p \in All |-> FALSE]
    /\ swaps = 0
    /\ evals = [k \in 1..MaxEvals |-> EvalIdle]

\* P0 registered and its initialize() running: the async build, or the synchronous build still inside (`b`).
InitStarting(b) ==
    /\ status = "NotReady"
    /\ installed = P0
    /\ lock = "free"
    /\ gate = FALSE
    /\ swap = None
    /\ pending = P0
    /\ orphans = {}
    /\ bridgeOn = TRUE
    /\ shutDown = FALSE
    /\ closed = FALSE
    /\ owns \in BOOLEAN
    /\ building = b
    /\ bound = P0
    /\ sdk = [p \in All |-> IF p = P0 THEN "NOT_READY" ELSE "NONE"]
    /\ inits = [p \in All |-> IF p = P0 THEN 1 ELSE 0]
    /\ ran = [p \in All |-> FALSE]
    /\ prevOf = [p \in All |-> None]
    /\ events = {}
    /\ emitted = 0
    /\ shuts = [p \in All |-> 0]
    /\ oldPending = [p \in All |-> FALSE]
    /\ shutBehaviour \in [All -> Behaviours]
    /\ shutOutcome = [p \in All |-> "none"]
    /\ twoInits = FALSE
    /\ dead = [p \in All |-> FALSE]
    /\ running = [p \in All |-> FALSE]
    /\ sibPending = [p \in All |-> FALSE]
    /\ swaps = 0
    /\ evals = [k \in 1..MaxEvals |-> EvalIdle]

\* The async build: the instance is returned while P0's initialize() runs, recorded as pending so a failed swap does not
\* roll back onto it.  The init watchdog is outside the model.
InitAsync == InitStarting(FALSE)

\* The synchronous build, inside (FeatureFlagsFactories): P0 is registered and its initialize() runs, and the build
\* waits on it, then seeds the status (BuildSeed).  The instance is not returned yet, so only the SDK, the providers and
\* the API's owner act on it.  InitWith is the state such a build ends in.
InitBuilding == InitStarting(TRUE)

Init == InitWith({}) \/ InitAsync \/ ("build" \in Branches /\ InitBuilding)

\* The state of the registration an orphan entry watches: the provider's current one, or, once that provider has been
\* registered again, the state its watched registration was left in (a new registration does not change it).
View(o) == IF o.frozen = "LIVE" THEN sdk[o.watch] ELSE o.frozen

\* Whether the watched registration's initialize() returned, which the watcher learns from the SDK's READY.
RanView(o) == IF o.frozen = "LIVE" THEN ran[o.watch] ELSE o.ran

\* The watched provider initialized, or reports a serving state: the SDK shuts the previous provider down.
Released(o) == View(o) \in {"READY", "STALE"} \/ RanView(o)

Watch(prev, watch) == [prev |-> prev, watch |-> watch, frozen |-> "LIVE", ran |-> FALSE]

\* A provider is registered again: entries watching its old registration keep that registration's last state.
Freeze(os, p) ==
    {IF o.watch = p /\ o.frozen = "LIVE" THEN [o EXCEPT !.frozen = sdk[p], !.ran = ran[p]] ELSE o : o \in os}

\* A provider that reported STALE while starting finishes starting before anything else happens (see EmitStaleWhileStarting).
Settling == \E p \in All : inits[p] > 0 /\ sdk[p] = "STALE"

\* How a shutdown() call ends, as the library or the SDK sees it: a return, a throw, or the bound elapsing while it
\* hangs (the call is left behind; time is not modelled, so the bound elapses in the same step).
ShutOutcomeOf(b) == CASE b = "ok" -> "ok" [] b = "throws" -> "threw" [] OTHER -> "timedOut"

\* shutdown() is called once on each provider in S, by the library (boundedProviderShutdown) or by the SDK: the call
\* is counted and its outcome recorded.  Every shutdown site goes through this.  Nothing reads the outcome: a throw is
\* logged, a hang is abandoned at the bound, and no call is retried, so the teardown completes whatever the providers
\* do (NoRetryAfterFailure, ShutdownEnds).
CallShutdowns(S) ==
    /\ shuts' = [p \in All |-> shuts[p] + (IF p \in S THEN 1 ELSE 0)]
    /\ shutOutcome' = [p \in All |-> IF p \in S THEN ShutOutcomeOf(shutBehaviour[p]) ELSE shutOutcome[p]]

CallShutdown(p) == CallShutdowns({p})

\* A shutdown() that reaches a provider whose registration's shutdown hangs keeps running after the step that made it:
\* the library abandons the call at its bound, and the SDK's executor never does, but the provider's thread stays in
\* it.  Every shutdown site counts the calls that reach the provider (CallShutdowns), so each step that may make one
\* reads them off `shuts`; only ShutdownReturnsLate ends one.
ShutdownsRun == running' = [p \in All |-> running[p] \/ (shuts'[p] > shuts[p] /\ shutBehaviour[p] = "hangs")]

-----------------------------------------------------------------------------
(* setProvider *)

\* The phases of a swap in which an interrupt of setProvider's caller takes effect.  None: the swap body and the re-read
\* of the slot after it run uninterruptibly, so an interrupt waits for the swap to finish (#433, #434).  An interrupt
\* while the caller still waits for the lock changes no state, so the model leaves it out.
Interruptible == {}

\* The swap has its outcome; the gate is still up and the lock held until it has read the slot again.  `settled`: the
\* SDK state the outcome was read from, for a successful swap; "NONE" otherwise.
Outcome(settled) == [new |-> swap.new, prev |-> swap.prev, phase |-> "reconcile", before |-> swap.before,
                     settled |-> settled]

\* SwapStart: the swap holds the lock and raises the gate; the status becomes NotReady.  Any provider but the one
\* bound can be installed, again too, once no initialize() of it runs (refuseStillInitializing), no registration still
\* initializing replaced it (HeldBy: its return makes the SDK shut the replaced provider down), the shutdown the SDK
\* queued for an earlier registration of it has run (it would reach the new one: Admit waits for it, and refuses with
\* StillShuttingDown while the SDK still owes it once the wait's bound elapses, whoever else shut the provider down
\* meanwhile), no timed-out swap's entry still holds it as the provider to shut down (PendingOrphan), no shutdown() of
\* it still runs (StillShuttingDown), the SDK owes it no shutdown for a sibling instance's slot
\* (ApiInstances.shutdownQueued), and the instance is out of its synchronous build (it has not been returned before).
SwapStart(p) ==
    /\ lock = "free" /\ ~shutDown /\ ~closed /\ ~Settling
    /\ p # bound /\ inits[p] = 0
    /\ ~\E q \in All : prevOf[q] = p /\ inits[q] > 0
    /\ ~oldPending[p]
    /\ ~\E o \in orphans : o.prev = p
    /\ ~running[p]
    /\ ~sibPending[p]
    /\ ~building
    /\ swaps < MaxSwaps
    /\ swaps' = swaps + 1
    /\ lock' = "swap"
    /\ gate' = TRUE
    /\ status' = "NotReady"
    /\ swap' = [new |-> p, prev |-> installed, phase |-> "bind", before |-> status, settled |-> "NONE"]
    /\ installed' = p
    /\ UNCHANGED << pending, orphans, bridgeOn, shutDown, closed, sdkVars, owns, building >>

\* SdkBind: the SDK binds the new provider to the slot in a new registration and starts its initialize().  The
\* registration's counts start afresh, and entries watching the provider's earlier registration keep its last state.
SdkBind ==
    /\ swap # None /\ swap.phase = "bind"
    /\ ~sibPending[swap.new]
    /\ bound' = swap.new
    /\ sdk' = [sdk EXCEPT ![swap.new] = "NOT_READY"]
    /\ inits' = [inits EXCEPT ![swap.new] = @ + 1]
    /\ twoInits' = (twoInits \/ inits[swap.new] > 0)
    /\ ran' = [ran EXCEPT ![swap.new] = FALSE]
    /\ shuts' = [shuts EXCEPT ![swap.new] = 0]
    /\ \E b \in Behaviours : shutBehaviour' = [shutBehaviour EXCEPT ![swap.new] = b]
    /\ shutOutcome' = [shutOutcome EXCEPT ![swap.new] = "none"]
    /\ dead' = [dead EXCEPT ![swap.new] = FALSE]
    /\ prevOf' = [prevOf EXCEPT ![swap.new] = bound]
    /\ orphans' = Freeze(orphans, swap.new)
    /\ swap' = [swap EXCEPT !.phase = "wait"]
    /\ UNCHANGED << status, installed, lock, gate, pending, bridgeOn, shutDown, closed,
                    events, emitted, oldPending, swaps, owns, building, running, sibPending >>

\* SdkBindFail: the registration is refused before the SDK binds the new provider (the provider is attached to, or
\* registered with, another API, or a sibling's initialize() of it has started).  Nothing changes in the SDK.
SdkBindFail ==
    /\ swap # None /\ swap.phase = "bind"
    /\ swap' = [swap EXCEPT !.phase = "unbound"]
    /\ UNCHANGED << status, installed, lock, gate, pending, orphans, bridgeOn, shutDown, closed, sdkVars, swaps, owns, building >>

\* SdkInitOk: a running initialize() returns.  The SDK reports READY, dispatches its PROVIDER_READY and queues the
\* previous provider's shutdown on its executor (shutDownOld).  The SDK skips that only while the previous registration
\* is still bound, which in one slot means the same provider set again, a swap the model does not take; a provider
\* installed again has a new registration.
SdkInitOk(p) ==
    /\ inits[p] > 0
    /\ inits' = [inits EXCEPT ![p] = @ - 1]
    /\ ran' = [ran EXCEPT ![p] = TRUE]
    /\ sdk' = [sdk EXCEPT ![p] = "READY"]
    /\ events' = events \cup {[p |-> p, e |-> "READY"]}
    /\ oldPending' = IF prevOf[p] # None THEN [oldPending EXCEPT ![prevOf[p]] = TRUE] ELSE oldPending
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed,
                    bound, prevOf, emitted, shuts, shutBehaviour, shutOutcome, twoInits, dead, swaps, owns,
                    building, running, sibPending >>

\* SdkShutDownOld: the SDK's executor runs the shutdown it queued, with no ordering against anything the library does
\* after the initialize() return it observes.  No probe point records it.  With "watcherElapsed" a call to a cycle already
\* shut down is SdkShutDownOldAbsorbed; without it no step shuts a provider down while the SDK still owes it the call, so
\* any such shutdown is a bug, and this call then reaches the provider a second time (ShutDownAtMostOnce).
SdkShutDownOld(p) ==
    /\ oldPending[p] /\ ("watcherElapsed" \in Branches => shuts[p] = 0)
    /\ oldPending' = [oldPending EXCEPT ![p] = FALSE]
    /\ CallShutdown(p)
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, swaps,
                    bound, sdk, inits, ran, prevOf, events, emitted, shutBehaviour, twoInits, dead,
                    building, sibPending >>
    /\ ShutdownsRun

\* SdkInitFail: a running initialize() throws.  The SDK reports ERROR; nothing is shut down.  (A provider that reported
\* STALE while starting and then fails is the documented "taken at its word" limit, outside this model.)
SdkInitFail(p) ==
    /\ inits[p] > 0
    /\ sdk[p] = "NOT_READY"
    /\ inits' = [inits EXCEPT ![p] = @ - 1]
    /\ sdk' = [sdk EXCEPT ![p] = "ERROR"]
    /\ events' = events \cup {[p |-> p, e |-> "ERROR"]}
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed,
                    bound, ran, prevOf, emitted, shuts, oldPending, shutBehaviour, shutOutcome, twoInits, dead, swaps,
                    owns, building, running, sibPending >>

\* SwapDone: the new provider initialized (or reports STALE from inside initialize(), taken at its word).  The swap
\* ends in the state the SDK reports for it, an ERROR or FATAL it reported since included; SwapReconcile then reads the
\* slot once more.
SwapDone ==
    /\ swap # None /\ swap.phase = "wait"
    /\ bound = swap.new
    /\ sdk[swap.new] \in {"READY", "STALE"} \/ (ran[swap.new] /\ sdk[swap.new] \in {"ERROR", "FATAL"})
    /\ status' = StatusOf(sdk[swap.new])
    /\ swap' = Outcome(sdk[swap.new]) /\ pending' = None
    /\ UNCHANGED << installed, lock, gate, orphans, bridgeOn, shutDown, closed, sdkVars, swaps, owns, building >>

\* SwapTimeout: the wait reached initTimeout while the new provider's initialize() runs.  No rollback: the new provider
\* stays installed with status Error, and the provider it replaced is watched against it.
SwapTimeout ==
    /\ swap # None /\ swap.phase = "wait"
    /\ sdk[swap.new] = "NOT_READY"
    /\ status' = "Error"
    /\ pending' = swap.new
    /\ orphans' = IF owns /\ swap.prev # swap.new THEN orphans \cup {Watch(swap.prev, swap.new)} ELSE orphans
    /\ swap' = Outcome("NONE")
    /\ UNCHANGED << installed, lock, gate, bridgeOn, shutDown, closed, sdkVars, swaps, owns, building >>

\* The wait saw the new provider fail.  When the previous provider is the one a timed-out swap installed and its
\* initialize() still runs, there is nothing to roll back to: the failed provider stays, status Error, and the
\* previous provider is watched against it.
SwapFailNoRollback ==
    /\ swap # None /\ swap.phase = "wait"
    /\ sdk[swap.new] \in {"ERROR", "FATAL"} /\ ~ran[swap.new]
    /\ pending = swap.prev /\ sdk[swap.prev] = "NOT_READY"
    /\ status' = "Error"
    /\ orphans' = IF owns THEN orphans \cup {Watch(swap.prev, swap.new)} ELSE orphans
    /\ pending' = None
    /\ swap' = Outcome("NONE")
    /\ UNCHANGED << installed, lock, gate, bridgeOn, shutDown, closed, sdkVars, swaps, owns, building >>

\* SwapRollback: otherwise the previous provider is registered again, which initializes it again.  The rollback's own
\* wait is folded into this step: `ok` when that initialize() returns, and the provider then settles in `r`, which may
\* be an ERROR or FATAL it reports before the wait reads it; else initialize() throws, `r` ERROR or FATAL.  On success
\* the SDK queues the failed provider's shutdown and the status is that of `r`; on failure the library does it, and
\* the status stays the failed swap's Error until SwapReconcile reads `r`.  The SDK's events for that initialization may
\* reach the bridge while the gate is still up (`early`), which drops them; so SwapReconcile reads the SDK's state for
\* the previous provider once the outcome is applied.
SwapRollback(ok, r, early) ==
    /\ swap # None /\ swap.phase = "wait"
    /\ sdk[swap.new] \in {"ERROR", "FATAL"} /\ ~ran[swap.new]
    /\ ~(pending = swap.prev /\ sdk[swap.prev] = "NOT_READY")
    /\ ok \/ r \in {"ERROR", "FATAL"}
    /\ ~running[swap.prev]
    /\ LET prev == swap.prev
           failed == swap.new
           sent == IF ok THEN {[p |-> prev, e |-> "READY"]} \cup (IF r = "READY" THEN {} ELSE {[p |-> prev, e |-> r]})
                   ELSE {[p |-> prev, e |-> r]} IN
       /\ twoInits' = (twoInits \/ inits[prev] > 0)
       /\ installed' = prev
       /\ bound' = prev
       /\ prevOf' = [prevOf EXCEPT ![prev] = failed]
       /\ ran' = [ran EXCEPT ![prev] = ok]
       /\ dead' = [dead EXCEPT ![prev] = FALSE]
       /\ sdk' = [sdk EXCEPT ![prev] = r]
       /\ status' = IF ok THEN StatusOf(r) ELSE "Error"
       /\ events' = IF early THEN events ELSE events \cup sent
       \* The previous provider's own count needs no reset: a failed swap never shut it down.
       /\ oldPending' = IF ok THEN [oldPending EXCEPT ![failed] = TRUE] ELSE oldPending
       /\ IF ok THEN UNCHANGED << shuts, shutOutcome >> ELSE CallShutdown(failed)
    /\ orphans' = Freeze(orphans, swap.prev)
    /\ swap' = Outcome("NONE") /\ pending' = None
    /\ UNCHANGED << lock, gate, bridgeOn, shutDown, closed, inits, emitted, shutBehaviour, swaps, owns, building, sibPending >>
    /\ ShutdownsRun

\* SwapRollbackRefused: the rollback's registration of the previous provider is refused before it binds (the SDK's
\* domain-scoped binding check, a repository shutting down, a stale attachment whose registration still has work
\* queued), so the slot keeps binding the failed provider.  The instance installs that one again, so the refs and the
\* SDK's routing agree, and a later swap or the close shuts it down; the status stays the failed swap's Error.  The
\* previous provider is bound nowhere this instance can see: an instance that owns its API shuts it down itself, one
\* that shares its API leaves it to the API's owner (ApiInstances.leaveBehind).  A refusal that names another
\* registration of it (another domain's binding, an initialize() still running) leaves it to that one: outside this
\* model's single slot.  The rollback also refuses a previous provider whose shutdown() still runs (SwapRollback's
\* ~running[swap.prev]); in this model nothing shuts a provider down while it stays bound, so that refusal is
\* unreachable here (the init watchdog, outside the model, can).
SwapRollbackRefused ==
    /\ swap # None /\ swap.phase = "wait"
    /\ sdk[swap.new] \in {"ERROR", "FATAL"} /\ ~ran[swap.new]
    /\ ~(pending = swap.prev /\ sdk[swap.prev] = "NOT_READY")
    /\ installed' = swap.new
    /\ status' = "Error"
    /\ IF owns THEN CallShutdown(swap.prev) ELSE UNCHANGED << shuts, shutOutcome >>
    /\ swap' = Outcome("NONE") /\ pending' = None
    /\ UNCHANGED << lock, gate, orphans, bridgeOn, shutDown, closed, bound, sdk, inits, ran, prevOf, events, emitted,
                    oldPending, shutBehaviour, twoInits, dead, swaps, owns, building, sibPending >>
    /\ ShutdownsRun

\* SwapRollbackUnbound: a swap whose registration was refused before binding.  Nothing is registered again: the previous
\* provider is still bound, in the state its registration has.  The status goes back to the one before the swap, and
\* SwapReconcile then applies the SDK's state for the slot as an event would be; one still initializing keeps its status
\* (NotReady while it starts, Error for a timed-out swap's provider), and its own events move it on.
SwapRollbackUnbound ==
    /\ swap # None /\ swap.phase = "unbound"
    /\ installed' = swap.prev
    /\ status' = swap.before
    /\ swap' = Outcome("NONE")
    /\ UNCHANGED << lock, gate, pending, orphans, bridgeOn, shutDown, closed, sdkVars, swaps, owns, building >>

\* SwapReconcile: the swap drops its gate and reads the slot once more, so a state the SDK reached while the gate was up
\* is not lost: the SDK's state for the bound provider is applied as an event would be (one still initializing changes
\* nothing).  Then the swap releases the lock.
SwapReconcile ==
    /\ swap # None /\ swap.phase = "reconcile"
    /\ status' = IF sdk[bound] = "NOT_READY" THEN status ELSE Apply(status, sdk[bound])
    /\ gate' = FALSE /\ lock' = "free" /\ swap' = None
    /\ UNCHANGED << installed, pending, orphans, bridgeOn, shutDown, closed, sdkVars, swaps, owns, building >>

\* CallerInterrupt: setProvider's caller is interrupted in a phase where that takes effect.  The swap's remaining steps
\* are skipped; the gate drops (its `ensuring`) and the lock is released.  Never enabled: Interruptible is empty.
CallerInterrupt ==
    /\ swap # None /\ swap.phase \in Interruptible
    /\ gate' = FALSE /\ lock' = "free" /\ swap' = None
    /\ UNCHANGED << status, installed, pending, orphans, bridgeOn, shutDown, closed, sdkVars, swaps, owns, building >>

-----------------------------------------------------------------------------
(* Provider events *)

\* A provider that has initialized and is not shut down reports a state, at any time: also right after initialize()
\* returned, before the swap waiting on it or the watcher of the provider it replaced has seen the outcome.  The SDK
\* sets the state of its registration at once; the bridge sees the event later.  A provider reporting a state from
\* inside initialize() is outside this model, apart from EmitStaleWhileStarting: the library takes such a report at
\* its word.
Emit(p, e) ==
    /\ emitted < MaxEvents
    /\ ran[p] /\ inits[p] = 0 /\ shuts[p] = 0 /\ ~dead[p]
    /\ sdk[p] \in {"READY", "STALE", "ERROR"}
    /\ sdk' = [sdk EXCEPT ![p] = e]
    /\ events' = events \cup {[p |-> p, e |-> e]}
    /\ emitted' = emitted + 1
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed,
                    bound, inits, ran, prevOf, shuts, oldPending, shutBehaviour, shutOutcome, twoInits, dead, swaps, owns,
                    building, running, sibPending >>

\* A provider reports STALE from inside initialize(), and then starts.  The SDK's state is STALE until initialize()
\* returns; a swap waiting on the provider sees it as initialized.  The model holds such a provider to finishing its
\* start before anything else happens (no failure, no other swap, no teardown): the SDK does not expose whether
\* initialize() has returned, so a provider that reports a state before it returns is taken at its word.  If it then
\* fails or is interrupted, the provider it replaced may never be shut down, and a later rollback onto it would call
\* initialize() a second time: documented limits, outside this model.  Not while
\* a watcher waits on the provider, which would take the STALE at its word too, nor while it is recorded as pending
\* (the async build's), which a failed swap reads by its NOT_READY state.
EmitStaleWhileStarting(p) ==
    /\ emitted < MaxEvents
    /\ inits[p] > 0 /\ sdk[p] = "NOT_READY" /\ ~dead[p]
    /\ ~\E o \in orphans : o.watch = p /\ o.frozen = "LIVE"
    /\ pending # p
    /\ sdk' = [sdk EXCEPT ![p] = "STALE"]
    /\ events' = events \cup {[p |-> p, e |-> "STALE"]}
    /\ emitted' = emitted + 1
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed,
                    bound, inits, ran, prevOf, shuts, oldPending, shutBehaviour, shutOutcome, twoInits, dead, swaps, owns,
                    building, running, sibPending >>

\* Die: a provider that initialized stops working without reporting it: its evaluations fail or hang, and it emits
\* nothing.  Its SDK state stays as it was, so nothing the library reads changes.  A new registration of the provider
\* (a swap's SdkBind, a rollback) starts a new initialize() cycle and clears it.  Only Witness.cfg allows it.
Die(p) ==
    /\ AllowDeath
    /\ ran[p] /\ shuts[p] = 0 /\ ~dead[p]
    /\ dead' = [dead EXCEPT ![p] = TRUE]
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, swaps,
                    bound, sdk, inits, ran, prevOf, events, emitted, shuts, oldPending, shutBehaviour, shutOutcome,
                    twoInits, building, running, sibPending >>

\* DeliverEvent + ApplySignal: the SDK delivers a pending event, in any order, to the handlers of the domains its
\* provider is bound to; the bridge's handler runs only for the provider bound to the slot and while it is registered.
\* The bridge applies the signal the SDK's state for the slot implies (a FATAL as sent); an event found while the slot
\* is NOT_READY changes nothing, and so does every event while the swap gate is up.
DeliverToBridge(ev) ==
    /\ ev \in events
    /\ bridgeOn /\ ev.p = bound
    /\ events' = events \ {ev}
    /\ status' =
         IF gate \/ shutDown THEN status
         ELSE IF ev.e = "FATAL" THEN Apply(status, "FATAL")
         ELSE IF sdk[bound] = "NOT_READY" THEN status
         ELSE Apply(status, sdk[bound])
    /\ UNCHANGED << installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed,
                    bound, sdk, inits, ran, prevOf, emitted, shuts, oldPending, shutBehaviour, shutOutcome, twoInits, dead,
                    swaps, owns, building, running, sibPending >>

\* An event no handler of this instance receives: from a provider no longer bound, or after the bridge is gone.
Discard(ev) ==
    /\ ev \in events
    /\ ~(bridgeOn /\ ev.p = bound)
    /\ events' = events \ {ev}
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed,
                    bound, sdk, inits, ran, prevOf, emitted, shuts, oldPending, shutBehaviour, shutOutcome, twoInits, dead,
                    swaps, owns, building, running, sibPending >>

Deliver(ev) == DeliverToBridge(ev) \/ Discard(ev)

-----------------------------------------------------------------------------
(* OrphanedProviders *)

\* OrphanResolved: a watched provider settles.  It initialized, or reports READY or STALE: the SDK shuts the previous
\* provider down once that initialize() returned; the entry is dropped once it has (the watcher's bounded wait).  ERROR
\* or FATAL without having initialized: the library shuts the previous provider down.
OrphanResolved(o) ==
    /\ o \in orphans
    /\ View(o) \in {"READY", "STALE", "ERROR", "FATAL"}
    /\ Released(o) => ~oldPending[o.prev]
    /\ orphans' = orphans \ {o}
    /\ IF Released(o) THEN UNCHANGED << shuts, shutOutcome >> ELSE CallShutdown(o.prev)
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, bridgeOn, shutDown, closed,
                    bound, sdk, inits, ran, prevOf, events, emitted, oldPending, shutBehaviour, twoInits, dead, swaps,
                    owns, building, sibPending >>
    /\ ShutdownsRun

\* The API's shutdown, then the forced resolve of every pending entry: the shutdowns the SDK's executor has queued run
\* (it lets queued tasks finish), the API shuts the provider bound to the slot down and interrupts every initialize()
\* still running; an entry whose watched provider is not READY or STALE gets its previous provider shut down.
\* The providers the teardown shuts down: at most one call each, since a bound provider is never one a queued shutdown
\* or an unreleased entry still holds (SwapStart's guards), and no provider has two entries (one swap leaves it behind).
\* A queued shutdown of a provider whose cycle the watcher already ended returns without reaching it (once per cycle).
TearDownShuts ==
    {bound} \cup {p \in All : oldPending[p] /\ shuts[p] = 0} \cup {o.prev : o \in {x \in orphans : ~Released(x)}}

TearDown ==
    /\ ~Settling
    /\ CallShutdowns(TearDownShuts)
    /\ oldPending' = [p \in All |-> FALSE]
    /\ inits' = [p \in All |-> 0]
    /\ orphans' = {}

-----------------------------------------------------------------------------
(* shutdown and the scope close *)

\* ShutdownStart: shutdown holds the lock (it waits for a swap in flight); the status is ShuttingDown and the bridge
\* is deregistered.  A shutdown may be called again after one completed, or after the scope closed: it runs again,
\* harmlessly.
ShutdownStart ==
    /\ lock = "free"
    /\ lock' = "shutdown"
    /\ status' = "ShuttingDown"
    /\ bridgeOn' = FALSE
    /\ ~building
    /\ UNCHANGED << installed, gate, swap, pending, orphans, shutDown, closed, sdkVars, swaps, owns, building >>

\* ShutdownDone: the owning instance tears the API down; the status is NotReady for good.  A later shutdown, or one after
\* the scope closed, finds the API already torn down: the SDK's shutdown cleared its registrations, so nothing is shut
\* down again.
ShutdownDone ==
    /\ lock = "shutdown"
    /\ IF shutDown \/ closed \/ ~owns THEN UNCHANGED << shuts, shutOutcome, oldPending, inits, orphans >> ELSE TearDown
    /\ status' = "NotReady"
    /\ shutDown' = TRUE
    /\ lock' = "free"
    /\ UNCHANGED << installed, gate, swap, pending, bridgeOn, closed,
                    bound, sdk, ran, prevOf, events, emitted, shutBehaviour, twoInits, dead, swaps, owns,
                    building, sibPending >>
    /\ ShutdownsRun

\* ScopeClose: the API's scope finalizer.  After a shutdown there is nothing left to tear down.
ScopeClose ==
    /\ lock = "free" /\ ~closed
    /\ ~building
    /\ closed' = TRUE
    /\ bridgeOn' = FALSE
    /\ IF shutDown \/ ~owns
         THEN UNCHANGED << shuts, shutOutcome, oldPending, inits, orphans >>
         ELSE TearDown
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, shutDown,
                    bound, sdk, ran, prevOf, events, emitted, shutBehaviour, twoInits, dead, swaps, owns,
                    building, sibPending >>
    /\ ShutdownsRun

-----------------------------------------------------------------------------
(* The optional branches (Branches): faults the default cfgs leave out,    *)
(* and the steps of the API's other instances                              *)

\* The SDK's executor runs a shutdown it queued for a provider whose cycle is already shut down (the orphan watcher got
\* there first: OrphanResolvedWaitElapsed): the wrapper's shutdown() returns without reaching the provider, once per
\* cycle (ManagedProvider.shutdown).  SdkShutDownOld is the case where the cycle is not shut down.  Taken only with
\* "watcherElapsed".  No probe point records it.
SdkShutDownOldAbsorbed(p) ==
    /\ "watcherElapsed" \in Branches
    /\ oldPending[p] /\ shuts[p] >= 1
    /\ oldPending' = [oldPending EXCEPT ![p] = FALSE]
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, swaps,
                    building, bound, sdk, inits, ran, prevOf, events, emitted, shuts, shutBehaviour, shutOutcome,
                    twoInits, dead, running, sibPending >>

\* OrphanedProviders.settle for a released entry whose bounded wait for the SDK's shutdown of the previous provider
\* elapses with that shutdown still queued: the watcher shuts the provider down itself and drops the entry.  The SDK's
\* call stays queued, and the provider stays owed it, so a swap back to it waits (SwapStart's ~oldPending[p]) until the
\* call lands on the ended cycle (SdkShutDownOldAbsorbed).  A fault: the SDK's executor delayed past the bound.
\* OrphanResolved takes the wait as its guard Released(o) => ~oldPending[o.prev].
OrphanResolvedWaitElapsed(o) ==
    /\ "watcherElapsed" \in Branches
    /\ o \in orphans
    /\ View(o) \in {"READY", "STALE", "ERROR", "FATAL"} /\ Released(o)
    /\ oldPending[o.prev] /\ shuts[o.prev] = 0
    /\ orphans' = orphans \ {o}
    /\ CallShutdown(o.prev)
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, bridgeOn, shutDown, closed,
                    bound, sdk, inits, ran, prevOf, events, emitted, oldPending, shutBehaviour, twoInits, dead, swaps,
                    owns, building, sibPending >>
    /\ ShutdownsRun

\* rollBack's own bounded wait times out: the previous provider is registered again, which starts its initialize(), and
\* that call outlives the wait.  The restored provider stays installed and is recorded as pending, as a timed-out swap's
\* is; an owner watches the failed provider against the restored registration, a non-owner leaves it to the API's
\* owner; the swap fails with status Error.  Its guards are SwapRollback's.  A fault: an initialize() that outlives
\* initTimeout.
SwapRollbackTimeout ==
    /\ "rollbackTimeout" \in Branches
    /\ swap # None /\ swap.phase = "wait"
    /\ sdk[swap.new] \in {"ERROR", "FATAL"} /\ ~ran[swap.new]
    /\ ~(pending = swap.prev /\ sdk[swap.prev] = "NOT_READY")
    /\ ~running[swap.prev]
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
                    shutOutcome, swaps, owns, building, running, sibPending >>

\* A shutdown() that hung returns after all.  No fairness: a provider call may hang forever.
ShutdownReturnsLate(p) ==
    /\ "lateReturn" \in Branches
    /\ running[p]
    /\ running' = [running EXCEPT ![p] = FALSE]
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, swaps,
                    building, bound, sdk, inits, ran, prevOf, events, emitted, shuts, oldPending, shutBehaviour,
                    shutOutcome, twoInits, dead, sibPending >>

\* A sibling instance, in another slot of this API, swapped off provider x and its new provider's initialize()
\* returned: the SDK queued x's shutdown for that slot's old registration, and the sibling's swap ended.  This instance
\* has never registered x, so nothing it records names x; it may be swapping to it, before its bind.  While the sibling
\* holds x the registry refuses this instance's swap to it (formal/registry), so x is free to swap to from here on.
SiblingMovesOff(x) ==
    /\ "sibling" \in Branches
    /\ x \in Providers /\ x # bound /\ sdk[x] = "NONE" /\ ~sibPending[x]
    /\ ~shutDown /\ ~closed
    /\ sibPending' = [sibPending EXCEPT ![x] = TRUE]
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, swaps,
                    building, bound, sdk, inits, ran, prevOf, events, emitted, shuts, oldPending, shutBehaviour,
                    shutOutcome, twoInits, dead, running >>

\* The SDK's executor runs that shutdown.  It reaches x's wrapper (one per provider, shared by every binding) in
\* whatever cycle it is in: had this instance bound x since, the call would reach the provider this instance serves.
\* SwapStart's ~sibPending[p] and SdkBind's ~sibPending[swap.new] refuse that bind (ApiInstances.shutdownQueued and the
\* bind-time refusal); otherwise the call ends the sibling's registration, which this instance does not track.
SdkShutDownSibling(x) ==
    /\ sibPending[x]
    /\ sibPending' = [sibPending EXCEPT ![x] = FALSE]
    /\ IF x = bound /\ shuts[x] = 0 THEN CallShutdown(x) ELSE UNCHANGED << shuts, shutOutcome >>
    /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns, swaps,
                    building, bound, sdk, inits, ran, prevOf, events, emitted, oldPending, shutBehaviour, twoInits,
                    dead >>
    /\ ShutdownsRun

\* The API's owner, another instance, shuts down or closes.  It retires this instance first (ApiInstances.retireSiblings:
\* retire is teardown(tearDownApi = false), under this instance's swap lock, so not during a swap): NotReady for good,
\* the bridge gone.  Then it tears the API down: the provider bound here, and every shutdown the SDK queued.  Only for
\* an instance that does not own its API; it may still be inside its synchronous build.
SiblingOwnerTearDown ==
    /\ "ownerTearDown" \in Branches
    /\ ~owns /\ lock = "free" /\ ~shutDown /\ ~closed
    /\ status' = "NotReady"
    /\ shutDown' = TRUE
    /\ bridgeOn' = FALSE
    /\ TearDown
    /\ sibPending' = [p \in All |-> FALSE]
    /\ UNCHANGED << installed, lock, gate, swap, pending, closed, owns, swaps, building,
                    bound, sdk, ran, prevOf, events, emitted, shutBehaviour, twoInits, dead >>
    /\ ShutdownsRun

\* The synchronous build's initialize() returned and the build seeds the status from the SDK's state for the slot
\* (seedStatus, LifecycleInput.Seed): only while the status is still the initial NotReady, and not for an instance the
\* API's owner retired while the build waited, which keeps its NotReady.
BuildSeed ==
    /\ building /\ ran[P0]
    /\ building' = FALSE
    /\ pending' = None
    /\ status' = IF status = "NotReady" /\ ~shutDown /\ ~closed THEN StatusOf(sdk[bound]) ELSE status
    /\ UNCHANGED << installed, lock, gate, swap, orphans, bridgeOn, shutDown, closed, owns, sdkVars, swaps >>

-----------------------------------------------------------------------------
LifecycleNext ==
    \/ \E p \in All : SwapStart(p)
    \/ SdkBind
    \/ SdkBindFail
    \/ SwapRollbackUnbound
    \/ \E p \in All : SdkInitOk(p) \/ SdkInitFail(p)
    \/ \E p \in All : SdkShutDownOld(p)
    \/ SwapDone
    \/ SwapTimeout
    \/ SwapFailNoRollback
    \/ \E ok, early \in BOOLEAN, r \in {"READY", "STALE", "ERROR", "FATAL"} : SwapRollback(ok, r, early)
    \/ SwapRollbackRefused
    \/ SwapReconcile
    \/ CallerInterrupt
    \/ \E p \in All, e \in {"READY", "STALE", "ERROR", "FATAL"} : Emit(p, e)
    \/ \E p \in All : EmitStaleWhileStarting(p)
    \/ \E p \in All : Die(p)
    \/ \E ev \in events : Deliver(ev)
    \/ \E o \in orphans : OrphanResolved(o)
    \/ ShutdownStart
    \/ ShutdownDone
    \/ ScopeClose
    \/ \E p \in All : SdkShutDownOldAbsorbed(p)
    \/ \E o \in orphans : OrphanResolvedWaitElapsed(o)
    \/ SwapRollbackTimeout
    \/ \E p \in All : ShutdownReturnsLate(p)
    \/ \E x \in All : SiblingMovesOff(x) \/ SdkShutDownSibling(x)
    \/ SiblingOwnerTearDown
    \/ BuildSeed

\* gated's first read: the generation, before the status check.
EvalRead(k) ==
    /\ evals[k].phase = "idle"
    /\ evals' = [evals EXCEPT ![k] = [@ EXCEPT !.phase = "read", !.gen0 = Gen]]

\* A failed swap's rollback, once its wait saw the new provider fail (SwapRollback is enabled): the code installs the
\* previous provider again and writes status Error before it registers that provider with the SDK, so the check can
\* read Error while the slot still binds the failed provider.  SwapRollback takes all of that in one step, so the
\* status the check reads is given here instead.
RollingBack ==
    /\ swap # None /\ swap.phase = "wait"
    /\ sdk[swap.new] \in {"ERROR", "FATAL"} /\ ~ran[swap.new]
    /\ ~(pending = swap.prev /\ sdk[swap.prev] = "NOT_READY")

CheckedStatus == IF RollingBack THEN {status, "Error"} ELSE {status}

\* checkProviderStatus: NotReady, Fatal and ShuttingDown fail the evaluation, and so does any status while a swap is in
\* flight (swapInProgress, the gate); otherwise Ready, Stale and Error let it through.
EvalCheck(k) ==
    /\ evals[k].phase = "read"
    /\ \E s \in CheckedStatus :
         evals' = [evals EXCEPT ![k].phase = IF s \in {"NotReady", "Fatal", "ShuttingDown"} \/ gate THEN "refused"
                                                                                         ELSE "checked"]

\* The call: the SDK resolves the slot's provider per call, so whichever provider is bound answers.
EvalCall(k) ==
    /\ evals[k].phase = "checked"
    /\ evals' = [evals EXCEPT ![k] = [@ EXCEPT !.phase = "called", !.by = bound]]

\* The re-check: an answer is returned only if no swap started since the generation read and none is in flight
\* (swapInProgress, the gate); otherwise the evaluation fails with ProviderNotReady(NotReady).
EvalReturn(k) ==
    /\ evals[k].phase = "called"
    /\ evals' = [evals EXCEPT ![k] =
                   IF Gen = @.gen0 /\ ~gate
                     THEN [@ EXCEPT !.phase = "returned", !.instRet = installed, !.swapRet = (swap # None)]
                     ELSE [@ EXCEPT !.phase = "refused"]]

EvalNext == \E k \in 1..MaxEvals : EvalRead(k) \/ EvalCheck(k) \/ EvalCall(k) \/ EvalReturn(k)

Next ==
    \/ LifecycleNext /\ UNCHANGED evals
    \/ EvalNext /\ UNCHANGED << status, installed, lock, gate, swap, pending, orphans, bridgeOn, shutDown, closed, owns,
                                swaps, building, sdkVars >>

Spec == Init /\ [][Next]_vars

\* The providers besides P0 are interchangeable: nothing names one of them.
ProviderSymmetry == Permutations(Providers)

-----------------------------------------------------------------------------
(* Recovery: fairness and progress *)

\* The library's own steps of a swap.  The timeout is one of them: it is enabled for as long as the new provider's
\* initialize() runs, so fairness on it is the code's bounded wait (initTimeout).
LibrarySwapStep ==
    \/ SdkBind \/ SdkBindFail \/ SwapDone \/ SwapTimeout \/ SwapFailNoRollback \/ SwapRollbackUnbound \/ SwapReconcile
    \/ \E ok, early \in BOOLEAN, r \in {"READY", "STALE", "ERROR", "FATAL"} : SwapRollback(ok, r, early)

\* A provider that reported STALE from inside initialize() finishes starting: the assumption the model already makes
\* (EmitStaleWhileStarting), stated as fairness so the teardown it holds back can run.
FinishStarting == \E p \in All : inits[p] > 0 /\ sdk[p] = "STALE" /\ SdkInitOk(p)

\* Spec, plus progress for what the library and the SDK do on their own.  Providers get no fairness otherwise: an
\* initialize() may hang forever, and a provider may never report a state.  Users get none either: nothing forces a
\* swap, a shutdown or the scope close to start.
FairSpec ==
    /\ Spec
    /\ WF_vars(LibrarySwapStep /\ UNCHANGED evals)                       \* a swap in flight takes its next step; the timeout fires
    /\ WF_vars(ShutdownDone /\ UNCHANGED evals)                          \* a started shutdown completes
    /\ WF_vars((\E ev \in events : Deliver(ev)) /\ UNCHANGED evals)       \* the SDK delivers, or drops, every pending event
    /\ WF_vars((\E o \in orphans : OrphanResolved(o)) /\ UNCHANGED evals) \* a watch that has resolved is acted on
    /\ WF_vars(FinishStarting /\ UNCHANGED evals)
    /\ WF_vars((\E p \in All : SdkShutDownOld(p)) /\ UNCHANGED evals)    \* the SDK's executor runs a shutdown it queued

\* An orphan entry whose watched registration has reached a state its watcher acts on.
Resolvable(o) == View(o) \in {"READY", "STALE", "ERROR", "FATAL"}

\* Every swap reaches its outcome and lets go of the lock, even against a provider that never returns.
SwapEnds == (swap # None) ~> (swap = None)

\* A started shutdown completes.
ShutdownEnds == (lock = "shutdown") ~> (lock = "free" /\ shutDown)

\* The bridge sees, or the SDK drops, every pending event.
EventsDrain == (events # {}) ~> (events = {})

\* Once the instance stays idle and live, its status ends up as the SDK's state for the installed provider implies,
\* and stays so.
StatusCatchesUp ==
    <>[](lock = "free" /\ ~shutDown /\ ~closed)
      => <>[](bound = installed /\ (status = "Fatal" \/ Matches(status, sdk[bound])))

\* An orphan whose watch has resolved is settled, unless a teardown settles it first.  One watching a provider that
\* never settles keeps its entry until a teardown, which nothing forces.
OrphansSettleOrTearDown ==
    (\E o \in orphans : Resolvable(o)) ~> ((\A o \in orphans : ~Resolvable(o)) \/ closed \/ shutDown)

-----------------------------------------------------------------------------
(* Invariants *)

\* Once shutdown has completed the status stays NotReady, apart from a later shutdown call's own ShuttingDown.
FinalNotReady == shutDown => status = IF lock = "shutdown" THEN "ShuttingDown" ELSE "NotReady"

\* "The status becomes NotReady while the SDK initializes the new provider", whatever events arrive meanwhile, until the
\* swap has its outcome.
NotReadyDuringSwap == (swap # None /\ swap.phase # "reconcile") => status = "NotReady"

\* A successful swap's outcome is the status of the state the SDK reported for the new provider, whatever events arrive
\* before the slot is read again.
OutcomeFollowsSettled == (swap # None /\ swap.settled # "NONE") => status = StatusOf(swap.settled)

\* The gate is down whenever no swap holds the lock.
GateDownWhenIdle == lock # "swap" => ~gate

\* Shutdown and a swap never overlap: the swap lock has one holder.
OneLockHolder == (lock = "swap") <=> (swap # None)

\* No provider has initialize() entered while an earlier call runs.
NoConcurrentInit == ~twoInits /\ \A p \in All : inits[p] <= 1

\* No registration of a provider is shut down twice.
ShutDownAtMostOnce == \A p \in All : shuts[p] <= 1

\* A shutdown that threw or outlived its bound is not called again: the library logs and moves on.  A deliberate retry
\* would change this property.  Today a failed call counts like any other, so ShutDownAtMostOnce implies it; it names
\* the policy for the failed case.
NoRetryAfterFailure == \A p \in All : shutOutcome[p] \in {"threw", "timedOut"} => shuts[p] = 1

\* No provider is shut down twice by one teardown: the bound provider, the providers whose shutdown the SDK queued and
\* the unreleased orphans' predecessors are disjoint (SwapStart's guards), which is what lets TearDown shut down a set.
TearDownOnce ==
    \A p \in All : (IF p = bound THEN 1 ELSE 0) + (IF oldPending[p] THEN 1 ELSE 0)
                  + Cardinality({o \in orphans : o.prev = p /\ ~Released(o)}) <= 1

\* Outside a swap or a shutdown, with every event of the installed provider delivered, the status is the one the SDK's
\* state for it implies (or Fatal, which no event leaves), and the slot binds the installed provider.
StatusFollowsSdk ==
    (lock = "free" /\ ~shutDown /\ ~closed /\ {ev \in events : ev.p = bound} = {})
      => /\ bound = installed
         /\ (status = "Fatal" \/ Matches(status, sdk[bound]))

\* No bound provider of a live instance has its registration shut down.
BoundNotShutDown == (~shutDown /\ ~closed) => shuts[bound] = 0

\* No bound provider of a live instance has a shutdown() still running, from this registration or an earlier one.
BoundNotShuttingDown == (~shutDown /\ ~closed) => ~running[bound]

\* When the scope of an instance that owns its API has closed, nothing is left pending and the last registration of every provider the instance ever
\* registered has been shut down exactly once.
ClosedCleanly ==
    closed /\ owns => /\ orphans = {}
              /\ \A p \in Used : shuts[p] = 1

\* The refs and the SDK's routing agree whenever no swap runs: the provider the instance reports, and shuts down at its
\* close, is the one its slot binds.
InstalledIsBound == (swap = None /\ ~shutDown /\ ~closed) => installed = bound

-----------------------------------------------------------------------------
(* A blind spot, stated as a check *)

\* The instance reports Ready, idle and live, while the provider it reports has silently stopped working.  This is
\* reachable, by design: the status follows the SDK's state, and a provider that dies without reporting it leaves that
\* state as it was.  Witness.cfg asserts it as an invariant and witness.py requires TLC to report it violated, so the
\* check fails if a change makes the state unreachable and the README's account of the gap must change with it.
SilentDeathUndetected == ~(dead[installed] /\ status = "Ready" /\ lock = "free" /\ ~shutDown)

\* The optional branches are reachable: witness.py requires TLC to report each of these violated on its cfg, so a change
\* that makes a branch unreachable fails the check.
\* The watcher shut a provider down itself while the SDK's shutdown of it was still queued (Branches.cfg).
NoWatcherSelfShutdown == ~\E p \in All : oldPending[p] /\ shuts[p] >= 1
\* A rollback timed out: the restored provider's initialize() runs past the failed swap's outcome (Branches.cfg).
NoRollbackTimeout ==
    ~(swap # None /\ swap.phase = "reconcile" /\ pending = swap.prev /\ bound = swap.prev /\ inits[swap.prev] > 0)
\* A shutdown() that hung has returned (Branches.cfg).
NoLateReturn == ~\E p \in All : shutOutcome[p] = "timedOut" /\ ~running[p]
\* A swap to p passes every guard but the one for its running shutdown() (StillShuttingDown, Branches.cfg).
NoStillShuttingDownRefusal ==
    ~\E p \in All :
       /\ lock = "free" /\ ~shutDown /\ ~closed /\ ~Settling /\ p # bound /\ inits[p] = 0
       /\ ~oldPending[p] /\ ~(\E q \in All : prevOf[q] = p /\ inits[q] > 0)
       /\ ~(\E o \in orphans : o.prev = p) /\ ~sibPending[p] /\ ~building /\ swaps < MaxSwaps
       /\ running[p]
\* A swap that has started to x waits to bind it while a sibling's shutdown of x is queued (Siblings.cfg).
NoSiblingQueuedAtBind == ~(swap # None /\ swap.phase = "bind" /\ sibPending[swap.new])
\* The API's owner tore the API down under this non-owner (Siblings.cfg).
NoOwnerTearDown == ~(shutDown /\ ~owns /\ shuts[bound] >= 1)
\* A build retired while it waited has its initialize() returned, and is not seeded (Siblings.cfg).
NoRetiredBuild == ~(building /\ ran[P0] /\ shutDown)

\* An answer returned to a caller came from the provider installed when it returned.
NoRejectedAnswer == \A k \in 1..MaxEvals : evals[k].phase = "returned" => evals[k].by = evals[k].instRet

\* No answer is returned while a swap is in flight.
NoAnswerDuringSwap == \A k \in 1..MaxEvals : evals[k].phase = "returned" => ~evals[k].swapRet
=============================================================================
