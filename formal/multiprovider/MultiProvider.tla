---------------------------- MODULE MultiProvider ----------------------------
(* One multi-provider chain (LongAwareMultiProvider): overlapping initialize() and shutdown() calls, its members' own
   calls, their events and the chain's re-emission, with one Cycle per initialization.

   One action is one block on the chain's `lock`, or one step outside it that another thread can observe. Calls are
   numbered in the order they start and are never reused, so a call left behind stays in the state. See README.md. *)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    N,              \* members
    MaxInits,       \* calls to initialize()
    MaxShuts,       \* calls to shutdown()
    MaxEvents,      \* events the members report, all together
    Kinds,          \* what they report
    MaxFails,       \* member initialize() calls that throw, and starts that fail before a member is called
    MaxInterrupts,  \* interrupts of an initialize() that waits for its members
    OwnerWaits,     \* initialize() starts only when no shutdown() of the chain is running
    Reentrant,      \* a member's shutdown() may call the chain's
    Hangs           \* members whose shutdown() never returns

Members == 1..N
Inits   == 1..MaxInits
Shuts   == (MaxInits + 1)..(MaxInits + MaxShuts)
Callers == Inits \cup Shuts
Cycles  == 1..MaxInits
NoEvent == [c |-> 0, k |-> "none"]
None    == [m \in Members |-> "none"]

VARIABLES
    cur, ended,                             \* the current cycle; the cycles that were shut down
    running, state, mem, ret, initing, upSince, \* fields of the current cycle
    att, chan,                              \* attachedTo; the cycle each member's attached callback belongs to, 0 for none
    ipc, icyc, iat, tgt, task,              \* initialize() calls; tgt: the cycle an attach is being made for
    spc, scyc, sends, sby,                  \* shutdown() calls; sby: the member thread it was made from
    rst, rcyc, thr,                         \* the round of member shutdowns each call runs
    retired, closed, mon, taking,           \* lanes over, lanes closed, the closing monitor's holder and what it closes
    lane, emit,                             \* per cycle: what is queued, what is on its way to the owner
    evq, sent,                              \* a member's report whose callback has not run; how many were made
    owner,                                  \* the status the owner was told last
    up, slot, over, fails, ints, viol       \* history and budgets

chain  == <<cur, ended, running, state, mem, ret, initing, upSince>>
ichan  == <<att, chan>>
ivars  == <<ipc, icyc, iat, tgt, task>>
svars  == <<spc, scyc, sends, sby>>
rvars  == <<rst, rcyc, thr>>
lvars  == <<retired, closed, mon, taking>>
qvars  == <<lane, emit>>
evars  == <<evq, sent>>
gvars  == <<up, slot, over, fails, ints>>
vars   == <<chain, ichan, ivars, svars, rvars, lvars, qvars, evars, owner, gvars, viol>>

Sev(s) == CASE s = "READY" -> 0 [] s = "STALE" -> 1 [] s = "ERROR" -> 2 [] s = "NOT_READY" -> 3
Worst(f) == CHOOSE s \in {"READY", "STALE", "ERROR", "NOT_READY"} :
                (\E i \in Members : f[i] = s) /\ \A i \in Members : Sev(f[i]) <= Sev(s)

IsEnded(c) == c \in ended
\* No shutdown() from cycle c up to now.
Unbroken(c) == \A d \in c..cur : d \notin ended

Init ==
    /\ cur = 0 /\ ended = {} /\ running = FALSE /\ state = "NOT_READY"
    /\ mem = [i \in Members |-> "NOT_READY"] /\ ret = [i \in Members |-> FALSE]
    /\ initing = 0 /\ upSince = [i \in Members |-> FALSE]
    /\ att = [i \in Members |-> FALSE] /\ chan = [i \in Members |-> 0]
    /\ ipc = [x \in Inits |-> "none"] /\ icyc = [x \in Inits |-> 0] /\ iat = [x \in Inits |-> 0]
    /\ tgt = [x \in Inits |-> 0] /\ task = [x \in Inits |-> None]
    /\ spc = [y \in Shuts |-> "none"] /\ scyc = [y \in Shuts |-> 0] /\ sends = [y \in Shuts |-> FALSE]
    /\ sby = [y \in Shuts |-> <<0, 0>>]
    /\ rst = [z \in Callers |-> "none"] /\ rcyc = [z \in Callers |-> 0] /\ thr = [z \in Callers |-> None]
    /\ retired = {} /\ closed = {} /\ mon = 0 /\ taking = {}
    /\ lane = [c \in Cycles |-> <<>>] /\ emit = [c \in Cycles |-> "none"]
    /\ evq = [i \in Members |-> NoEvent] /\ sent = 0
    /\ owner = "NOT_READY"
    /\ up = [i \in Members |-> FALSE] /\ slot = [i \in Members |-> "NOT_READY"]
    /\ over = 0 /\ fails = 0 /\ ints = 0
    /\ viol = {}

Max(a, b) == IF a > b THEN a ELSE b

\* An initialize() ends. Only its members' calls that still run are left of it.
Left(t) == [i \in Members |-> IF t[i] \in {"running", "up"} THEN t[i] ELSE "none"]
Ended(x, how, t) ==
    /\ ipc' = [ipc EXCEPT ![x] = how] /\ icyc' = [icyc EXCEPT ![x] = 0] /\ task' = [task EXCEPT ![x] = Left(t)]

Flag(b, name) == viol' = IF b THEN viol \cup {name} ELSE viol

----------------------------------------------------------------------------
(* Rounds of member shutdowns *)

StartRound(z, c, due) ==
    /\ rst' = [rst EXCEPT ![z] = IF due = {} THEN "none" ELSE "members"]
    /\ rcyc' = [rcyc EXCEPT ![z] = IF due = {} THEN 0 ELSE c]
    /\ thr' = [thr EXCEPT ![z] = [i \in Members |-> IF i \in due THEN "wait" ELSE "none"]]

\* claim, for a cycle that has not ended.
EndCycle(z) ==
    /\ ended' = ended \cup {cur}
    /\ running' = FALSE /\ state' = "NOT_READY"
    /\ retired' = retired \cup {cur}
    /\ chan' = [i \in Members |-> IF att[i] THEN 0 ELSE chan[i]]
    /\ att' = [i \in Members |-> FALSE]
    /\ owner' = "NOT_READY"
    /\ mem' = [i \in Members |-> "NOT_READY"] /\ ret' = [i \in Members |-> FALSE]  \* nothing reads them any more
    /\ initing' = 0
    /\ StartRound(z, cur, Members)
    /\ UNCHANGED <<cur, upSince>>

\* claim, for one that has: only the members that came up since.
ClaimUp(z, due) ==
    /\ upSince' = [i \in Members |-> upSince[i] /\ i \notin due]
    /\ StartRound(z, cur, due)
    /\ UNCHANGED <<cur, ended, running, state, mem, ret, initing, ichan, retired, owner, viol>>

InProgress(x) == ipc[x] \notin {"none", "ok", "threw"}

InTurn(i) == \E z \in Callers : thr[z][i] = "in"

MemberShutEnter(z, i) ==
    /\ rst[z] = "members" /\ thr[z][i] = "wait"
    /\ ~InTurn(i)
    /\ thr' = [thr EXCEPT ![z][i] = "in"]
    /\ upSince' = [upSince EXCEPT ![i] = FALSE]
    /\ UNCHANGED <<cur, ended, running, state, mem, ret, initing, ichan, ivars, svars, rst, rcyc, lvars, qvars, evars,
                   owner, up, slot, over, fails, ints, viol>>

MemberShutReturn(z, i) ==
    /\ thr[z][i] = "in" /\ i \notin Hangs
    /\ \A y \in Shuts : sby[y] = <<z, i>> => spc[y] = "done"
    /\ thr' = [thr EXCEPT ![z][i] = "done"]
    /\ up' = [up EXCEPT ![i] = FALSE]
    /\ UNCHANGED <<chain, ichan, ivars, svars, rst, rcyc, lvars, qvars, evars, owner, slot, over, fails, ints, viol>>

\* Past closeRetiredLanes: a round is over with it, an initialize() goes on to attach its members.
AfterLanes(z) ==
    /\ IF rst[z] /= "none"
       THEN /\ rst' = [rst EXCEPT ![z] = "none"] /\ rcyc' = [rcyc EXCEPT ![z] = 0]
            /\ thr' = [thr EXCEPT ![z] = None]
            /\ IF z \in Inits THEN Ended(z, "threw", task[z]) ELSE UNCHANGED <<ipc, icyc, task>>
            /\ UNCHANGED <<iat, tgt, over>>
       ELSE /\ ipc' = [ipc EXCEPT ![z] = "attach"] /\ iat' = [iat EXCEPT ![z] = 1]
            /\ over' = Max(over, icyc[z] - 1)
            /\ UNCHANGED <<rvars, icyc, tgt, task>>
    /\ UNCHANGED <<chain, ichan, svars, qvars, evars, owner, up, slot, fails, ints, viol>>

AtLanes(z) ==
    \/ rst[z] = "members" /\ \A i \in Members : thr[z][i] \in {"none", "done"}
    \/ z \in Inits /\ ipc[z] = "begun"
Empty(c) == lane[c] = <<>> /\ emit[c] = "none"

\* closeRetiredLanes when nothing is left in a lane that is over: one step, as nothing else can tell.
LanesSkip(z) ==
    /\ AtLanes(z) /\ mon = 0 /\ \A c \in retired : Empty(c)
    /\ closed' = closed \cup retired /\ retired' = {}
    /\ AfterLanes(z)
    /\ UNCHANGED <<mon, taking>>

\* Otherwise its first half: the monitor, and the lanes that are over.
LanesTake(z) ==
    /\ AtLanes(z) /\ mon = 0 /\ \E c \in retired : ~Empty(c)
    /\ IF rst[z] /= "none" THEN rst' = [rst EXCEPT ![z] = "lanes"] /\ UNCHANGED ipc
                           ELSE ipc' = [ipc EXCEPT ![z] = "lanes"] /\ UNCHANGED rst
    /\ mon' = z /\ taking' = retired /\ retired' = {}
    /\ UNCHANGED <<chain, ichan, icyc, iat, tgt, task, svars, rcyc, thr, closed, qvars, evars, owner, gvars, viol>>

\* Second half: each has nothing left.
LanesClosed(z) ==
    /\ mon = z
    /\ \A c \in taking : Empty(c)
    /\ mon' = 0 /\ taking' = {} /\ closed' = closed \cup taking
    /\ AfterLanes(z)
    /\ UNCHANGED retired

----------------------------------------------------------------------------
(* shutdown() *)

\* The call, and its claim. One made on the thread of a member's own shutdown() does nothing.
ShutCall(y, from) ==
    /\ spc[y] = "none" /\ cur > 0
    /\ \A w \in Shuts : w < y => spc[w] /= "none"
    /\ from /= <<0, 0>> => Reentrant /\ thr[from[1]][from[2]] = "in"
    /\ IF from /= <<0, 0>>
       THEN /\ spc' = [spc EXCEPT ![y] = "done"]
            /\ UNCHANGED <<chain, ichan, scyc, sends, sby, rvars, retired, owner, viol>>
       ELSE /\ spc' = [spc EXCEPT ![y] = "active"]
            /\ scyc' = [scyc EXCEPT ![y] = cur] /\ sby' = [sby EXCEPT ![y] = from]
            /\ sends' = [sends EXCEPT ![y] = ~IsEnded(cur)]
            /\ IF IsEnded(cur) THEN ClaimUp(y, {i \in Members : upSince[i]}) ELSE EndCycle(y) /\ UNCHANGED viol
    /\ UNCHANGED <<ivars, closed, mon, taking, qvars, evars, gvars>>

\* The rounds a shutdown() of cycle c waits for.
RoundsFor(c) == {z \in Callers : rst[z] /= "none" /\ rcyc[z] <= c}
DueAgain(y) == IF ~sends[y] /\ cur = scyc[y] /\ IsEnded(cur) THEN {i \in Members : upSince[i]} ELSE {}

\* Its own round is over: it looks for members that came up since, or returns once no round it waits for is running.
ShutAgain(y) ==
    /\ spc[y] = "active" /\ rst[y] = "none" /\ DueAgain(y) /= {}
    /\ ClaimUp(y, DueAgain(y))
    /\ UNCHANGED <<ivars, svars, closed, mon, taking, qvars, evars, gvars>>

MayReturn(y) == DueAgain(y) = {} /\ RoundsFor(scyc[y]) = {}
ShutReturn(y) ==
    /\ spc[y] = "active" /\ rst[y] = "none"
    /\ MayReturn(y)
    /\ spc' = [spc EXCEPT ![y] = "done"]
    /\ Flag(\E z \in Callers, i \in Members : rcyc[z] \in 1..scyc[y] /\ thr[z][i] \in {"wait", "in"}, "EarlyReturn")
    /\ scyc' = [scyc EXCEPT ![y] = 0] /\ sends' = [sends EXCEPT ![y] = FALSE] /\ sby' = [sby EXCEPT ![y] = <<0, 0>>]
    /\ over' = Max(over, scyc[y])
    /\ UNCHANGED <<chain, ichan, ivars, rvars, lvars, qvars, evars, owner, up, slot, fails, ints>>

----------------------------------------------------------------------------
(* initialize() *)

Begin(x) ==
    /\ ipc[x] = "none" /\ \A w \in Inits : w < x => ipc[w] /= "none"
    /\ OwnerWaits => /\ \A y \in Shuts : spc[y] /= "active"
                     /\ \A z \in Callers : rst[z] = "none"
    /\ LET new == cur = 0 \/ IsEnded(cur) \/ initing = 0
       IN  /\ cur' = IF new THEN cur + 1 ELSE cur
           /\ initing' = IF new THEN 1 ELSE initing + 1
           /\ IF new
              THEN /\ running' = FALSE /\ state' = "NOT_READY"
                   /\ mem' = [i \in Members |-> "NOT_READY"] /\ ret' = [i \in Members |-> FALSE]
                   /\ upSince' = [i \in Members |-> FALSE]
                   /\ chan' = [i \in Members |-> IF att[i] THEN 0 ELSE chan[i]]
                   /\ att' = [i \in Members |-> FALSE]
                   /\ retired' = retired \cup ({cur} \ (closed \cup taking \cup {0}))
                   /\ slot' = [i \in Members |-> "NOT_READY"]
                   /\ owner' = "NOT_READY"
              ELSE UNCHANGED <<running, state, mem, ret, upSince, ichan, retired, slot, owner>>
    /\ icyc' = [icyc EXCEPT ![x] = cur']
    /\ ipc' = [ipc EXCEPT ![x] = "begun"]
    /\ UNCHANGED <<ended, iat, tgt, task, svars, rvars, closed, mon, taking, qvars, evars, up, over, fails, ints, viol>>

NextMember(x) ==
    IF iat[x] < N THEN /\ iat' = [iat EXCEPT ![x] = @ + 1] /\ ipc' = [ipc EXCEPT ![x] = "attach"] /\ UNCHANGED task
    ELSE /\ iat' = [iat EXCEPT ![x] = 0] /\ ipc' = [ipc EXCEPT ![x] = "await"]
         /\ task' = [task EXCEPT ![x] = [i \in Members |-> "queued"]]

AttachRest == UNCHANGED <<chain, icyc, svars, rvars, lvars, qvars, evars, owner, gvars, viol>>

\* Nothing to do, as the chain is shut down or has the member already, or the SDK refuses: something holds the channel.
AttachSkip(x) ==
    /\ \/ ipc[x] = "attach" /\ (IsEnded(cur) \/ att[iat[x]])
       \/ ipc[x] = "aimed" /\ chan[iat[x]] /= 0
    /\ NextMember(x)
    /\ tgt' = [tgt EXCEPT ![x] = 0]
    /\ UNCHANGED ichan /\ AttachRest

\* Under `lock`: the cycle the callback will belong to, the current one, whichever call this is.
AttachAim(x) ==
    /\ ipc[x] = "attach"
    /\ ~IsEnded(cur) /\ ~att[iat[x]]
    /\ tgt' = [tgt EXCEPT ![x] = cur]
    /\ ipc' = [ipc EXCEPT ![x] = "aimed"]
    /\ UNCHANGED <<ichan, iat, task>> /\ AttachRest

\* The SDK's attach, outside `lock`: by now the cycle may be over.
AttachTake(x) ==
    /\ ipc[x] = "aimed" /\ chan[iat[x]] = 0
    /\ chan' = [chan EXCEPT ![iat[x]] = tgt[x]]
    /\ ipc' = [ipc EXCEPT ![x] = "took"]
    /\ UNCHANGED <<att, iat, tgt, task>> /\ AttachRest

\* Under `lock`: recorded, or released and tried again when the cycle it was made for is over.
AttachRecord(x) ==
    /\ ipc[x] = "took"
    /\ LET i == iat[x]
           late == tgt[x] /= cur \/ IsEnded(cur)
       IN  IF late
           THEN /\ chan' = [chan EXCEPT ![i] = 0] /\ ipc' = [ipc EXCEPT ![x] = "attach"] /\ UNCHANGED <<att, iat, task>>
           ELSE /\ att' = [att EXCEPT ![i] = TRUE] /\ NextMember(x) /\ UNCHANGED chan
    /\ tgt' = [tgt EXCEPT ![x] = 0]
    /\ AttachRest

\* A member that waited for a thread is refused once its call's cycle has ended.
MemberStart(x, i) ==
    /\ task[x][i] = "queued"
    /\ task' = [task EXCEPT ![x][i] = IF IsEnded(icyc[x]) THEN "refused" ELSE "running"]
    /\ Flag(IsEnded(icyc[x]) /\ task'[x][i] = "running", "InitAfterShutdown")
    /\ UNCHANGED <<chain, ichan, ipc, icyc, iat, tgt, svars, rvars, lvars, qvars, evars, owner, gvars>>

\* The member's own initialize() has returned; the chain has yet to note it.
MemberUp(x, i) ==
    /\ task[x][i] = "running"
    /\ task' = [task EXCEPT ![x][i] = "up"]
    /\ up' = [up EXCEPT ![i] = TRUE]
    /\ UNCHANGED <<chain, ichan, ipc, icyc, iat, tgt, svars, rvars, lvars, qvars, evars, owner, slot, over, fails, ints, viol>>

MemberNoted(x, i) ==
    /\ task[x][i] = "up"
    /\ task' = [task EXCEPT ![x][i] = IF InProgress(x) THEN "ok" ELSE "none"]
    /\ upSince' = [upSince EXCEPT ![i] = @ \/ IsEnded(cur)]
    /\ IF icyc[x] = cur /\ ~IsEnded(cur) /\ ~ret[i]
       THEN /\ ret' = [ret EXCEPT ![i] = TRUE] /\ mem' = [mem EXCEPT ![i] = "READY"]
            /\ slot' = [slot EXCEPT ![i] = "READY"]
       ELSE UNCHANGED <<ret, mem, slot>>
    /\ UNCHANGED <<cur, ended, running, state, initing, ichan, ipc, icyc, iat, tgt, svars, rvars, lvars, qvars, evars, owner,
                   up, over, fails, ints, viol>>

MemberFails(x, i) ==
    /\ task[x][i] = "running" /\ fails < MaxFails
    /\ fails' = fails + 1
    /\ task' = [task EXCEPT ![x][i] = IF InProgress(x) THEN "failed" ELSE "none"]
    /\ UNCHANGED <<chain, ichan, ipc, icyc, iat, tgt, svars, rvars, lvars, qvars, evars, owner, up, slot, over, ints, viol>>

\* The catch in initialize(): it ends its own cycle, unless something else has.
FailInit(x, t) ==
    IF icyc[x] = cur /\ ~IsEnded(cur)
    THEN EndCycle(x) /\ Flag(icyc[x] /= cur, "EndedByOther") /\ ipc' = [ipc EXCEPT ![x] = "failing"] /\ task' = [task EXCEPT ![x] = Left(t)] /\ UNCHANGED icyc
    ELSE Ended(x, "threw", t) /\ UNCHANGED <<chain, ichan, rvars, retired, owner, viol>>

FailRest == UNCHANGED <<svars, closed, mon, taking, qvars, evars, up, slot, over>>

InitFails(x) ==
    /\ ipc[x] = "await"
    /\ \A i \in Members : task[x][i] \in {"ok", "failed", "refused"}
    /\ \E i \in Members : task[x][i] /= "ok"
    /\ FailInit(x, task[x])
    /\ UNCHANGED <<iat, tgt, fails, ints>> /\ FailRest

\* Before a member starts: reading a member's metadata throws, or the pool gets no thread.
StartFails(x) ==
    /\ ipc[x] = "await" /\ fails < MaxFails
    /\ \A i \in Members : task[x][i] = "queued"
    /\ fails' = fails + 1
    /\ FailInit(x, task[x])
    /\ UNCHANGED <<iat, tgt, ints>> /\ FailRest

\* invokeAll stops waiting: a member that has not started never will, one that runs is left to itself.
InitInterrupted(x) ==
    /\ ipc[x] = "await" /\ ints < MaxInterrupts
    /\ \E i \in Members : task[x][i] \in {"queued", "running", "up"}
    /\ ints' = ints + 1
    /\ FailInit(x, task[x])
    /\ UNCHANGED <<iat, tgt, fails>> /\ FailRest

InitDone(x) ==
    /\ ipc[x] = "await" /\ \A i \in Members : task[x][i] = "ok"
    /\ LET overtaken == IsEnded(icyc[x])
           how == IF overtaken THEN "threw" ELSE "ok"
       IN  /\ Ended(x, how, task[x])
           /\ IF how = "threw" THEN UNCHANGED <<running, state, initing, owner>>
              ELSE /\ initing' = initing - 1
                   /\ IF running THEN UNCHANGED <<running, state, owner>>
                      ELSE running' = TRUE /\ state' = Worst(mem) /\ owner' = Worst(mem)
           /\ Flag(overtaken /\ how = "ok", "OvertakenReturned")
    /\ UNCHANGED <<cur, ended, mem, ret, upSince, ichan, iat, tgt, svars, rvars, lvars, qvars, evars, gvars>>

----------------------------------------------------------------------------
(* Events *)

\* The SDK picks the callback here. A member reports its next event once the callback of the last has run.
Report(i, k) ==
    /\ evq[i] = NoEvent /\ chan[i] /= 0 /\ sent < MaxEvents
    /\ evq' = [evq EXCEPT ![i] = [c |-> chan[i], k |-> k]]
    /\ sent' = sent + 1
    /\ UNCHANGED <<chain, ichan, ivars, svars, rvars, lvars, qvars, owner, gvars, viol>>

Counts(c, i) == c = cur /\ ~IsEnded(cur) /\ ret[i]
ConfigCounts(c) == Unbroken(c)
ConfigLane == cur

\* onChildEvent, one block on `lock`.
Callback(i) ==
    /\ evq[i] /= NoEvent
    /\ evq' = [evq EXCEPT ![i] = NoEvent]
    /\ LET c == evq[i].c
           k == evq[i].k
       IN  IF k = "CONFIG"
           THEN /\ IF ConfigCounts(c)
                   THEN lane' = [lane EXCEPT ![ConfigLane] = Append(@, k)] /\ Flag(ConfigLane \in closed, "ClosedLane")
                   ELSE UNCHANGED lane /\ Flag(Unbroken(c), "ConfigLost")
                /\ UNCHANGED <<mem, state, slot>>
           ELSE /\ slot' = IF c = cur /\ ~IsEnded(cur) THEN [slot EXCEPT ![i] = k] ELSE slot
                /\ IF Counts(c, i)
                   THEN LET now  == [mem EXCEPT ![i] = k]
                            next == Worst(now)
                        IN  /\ mem' = now
                            /\ Flag(c /= cur, "CrossCycle")
                            /\ IF running /\ next /= state
                               THEN state' = next /\ lane' = [lane EXCEPT ![cur] = Append(@, next)]
                               ELSE UNCHANGED <<state, lane>>
                   ELSE UNCHANGED <<mem, state, lane, viol>>
    /\ UNCHANGED <<cur, ended, running, ret, initing, upSince, ichan, ivars, svars, rvars, lvars, emit, sent, owner, up,
                   over, fails, ints>>

Due(c, k) == Unbroken(c) /\ (k = "CONFIG" \/ c = cur)

\* The lane's thread: its check under `lock`, then the emission, which it waits for.
LaneCheck(c) ==
    /\ lane[c] /= <<>> /\ emit[c] = "none"
    /\ lane' = [lane EXCEPT ![c] = Tail(@)]
    /\ emit' = [emit EXCEPT ![c] = IF Due(c, Head(lane[c])) THEN Head(lane[c]) ELSE "none"]
    /\ LET config == Head(lane[c]) = "CONFIG"
           wanted == Unbroken(c) /\ (config \/ c = cur)
           viols  == (IF wanted /\ config /\ emit'[c] = "none" THEN {"ConfigLost"} ELSE {})
                       \cup (IF ~wanted /\ emit'[c] /= "none" THEN {"StaleEmission"} ELSE {})
       IN  viol' = viol \cup viols
    /\ UNCHANGED <<chain, ichan, ivars, svars, rvars, lvars, evars, owner, gvars>>

\* `over`: a shutdown() of that cycle or a later one has returned, or an initialize() after it has begun to attach.
OverFor(c) == c <= over \/ c \in closed

Deliver(c) ==
    /\ emit[c] /= "none"
    /\ emit' = [emit EXCEPT ![c] = "none"]
    /\ owner' = IF emit[c] = "CONFIG" THEN owner ELSE emit[c]
    /\ Flag(OverFor(c), "LateDelivery")
    /\ UNCHANGED <<chain, ichan, ivars, svars, rvars, lvars, lane, evars, gvars>>

----------------------------------------------------------------------------
\* Every call has ended, or waits for a member that hangs.
Quiet ==
    /\ \A x \in Inits : ~InProgress(x) /\ \A i \in Members : task[x][i] \notin {"running", "up"}
    /\ \A y \in Shuts : spc[y] /= "active"
    /\ \A z \in Callers : rst[z] = "none"
    /\ \A i \in Members : evq[i] = NoEvent
    /\ \A c \in Cycles : lane[c] = <<>> /\ emit[c] = "none"
Stuck == Hangs /= {} /\ \E z \in Callers, i \in Hangs : thr[z][i] = "in"
Done == (Quiet \/ Stuck) /\ UNCHANGED vars

\* What the chain, its members and the lanes do by themselves.
Step ==
    \/ \E z \in Callers, i \in Members : MemberShutEnter(z, i) \/ MemberShutReturn(z, i)
    \/ \E z \in Callers : LanesSkip(z) \/ LanesTake(z) \/ LanesClosed(z)
    \/ \E y \in Shuts : ShutAgain(y) \/ ShutReturn(y)
    \/ \E x \in Inits : AttachSkip(x) \/ AttachAim(x) \/ AttachTake(x) \/ AttachRecord(x) \/ InitFails(x) \/ InitDone(x)
    \/ \E x \in Inits, i \in Members : MemberStart(x, i) \/ MemberUp(x, i) \/ MemberNoted(x, i)
    \/ \E i \in Members : Callback(i)
    \/ \E c \in Cycles : LaneCheck(c) \/ Deliver(c)

Next ==
    \/ Step
    \/ \E x \in Inits : Begin(x) \/ StartFails(x) \/ InitInterrupted(x)
    \/ \E x \in Inits, i \in Members : MemberFails(x, i)
    \/ \E y \in Shuts : ShutCall(y, <<0, 0>>) \/ \E z \in Callers, i \in Members : ShutCall(y, <<z, i>>)
    \/ \E i \in Members, k \in Kinds : Report(i, k)
    \/ Done

Spec == Init /\ [][Next]_vars

----------------------------------------------------------------------------
(* Invariants *)

NoAttaching == \A x \in Inits : ipc[x] \notin {"begun", "lanes", "attach", "aimed", "took"}

NotReadyAfterShutdown == IsEnded(cur) => ~running /\ state = "NOT_READY"
OvertakenInitFails == "OvertakenReturned" \notin viol
NoInitAfterShutdown == "InitAfterShutdown" \notin viol
\* A channel this chain holds is recorded or about to be, for the current cycle.
RecordedMeansHeld == \A i \in Members : att[i] => chan[i] = cur /\ ~IsEnded(cur)
ChannelsReleased == NoAttaching /\ cur > 0 /\ IsEnded(cur) => \A i \in Members : chan[i] = 0
AttachedWhileRunning == NoAttaching /\ running => \A i \in Members : att[i]
\* A member left up by a shutdown() is one the next will reach.
LeftUpIsKnown == Quiet /\ cur > 0 /\ IsEnded(cur) => \A i \in Members : up[i] => upSince[i]
ShutdownReturnsAfterMembers == "EarlyReturn" \notin viol
OnlyOwnFailureEnds == "EndedByOther" \notin viol
FailedInitHasShutDown == Quiet /\ cur > 0 /\ ~running => IsEnded(cur)
NoStaleEmission == "StaleEmission" \notin viol
OneShutdownAtATime == \A i \in Members : Cardinality({z \in Callers : thr[z][i] = "in"}) <= 1
\* Needs OwnerWaits.
ReadyMeansMembersUp == Quiet /\ running => \A i \in Members : up[i]
AggregateMatches == state = IF running THEN Worst(mem) ELSE "NOT_READY"
MemberStatusFollowsEvents == cur > 0 /\ ~IsEnded(cur) => \A i \in Members : ret[i] => mem[i] = slot[i]
OwnerSeesStatus == running /\ lane[cur] = <<>> /\ emit[cur] = "none" => owner = state
NoLateDelivery == "LateDelivery" \notin viol
NoCrossCycleEvent == "CrossCycle" \notin viol
ConfigKept == viol \cap {"ConfigLost", "ClosedLane"} = {}

TypeOK ==
    /\ cur \in 0..MaxInits /\ ended \subseteq 1..cur /\ initing \in 0..MaxInits
    /\ tgt \in [Inits -> 0..cur] /\ chan \in [Members -> 0..cur] /\ mon \in 0..(MaxInits + MaxShuts)
    /\ closed \subseteq 1..cur /\ retired \subseteq 1..cur /\ closed \cap {cur} \subseteq ended

----------------------------------------------------------------------------
(* Progress: every member's shutdown() starts, whatever another's does. *)
LiveSpec == Spec /\ WF_vars(Step)
EveryMemberShutdownStarts == \A z \in Callers, i \in Members \ Hangs : (thr[z][i] = "wait") ~> (thr[z][i] /= "wait")
==============================================================================
