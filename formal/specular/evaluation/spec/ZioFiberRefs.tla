---------------------------- MODULE ZioFiberRefs ----------------------------
(***************************************************************************)
(* ZIO 2.1.27 FiberRef semantics for a FiberRef built with FiberRef.make, *)
(* i.e. fork = identity and join = secondFn (FiberRef.scala:369-374), and *)
(* the Differ.update differ (diff = if old == new then empty else const).  *)
(* Both library FiberRefs are of this kind:                                 *)
(*   FeatureFlagsState.scala:32  fiberContextRef = FiberRef.make(empty)     *)
(*   FeatureFlagsState.scala:33  transactionRef  = FiberRef.make(None)      *)
(*                                                                          *)
(* A fiber's entry for one ref is its stack of StackEntry(id, value,       *)
(* version), head first; the depth ZIO keeps is always the stack length.   *)
(* An absent entry (the ref was never set on this fiber, or `locally`      *)
(* reset it) is the empty stack, whose value is the ref's initial value.   *)
(*                                                                          *)
(* Values are model labels. Each label stands for one runtime object, so   *)
(* label equality is the reference equality eqWithBoxedNumericEquality     *)
(* uses (FiberRefs.scala:373-377) and also the == the differ uses:         *)
(*   - transactionRef: "None" is the None singleton; a transaction id      *)
(*     stands for the one Some(txState) built at FeatureFlagsLive.scala:266 *)
(*   - fiberContextRef: "e" is EvaluationContext.empty; every withContext  *)
(*     call gets its own label (FeatureFlagsLive.scala:239 builds a new    *)
(*     merged context per call).                                            *)
(***************************************************************************)
EXTENDS Naturals, Sequences

StackEntry(f, v, n) == [id |-> f, val |-> v, ver |-> n]

\* The fiber's current value: the head entry, or the initial value.
\* FiberRefs.getOrDefault
RefGet(st, init) == IF st = << >> THEN init ELSE Head(st).val

\* FiberRefs.updateAnyRef (FiberRefs.scala:289-311), used by FiberRef.set and
\* by locally's set and restore.
RefUpdateAs(st, f, v) ==
    IF st = << >>
    THEN << StackEntry(f, v, 0) >>                                \* :292-293 no entry yet
    ELSE IF Head(st).val = v THEN st                               \* :298-299 same value: unchanged
    ELSE IF Head(st).id = f                                        \* :300-304 own head: replace, version+1
         THEN << StackEntry(f, v, Head(st).ver + 1) >> \o Tail(st)
         ELSE << StackEntry(f, v, 0) >> \o st                      \* :305-306 push a new entry

\* FiberRefs.forkAs (FiberRefs.scala:105-135): identity fork keeps the entry
\* as it is, writer ids included (:108-109).
RefForkAs(st) == st

\* FiberRefs.findAncestor (FiberRefs.scala:248-267). Depth is the stack
\* length, so the deeper stack drops entries until both have equal depth;
\* both stacks then empty together, which returns the initial value (:255).
RECURSIVE RefFindAncestor(_, _, _)
RefFindAncestor(ps, cs, init) ==
    IF ps = << >> \/ cs = << >> THEN init                                  \* :255
    ELSE IF Head(ps).id = Head(cs).id                                      \* :259
         THEN IF Head(cs).ver > Head(ps).ver THEN Head(ps).val ELSE Head(cs).val  \* :260
    ELSE IF Len(cs) > Len(ps) THEN RefFindAncestor(ps, Tail(cs), init)    \* :261-262
    ELSE IF Len(cs) < Len(ps) THEN RefFindAncestor(Tail(ps), cs, init)    \* :263-264
    ELSE RefFindAncestor(Tail(ps), Tail(cs), init)                         \* :265-266

\* FiberRefs.joinAs (FiberRefs.scala:181-245) for one ref, joining child
\* stack cst into joiner j's stack pst. Fiber#join = await.unexit <* inheritAll
\* (Fiber.scala:212-213): this runs only when the child succeeded.
RefJoinAs(j, pst, cst, init) ==
    IF cst = << >> THEN pst                       \* the child has no entry for the ref: nothing to join
    ELSE IF Head(cst).id = j THEN pst             \* :196-197 the joiner wrote the child's head: keep
    ELSE LET cv == Head(cst).val IN
         IF pst = << >>                           \* :201-208 the joiner has no entry
         THEN IF cv = init THEN pst ELSE << StackEntry(j, cv, 0) >>
         ELSE LET old == Head(pst).val
                  \* :216-228 same stack: the child's value; otherwise patch the
                  \* joiner's value by diff(ancestor, child) (const or empty)
                  nv == IF pst = cst THEN cv
                        ELSE IF RefFindAncestor(pst, cst, init) = cv THEN old ELSE cv
              IN IF old = nv THEN pst                                   \* :229 unchanged
                 ELSE IF Head(pst).id = j                               \* :233-237
                      THEN << StackEntry(j, nv, Head(pst).ver + 1) >> \o Tail(pst)
                      ELSE << StackEntry(j, nv, 0) >> \o pst

(***************************************************************************)
(* FiberRef#locally (FiberRef.scala:532-539, setAndRestoreRefs :560-575):   *)
(* the set runs synchronously; the restore runs under uninterruptibleMask  *)
(* and uses the entry captured before the set: absent -> resetFiberRef     *)
(* (the entry is deleted), present -> setFiberRef(old). When the set left  *)
(* the FiberRefs unchanged (newRefs eq oldRefs) nothing is restored.       *)
(***************************************************************************)
SavedOf(oldSt, newSt) ==
    IF newSt = oldSt THEN "noop"
    ELSE IF oldSt = << >> THEN "absent"
    ELSE Head(oldSt).val

Restore(st, f, saved) ==
    IF saved = "noop" THEN st
    ELSE IF saved = "absent" THEN << >>
    ELSE RefUpdateAs(st, f, saved)

=============================================================================
