------------------------------ MODULE Registry ------------------------------
(***************************************************************************)
(* The ownership rules of one OpenFeature API shared by several            *)
(* FeatureFlagsLive instances on several domains: the registry topology    *)
(* (FeatureFlagRegistry) and the shared-API topology (several layers on    *)
(* one API, of which one owns it).                                         *)
(*                                                                         *)
(* Coarser than formal/lifecycle: each instance's swap protocol is         *)
(* abstracted to a phase, and is assumed correct, as Lifecycle.tla checks  *)
(* it for one instance.  What this model keeps is what the ownership bugs  *)
(* were about: who tears the API down, which provider is shut down by      *)
(* whom and how often, the registry's promise per domain under its         *)
(* semaphore, and the SDK's one registration per provider across slots    *)
(* (a provider bound to a second domain reuses its state manager: a        *)
(* wrapper stays Bound.Managed, and only a provider the user registered    *)
(* is Bound.Foreign; a failure shuts down neither while it is in use).     *)
(* README.md maps each action to the code.                                 *)
(*                                                                         *)
(* Spec validation (Round 1, changelog.md) widened this workspace copy     *)
(* where recorded runs showed the code going beyond it; the supplied file  *)
(* in formal/registry (at cc27e9c) is unchanged:                           *)
(*   - the SDK's shutDownOld may still be queued on its executor after the *)
(*     library saw the replacing provider initialize (`defer` on SwapDone, *)
(*     Complete, InitSettle and SwapFail, `queued`, SdkShutOld);          *)
(*   - an owner's explicit shutdown leaves the API reusable, and its scope *)
(*     close tears the API down again (OwnerClose's `explicit`, `stale`,   *)
(*     ApiReuse, StaleClose);                                              *)
(*   - a registry retry with another provider may time out, and the       *)
(*     library keeps no record of the shutdown it leaves queued            *)
(*     (`viaRetry`, BuildTimeout, ReleaseReplaced).                        *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets, TLC

CONSTANTS
    Instances,   \* the FeatureFlagsLive instances that may be built on the API
    Domains,     \* the SDK's slots, one of them Default
    Default,     \* the default slot: the registry's defaultClient, and the fallback provider's slot
    Providers,   \* the providers an instance may be built with or swapped to
    MaxSwaps,    \* how many swaps may start in one behaviour
    None

ASSUME ConstantsOK ==
    /\ Default \in Domains
    /\ None \notin Instances /\ None \notin Domains /\ None \notin Providers
    /\ IsFiniteSet(Instances) /\ IsFiniteSet(Domains) /\ IsFiniteSet(Providers)
    /\ MaxSwaps \in Nat

\* "gone": an instance of an earlier API that an owner's explicit shutdown tore down, once the API is reused (ApiReuse).
Phases == {"absent", "checking", "building", "open", "closed", "failed", "evicted", "gone"}

VARIABLES
    \* The library
    phase,       \* each instance: absent (not asked for), checking (looking the domain up under the semaphore),
                 \* building (its promise inserted, the build running outside the semaphore), open, closed, failed
                 \* (a registry build that failed, its promise not yet removed), evicted (that promise removed: the
                 \* domain has no instance, and a retry is another instance)
    domainOf,    \* each instance's slot, or None
    owner,       \* the instance that owns the API, or None: its shutdown tears the API down
    apiOpen,     \* the API has not been torn down
    lock,        \* the registry's semaphore: the instance holding it, or None
    swapping,    \* the instances with a swap in flight: each instance holds its own swap lock, so swaps on
                 \* different instances of one API may overlap
    swaps,       \* how many swaps started
    \* The SDK
    bound,       \* each slot's provider, or None
    registered,  \* providers with a state manager (ProviderRepository.isStateManagerRegistered)
    userOwned,   \* registered providers the user bound to a slot directly, outside the library: Bound.Foreign
    \* Ghosts
    shuts,       \* how many times each provider's shutdown() ran
    by,          \* who ran it last: "none", "sdk" or "library"
    everBound,   \* providers that were bound to some slot at some point
    failedOn,    \* each instance: the provider a failure under it marked (failedRegistration), or None
    deciding,    \* instances that marked a failure and have not yet decided about the shutdown
    prior,       \* each instance: the provider its swap in flight replaced, or None
    swappedOff,  \* ghost: providers a swap that succeeded or timed out, or a registry retry with another provider, moved
                 \* off a slot
    builtOn,     \* each instance: the provider its build bound, or None
    replaced,    \* each provider: the provider whose registration replaced it in a slot after a failed registry build,
                 \* or in a swap that timed out, or None; the SDK shuts it down once that one's initialize() succeeds
                 \* (shutDownOld)
    pending,     \* providers whose initialize(), started by a swap that timed out, is still running
    orphans,     \* the providers the owner's orphan list will shut down unless the SDK does: replaced in a swap of the
                 \* owner's that timed out, and held then by no slot the library can see (OrphanedProviders)
    leftBehind,  \* the library's wrappers a timed-out swap of an instance not owning the API, or a registry retry
                 \* with another provider, replaced: the API's owner, an instance or the registry, releases each one
                 \* still running at its close, after the API's shutdown (ApiInstances.releaseLeftBehind)
    abandoned,   \* ghost: providers the user registered that the SDK let go when the provider replacing them failed to
                 \* initialize, with no slot holding them: theirs to shut down, as for any provider the SDK replaces
    \* Spec validation, Round 1
    queued,      \* providers whose shutdown the SDK decided when the provider replacing them initialized, held by no
                 \* slot then, and whose task (shutDownOld) has not yet run on the SDK's executor: it shuts the provider
                 \* down when it runs, whatever holds it by then (SdkShutOld)
    viaRetry,    \* the providers in `replaced` that a registry retry with another provider replaced: the library keeps
                 \* no record of that shutdown (a registry build records no LifecycleInput.Replaced), so its checks do
                 \* not see it
    stale,       \* instances that owned the API and are no longer live, with their scope close still to come: an owner
                 \* shut down explicitly, or one a stale owner's close retired. That close tears the API down again
    staleTore    \* ghost: a stale owner's close tore down an API that was in use again (instances live, or providers
                 \* registered, after the API was reused)

vars == << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
           failedOn, deciding, prior, swappedOff, builtOn, replaced, pending, orphans, leftBehind, abandoned,
           queued, viaRetry, stale, staleTore >>
libVars == << phase, domainOf, owner, apiOpen, lock, swapping, swaps >>
timeoutVars == << pending, orphans, leftBehind, abandoned >>
\* The Round 1 variables an action of the supplied model leaves alone.
r1Vars == << queued, viaRetry, stale, staleTore >>

TypeInv ==
    /\ phase \in [Instances -> Phases]
    /\ domainOf \in [Instances -> Domains \cup {None}]
    /\ owner \in Instances \cup {None}
    /\ apiOpen \in BOOLEAN
    /\ lock \in Instances \cup {None}
    /\ swapping \subseteq Instances
    /\ swaps \in 0..MaxSwaps
    /\ bound \in [Domains -> Providers \cup {None}]
    /\ registered \subseteq Providers
    /\ userOwned \subseteq registered
    /\ failedOn \in [Instances -> Providers \cup {None}]
    /\ deciding \subseteq Instances
    /\ prior \in [Instances -> Providers \cup {None}]
    /\ swappedOff \subseteq Providers
    /\ shuts \in [Providers -> Nat]
    /\ by \in [Providers -> {"none", "sdk", "library"}]
    /\ everBound \subseteq Providers
    /\ builtOn \in [Instances -> Providers \cup {None}]
    /\ replaced \in [Providers -> Providers \cup {None}]
    /\ pending \subseteq Providers
    /\ orphans \subseteq Providers
    /\ leftBehind \subseteq Providers
    /\ abandoned \subseteq Providers
    /\ queued \subseteq Providers
    /\ viaRetry \subseteq Providers
    /\ stale \subseteq Instances
    /\ staleTore \in BOOLEAN

Init ==
    /\ phase = [i \in Instances |-> "absent"]
    /\ domainOf = [i \in Instances |-> None]
    /\ owner = None
    /\ apiOpen = TRUE
    /\ lock = None
    /\ swapping = {}
    /\ swaps = 0
    /\ bound = [d \in Domains |-> None]
    /\ registered = {}
    /\ userOwned = {}
    /\ shuts = [p \in Providers |-> 0]
    /\ by = [p \in Providers |-> "none"]
    /\ everBound = {}
    /\ failedOn = [i \in Instances |-> None]
    /\ deciding = {}
    /\ prior = [i \in Instances |-> None]
    /\ swappedOff = {}
    /\ builtOn = [i \in Instances |-> None]
    /\ replaced = [p \in Providers |-> None]
    /\ pending = {}
    /\ orphans = {}
    /\ leftBehind = {}
    /\ abandoned = {}
    /\ queued = {}
    /\ viaRetry = {}
    /\ stale = {}
    /\ staleTore = FALSE

\* The slots that hold p.
SlotsOf(p) == {d \in Domains : bound[d] = p}

\* A provider gets a state manager when it is bound while it has none; a provider shut down earlier and bound again is
\* a new registration, whose shutdown count starts over (as `shuts` does at SdkBind in Lifecycle.tla).
Register(p) ==
    IF p \in registered THEN UNCHANGED << shuts, by >>
    ELSE shuts' = [shuts EXCEPT ![p] = 0] /\ by' = [by EXCEPT ![p] = "none"]

\* The slots the library can see besides the build's own and the default: those of the instances built on the API.
Visible(p) == \E j \in Instances : domainOf[j] # None /\ bound[domainOf[j]] = p

\* The provider the registry builds domain d's client with: the domain's own, or the default slot's (the registry's
\* fallback to its default provider, which the default slot binds).
Live(i) == phase[i] \in {"building", "open"}

\* p waits on the initialize() a timed-out swap left running: the SDK shuts it down if that call succeeds.
Waiting(p) == replaced[p] \in pending

\* A provider a slot the library can see holds, the default one or an instance's: one the user registered there, or
\* the library's wrapper a sibling serves (OrphanedProviders.heldByVisibleSlot).
HeldVisibly(p) == bound[Default] = p \/ Visible(p)

\* p is the provider a swap in flight is moving off, and no slot holds it: the SDK queued its shutdown at that swap's
\* binding, keyed by the state manager p had there, and runs it once the swap's provider initializes.  A binding of p
\* now would give it a new state manager, which that shutdown would then close while it serves; one a slot still holds
\* reuses the queued manager, which the shutdown then finds registered and leaves.  The library refuses the binding
\* (ApiInstances.claimSwapOff, ProviderRegistration.refuseSwappedOff: ShutdownQueued).
SwappedOffUnheld(p) == (\E j \in swapping : prior[j] = p) /\ SlotsOf(p) = {}

\* p waits on a timed-out call, and the library knows: a timed-out swap records the provider it replaced
\* (FeatureFlagsLive.queuesShutdownOf), which its checks refuse to bind while that call runs
\* (ProviderRegistration.unheldWithShutdownQueued). A timed-out registry retry records nothing (`viaRetry`).
TrackedWait(p) == Waiting(p) /\ p \notin viaRetry

\* Instance j is d's: it has a promise for d in the registry's map, or is a layer built on d of the current API.
Holds(j, d) == phase[j] \notin {"absent", "evicted", "gone"} /\ domainOf[j] = d

---------------------------------------------------------------------------
\* The registry: getClient(d) / defaultClient.  The semaphore guards the map of promises, never a build: the first
\* caller finds no promise for the domain and inserts one under the semaphore, then builds outside it, and completes
\* the promise under it again; later callers find the promise and await it.

\* The domain has an instance (its promise is in the map): the caller awaits it and gets that instance, open or closed:
\* the registry keeps a client's promise until it closes itself, so a client shut down on its own is what later callers
\* get; a failed build's promise until it is evicted.  No state changes; the action is here so the README can name it.
Lookup(i, d) ==
    /\ apiOpen
    /\ phase[i] = "absent"
    /\ \E j \in Instances : j # i /\ Holds(j, d)
    /\ UNCHANGED vars

\* No promise for d (none yet, or a failed build's evicted: a retry): the caller takes the semaphore to look the domain
\* up ...
Check(i, d) ==
    /\ apiOpen
    /\ phase[i] = "absent"
    /\ lock = None
    /\ ~\E j \in Instances : Holds(j, d)
    /\ lock' = i
    /\ phase' = [phase EXCEPT ![i] = "checking"]
    /\ domainOf' = [domainOf EXCEPT ![i] = d]
    /\ UNCHANGED << owner, apiOpen, swapping, swaps, bound, registered, userOwned, shuts, by, everBound, failedOn, deciding, prior,
                    swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

\* ... inserts its promise, releases the semaphore and runs the build.  The build registers the domain's provider in
\* the slot: the SDK reuses the state manager of a provider that is registered already (the instance holds the same
\* wrapper, or, for a provider the user registered, Bound.Foreign), and creates one otherwise.  The first instance built on the API may own it (a sole-owner factory);
\* a registry's client never does (ownsApi = false): both are allowed here, and which provider the domain gets is left
\* open (the registry's own map, with the default provider as its fallback, is a choice of p).
\* A retry after a failed registry build finds the slot holding the failed build's provider q, which the registry left
\* running so a retry can initialize it again (ProviderRegistration.retryFailedInitialization).  A retry with another
\* provider replaces q in the slot; q keeps its registration, which the SDK ends once p's initialize() succeeds
\* (shutDownOld, in Complete), and which the library ends when p fails too (ReleaseReplaced).  The registry also
\* leaves q's wrapper for its close (`leftBehind`, ApiInstances.leaveBehind): a close interrupts the build first.
Create(i, p, own) ==
    LET d == domainOf[i] IN
    /\ phase[i] = "checking"
    /\ lock = i
    /\ own => owner = None
    \* A provider whose initialize() a timed-out swap or build left running: refused when no slot holds it
    \* (CreateRefused), and a binding that shares that call is outside the model (README), as is one waiting on a
    \* timed-out swap's call. One waiting on a timed-out registry retry's call is not refused: the library has no record
    \* of it (Round 1, scenario-s1d-release).
    /\ p \notin pending /\ ~TrackedWait(p)
    /\ ~SwappedOffUnheld(p)
    /\ lock' = None
    /\ \/ bound[d] \in {None, p}
       \/ /\ \E j \in Instances : domainOf[j] = d /\ phase[j] = "evicted"
          /\ \A j \in Instances \ {i} : domainOf[j] = d => phase[j] \in {"evicted", "gone"}
          /\ bound[d] \notin userOwned
    \* A provider the user bound under a domain no instance is on is wrapped and initialized again: outside the model
    \* (README).
    /\ p \in userOwned => bound[d] = p \/ bound[Default] = p \/ Visible(p)
    /\ phase' = [phase EXCEPT ![i] = "building"]
    /\ owner' = IF own THEN i ELSE owner
    /\ bound' = [bound EXCEPT ![d] = p]
    /\ registered' = registered \cup {p}
    /\ everBound' = everBound \cup {p}
    /\ Register(p)
    \* A retry with another provider moves off q, as a swap that succeeded or timed out does: a slot that still holds
    \* q keeps it for the registry's retry of that domain and for its close.
    /\ swappedOff' = IF bound[d] \notin {None, p} THEN (swappedOff \ {p}) \cup {bound[d]} ELSE swappedOff \ {p}
    /\ builtOn' = [builtOn EXCEPT ![i] = p]
    /\ replaced' = IF bound[d] \notin {None, p} THEN [replaced EXCEPT ![bound[d]] = p] ELSE replaced
    /\ viaRetry' = IF bound[d] \notin {None, p} THEN viaRetry \cup {bound[d]} ELSE viaRetry
    /\ leftBehind' = IF bound[d] \notin {None, p} THEN leftBehind \cup {bound[d]} ELSE leftBehind
    /\ UNCHANGED << domainOf, apiOpen, swapping, swaps, userOwned, failedOn, deciding, prior >>
    /\ UNCHANGED << pending, orphans, abandoned >>
    /\ UNCHANGED << queued, stale, staleTore >>

\* A build on a provider whose initialize() a timed-out swap or build left running, held by no slot: the SDK would give
\* it a new registration and call initialize() again alongside the running one, so the binding is refused, under the
\* API's lock, before anything is bound (ProviderRegistration.refuseUnheld: StillInitializing).  The build fails with
\* nothing bound; a registry evicts its promise (Evict), and the next getClient retries.  So is a build on a provider a
\* swap in flight is moving off, held by no slot (SwappedOffUnheld: ShutdownQueued), and one waiting on a timed-out
\* swap's call, held by no slot (TrackedWait: ShutdownQueued, Round 1).
CreateRefused(i, p) ==
    /\ phase[i] = "checking"
    /\ lock = i
    /\ p \in pending \/ (\E j \in swapping : prior[j] = p) \/ TrackedWait(p)
    /\ SlotsOf(p) = {}
    /\ lock' = None
    /\ phase' = [phase EXCEPT ![i] = "failed"]
    /\ UNCHANGED << domainOf, owner, apiOpen, swapping, swaps, bound, registered, userOwned, shuts, by, everBound, failedOn,
                    deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

\* The build ends and the promise is completed under the semaphore (taken and released in this step); the instance is
\* open.  Its provider initialized, so the SDK shuts down each provider it replaced in the slot that no slot holds any
\* more (shutDownOld).  With `defer` that task has not run yet when the build sees its provider ready: each such
\* provider is `queued`, and SdkShutOld shuts it down later (Round 1).
Complete(i, defer) ==
    LET p == bound[domainOf[i]]
        old == {q \in Providers : replaced[q] = p /\ p # None}
        unheld == {q \in old : SlotsOf(q) = {} /\ q \in registered}
        shut == IF defer THEN {} ELSE unheld
    IN
    /\ phase[i] = "building"
    /\ lock = None
    /\ failedOn[i] = None
    /\ phase' = [phase EXCEPT ![i] = "open"]
    /\ registered' = registered \ shut
    /\ userOwned' = userOwned \ shut
    /\ shuts' = [q \in Providers |-> IF q \in shut THEN shuts[q] + 1 ELSE shuts[q]]
    /\ by' = [q \in Providers |-> IF q \in shut THEN "sdk" ELSE by[q]]
    /\ replaced' = [q \in Providers |-> IF q \in old THEN None ELSE replaced[q]]
    /\ viaRetry' = viaRetry \ old
    /\ queued' = IF defer THEN queued \cup unheld ELSE queued
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, everBound, failedOn, deciding, prior, swappedOff,
                    builtOn >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << stale, staleTore >>

\* A registry build fails (its wait for readiness): the promise is settled with the error, and evicted in a step of
\* its own (Evict), so callers retry.  Its provider is left running and in its slot, unmarked, for a retry to
\* initialize again.  When the build replaced a failed build's provider no slot holds any more, it releases that one
\* first (ReleaseReplaced): the SDK shuts a replaced provider down only on the replacing one's success.
BuildFail(i) ==
    /\ phase[i] = "building"
    /\ owner # i
    /\ failedOn[i] = None
    /\ i \notin deciding
    /\ ~\E q \in Providers : /\ replaced[q] = builtOn[i]
                            /\ q \in registered
                            /\ q \notin userOwned
                            /\ SlotsOf(q) = {}
    /\ phase' = [phase EXCEPT ![i] = "failed"]
    \* Its provider never initialized, so the SDK shuts down nothing it replaced.
    /\ replaced' = [q \in Providers |-> IF replaced[q] = builtOn[i] THEN None ELSE replaced[q]]
    /\ viaRetry' = {q \in viaRetry : replaced[q] # builtOn[i]}
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
                    failedOn, deciding, prior, swappedOff, builtOn >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << queued, stale, staleTore >>

\* The failed build's promise is removed under the semaphore (runBuild's lock.withPermit(remove *> promise.fail)): the
\* domain has no instance, and the next getClient builds another.
Evict(i) ==
    /\ phase[i] = "failed"
    /\ lock = None
    /\ phase' = [phase EXCEPT ![i] = "evicted"]
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

---------------------------------------------------------------------------
\* What a failure under instance i does to its provider p (FeatureFlagsLive.shutDownFailedRegistration): the library
\* shuts p down only when p is its own wrapper and no other live instance that has not failed on it is bound to it.
\* The wrapper stays in its slot and absorbs the SDK's later shutdown(), so `registered` here means a registration with
\* a shutdown still to come, not the SDK's state manager, which stays (README).
LibraryShuts(i, p) ==
    /\ p \notin userOwned
    /\ \A j \in Instances \ {i} : ~(Live(j) /\ bound[domainOf[j]] = p /\ failedOn[j] # p)

ShutFailed(i, p) ==
    IF p \in registered /\ LibraryShuts(i, p)
    THEN /\ shuts' = [shuts EXCEPT ![p] = @ + 1]
         /\ by' = [by EXCEPT ![p] = "library"]
         /\ registered' = registered \ {p}
    ELSE UNCHANGED << shuts, by, registered >>

\* A retry with another provider failed as well: the domain's previous failed client releases the provider its build
\* bound, which the retry replaced (FeatureFlagRegistry.releaseReplacedFailure, the previous client's
\* shutDownFailedBuild), deciding as a failed build does (LibraryShuts).  Before the retry's BuildFail; or after a
\* deadline or failure under the retry closed it (FailDecide), which its failed wait for readiness then follows, or
\* after the retry timed out (BuildTimeout): then the retry's call still runs, and the SDK's shutdown of q stays queued
\* behind it (`replaced` kept), whatever the library does (Round 1, scenario-s1d-release).  Once: the registry forgets
\* the previous failed build (`lastFailed`), and the release takes q off the registry's list for its close.
ReleaseReplaced(i) ==
    LET q == builtOn[i] IN
    /\ apiOpen
    /\ phase[i] = "evicted"
    /\ q # None
    /\ replaced[q] # None
    /\ q \in leftBehind
    /\ \E j \in Instances : /\ domainOf[j] = domainOf[i]
                            /\ phase[j] \in {"building", "closed", "failed"}
                            /\ builtOn[j] = replaced[q]
    /\ ShutFailed(i, q)
    /\ replaced' = IF replaced[q] \in pending THEN replaced ELSE [replaced EXCEPT ![q] = None]
    /\ viaRetry' = IF replaced[q] \in pending THEN viaRetry ELSE viaRetry \ {q}
    /\ leftBehind' = leftBehind \ {q}
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, userOwned, everBound, failedOn, deciding,
                    prior, swappedOff, builtOn >>
    /\ UNCHANGED << pending, orphans, abandoned >>
    /\ UNCHANGED << queued, stale, staleTore >>

\* A registry build's provider is still initializing at the init timeout: the async build's watchdog marks the client
\* Fatal and shuts the provider down as a failure does (`shut`, LibraryShuts), or the wait for readiness runs out
\* first and shuts nothing; either way the build fails, its provider left in its slot, and the call keeps running
\* (`pending`) until InitSettle.  A retry with another provider then replaces it in the slot, and no slot holds it while
\* its call still runs.  Only the library's wrapper, held by this build's slot alone.  The build may be a retry with
\* another provider (Round 1): the provider it replaced then waits on this call (`replaced`, `viaRetry`), and the SDK
\* shuts it down if the call returns (InitSettle).
BuildTimeout(i, shut) ==
    LET p == builtOn[i] IN
    /\ phase[i] = "building"
    /\ owner # i
    /\ failedOn[i] = None
    /\ i \notin deciding
    /\ p \notin pending
    /\ p \notin userOwned
    /\ SlotsOf(p) = {domainOf[i]}
    \* The call is this build's: no other instance was built on p, swapped to it or failed on it, which the model would
    \* need readiness to tell apart from a call still running.
    /\ \A j \in Instances \ {i} : builtOn[j] # p /\ prior[j] # p /\ failedOn[j] # p
    /\ p \notin swappedOff
    /\ phase' = [phase EXCEPT ![i] = "failed"]
    /\ pending' = pending \cup {p}
    /\ IF shut THEN ShutFailed(i, p) ELSE UNCHANGED << shuts, by, registered >>
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, userOwned, everBound, failedOn, deciding,
                    prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED << orphans, leftBehind, abandoned >>
    /\ UNCHANGED r1Vars

\* A swap at the registry grain.  The SDK binds the new provider before its initialize() runs, so a sibling may reuse its
\* registration from then on.  A swap is refused when a sibling's initialize() of p has started by the time it binds; one
\* whose SDK task the sibling's task overtakes still shares that call, and then the SDK may shut the provider it replaces
\* down before the swap's outcome (SwapOldShut).
\* The SDK queues the shutdown of the provider a swap moves off at the binding, keyed by its state manager, and runs it
\* once the swap's provider initializes (ProviderRepository.shutDownOld, isStateManagerRegistered).  So the swap claims
\* that provider (ApiInstances.claimSwapOff), and a swap off one another swap in flight is moving off, or one a
\* timed-out swap's pending initialize() replaced, is refused before anything changes (runSwap: ShutdownQueued): it would
\* queue a second shutdown under that same manager, or leave a rollback binding it again under a new one to be shut
\* down while it serves.  A swap to a provider another swap is moving off, held by no slot, is refused the same way.
SwapStart(i, p) ==
    LET d == domainOf[i] IN
    /\ apiOpen
    /\ phase[i] = "open"
    /\ i \notin swapping
    /\ swaps < MaxSwaps
    /\ p # bound[d]
    /\ i \notin deciding
    /\ p \in userOwned => bound[Default] = p \/ Visible(p)
    \* A swap to a provider still initializing after a timed-out swap, or to one waiting on that call, is refused until
    \* that call settles (refuseSwap); a swap off one is outside the model (README).  One waiting on a timed-out
    \* registry retry's call is not: the library has no record of it (TrackedWait, Round 1).
    /\ p \notin pending /\ ~TrackedWait(p)
    /\ ~SwappedOffUnheld(p)
    /\ bound[d] \notin pending
    /\ ~\E j \in swapping : prior[j] = bound[d]
    /\ ~TrackedWait(bound[d])
    /\ swapping' = swapping \cup {i}
    /\ swaps' = swaps + 1
    /\ prior' = [prior EXCEPT ![i] = bound[d]]
    /\ bound' = [bound EXCEPT ![d] = p]
    /\ registered' = registered \cup {p}
    /\ everBound' = everBound \cup {p}
    /\ Register(p)
    /\ failedOn' = [failedOn EXCEPT ![i] = None]
    /\ swappedOff' = swappedOff \ {p}
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, userOwned, deciding, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

\* A swap the claim refuses (SwapStart's comment): nothing changes, and the caller gets ShutdownQueued.  The guards
\* SwapStart shares with it hold, and one of its three claim guards does not.
SwapRefused(i, p) ==
    LET d == domainOf[i] IN
    /\ apiOpen
    /\ phase[i] = "open"
    /\ swaps < MaxSwaps
    /\ i \notin swapping
    /\ p # bound[d]
    /\ i \notin deciding
    /\ p \in userOwned => bound[Default] = p \/ Visible(p)
    /\ p \notin pending /\ ~TrackedWait(p)
    /\ bound[d] \notin pending
    /\ \/ SwappedOffUnheld(p)
       \/ \E j \in swapping : prior[j] = bound[d]
       \/ TrackedWait(bound[d])
    /\ UNCHANGED vars

\* It initialized: the SDK shuts the old provider down only when no slot holds it any more (shutDownOld's guard); one
\* another slot still holds keeps its state manager.  With `defer` the swap has seen its provider ready and returned
\* before the SDK's task ran that shutdown: the old provider, held by no slot, is `queued` and keeps its registration
\* until SdkShutOld (Round 1, scenario-s2-*: the SDK's thread is parked between the READY write and shutDownOld).
SwapDone(i, defer) ==
    LET d == domainOf[i]
        old == prior[i]
        ends == SlotsOf(old) = {} /\ old \in registered
    IN
    /\ i \in swapping
    /\ failedOn[i] # bound[d]
    /\ swapping' = swapping \ {i}
    /\ prior' = [prior EXCEPT ![i] = None]
    /\ registered' = registered \ (IF SlotsOf(old) = {} /\ ~defer THEN {old} ELSE {})
    /\ userOwned' = userOwned \ (IF SlotsOf(old) = {} /\ ~defer THEN {old} ELSE {})
    \* A wrapper the library already shut down (a failed build's, a deadline's) absorbs this call: not in `registered`.
    /\ shuts' = [q \in Providers |-> IF q = old /\ ends /\ ~defer THEN shuts[q] + 1 ELSE shuts[q]]
    /\ by' = [q \in Providers |-> IF q = old /\ ends /\ ~defer THEN "sdk" ELSE by[q]]
    /\ queued' = IF ends /\ defer THEN queued \cup {old} ELSE queued
    /\ failedOn' = [failedOn EXCEPT ![i] = None]
    /\ swappedOff' = swappedOff \cup {old}
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swaps, bound, everBound, deciding, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << viaRetry, stale, staleTore >>

\* A sibling's binding of the swap's provider shares its registration, and its initialize() started first: the swap's
\* SDK task finds the call under way, returns at once and shuts the provider the swap replaced down when no slot holds
\* it (shutDownOld), before the swap's outcome.  A rollback then registers that provider again, as a new registration.
SwapOldShut(i) ==
    LET d == domainOf[i]
        old == prior[i]
    IN
    /\ i \in swapping
    /\ old # None
    /\ old \in registered
    /\ SlotsOf(old) = {}
    /\ \E e \in Domains \ {d} : bound[e] = bound[d]
    /\ registered' = registered \ {old}
    /\ userOwned' = userOwned \ {old}
    /\ shuts' = [shuts EXCEPT ![old] = @ + 1]
    /\ by' = [by EXCEPT ![old] = "sdk"]
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, everBound, failedOn, deciding, prior,
                    swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

\* The new provider failed to initialize: the instance counts as failed on it for its siblings from here on.
SwapFailMark(i) ==
    /\ i \in swapping
    /\ failedOn[i] # bound[domainOf[i]]
    /\ failedOn' = [failedOn EXCEPT ![i] = bound[domainOf[i]]]
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
                    deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

\* The rollback registers the old provider again, which its slot held until the swap.  The SDK shuts the failed provider
\* down when no slot holds it any more.  When another slot does the SDK leaves it, and the library decides.  The SDK's
\* shutdown is the rollback binding's shutDownOld, run once the old provider is ready again: with `defer` it has not
\* run yet when the rollback returns, and the failed provider is `queued` (Round 1).
SwapFail(i, defer) ==
    LET d == domainOf[i]
        p == bound[d]
        old == prior[i]
        others == SlotsOf(p) \ {d}
        later == defer /\ others = {} /\ p \in registered
        shut == IF others = {} THEN p \in registered /\ ~defer
                ELSE p \in registered /\ LibraryShuts(i, p)
    IN
    /\ i \in swapping
    /\ failedOn[i] = p
    /\ swapping' = swapping \ {i}
    /\ prior' = [prior EXCEPT ![i] = None]
    /\ bound' = [bound EXCEPT ![d] = old]
    /\ registered' = (registered \ (IF shut THEN {p} ELSE {})) \cup {old}
    /\ userOwned' = userOwned \ (IF others = {} /\ ~defer THEN {p} ELSE {})
    \* The old provider's registration is new when the library shut it down earlier, as Register has it.
    /\ shuts' = [q \in Providers |-> IF q = p /\ shut THEN shuts[q] + 1
                                     ELSE IF q = old /\ old \notin registered THEN 0 ELSE shuts[q]]
    /\ by' = [q \in Providers |-> IF q = p /\ shut THEN (IF others = {} THEN "sdk" ELSE "library")
                                  ELSE IF q = old /\ old \notin registered THEN "none" ELSE by[q]]
    /\ queued' = IF later THEN queued \cup {p} ELSE queued
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swaps, everBound, failedOn, deciding, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << viaRetry, stale, staleTore >>

\* The new provider did not initialize within initTimeout: the swap ends with it bound and its initialize() still running
\* (runSwap's timeout branch), status Error, and no rollback. The previous provider q is held only by that call, and
\* the SDK shuts it down if the call succeeds (`replaced`). An instance that owns its API records q in its orphan list
\* (recordOrphan), which shuts q down if the call fails or the instance closes first, unless a slot the library can
\* see held q when it was recorded, one the user registered or a sibling's wrapper: that slot's, and the SDK's, to shut
\* down. An instance that does not own its API, a registry client or not, records nothing and leaves q, the library's
\* wrapper, to the API's owner (ApiInstances.leaveBehind): its close releases q if it is still running then
\* (`leftBehind`). Outside the model (README): a swap's provider another slot shares.
SwapTimeout(i) ==
    LET d == domainOf[i]
        p == bound[d]
        q == prior[i]
    IN
    /\ i \in swapping
    /\ failedOn[i] # p
    /\ SlotsOf(p) = {d}
    /\ replaced[q] = None
    /\ swapping' = swapping \ {i}
    /\ prior' = [prior EXCEPT ![i] = None]
    /\ pending' = pending \cup {p}
    /\ replaced' = [replaced EXCEPT ![q] = p]
    /\ viaRetry' = viaRetry \ {q}
    /\ orphans' = IF owner = i /\ ~HeldVisibly(q) THEN orphans \cup {q} ELSE orphans
    /\ leftBehind' = IF owner # i /\ q \notin userOwned THEN leftBehind \cup {q} ELSE leftBehind
    \* It moved off q, as a swap that succeeded does: a slot that still holds q keeps it for the API's shutdown.
    /\ swappedOff' = swappedOff \cup {q}
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swaps, bound, registered, userOwned, shuts, by, everBound,
                    failedOn, deciding, builtOn, abandoned >>
    /\ UNCHANGED << queued, stale, staleTore >>

\* The initialize() of p, a timed-out swap's provider, settles (ok: it returned). On success the SDK shuts down each
\* provider waiting on it that no slot holds (shutDownOld); the orphan list leaves one the SDK skipped because a slot
\* the library can see holds it. On failure the SDK shuts nothing down, and the orphan list shuts each of its orphans
\* down, unless a slot the library can see holds one by now.
\* A provider the user registered that nothing holds any more is the user's (`abandoned`); a non-owner's wrapper waits
\* for the close of the API's owner (`leftBehind`).
\* With `defer` (ok only) the library has seen the call return before the SDK's task ran shutDownOld: the providers the
\* SDK shuts down are `queued` instead, and SdkShutOld shuts each down later (Round 1).
InitSettle(p, ok, defer) ==
    LET waiting == {q \in Providers : replaced[q] = p}
        sdkAll == IF ok THEN {q \in waiting : SlotsOf(q) = {} /\ q \in registered} ELSE {}
        sdk == IF defer THEN {} ELSE sdkAll
        lib == IF ok THEN {q \in waiting \cap orphans : q \notin userOwned /\ q \notin sdkAll /\ q \in registered /\
                                                        ~HeldVisibly(q)}
               ELSE {q \in waiting \cap orphans : q \in registered /\ ~HeldVisibly(q)}
        ab == IF ok THEN {} ELSE {q \in waiting \ lib : q \in userOwned /\ SlotsOf(q) = {}}
        \* A shutdown of a provider a slot still holds leaves its registration in place, so the invariants see it.
        ended == sdk \cup ab \cup {q \in lib : SlotsOf(q) = {}}
    IN
    /\ apiOpen
    /\ p \in pending
    /\ defer => ok
    /\ pending' = pending \ {p}
    /\ registered' = registered \ ended
    /\ userOwned' = userOwned \ ended
    /\ shuts' = [q \in Providers |-> IF q \in sdk \cup lib THEN shuts[q] + 1 ELSE shuts[q]]
    /\ by' = [q \in Providers |-> IF q \in sdk THEN "sdk" ELSE IF q \in lib THEN "library" ELSE by[q]]
    /\ replaced' = [q \in Providers |-> IF q \in waiting THEN None ELSE replaced[q]]
    /\ viaRetry' = viaRetry \ waiting
    /\ queued' = IF defer THEN queued \cup sdkAll ELSE queued
    /\ orphans' = orphans \ waiting
    /\ abandoned' = abandoned \cup ab
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, everBound, failedOn, deciding, prior,
                    swappedOff, builtOn, leftBehind >>
    /\ UNCHANGED << stale, staleTore >>

\* The SDK's task runs a shutDownOld it decided earlier (`queued`): the provider's old state manager is registered in no
\* slot, so the SDK shuts the provider down, whatever slot holds it now.  A slot that holds it got it by a binding after
\* that decision, under a new state manager, and keeps serving a provider that is shut down: base.tla's history flags
\* that (QueuedShutdownSparesRebound).  The wrapper absorbs later calls, so the registration counts as ended.  A wrapper
\* the library shut down already absorbs this one (not `registered`).  On the API's shutdown the SDK's executor runs what
\* is still queued (ShutApi).
SdkShutOld(q) ==
    /\ q \in queued
    /\ queued' = queued \ {q}
    /\ IF q \in registered
       THEN /\ shuts' = [shuts EXCEPT ![q] = @ + 1]
            /\ by' = [by EXCEPT ![q] = "sdk"]
            /\ registered' = registered \ {q}
            /\ userOwned' = userOwned \ {q}
       ELSE UNCHANGED << shuts, by, registered, userOwned >>
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, everBound, failedOn, deciding, prior,
                    swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << viaRetry, stale, staleTore >>

---------------------------------------------------------------------------
\* The user binds a provider of their own directly with the API, and the SDK holds it: an instance built on it later
\* holds it as Bound.Foreign.  Or binds again one of theirs that only a timed-out swap's pending initialize() holds, in
\* a slot the library can see: an orphan list then leaves it to that slot.  That binding gets a new state manager, so
\* if that call then returns the SDK's queued shutdown closes the provider under it, which InitSettle does not follow:
\* unsupported (docs/providers.md), and Generate.tla keeps it out.  An environment assumption: the user does not bind
\* one a swap in flight is moving off, held by no slot, which the same queued shutdown would close.
UserBind(d, p) ==
    /\ apiOpen
    /\ bound[d] = None
    /\ \/ p \notin everBound
       \/ p \in userOwned /\ SlotsOf(p) = {} /\ (d = Default \/ \E j \in Instances : domainOf[j] = d)
    /\ ~SwappedOffUnheld(p)
    \* Nor one whose shutdown the SDK has decided and not yet run (`queued`): the same unsupported binding (Round 1).
    /\ p \notin queued
    /\ bound' = [bound EXCEPT ![d] = p]
    /\ registered' = registered \cup {p}
    /\ userOwned' = userOwned \cup {p}
    /\ everBound' = everBound \cup {p}
    /\ Register(p)
    /\ UNCHANGED << libVars, failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

\* A failure marks itself before it looks at its siblings, in its own step, so two failures may interleave here: a
\* build's wait that timed out or a provider that failed, where the slot keeps p; or an async build's init deadline, once
\* per registration, where the instance stays open, Fatal.  That the provider never became ready is the lifecycle
\* model's (`everReady`), so a deadline may fire on any open instance.  An owner's failed build takes the API with it
\* on the scope close, which OwnerClose is.
FailMark(i) ==
    /\ apiOpen
    /\ phase[i] \in {"building", "open"}
    /\ phase[i] = "building" => owner # i
    /\ i \notin swapping
    /\ failedOn[i] # bound[domainOf[i]]
    /\ bound[domainOf[i]] \in registered
    \* A timed-out swap's provider has no init deadline of its own here.
    /\ bound[domainOf[i]] \notin pending
    /\ failedOn' = [failedOn EXCEPT ![i] = bound[domainOf[i]]]
    /\ deciding' = deciding \cup {i}
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by,
                    everBound, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

\* The decision: a build's failure then closes its scope.
FailDecide(i) ==
    /\ i \in deciding
    /\ deciding' = deciding \ {i}
    /\ phase' = IF phase[i] = "building" THEN [phase EXCEPT ![i] = "closed"] ELSE phase
    /\ ShutFailed(i, bound[domainOf[i]])
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, userOwned, everBound, failedOn, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

---------------------------------------------------------------------------
\* Closing.

\* A non-owner's shutdown or scope close: its own state only.  The slot keeps its provider, which the API's owner tears
\* down with the API.
CloseInstance(i) ==
    /\ phase[i] = "open"
    /\ owner # i
    /\ i \notin swapping
    /\ i \notin deciding
    /\ phase' = [phase EXCEPT ![i] = "closed"]
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED r1Vars

\* What tearing the API down does, by its owner, an instance or the registry: every instance on the API retires
\* (ApiInstances.retireSiblings, retireAll), a build in flight included, then the API shuts every registered provider
\* down, once each (the SDK's shutdown), and the API is gone.  The SDK shuts down the providers its slots hold: one a
\* failed registry build's retry replaced is no longer the SDK's, and is left running unless released: the registry's
\* close releases it (`leftBehind`), as the retry's interrupted build releases nothing.  If that retry's initialize()
\* then returns, its task, which outlives the API's shutdown on the SDK's executor, shuts the provider down too
\* (shutDownOld); the wrapper absorbs the second call.
RetireAll == phase' = [i \in Instances |-> IF Live(i) THEN "closed" ELSE phase[i]]

\* The providers the API's shutdown ends.  One waiting on a timed-out swap's initialize() counts too: the model takes
\* that call's success.  So does one whose shutdown the SDK has queued (`queued`): its executor runs that task as the
\* API shuts down (Round 1).
ApiShuts == {p \in registered : SlotsOf(p) # {} \/ Waiting(p) \/ p \in queued}

\* The API's shutdown, and `rel`, the providers the library shuts down with it: the owner's orphans, the registry's
\* left-behind wrappers.  A wrapper the SDK's shutdown reaches too absorbs the second call, so each counts once.
\* Counted once on purpose, the SDK's intended behaviour: a swap's shutDownOld still queued on the SDK's executor
\* when the API shuts down finds the replaced registration unregistered (ProviderRepository's prepareShutdown clears
\* the domain slots) and shuts its provider down again, which a provider the user bound sees as a second shutdown().
\* The replay lets the SDK's queued work run before a close, so it compares the library, not that race.
ShutApi(rel) ==
    /\ apiOpen' = FALSE
    /\ bound' = [d \in Domains |-> None]
    /\ registered' = {}
    /\ userOwned' = {}
    /\ shuts' = [p \in Providers |-> shuts[p] + (IF p \in ApiShuts \cup rel THEN 1 ELSE 0)]
    /\ by' = [p \in Providers |-> IF p \in rel THEN "library" ELSE IF p \in ApiShuts THEN "sdk" ELSE by[p]]
    /\ queued' = {}

\* The owner's shutdown or scope close: the others retire first, then its own teardown takes the API down, and then
\* settles its orphan list (OrphanedProviders.resolveAll): each orphan still running is shut down, as no slot holds it
\* any more. Last it releases each wrapper a non-owner's timed-out swap left behind that is still running
\* (ApiInstances.releaseLeftBehind): one whose replacement failed, which nothing else reaches.
\* `explicit`: the owner's own shutdown(), with its scope still open.  The SDK resets the API for reuse
\* (OpenFeatureAPI.shutdown), and the scope's finalizer runs the owner's teardown again when it closes
\* (FeatureFlagsFactories.scopeFinalizer has no already-shut-down check): the owner is `stale` (Round 1, S3).
OwnerClose(explicit) ==
    /\ apiOpen
    /\ owner # None
    /\ phase[owner] = "open"
    /\ swapping = {}
    /\ deciding = {}
    /\ lock = None
    /\ RetireAll
    /\ ShutApi({q \in orphans : q \in registered} \cup {q \in leftBehind : q \in registered /\ q \notin ApiShuts})
    /\ owner' = None
    /\ stale' = IF explicit THEN stale \cup {owner} ELSE stale
    /\ UNCHANGED << domainOf, lock, swapping, swaps, everBound, failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << viaRetry, staleTore >>

\* The registry's finalizer: it owns its API but is no instance (no instance owns it), so its close is the API's.
\* Its clients' scopes close before it, each a CloseInstance; it then retires every instance on the API
\* (ApiInstances.retireAll) and shuts the API down (boundedApiShutdown).  Each retirement takes the instance's swap
\* lock, so a swap in flight settles first.  After the API's shutdown it releases each wrapper a client's timed-out swap
\* left behind that is still running (ApiInstances.releaseLeftBehind): one whose replacement failed, which nothing else
\* reaches.
RegistryClose ==
    /\ apiOpen
    /\ owner = None
    /\ swapping = {}
    /\ deciding = {}
    /\ lock = None
    /\ RetireAll
    /\ ShutApi({q \in leftBehind : q \in registered /\ q \notin ApiShuts})
    /\ UNCHANGED << domainOf, owner, lock, swapping, swaps, everBound, failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << viaRetry, stale, staleTore >>

\* The API an owner's explicit shutdown tore down is built on again (Round 1, S3): OpenFeatureAPI.shutdown() resets it
\* with a new ProviderRepository, so a layer built on it later binds afresh.  The instances of the earlier API are
\* `gone`: they hold no domain.  ApiInstances keeps them (it never forgets an instance), so their slots stay visible
\* (Visible).  The SDK work of the earlier API is detached from the new repository: what it replaced or left behind is
\* forgotten, while a call it left running still runs, so the library still refuses to bind that provider unheld
\* (`pending`).  Only while a stale owner's scope is open: a reuse after every owner's scope closed changes nothing the
\* model checks.
ApiReuse ==
    /\ ~apiOpen
    /\ stale # {}
    /\ apiOpen' = TRUE
    /\ phase' = [i \in Instances |-> IF phase[i] = "absent" THEN "absent" ELSE "gone"]
    /\ builtOn' = [i \in Instances |-> None]
    /\ failedOn' = [i \in Instances |-> None]
    /\ replaced' = [p \in Providers |-> None]
    /\ viaRetry' = {}
    /\ orphans' = {}
    /\ leftBehind' = {}
    /\ swappedOff' = {}
    /\ UNCHANGED << domainOf, owner, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound, deciding,
                    prior, pending, abandoned, queued, stale, staleTore >>

\* The scope close of a stale owner (FeatureFlagsFactories.scopeFinalizer): it retires every instance on the API
\* (ApiInstances.retireSiblings), live ones built after its shutdown included, tears the API down again
\* (boundedApiShutdown) and releases what the API's instances left behind (releaseLeftBehind).  An owner of the reused
\* API is retired too, and is stale in turn: its own scope close is still to come.  Before any reuse it finds nothing to
\* tear down.  `staleTore` records a close that found the reused API in use.
StaleClose(i) ==
    /\ i \in stale
    /\ swapping = {}
    /\ deciding = {}
    /\ lock = None
    /\ staleTore' = (staleTore \/ (apiOpen /\ ((\E j \in Instances : Live(j)) \/ ApiShuts # {})))
    /\ stale' = (stale \ {i}) \cup (IF owner # None THEN {owner} ELSE {})
    /\ owner' = None
    /\ RetireAll
    /\ IF apiOpen
       THEN ShutApi({q \in leftBehind : q \in registered /\ q \notin ApiShuts})
       ELSE UNCHANGED << apiOpen, bound, registered, userOwned, shuts, by, queued >>
    /\ UNCHANGED << domainOf, lock, swapping, swaps, everBound, failedOn, deciding, prior, swappedOff, builtOn, replaced,
                    viaRetry >>
    /\ UNCHANGED timeoutVars

Next ==
    \/ \E i \in Instances, d \in Domains : Lookup(i, d)
    \/ \E i \in Instances, d \in Domains : Check(i, d)
    \/ \E i \in Instances, p \in Providers, own \in BOOLEAN : Create(i, p, own)
    \/ \E i \in Instances, p \in Providers : CreateRefused(i, p)
    \/ \E i \in Instances, defer \in BOOLEAN : Complete(i, defer)
    \/ \E i \in Instances : BuildFail(i)
    \/ \E i \in Instances, shut \in BOOLEAN : BuildTimeout(i, shut)
    \/ \E i \in Instances : Evict(i)
    \/ \E i \in Instances : ReleaseReplaced(i)
    \/ \E i \in Instances, p \in Providers : SwapStart(i, p)
    \/ \E i \in Instances, p \in Providers : SwapRefused(i, p)
    \/ \E i \in Instances, defer \in BOOLEAN : SwapDone(i, defer)
    \/ \E i \in Instances : SwapOldShut(i)
    \/ \E i \in Instances : SwapFailMark(i)
    \/ \E i \in Instances, defer \in BOOLEAN : SwapFail(i, defer)
    \/ \E i \in Instances : SwapTimeout(i)
    \/ \E p \in Providers, ok \in BOOLEAN, defer \in BOOLEAN : InitSettle(p, ok, defer)
    \/ \E p \in Providers : SdkShutOld(p)
    \/ \E d \in Domains, p \in Providers : UserBind(d, p)
    \/ \E i \in Instances : FailMark(i)
    \/ \E i \in Instances : FailDecide(i)
    \/ \E i \in Instances : CloseInstance(i)
    \/ \E explicit \in BOOLEAN : OwnerClose(explicit)
    \/ RegistryClose
    \/ ApiReuse
    \/ \E i \in Instances : StaleClose(i)

Spec == Init /\ [][Next]_vars

ProviderSymmetry == Permutations(Providers)

---------------------------------------------------------------------------
\* Properties.

\* At most one instance owns the API, and it is live until the API is gone.
OneOwner ==
    /\ Cardinality({i \in Instances : owner = i}) <= 1
    /\ owner # None => apiOpen /\ Live(owner)

\* No provider is shut down twice, and once the API is gone every provider that was bound was shut down exactly once,
\* but one of the user's the SDK let go when its replacement failed.
SharedShutDownOnce ==
    /\ \A p \in Providers : shuts[p] <= 1
    /\ ~apiOpen => \A p \in everBound \ abandoned : shuts[p] = 1

\* A registered provider is never shut down while the API is open: its state manager is the API's.
RegisteredNotShutDown ==
    apiOpen => \A p \in registered : shuts[p] = 0

\* A library shutdown never hits a provider the API has registered (a Foreign one): only the SDK shuts those down.
ForeignNeverShutByLibrary ==
    \A p \in Providers : by[p] = "library" => p \notin registered

\* The library never shuts down a provider the user registered, on any failure path.
UserProviderNeverShutByLibrary ==
    \A p \in userOwned : by[p] # "library"

\* A failure under one instance never takes the provider from a live sibling bound to it.
LiveSiblingKeepsProvider ==
    \A i \in Instances :
        Live(i) /\ bound[domainOf[i]] # None /\ failedOn[i] # bound[domainOf[i]] => by[bound[domainOf[i]]] # "library"

\* Failures do not each defer to the other: a wrapper whose every holder has failed on it and decided has been shut down.
\* Except one a swap that succeeded, or a registry retry with another provider, moved off: a sibling a failure deferred
\* to may swap away, or be retried on another provider, and then the failed instance's slot keeps the wrapper for the
\* API's owner, as a closed non-owner's does, or for the registry's retry of that domain and its close.  And except one a failed registry
\* build left in its slot: the registry keeps it running for a retry, unmarked, and its close shuts it down with the API.
FailedWrapperNotAbandoned ==
    \A p \in (registered \ userOwned) \ swappedOff :
        LET holders == {i \in Instances : phase[i] \in {"building", "open", "closed", "failed", "evicted"}
                                           /\ bound[domainOf[i]] = p}
        IN (holders # {} /\ \A j \in Instances : prior[j] # p)
           => \E i \in holders : failedOn[i] # p \/ i \in deciding \/ i \in swapping

\* Concurrent getClient calls on one domain yield one instance: at most one promise per domain, ever.
OneInstancePerDomain ==
    \A d \in Domains : Cardinality({i \in Instances : Holds(i, d)}) <= 1

\* Only a failed build's promise is evicted: a client a caller got keeps its promise, and a build still running too.
OnlyFailedBuildsEvicted ==
    [][\A i \in Instances : phase'[i] = "evicted" /\ phase[i] # "evicted" => phase[i] = "failed"]_vars

\* No binding starts a second initialize() of a provider whose call still runs: the SDK calls initialize() for a new
\* registration only, and a provider still initializing is never registered anew.
OneInitializeAtATime ==
    [][\A p \in pending : p \in registered' => p \in registered]_vars

\* Once the API is gone no instance serves: every one built on it, or building, was retired with it.
ClosedApiServesNone ==
    ~apiOpen => \A i \in Instances : ~Live(i)

\* A non-owner's close changes no sibling and no slot.
SiblingsUnaffected ==
    [][\A i \in Instances :
        CloseInstance(i) => /\ bound' = bound
                            /\ \A j \in Instances \ {i} : phase'[j] = phase[j]]_vars

\* The slot of a closed non-owner keeps its provider until the owner closes the API.
ClosedNonOwnerKeepsSlot ==
    \A i \in Instances : phase[i] = "closed" /\ apiOpen => bound[domainOf[i]] # None

\* Priority question 2 (Round 1, S3): only the API's owner tears it down.  An owner that already shut down, whose scope
\* close runs the teardown again, never tears down an API that is in use again: no instance built on it after the
\* shutdown is retired, and no provider bound to it since is shut down by that close.
StaleCloseSparesReusedApi == ~staleTore

=============================================================================
