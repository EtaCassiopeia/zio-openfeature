---------------------------------- MODULE MC ----------------------------------
(* Model checking of base.tla. The construction fiber, the attempts' daemons, the release and the SDK's own task are
   left unbounded: Acquire bounds them by MaxAttempts and one release, as it always has, and timeouts and interrupts at
   any step are normal behaviour there. Bounded are the interventions of other fibers and the one timing fault:
     userSwap        a user setProvider on this instance                   (UserSwapAway)
     userShutdown    ff.shutdown() on this instance                        (UserShutdown)
     ownerTeardown   the API owner's teardown, non-owning instances only   (OwnerTearsDown)
     apiWaitElapsed  api.shutdown() returns after the SDK's 3 s wait       (ApiShutdownElapsed)
   Each is at most once by its own guard as well; a bound of 0 turns it off. *)
EXTENDS base, TLC

CONSTANTS
    MaxUserSwaps,
    MaxUserShutdowns,
    MaxOwnerTeardowns,
    MaxApiWaitElapsed

VARIABLE faults

FaultKeys == {"userSwap", "userShutdown", "ownerTeardown", "apiWaitElapsed"}

mcVars == <<allVars, faults>>

Bump(k) == faults' = [faults EXCEPT ![k] = @ + 1]

MCInit == BaseInit /\ faults = [k \in FaultKeys |-> 0]

MCUserSwapAway       == /\ faults["userSwap"] < MaxUserSwaps             /\ UserSwapAway       /\ Bump("userSwap")
MCUserShutdown       == /\ faults["userShutdown"] < MaxUserShutdowns     /\ UserShutdown       /\ Bump("userShutdown")
MCOwnerTearsDown     == /\ faults["ownerTeardown"] < MaxOwnerTeardowns   /\ OwnerTearsDown     /\ Bump("ownerTeardown")
MCApiShutdownElapsed == /\ faults["apiWaitElapsed"] < MaxApiWaitElapsed  /\ ApiShutdownElapsed /\ Bump("apiWaitElapsed")

(* Everything else of BaseNext, unbounded. *)
Unbounded ==
    \/ ExtFiber
    \/ ExtAbandoned
    \/ ReleaseBegins \/ ExtFixRelease1 \/ InterruptDuringRelease \/ ExtFixRelease2 \/ ExtFixRelease3
    \/ SdkShutDownRuns
    \/ ExtDone

MCNext ==
    \/ Unbounded /\ UNCHANGED faults
    \/ MCUserSwapAway
    \/ MCUserShutdown
    \/ MCOwnerTearsDown
    \/ MCApiShutdownElapsed

MCSpec == MCInit /\ [][MCNext]_mcVars

MCTypeOK == ExtTypeOK /\ faults \in [FaultKeys -> Nat]

-----------------------------------------------------------------------------
(* Witnesses in one run (MC_witness.cfg, MC_witness_shared.cfg): each new branch must be reached. WitnessRecord is an
   invariant that always holds and records, in TLC registers, each base.tla witness predicate it sees violated;
   WitnessesReached, the POSTCONDITION, fails naming the branches never reached. Run with -workers 1: the postcondition
   reads worker 0's registers. The owning and the non-owning instance reach different branches: a shutdown the SDK runs
   after a user swap, once acquire's Scope has closed, counts in usedClosed on the first (NoSwapShutAfterClose) and is
   the documented exception on the second (NoLateSdkShutDown; RR-001). *)

(* Register numbers by witness name. Keys are strings, built with :> and @@ rather than a record, whose field names
   would shadow the predicates of the same name. *)
WitnessRegister ==
       "NoServingWithClosedFallback" :> 61
    @@ "NoSwitchAfterFallbackClosed" :> 62
    @@ "NoComposeThrown"             :> 63
    @@ "NoRetryAfterRejection"       :> 64
    @@ "NoReleaseOutlivesAttempt"    :> 65
    @@ "NoLateRejectRelease"         :> 66
    @@ "NoUserSwapAway"              :> 67
    @@ "NoSdkShutDownBeforeRelease"  :> 68
    @@ "NoApiWaitElapsed"            :> 69
    @@ "NoUserShutdown"              :> 70
    @@ "NoShutdownStopsStack"        :> 71
    @@ "NoOwnerTeardown"             :> 72
    @@ "NoRefusalAfterRetire"        :> 73
    @@ "NoLateOwnerShutDown"         :> 74
    @@ "NoLateSdkShutDown"           :> 75
    @@ "NoSwapShutAfterClose"        :> 76

Common ==
    { "NoServingWithClosedFallback", "NoSwitchAfterFallbackClosed", "NoComposeThrown", "NoRetryAfterRejection",
      "NoReleaseOutlivesAttempt", "NoLateRejectRelease", "NoUserSwapAway", "NoSdkShutDownBeforeRelease",
      "NoUserShutdown" }

Witnesses ==
    IF Owning
    THEN Common \cup {"NoApiWaitElapsed", "NoShutdownStopsStack", "NoSwapShutAfterClose"}
    ELSE Common \cup {"NoOwnerTeardown", "NoRefusalAfterRetire", "NoLateOwnerShutDown", "NoLateSdkShutDown"}

WitnessHolds(w) ==
    CASE w = "NoServingWithClosedFallback" -> NoServingWithClosedFallback
      [] w = "NoSwitchAfterFallbackClosed" -> NoSwitchAfterFallbackClosed
      [] w = "NoComposeThrown"             -> NoComposeThrown
      [] w = "NoRetryAfterRejection"       -> NoRetryAfterRejection
      [] w = "NoReleaseOutlivesAttempt"    -> NoReleaseOutlivesAttempt
      [] w = "NoLateRejectRelease"         -> NoLateRejectRelease
      [] w = "NoUserSwapAway"              -> NoUserSwapAway
      [] w = "NoSdkShutDownBeforeRelease"  -> NoSdkShutDownBeforeRelease
      [] w = "NoApiWaitElapsed"            -> NoApiWaitElapsed
      [] w = "NoUserShutdown"              -> NoUserShutdown
      [] w = "NoShutdownStopsStack"        -> NoShutdownStopsStack
      [] w = "NoOwnerTeardown"             -> NoOwnerTeardown
      [] w = "NoRefusalAfterRetire"        -> NoRefusalAfterRetire
      [] w = "NoLateOwnerShutDown"         -> NoLateOwnerShutDown
      [] w = "NoLateSdkShutDown"           -> NoLateSdkShutDown
      [] w = "NoSwapShutAfterClose"        -> NoSwapShutAfterClose

(* The registers start cleared. In the witness configs' INIT, not an ASSUME: depth-first runs (-dfid) evaluate
   assumptions before TLC has made its workers, so a TLCSet there would stop every config of this module in that
   mode. *)
WitnessRegistersCleared == \A w \in DOMAIN WitnessRegister : TLCSet(WitnessRegister[w], FALSE)

MCWitnessInit == MCInit /\ WitnessRegistersCleared

WitnessRecord ==
    /\ \A w \in Witnesses : ~WitnessHolds(w) => TLCSet(WitnessRegister[w], TRUE)
    \* every branch reached: stop exploring (TLC still evaluates the POSTCONDITION)
    /\ (\A w \in Witnesses : TLCGet(WitnessRegister[w]) = TRUE) => TLCSet("exit", TRUE)

WitnessesReached ==
    LET missing == {w \in Witnesses : TLCGet(WitnessRegister[w]) # TRUE} IN
    /\ missing # {} => PrintT(<< "witnesses never reached", missing >>)
    /\ missing = {}
=============================================================================
