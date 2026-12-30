--------------------------- MODULE RefinesCaching ---------------------------
(***************************************************************************)
(* The adapter between base.tla and the supplied Caching.tla, which stays  *)
(* unchanged.  Without base's additions (no expiry, eviction, interrupted  *)
(* joiner, direct call, shutdown() or initialize()), every behaviour of    *)
(* base is a behaviour of Caching: the additions sit on top of the         *)
(* supplied steps and change none of them.                                 *)
(*                                                                         *)
(* RefinesCaching.cfg uses numbers for the callers, as Caching does, and   *)
(* its constants: three callers and one change.                            *)
(***************************************************************************)
EXTENDS base

N == Cardinality(Callers)

\* Caching's results carry no producer, and its map entries name their owner.
Plain(x) == [res |-> x.res, pv |-> x.pv]
SuppliedMap == [k \in 0..MaxChanges |->
    CASE map[k].st = "absent"   -> [st |-> "absent"]
      [] map[k].st = "pending"  -> [st |-> "pending", owner |-> map[k].owner]
      [] map[k].st = "complete" -> [st |-> "complete", owner |-> map[k].exit.by, exit |-> Plain(map[k].exit)]]

CallerPc(s) == CASE s = "start" -> "CStart" [] s = "get" -> "CGet" [] s = "eval" -> "CEval" [] s = "write" -> "CWrite"
                 [] s = "await" -> "CAwait" [] s = "tail" -> "CTail" [] s = "retry" -> "CRetry"
                 [] s = "reval" -> "CRetryEval" [] s = "ret" -> "Done"
\* Caching's handler ends with its clear; the enqueue and the delivery that follow are base's own.
HandlerPc(s) == CASE s \in {"none", "task"} -> "IQueued" [] s = "bump" -> "IBump" [] s = "clear" -> "IClear"
                  [] s \in {"enqueue", "done"} -> "Done"
SuppliedPc == [p \in 0..(N + MaxChanges) |->
    IF p = 0 THEN "Change" ELSE IF p <= N THEN CallerPc(cpc[p]) ELSE HandlerPc(em[p - N].st)]

Supplied == INSTANCE Caching WITH
    MaxCallers <- N,
    map        <- SuppliedMap,
    promise    <- [c \in Callers |-> Plain(promise[c])],
    got        <- [c \in Callers |-> Plain(got[c])],
    pc         <- SuppliedPc,
    covers     <- [h \in {N + k : k \in 1..MaxChanges} |-> em[h - N].covers]

\* base's Next without its additions.
CachingNext ==
    \/ Change
    \/ \E e \in Emits : DelegateEmit(e, "config") \/ CallbackStep(e)
    \/ LaneSend
    \/ \E c \in Callers : CallerStep(c)
    \/ Done
CachingSpec == Init /\ [][CachingNext]_vars

ImplementsCaching == Supplied!Init /\ [][Supplied!Next]_(Supplied!vars)
=============================================================================
