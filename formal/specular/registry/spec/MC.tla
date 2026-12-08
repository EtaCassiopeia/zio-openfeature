--------------------------------- MODULE MC ---------------------------------
(***************************************************************************)
(* Model-checking wrapper for base.tla.  The supplement adds no fault      *)
(* actions: Registry.tla's own constants bound every behaviour (Instances, *)
(* Domains, Providers, MaxSwaps), and base.tla's history variables only    *)
(* observe.  What MC adds are hunt constraints, each an ACTION_CONSTRAINT  *)
(* of one MC_hunt_*.cfg, that steer breadth-first search to the binding    *)
(* path the hunt names instead of the shortest one:                        *)
(*   MC_hunt_retry_rebind_build.cfg     a build binds the provider a       *)
(*                                      registry retry replaced (S1)       *)
(*   MC_hunt_retry_rebind_swap.cfg      a sibling's swap binds it (S1)     *)
(*   MC_hunt_retry_rebind_rollback.cfg  a failed swap's rollback binds it  *)
(*                                      (S1)                               *)
(* and, in every hunt, the retry's own initialize() is a fresh call: the   *)
(* retry's provider is held by no other slot when it binds.  A provider    *)
(* another slot already holds READY makes the SDK run the queued shutdown  *)
(* at once (initializeProvider skips initialize() and goes straight to     *)
(* shutDownOld), a window of executor latency; a fresh call holds it open  *)
(* for as long as that initialize() runs, which a test can gate.  And the  *)
(* retry is on a named domain: the registry's default slot only ever gets  *)
(* its default provider, which Registry.tla's Create leaves open.          *)
(* Round 1 (changelog.md) adds three hunts and steers the S1 hunts off   *)
(* the paths the new ones take (S1Only):                                   *)
(*   MC_hunt_deferred_rebind.cfg  a binding before a returned swap's      *)
(*                                shutDownOld runs (D-2, S2)              *)
(*   MC_hunt_stale_owner.cfg      an explicitly shut-down owner's scope   *)
(*                                close on a reused API (D-3, S3)         *)
(*   MC_hunt_retry_timeout.cfg    a registry retry that times out (S1d)   *)
(* MC.cfg and base.cfg use no constraint.                                  *)
(***************************************************************************)
EXTENDS base

MCSpec == ExtSpec

MCTypeInv == ExtTypeInv

-----------------------------------------------------------------------------
(* Hunt constraints (ACTION_CONSTRAINT) *)

\* A registry retry with another provider p replaces the slot's provider and binds p fresh: no other slot holds p.
RetryBindsFresh ==
    \A i \in Instances, p \in Providers, own \in BOOLEAN :
        (Create(i, p, own) /\ bound[domainOf[i]] \notin {None, p}) => SlotsOf(p) = {}

\* The registry builds its default slot with its default provider only (FeatureFlagRegistry.buildClient, domain None),
\* so a retry with another provider is on a named domain; Registry.tla's Create leaves the provider open on every slot.
RetryOnNamedDomain ==
    \A i \in Instances, p \in Providers, own \in BOOLEAN :
        (Create(i, p, own) /\ bound[domainOf[i]] \notin {None, p}) => domainOf[i] # Default

\* No build binds a provider whose shutdown is queued while no slot holds it (rules out the build path).
NoBuildRebind ==
    ~\E i \in Instances, p \in Providers, own \in BOOLEAN : Create(i, p, own) /\ QueuedUnheld(p)

\* No swap binds such a provider (rules out the swap path).
NoSwapRebind ==
    ~\E i \in Instances, p \in Providers : SwapStart(i, p) /\ QueuedUnheld(p)

\* Round 1: the SDK runs every shutDownOld within the outcome that triggers it, so nothing is ever `queued` (an outcome
\* with `defer` that defers nothing is the same step): off D-2's paths, which MC_hunt_deferred_rebind.cfg takes.
NoDeferral == queued' = {}

\* Round 1: no API is opened again once shut down (no ApiReuse): off D-3's paths, which MC_hunt_stale_owner.cfg takes.
NoReuse == apiOpen \/ ~apiOpen'

S1Only == NoDeferral /\ NoReuse

\* A swap fails only on a call of its own: no other slot holds its provider.  A registration another slot holds is
\* reused and settles without failing (ProviderRegistration.settle, fromReused); the model does not track readiness,
\* so its SwapFailMark would let such a swap fail too (changelog.md, Round 1 - Model Checking, run 5).
FreshSwapFailure ==
    \A i \in Instances : SwapFailMark(i) => SlotsOf(bound[domainOf[i]]) = {domainOf[i]}

\* S1d: the provider a registry retry replaced is bound again only once that retry timed out and its call still runs
\* (BuildTimeout put it in `pending`), not while the retry builds (S1a's window).  A constraint cuts the step it
\* excludes from the search, but TLC still checks that step's properties and its target state's invariants, so the
\* filter sits at the binding, a step before the S1a violation (the retry's Complete).
RebindAfterRetryTimeout ==
    \A i \in Instances, p \in Providers, own \in BOOLEAN :
        (Create(i, p, own) /\ QueuedUnheld(p)) => replaced[p] \in pending

HuntBuild == RetryBindsFresh /\ RetryOnNamedDomain /\ S1Only
HuntSwap == RetryBindsFresh /\ RetryOnNamedDomain /\ NoBuildRebind /\ S1Only
HuntRollback == RetryBindsFresh /\ RetryOnNamedDomain /\ NoBuildRebind /\ NoSwapRebind /\ S1Only
HuntDeferred == NoReuse /\ FreshSwapFailure
\* No rollback binds a provider whose shutdown is queued while no slot holds it (rules out the rollback path).
NoRollbackRebind ==
    ~\E i \in Instances : (\E defer \in BOOLEAN : SwapFail(i, defer)) /\ QueuedUnheld(prior[i])

\* D-3's hunt: off D-2 (NoDeferral) and off D-1's rebinding paths, a registry retry on a named domain as in the code.
HuntStale == NoDeferral /\ RetryOnNamedDomain /\ NoBuildRebind /\ NoSwapRebind /\ NoRollbackRebind
HuntRetryTimeout == RetryBindsFresh /\ RetryOnNamedDomain /\ RebindAfterRetryTimeout /\ S1Only

-----------------------------------------------------------------------------
(* Reachability witness: violated as soon as a provider's shutdown is queued while no slot holds it, the state every  *)
(* S1 path starts from.  Not part of any checking cfg; use it to show a configuration reaches the shape at all.      *)
NoQueuedUnheld == ~\E p \in Providers : QueuedUnheld(p)
=============================================================================
