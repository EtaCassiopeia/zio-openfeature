------------------------------- MODULE State -------------------------------
(***************************************************************************)
(* The variables of the three classes under test, which share no state:    *)
(* DeferredProvider (module Deferred), HoconProvider (module Hocon) and    *)
(* DelegateEventChannel (module Channel).                                  *)
(*                                                                         *)
(* A behaviour is about one class.  `component` says which, and never      *)
(* changes; the variables of the other two keep their initial values.  So  *)
(* one run over all three explores the sum of their state spaces, not the  *)
(* product.                                                                *)
(*                                                                         *)
(* The files behind the prefixes (DP, HP, DC, SM, ...) are listed at the   *)
(* head of each class's module.                                            *)
(***************************************************************************)

VARIABLE component   \* "deferred", "hocon" or "channel"

-----------------------------------------------------------------------------
(* DeferredProvider, its delegate, and the SDK's registrations around it   *)

VARIABLES
    st,              \* stateRef (DP:48, DP:191-197)
    dPhase,          \* the delegate: "none", "built", "starting", "up", "failed"
    dStartMode,      \* the mode of its initialize(), chosen when the call begins
    dStopMode,       \* the mode of its shutdown(), chosen when the call begins
    dStop,           \* its shutdown(): "none", "running", "done"
    dShutdowns,      \* how often its shutdown() was called
    slot,            \* slot[d]: the state manager d is bound to (PR:183-185)
    mState,          \* mState[m]: the state manager m reports (SM:12)
    mInited,         \* mInited[m]: its isInitialized (SM:11)
    readyRan,        \* readyRan[d]: history, what the runs of d's READY handlers met, see HandlersMeet
    cPc,             \* cPc[d]: where d's init task is (PR:188-195, PR:249-275)
    outcome,         \* outcome[d]: what initialize() of the instance ends with for d
    claimer,         \* the registration whose call won the CAS of DP:67
    overtaken,       \* history: a shutdown() found Constructing in the cell
    startedLate,     \* history: the delegate's initialize() began after shutdown() had returned
    sPc,             \* sPc[s]: where the call to shutdown() is
    sResult,         \* sResult[s]: how it ended
    interrupted,     \* api.shutdown() has interrupted the SDK's threads (PR:380-382)
    ev,              \* ev[e]: an evaluation
    seen             \* seen[r]: what the reads of r found, in order

delegateVars == <<dPhase, dStartMode, dStopMode, dStop, dShutdowns>>
sdkVars      == <<slot, mState, mInited, readyRan>>
callerVars   == <<cPc, outcome, claimer, overtaken, startedLate>>
stopVars     == <<sPc, sResult, interrupted>>
observerVars == <<ev, seen>>
deferredVars == <<st, delegateVars, sdkVars, callerVars, stopVars, observerVars>>

-----------------------------------------------------------------------------
(* HoconProvider, and Typesafe Config's cache, which the whole JVM shares  *)

VARIABLES
    file,            \* the application file on disk: [v |-> version, c |-> content]
    prop,            \* the version of the JVM's system properties
    snap,            \* the published copy of the properties (CI:323): [by |-> who published it, pv |-> its version];
                     \* `by` stands for the identity of the object, which is what CI:58 compares
    cacheTok,        \* the copy the cache was last cleared for, currentSystemProperties (CI:38)
    cacheLoad,       \* the entry "load" of the cache (CI:40, CF:261), or NoConfig
    cacheLock,       \* who is inside the synchronized getOrElseUpdate (CI:50)
    rPc,             \* rPc[r]: where loader r is
    copy,            \* copy[r]: the properties' version it copied (CI:300-314)
    parsed,          \* parsed[r]: the file version it parsed (CF:264)
    over,            \* over[r]: the properties' version it took as overrides (CF:217)
    result,          \* result[r]: the config its ConfigFactory.load() returned, or NoConfig
    rOutcome,        \* rOutcome[r]: "none", "ok", "failed", "abandoned"
    since,           \* since[r]: history, the versions current when it started
    cfg,             \* configRef (HP:29)
    pstate,          \* state (HP:36)
    installers,      \* history: the reloads that have written configRef
    newestInstalled, \* history: the newest file version configRef ever held
    lastStore,       \* history: the reload that wrote `state` last
    lastReturn,      \* history: the reload that returned last
    hev              \* hev[e]: an evaluation

sourceVars == <<file, prop>>
cacheVars  == <<snap, cacheTok, cacheLoad, cacheLock>>
loadVars   == <<rPc, copy, parsed, over, result, rOutcome, since>>
cellVars   == <<cfg, pstate, installers, newestInstalled, lastStore, lastReturn>>
hoconVars  == <<sourceVars, cacheVars, loadVars, cellVars, hev>>

-----------------------------------------------------------------------------
(* DelegateEventChannels over one delegate, and the delegate's emissions   *)

VARIABLES
    attachment,      \* the delegate's one attachment (EP:48): whose it is, and which attach() of that channel made it
    attached,        \* attached[c]: the channel's flag (DC:22)
    monitor,         \* monitor[c]: who is inside attached.synchronized (DC:27, DC:38): "none", "attach", "detach"
    attachNo,        \* attachNo[c]: history, how many attachments c has made
    aPc,             \* aPc[c]: the thread that attaches: "idle", "mark"
    aCalls,          \* aCalls[c]: how many calls of attach() have begun
    aLast,           \* aLast[c]: how the last one ended: "none", "attached", "noop", "refused"
    xPc,             \* xPc[c]: the thread that detaches: "idle", "release", "leave"
    xCalls,          \* xCalls[c]: how many calls of detach() have begun
    detachedUpTo,    \* detachedUpTo[c]: history, the number of c's last attachment when a detach() of c last returned
    em               \* em[e]: an emission: its step, the attachment it read, and whether its callback started late

channelVars == <<attachment, attached, monitor, attachNo, aPc, aCalls, aLast, xPc, xCalls, detachedUpTo, em>>

-----------------------------------------------------------------------------
vars == <<component, deferredVars, hoconVars, channelVars>>

\* The frame of every action: a step of one class leaves the other two alone.
InDeferred == component = "deferred" /\ UNCHANGED <<component, hoconVars, channelVars>>
InHocon    == component = "hocon"    /\ UNCHANGED <<component, deferredVars, channelVars>>
InChannel  == component = "channel"  /\ UNCHANGED <<component, deferredVars, hoconVars>>

=============================================================================
