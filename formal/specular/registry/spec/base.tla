-------------------------------- MODULE base --------------------------------
(***************************************************************************)
(* The supplied registry model (Registry.tla, widened in spec validation   *)
(* Round 1: see its header and changelog.md) with the                    *)
(* Scenario supplement of the BYOM Phase 2 brief (../modeling-brief.md,    *)
(* Sec. 2 S1 and Sec. 4).                                                  *)
(*                                                                         *)
(* Registry.tla keeps one registration per provider (`registered`), so its *)
(* SDK decides a replaced provider's queued shutdown by whether a slot     *)
(* holds the provider when the replacing provider initializes (Complete,   *)
(* InitSettle).  The SDK decides it by the state manager the provider had  *)
(* when it was replaced (ProviderRepository.shutDownOld:                   *)
(* isStateManagerRegistered(oldManager)), and gives a provider a new       *)
(* manager whenever it is bound while no slot holds it                     *)
(* (getExistingStateManagerForProvider).  The two agree unless the         *)
(* provider is bound again, while no slot holds it, between its            *)
(* replacement and that initialization: Registry.tla then keeps it, and    *)
(* the SDK shuts it down under the slot that serves it.  Registry.tla's    *)
(* own comment on SwappedOffUnheld names this hazard for a swap in flight, *)
(* and its guards exclude it for a swap in flight (SwappedOffUnheld) and   *)
(* for a timed-out call (Waiting); none excludes it for the provider a     *)
(* registry retry with another provider replaced (Create's retry branch),  *)
(* and neither does the code (brief S1).                                   *)
(*                                                                         *)
(* This module adds two history variables and changes no behaviour of     *)
(* Registry: ExtNext is Registry's Next with each action conjoined with    *)
(* the update of the new variables, and each update is a function of the  *)
(* step.  The projection of ExtSpec onto `vars` is Registry's Spec.        *)
(*   rebound  providers the library bound again, while no slot held them, *)
(*            whose shutdown the SDK still has queued under the manager    *)
(*            they had when they were replaced (replaced[p] # None)        *)
(*   sdkHits  providers that queued shutdown closed while a slot held them *)
(*            under their new manager: what the SDK does in the steps      *)
(*            where Registry's Complete or InitSettle shuts nothing, and,  *)
(*            since Round 1, a deferred shutDownOld (Registry's            *)
(*            SdkShutOld) that finds a slot holding its provider (S2)      *)
(* The user's own rebinding (UserBind) is not counted: docs/providers.md   *)
(* calls binding such a provider again with the API unsupported, and       *)
(* Registry.tla's UserBind comment leaves it out the same way.             *)
(***************************************************************************)
EXTENDS Registry

VARIABLES
    rebound,   \* see the header
    sdkHits    \* see the header

extVars == << rebound, sdkHits >>
allVars == << vars, extVars >>

ExtTypeInv ==
    /\ TypeInv
    /\ rebound \subseteq Providers
    /\ sdkHits \subseteq Providers

\* p's shutdown is queued in the SDK under the manager p had when a registry retry's or a timed-out swap's binding
\* replaced it, and no slot holds p: a binding of p now gets a new manager, which that shutdown will not find
\* registered.  (A swap in flight moving off p is SwappedOffUnheld, which every library binding already refuses.)
\* Round 1: or the SDK has decided that shutdown and not yet run it (`queued`), which a binding now cannot stop either.
QueuedUnheld(p) == (replaced[p] # None \/ p \in queued) /\ SlotsOf(p) = {}

\* The history across a step that binds nothing: a provider leaves `rebound` once its queued shutdown is settled
\* (replaced'[q] = None: run, dropped with a failed initialize(), or released by the library instead).
Kept ==
    /\ rebound' = {q \in rebound : replaced'[q] # None}
    /\ UNCHANGED sdkHits

\* A library binding of p: a build (Create), a swap to p (SwapStart) or a rollback to p (SwapFail).
Bind(p) ==
    /\ rebound' = {q \in rebound \cup (IF QueuedUnheld(p) THEN {p} ELSE {}) : replaced'[q] # None}
    /\ UNCHANGED sdkHits

\* p initialized, so the SDK runs each shutdown queued behind it (shutDownOld).  Its manager no longer registered, it
\* shuts the provider down whatever holds it now: a provider a slot holds was bound again, under a new manager.
SdkRuns(p) ==
    /\ sdkHits' = sdkHits \cup {q \in rebound : replaced[q] = p /\ SlotsOf(q) # {}}
    /\ rebound' = {q \in rebound : replaced'[q] # None}

\* The SDK runs a shutDownOld it decided earlier (Registry's SdkShutOld, Round 1): a slot that holds the provider now
\* bound it after that decision, under a new manager, and serves a provider the SDK has shut down.
SdkShot(q) ==
    /\ sdkHits' = sdkHits \cup (IF SlotsOf(q) # {} THEN {q} ELSE {})
    /\ rebound' = {x \in rebound : replaced'[x] # None}

ExtInit ==
    /\ Init
    /\ rebound = {}
    /\ sdkHits = {}

\* Registry's Next, action by action, each with the new variables' update.
ExtNext ==
    \/ \E i \in Instances, d \in Domains : Lookup(i, d) /\ Kept
    \/ \E i \in Instances, d \in Domains : Check(i, d) /\ Kept
    \/ \E i \in Instances, p \in Providers, own \in BOOLEAN : Create(i, p, own) /\ Bind(p)
    \/ \E i \in Instances, p \in Providers : CreateRefused(i, p) /\ Kept
    \/ \E i \in Instances, defer \in BOOLEAN : Complete(i, defer) /\ SdkRuns(bound[domainOf[i]])
    \/ \E i \in Instances : BuildFail(i) /\ Kept
    \/ \E i \in Instances, shut \in BOOLEAN : BuildTimeout(i, shut) /\ Kept
    \/ \E i \in Instances : Evict(i) /\ Kept
    \/ \E i \in Instances : ReleaseReplaced(i) /\ Kept
    \/ \E i \in Instances, p \in Providers : SwapStart(i, p) /\ Bind(p)
    \/ \E i \in Instances, p \in Providers : SwapRefused(i, p) /\ Kept
    \/ \E i \in Instances, defer \in BOOLEAN : SwapDone(i, defer) /\ Kept
    \/ \E i \in Instances : SwapOldShut(i) /\ Kept
    \/ \E i \in Instances : SwapFailMark(i) /\ Kept
    \/ \E i \in Instances, defer \in BOOLEAN : SwapFail(i, defer) /\ Bind(prior[i])
    \/ \E i \in Instances : SwapTimeout(i) /\ Kept
    \/ \E p \in Providers, ok \in BOOLEAN, defer \in BOOLEAN : InitSettle(p, ok, defer) /\ (IF ok THEN SdkRuns(p) ELSE Kept)
    \/ \E p \in Providers : SdkShutOld(p) /\ SdkShot(p)
    \/ \E d \in Domains, p \in Providers : UserBind(d, p) /\ Kept
    \/ \E i \in Instances : FailMark(i) /\ Kept
    \/ \E i \in Instances : FailDecide(i) /\ Kept
    \/ \E i \in Instances : CloseInstance(i) /\ Kept
    \/ \E explicit \in BOOLEAN : OwnerClose(explicit) /\ Kept
    \/ RegistryClose /\ Kept
    \/ ApiReuse /\ Kept
    \/ \E i \in Instances : StaleClose(i) /\ Kept

ExtSpec == ExtInit /\ [][ExtNext]_allVars

-----------------------------------------------------------------------------
(* Properties of the supplement *)

\* Priority question 4 (brief Sec. 5): no shutdown the SDK queued under a provider's earlier registration reaches it
\* while a slot serves it under a later one.  Registry.tla's RegisteredNotShutDown cannot see this: its `registered`
\* and `shuts` are per provider, and its Complete keeps a provider a slot holds.
QueuedShutdownSparesRebound == sdkHits = {}

\* The library's side of the same rule (docs/providers.md: "So does a swap to such a provider, or a build on it, while
\* no slot holds it"; ProviderRegistration.unheldWithShutdownQueued): no library binding gives a new manager to a
\* provider whose shutdown is queued under its old one.  One property per binding path, so a hunt can name the path.
BuildNeverBindsQueuedUnheld ==
    [][\A i \in Instances, p \in Providers, own \in BOOLEAN : Create(i, p, own) => ~QueuedUnheld(p)]_vars

SwapNeverBindsQueuedUnheld ==
    [][\A i \in Instances, p \in Providers : SwapStart(i, p) => ~QueuedUnheld(p)]_vars

RollbackNeverBindsQueuedUnheld ==
    [][\A i \in Instances : (\E defer \in BOOLEAN : SwapFail(i, defer)) => ~QueuedUnheld(prior[i])]_vars
=============================================================================
