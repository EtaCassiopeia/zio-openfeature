-------------------------------- MODULE base --------------------------------
(***************************************************************************)
(* DeferredProvider, HoconProvider and DelegateEventChannel of             *)
(* zio-openfeature's extras module, at commit f5621196.                    *)
(*                                                                         *)
(* The three classes share no state (brief, section 1), so each has its    *)
(* own module: Deferred, Hocon, Channel.  This module puts them into one   *)
(* specification.  A behaviour is about one class, chosen at the start     *)
(* from Components, and a configuration names the classes it is about.     *)
(***************************************************************************)
EXTENDS Deferred, Hocon, Channel

CONSTANT Components   \* a subset of {"deferred", "hocon", "channel"}

Init ==
    /\ component \in Components
    /\ DeferredInit
    /\ HoconInit
    /\ ChannelInit

AtRest ==
    CASE component = "deferred" -> DeferredAtRest
      [] component = "hocon"    -> HoconAtRest
      [] component = "channel"  -> ChannelAtRest

\* A run whose calls have all ended may stop there.  So TLC's deadlock check finds exactly the runs that are stuck in
\* the middle of a call.
Done == AtRest /\ UNCHANGED vars

Next ==
    \/ DeferredNext
    \/ HoconNext
    \/ ChannelNext
    \/ Done

Spec == Init /\ [][Next]_vars

TypeOK == DeferredTypeOK /\ HoconTypeOK /\ ChannelTypeOK

\* Keeps base.cfg finite: versions grow with every change of a source.
SourceBound == file.v <= 2 /\ prop <= 1

=============================================================================
