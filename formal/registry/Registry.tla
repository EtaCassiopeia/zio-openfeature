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
(***************************************************************************)
EXTENDS Naturals, FiniteSets, TLC

CONSTANTS
    Instances,   \* the FeatureFlagsLive instances that may be built on the API
    Domains,     \* the SDK's slots, one of them Default
    Default,     \* the default slot: the registry's defaultClient, and the fallback provider's slot
    Providers,   \* the providers an instance may be built with or swapped to
    MaxSwaps,    \* how many swaps may start in one behaviour
    Branches,    \* which optional branches are on: "deferred" (the SDK runs a shutdown it decided later than the outcome
                 \* that decided it), "reuse" (an API an owner tore down is built on again) and "retryTimeout" (a
                 \* registry retry with another provider may time out)
    None

ASSUME ConstantsOK ==
    /\ Default \in Domains
    /\ None \notin Instances /\ None \notin Domains /\ None \notin Providers
    /\ IsFiniteSet(Instances) /\ IsFiniteSet(Domains) /\ IsFiniteSet(Providers)
    /\ MaxSwaps \in Nat
    /\ Branches \subseteq {"deferred", "reuse", "retryTimeout"}

\* "gone": an instance of an API an owner tore down, once that API is built on again (ApiReuse).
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
    queued,      \* providers whose shutdown the SDK decided when the provider replacing them initialized, and whose task
                 \* (shutDownOld) has not yet run on its executor: it shuts the provider down whatever holds it by then
    tearingDown, \* the owner has retired the other instances and has not yet shut the API down
                 \* (ApiInstances.whileTearingDown)
    stale        \* instances of an API that was torn down whose own shutdown or scope close may still come: its owner,
                 \* and those the owner retired, which may own the API as well

vars == << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
           failedOn, deciding, prior, swappedOff, builtOn, replaced, pending, orphans, leftBehind, abandoned,
           queued, tearingDown, stale >>
libVars == << phase, domainOf, owner, apiOpen, lock, swapping, swaps >>
timeoutVars == << pending, orphans, leftBehind, abandoned >>
branchVars == << queued, tearingDown, stale >>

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
    /\ tearingDown \in BOOLEAN
    /\ stale \subseteq Instances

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
    /\ tearingDown = FALSE
    /\ stale = {}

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

\* p's shutdown is queued behind the initialize() of the provider that replaced it (a retry with another provider still
\* building, or a timed-out swap's call still running), and no slot holds it: the same refusal (ShutdownQueued), as a
\* build's binding that replaces a provider claims it until its own initialize() returns (ProviderRegistration
\* .claimReplaced).
ReplacedUnheld(p) == replaced[p] # None /\ SlotsOf(p) = {}

\* Moving a slot off q now would queue a second shutdown of q's state manager behind the one queued already, or leave a
\* rollback to q to bind it again under a new one: a swap in flight is moving off q, or a provider that replaced q is
\* still initializing.  A swap, or a retry with another provider, off q is refused (runSwap, claimReplaced).
MovingOff(q) == q \in Providers /\ ((\E j \in swapping : prior[j] = q) \/ replaced[q] # None)

\* The SDK will shut p down, by a shutdown it queued behind the provider that replaced p or one it has decided and not
\* yet run, and no slot holds p: a binding of p now would give it a new state manager, which that shutdown would then
\* close while it serves.
QueuedUnheld(p) == (replaced[p] # None \/ p \in queued) /\ SlotsOf(p) = {}

\* Instance j is d's: it has a promise for d in the registry's map, or is a layer built on d of the API now in use.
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
    /\ UNCHANGED branchVars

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
    \* An owner tearing the API down refuses the build (CreateRefused).
    /\ ~tearingDown
    \* A provider whose initialize() a timed-out swap or build left running: refused when no slot holds it
    \* (CreateRefused), and a binding that shares that call is outside the model (README), as is one waiting on it.
    /\ p \notin pending /\ ~Waiting(p)
    /\ ~SwappedOffUnheld(p) /\ ~ReplacedUnheld(p)
    \* One whose shutdown the SDK has decided and not yet run is refused too (ManagedProvider.oweSdkShutDown).
    /\ p \notin queued
    /\ lock' = None
    /\ \/ bound[d] \in {None, p}
       \/ /\ \E j \in Instances : domainOf[j] = d /\ phase[j] = "evicted"
          /\ \A j \in Instances \ {i} : domainOf[j] = d => phase[j] \in {"evicted", "gone"}
          /\ bound[d] \notin userOwned
          /\ ~MovingOff(bound[d])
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
    /\ leftBehind' = IF bound[d] \notin {None, p} THEN leftBehind \cup {bound[d]} ELSE leftBehind
    /\ UNCHANGED << domainOf, apiOpen, swapping, swaps, userOwned, failedOn, deciding, prior >>
    /\ UNCHANGED << pending, orphans, abandoned >>
    /\ UNCHANGED branchVars

\* A build on a provider whose initialize() a timed-out swap or build left running, held by no slot: the SDK would give
\* it a new registration and call initialize() again alongside the running one, so the binding is refused, under the
\* API's lock, before anything is bound (ProviderRegistration.refuseUnheld: StillInitializing).  The build fails with
\* nothing bound; a registry evicts its promise (Evict), and the next getClient retries.  So is a build on a provider a
\* swap in flight is moving off, or a retry still building replaced, held by no slot (SwappedOffUnheld, ReplacedUnheld:
\* ShutdownQueued), and one whose shutdown the SDK has decided and not yet run (`queued`: ShutdownQueued); and a retry
\* with another provider off one a swap in flight, or another retry, is moving off (MovingOff: ShutdownQueued).  While
\* an owner tears the API down, every build is refused (ApiInstances.refusedWhileTornDown).
CreateRefused(i, p) ==
    LET d == domainOf[i] IN
    /\ phase[i] = "checking"
    /\ lock = i
    /\ \/ tearingDown
       \/ /\ p \in pending \/ (\E j \in swapping : prior[j] = p) \/ replaced[p] # None \/ p \in queued
          /\ SlotsOf(p) = {}
       \/ /\ bound[d] \notin {None, p}
          /\ \E j \in Instances : domainOf[j] = d /\ phase[j] = "evicted"
          /\ \A j \in Instances \ {i} : domainOf[j] = d => phase[j] \in {"evicted", "gone"}
          /\ bound[d] \notin userOwned
          /\ MovingOff(bound[d])
    /\ lock' = None
    /\ phase' = [phase EXCEPT ![i] = "failed"]
    /\ UNCHANGED << domainOf, owner, apiOpen, swapping, swaps, bound, registered, userOwned, shuts, by, everBound, failedOn,
                    deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED branchVars

\* The build ends and the promise is completed under the semaphore (taken and released in this step); the instance is
\* open.  Its provider initialized, so the SDK shuts down each provider it replaced in the slot that no slot holds any
\* more (shutDownOld).  With `defer` that task has not run yet when the build sees its provider ready: each such
\* provider is `queued`, and SdkShutOld shuts it down.
Complete(i, defer) ==
    LET p == bound[domainOf[i]]
        old == {q \in Providers : replaced[q] = p /\ p # None}
        ends == {q \in old : SlotsOf(q) = {} /\ q \in registered}
        shut == IF defer THEN {} ELSE ends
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
    /\ queued' = IF defer THEN queued \cup ends ELSE queued
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, everBound, failedOn, deciding, prior, swappedOff,
                    builtOn >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << tearingDown, stale >>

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
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
                    failedOn, deciding, prior, swappedOff, builtOn >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED branchVars

\* The failed build's promise is removed under the semaphore (runBuild's lock.withPermit(remove *> promise.fail)): the
\* domain has no instance, and the next getClient builds another.
Evict(i) ==
    /\ phase[i] = "failed"
    /\ lock = None
    /\ phase' = [phase EXCEPT ![i] = "evicted"]
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED branchVars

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

\* The release of a provider a registry retry replaced decides as a failed build does, and only once no slot holds the
\* provider: another domain, or the default client, may still keep it for its own retry (the SDK's shutDownOld rule).
ReleaseShuts(i, p) == LibraryShuts(i, p) /\ SlotsOf(p) = {}

ReleaseFailed(i, p) ==
    IF p \in registered /\ ReleaseShuts(i, p)
    THEN /\ shuts' = [shuts EXCEPT ![p] = @ + 1]
         /\ by' = [by EXCEPT ![p] = "library"]
         /\ registered' = registered \ {p}
    ELSE UNCHANGED << shuts, by, registered >>

\* A retry with another provider failed as well: the domain's previous failed client releases the provider its build
\* bound, which the retry replaced (FeatureFlagRegistry.releaseReplacedFailure, the previous client's
\* shutDownFailedBuild), deciding as a failed build does, and only once no slot holds q (ReleaseShuts).  Before the
\* retry's BuildFail; or after a deadline or failure under the retry closed it (FailDecide), which its failed wait for
\* readiness then follows; or after the retry timed out (BuildTimeout), whose call still runs, so the SDK's shutdown of q
\* stays queued behind it whatever the library does (`replaced` kept).  Once: the registry forgets the domain's previous
\* failure (lastFailed).  The model drops q from `leftBehind` to say so.  The code keeps the wrapper on that list, and
\* the close skips one no longer running (releaseLeftBehind), which ShutApi's `registered` says here.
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
    /\ ReleaseFailed(i, q)
    /\ replaced' = IF replaced[q] \in pending THEN replaced ELSE [replaced EXCEPT ![q] = None]
    /\ leftBehind' = leftBehind \ {q}
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, userOwned, everBound, failedOn, deciding,
                    prior, swappedOff, builtOn >>
    /\ UNCHANGED << pending, orphans, abandoned >>
    /\ UNCHANGED branchVars

\* A registry build's provider is still initializing at the init timeout: the async build's watchdog marks the client
\* Fatal and shuts the provider down as a failure does (`shut`, LibraryShuts), or the wait for readiness runs out
\* first and shuts nothing; either way the build fails, its provider left in its slot, and the call keeps running
\* (`pending`) until InitSettle.  A retry with another provider then replaces it in the slot, and no slot holds it while
\* its call still runs.  Only the library's wrapper, held by this build's slot alone.  The build may itself be a retry
\* with another provider: the one it replaced then waits on this call (`replaced`), claimed until the call returns
\* (ProviderRegistration.claimReplaced), and the SDK shuts it down if the call succeeds (InitSettle).
BuildTimeout(i, shut) ==
    LET p == builtOn[i] IN
    /\ phase[i] = "building"
    /\ owner # i
    /\ failedOn[i] = None
    /\ i \notin deciding
    /\ p \notin pending
    /\ p \notin userOwned
    /\ SlotsOf(p) = {domainOf[i]}
    /\ "retryTimeout" \in Branches \/ ~\E q \in Providers : replaced[q] = p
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
    /\ UNCHANGED branchVars

\* A swap at the registry grain.  The SDK binds the new provider before its initialize() runs, so a sibling may reuse its
\* registration from then on.  A swap is refused when a sibling's initialize() of p has started by the time it binds; one
\* whose SDK task the sibling's task overtakes still shares that call, and then the SDK may shut the provider it replaces
\* down before the swap's outcome (SwapOldShut).
\* The SDK queues the shutdown of the provider a swap moves off at the binding, keyed by its state manager, and runs it
\* once the swap's provider initializes (ProviderRepository.shutDownOld, isStateManagerRegistered).  So the swap claims
\* that provider (ApiInstances.claimSwapOff), and a swap off one another swap in flight is moving off, or one a
\* timed-out swap's pending initialize() replaced, is refused before anything changes (runSwap: ShutdownQueued): it would
\* queue a second shutdown under that same manager, or leave a rollback binding it again under a new one to be shut
\* down while it serves.  A swap to a provider another swap is moving off, held by no slot, is refused the same way, and
\* so is one to a provider whose shutdown the SDK has decided and not yet run (`queued`), until that shutdown has run.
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
    \* that call settles (refuseSwap); a swap off one is outside the model (README).
    /\ p \notin pending /\ ~Waiting(p)
    /\ ~SwappedOffUnheld(p) /\ ~ReplacedUnheld(p)
    /\ p \notin queued
    /\ bound[d] \notin pending
    /\ ~MovingOff(bound[d])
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
    /\ UNCHANGED branchVars

\* A swap the claim refuses (SwapStart's comment): nothing changes, and the caller gets ShutdownQueued.  The guards
\* SwapStart shares with it hold, and one of its claim guards does not.
SwapRefused(i, p) ==
    LET d == domainOf[i] IN
    /\ apiOpen
    /\ phase[i] = "open"
    /\ swaps < MaxSwaps
    /\ i \notin swapping
    /\ p # bound[d]
    /\ i \notin deciding
    /\ p \in userOwned => bound[Default] = p \/ Visible(p)
    /\ p \notin pending /\ ~Waiting(p)
    /\ bound[d] \notin pending
    /\ \/ SwappedOffUnheld(p)
       \/ ReplacedUnheld(p)
       \/ p \in queued
       \/ MovingOff(bound[d])
    /\ UNCHANGED vars

\* It initialized: the SDK shuts the old provider down only when no slot holds it any more (shutDownOld's guard); one
\* another slot still holds keeps its state manager.  With `defer` the swap saw its provider ready and returned before
\* the SDK's task ran that shutdown: the old provider keeps its registration, `queued`, until SdkShutOld.
SwapDone(i, defer) ==
    LET d == domainOf[i]
        old == prior[i]
        \* A wrapper the library already shut down (a failed build's, a deadline's) absorbs this call: not `registered`.
        ends == SlotsOf(old) = {} /\ old \in registered
        shut == IF ends /\ ~defer THEN {old} ELSE {}
    IN
    /\ i \in swapping
    /\ failedOn[i] # bound[d]
    /\ swapping' = swapping \ {i}
    /\ prior' = [prior EXCEPT ![i] = None]
    /\ registered' = registered \ shut
    /\ userOwned' = userOwned \ shut
    /\ shuts' = [q \in Providers |-> IF q \in shut THEN shuts[q] + 1 ELSE shuts[q]]
    /\ by' = [q \in Providers |-> IF q \in shut THEN "sdk" ELSE by[q]]
    /\ queued' = IF ends /\ defer THEN queued \cup {old} ELSE queued
    /\ failedOn' = [failedOn EXCEPT ![i] = None]
    /\ swappedOff' = swappedOff \cup {old}
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swaps, bound, everBound, deciding, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << tearingDown, stale >>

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
    /\ UNCHANGED branchVars

\* The new provider failed to initialize: the instance counts as failed on it for its siblings from here on.
SwapFailMark(i) ==
    /\ i \in swapping
    /\ failedOn[i] # bound[domainOf[i]]
    /\ failedOn' = [failedOn EXCEPT ![i] = bound[domainOf[i]]]
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
                    deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED branchVars

\* The rollback registers the old provider again, which its slot held until the swap.  The SDK shuts the failed provider
\* down when no slot holds it any more.  When another slot does the SDK leaves it, and the library decides.
\* The SDK's is the rollback binding's shutDownOld, run once the old provider is ready again: with `defer` it has not run
\* yet when the rollback returns, and the failed provider is `queued`.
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
    \* One the SDK is about to shut down is not bound again (RollbackRefused).
    /\ old \notin queued
    /\ swapping' = swapping \ {i}
    /\ prior' = [prior EXCEPT ![i] = None]
    /\ bound' = [bound EXCEPT ![d] = old]
    /\ registered' = (registered \ (IF shut THEN {p} ELSE {})) \cup {old}
    /\ userOwned' = userOwned \ (IF others = {} /\ ~later THEN {p} ELSE {})
    \* The old provider's registration is new when the library shut it down earlier, as Register has it.
    /\ shuts' = [q \in Providers |-> IF q = p /\ shut THEN shuts[q] + 1
                                     ELSE IF q = old /\ old \notin registered THEN 0 ELSE shuts[q]]
    /\ by' = [q \in Providers |-> IF q = p /\ shut THEN (IF others = {} THEN "sdk" ELSE "library")
                                  ELSE IF q = old /\ old \notin registered THEN "none" ELSE by[q]]
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swaps, everBound, failedOn, deciding, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ queued' = IF later THEN queued \cup {p} ELSE queued
    /\ UNCHANGED << tearingDown, stale >>

\* The rollback is refused before it binds: a sibling whose swap to the old provider failed as well rolled back off it,
\* and the SDK has decided its shutdown and not yet run it, with no slot holding it
\* (ProviderRegistration.refuseSwappedOff, FeatureFlagsLive.rollBack: ShutdownQueued).  The slot keeps the failed
\* provider, installed again and no longer marked as failed, and the old one is left to the SDK's shutdown; an instance
\* that does not own the API leaves it to the owner's close too (releasePrevious).  The library marks its own wrapper
\* only: a provider the user registered would be bound again (README).
RollbackRefused(i) ==
    LET old == prior[i] IN
    /\ i \in swapping
    /\ failedOn[i] = bound[domainOf[i]]
    /\ old \in queued
    /\ old \notin userOwned
    /\ swapping' = swapping \ {i}
    /\ prior' = [prior EXCEPT ![i] = None]
    /\ failedOn' = [failedOn EXCEPT ![i] = None]
    /\ swappedOff' = swappedOff \cup {old}
    /\ leftBehind' = IF owner # i THEN leftBehind \cup {old} ELSE leftBehind
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swaps, bound, registered, userOwned, shuts, by, everBound,
                    deciding, builtOn, replaced >>
    /\ UNCHANGED << pending, orphans, abandoned >>
    /\ UNCHANGED branchVars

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
    /\ orphans' = IF owner = i /\ ~HeldVisibly(q) THEN orphans \cup {q} ELSE orphans
    /\ leftBehind' = IF owner # i /\ q \notin userOwned THEN leftBehind \cup {q} ELSE leftBehind
    \* It moved off q, as a swap that succeeded does: a slot that still holds q keeps it for the API's shutdown.
    /\ swappedOff' = swappedOff \cup {q}
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swaps, bound, registered, userOwned, shuts, by, everBound,
                    failedOn, deciding, builtOn, abandoned >>
    /\ UNCHANGED branchVars

\* The initialize() of p, a timed-out swap's provider, settles (ok: it returned). On success the SDK shuts down each
\* provider waiting on it that no slot holds (shutDownOld); the orphan list leaves one the SDK skipped because a slot
\* the library can see holds it. On failure the SDK shuts nothing down, and the orphan list shuts each of its orphans
\* down, unless a slot the library can see holds one by now.
\* A provider the user registered that nothing holds any more is the user's (`abandoned`); a non-owner's wrapper waits
\* for the close of the API's owner (`leftBehind`).
\* With `defer` (a success only) the call returned before the SDK's task ran those shutdowns: the providers are `queued`
\* instead, and SdkShutOld shuts each down.
InitSettle(p, ok, defer) ==
    LET waiting == {q \in Providers : replaced[q] = p}
        ends == IF ok THEN {q \in waiting : SlotsOf(q) = {} /\ q \in registered} ELSE {}
        sdk == IF defer THEN {} ELSE ends
        lib == IF ok THEN {q \in waiting \cap orphans : q \notin userOwned /\ q \notin ends /\ q \in registered /\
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
    /\ orphans' = orphans \ waiting
    /\ abandoned' = abandoned \cup ab
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, everBound, failedOn, deciding, prior,
                    swappedOff, builtOn, leftBehind >>
    /\ queued' = IF defer THEN queued \cup ends ELSE queued
    /\ UNCHANGED << tearingDown, stale >>

\* The SDK's task runs a shutDownOld it decided earlier: the provider's old state manager is registered in no slot, so
\* the SDK shuts the provider down whatever slot holds it by now.  A slot that did would have bound it after the
\* decision, under a new state manager, and would keep serving a provider that is shut down; the library refuses that
\* binding of its own wrapper (SwapStart, Create), so none does (QueuedNotServed).  One the user registered carries no
\* mark to refuse it by: binding it then is outside the model (README).  A wrapper the library shut down meanwhile absorbs the
\* call.  The API's shutdown runs what is still queued (ShutApi).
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
    /\ UNCHANGED << tearingDown, stale >>

---------------------------------------------------------------------------
\* The user binds a provider of their own directly with the API, and the SDK holds it: an instance built on it later
\* holds it as Bound.Foreign.  Or binds again one of theirs that only a timed-out swap's pending initialize() holds, in
\* a slot the library can see: an orphan list then leaves it to that slot.  That binding gets a new state manager, so
\* if that call then returns the SDK's queued shutdown closes the provider under it, which InitSettle does not follow:
\* unsupported (docs/providers.md), and Generate.tla keeps it out.  An environment assumption: the user does not bind
\* one a swap in flight is moving off, held by no slot, which the same queued shutdown would close, nor one whose shutdown
\* the SDK has decided and not yet run.
UserBind(d, p) ==
    /\ apiOpen
    /\ bound[d] = None
    /\ \/ p \notin everBound
       \/ p \in userOwned /\ SlotsOf(p) = {} /\ (d = Default \/ \E j \in Instances : domainOf[j] = d)
    /\ ~SwappedOffUnheld(p)
    /\ p \notin queued
    /\ bound' = [bound EXCEPT ![d] = p]
    /\ registered' = registered \cup {p}
    /\ userOwned' = userOwned \cup {p}
    /\ everBound' = everBound \cup {p}
    /\ Register(p)
    /\ UNCHANGED << libVars, failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED branchVars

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
    /\ UNCHANGED branchVars

\* The decision: a build's failure then closes its scope.
FailDecide(i) ==
    /\ i \in deciding
    /\ deciding' = deciding \ {i}
    /\ phase' = IF phase[i] = "building" THEN [phase EXCEPT ![i] = "closed"] ELSE phase
    /\ ShutFailed(i, bound[domainOf[i]])
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, userOwned, everBound, failedOn, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED branchVars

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
    /\ UNCHANGED branchVars

\* What tearing the API down does, by its owner, an instance or the registry: every instance on the API retires
\* (ApiInstances.retireSiblings, retireAll), a build in flight included, then the API shuts every registered provider
\* down, once each (the SDK's shutdown), and the API is gone.  The SDK shuts down the providers its slots hold: one a
\* failed registry build's retry replaced is no longer the SDK's, and is left running unless released: the registry's
\* close releases it (`leftBehind`), as the retry's interrupted build releases nothing.  If that retry's initialize()
\* then returns, its task, which outlives the API's shutdown on the SDK's executor, shuts the provider down too
\* (shutDownOld); the wrapper absorbs the second call.
RetireAll == phase' = [i \in Instances |-> IF Live(i) THEN "closed" ELSE phase[i]]

\* The providers the API's shutdown ends.  One waiting on a timed-out swap's initialize() counts too: the model takes
\* that call's success.  So does one whose shutdown the SDK has decided and not yet run: its executor still runs it.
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

\* The owner's shutdown or scope close, first half: every other instance on the API retires (ApiInstances
\* .retireSiblings), a build in flight included, and builds are refused until the API is down
\* (ApiInstances.whileTearingDown).  Each retirement takes that instance's swap lock, so its swap settles first; the
\* owner's own swap may still run, and a new one start, before the second half.
OwnerRetire ==
    /\ apiOpen
    /\ owner # None
    /\ phase[owner] = "open"
    /\ ~tearingDown
    /\ swapping \subseteq {owner}
    /\ deciding \subseteq {owner}
    /\ lock = None
    /\ phase' = [i \in Instances |-> IF Live(i) /\ i # owner THEN "closed" ELSE phase[i]]
    /\ tearingDown' = TRUE
    \* The instances it retires may own the API too: `owner` is the one that tears it down.
    /\ stale' = stale \cup {i \in Instances : Live(i) /\ i # owner}
    /\ UNCHANGED << domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED queued

\* The second half: the owner's own teardown takes the API down, and then settles its orphan list
\* (OrphanedProviders.resolveAll): each orphan still running is shut down, as no slot holds it any more.  Last it
\* releases each wrapper a non-owner's timed-out swap left behind that is still running
\* (ApiInstances.releaseLeftBehind): one whose replacement failed, which nothing else reaches.  It retires itself only:
\* the code works from the instances the first half found.  The owner is `stale`: after a shutdown its scope close is
\* still to come, and after a scope close a shutdown may.
OwnerClose ==
    /\ apiOpen
    /\ owner # None
    /\ tearingDown
    /\ phase[owner] = "open"
    /\ owner \notin swapping
    /\ owner \notin deciding
    /\ lock = None
    /\ phase' = [phase EXCEPT ![owner] = "closed"]
    /\ ShutApi({q \in orphans : q \in registered} \cup {q \in leftBehind : q \in registered /\ q \notin ApiShuts})
    /\ owner' = None
    /\ tearingDown' = FALSE
    /\ stale' = stale \cup {owner}
    /\ UNCHANGED << domainOf, lock, swapping, swaps, everBound, failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars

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
    /\ UNCHANGED << tearingDown, stale >>

\* The API an owner tore down is built on again: OpenFeatureAPI.shutdown() resets it with a new ProviderRepository, so a
\* layer built on it later binds afresh.  The instances of the earlier API are `gone`: they hold no domain.
\* ApiInstances never forgets an instance, so their slots stay visible (Visible).  The SDK work of the earlier API is
\* detached from the new repository: what it replaced or left behind is forgotten, while a call it left running still
\* runs, so the library still refuses to bind that provider unheld (`pending`).  Only while a stale instance's close is
\* still to come: a reuse after every one of them changes nothing the model checks.
ApiReuse ==
    /\ "reuse" \in Branches
    /\ ~apiOpen
    /\ stale # {}
    /\ apiOpen' = TRUE
    /\ phase' = [i \in Instances |-> IF phase[i] = "absent" THEN "absent" ELSE "gone"]
    /\ builtOn' = [i \in Instances |-> None]
    /\ failedOn' = [i \in Instances |-> None]
    /\ replaced' = [p \in Providers |-> None]
    /\ orphans' = {}
    /\ leftBehind' = {}
    /\ swappedOff' = {}
    /\ UNCHANGED << domainOf, owner, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound, deciding,
                    prior, pending, abandoned, queued, tearingDown, stale >>

\* The scope close, or a later shutdown, of an instance whose API was torn down, by itself or by another owner: it
\* touches nothing on the API, which may be in use again.  An API is torn down once for every instance on it
\* (ApiInstances.markTornDown, read as FeatureFlagsLive.apiTornDown).
StaleClose(i) ==
    /\ i \in stale
    /\ stale' = stale \ {i}
    /\ UNCHANGED << phase, domainOf, owner, apiOpen, lock, swapping, swaps, bound, registered, userOwned, shuts, by, everBound,
                    failedOn, deciding, prior, swappedOff, builtOn, replaced >>
    /\ UNCHANGED timeoutVars
    /\ UNCHANGED << queued, tearingDown >>

\* The values an outcome's `defer` takes.
Defers == IF "deferred" \in Branches THEN BOOLEAN ELSE {FALSE}

Next ==
    \/ \E i \in Instances, d \in Domains : Lookup(i, d)
    \/ \E i \in Instances, d \in Domains : Check(i, d)
    \/ \E i \in Instances, p \in Providers, own \in BOOLEAN : Create(i, p, own)
    \/ \E i \in Instances, p \in Providers : CreateRefused(i, p)
    \/ \E i \in Instances, defer \in Defers : Complete(i, defer)
    \/ \E i \in Instances : BuildFail(i)
    \/ \E i \in Instances, shut \in BOOLEAN : BuildTimeout(i, shut)
    \/ \E i \in Instances : Evict(i)
    \/ \E i \in Instances : ReleaseReplaced(i)
    \/ \E i \in Instances, p \in Providers : SwapStart(i, p)
    \/ \E i \in Instances, p \in Providers : SwapRefused(i, p)
    \/ \E i \in Instances, defer \in Defers : SwapDone(i, defer)
    \/ \E i \in Instances : SwapOldShut(i)
    \/ \E i \in Instances : SwapFailMark(i)
    \/ \E i \in Instances, defer \in Defers : SwapFail(i, defer)
    \/ \E i \in Instances : RollbackRefused(i)
    \/ \E i \in Instances : SwapTimeout(i)
    \/ \E p \in Providers, ok \in BOOLEAN, defer \in Defers : InitSettle(p, ok, defer)
    \/ \E p \in Providers : SdkShutOld(p)
    \/ \E d \in Domains, p \in Providers : UserBind(d, p)
    \/ \E i \in Instances : FailMark(i)
    \/ \E i \in Instances : FailDecide(i)
    \/ \E i \in Instances : CloseInstance(i)
    \/ OwnerRetire
    \/ OwnerClose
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

\* No swap in flight moves off a provider whose shutdown is queued behind another registration's initialize(): Complete
\* and InitSettle shut such a provider down by whether a slot holds it, which matches the SDK's test of its state
\* manager only while nothing has bound it again under a new one, and a failed swap's rollback would.
SwapOffNotQueued ==
    \A i \in swapping : prior[i] # None => replaced[prior[i]] = None

\* A provider the SDK or the library releases because another replaced it in its slot is never one a slot still holds.
ReplacedReleaseSparesSlotted ==
    [][\A p \in Providers :
        (replaced[p] # None /\ replaced'[p] = None /\ SlotsOf(p) # {} /\ p \in registered) => p \in registered']_vars

\* A provider the SDK will still shut down is held by no slot: a slot that held it would serve one about to be closed.
QueuedNotServed ==
    \A q \in queued : SlotsOf(q) = {}

\* Each path that binds a provider refuses one the SDK will still shut down that no slot holds: a build,
BuildNeverBindsQueuedUnheld ==
    [][\A i \in Instances, p \in Providers, own \in BOOLEAN : Create(i, p, own) => ~QueuedUnheld(p)]_vars

\* ... a swap,
SwapNeverBindsQueuedUnheld ==
    [][\A i \in Instances, p \in Providers : SwapStart(i, p) => ~QueuedUnheld(p)]_vars

\* ... and a failed swap's rollback, whose provider the swap claimed when it moved off it.
RollbackNeverBindsQueuedUnheld ==
    [][\A i \in Instances : (\E defer \in Defers : SwapFail(i, defer)) => ~QueuedUnheld(prior[i])]_vars

\* An API is torn down once for all the instances on it: a later close of one of them changes nothing on the API, which
\* a layer built since may be using.
StaleCloseSparesReusedApi ==
    [][\A i \in Instances :
        StaleClose(i) => /\ phase' = phase
                         /\ apiOpen' = apiOpen
                         /\ bound' = bound
                         /\ shuts' = shuts]_vars

\* A non-owner's close changes no sibling and no slot.
SiblingsUnaffected ==
    [][\A i \in Instances :
        CloseInstance(i) => /\ bound' = bound
                            /\ \A j \in Instances \ {i} : phase'[j] = phase[j]]_vars

\* The slot of a closed non-owner keeps its provider until the owner closes the API.
ClosedNonOwnerKeepsSlot ==
    \A i \in Instances : phase[i] = "closed" /\ apiOpen => bound[domainOf[i]] # None

=============================================================================
