------------------------------ MODULE Generate ------------------------------
(***************************************************************************)
(* Random behaviours of Registry for a replay through the real code.       *)
(* GNext is Next with every disjunct labelled by the ghost `act`,          *)
(* restricted to what one replay can drive:                                *)
(*                                                                         *)
(*  - Topology: a behaviour is either one FeatureFlagRegistry ("registry": *)
(*    its API is private, so no owner, no user binding, no owner close) or *)
(*    layers built on one shared API ("shared": no registry promise map,   *)
(*    so no lookup, failed build, eviction, release or registry close).    *)
(*  - The registry builds its default slot from the provider it was        *)
(*    constructed with (FeatureFlagRegistry.defaultClient): there, Create  *)
(*    on Default takes DefaultProvider only.                               *)
(*  - FailMark only under a build of the shared topology: the init         *)
(*    deadline of an open instance needs a provider that never became      *)
(*    ready, which this model does not track.                              *)
(*  - One initialize() call per provider at a time (`inFlight`): no build  *)
(*    or swap binds a provider whose call is in flight, and only a call    *)
(*    the instance started can fail or time out under it.  A binding of a  *)
(*    provider already `ready`, or of one another slot binds (the SDK      *)
(*    reuses that registration, whatever its state), starts no call, so it *)
(*    cannot fail; a registry retry on the slot that holds its failed      *)
(*    provider initializes that provider again (StartsCall).               *)
(*  - No build or swap binds a provider another slot holds whose shutdown *)
(*    the library's wrapper absorbed (BindOk): the SDK reuses that         *)
(*    registration, which `registered` abstracts (README).  No build binds *)
(*    one another slot holds that is not ready, but a registry retry on    *)
(*    the slot holding its failed provider: the build reads that           *)
(*    registration's ERROR.  Nor one a retry's binding replaced while that *)
(*    retry builds: held by no slot, the library refuses it               *)
(*    (ReplacedUnheld); held by one, the replay does not drive it.         *)
(*  - A build refused (CreateRefused) only of a pending provider, or as a  *)
(*    retry with another provider off one a swap in flight is moving off,  *)
(*    while that swap waits on its call or its rollback (MovingOff): not   *)
(*    of a provider a swap is moving off, held by no slot.                 *)
(*    Nor a build that starts a call on one (a registry retry on the slot  *)
(*    still holding it): the code's rollback then skips a provider whose   *)
(*    initialize() is in flight, the lifecycle model's SwapFailNoRollback. *)
(*    Nor a rollback to a provider another binding's call is initializing  *)
(*    (SwapFail), which the code skips for the same reason.                *)
(*  - A registry retry on a provider already ready completes at once: the  *)
(*    SDK starts no initialize(), and shuts the provider it replaced down  *)
(*    in the binding (Complete is held next).                              *)
(*  - No swap times out unless AllowTimeouts: the replay cannot fire a     *)
(*    swap's deadline yet, and without a timeout no initialize() is left   *)
(*    to settle late (InitSettle).                                         *)
(*  - A registry build times out only through the async build's watchdog,  *)
(*    which the replay fires, and so always shutting the provider down     *)
(*    (`shut`): the other wait, for readiness, polls the live clock.  The  *)
(*    provider a timed-out retry replaced is released as that build ends,  *)
(*    and the build is evicted next.                                       *)
(*  - Steps the code takes in one go, with no probe point between them,    *)
(*    stay adjacent (`then`): a failed registry build is evicted next, and *)
(*    a swap whose provider another slot shares, already initialized, is   *)
(*    followed by the SDK's shutdown of the provider it replaced when no    *)
(*    slot holds that one (SwapOldShut, which the SDK runs in the binding); *)
(*    a release of the provider a retry replaced is followed by that       *)
(*    retry's failed build (releaseReplacedFailure runs inside it).  So a  *)
(*    build fails only with the semaphore free, for its eviction to take   *)
(*    it next, and a release is taken only when the retry's failure can    *)
(*    follow it.  ThenEnabled checks the step held to is always enabled.   *)
(*  - An owner's teardown stays in one piece: its API shutdown            *)
(*    (OwnerClose) follows its retirement of the others (OwnerRetire) at  *)
(*    once, and it starts with no swap or decision in flight, the owner's *)
(*    own included, which that shutdown would wait for.                    *)
(*  - A late shutdown by the SDK (SdkShutOld, RollbackRefused: Deferred)  *)
(*    is left out: the replay would have to park the SDK's thread for it.  *)
(*  - An API is built on again (ApiReuse) only with no initialize() left   *)
(*    to settle and an instance left to build.  For that, an owner may     *)
(*    also retire the others before CloseFrom, once nothing is in flight   *)
(*    and no close of an earlier retirement is still to come.              *)
(*  - A Check takes the semaphore only when a Create can follow it, and   *)
(*    its Create follows at once, so nothing between them can take away   *)
(*    the provider it builds on (the registry's default slot builds on    *)
(*    DefaultProvider only, which a swap may have in flight).             *)
(*    LockProgresses and ThenEnabled check that the semaphore is always   *)
(*    released by the next step.                                          *)
(*  - The same Lookup, or SwapRefused, twice in a row would change no     *)
(*    variable: a stutter,                                                 *)
(*    which TLC drops, leaving the behaviour short.  It is not taken.      *)
(*  - Closes are held back to the levels from CloseFrom on; once nothing   *)
(*    can happen, `Done` repeats, counting, so every behaviour reaches     *)
(*    Depth: TLC takes no stuttering step.                                 *)
(*                                                                         *)
(* Restricting only removes choices: every behaviour is one of Registry.   *)
(* The ghost `total` counts each provider's shutdowns over all its         *)
(* registrations (`shuts` restarts at a new registration), with the rule   *)
(* RegistryTrace's Counted uses, so the replay can compare it with the     *)
(* code's count.  Export writes each behaviour, once it reaches Depth, as  *)
(* one ndjson file of its states: every variable of the model, the ghosts  *)
(* and `act`.                                                              *)
(***************************************************************************)
EXTENDS Registry, Json, TLC, Sequences

CONSTANTS
    OutDir,          \* the directory the behaviours are written to, absolute
    Depth,           \* the number of states in each behaviour
    CloseFrom,       \* the level from which an instance, the owner or the registry may close
    Topology,        \* "registry" or "shared"
    DefaultProvider, \* the provider a registry builds its default slot from
    AllowTimeouts    \* whether a swap may time out

ASSUME /\ Topology \in {"registry", "shared"}
       /\ DefaultProvider \in Providers
       /\ AllowTimeouts \in BOOLEAN

VARIABLES
    act,
    ready,     \* providers whose initialize() returned in their current registration
    inFlight,  \* providers with an initialize() call a build or swap started that has not settled
    total,     \* each provider: how many times its shutdown() ran, over all its registrations
    then       \* the step the code takes next with no probe point before it, or None

GVars == << vars, act, ready, inFlight, total, then >>

\* Which of the model's optional branches Generate.cfg.in turns on.
BuildTimeouts == "retryTimeout" \in Branches
Reuse == "reuse" \in Branches
Deferred == "deferred" \in Branches

Reg == Topology = "registry"
Shared == Topology = "shared"

GInit ==
    /\ Init
    /\ act = [name |-> "Init"]
    /\ ready = {}
    /\ inFlight = {}
    /\ total = [q \in Providers |-> 0]
    /\ then = None

Prov(i) == IF domainOf[i] = None THEN None ELSE bound[domainOf[i]]
Fresh(i) == Prov(i) \in inFlight

\* Whether a build (Create) or a swap may bind p on slot d. Any provider a slot does not hold binds again, whatever ended
\* its last registration: the library resets a stale attachment as it binds its wrapper. Not one a slot holds whose
\* shutdown the library's wrapper absorbed, whose registration the SDK reuses (`registered` abstracts it). A build binds
\* one another slot holds only once it is ready, or for a registry retry the failed provider its slot holds. Never one
\* a retry's binding replaced while that retry builds: the library refuses it when no slot holds it (ReplacedUnheld), and
\* a binding a slot's registration lets through is not driven. (One a swap in flight is moving off, held by no slot, or
\* one a timed-out swap left waiting, Registry.tla's own guards refuse.)
BindOk(name, d, p) ==
    /\ replaced[p] = None
    /\ SlotsOf(p) # {} => p \in registered
    /\ name = "Create" =>
         /\ \/ p \in ready
            \/ SlotsOf(p) = {}
            \/ Reg /\ d # None /\ bound[d] = p
         \* No build starts a call on a provider a swap in flight binds: the code's swap ended on the registration it
         \* found, where the model would have that call decide it (one initialize() shared by two bindings).
         /\ ~\E j \in swapping : domainOf[j] # None /\ bound[domainOf[j]] = p

\* Whether binding p for instance i (a build or a swap) starts an initialize() call: when no slot holds p, which leaves
\* the SDK no registration of it to reuse; and for a registry retry on the slot holding its failed provider, which
\* initializes it again (ProviderRegistration.retryFailedInitialization). A binding of a provider another slot holds
\* reuses that registration, whatever its state, and starts none.
StartsCall(name, i, p) ==
    \/ SlotsOf(p) = {}
    \/ name = "Create" /\ bound[domainOf[i]] = p /\ p \notin ready

\* Held to `then`: only that step may run.
Free(name, i) == then = None \/ then = [name |-> name, i |-> i]

\* The retry on i's domain built on the provider i's failed build was replaced by: the one ReleaseReplaced(i) precedes.
Retry(i) ==
    {j \in Instances : /\ domainOf[j] = domainOf[i]
                       /\ phase[j] = "building"
                       /\ builtOn[i] # None
                       /\ builtOn[j] = replaced[builtOn[i]]}

\* BuildFail(j)'s guards but the one ReleaseReplaced lifts, and the semaphore free for the eviction after it.
CanFail(j) ==
    /\ phase[j] = "building"
    /\ owner # j
    /\ failedOn[j] = None
    /\ j \notin deciding
    /\ lock = None
    /\ Fresh(j)

\* A retry on d with p that the claim refuses (CreateRefused): a swap in flight is moving off the failed build's provider
\* d's slot holds, and still holds its claim in the code: its call runs, or it failed and its rollback is still to come.
\* Not of a provider in flight, or one held by no slot that a swap is moving off: the code refuses those earlier.
RetryRefused(d, p) ==
    /\ d \in Domains
    /\ bound[d] \notin {None, p}
    /\ \E j \in Instances : domainOf[j] = d /\ phase[j] = "evicted"
    /\ bound[d] \notin userOwned
    /\ d = Default => p = DefaultProvider
    /\ p \notin inFlight /\ p \notin pending /\ ~SwappedOffUnheld(p) /\ ~ReplacedUnheld(p)
    /\ \E j \in swapping : prior[j] = bound[d] /\ (Prov(j) \in inFlight \/ failedOn[j] = Prov(j))

\* Create as Work takes it: right after its Check.
CreateStep(i, p, own) ==
    /\ Free("Create", i)
    /\ (Reg => ~own)
    /\ (Reg /\ domainOf[i] = Default => p = DefaultProvider)
    /\ p \notin inFlight
    /\ BindOk("Create", domainOf[i], p)
    /\ Create(i, p, own)
    /\ ~(StartsCall("Create", i, p) /\ \E j \in swapping : prior[j] = p)

\* A Check takes the semaphore only when a Create can follow it, which then does at once: one that could not would hold
\* the semaphore for good, leaving nothing to complete, fail or close.  These are Create's guards that read the
\* provider and the slot, which a Check leaves as they are.
CanCreateOn(d) ==
    \/ \E p \in Providers \ inFlight :
          /\ Reg /\ d = Default => p = DefaultProvider
          /\ BindOk("Create", d, p)
          /\ p \notin pending /\ ~Waiting(p) /\ ~SwappedOffUnheld(p)
          /\ ~(bound[d] = p /\ p \notin ready /\ \E j \in swapping : prior[j] = p)
          /\ \/ bound[d] \in {None, p}
             \/ /\ \E j \in Instances : domainOf[j] = d /\ phase[j] = "evicted"
                /\ bound[d] \notin userOwned
          /\ p \in userOwned => bound[d] = p \/ HeldVisibly(p)
    \* Or a build refused on a provider still initializing that no slot holds (CreateRefused).
    \/ Reg /\ \E p \in pending : SlotsOf(p) = {} /\ (d = Default => p = DefaultProvider)
    \* Or a retry with another provider refused: a swap in flight is moving off the one d's slot holds (CreateRefused).
    \/ Reg /\ \E p \in Providers : RetryRefused(d, p)

Work ==
    \/ /\ then = None
       /\ Reg
       /\ \E i \in Instances, d \in Domains :
            /\ act # [name |-> "Lookup", i |-> i, d |-> d]
            /\ Lookup(i, d) /\ act' = [name |-> "Lookup", i |-> i, d |-> d]
    \/ /\ then = None
       /\ \E i \in Instances, d \in Domains :
            CanCreateOn(d) /\ Check(i, d) /\ act' = [name |-> "Check", i |-> i, d |-> d]
    \/ \E i \in Instances, p \in Providers, own \in BOOLEAN :
         CreateStep(i, p, own) /\ act' = [name |-> "Create", i |-> i, p |-> p, own |-> own]
    \/ /\ Reg
       /\ \E i \in Instances, p \in Providers :
            /\ Free("Create", i)
            /\ p \in pending \/ RetryRefused(domainOf[i], p)
            /\ domainOf[i] = Default => p = DefaultProvider
            /\ CreateRefused(i, p) /\ act' = [name |-> "CreateRefused", i |-> i, p |-> p]
    \/ \E i \in Instances : Free("Complete", i) /\ Complete(i, FALSE) /\ act' = [name |-> "Complete", i |-> i]
    \/ /\ Reg
       /\ \E i \in Instances :
            /\ Free("BuildFail", i)
            /\ CanFail(i)
            /\ BuildFail(i) /\ act' = [name |-> "BuildFail", i |-> i]
    \/ /\ Reg
       /\ BuildTimeouts
       /\ \E i \in Instances :
            /\ Free("BuildTimeout", i)
            /\ CanFail(i)
            /\ BuildTimeout(i, TRUE) /\ act' = [name |-> "BuildTimeout", i |-> i, shut |-> TRUE]
    \/ /\ Reg
       /\ \E i \in Instances : Free("Evict", i) /\ Evict(i) /\ act' = [name |-> "Evict", i |-> i]
    \/ /\ Reg
       /\ \E i \in Instances :
            /\ Free("ReleaseReplaced", i)
            /\ \A j \in Retry(i) : CanFail(j)
            /\ ReleaseReplaced(i) /\ act' = [name |-> "ReleaseReplaced", i |-> i]
    \/ /\ then = None
       /\ \E i \in Instances, p \in Providers :
            /\ p \notin inFlight
            /\ BindOk("SwapStart", domainOf[i], p)
            /\ SwapStart(i, p) /\ act' = [name |-> "SwapStart", i |-> i, p |-> p]
    \* A swap the claim refuses, for the replay to check the refusal; one of a provider in flight is refused earlier, as
    \* still initializing, and BindOk's restriction holds for it as for a swap that binds. Only while the claiming swap
    \* waits on its call: one that reused a registration already initialized has returned in the code, its claim
    \* released, though the model keeps it swapping until SwapDone.
    \/ /\ then = None
       /\ \E i \in Instances, p \in Providers :
            /\ p \notin inFlight
            /\ BindOk("SwapStart", domainOf[i], p)
            /\ act # [name |-> "SwapRefused", i |-> i, p |-> p]
            /\ SwapRefused(i, p)
            /\ \/ \E j \in swapping : Prov(j) \in inFlight /\ prior[j] = p /\ SlotsOf(p) = {}
               \/ \E j \in swapping : Prov(j) \in inFlight /\ prior[j] = Prov(i)
               \/ Waiting(Prov(i))
               \* A retry with another provider replaced it, and its call runs: the retry's claim.
               \/ replaced[Prov(i)] \in inFlight
            /\ act' = [name |-> "SwapRefused", i |-> i, p |-> p]
    \/ then = None /\ \E i \in Instances : SwapDone(i, FALSE) /\ act' = [name |-> "SwapDone", i |-> i]
    \* Only in the binding that shares the registration: the SDK's early shutdown runs there or not at all, since no
    \* binding joins a call in flight here.
    \/ \E i \in Instances :
         then = [name |-> "SwapOldShut", i |-> i] /\ SwapOldShut(i) /\ act' = [name |-> "SwapOldShut", i |-> i]
    \/ then = None /\ \E i \in Instances : Fresh(i) /\ SwapFailMark(i) /\ act' = [name |-> "SwapFailMark", i |-> i]
    \* No rollback to a provider whose initialize() another binding has in flight: the code skips that rollback, the
    \* lifecycle model's SwapFailNoRollback. The other call still settles, so the swap can fail later. (None to one a
    \* retry's binding replaced: the claims keep that shape out, SwapOffNotQueued.)
    \/ /\ then = None
       /\ \E i \in Instances :
            /\ prior[i] \notin inFlight
            /\ SwapFail(i, FALSE) /\ act' = [name |-> "SwapFail", i |-> i]
    \/ /\ then = None
       /\ AllowTimeouts
       /\ \E i \in Instances : Fresh(i) /\ SwapTimeout(i) /\ act' = [name |-> "SwapTimeout", i |-> i]
    \/ /\ then = None
       /\ \E p \in Providers, ok \in BOOLEAN : InitSettle(p, ok, FALSE) /\ act' = [name |-> "InitSettle", p |-> p, ok |-> ok]
    \/ /\ then = None
       /\ Shared
       /\ \E d \in Domains, p \in Providers :
            /\ UserBind(d, p)
            \* Not one a timed-out swap left waiting: if that call returns, the SDK shuts it down under the new
            \* binding, which the model does not follow (unsupported).
            /\ replaced[p] = None /\ act' = [name |-> "UserBind", d |-> d, p |-> p]
    \/ /\ then = None
       /\ Shared /\ \E i \in Instances : phase[i] = "building" /\ Fresh(i) /\ FailMark(i) /\ act' = [name |-> "FailMark", i |-> i]
    \* Not while a swap in flight would roll back to the provider this decision may shut down: the rollback reuses the
    \* registration the library's wrapper then absorbs, which `registered` abstracts. The decision waits for that swap.
    \/ /\ then = None
       /\ \E i \in Instances :
            /\ ~\E j \in swapping : domainOf[i] # None /\ prior[j] = bound[domainOf[i]]
            /\ FailDecide(i) /\ act' = [name |-> "FailDecide", i |-> i]
    \/ /\ then = [name |-> "OwnerClose", i |-> None]
       /\ Shared
       /\ OwnerClose /\ act' = [name |-> "OwnerClose"]
    \/ /\ then = None
       /\ Deferred
       /\ \E p \in Providers : SdkShutOld(p) /\ act' = [name |-> "SdkShutOld", p |-> p]
    \/ /\ then = None
       /\ Deferred
       /\ \E i \in Instances : RollbackRefused(i) /\ act' = [name |-> "RollbackRefused", i |-> i]
    \* The owner's retirement of the others while an instance is still left to build on the API afterwards.
    \/ /\ then = None
       /\ Reuse
       /\ Shared
       /\ stale = {} /\ swapping = {} /\ deciding = {} /\ pending = {} /\ inFlight = {}
       /\ \E i \in Instances : phase[i] = "absent"
       /\ OwnerRetire /\ act' = [name |-> "OwnerRetire"]
    \/ /\ then = None
       /\ Reuse
       /\ Shared
       /\ pending = {} /\ inFlight = {}
       /\ \E i \in Instances : phase[i] = "absent"
       /\ ApiReuse /\ act' = [name |-> "ApiReuse"]
    \/ /\ then = None
       /\ Reuse
       /\ Shared
       /\ apiOpen
       /\ \E i \in Instances : StaleClose(i) /\ act' = [name |-> "StaleClose", i |-> i]

Late == TLCGet("level") >= CloseFrom \/ ~ENABLED Work

Closing ==
    /\ then = None
    /\ \/ \E i \in Instances : CloseInstance(i) /\ act' = [name |-> "CloseInstance", i |-> i]
       \/ Shared /\ swapping = {} /\ deciding = {} /\ OwnerRetire /\ act' = [name |-> "OwnerRetire"]
       \/ Reg /\ RegistryClose /\ act' = [name |-> "RegistryClose"]

\* The swap of i that just started shares a registration already initialized in another slot, and no slot holds the
\* provider it replaced: the SDK shuts that one down as part of the binding, before anything else (SwapOldShut).
EarlyShut(i) ==
    LET d == domainOf[i]
        old == bound[d]
    IN /\ old # None
       /\ old \in registered
       /\ \A e \in Domains \ {d} : bound[e] # old
       /\ \E e \in Domains \ {d} : bound[e] = act'.p

\* The evicted instances of j's domain whose failed provider the retry j replaced, and the registry still has to release.
Released(j) ==
    {i \in Instances : /\ phase[i] = "evicted"
                       /\ domainOf[i] = domainOf[j]
                       /\ builtOn[i] \in leftBehind
                       /\ replaced[builtOn[i]] = builtOn[j]}

\* The timed-out retry, not yet evicted, that releases i's failed provider as it ends.
TimedOut(i) == {j \in Instances : phase[j] = "failed" /\ i \in Released(j)}

Starts == {"Create", "SwapStart"}
Outcomes == {"Complete", "BuildFail", "BuildTimeout", "SwapDone", "SwapFailMark", "SwapTimeout", "FailMark"}
Successes == {"Complete", "SwapDone"}

Ghosts ==
    LET q == IF act'.name \in Outcomes THEN Prov(act'.i) ELSE None
    IN
    /\ inFlight' = IF act'.name \in Starts /\ StartsCall(act'.name, act'.i, act'.p) THEN inFlight \cup {act'.p}
                   ELSE IF act'.name \in Outcomes THEN inFlight \ {q}
                   ELSE inFlight
    \* Ready: a registration a slot still binds, whose initialize() returned. A success that ran no call (a swap onto a
    \* registration another slot holds in ERROR) leaves it as it was; once no slot holds a provider, the SDK has no
    \* registration of it left, and its next binding initializes it again.
    /\ ready' = (ready \cup (IF act'.name \in Successes /\ q \in inFlight THEN {q}
                             ELSE IF act'.name = "InitSettle" THEN (IF act'.ok THEN {act'.p} ELSE {})
                             ELSE IF act'.name = "UserBind" THEN {act'.p}
                             \* The rollback registers the previous provider again; when no other slot holds it, that
                             \* initializes it (the model takes that call's success), else it reuses that registration.
                             ELSE IF act'.name = "SwapFail" /\ SlotsOf(prior[act'.i]) = {} THEN {prior[act'.i]}
                             ELSE {})) \cap registered' \cap {r \in Providers : \E e \in Domains : bound'[e] = r}
    /\ total' = [p \in Providers |-> total[p] + (IF shuts'[p] > shuts[p] THEN shuts'[p] - shuts[p] ELSE 0)]
    /\ then' = CASE act'.name = "Check" -> [name |-> "Create", i |-> act'.i]
                 [] act'.name = "BuildTimeout" /\ Released(act'.i) # {} ->
                        [name |-> "ReleaseReplaced", i |-> CHOOSE j \in Released(act'.i) : TRUE]
                 [] act'.name \in {"BuildFail", "BuildTimeout", "CreateRefused"} -> [name |-> "Evict", i |-> act'.i]
                 [] act'.name = "OwnerRetire" -> [name |-> "OwnerClose", i |-> None]
                 [] act'.name = "SwapStart" /\ EarlyShut(act'.i) -> [name |-> "SwapOldShut", i |-> act'.i]
                 [] act'.name = "Create" /\ act'.p \in ready /\ bound[domainOf[act'.i]] \notin {None, act'.p} ->
                        [name |-> "Complete", i |-> act'.i]
                 [] act'.name = "ReleaseReplaced" /\ Retry(act'.i) # {} ->
                        [name |-> "BuildFail", i |-> CHOOSE j \in Retry(act'.i) : TRUE]
                 [] act'.name = "ReleaseReplaced" /\ TimedOut(act'.i) # {} ->
                        [name |-> "Evict", i |-> CHOOSE j \in TimedOut(act'.i) : TRUE]
                 [] OTHER -> None

GNext ==
    /\ \/ Work
       \/ Late /\ Closing
       \/ /\ ~ENABLED Work /\ ~ENABLED Closing
          /\ act.name = "Done" => act.n < Depth
          /\ UNCHANGED vars
          /\ act' = [name |-> "Done", n |-> IF act.name = "Done" THEN act.n + 1 ELSE 1]
    /\ Ghosts

GSpec == GInit /\ [][GNext]_GVars

\* The step held to can always be taken: every other step of Work waits while `then` is set, so Work is exactly that
\* step, and holding to it never strands a behaviour in `Done`.
ThenEnabled == then # None => ENABLED Work

\* The semaphore a Check took is released by its Create, the step held to next (which ThenEnabled checks can be taken).
LockProgresses == lock # None => then = [name |-> "Create", i |-> lock]

\* One state as it is written: every variable of the model and of this module.  generate.py checks that none is missing.
Written ==
    [phase |-> phase, domainOf |-> domainOf, owner |-> owner, apiOpen |-> apiOpen, lock |-> lock,
     swapping |-> swapping, swaps |-> swaps, bound |-> bound, registered |-> registered,
     userOwned |-> userOwned, shuts |-> shuts, by |-> by, everBound |-> everBound, failedOn |-> failedOn,
     deciding |-> deciding, prior |-> prior, swappedOff |-> swappedOff, builtOn |-> builtOn,
     replaced |-> replaced, pending |-> pending, orphans |-> orphans, leftBehind |-> leftBehind,
     abandoned |-> abandoned, queued |-> queued, tearingDown |-> tearingDown, stale |-> stale, act |-> act,
     ready |-> ready, inFlight |-> inFlight, total |-> total, then |-> then]

\* TLC evaluates this once on each state a walk reaches, before its next step.  Its register 1 holds the walk so far, and
\* the last state writes it out.  The behaviour's number comes from TLC's own count.  Both are why generate.py runs one
\* worker.
Export ==
    LET level == TLCGet("level") IN
    /\ TLCSet(1, IF level = 1 THEN << Written >> ELSE Append(SubSeq(TLCGet(1), 1, level - 1), Written))
    /\ level = Depth => ndJsonSerialize(OutDir \o "/" \o ToString(TLCGet("stats").traces) \o ".ndjson", TLCGet(1))
=============================================================================
