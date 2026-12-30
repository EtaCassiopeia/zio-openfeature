------------------------------ MODULE Channel ------------------------------
(***************************************************************************)
(* Module C of the modeling brief: DelegateEventChannels over one delegate *)
(* that is an EventProvider, their attach() and detach(), and events the   *)
(* delegate emits from threads of its own.                                 *)
(*                                                                         *)
(* One action is one atomic step of one thread.  Each channel has one      *)
(* thread that attaches and one that detaches, so that the two can overlap *)
(* on one channel, which the class allows.  The variables are declared and *)
(* explained in module State.                                              *)
(*                                                                         *)
(* Code cited as FILE:line, commit f5621196 and Java SDK 1.23.0:           *)
(*   DC   extras/src/main/scala/zio/openfeature/extras/                    *)
(*        DelegateEventChannel.scala                                       *)
(*   EPB  extras/src/main/scala/dev/openfeature/sdk/                       *)
(*        EventProviderBridge.scala                                        *)
(*   EPA  core/src/main/scala/dev/openfeature/sdk/                         *)
(*        EventProviderAccess.scala                                        *)
(*   EP   EventProvider.java                                               *)
(***************************************************************************)
EXTENDS State, Naturals, FiniteSets

CONSTANTS
    Channels,        \* DelegateEventChannel instances over the delegate
    Emissions,       \* events the delegate emits
    MaxAttaches,     \* calls of attach() per channel; two only for the re-attachment that #1223 plans
    MaxDetaches      \* calls of detach() per channel

-----------------------------------------------------------------------------
NoAttachment == [ch |-> "none", n |-> 0]

ChannelInit ==
    /\ attachment = NoAttachment                            \* EP:48
    /\ attached = [c \in Channels |-> FALSE]                \* DC:22
    /\ monitor = [c \in Channels |-> "none"]
    /\ attachNo = [c \in Channels |-> 0]
    /\ aPc = [c \in Channels |-> "idle"]
    /\ aCalls = [c \in Channels |-> 0]
    /\ aLast = [c \in Channels |-> "none"]
    /\ xPc = [c \in Channels |-> "idle"]
    /\ xCalls = [c \in Channels |-> 0]
    /\ detachedUpTo = [c \in Channels |-> 0]
    /\ em = [e \in Emissions |-> [pc |-> "idle", to |-> NoAttachment, late |-> FALSE]]

-----------------------------------------------------------------------------
(* attach() (DC:25-33)                                                     *)

\* The flag changes only under the monitor, so reading it (DC:28) and the CAS on the delegate are one step.
AttachTake(c) ==
    /\ InChannel
    /\ aPc[c] = "idle" /\ aCalls[c] < MaxAttaches
    /\ monitor[c] = "none"                                  \* attached.synchronized (DC:27)
    /\ aCalls' = [aCalls EXCEPT ![c] = @ + 1]
    /\ IF attached[c]
       THEN /\ aLast' = [aLast EXCEPT ![c] = "noop"]        \* already taken by this channel (DC:28)
            /\ UNCHANGED <<attachment, attachNo, monitor, aPc>>
       ELSE IF attachment # NoAttachment                    \* the CAS from null fails (DC:29, EPB:24-25, EPA:61-73, EP:61)
       THEN /\ aLast' = [aLast EXCEPT ![c] = "refused"]     \* IllegalStateException (EP:62, EPA:70-73), the flag stays unset
            /\ UNCHANGED <<attachment, attachNo, monitor, aPc>>
       ELSE /\ attachment' = [ch |-> c, n |-> attachNo[c] + 1]   \* EP:60-61
            /\ attachNo' = [attachNo EXCEPT ![c] = @ + 1]
            /\ monitor' = [monitor EXCEPT ![c] = "attach"]
            /\ aPc' = [aPc EXCEPT ![c] = "mark"]
            /\ UNCHANGED aLast
    /\ UNCHANGED <<attached, xPc, xCalls, detachedUpTo, em>>

AttachMark(c) ==
    /\ InChannel
    /\ aPc[c] = "mark"
    /\ attached' = [attached EXCEPT ![c] = TRUE]            \* attached.set(true) (DC:30)
    /\ monitor' = [monitor EXCEPT ![c] = "none"]            \* DC:32
    /\ aLast' = [aLast EXCEPT ![c] = "attached"]
    /\ aPc' = [aPc EXCEPT ![c] = "idle"]
    /\ UNCHANGED <<attachment, attachNo, aCalls, xPc, xCalls, detachedUpTo, em>>

-----------------------------------------------------------------------------
(* detach() (DC:36-42)                                                     *)

DetachClear(c) ==
    /\ InChannel
    /\ xPc[c] = "idle" /\ xCalls[c] < MaxDetaches
    /\ monitor[c] = "none"                                  \* attached.synchronized (DC:38)
    /\ monitor' = [monitor EXCEPT ![c] = "detach"]
    /\ xCalls' = [xCalls EXCEPT ![c] = @ + 1]
    /\ attached' = [attached EXCEPT ![c] = FALSE]           \* getAndSet(false) (DC:39)
    /\ xPc' = [xPc EXCEPT ![c] = IF attached[c] THEN "release" ELSE "leave"]
    /\ UNCHANGED <<attachment, attachNo, aPc, aCalls, aLast, detachedUpTo, em>>

\* The SDK's detach() clears the cell whoever holds it.
DetachRelease(c) ==
    /\ InChannel
    /\ xPc[c] = "release"
    /\ attachment' = NoAttachment                           \* DC:39, EPB:28, EP:69-71
    /\ xPc' = [xPc EXCEPT ![c] = "leave"]
    /\ UNCHANGED <<attached, monitor, attachNo, aPc, aCalls, aLast, xCalls, detachedUpTo, em>>

\* It returns without waiting for callbacks that are queued.
DetachReturn(c) ==
    /\ InChannel
    /\ xPc[c] = "leave"
    /\ monitor' = [monitor EXCEPT ![c] = "none"]            \* DC:40
    /\ detachedUpTo' = [detachedUpTo EXCEPT ![c] = attachNo[c]]    \* history: no attachment of c is left (DC:41-42)
    /\ xPc' = [xPc EXCEPT ![c] = "idle"]
    /\ UNCHANGED <<attachment, attached, attachNo, aPc, aCalls, aLast, xCalls, em>>

-----------------------------------------------------------------------------
(* emit() (EP:97-125), on a thread of the delegate and then on its emitter executor.  It takes no monitor.  The      *)
(* delegate is not registered with an API, so the listener of EP:98 is null (EPB:5-13).                              *)

EmitRead(e) ==
    /\ InChannel
    /\ em[e].pc = "idle"
    /\ em' = [em EXCEPT ![e].to = attachment,               \* the snapshot (EP:99)
                        ![e].pc = IF attachment = NoAttachment THEN "dropped"     \* EP:101-103
                                  ELSE "queued"]            \* emitterExecutor.submit (EP:109)
    /\ UNCHANGED <<attachment, attached, monitor, attachNo, aPc, aCalls, aLast, xPc, xCalls, detachedUpTo>>

CallbackStart(e) ==
    /\ InChannel
    /\ em[e].pc = "queued"
    /\ em' = [em EXCEPT ![e].pc = "delivered",              \* onEvent of the channel in the snapshot (EP:116-118, EPA:65-66)
                        ![e].late = em[e].to.n <= detachedUpTo[em[e].to.ch]]  \* history: that attachment was gone already
    /\ UNCHANGED <<attachment, attached, monitor, attachNo, aPc, aCalls, aLast, xPc, xCalls, detachedUpTo>>

-----------------------------------------------------------------------------
ChannelNext ==
    \/ \E c \in Channels :
         AttachTake(c) \/ AttachMark(c) \/ DetachClear(c) \/ DetachRelease(c) \/ DetachReturn(c)
    \/ \E e \in Emissions : EmitRead(e) \/ CallbackStart(e)

\* Every call that has begun has ended: a state without another step that is not at rest is stuck.
ChannelAtRest ==
    /\ \A c \in Channels : aPc[c] = "idle" /\ xPc[c] = "idle"
    /\ \A e \in Emissions : em[e].pc # "queued"

-----------------------------------------------------------------------------
(* Structure *)

Attachments == [ch : Channels \cup {"none"}, n : 0..MaxAttaches]

ChannelTypeOK ==
    /\ attachment \in Attachments
    /\ attached \in [Channels -> BOOLEAN]
    /\ monitor \in [Channels -> {"none", "attach", "detach"}]
    /\ attachNo \in [Channels -> 0..MaxAttaches]
    /\ aPc \in [Channels -> {"idle", "mark"}]
    /\ aCalls \in [Channels -> 0..MaxAttaches]
    /\ aLast \in [Channels -> {"none", "attached", "noop", "refused"}]
    /\ xPc \in [Channels -> {"idle", "release", "leave"}]
    /\ xCalls \in [Channels -> 0..MaxDetaches]
    /\ detachedUpTo \in [Channels -> 0..MaxAttaches]
    /\ em \in [Emissions -> [pc : {"idle", "dropped", "queued", "delivered"}, to : Attachments, late : BOOLEAN]]

\* A thread between two steps of attach() or detach() is the one inside the channel's monitor (DC:27, DC:38).
ChannelMonitorHeld ==
    \A c \in Channels :
      /\ (monitor[c] = "attach") <=> (aPc[c] = "mark")
      /\ (monitor[c] = "detach") <=> (xPc[c] \in {"release", "leave"})

\* Once detach() has returned the attachment is gone, so an event emitted from then on does not reach the channel.
DetachedMeansGone == attachment # NoAttachment => attachment.n > detachedUpTo[attachment.ch]

-----------------------------------------------------------------------------
(* Contracts, by the names of the brief's section 5 *)

\* A channel whose flag is set owns the delegate's attachment; so at most one channel has its flag set.
OneOwner == \A c \in Channels : attached[c] => attachment.ch = c

\* A channel clears the delegate's attachment only while the attachment is its own.
LoserNeverDetachesWinner == \A c \in Channels : xPc[c] = "release" => attachment.ch = c

\* Of the channels that attach at once exactly one wins, as long as none has detached (question 6).
ExactlyOneWins ==
    (/\ Channels # {}
     /\ \A c \in Channels : aCalls[c] > 0 /\ aPc[c] = "idle" /\ xCalls[c] = 0)
    => Cardinality({c \in Channels : attached[c]}) = 1

\* No onEvent call of a channel starts after detach() of that channel has returned, for the same attachment.
NoEventAfterDetach == \A e \in Emissions : ~em[e].late

=============================================================================
