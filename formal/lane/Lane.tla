-------------------------------- MODULE Lane --------------------------------
(***************************************************************************)
(* The ordered event lane (OrderedEmitter) of a wrapping provider, and the *)
(* OpenFeature SDK's API lock (1.23.0).                                    *)
(*                                                                         *)
(* A delegate emits; its own pool hands each emission to the wrapper's     *)
(* forwarder in any order unless the delegate awaits it.  The forwarder    *)
(* enqueues on the lane and returns.  The lane runs one emission at a      *)
(* time: owner.emit, which submits a task to the wrapper's cached emitter  *)
(* pool, then await().  Each such task takes the API's read lock, writes   *)
(* the slot state and wakes the lane.  Writers take the write lock:        *)
(* setProvider for its bind, a handler registration, and shutdown's        *)
(* prepare step; shutdown then closes the lane outside the lock, waiting   *)
(* a bounded time.  setProviderAndWait holds the write lock across an      *)
(* initialize() that awaits its own emission; the library never calls it.  *)
(*                                                                         *)
(* setProvider's bind installs a new state manager as the wrapper's        *)
(* listener and queues the SDK's init task, which calls initialize() only  *)
(* if that manager is still NOT_READY.  An emission the lane hands over    *)
(* after the bind reaches the new manager and moves it off NOT_READY, so   *)
(* the wrapper (ManagedProvider) holds its lane's emissions from the bind  *)
(* until that call has entered, checking the hold and capturing the        *)
(* listener in one step under its lock, and drops them while a shutdown    *)
(* has cancelled the call.  An emission the delegate reported before that *)
(* call entered is dropped too, however late its pool hands it over: the   *)
(* call supersedes it.  The wrapper tells by its epoch, replaced at the    *)
(* entry, which the callback attached then carries.                        *)
(*                                                                         *)
(* When that call returns, the SDK writes READY over whatever the slot     *)
(* reads.  A provider that states the status it came up with (a chain) has *)
(* that status enqueued when the call returns, so the lane also holds back *)
(* what was enqueued since the call started, until the write.              *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    N,                               \* how many events the delegate emits
    DelegateAwaits,                  \* the delegate awaits each emission before the next
    LibraryCallsSetProviderAndWait,  \* a writer holds the write lock across initialize() and the old provider's shutdown
    InitAwaitsEmission,              \* that initialize() emits and awaits the emission
    Gated                            \* the wrapper holds its emissions while a binding's initialize() is queued

Ev(k) == "e" \o ToString(k)          \* the delegate's k-th emission
Init0 == "init"                      \* the emission an initialize() under setProviderAndWait makes and awaits
Emissions == {Ev(k) : k \in 1..N} \cup {Init0}
Writers == {"setProvider", "addHandler"} \cup (IF LibraryCallsSetProviderAndWait THEN {"setProviderAndWait"} ELSE {})

Range(s) == {s[k] : k \in DOMAIN s}

(* --algorithm Lane
variables
    issued = <<>>,         \* the delegate's emissions, in the order it issued them
    inflight = {},         \* issued, not yet handed to the forwarder by the delegate's pool
    received = <<>>,       \* the order the forwarder received them in: the lane's enqueue order
    queue = <<>>,          \* the lane's FIFO
    laneCur = Init0,       \* the emission the lane's thread is running
    open = TRUE,           \* the lane accepts emissions (OrderedEmitter's state is not Closed)
    task = [e \in Emissions |-> "none"],  \* each emission's emitter task: "none", "lock", "done"
    slotWrites = <<>>,     \* the slot state writes, in order
    late = <<>>,           \* emissions enqueued once the lane was closed: a no-op, by design
    cutOff = <<>>,         \* emissions still queued when close()'s bound elapsed (shutdownNow)
    readers = 0,           \* holders of the API's read lock
    writer = "none",       \* the holder of the write lock
    waiting = {},          \* writers queued for the write lock
    listener = "old",      \* the state manager the wrapper's emissions reach: the registration's before the bind, then the new one
    target = [e \in Emissions |-> "none"],  \* the manager each emission captured when the lane handed it over
    epoch = "old",         \* the wrapper's epoch: replaced when the queued initialize() enters, or is refused there
    tag = [e \in Emissions |-> "none"],     \* the wrapper's epoch when the emission was reported
    before = [e \in Emissions |-> FALSE],   \* history: reported before the queued initialize() entered
    newState = "NOT_READY",  \* the new manager's state; any emission that reaches it moves it off NOT_READY
    binding = FALSE,       \* setProvider's bind has started and not yet recorded the call it queued
    entered = FALSE,       \* the queued initialize() has entered the wrapper (or been refused there, once cancelled)
    cancelled = FALSE,     \* a shutdown cancelled that call before it entered
    dropped = <<>>,        \* emissions the lane dropped while a cancelled call was queued
    initRead = "none",     \* the new manager's state as the SDK's init task read it
    running = FALSE,       \* the queued initialize() has started in the wrapper; stays TRUE once it has returned
    written = FALSE,       \* the SDK has written READY for it
    under = [e \in Emissions |-> FALSE],  \* enqueued since that call started, and before that write
    shut = FALSE,          \* a shutdown has reached the wrapper
    overwritten = FALSE;   \* the SDK's READY landed on a state such an emission had written

define
    \* ReentrantReadWriteLock, non-fair: a reader also waits while a writer is queued first.
    CanRead == writer = "none" /\ waiting = {}
    CanWrite == writer = "none" /\ readers = 0
    \* The lane cannot progress: its emission waits for the lock, whose holder is itself waiting.  Only then does close()'s
    \* bound elapse: the bound is long next to an uncontended emission (README.md, "What is outside the model").
    Stalled == /\ pc["lane"] = "LAwait" /\ pc[laneCur] = "ERead" /\ ~CanRead
               /\ writer = "setProviderAndWait" /\ pc[writer] \in {"WInit", "WClose"}
    \* The bind's call is queued: bound, not entered.
    Queued == listener = "new" /\ ~entered
    Held == Gated /\ (binding \/ (Queued /\ ~cancelled))
    Dropping == Gated /\ Queued /\ cancelled
    \* The emission follows the start of a call for which the SDK has yet to write READY.
    Unwritten(e) == under[e] /\ ~written
end define;

\* The delegate emits 1..N, awaiting each one if DelegateAwaits.
fair process Delegate = "delegate"
variable i = 1;
begin
  DIssue:
    while i <= N do
      issued := Append(issued, Ev(i));
      inflight := inflight \cup {Ev(i)};
      \* The callback attached now runs for this emission, whenever it runs.
      tag[Ev(i)] := epoch;
      before[Ev(i)] := ~entered;
  DAwait:
      await DelegateAwaits => Ev(i) \notin inflight;
      i := i + 1;
    end while;
end process;

\* The delegate's pool runs the forwarder for any emission it holds: the forwarder enqueues on the lane and returns.  An
\* enqueue on a closed lane is a no-op.
fair process Forwarder = "forwarder"
begin
  FForward:
    while pc["delegate"] # "Done" \/ inflight # {} do
      with e \in inflight do
        inflight := inflight \ {e};
        received := Append(received, e);
        under[e] := running /\ ~written;
        if open then queue := Append(queue, e) else late := Append(late, e) end if;
      end with;
    end while;
end process;

\* The lane's single thread: one emission at a time, owner.emit then await().  It stops once closed and drained.
fair process Lane = "lane"
begin
  LTake:
    while open \/ queue # <<>> do
      await queue # <<>>;
      laneCur := Head(queue);
      queue := Tail(queue);
  LEmit:
      \* Under the wrapper's lock: the hold is checked and the listener captured in one step.
      await ~Held;
      await ~Unwritten(laneCur) \/ shut;
      if Dropping \/ Unwritten(laneCur) \/ tag[laneCur] # epoch then
        task[laneCur] := "dropped";
        dropped := Append(dropped, laneCur);
      else
        target[laneCur] := listener;
        task[laneCur] := "lock";
      end if;
  LAwait:
      await task[laneCur] \in {"done", "dropped"};
    end while;
end process;

\* The wrapper's cached emitter pool: each emission's task takes the read lock, writes the slot state, submits the
\* handlers, releases the lock and wakes the lane.  A task never submitted ends unused once the lane has stopped.
fair process Emitter \in Emissions
begin
  EStart:
    either
      await task[self] = "lock";
    or
      await (task[self] = "none" /\ pc["lane"] = "Done") \/ task[self] = "dropped";
      goto Done;
    end either;
  ERead:
    await CanRead;
    readers := readers + 1;
  EWrite:
    slotWrites := Append(slotWrites, self);
    if target[self] = "new" then newState := "READY" end if;
    readers := readers - 1;
    task[self] := "done";
end process;

\* A writer of the API lock.  setProviderAndWait holds it across initialize(), which may emit and await the emission,
\* and across shutDownOld: the replaced wrapper's shutdown() closes its lane, waiting a bounded time.
fair process Writer \in Writers
begin
  WQueue:
    waiting := waiting \cup {self};
  WTake:
    await CanWrite;
    writer := self;
    waiting := waiting \ {self};
  WBody:
    if self = "setProvider" then
      \* bindSlot's last check, under the wrapper's lock: the hold starts.
      binding := TRUE;
  WBind:
      \* The SDK installs the new manager as the wrapper's listener and queues the init task.
      listener := "new";
  WRecord:
      \* The bound callback, under the same write lock: records the call, and ends the binding's own hold.
      binding := FALSE;
    elsif self = "setProviderAndWait" then
      if InitAwaitsEmission then
        received := Append(received, Init0);
        tag[Init0] := epoch;
        before[Init0] := ~entered;
        if open then queue := Append(queue, Init0) else late := Append(late, Init0) end if;
  WInit:
        await task[Init0] = "done" \/ Init0 \in Range(late) \/ Init0 \in Range(cutOff);
      end if;
  WClose:
      open := FALSE;
      either
        await queue = <<>> /\ pc["lane"] \in {"LTake", "Done"};
      or
        await Stalled;
        cutOff := cutOff \o queue;
        queue := <<>>;
      end either;
    end if;
  WRelease:
    writer := "none";
end process;

\* The SDK's init task for setProvider's bind, on its task executor, outside the API's lock: initialize() only if the new
\* manager is NOT_READY.  The call's entry into the wrapper, or its refusal there once cancelled, ends the hold.  Once it
\* has returned the SDK writes READY, in a step of its own; a call that is refused, or skipped, leads to no such write.
fair process InitTask = "inittask"
begin
  IRead:
    await listener = "new";
    initRead := newState;
    if newState = "NOT_READY" then
      entered := TRUE;
      epoch := "new";
      running := ~cancelled;
    end if;
    if newState # "NOT_READY" \/ cancelled then goto Done end if;
  IWrite:
    \* initialize() has returned, in the time between the two steps, and the SDK's task writes the state.
    overwritten := \E e \in Range(slotWrites) : under[e];
    newState := "READY";
    written := TRUE;
    \* Forgotten once it no longer matters, which keeps the state space small.
    under := [e \in Emissions |-> under[e] /\ e \in Range(dropped)];
end process;

\* OpenFeatureAPI.shutdown: the prepare step under the write lock, then, outside it, the wrapper's shutdown(), which
\* cancels a queued call and closes the lane: it waits for the lane to drain, or, once its bound elapses, drops what is
\* still queued.
fair process Shutdown = "shutdown"
begin
  SQueue:
    waiting := waiting \cup {"shutdown"};
  STake:
    await CanWrite;
    writer := "shutdown";
    waiting := waiting \ {"shutdown"};
  SRelease:
    writer := "none";
  SCancel:
    if Queued then cancelled := TRUE end if;
    shut := TRUE;
  SClose:
    open := FALSE;
  SWait:
    either
      await queue = <<>> /\ pc["lane"] \in {"LTake", "Done"};
    or
      await Stalled;
      cutOff := cutOff \o queue;
      queue := <<>>;
    end either;
end process;

end algorithm; *)
\* BEGIN TRANSLATION
VARIABLES pc, issued, inflight, received, queue, laneCur, open, task, 
          slotWrites, late, cutOff, readers, writer, waiting, listener, 
          target, epoch, tag, before, newState, binding, entered, cancelled, 
          dropped, initRead, running, written, under, shut, overwritten

(* define statement *)
CanRead == writer = "none" /\ waiting = {}
CanWrite == writer = "none" /\ readers = 0


Stalled == /\ pc["lane"] = "LAwait" /\ pc[laneCur] = "ERead" /\ ~CanRead
           /\ writer = "setProviderAndWait" /\ pc[writer] \in {"WInit", "WClose"}

Queued == listener = "new" /\ ~entered
Held == Gated /\ (binding \/ (Queued /\ ~cancelled))
Dropping == Gated /\ Queued /\ cancelled

Unwritten(e) == under[e] /\ ~written

VARIABLE i

vars == << pc, issued, inflight, received, queue, laneCur, open, task, 
           slotWrites, late, cutOff, readers, writer, waiting, listener, 
           target, epoch, tag, before, newState, binding, entered, cancelled, 
           dropped, initRead, running, written, under, shut, overwritten, i
        >>

ProcSet == {"delegate"} \cup {"forwarder"} \cup {"lane"} \cup (Emissions) \cup (Writers) \cup {"inittask"} \cup {"shutdown"}

Init == (* Global variables *)
        /\ issued = <<>>
        /\ inflight = {}
        /\ received = <<>>
        /\ queue = <<>>
        /\ laneCur = Init0
        /\ open = TRUE
        /\ task = [e \in Emissions |-> "none"]
        /\ slotWrites = <<>>
        /\ late = <<>>
        /\ cutOff = <<>>
        /\ readers = 0
        /\ writer = "none"
        /\ waiting = {}
        /\ listener = "old"
        /\ target = [e \in Emissions |-> "none"]
        /\ epoch = "old"
        /\ tag = [e \in Emissions |-> "none"]
        /\ before = [e \in Emissions |-> FALSE]
        /\ newState = "NOT_READY"
        /\ binding = FALSE
        /\ entered = FALSE
        /\ cancelled = FALSE
        /\ dropped = <<>>
        /\ initRead = "none"
        /\ running = FALSE
        /\ written = FALSE
        /\ under = [e \in Emissions |-> FALSE]
        /\ shut = FALSE
        /\ overwritten = FALSE
        (* Process Delegate *)
        /\ i = 1
        /\ pc = [self \in ProcSet |-> CASE self = "delegate" -> "DIssue"
                                        [] self = "forwarder" -> "FForward"
                                        [] self = "lane" -> "LTake"
                                        [] self \in Emissions -> "EStart"
                                        [] self \in Writers -> "WQueue"
                                        [] self = "inittask" -> "IRead"
                                        [] self = "shutdown" -> "SQueue"]

DIssue == /\ pc["delegate"] = "DIssue"
          /\ IF i <= N
                THEN /\ issued' = Append(issued, Ev(i))
                     /\ inflight' = (inflight \cup {Ev(i)})
                     /\ tag' = [tag EXCEPT ![Ev(i)] = epoch]
                     /\ before' = [before EXCEPT ![Ev(i)] = ~entered]
                     /\ pc' = [pc EXCEPT !["delegate"] = "DAwait"]
                ELSE /\ pc' = [pc EXCEPT !["delegate"] = "Done"]
                     /\ UNCHANGED << issued, inflight, tag, before >>
          /\ UNCHANGED << received, queue, laneCur, open, task, slotWrites, 
                          late, cutOff, readers, writer, waiting, listener, 
                          target, epoch, newState, binding, entered, cancelled, 
                          dropped, initRead, running, written, under, shut, 
                          overwritten, i >>

DAwait == /\ pc["delegate"] = "DAwait"
          /\ DelegateAwaits => Ev(i) \notin inflight
          /\ i' = i + 1
          /\ pc' = [pc EXCEPT !["delegate"] = "DIssue"]
          /\ UNCHANGED << issued, inflight, received, queue, laneCur, open, 
                          task, slotWrites, late, cutOff, readers, writer, 
                          waiting, listener, target, epoch, tag, before, 
                          newState, binding, entered, cancelled, dropped, 
                          initRead, running, written, under, shut, overwritten >>

Delegate == DIssue \/ DAwait

FForward == /\ pc["forwarder"] = "FForward"
            /\ IF pc["delegate"] # "Done" \/ inflight # {}
                  THEN /\ \E e \in inflight:
                            /\ inflight' = inflight \ {e}
                            /\ received' = Append(received, e)
                            /\ under' = [under EXCEPT ![e] = running /\ ~written]
                            /\ IF open
                                  THEN /\ queue' = Append(queue, e)
                                       /\ late' = late
                                  ELSE /\ late' = Append(late, e)
                                       /\ queue' = queue
                       /\ pc' = [pc EXCEPT !["forwarder"] = "FForward"]
                  ELSE /\ pc' = [pc EXCEPT !["forwarder"] = "Done"]
                       /\ UNCHANGED << inflight, received, queue, late, under >>
            /\ UNCHANGED << issued, laneCur, open, task, slotWrites, cutOff, 
                            readers, writer, waiting, listener, target, epoch, 
                            tag, before, newState, binding, entered, cancelled, 
                            dropped, initRead, running, written, shut, 
                            overwritten, i >>

Forwarder == FForward

LTake == /\ pc["lane"] = "LTake"
         /\ IF open \/ queue # <<>>
               THEN /\ queue # <<>>
                    /\ laneCur' = Head(queue)
                    /\ queue' = Tail(queue)
                    /\ pc' = [pc EXCEPT !["lane"] = "LEmit"]
               ELSE /\ pc' = [pc EXCEPT !["lane"] = "Done"]
                    /\ UNCHANGED << queue, laneCur >>
         /\ UNCHANGED << issued, inflight, received, open, task, slotWrites, 
                         late, cutOff, readers, writer, waiting, listener, 
                         target, epoch, tag, before, newState, binding, 
                         entered, cancelled, dropped, initRead, running, 
                         written, under, shut, overwritten, i >>

LEmit == /\ pc["lane"] = "LEmit"
         /\ ~Held
         /\ ~Unwritten(laneCur) \/ shut
         /\ IF Dropping \/ Unwritten(laneCur) \/ tag[laneCur] # epoch
               THEN /\ task' = [task EXCEPT ![laneCur] = "dropped"]
                    /\ dropped' = Append(dropped, laneCur)
                    /\ UNCHANGED target
               ELSE /\ target' = [target EXCEPT ![laneCur] = listener]
                    /\ task' = [task EXCEPT ![laneCur] = "lock"]
                    /\ UNCHANGED dropped
         /\ pc' = [pc EXCEPT !["lane"] = "LAwait"]
         /\ UNCHANGED << issued, inflight, received, queue, laneCur, open, 
                         slotWrites, late, cutOff, readers, writer, waiting, 
                         listener, epoch, tag, before, newState, binding, 
                         entered, cancelled, initRead, running, written, under, 
                         shut, overwritten, i >>

LAwait == /\ pc["lane"] = "LAwait"
          /\ task[laneCur] \in {"done", "dropped"}
          /\ pc' = [pc EXCEPT !["lane"] = "LTake"]
          /\ UNCHANGED << issued, inflight, received, queue, laneCur, open, 
                          task, slotWrites, late, cutOff, readers, writer, 
                          waiting, listener, target, epoch, tag, before, 
                          newState, binding, entered, cancelled, dropped, 
                          initRead, running, written, under, shut, overwritten, 
                          i >>

Lane == LTake \/ LEmit \/ LAwait

EStart(self) == /\ pc[self] = "EStart"
                /\ \/ /\ task[self] = "lock"
                      /\ pc' = [pc EXCEPT ![self] = "ERead"]
                   \/ /\ (task[self] = "none" /\ pc["lane"] = "Done") \/ task[self] = "dropped"
                      /\ pc' = [pc EXCEPT ![self] = "Done"]
                /\ UNCHANGED << issued, inflight, received, queue, laneCur, 
                                open, task, slotWrites, late, cutOff, readers, 
                                writer, waiting, listener, target, epoch, tag, 
                                before, newState, binding, entered, cancelled, 
                                dropped, initRead, running, written, under, 
                                shut, overwritten, i >>

ERead(self) == /\ pc[self] = "ERead"
               /\ CanRead
               /\ readers' = readers + 1
               /\ pc' = [pc EXCEPT ![self] = "EWrite"]
               /\ UNCHANGED << issued, inflight, received, queue, laneCur, 
                               open, task, slotWrites, late, cutOff, writer, 
                               waiting, listener, target, epoch, tag, before, 
                               newState, binding, entered, cancelled, dropped, 
                               initRead, running, written, under, shut, 
                               overwritten, i >>

EWrite(self) == /\ pc[self] = "EWrite"
                /\ slotWrites' = Append(slotWrites, self)
                /\ IF target[self] = "new"
                      THEN /\ newState' = "READY"
                      ELSE /\ TRUE
                           /\ UNCHANGED newState
                /\ readers' = readers - 1
                /\ task' = [task EXCEPT ![self] = "done"]
                /\ pc' = [pc EXCEPT ![self] = "Done"]
                /\ UNCHANGED << issued, inflight, received, queue, laneCur, 
                                open, late, cutOff, writer, waiting, listener, 
                                target, epoch, tag, before, binding, entered, 
                                cancelled, dropped, initRead, running, written, 
                                under, shut, overwritten, i >>

Emitter(self) == EStart(self) \/ ERead(self) \/ EWrite(self)

WQueue(self) == /\ pc[self] = "WQueue"
                /\ waiting' = (waiting \cup {self})
                /\ pc' = [pc EXCEPT ![self] = "WTake"]
                /\ UNCHANGED << issued, inflight, received, queue, laneCur, 
                                open, task, slotWrites, late, cutOff, readers, 
                                writer, listener, target, epoch, tag, before, 
                                newState, binding, entered, cancelled, dropped, 
                                initRead, running, written, under, shut, 
                                overwritten, i >>

WTake(self) == /\ pc[self] = "WTake"
               /\ CanWrite
               /\ writer' = self
               /\ waiting' = waiting \ {self}
               /\ pc' = [pc EXCEPT ![self] = "WBody"]
               /\ UNCHANGED << issued, inflight, received, queue, laneCur, 
                               open, task, slotWrites, late, cutOff, readers, 
                               listener, target, epoch, tag, before, newState, 
                               binding, entered, cancelled, dropped, initRead, 
                               running, written, under, shut, overwritten, i >>

WBody(self) == /\ pc[self] = "WBody"
               /\ IF self = "setProvider"
                     THEN /\ binding' = TRUE
                          /\ pc' = [pc EXCEPT ![self] = "WBind"]
                          /\ UNCHANGED << received, queue, late, tag, before >>
                     ELSE /\ IF self = "setProviderAndWait"
                                THEN /\ IF InitAwaitsEmission
                                           THEN /\ received' = Append(received, Init0)
                                                /\ tag' = [tag EXCEPT ![Init0] = epoch]
                                                /\ before' = [before EXCEPT ![Init0] = ~entered]
                                                /\ IF open
                                                      THEN /\ queue' = Append(queue, Init0)
                                                           /\ late' = late
                                                      ELSE /\ late' = Append(late, Init0)
                                                           /\ queue' = queue
                                                /\ pc' = [pc EXCEPT ![self] = "WInit"]
                                           ELSE /\ pc' = [pc EXCEPT ![self] = "WClose"]
                                                /\ UNCHANGED << received, 
                                                                queue, late, 
                                                                tag, before >>
                                ELSE /\ pc' = [pc EXCEPT ![self] = "WRelease"]
                                     /\ UNCHANGED << received, queue, late, 
                                                     tag, before >>
                          /\ UNCHANGED binding
               /\ UNCHANGED << issued, inflight, laneCur, open, task, 
                               slotWrites, cutOff, readers, writer, waiting, 
                               listener, target, epoch, newState, entered, 
                               cancelled, dropped, initRead, running, written, 
                               under, shut, overwritten, i >>

WBind(self) == /\ pc[self] = "WBind"
               /\ listener' = "new"
               /\ pc' = [pc EXCEPT ![self] = "WRecord"]
               /\ UNCHANGED << issued, inflight, received, queue, laneCur, 
                               open, task, slotWrites, late, cutOff, readers, 
                               writer, waiting, target, epoch, tag, before, 
                               newState, binding, entered, cancelled, dropped, 
                               initRead, running, written, under, shut, 
                               overwritten, i >>

WRecord(self) == /\ pc[self] = "WRecord"
                 /\ binding' = FALSE
                 /\ pc' = [pc EXCEPT ![self] = "WRelease"]
                 /\ UNCHANGED << issued, inflight, received, queue, laneCur, 
                                 open, task, slotWrites, late, cutOff, readers, 
                                 writer, waiting, listener, target, epoch, tag, 
                                 before, newState, entered, cancelled, dropped, 
                                 initRead, running, written, under, shut, 
                                 overwritten, i >>

WClose(self) == /\ pc[self] = "WClose"
                /\ open' = FALSE
                /\ \/ /\ queue = <<>> /\ pc["lane"] \in {"LTake", "Done"}
                      /\ UNCHANGED <<queue, cutOff>>
                   \/ /\ Stalled
                      /\ cutOff' = cutOff \o queue
                      /\ queue' = <<>>
                /\ pc' = [pc EXCEPT ![self] = "WRelease"]
                /\ UNCHANGED << issued, inflight, received, laneCur, task, 
                                slotWrites, late, readers, writer, waiting, 
                                listener, target, epoch, tag, before, newState, 
                                binding, entered, cancelled, dropped, initRead, 
                                running, written, under, shut, overwritten, i >>

WInit(self) == /\ pc[self] = "WInit"
               /\ task[Init0] = "done" \/ Init0 \in Range(late) \/ Init0 \in Range(cutOff)
               /\ pc' = [pc EXCEPT ![self] = "WClose"]
               /\ UNCHANGED << issued, inflight, received, queue, laneCur, 
                               open, task, slotWrites, late, cutOff, readers, 
                               writer, waiting, listener, target, epoch, tag, 
                               before, newState, binding, entered, cancelled, 
                               dropped, initRead, running, written, under, 
                               shut, overwritten, i >>

WRelease(self) == /\ pc[self] = "WRelease"
                  /\ writer' = "none"
                  /\ pc' = [pc EXCEPT ![self] = "Done"]
                  /\ UNCHANGED << issued, inflight, received, queue, laneCur, 
                                  open, task, slotWrites, late, cutOff, 
                                  readers, waiting, listener, target, epoch, 
                                  tag, before, newState, binding, entered, 
                                  cancelled, dropped, initRead, running, 
                                  written, under, shut, overwritten, i >>

Writer(self) == WQueue(self) \/ WTake(self) \/ WBody(self) \/ WBind(self)
                   \/ WRecord(self) \/ WClose(self) \/ WInit(self)
                   \/ WRelease(self)

IRead == /\ pc["inittask"] = "IRead"
         /\ listener = "new"
         /\ initRead' = newState
         /\ IF newState = "NOT_READY"
               THEN /\ entered' = TRUE
                    /\ epoch' = "new"
                    /\ running' = ~cancelled
               ELSE /\ TRUE
                    /\ UNCHANGED << epoch, entered, running >>
         /\ IF newState # "NOT_READY" \/ cancelled
               THEN /\ pc' = [pc EXCEPT !["inittask"] = "Done"]
               ELSE /\ pc' = [pc EXCEPT !["inittask"] = "IWrite"]
         /\ UNCHANGED << issued, inflight, received, queue, laneCur, open, 
                         task, slotWrites, late, cutOff, readers, writer, 
                         waiting, listener, target, tag, before, newState, 
                         binding, cancelled, dropped, written, under, shut, 
                         overwritten, i >>

IWrite == /\ pc["inittask"] = "IWrite"
          /\ overwritten' = (\E e \in Range(slotWrites) : under[e])
          /\ newState' = "READY"
          /\ written' = TRUE
          /\ under' = [e \in Emissions |-> under[e] /\ e \in Range(dropped)]
          /\ pc' = [pc EXCEPT !["inittask"] = "Done"]
          /\ UNCHANGED << issued, inflight, received, queue, laneCur, open, 
                          task, slotWrites, late, cutOff, readers, writer, 
                          waiting, listener, target, epoch, tag, before, 
                          binding, entered, cancelled, dropped, initRead, 
                          running, shut, i >>

InitTask == IRead \/ IWrite

SQueue == /\ pc["shutdown"] = "SQueue"
          /\ waiting' = (waiting \cup {"shutdown"})
          /\ pc' = [pc EXCEPT !["shutdown"] = "STake"]
          /\ UNCHANGED << issued, inflight, received, queue, laneCur, open, 
                          task, slotWrites, late, cutOff, readers, writer, 
                          listener, target, epoch, tag, before, newState, 
                          binding, entered, cancelled, dropped, initRead, 
                          running, written, under, shut, overwritten, i >>

STake == /\ pc["shutdown"] = "STake"
         /\ CanWrite
         /\ writer' = "shutdown"
         /\ waiting' = waiting \ {"shutdown"}
         /\ pc' = [pc EXCEPT !["shutdown"] = "SRelease"]
         /\ UNCHANGED << issued, inflight, received, queue, laneCur, open, 
                         task, slotWrites, late, cutOff, readers, listener, 
                         target, epoch, tag, before, newState, binding, 
                         entered, cancelled, dropped, initRead, running, 
                         written, under, shut, overwritten, i >>

SRelease == /\ pc["shutdown"] = "SRelease"
            /\ writer' = "none"
            /\ pc' = [pc EXCEPT !["shutdown"] = "SCancel"]
            /\ UNCHANGED << issued, inflight, received, queue, laneCur, open, 
                            task, slotWrites, late, cutOff, readers, waiting, 
                            listener, target, epoch, tag, before, newState, 
                            binding, entered, cancelled, dropped, initRead, 
                            running, written, under, shut, overwritten, i >>

SCancel == /\ pc["shutdown"] = "SCancel"
           /\ IF Queued
                 THEN /\ cancelled' = TRUE
                 ELSE /\ TRUE
                      /\ UNCHANGED cancelled
           /\ shut' = TRUE
           /\ pc' = [pc EXCEPT !["shutdown"] = "SClose"]
           /\ UNCHANGED << issued, inflight, received, queue, laneCur, open, 
                           task, slotWrites, late, cutOff, readers, writer, 
                           waiting, listener, target, epoch, tag, before, 
                           newState, binding, entered, dropped, initRead, 
                           running, written, under, overwritten, i >>

SClose == /\ pc["shutdown"] = "SClose"
          /\ open' = FALSE
          /\ pc' = [pc EXCEPT !["shutdown"] = "SWait"]
          /\ UNCHANGED << issued, inflight, received, queue, laneCur, task, 
                          slotWrites, late, cutOff, readers, writer, waiting, 
                          listener, target, epoch, tag, before, newState, 
                          binding, entered, cancelled, dropped, initRead, 
                          running, written, under, shut, overwritten, i >>

SWait == /\ pc["shutdown"] = "SWait"
         /\ \/ /\ queue = <<>> /\ pc["lane"] \in {"LTake", "Done"}
               /\ UNCHANGED <<queue, cutOff>>
            \/ /\ Stalled
               /\ cutOff' = cutOff \o queue
               /\ queue' = <<>>
         /\ pc' = [pc EXCEPT !["shutdown"] = "Done"]
         /\ UNCHANGED << issued, inflight, received, laneCur, open, task, 
                         slotWrites, late, readers, writer, waiting, listener, 
                         target, epoch, tag, before, newState, binding, 
                         entered, cancelled, dropped, initRead, running, 
                         written, under, shut, overwritten, i >>

Shutdown == SQueue \/ STake \/ SRelease \/ SCancel \/ SClose \/ SWait

(* Allow infinite stuttering to prevent deadlock on termination. *)
Terminating == /\ \A self \in ProcSet: pc[self] = "Done"
               /\ UNCHANGED vars

Next == Delegate \/ Forwarder \/ Lane \/ InitTask \/ Shutdown
           \/ (\E self \in Emissions: Emitter(self))
           \/ (\E self \in Writers: Writer(self))
           \/ Terminating

Spec == /\ Init /\ [][Next]_vars
        /\ WF_vars(Delegate)
        /\ WF_vars(Forwarder)
        /\ WF_vars(Lane)
        /\ \A self \in Emissions : WF_vars(Emitter(self))
        /\ \A self \in Writers : WF_vars(Writer(self))
        /\ WF_vars(InitTask)
        /\ WF_vars(Shutdown)

Termination == <>(\A self \in ProcSet: pc[self] = "Done")

\* END TRANSLATION

-----------------------------------------------------------------------------
(* Properties *)

IsPrefix(s, t) == Len(s) <= Len(t) /\ SubSeq(t, 1, Len(s)) = s

\* The slot is written in the order the forwarder received the emissions.
SlotOrderFollowsReceipt == \A k \in 1..Len(slotWrites) : \A m \in 1..Len(slotWrites) :
    k < m => \E a, b \in DOMAIN received : a < b /\ received[a] = slotWrites[k] /\ received[b] = slotWrites[m]

\* The forwarder never waits: whenever the delegate's pool holds an emission, the forwarder can take it.
ForwardNeverBlocks == inflight # {} => ENABLED Forwarder

\* Witness: the delegate's own order survives to the slot.  Expected to fail when the delegate does not await.
DelegateOrderKept == \A k \in 1..Len(slotWrites) : \A m \in 1..Len(slotWrites) :
    k < m => \E a, b \in DOMAIN issued : a < b /\ issued[a] = slotWrites[k] /\ issued[b] = slotWrites[m]

\* Every emission the forwarder received is written, or was enqueued once the lane had closed, or was cut off by the
\* close's bound, or was dropped (DroppedOnlyWhenSuperseded says when).
EmissionsLand == \A e \in Emissions :
    (e \in Range(received)) ~> (e \in Range(slotWrites) \/ e \in Range(late) \/ e \in Range(cutOff) \/ e \in Range(dropped))

\* The SDK's init task never finds the manager setProvider's bind made moved off NOT_READY, so it never skips the call
\* the wrapper counts as queued.
InitNotSkipped == initRead # "READY"

\* Only an emission handed over while a cancelled call was queued, one reported before the last initialize() entered,
\* or one still waiting for the SDK's READY when the wrapper was shut down, is dropped.
DroppedOnlyWhenSuperseded == \A k \in DOMAIN dropped :
    cancelled \/ tag[dropped[k]] # epoch \/ (under[dropped[k]] /\ shut)

\* The SDK's READY for a call never overwrites what was enqueued since that call started.
NoReportOverwritten == ~overwritten

\* An emission reported before the queued initialize() entered never reaches the new state manager.
NoStaleStateOverReinit == \A e \in Emissions : target[e] = "new" => ~before[e]

\* No emission the lane accepted is cut off by its close.  Expected to fail under setProviderAndWait.
NoDrop == cutOff = <<>>

\* Every writer that queues for the lock gets it.
WritersProceed == \A w \in Writers \cup {"shutdown"} : (w \in waiting) ~> (w \notin waiting)
=============================================================================
