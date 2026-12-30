------------------------------- MODULE Caching -------------------------------
(***************************************************************************)
(* CachingProvider's cache (extras/.../AnswerCache.scala, and `cached` in  *)
(* CachingProvider.scala), for one flag key and one context.               *)
(*                                                                         *)
(* The delegate's value is a version, pv.  A configuration change bumps it *)
(* and queues an event; handling the event clears the cache.  An           *)
(* evaluation asks the cache: a hit returns the kept answer, a miss        *)
(* installs a pending entry and evaluates the delegate, and a pending      *)
(* entry is joined.  A call that finishes keeps or drops its own entry     *)
(* only, and never puts one back.  A caller that shares a failure it did   *)
(* not produce calls the delegate itself, past the cache.  A waiting       *)
(* caller may give up, as an interrupted thread does.                      *)
(***************************************************************************)
EXTENDS Naturals, TLC

CONSTANTS
    MaxCallers,  \* how many evaluations run
    MaxChanges   \* how many configuration changes the delegate makes

Callers == 1..MaxCallers
Max(a, b) == IF a >= b THEN a ELSE b

\* A delegate result: "ok", "soft" (the DEFAULT reason, shared but not kept) or "fail" (it threw, or answered with an
\* error code).  "cut" is a waiter that gave up.
NoExit == [res |-> "none", pv |-> 0]
Cut == [res |-> "cut", pv |-> 0]
Absent == [st |-> "absent"]
Pending(c) == [st |-> "pending", owner |-> c]
Complete(c, x) == [st |-> "complete", owner |-> c, exit |-> x]

(* --algorithm Caching
variables
    pv = 0,                                \* the delegate's version
    entry = Absent,                        \* the cache's entry for the one key
    promise = [c \in Callers |-> NoExit],  \* the answer of the call c makes
    clears = 0,                            \* ghost: how often the cache was cleared
    invalidatedAt = 0;                     \* ghost: the version the last completed invalidation covers

\* The delegate changes its configuration, then emits: each change's event is handled once.
fair process Delegate = 0
begin
  Change:
    while pv < MaxChanges do
      pv := pv + 1;
    end while;
end process;

\* onDelegateEvent's clear.  The delegate's pool runs the handlers in any order.
fair process Invalidator \in {MaxCallers + k : k \in 1..MaxChanges}
begin
  IQueued:
    await pv >= self - MaxCallers;
  IClear:
    entry := Absent;
    clears := clears + 1;
    invalidatedAt := Max(invalidatedAt, pv);
end process;

fair process Caller \in Callers
variables
    floor = 0,       \* ghost: invalidatedAt when it started
    era = 0,         \* ghost: clears when it installed its entry
    ran = FALSE,     \* whether it called the delegate
    joined = 0,      \* the owner of the call it shares
    got = NoExit;    \* the answer it holds
begin
  CGet:
    floor := invalidatedAt;
    if entry.st = "absent" then
      entry := Pending(self);
      era := clears;
    elsif entry.st = "pending" then
      joined := entry.owner;
      goto CAwait;
    else
      got := entry.exit;
      goto CShared;
    end if;
  CEval:
    ran := TRUE;
    with r \in {"ok", "soft", "fail"} do
      got := [res |-> r, pv |-> pv];
    end with;
  CFinish:
    if entry.st # "absent" then
      if entry.owner = self then
        entry := IF got.res = "ok" THEN Complete(self, got) ELSE Absent;
      end if;
    end if;
    promise[self] := got;
    goto Done;
  CAwait:
    either
      await promise[joined] # NoExit;
      got := promise[joined];
    or
      got := Cut;
      goto Done;
    end either;
  CShared:
    if got.res # "fail" then
      goto Done;
    end if;
  CRetryEval:
    ran := TRUE;
    with r \in {"ok", "soft", "fail"} do
      got := [res |-> r, pv |-> pv];
    end with;
end process;

end algorithm; *)
\* BEGIN TRANSLATION
VARIABLES pc, pv, entry, promise, clears, invalidatedAt, floor, era, ran, 
          joined, got

vars == << pc, pv, entry, promise, clears, invalidatedAt, floor, era, ran, 
           joined, got >>

ProcSet == {0} \cup ({MaxCallers + k : k \in 1..MaxChanges}) \cup (Callers)

Init == (* Global variables *)
        /\ pv = 0
        /\ entry = Absent
        /\ promise = [c \in Callers |-> NoExit]
        /\ clears = 0
        /\ invalidatedAt = 0
        (* Process Caller *)
        /\ floor = [self \in Callers |-> 0]
        /\ era = [self \in Callers |-> 0]
        /\ ran = [self \in Callers |-> FALSE]
        /\ joined = [self \in Callers |-> 0]
        /\ got = [self \in Callers |-> NoExit]
        /\ pc = [self \in ProcSet |-> CASE self = 0 -> "Change"
                                        [] self \in {MaxCallers + k : k \in 1..MaxChanges} -> "IQueued"
                                        [] self \in Callers -> "CGet"]

Change == /\ pc[0] = "Change"
          /\ IF pv < MaxChanges
                THEN /\ pv' = pv + 1
                     /\ pc' = [pc EXCEPT ![0] = "Change"]
                ELSE /\ pc' = [pc EXCEPT ![0] = "Done"]
                     /\ pv' = pv
          /\ UNCHANGED << entry, promise, clears, invalidatedAt, floor, era, 
                          ran, joined, got >>

Delegate == Change

IQueued(self) == /\ pc[self] = "IQueued"
                 /\ pv >= self - MaxCallers
                 /\ pc' = [pc EXCEPT ![self] = "IClear"]
                 /\ UNCHANGED << pv, entry, promise, clears, invalidatedAt, 
                                 floor, era, ran, joined, got >>

IClear(self) == /\ pc[self] = "IClear"
                /\ entry' = Absent
                /\ clears' = clears + 1
                /\ invalidatedAt' = Max(invalidatedAt, pv)
                /\ pc' = [pc EXCEPT ![self] = "Done"]
                /\ UNCHANGED << pv, promise, floor, era, ran, joined, got >>

Invalidator(self) == IQueued(self) \/ IClear(self)

CGet(self) == /\ pc[self] = "CGet"
              /\ floor' = [floor EXCEPT ![self] = invalidatedAt]
              /\ IF entry.st = "absent"
                    THEN /\ entry' = Pending(self)
                         /\ era' = [era EXCEPT ![self] = clears]
                         /\ pc' = [pc EXCEPT ![self] = "CEval"]
                         /\ UNCHANGED << joined, got >>
                    ELSE /\ IF entry.st = "pending"
                               THEN /\ joined' = [joined EXCEPT ![self] = entry.owner]
                                    /\ pc' = [pc EXCEPT ![self] = "CAwait"]
                                    /\ got' = got
                               ELSE /\ got' = [got EXCEPT ![self] = entry.exit]
                                    /\ pc' = [pc EXCEPT ![self] = "CShared"]
                                    /\ UNCHANGED joined
                         /\ UNCHANGED << entry, era >>
              /\ UNCHANGED << pv, promise, clears, invalidatedAt, ran >>

CEval(self) == /\ pc[self] = "CEval"
               /\ ran' = [ran EXCEPT ![self] = TRUE]
               /\ \E r \in {"ok", "soft", "fail"}:
                    got' = [got EXCEPT ![self] = [res |-> r, pv |-> pv]]
               /\ pc' = [pc EXCEPT ![self] = "CFinish"]
               /\ UNCHANGED << pv, entry, promise, clears, invalidatedAt, 
                               floor, era, joined >>

CFinish(self) == /\ pc[self] = "CFinish"
                 /\ IF entry.st # "absent"
                       THEN /\ IF entry.owner = self
                                  THEN /\ entry' = (IF got[self].res = "ok" THEN Complete(self, got[self]) ELSE Absent)
                                  ELSE /\ TRUE
                                       /\ entry' = entry
                       ELSE /\ TRUE
                            /\ entry' = entry
                 /\ promise' = [promise EXCEPT ![self] = got[self]]
                 /\ pc' = [pc EXCEPT ![self] = "Done"]
                 /\ UNCHANGED << pv, clears, invalidatedAt, floor, era, ran, 
                                 joined, got >>

CAwait(self) == /\ pc[self] = "CAwait"
                /\ \/ /\ promise[joined[self]] # NoExit
                      /\ got' = [got EXCEPT ![self] = promise[joined[self]]]
                      /\ pc' = [pc EXCEPT ![self] = "CShared"]
                   \/ /\ got' = [got EXCEPT ![self] = Cut]
                      /\ pc' = [pc EXCEPT ![self] = "Done"]
                /\ UNCHANGED << pv, entry, promise, clears, invalidatedAt, 
                                floor, era, ran, joined >>

CShared(self) == /\ pc[self] = "CShared"
                 /\ IF got[self].res # "fail"
                       THEN /\ pc' = [pc EXCEPT ![self] = "Done"]
                       ELSE /\ pc' = [pc EXCEPT ![self] = "CRetryEval"]
                 /\ UNCHANGED << pv, entry, promise, clears, invalidatedAt, 
                                 floor, era, ran, joined, got >>

CRetryEval(self) == /\ pc[self] = "CRetryEval"
                    /\ ran' = [ran EXCEPT ![self] = TRUE]
                    /\ \E r \in {"ok", "soft", "fail"}:
                         got' = [got EXCEPT ![self] = [res |-> r, pv |-> pv]]
                    /\ pc' = [pc EXCEPT ![self] = "Done"]
                    /\ UNCHANGED << pv, entry, promise, clears, invalidatedAt, 
                                    floor, era, joined >>

Caller(self) == CGet(self) \/ CEval(self) \/ CFinish(self) \/ CAwait(self)
                   \/ CShared(self) \/ CRetryEval(self)

(* Allow infinite stuttering to prevent deadlock on termination. *)
Terminating == /\ \A self \in ProcSet: pc[self] = "Done"
               /\ UNCHANGED vars

Next == Delegate
           \/ (\E self \in {MaxCallers + k : k \in 1..MaxChanges}: Invalidator(self))
           \/ (\E self \in Callers: Caller(self))
           \/ Terminating

Spec == /\ Init /\ [][Next]_vars
        /\ WF_vars(Delegate)
        /\ \A self \in {MaxCallers + k : k \in 1..MaxChanges} : WF_vars(Invalidator(self))
        /\ \A self \in Callers : WF_vars(Caller(self))

Termination == <>(\A self \in ProcSet: pc[self] = "Done")

\* END TRANSLATION

Returned(c) == pc[c] = "Done"

\* A caller that started once an invalidation had completed never returns a value older than it covers.  A caller already
\* in flight may: its floor is lower, and InFlightNeverStale, the stronger claim, is violated on purpose (witness.py).
NoStaleAfterInvalidate ==
    \A c \in Callers : Returned(c) /\ got[c].res \in {"ok", "soft"} => got[c].pv >= floor[c]

\* The cache never holds a failed or DEFAULT answer, nor one from before the last clear.
OnlyGoodAnswersKept ==
    entry.st = "complete" => entry.exit.res = "ok" /\ era[entry.owner] = clears

\* No two calls made through the cache since the same clear run at once.
OneLookupPerKey ==
    \A c, d \in Callers : c # d /\ pc[c] \in {"CEval", "CFinish"} /\ pc[d] \in {"CEval", "CFinish"} => era[c] # era[d]

\* A caller that returns a failure ran the delegate itself: it was not handed another lookup's.
JoinersGetARun ==
    \A c \in Callers : Returned(c) /\ got[c].res = "fail" => ran[c]

\* Witnesses (witness.py): each is violated on purpose.
InFlightNeverStale ==
    \A c \in Callers : Returned(c) /\ got[c].res \in {"ok", "soft"} => got[c].pv >= invalidatedAt
NoClearedLookupFinishes ==
    \A c \in Callers : pc[c] = "CFinish" => era[c] = clears
NoWaiterGivesUp ==
    \A c \in Callers : got[c].res # "cut"
NoJoinerRetries ==
    \A c \in Callers : pc[c] # "CRetryEval"
=============================================================================
