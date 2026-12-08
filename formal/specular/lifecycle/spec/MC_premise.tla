----------------------------- MODULE MC_premise -----------------------------
(***************************************************************************)
(* Premise checks for the liveness hunt configs (spec-generation           *)
(* liveness-pattern.md, "Check the result"): a liveness run without a      *)
(* violation counts only if the property's premise is reachable.  Each     *)
(* operator below says a premise never holds; run on the property's own    *)
(* cfg (INVARIANT in place of PROPERTY), TLC must report it violated.      *)
(* Adds nothing to MC.tla's behaviour.                                     *)
(***************************************************************************)
EXTENDS MC

\* OrphansSettleOrTearDown's premise (an orphan entry whose watch resolved) never holds.
OrphanSettlePremiseNever == ~\E o \in orphans : Resolvable(o)
=============================================================================
