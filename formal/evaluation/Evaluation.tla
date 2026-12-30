----------------------------- MODULE Evaluation -----------------------------
(***************************************************************************)
(* The evaluations of one FeatureFlagsLive: transactions, forked fibers,   *)
(* hook stages, and the hooks and contexts they are given.  One flag key.  *)
(* The timed provider call is TimedCall.tla; here its outcome is one step. *)
(* README.md maps the actions to the code.                                 *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    Fibers, Roots,          \* the fibers, and those that exist from the start
    Txs, OvTxs,             \* the transactions, and those with an override of the key
    Kinds,                  \* the resolvers a read can ask for
    NHooks,                 \* at most 2
    Outcomes,               \* of the provider call
    MaxReads, MaxFlag, MaxDefects, MaxIntr, MaxCtx, MaxOps

None == "none"
Override == 9               \* the value an override serves
Slots == 1..NHooks          \* hook 1 is registered at the API level, hook 2 at the client level
Clean(x) == ~x.err /\ ~x.ov

VARIABLES
    prov,       \* the provider's current value of the key
    st,         \* per transaction: "unopened", "open" or "closed"
    ent,        \* per transaction, its entries for the key in recording order
    txRef,      \* per fiber, transactionRef
    ctxRef,     \* per fiber, fiberContextRef
    inh,        \* per fiber, the values it was forked with
    frames,     \* per fiber, the blocks it is inside
    life,       \* per fiber: "unborn", "running", "unwinding" or "ended"
    ev,         \* per fiber, its evaluation
    nreads,
    budget,
    tiers,      \* state.hookTiers: <<API, client>>
    levels,     \* state.contextLevels: <<global, client>>
    supports,   \* per hook, whether it takes the flag's type right now
    down,       \* the teardown: "no", "hooks" (cleared) or "done"
    served,     \* history: per transaction, the values its reads were served
    kept,       \* history: values whose read gave no answer and leaves its entry
    late,       \* history: a read was given a transaction that had ended
    misnest     \* history: a nested block opened a transaction of its own

txv == <<st, ent>>
refv == <<txRef, ctxRef, inh, frames, life>>
regv == <<tiers, levels, supports, down>>
histv == <<served, kept, late, misnest>>
vars == <<prov, txv, refv, ev, nreads, budget, regv, histv>>

Ran0 == [b |-> {}, a |-> {}, e |-> {}, f |-> {}]
Idle == [pc |-> "Idle", kind |-> None, id |-> 0, t |-> None, used |-> {}, val |-> None, ctx |-> 0,
         levels |-> <<0, 0>>, tiers |-> <<0, 0>>, hooks |-> {}, entered |-> FALSE,
         orig |-> None, out |-> None, det |-> "unset", ran |-> Ran0, intx |-> FALSE,
         pick |-> 0, from |-> None, again |-> FALSE, seenT |-> {}, seenL |-> {}]

Open(t) == t /= None /\ st[t] = "open"
Current(f) == IF Open(txRef[f]) THEN txRef[f] ELSE None     \* state.openTransaction

Init ==
    /\ prov = 1
    /\ st = [t \in Txs |-> "unopened"] /\ ent = [t \in Txs |-> <<>>]
    /\ txRef = [f \in Fibers |-> None] /\ ctxRef = [f \in Fibers |-> 0]
    /\ inh = [f \in Fibers |-> [tx |-> None, ctx |-> 0]]
    /\ frames = [f \in Fibers |-> <<>>]
    /\ life = [f \in Fibers |-> IF f \in Roots THEN "running" ELSE "unborn"]
    /\ ev = [f \in Fibers |-> Idle]
    /\ nreads = 0
    /\ budget = [defect |-> 0, intr |-> 0, ctx |-> 0, ops |-> 0]
    /\ tiers = <<1, 1>> /\ levels = <<0, 0>> /\ supports = [h \in Slots |-> TRUE] /\ down = "no"
    /\ served = [t \in Txs |-> {}] /\ kept = [t \in Txs |-> {}] /\ late = FALSE /\ misnest = FALSE

Ready(f) == life[f] = "running" /\ ev[f].pc = "Idle"

-----------------------------------------------------------------------------
(* Blocks, forks and joins *)

\* Unopened transactions with the same override setting are interchangeable.
Next1(t) == t = CHOOSE x \in Txs : st[x] = "unopened" /\ (x \in OvTxs <=> t \in OvTxs)

OpenTx(f) ==
    /\ Ready(f)
    /\ LET cur == Current(f) IN
       \/ /\ cur = None
          /\ \E t \in Txs :
               /\ st[t] = "unopened" /\ Next1(t)
               /\ st' = [st EXCEPT ![t] = "open"]
               /\ frames' = [frames EXCEPT ![f] = Append(@, [k |-> "tx", t |-> t, saved |-> txRef[f]])]
               /\ misnest' = (misnest \/ Open(txRef[f]))
               /\ txRef' = [txRef EXCEPT ![f] = t]
       \/ /\ cur /= None                        \* NestedPolicy.Reuse; Fail changes nothing
          /\ Len(frames[f]) < 2
          /\ frames' = [frames EXCEPT ![f] = Append(@, [k |-> "reuse", t |-> cur, saved |-> cur])]
          /\ UNCHANGED <<st, txRef, misnest>>
    /\ UNCHANGED <<prov, ent, ctxRef, inh, life, ev, nreads, budget, regv, served, kept, late>>

OpenCtx(f) ==
    /\ Ready(f) /\ budget.ctx < MaxCtx
    /\ budget' = [budget EXCEPT !.ctx = @ + 1]
    /\ frames' = [frames EXCEPT ![f] = Append(@, [k |-> "ctx", t |-> budget.ctx + 1, saved |-> ctxRef[f]])]
    /\ ctxRef' = [ctxRef EXCEPT ![f] = budget.ctx + 1]
    /\ UNCHANGED <<prov, txv, txRef, inh, life, ev, nreads, regv, histv>>

\* The block returned, failed, died or was interrupted: the ref is restored and the transaction closed.
Close(f) ==
    /\ life[f] \in {"running", "unwinding"} /\ ev[f].pc = "Idle" /\ frames[f] /= <<>>
    /\ LET fr == frames[f][Len(frames[f])] IN
       /\ frames' = [frames EXCEPT ![f] = SubSeq(@, 1, Len(@) - 1)]
       /\ txRef' = IF fr.k = "tx" THEN [txRef EXCEPT ![f] = fr.saved] ELSE txRef
       /\ ctxRef' = IF fr.k = "ctx" THEN [ctxRef EXCEPT ![f] = fr.saved] ELSE ctxRef
       /\ st' = IF fr.k = "tx" THEN [st EXCEPT ![fr.t] = "closed"] ELSE st
    /\ UNCHANGED <<prov, ent, inh, life, ev, nreads, budget, regv, histv>>

Fork(p) ==
    /\ Ready(p)
    /\ \E c \in Fibers :
         /\ life[c] = "unborn"
         /\ life' = [life EXCEPT ![c] = "running"]
         /\ txRef' = [txRef EXCEPT ![c] = txRef[p]] /\ ctxRef' = [ctxRef EXCEPT ![c] = ctxRef[p]]
         /\ inh' = [inh EXCEPT ![c] = [tx |-> txRef[p], ctx |-> ctxRef[p]]]
    /\ UNCHANGED <<prov, txv, frames, ev, nreads, budget, regv, histv>>

\* The join function of both FiberRefs keeps the joiner's value, for Fiber.join and inheritAll alike.
JoinTx(own, inherited) == own
JoinCtx(own, inherited) == own

Join(f) ==
    /\ Ready(f)
    /\ \E c \in Fibers \ {f} :
         /\ life[c] /= "unborn"
         /\ txRef' = [txRef EXCEPT ![f] = JoinTx(txRef[f], txRef[c])]
         /\ ctxRef' = [ctxRef EXCEPT ![f] = JoinCtx(ctxRef[f], ctxRef[c])]
    /\ UNCHANGED <<prov, txv, inh, frames, life, ev, nreads, budget, regv, histv>>

EndFiber(f) ==
    /\ life[f] \in {"running", "unwinding"} /\ ev[f].pc = "Idle" /\ frames[f] = <<>>
    /\ life' = [life EXCEPT ![f] = "ended"]
    /\ UNCHANGED <<prov, txv, txRef, ctxRef, inh, frames, ev, nreads, budget, regv, histv>>

-----------------------------------------------------------------------------
(* One evaluation *)

Set(f, r) == ev' = [ev EXCEPT ![f] = r]

\* effectiveContext: the two levels in one read, then the fiber's own scoped context.
Start(f) ==
    /\ Ready(f) /\ nreads < MaxReads
    /\ nreads' = nreads + 1
    /\ \E k \in Kinds :
         Set(f, [Idle EXCEPT !.pc = "Select", !.kind = k, !.id = nreads + 1, !.ctx = ctxRef[f],
                             !.levels = levels, !.seenT = {tiers}, !.seenL = {levels}])
    /\ UNCHANGED <<prov, txv, refv, budget, regv, histv>>

\* The hook tiers in one read, and each hook asked once whether it takes the flag's type.
Chosen(ts) == {h \in Slots : ts[h] = 1 /\ supports[h]}

Select(f) ==
    /\ ev[f].pc = "Select"
    /\ Set(f, [ev[f] EXCEPT !.pc = IF Chosen(tiers) = {} THEN "Lookup" ELSE "Before", !.tiers = tiers,
                            !.hooks = Chosen(tiers)])
    /\ UNCHANGED <<prov, txv, refv, nreads, budget, regv, histv>>

\* A stage is one step: nothing another fiber can see happens between two of its hooks.  d is the hook that dies.
\* before runs the hooks upwards, the other stages downwards.
UpTo(S, d) == {h \in S : h <= d}
DownTo(S, d) == {h \in S : h >= d}
MayDie(f) == budget.defect < MaxDefects /\ ev[f].hooks /= {}
Die == budget' = [budget EXCEPT !.defect = @ + 1]
Stage(f) == ev[f].hooks
ErrorRun(S, d) == S         \* a dying error hook does not stop the stage
FinallyRun(S, d) == S       \* nor does a dying finallyAfter hook

Before(f) ==
    /\ ev[f].pc = "Before"
    /\ \/ /\ Set(f, [ev[f] EXCEPT !.pc = "Lookup", !.entered = TRUE, !.ran.b = Stage(f)])
          /\ UNCHANGED budget
       \/ /\ MayDie(f) /\ Die
          /\ \E d \in Stage(f) :
               Set(f, [ev[f] EXCEPT !.pc = "Finally", !.entered = TRUE, !.ran.b = UpTo(Stage(f), d),
                                    !.ran.e = Stage(f), !.orig = "beforeDied", !.out = "died"])
    /\ UNCHANGED <<prov, txv, refv, nreads, regv, histv>>

Find(t, k) == IF t = None THEN {} ELSE {i \in 1..Len(ent[t]) : ent[t][i].kind = k /\ Clean(ent[t][i])}
ById(t, n) == {i \in 1..Len(ent[t]) : ent[t][i].id = n}
AddReader(s, i) == [s EXCEPT ![i].readers = @ + 1]
AfterEval(f) == IF ev[f].entered THEN "After" ELSE "Done"
Exit(f) == IF ev[f].entered THEN "Finally" ELSE "Done"

\* openTransaction and the read of the override or the cache.  A read that lost its claim looks again in the
\* transaction it already has.
Lookup(f) ==
    /\ ev[f].pc = "Lookup"
    /\ LET e == ev[f]
           t == IF e.again THEN e.t ELSE Current(f)
       IN /\ late' = (late \/ (~e.again /\ t /= None /\ st[t] /= "open"))
          /\ \/ /\ t \in OvTxs
                /\ Set(f, [e EXCEPT !.pc = "Record", !.t = t, !.val = Override, !.orig = "ok", !.out = "ok"])
             \/ /\ t \notin OvTxs /\ Open(t) /\ Find(t, e.kind) /= {}
                /\ \E i \in Find(t, e.kind) :
                     Set(f, [e EXCEPT !.pc = "Claim", !.t = t, !.pick = ent[t][i].id, !.from = "cache"])
             \/ /\ t \notin OvTxs /\ ~(Open(t) /\ Find(t, e.kind) /= {})
                /\ Set(f, [e EXCEPT !.pc = "Call", !.t = t])
    /\ UNCHANGED <<prov, txv, refv, nreads, budget, regv, served, kept, misnest>>

\* TransactionState.claim: counts the read on the entry it is about to be served, unless the transaction has
\* ended.  An entry withdrawn since the read saw it makes the read try again.
Claim(f) ==
    /\ ev[f].pc = "Claim"
    /\ LET e == ev[f]
           t == e.t
           found == ById(t, e.pick)
       IN IF found /= {}
          THEN LET i == CHOOSE i \in found : TRUE IN
               /\ ent' = IF st[t] = "open" THEN [ent EXCEPT ![t] = AddReader(@, i)] ELSE ent
               /\ Set(f, [e EXCEPT !.pc = AfterEval(f), !.used = IF e.from = "cache" THEN {e.pick} ELSE {e.id, e.pick},
                                   !.val = ent[t][i].val, !.orig = "ok", !.out = "ok", !.intx = TRUE])
          ELSE /\ UNCHANGED ent
               /\ Set(f, [e EXCEPT !.pc = IF e.from = "cache" THEN "Lookup" ELSE "Record", !.again = TRUE])
    /\ UNCHANGED <<prov, st, refv, nreads, budget, regv, histv>>

\* The gate, the provider call and the decode: an answer, an error-coded answer, no answer (not ready, timeout,
\* a throw), a value that does not decode, or a defect.
Call(f) ==
    /\ ev[f].pc = "Call"
    /\ \E o \in Outcomes :
         LET e == ev[f]
             errors == IF e.entered THEN Stage(f) ELSE {}
         IN CASE o = "ok" ->
                   Set(f, [e EXCEPT !.pc = IF e.t = None THEN AfterEval(f) ELSE "Record", !.val = prov,
                                    !.orig = "ok", !.out = "ok"])
              [] o = "coded" ->
                   Set(f, [e EXCEPT !.pc = IF e.t = None THEN Exit(f) ELSE "Record", !.val = None,
                                    !.orig = "coded", !.out = "coded",
                                    !.ran.e = IF e.t = None THEN errors ELSE {}])
              [] o \in {"noAnswer", "undecodable"} ->
                   Set(f, [e EXCEPT !.pc = Exit(f), !.orig = o, !.out = o, !.ran.e = errors])
              [] o = "died" ->
                   Set(f, [e EXCEPT !.pc = Exit(f), !.orig = o, !.out = o, !.ran.e = errors])
    /\ UNCHANGED <<prov, txv, refv, nreads, budget, regv, histv>>

\* TransactionState.record, one modify.  A read that is not to keep its own answer goes on to Claim.
Entry(f) == [kind |-> ev[f].kind, val |-> ev[f].val, err |-> ev[f].orig = "coded", ov |-> ev[f].t \in OvTxs,
             id |-> ev[f].id, readers |-> 1]

Record(f) ==
    /\ ev[f].pc = "Record"
    /\ LET e == ev[f]
           t == e.t
           held == IF t \in OvTxs THEN {} ELSE {i \in 1..Len(ent[t]) : Clean(ent[t][i])}
           mine == {i \in held : ent[t][i].kind = e.kind}
           coded == e.orig = "coded"
           next(r) == IF r.orig = "coded" THEN [r EXCEPT !.pc = Exit(f), !.ran.e = IF e.entered THEN Stage(f) ELSE {}]
                      ELSE [r EXCEPT !.pc = AfterEval(f)]
       IN IF st[t] /= "open" THEN /\ Set(f, next(e)) /\ UNCHANGED ent
          ELSE IF mine /= {}
          THEN /\ \E i \in mine : Set(f, [e EXCEPT !.pc = "Claim", !.pick = ent[t][i].id, !.from = "record"])
               /\ UNCHANGED ent
          ELSE IF coded /\ held /= {} THEN /\ Set(f, next(e)) /\ UNCHANGED ent
          ELSE /\ ent' = [ent EXCEPT ![t] = IF held = {} THEN <<Entry(f)>> ELSE Append(@, Entry(f))]
               /\ Set(f, next([e EXCEPT !.used = {e.id}, !.intx = TRUE]))
    /\ UNCHANGED <<prov, st, refv, nreads, budget, regv, histv>>

\* TransactionState.withdraw: the read gives back its count.  An entry nobody else was served is dropped, and a
\* key left without one holds the error-coded default the caller got instead.
Withdraw(f) ==
    LET e == ev[f]
        t == e.t
    IN IF t = None \/ e.used = {} \/ st[t] /= "open" THEN ent
       ELSE LET less == [i \in 1..Len(ent[t]) |->
                            IF ent[t][i].id \in e.used THEN [ent[t][i] EXCEPT !.readers = @ - 1] ELSE ent[t][i]]
                left == SelectSeq(less, LAMBDA x : x.readers > 0)
                gone == [less[1] EXCEPT !.err = TRUE, !.val = None, !.readers = 1, !.id = 0]
            IN [ent EXCEPT ![t] = IF left = <<>> THEN <<gone>> ELSE left]

After(f) ==
    /\ ev[f].pc = "After"
    /\ \/ /\ Set(f, [ev[f] EXCEPT !.pc = "Finally", !.ran.a = Stage(f)])
          /\ UNCHANGED <<ent, budget, kept>>
       \/ /\ MayDie(f) /\ Die
          /\ ent' = Withdraw(f)
          /\ kept' = IF ev[f].intx /\ st[ev[f].t] /= "open"
                     THEN [kept EXCEPT ![ev[f].t] = @ \cup {<<ev[f].kind, ev[f].val>>}] ELSE kept
          /\ \E d \in Stage(f) :
               Set(f, [ev[f] EXCEPT !.pc = "Finally", !.ran.a = DownTo(Stage(f), d), !.ran.e = Stage(f),
                                    !.orig = "afterDied", !.out = "died"])
    /\ UNCHANGED <<prov, st, refv, nreads, regv, served, late, misnest>>

\* A hook died in the error stage that has just run: it is logged, and the evaluation keeps its own outcome.
ErrorOut(out) == out

ErrorDies(f) ==
    /\ ev[f].pc = "Finally" /\ ev[f].ran.e /= {} /\ ev[f].ran.f = {} /\ MayDie(f) /\ Die
    /\ \E d \in ev[f].ran.e : Set(f, [ev[f] EXCEPT !.ran.e = ErrorRun(ev[f].ran.e, d), !.out = ErrorOut(@)])
    /\ UNCHANGED <<prov, txv, refv, nreads, regv, histv>>

\* What finallyAfter is handed: the answer, the resolution the total tier serves, or None when there was none.
Details(e) == CASE e.out = "ok" -> "ok"
                [] e.out = "coded" -> "coded"
                [] e.orig = "undecodable" -> "TYPE_MISMATCH"
                [] e.orig \in {"afterDied", "died"} -> "GENERAL"
                [] OTHER -> "None"

Finally(f) ==
    /\ ev[f].pc = "Finally"
    /\ \/ /\ Set(f, [ev[f] EXCEPT !.pc = "Done", !.ran.f = Stage(f), !.det = Details(ev[f])])
          /\ UNCHANGED budget
       \/ /\ MayDie(f) /\ Die
          /\ \E d \in Stage(f) :
               Set(f, [ev[f] EXCEPT !.pc = "Done", !.ran.f = FinallyRun(Stage(f), d), !.det = Details(ev[f])])
    /\ UNCHANGED <<prov, txv, refv, nreads, regv, histv>>

Done(f) ==
    /\ ev[f].pc = "Done"
    /\ LET e == ev[f] IN
       /\ served' = IF e.out = "ok" /\ e.intx THEN [served EXCEPT ![e.t] = @ \cup {<<e.kind, e.val>>}] ELSE served
       /\ life' = IF e.out = "interrupted" THEN [life EXCEPT ![f] = "unwinding"] ELSE life
    /\ Set(f, Idle)
    /\ UNCHANGED <<prov, txv, txRef, ctxRef, inh, frames, nreads, budget, regv, kept, late, misnest>>

\* The caller is interrupted: only finallyAfter still runs.  A read that had its answer keeps its entry.
Interrupt(f) ==
    /\ ev[f].pc \in {"Select", "Before", "Lookup", "Claim", "Call", "Record", "After"}
    /\ budget.intr < MaxIntr /\ budget' = [budget EXCEPT !.intr = @ + 1]
    /\ kept' = IF ev[f].intx THEN [kept EXCEPT ![ev[f].t] = @ \cup {<<ev[f].kind, ev[f].val>>}] ELSE kept
    /\ LET entered == ev[f].entered \/ ev[f].pc = "Before" IN
       Set(f, [ev[f] EXCEPT !.pc = IF entered THEN "Finally" ELSE "Done", !.entered = entered,
                            !.orig = "interrupted", !.out = "interrupted"])
    /\ UNCHANGED <<prov, txv, refv, nreads, regv, served, late, misnest>>

-----------------------------------------------------------------------------
(* The rest of the program, on other fibers *)

Bump == budget.ops < MaxOps /\ budget' = [budget EXCEPT !.ops = @ + 1]

\* What every evaluation under way has now seen registered.
Held(ts, ls) == ev' = [f \in Fibers |-> IF ev[f].pc = "Idle" THEN ev[f]
                                        ELSE [ev[f] EXCEPT !.seenT = @ \cup {ts}, !.seenL = @ \cup {ls}]]

ChangeFlag ==
    /\ prov < 1 + MaxFlag /\ prov' = prov + 1
    /\ UNCHANGED <<txv, refv, ev, nreads, budget, regv, histv>>

MoveHook ==
    \E i \in 1..2 :
        /\ Bump /\ tiers' = [tiers EXCEPT ![i] = 1 - @] /\ Held(tiers', levels)
        /\ UNCHANGED <<prov, txv, refv, nreads, levels, supports, down, histv>>

SetLevel ==
    \E i \in 1..2 :
        /\ Bump /\ levels' = [levels EXCEPT ![i] = 1 - @] /\ Held(tiers, levels')
        /\ UNCHANGED <<prov, txv, refv, nreads, tiers, supports, down, histv>>

FlipType ==
    \E h \in Slots :
        /\ Bump /\ supports' = [supports EXCEPT ![h] = ~@]
        /\ UNCHANGED <<prov, txv, refv, ev, nreads, tiers, levels, down, histv>>

\* shutdown() clears the hooks and then the contexts, one write each.
TearDownHooks ==
    /\ down = "no" /\ Bump
    /\ down' = "hooks" /\ tiers' = <<0, 0>> /\ Held(tiers', levels)
    /\ UNCHANGED <<prov, txv, refv, nreads, levels, supports, histv>>

TearDownLevels ==
    /\ down = "hooks"
    /\ down' = "done" /\ levels' = <<0, 0>> /\ Held(tiers, levels')
    /\ UNCHANGED <<prov, txv, refv, nreads, budget, tiers, supports, histv>>

Next ==
    \/ \E f \in Fibers :
         \/ OpenTx(f) \/ OpenCtx(f) \/ Close(f) \/ Fork(f) \/ Join(f) \/ EndFiber(f)
         \/ Start(f) \/ Select(f) \/ Before(f) \/ Lookup(f) \/ Claim(f) \/ Call(f) \/ Record(f)
         \/ After(f) \/ ErrorDies(f) \/ Finally(f) \/ Done(f) \/ Interrupt(f)
    \/ ChangeFlag \/ MoveHook \/ SetLevel \/ FlipType \/ TearDownHooks \/ TearDownLevels

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
Sym == Permutations(Fibers \ Roots)

AtDone(f) == ev[f].pc = "Done"
Plain == Txs \ OvTxs

\* Under an override the latest read decides what is shown, so these three are about the other transactions.
OneValuePerKind == \A t \in Plain : \A a, b \in served[t] : a[1] = b[1] => a[2] = b[2]
ServedIsRecorded ==
    \A t \in Plain : \A s \in served[t] :
        \E i \in 1..Len(ent[t]) : Clean(ent[t][i]) /\ <<ent[t][i].kind, ent[t][i].val>> = s
RecordedIsServed ==
    \A t \in Plain : \A i \in 1..Len(ent[t]) :
        Clean(ent[t][i]) =>
            \/ <<ent[t][i].kind, ent[t][i].val>> \in served[t] \cup kept[t]
            \/ \E f \in Fibers : ev[f].t = t /\ ent[t][i].id \in ev[f].used /\ ev[f].out = "ok"

ClosedIsFrozen == [][\A t \in Txs : st[t] = "closed" => st'[t] = "closed" /\ ent'[t] = ent[t]]_vars
NoUseAfterBlock == ~late
NestingRespected == ~misnest

\* A fiber's ref holds its innermost block's value, or else the one it was forked with.
Top(f, k, outer) ==
    LET S == {i \in 1..Len(frames[f]) : frames[f][i].k = k} IN
    IF S = {} THEN outer ELSE frames[f][CHOOSE i \in S : \A j \in S : j <= i].t
FiberIsolation ==
    \A f \in Fibers : txRef[f] = Top(f, "tx", inh[f].tx) /\ ctxRef[f] = Top(f, "ctx", inh[f].ctx)

\* The pair an evaluation uses was registered as a pair at some moment since it started.
HooksHeldTogether ==
    \A f \in Fibers : ev[f].pc \notin {"Idle", "Select"} => ev[f].out = "interrupted" \/ ev[f].tiers \in ev[f].seenT
ContextsHeldTogether == \A f \in Fibers : ev[f].pc /= "Idle" => ev[f].levels \in ev[f].seenL

OneHookList == \A f \in Fibers : AtDone(f) /\ ev[f].entered => ev[f].ran.f = ev[f].hooks
ErrorReachesAll ==
    \A f \in Fibers : AtDone(f) /\ ev[f].entered /\ ev[f].orig \notin {"ok", "interrupted"} => ev[f].ran.e = ev[f].hooks
AfterOnlyWhenClean == \A f \in Fibers : ev[f].ran.a /= {} => ev[f].orig \in {"ok", "afterDied", "interrupted"}
OutcomeKept ==
    \A f \in Fibers : AtDone(f) =>
        ev[f].out = (IF ev[f].orig \in {"beforeDied", "afterDied", "died"} THEN "died" ELSE ev[f].orig)
Served(e) == CASE e.out \in {"ok", "coded"} -> e.out
               [] e.orig = "undecodable" /\ e.out = "undecodable" -> "TYPE_MISMATCH"
               [] OTHER -> "GENERAL"
DetailsMatchServed ==
    \A f \in Fibers : AtDone(f) /\ ev[f].entered =>
        IF ev[f].orig \in {"beforeDied", "noAnswer", "interrupted"} THEN ev[f].det = "None"
        ELSE ev[f].det = Served(ev[f])
=============================================================================
