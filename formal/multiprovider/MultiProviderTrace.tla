------------------------- MODULE MultiProviderTrace -------------------------
(* Does a recorded run of one multi-provider chain take steps MultiProvider allows, in that order, and end as the run
   observed?

   A trace is the sequence of steps a test run took (trace_labels.py derives them from the chain's probe points, the
   events its owner received and the test's last observations). A record names its cycle and member, never the call,
   so TLC tries each call that could have taken it. AttachAim, AttachTake, LanesTake and Report have no record and are
   taken freely between two records. Two steps may run ahead of the record that reports them: an attach the SDK
   refused, and a member's return that another record shows to be older than it is. `owed` holds them until their
   records arrive. The last record, End, carries what the run observed once it was over. The trace is accepted when
   some behaviour reaches its end: TLC reports `TraceNotDone` violated, which validate.py reads as acceptance. *)
EXTENDS MultiProvider, Json

CONSTANT TraceFile

Trace == ndJsonDeserialize(TraceFile)

VARIABLES
    i,      \* records taken
    owed,   \* steps taken whose record has not arrived
    calls,  \* shutdown() calls each member received
    told,   \* the last status delivered to the owner, "" before one
    did     \* the model action the last step took, for the coverage

Rec == Trace[i + 1]
Is(a) == i < Len(Trace) /\ Trace[i + 1].action = a
C == Rec.cycle
M == Rec.member

(* The records after this one that are `a` for member `m`. *)
Later(a, m) == {j \in (i + 1)..Len(Trace) : Trace[j].action = a /\ Trace[j].member = m}

(* A member's call goes on after its initialize() has, and then has no cycle: that cycle is over. *)
CallIn(x) == icyc[x] = C \/ (icyc[x] = 0 /\ C \in ended)

Elements(s) == {s[k] : k \in DOMAIN s}
Waiting(z) == {m \in Members : thr'[z][m] = "wait"}

(* The chain's status after the step, as the record read it. *)
Shown == state' = Rec.status

Took(name) == did' = name
Record == i' = i + 1
Free == i' = i
Keep == UNCHANGED <<owed, calls, told>>

----------------------------------------------------------------------------
(* Steps with no record *)

FreeAim == \E x \in Inits : AttachAim(x) /\ Took("AttachAim") /\ Free /\ Keep
FreeTake == \E x \in Inits : AttachTake(x) /\ Took("AttachTake") /\ Free /\ Keep
FreeLanesTake == \E z \in Callers : LanesTake(z) /\ Took("LanesTake") /\ Free /\ Keep

(* The callback the SDK picks is the one of the member's next event record. *)
FreeReport ==
    \E m \in Members :
        LET next == {j \in (i + 1)..Len(Trace) : Trace[j].action = "ChainEvent" /\ Trace[j].member = m}
        IN  /\ next # {}
            /\ LET r == Trace[CHOOSE j \in next : \A k \in next : j <= k]
               IN  chan[m] = r.cycle /\ Report(m, r.kind)
            /\ Took("Report") /\ Free /\ Keep

FreeRefusal ==
    \E x \in Inits :
        /\ ipc[x] = "aimed" /\ chan[iat[x]] # 0
        /\ \E j \in Later("ChainNotAttached", iat[x]) : Trace[j].refused /\ Trace[j].cycle = tgt[x]
        /\ AttachSkip(x)
        /\ owed' = owed \cup {<<"refused", x, iat[x], tgt[x]>>}
        /\ Took("AttachSkip") /\ Free /\ UNCHANGED <<calls, told>>

(* A member's shutdown() that returns is recorded at once; the return of its initialize() may have happened before it
   and be recorded after. *)
FreeUp ==
    /\ Is("ChainMemberShutdown") /\ Rec.returned
    /\ \E x \in Inits :
        /\ \E j \in Later("ChainMemberReturned", M) : Trace[j].ok
        /\ MemberUp(x, M)
        /\ owed' = owed \cup {<<"up", x, M, icyc[x]>>}
    /\ Took("MemberUp") /\ Free /\ UNCHANGED <<calls, told>>

----------------------------------------------------------------------------
(* initialize() *)

TBegin ==
    /\ Is("ChainBegin")
    /\ \E x \in Inits : Begin(x)
    /\ cur' = C
    /\ (cur' = cur) = Rec.joined
    /\ Shown
    /\ Took("Begin") /\ Record /\ Keep

TAttached ==
    /\ Is("ChainAttached")
    /\ \E x \in Inits :
        /\ iat[x] = M
        /\ tgt[x] = C
        /\ AttachRecord(x)
        /\ (iat'[x] # M) = Rec.kept
    /\ Shown
    /\ Took("AttachRecord") /\ Record /\ Keep

(* Nothing to do: the chain has ended, or has the member. *)
TNotNeeded ==
    /\ Is("ChainNotAttached") /\ ~Rec.refused
    /\ cur = C
    /\ \E x \in Inits : ipc[x] = "attach" /\ iat[x] = M /\ AttachSkip(x)
    /\ Shown
    /\ Took("AttachSkip") /\ Record /\ Keep

TRefused ==
    /\ Is("ChainNotAttached") /\ Rec.refused
    /\ \E o \in owed : o[1] = "refused" /\ o[3] = M /\ o[4] = C /\ owed' = owed \ {o}
    /\ UNCHANGED vars
    /\ Shown
    /\ Took("none") /\ Record /\ UNCHANGED <<calls, told>>

TMemberStart ==
    /\ Is("ChainMemberStart")
    /\ \E x \in Inits :
        /\ icyc[x] = C
        /\ MemberStart(x, M)
        /\ (task'[x][M] = "refused") = Rec.refused
    /\ Shown
    /\ Took("MemberStart") /\ Record /\ Keep

(* A call an interrupt cancelled may still reach the check on its thread. *)
TLateRefusal ==
    /\ Is("ChainMemberStart") /\ Rec.refused
    /\ ints > 0
    /\ C \in ended
    /\ UNCHANGED vars
    /\ Shown
    /\ Took("none") /\ Record /\ Keep

TReturned ==
    /\ Is("ChainMemberReturned") /\ Rec.ok
    /\ \E x \in Inits : CallIn(x) /\ MemberUp(x, M)
    /\ Took("MemberUp") /\ Record /\ Keep

TReturnedAhead ==
    /\ Is("ChainMemberReturned") /\ Rec.ok
    /\ \E o \in owed : o[1] = "up" /\ o[3] = M /\ (o[4] = C \/ (o[4] = 0 /\ C \in ended)) /\ owed' = owed \ {o}
    /\ UNCHANGED vars
    /\ Took("none") /\ Record /\ UNCHANGED <<calls, told>>

TThrew ==
    /\ Is("ChainMemberReturned") /\ ~Rec.ok
    /\ \E x \in Inits : CallIn(x) /\ MemberFails(x, M)
    /\ Took("MemberFails") /\ Record /\ Keep

TNoted ==
    /\ Is("ChainMemberNoted")
    /\ \E x \in Inits : CallIn(x) /\ MemberNoted(x, M)
    /\ Shown
    /\ Took("MemberNoted") /\ Record /\ Keep

TInitEnd ==
    /\ Is("ChainInitEnd")
    /\ \E x \in Inits :
        /\ icyc[x] = C
        /\ InitDone(x)
        /\ (ipc'[x] = "ok") = Rec.ok
    /\ Shown
    /\ Took("InitDone") /\ Record /\ Keep

(* The claim of a failed initialize(): which of the three failures it was, the record does not say. *)
TFailed ==
    /\ Is("ChainClaim") /\ Rec.failed
    /\ \E x \in Inits :
        /\ icyc[x] = C
        /\ \/ ~Rec.interrupted /\ StartFails(x) /\ Took("StartFails")
           \/ InitFails(x) /\ Took("InitFails")
           \/ Rec.interrupted /\ InitInterrupted(x) /\ Took("InitInterrupted")
        /\ (ipc'[x] = "failing") = Rec.ends
        /\ Waiting(x) = Elements(Rec.members)
    /\ Shown
    /\ Record /\ Keep

----------------------------------------------------------------------------
(* shutdown() *)

TShutCall ==
    /\ Is("ChainClaim") /\ ~Rec.failed /\ ~Rec.again
    /\ \E y \in Shuts :
        /\ ShutCall(y, <<0, 0>>)
        /\ sends'[y] = Rec.ends
        /\ Waiting(y) = Elements(Rec.members)
    /\ cur = C
    /\ Shown
    /\ Took("ShutCall") /\ Record /\ Keep

TShutAgain ==
    /\ Is("ChainClaim") /\ Rec.again
    /\ \E y \in Shuts :
        /\ scyc[y] = C
        /\ ShutAgain(y)
        /\ Waiting(y) = Elements(Rec.members)
    /\ Shown
    /\ Took("ShutAgain") /\ Record /\ Keep

TShutReturn ==
    /\ Is("ChainShutdownReturned")
    /\ \E y \in Shuts : scyc[y] = C /\ ShutReturn(y)
    /\ Shown
    /\ Took("ShutReturn") /\ Record /\ Keep

TShutEnter ==
    /\ Is("ChainMemberShutdown") /\ ~Rec.returned
    /\ \E z \in Callers : rcyc[z] = C /\ MemberShutEnter(z, M)
    /\ Shown
    /\ calls' = [calls EXCEPT ![M] = @ + 1]
    /\ Took("MemberShutEnter") /\ Record /\ UNCHANGED <<owed, told>>

TShutLeave ==
    /\ Is("ChainMemberShutdown") /\ Rec.returned
    /\ \E z \in Callers : rcyc[z] = C /\ MemberShutReturn(z, M)
    /\ Shown
    /\ Took("MemberShutReturn") /\ Record /\ Keep

(* closeRetiredLanes, of a round of member shutdowns or of an initialize() that goes on to attach. *)
TLanes ==
    /\ Is("ChainLanesClosed")
    /\ \E z \in Callers :
        /\ IF Rec.round THEN rcyc[z] = C /\ rst[z] # "none"
           ELSE z \in Inits /\ icyc[z] = C /\ rst[z] = "none"
        /\ \/ LanesSkip(z) /\ Took("LanesSkip")
           \/ LanesClosed(z) /\ Took("LanesClosed")
    /\ Record /\ Keep

----------------------------------------------------------------------------
(* Events *)

TEvent ==
    /\ Is("ChainEvent")
    /\ evq[M] = [c |-> C, k |-> Rec.kind]
    /\ Callback(M)
    /\ Shown
    /\ Took("Callback") /\ Record /\ Keep

TEmit ==
    /\ Is("ChainEmit")
    /\ lane[C] # <<>>
    /\ Head(lane[C]) = Rec.kind
    /\ LaneCheck(C)
    /\ (emit'[C] # "none") = Rec.due
    /\ Shown
    /\ Took("LaneCheck") /\ Record /\ Keep

TDeliver ==
    /\ Is("Deliver")
    /\ \E c \in Cycles :
        /\ emit[c] = Rec.kind
        /\ Deliver(c)
    /\ told' = IF Rec.kind = "CONFIG" THEN told ELSE Rec.kind
    /\ Took("Deliver") /\ Record /\ UNCHANGED <<owed, calls>>

----------------------------------------------------------------------------
(* What the run observed. A negative count or flag is one it did not make. *)

TEnd ==
    /\ Is("End")
    /\ Quiet
    /\ owed = {}
    /\ state = Rec.status
    /\ told = Rec.owner
    /\ \A m \in Members : Rec.up[m] < 0 \/ (Rec.up[m] = 1) = up[m]
    /\ \A m \in Members : Rec.shutdowns[m] < 0 \/ Rec.shutdowns[m] = calls[m]
    /\ UNCHANGED vars
    /\ Took("none") /\ Record /\ Keep

TInit == Init /\ i = 0 /\ owed = {} /\ calls = [m \in Members |-> 0] /\ told = "" /\ did = "none"

TraceStep ==
    \/ FreeAim \/ FreeTake \/ FreeLanesTake \/ FreeReport \/ FreeRefusal \/ FreeUp
    \/ TBegin \/ TAttached \/ TNotNeeded \/ TRefused \/ TMemberStart \/ TLateRefusal
    \/ TReturned \/ TReturnedAhead \/ TThrew \/ TNoted \/ TInitEnd \/ TFailed
    \/ TShutCall \/ TShutAgain \/ TShutReturn \/ TShutEnter \/ TShutLeave \/ TLanes
    \/ TEvent \/ TEmit \/ TDeliver \/ TEnd

TraceSpec == TInit /\ [][TraceStep]_<<vars, i, owed, calls, told, did>>

(* Violated exactly when some behaviour of the model matches the whole trace. *)
TraceNotDone == i < Len(Trace)
==============================================================================
