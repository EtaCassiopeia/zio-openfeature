--------------------------- MODULE EvaluationTrace ---------------------------
(* Does a recorded run of one instance take steps Evaluation allows, in that order, with what the run observed?

   A trace is the lines a test run wrote, as labels (trace_labels.py).  A step a line records is taken when its line
   is the next one.  The others (the reads of the contexts and hooks, the cache's outcomes, the call, the record, the
   close of a block, an interruption and what other code changes meanwhile) are silent: TLC places them anywhere the
   lines around them allow, and a later line rejects a wrong outcome.  The trace is accepted when some behaviour
   reaches its end: TLC reports `TraceNotDone` violated, which validate.py reads as acceptance. *)
EXTENDS Evaluation, Integers, Json

CONSTANT TraceFile

Trace == ndJsonDeserialize(TraceFile)

VARIABLES
    i,
    phase,      \* per fiber, the last point its evaluation reached
    want,       \* per fiber, the kind of the read it started
    pend,       \* changes a line announced that are not yet taken
    intr,       \* fibers that were sent an interrupt not yet taken
    blk,        \* per fiber, the block it is closing: "", "closing" or the transaction it closed
    act         \* the model action of the last step, for the coverage

tvars == <<i, phase, want, pend, intr, blk, act>>

NextLabel == IF i < Len(Trace) THEN Trace[i + 1].action ELSE "END"
Step == Trace[i + 1]
F == Step.f

SetOf(s) == {s[k] : k \in DOMAIN s}
Ascending(s) == \A a, b \in DOMAIN s : a < b => s[a] < s[b]
Descending(s) == \A a, b \in DOMAIN s : a < b => s[a] > s[b]

\* A line: its label, the steps it takes, and the action it is for the coverage.
Line(label, A, name) ==
    /\ NextLabel = label
    /\ A
    /\ i' = i + 1
    /\ act' = name

Same == UNCHANGED <<want, pend, intr, blk>>
At(p) == phase' = [phase EXCEPT ![F] = p]
Keep == UNCHANGED phase

\* The codes a failure with this origin can be reported with.
CodeFits(orig, code) ==
    CASE orig = "coded" -> code \in {"FLAG_NOT_FOUND", "TYPE_MISMATCH", "GENERAL"}
      [] orig = "noAnswer" -> code \in {"GENERAL", "PROVIDER_NOT_READY", "PROVIDER_FATAL"}
      [] orig = "undecodable" -> code = "TYPE_MISMATCH"
      [] orig \in {"beforeDied", "afterDied", "died"} -> code = "GENERAL"
      [] OTHER -> FALSE

Failures == {"coded", "noAnswer", "undecodable"}

-----------------------------------------------------------------------------
(* The stages *)

BeforeRan ==
    /\ Before(F)
    /\ ev'[F].ran.b = SetOf(Step.hooks)
    /\ Ascending(Step.hooks)
    /\ budget'.defect = budget.defect + Step.died
    /\ ev[F].levels = <<Step.g, Step.c>>
    /\ ev[F].ctx = Step.s

AfterRan ==
    /\ After(F)
    /\ ev'[F].ran.a = SetOf(Step.hooks)
    /\ Descending(Step.hooks)
    /\ budget'.defect = budget.defect + Step.died
    /\ ev[F].val = Step.val

ErrorsRan ==
    /\ ev[F].ran.e = SetOf(Step.hooks)
    /\ Descending(Step.hooks)
    /\ CodeFits(ev[F].orig, Step.code)
    /\ UNCHANGED vars

DetailsFit(e, det) ==
    CASE det = "None" -> Step.present = 0
      [] det = "ok" -> Step.present = 1 /\ Step.code = "" /\ e.val = Step.val
      [] det = "coded" -> Step.present = 1 /\ CodeFits("coded", Step.code)
      [] OTHER -> Step.present = 1 /\ Step.code = det

FinallyRan ==
    /\ Finally(F)
    /\ ev'[F].ran.f = SetOf(Step.hooks)
    /\ Descending(Step.hooks)
    /\ DetailsFit(ev[F], ev'[F].det)

-----------------------------------------------------------------------------
(* The end of an evaluation: what the caller got *)

EndFits(e) ==
    CASE Step.exit = "success" /\ Step.code = "" -> e.out = "ok" /\ e.val = Step.val
      [] Step.exit = "success" -> e.out \in Failures \cup {"died"} /\ CodeFits(e.out, Step.code)
      [] Step.exit = "failure" -> e.out \in Failures /\ CodeFits(e.out, Step.code)
      [] Step.exit = "die" -> e.out = "died"
      [] OTHER -> e.out = "interrupted"

\* A read served from the cache or an override is reported as Cached; -1 when the run did not see the reason.
FromCache(e) == e.out = "ok" /\ (e.val = Override \/ (e.used /= {} /\ e.used /= {e.id}))
CachedFits(e) == IF Step.cached = -1 THEN TRUE ELSE (Step.cached = 1) = FromCache(e)

Ended ==
    /\ Done(F)
    /\ EndFits(ev[F])
    /\ CachedFits(ev[F])

-----------------------------------------------------------------------------
(* Blocks, forks and what a fiber reads of its transaction *)

Opened ==
    /\ OpenTx(F)
    /\ LET fr == frames'[F][Len(frames'[F])] IN
       /\ fr.k = IF Step.reuse = 1 THEN "reuse" ELSE "tx"
       /\ IF Step.reuse = 1 THEN TRUE ELSE (fr.t \in OvTxs) = (Step.ov = 1)

\* TransactionResult and transactionEvaluations show one entry per key: the first one.
EntryFits(t) ==
    IF Step.present = 0 THEN ent[t] = <<>>
    ELSE /\ ent[t] /= <<>>
         /\ ent[t][1].err = (Step.coded = 1)
         /\ IF Step.coded = 1 THEN TRUE ELSE ent[t][1].val = Step.val

Observed ==
    /\ (Current(F) /= None) = (Step.intx = 1)
    /\ IF Current(F) = None THEN Step.present = 0 ELSE EntryFits(Current(F))
    /\ UNCHANGED vars

\* The lines that follow the close of a block: its transaction no longer changes.
Closed ==
    /\ blk[F] \notin {"", "closing"}
    /\ IF blk[F] = "ctx" \/ Step.seen = 0 THEN TRUE ELSE EntryFits(blk[F])
    /\ UNCHANGED vars

Quiet ==
    /\ \A f \in Fibers : ev[f].pc = "Idle"
    /\ UNCHANGED vars

-----------------------------------------------------------------------------
Lines ==
    \/ /\ Line("EvalStart", UNCHANGED vars, "-")
       /\ At("start") /\ want' = [want EXCEPT ![F] = Step.kind]
       /\ UNCHANGED <<pend, intr, blk>>
    \/ Line("ContextMerged", ev[F].pc = "Select" /\ UNCHANGED vars, "-") /\ At("merged") /\ Same
    \/ Line("BeforeHooks", ev[F].pc = "Before" /\ UNCHANGED vars, "-") /\ Keep /\ Same
    \/ Line("Before", BeforeRan, "Before") /\ Keep /\ Same
    \/ Line("TransactionLookup", ev[F].pc = "Lookup" /\ UNCHANGED vars, "-") /\ At("lookup") /\ Same
    \/ Line("StatusGate", ev[F].pc = "Call" /\ UNCHANGED vars, "-") /\ At("gate") /\ Same
    \/ Line("GateRechecked", UNCHANGED vars, "-") /\ At("rechecked") /\ Same
    \/ Line("AfterHooks", ev[F].pc = "After" /\ UNCHANGED vars, "-") /\ Keep /\ Same
    \/ Line("After", AfterRan, "After") /\ Keep /\ Same
    \/ Line("ErrorHooks", ev[F].ran.e /= {} /\ UNCHANGED vars, "-") /\ Keep /\ Same
    \/ Line("Errors", ErrorsRan, "-") /\ Keep /\ Same
    \/ Line("ErrorDies", ErrorDies(F), "ErrorDies") /\ Keep /\ Same
    \/ Line("FinallyAfter", ev[F].pc = "Finally" /\ UNCHANGED vars, "-") /\ Keep /\ Same
    \/ Line("Finally", FinallyRan, "Finally") /\ Keep /\ Same
    \/ Line("EvalEnd", Ended, "Done") /\ At("") /\ Same
    \/ Line("OpenTx", Opened, "OpenTx") /\ Keep /\ Same
    \/ Line("Rejected", Current(F) /= None /\ UNCHANGED vars, "-") /\ Keep /\ Same
    \/ /\ Line("Closing", UNCHANGED vars, "-")
       /\ blk' = [blk EXCEPT ![F] = "closing"] /\ Keep /\ UNCHANGED <<want, pend, intr>>
    \/ /\ Line("Closed", Closed, "-")
       /\ blk' = [blk EXCEPT ![F] = ""] /\ Keep /\ UNCHANGED <<want, pend, intr>>
    \/ Line("OpenCtx", OpenCtx(F), "OpenCtx") /\ Keep /\ Same
    \/ Line("Fork", Fork(F) /\ life[Step.child] = "unborn" /\ life'[Step.child] = "running", "Fork") /\ Keep /\ Same
    \/ Line("Join", Join(F) /\ life[Step.child] /= "unborn", "Join") /\ Keep /\ Same
    \/ Line("EndFiber", EndFiber(F), "EndFiber") /\ Keep /\ Same
    \/ Line("Observe", Observed, "-") /\ Keep /\ Same
    \/ /\ Line("SetBegin", UNCHANGED vars, "-")
       /\ pend' = pend \cup {Step.target} /\ Keep /\ UNCHANGED <<want, intr, blk>>
    \/ Line("SetEnd", Step.target \notin pend /\ UNCHANGED vars, "-") /\ Keep /\ Same
    \/ /\ Line("Interrupt", UNCHANGED vars, "-")
       /\ intr' = intr \cup {Step.target} /\ Keep /\ UNCHANGED <<want, pend, blk>>
    \/ Line("End", Quiet, "-") /\ Keep /\ Same

-----------------------------------------------------------------------------
Quietly(name) == act' = name /\ UNCHANGED i
Take(t) == pend' = pend \ {t}

SilentFiber(f) ==
    \/ /\ phase[f] = "start" /\ Start(f) /\ ev'[f].kind = want[f]
       /\ Quietly("Start") /\ UNCHANGED <<phase, want, pend, intr, blk>>
    \/ /\ \/ phase[f] = "merged" /\ Select(f) /\ Quietly("Select")
          \/ phase[f] = "lookup" /\ Lookup(f) /\ Quietly("Lookup")
          \/ phase[f] \in {"lookup", "rechecked"} /\ Claim(f) /\ Quietly("Claim")
          \/ phase[f] \in {"gate", "rechecked"} /\ Call(f) /\ Quietly("Call")
          \/ /\ phase[f] = "rechecked" \/ (phase[f] = "lookup" /\ ev[f].t \in OvTxs)
             /\ Record(f) /\ Quietly("Record")
       /\ UNCHANGED <<phase, want, pend, intr, blk>>
    \/ /\ f \in intr /\ Interrupt(f) /\ intr' = intr \ {f}
       /\ Quietly("Interrupt") /\ UNCHANGED <<phase, want, pend, blk>>
    \/ /\ blk[f] = "closing" /\ Close(f)
       /\ LET fr == frames[f][Len(frames[f])] IN
          blk' = [blk EXCEPT ![f] = IF fr.k = "ctx" THEN "ctx" ELSE fr.t]
       /\ Quietly("Close") /\ UNCHANGED <<phase, want, pend, intr>>

Levels == <<"global", "client">>
Tiers == <<"hook1", "hook2">>
Types == <<"type1", "type2">>

SilentOther ==
    \/ "flag" \in pend /\ ChangeFlag /\ Take("flag") /\ Quietly("ChangeFlag")
    \/ \E k \in 1..2 :
         \/ Tiers[k] \in pend /\ MoveHook /\ tiers'[k] /= tiers[k] /\ Take(Tiers[k]) /\ Quietly("MoveHook")
         \/ Levels[k] \in pend /\ SetLevel /\ levels'[k] /= levels[k] /\ Take(Levels[k]) /\ Quietly("SetLevel")
         \/ Types[k] \in pend /\ FlipType /\ supports'[k] /= supports[k] /\ Take(Types[k]) /\ Quietly("FlipType")
    \/ "teardown" \in pend /\ TearDownHooks /\ UNCHANGED pend /\ Quietly("TearDownHooks")
    \/ "teardown" \in pend /\ TearDownLevels /\ Take("teardown") /\ Quietly("TearDownLevels")

TInit ==
    /\ Init /\ i = 0 /\ act = "-"
    /\ phase = [f \in Fibers |-> ""] /\ want = [f \in Fibers |-> ""] /\ blk = [f \in Fibers |-> ""]
    /\ pend = {} /\ intr = {}

TraceStep ==
    \/ Lines
    \/ \E f \in Fibers : SilentFiber(f)
    \/ SilentOther /\ UNCHANGED <<phase, want, intr, blk>>

TraceSpec == TInit /\ [][TraceStep]_<<vars, tvars>>

\* Violated exactly when some behaviour of the model matches the whole trace.
TraceNotDone == i < Len(Trace)
==============================================================================
