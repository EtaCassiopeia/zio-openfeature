--------------------------------- MODULE MCX ---------------------------------
(* Side checks of the validation phase.  To run them again, copy this file and its cfg next to MC.tla.              *)
EXTENDS MC

\* A reload() under a lock that is held from its start until its last store: two of them never overlap.
InsideReload(r)  == rPc[r] \notin {"idle", "stored", "done"}
OneReloadAtATime == \A r, q \in Reloads : r # q => ~(InsideReload(r) /\ InsideReload(q))
OneReloadAtATimeNext == OneReloadAtATime'

===============================================================================
