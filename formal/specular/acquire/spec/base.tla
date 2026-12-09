-------------------------------- MODULE base --------------------------------
(* Acquire.tla (supplied, unchanged), extended at its boundary with the instance's lifecycle (modeling-brief.md):

     S1  the fresh fallback's Scope, whose finalizers the layer's release runs first;
     S2  a rejected candidate's release as an interval of its own, and the retry after it;
     S3  shutdowns the SDK runs: of a switch a user setProvider replaced, and inside api.shutdown()'s 3 s wait;
     S4  ff.shutdown() and the API owner's teardown racing construction.

   Acquire's actions are taken as they are. Where the new state rules a behaviour of theirs out, a guard is added in
   front (never inside). New actions add what Acquire leaves out. Fix = FALSE, the code at 2.0.0, is not extended.

   Code references, under core/src/main/scala/zio/openfeature/:
     FFF  internal/FeatureFlagsFactories.scala      FFL  FeatureFlagsLive.scala
     LS   internal/LifecycleState.scala             MP   internal/ManagedProvider.scala
     PR   internal/ProviderRegistration.scala       LAMP internal/LongAwareMultiProvider.scala
     AC   AcquireConfig.scala                        FF   FeatureFlags.scala
     FFA  FeatureFlagsAdmin.scala
   and the ZIO 2.1.27 and OpenFeature SDK 1.23.0 behaviour cited in modeling-brief-acquire-paths.md. *)
EXTENDS Acquire, TLC

ASSUME FixOnly == Fix = TRUE

VARIABLES
    relBegun,    \* the layer's release has started: its ReleaseMap is Exited, and the fresh fallback's finalizers ran
    fb,          \* the fresh fallback: its Scope, the shutdowns that reached it, one that came after its Scope closed
    rej,         \* per attempt: a candidate verify rejected, "none", "releasing" (its fiber is releasing it) or "released"
    swappedAway, \* a user setProvider on this instance replaced the switch in the API's slot
    sdkPending,  \* a shutdown of the switch the SDK runs on its executor is queued or still running
    instDown,    \* "no", "self" (ff.shutdown()) or "retired" (the API's owner retired the instance)
    apiDown,     \* the API was shut down before this layer's scope finalizer: by ff.shutdown() (owning) or the owner
    ghost        \* observations, read by invariants and End: switchedClosed, lateOwnerShut, fbLateOwnerShut,
                 \* lateSdkShut, fbLateSdkShut, rejLate

extVars == <<relBegun, fb, rej, swappedAway, sdkPending, instDown, apiDown, ghost>>

allVars == <<vars, extVars>>

NoFb == [scope |-> "none", shuts |-> 0, shutAfterClose |-> FALSE]

NoGhost == [switchedClosed |-> FALSE, lateOwnerShut |-> FALSE, fbLateOwnerShut |-> FALSE,
            lateSdkShut |-> FALSE, fbLateSdkShut |-> FALSE, rejLate |-> FALSE]

(* A rejected candidate once its attempt's fiber has released it: shut down, then its scope closed (FFF:600-601). The
   same record LateArrive leaves. *)
RejectedAndReleased ==
    [st |-> "over", provider |-> TRUE, shuts |-> 1 + (IF UserShuts THEN 1 ELSE 0),
     scopeClosed |-> TRUE, shutAfterClose |-> FALSE]

BaseInit ==
    /\ Init
    /\ relBegun = FALSE
    /\ fb = NoFb
    /\ rej = [a \in Attempts |-> "none"]
    /\ swappedAway = FALSE
    /\ sdkPending = FALSE
    /\ instDown = "no"
    /\ apiDown = FALSE
    /\ ghost = NoGhost

-----------------------------------------------------------------------------
(* Helpers *)

(* The attempt in progress is not releasing a candidate verify rejected: Acquire's attempt-stage steps are its. *)
AttemptFree == rej[att] = "none"

(* The stack's first shutdown reaches the fresh fallback too: compose's shutdown has to reach both (AC:13-16), and
   LongAwareMultiProvider shuts every member down, once (LAMP:126-134). For Acquire's actions that shut the stack. *)
FbShutWithStack ==
    fb' = IF stackShut' /\ ~stackShut /\ composed
          THEN [fb EXCEPT !.shuts = @ + 1, !.shutAfterClose = @ \/ fb.scope = "closed"]
          ELSE fb

(* Something other than the library's discard shuts the serving stack down: the SDK's task, an API shutdown. It reaches
   the real provider and the fresh fallback (MP:227-260 shuts the switch's current delegate; LAMP:126-134). `by` says
   whether the library promises that shutdown comes before the Scopes close:
     "ordered"  it does: an instance that owns the API (FF:1088-1092, "closes after the provider has shut down ... at
                layer release for the one that does"). A run after the close counts in usedClosed and fb.shutAfterClose.
     "owner"    the documented non-owning exception: the API's owner shuts down a stack still bound past this layer's
                release (FF:1092-1094).
     "sdk"      the same exception, reached through a user setProvider on a non-owning instance: the SDK's task shuts
                the replaced switch, and so the swapped-in stack, down. A non-owning instance settles no provider of its
                shared API, and its Scopes close at layer release with no order against that shutdown (FF:1092-1094;
                FFA:120-125; FFL:1008-1012, 1148-1155; AcquireOwnershipSpec.scala:153-165; RR-001).
   An exception is recorded in ghost (the real provider's, the fresh fallback's), not in usedClosed or
   fb.shutAfterClose. *)
StackShutBy(by) ==
    /\ shutdowns' = shutdowns + 1
    /\ stackShut' = TRUE
    /\ IF by = "ordered"
       THEN /\ usedClosed' = (usedClosed \/ closed)
            /\ fb' = [fb EXCEPT !.shuts = @ + 1, !.shutAfterClose = @ \/ fb.scope = "closed"]
            /\ UNCHANGED ghost
       ELSE /\ UNCHANGED usedClosed
            /\ fb' = [fb EXCEPT !.shuts = @ + 1]
            /\ ghost' = IF by = "owner"
                        THEN [ghost EXCEPT !.lateOwnerShut = @ \/ closed, !.fbLateOwnerShut = @ \/ fb.scope = "closed"]
                        ELSE [ghost EXCEPT !.lateSdkShut = @ \/ closed, !.fbLateSdkShut = @ \/ fb.scope = "closed"]

(* What a run observes at End: a shutdown reached the real provider, or the fresh fallback, after its Scope closed. The
   code keeps no record of who called shutdown(), so End reads the ordered shutdowns and the exceptions together. *)
AnyShutAfterClose == usedClosed \/ ghost.lateOwnerShut \/ ghost.lateSdkShut
AnyFbShutAfterClose == fb.shutAfterClose \/ ghost.fbLateOwnerShut \/ ghost.fbLateSdkShut

-----------------------------------------------------------------------------
(* Acquire's construction-fiber steps, kept *)

ExtAttemptOk    == AttemptFree /\ AttemptOk /\ UNCHANGED extVars
ExtVerifyFails  == AttemptFree /\ VerifyFails /\ UNCHANGED extVars  \* a rejection nothing lands in, with the schedule spent
ExtTimeout      == AttemptFree /\ Timeout /\ UNCHANGED extVars
ExtAcquireFails == AttemptFree /\ AcquireFails /\ UNCHANGED extVars
ExtInitOk       == InitOk /\ UNCHANGED extVars

(* compose, with the fresh fallback built just before it (FFF:707-715). `restore(fallback)` runs on the fiber forked at
   FFF:849, whose environment is the layer's Scope: the fresh fallback's finalizers join the layer's Scope now, after
   every finalizer registered while the layer was built, so the release runs them first. Once the release has started,
   the map is Exited and a finalizer added to it runs at once (zio Scope.scala:265-293): the Scope is closed before the
   stack exists. *)
ExtCompose ==
    /\ Compose
    /\ fb' = [fb EXCEPT !.scope = IF relBegun THEN "closed" ELSE "open"]
    /\ UNCHANGED <<relBegun, rej, swappedAway, sdkPending, instDown, apiDown, ghost>>

ExtInitFails ==
    /\ InitFails
    /\ FbShutWithStack
    /\ UNCHANGED <<relBegun, rej, swappedAway, sdkPending, instDown, apiDown, ghost>>

(* switchProvider (FFL:1052-1074) flips only when the lifecycle admits it: the instance neither shut down nor closed,
   and the switch still the installed provider (LS:293-301). The check and the flip are one step under swapLock, which
   setProvider, teardown and the scope finalizer also take, and the whole is uninterruptible (FFL:1074), so the flip
   can land after the release has started and before its interrupt (#6 runs before #5). *)
ExtSwitchOk ==
    /\ instDown = "no" /\ ~swappedAway
    /\ SwitchOk
    /\ ghost' = [ghost EXCEPT !.switchedClosed = @ \/ fb.scope = "closed"]
    /\ UNCHANGED <<relBegun, fb, rej, swappedAway, sdkPending, instDown, apiDown>>

(* Acquire leaves the refusal's cause to the environment; so does this. *)
ExtSwitchRefused ==
    /\ SwitchRefused
    /\ FbShutWithStack
    /\ UNCHANGED <<relBegun, rej, swappedAway, sdkPending, instDown, apiDown, ghost>>

(* compose throws. The fresh fallback is shut down at once (`tapErrorCause`, FFF:711); the failure reaches
   recordConstructionOutcome (FFF:761), whose discard shuts down what is owned, the real provider, then closes the
   candidate (FFF:673-685). The fresh fallback's Scope stays as it was: open until the release's first step, or already
   closed if it was built after the release started. *)
ComposeThrows ==
    /\ pc = "accepted"
    /\ pc' = "failed"
    /\ owned' = "none"
    /\ closed' = TRUE
    /\ shutdowns' = shutdowns + 1 + (IF ~closed /\ UserShuts THEN 1 ELSE 0)
    /\ usedClosed' = (usedClosed \/ closed)
    /\ fb' = [scope |-> IF relBegun THEN "closed" ELSE "open", shuts |-> 1, shutAfterClose |-> relBegun]
    /\ UNCHANGED <<rel, real, serving, composed, stackShut>>
    /\ UNCHANGED attempts
    /\ UNCHANGED <<relBegun, rej, swappedAway, sdkPending, instDown, apiDown, ghost>>

-----------------------------------------------------------------------------
(* S2: a candidate verify rejects. Acquire's VerifyFails takes the rejection and its release as one step and ends
   construction; here they are apart, and the schedule may retry. *)

(* verify fails. The attempt's daemon fiber marks the arrival Abandoned and starts the release: shutDownOwned, then the
   scope's close (FFF:617-623). It runs outside `inner`, so uninterruptibly. *)
VerifyRejects ==
    /\ pc = "attempt" /\ AttemptFree
    /\ rej' = [rej EXCEPT ![att] = "releasing"]
    /\ UNCHANGED vars
    /\ UNCHANGED <<relBegun, fb, swappedAway, sdkPending, instDown, apiDown, ghost>>

(* The release completes, then the attempt fails with verify's error: the schedule retries (FFF:838) or construction
   fails (FFF:750-767). *)
RejectReleased ==
    /\ pc = "attempt" /\ rej[att] = "releasing"
    /\ rej' = [rej EXCEPT ![att] = "released"]
    /\ ab' = [ab EXCEPT ![att] = RejectedAndReleased]
    /\ IF att < MaxAttempts THEN att' = att + 1 /\ pc' = pc ELSE pc' = "failed" /\ att' = att
    /\ UNCHANGED <<rel, real, serving, owned, shutdowns, closed, usedClosed, composed, stackShut, realFrom>>
    /\ UNCHANGED <<relBegun, fb, swappedAway, sdkPending, instDown, apiDown, ghost>>

(* The attempt's timeout fires during that release. abandonable's onInterrupt finds the daemon neither suspended and
   interruptible nor done, so it does not wait (`case _ => interruptOnceSuspended(fiber).forkDaemon`, FFF:554); the
   attempt's handler sees Abandoned and only records it (FFF:659-660). The next attempt starts, or construction fails,
   with the release still running. *)
TimeoutDuringRelease ==
    /\ pc = "attempt" /\ rej[att] = "releasing"
    /\ IF att < MaxAttempts THEN att' = att + 1 /\ pc' = pc ELSE pc' = "failed" /\ att' = att
    /\ UNCHANGED <<rel, real, serving, owned, shutdowns, closed, usedClosed, composed, stackShut, realFrom, ab>>
    /\ UNCHANGED <<relBegun, fb, rej, swappedAway, sdkPending, instDown, apiDown, ghost>>

(* The release's interrupt (#5, FixRelease1's place) lands during that release: the same branch, so the fiber ends and
   the layer's release goes on with the rejected candidate still being released. *)
InterruptDuringRelease ==
    /\ rel = 0 /\ relBegun
    /\ pc = "attempt" /\ rej[att] = "releasing"
    /\ rel' = 1
    /\ pc' = "interrupted"
    /\ UNCHANGED <<real, serving, owned, shutdowns, closed, usedClosed, composed, stackShut, att, realFrom, ab>>
    /\ UNCHANGED <<relBegun, fb, rej, swappedAway, sdkPending, instDown, apiDown, ghost>>

(* The release of a rejected candidate whose attempt has moved on completes, on the daemon. *)
RejectReleasedLate(a) ==
    /\ rej[a] = "releasing"
    /\ a /= att \/ pc /= "attempt"
    /\ rej' = [rej EXCEPT ![a] = "released"]
    /\ ab' = [ab EXCEPT ![a] = RejectedAndReleased]
    /\ ghost' = [ghost EXCEPT !.rejLate = TRUE]
    /\ UNCHANGED <<pc, rel, real, serving, owned, shutdowns, closed, usedClosed, composed, stackShut, att, realFrom>>
    /\ UNCHANGED <<relBegun, fb, swappedAway, sdkPending, instDown, apiDown>>

-----------------------------------------------------------------------------
(* The attempts' daemons, kept *)

ExtLateArrive(a) == LateArrive(a) /\ UNCHANGED extVars
ExtLateFail(a)   == LateFail(a) /\ UNCHANGED extVars

-----------------------------------------------------------------------------
(* The layer's release. Its finalizers run one at a time, last registered first (modeling-brief-acquire-paths.md, 2):
   #6 the fresh fallback's (ReleaseBegins), #5 the fiber's interrupt (FixRelease1), #4 a probe, #3 build's scope
   finalizer (FixRelease2), #2 the first fallback's, #1 the acquisition finalizer (FixRelease3). *)

(* releaseAll marks the map Exited, then runs #6: the fresh fallback's finalizers close its resources. The fiber runs on
   until #5 interrupts it. *)
ReleaseBegins ==
    /\ rel = 0 /\ ~relBegun
    /\ relBegun' = TRUE
    /\ fb' = IF fb.scope = "open" THEN [fb EXCEPT !.scope = "closed"] ELSE fb
    /\ UNCHANGED vars
    /\ UNCHANGED <<rej, swappedAway, sdkPending, instDown, apiDown, ghost>>

ExtFixRelease1 ==
    /\ relBegun
    /\ ~(pc = "attempt" /\ rej[att] = "releasing")  \* InterruptDuringRelease's
    /\ FixRelease1
    /\ UNCHANGED extVars

(* #3, scopeFinalizer (FFF:66-84). Owning: the API's shutdown stops the switch and so a serving stack, and runs what the
   SDK has pending (ProviderRepository.completeShutdown waits for its executor). Non-owning: markClosed only. A stack
   already shut down (ff.shutdown(), the SDK's task) is not reached again: the SDK forgot its providers, and the switch
   and the stack each shut down once (MP:227-260, LAMP:126-134). *)
ExtFixRelease2 ==
    \/ /\ ~(serving /\ stackShut)
       /\ FixRelease2
       /\ FbShutWithStack
       /\ sdkPending' = (sdkPending /\ ~Owning)
       /\ UNCHANGED <<relBegun, rej, swappedAway, instDown, apiDown, ghost>>
    \/ /\ rel = 1 /\ serving /\ stackShut
       /\ rel' = 2
       /\ UNCHANGED <<pc, real, serving, owned, shutdowns, closed, usedClosed, composed, stackShut>>
       /\ UNCHANGED attempts
       /\ UNCHANGED extVars

(* #3 when the SDK's wait elapses. api.shutdown() submits the switch's shutdown to the SDK's executor and returns after
   awaitTermination(3 s) and shutdownNow() (SDK 1.23.0 ProviderRepository.completeShutdown), well inside
   boundedApiShutdown's 15 s (PR:616-624): the stack's shutdown is still running when the release goes on. *)
ApiShutdownElapsed ==
    /\ rel = 1 /\ Owning /\ serving /\ ~stackShut
    /\ rel' = 2
    /\ sdkPending' = TRUE
    /\ UNCHANGED <<pc, real, serving, owned, shutdowns, closed, usedClosed, composed, stackShut>>
    /\ UNCHANGED attempts
    /\ UNCHANGED <<relBegun, fb, rej, swappedAway, instDown, apiDown, ghost>>

ExtFixRelease3 ==
    /\ FixRelease3
    /\ FbShutWithStack
    /\ UNCHANGED <<relBegun, rej, swappedAway, sdkPending, instDown, apiDown, ghost>>

-----------------------------------------------------------------------------
(* Other fibers and the SDK's executor *)

(* A user setProvider on this instance (FFL:740-785) replaces the switch in its slot. A flip after it is refused
   (NotInstalled, LS:296). If the switch served the stack, the SDK shuts it down on its executor once the new provider
   has initialized, after setProvider returned (FFL:870-871): `sdkPending`. *)
UserSwapAway ==
    /\ rel < 2 /\ instDown = "no" /\ ~swappedAway
    /\ swappedAway' = TRUE
    /\ sdkPending' = TRUE
    /\ UNCHANGED vars
    /\ UNCHANGED <<relBegun, fb, rej, instDown, apiDown, ghost>>

(* The SDK's task shuts the switch down: MP.shutdown reaches the delegate it serves, the stack, once (MP:227-260). A
   switch still on the first fallback stops that one, which the model leaves out. Nothing in the release waits for this
   step: owned was cleared at the switch (FFF:728), and the acquisition finalizer only closes the candidate. On an
   owning instance the order is promised, so a run after the close counts (MC-4's path, the API's 3 s wait elapsed);
   on a non-owning one it is the documented exception (StackShutBy's "sdk"). *)
SdkShutDownRuns ==
    /\ sdkPending
    /\ sdkPending' = FALSE
    /\ IF serving /\ ~stackShut
       THEN StackShutBy(IF Owning THEN "ordered" ELSE "sdk")
       ELSE UNCHANGED <<shutdowns, usedClosed, stackShut, fb, ghost>>
    /\ UNCHANGED <<pc, rel, real, serving, owned, closed, composed>>
    /\ UNCHANGED attempts
    /\ UNCHANGED <<relBegun, rej, swappedAway, instDown, apiDown>>

(* ff.shutdown() (FFL:1119-1160), under swapLock. An owner retires its siblings and shuts the API down, which stops the
   switch, and so a serving stack, and runs what the SDK has pending; a non-owning instance only marks itself shut down
   and leaves the API to its owner. Its ShutdownCompleted refuses every later flip (LS:384, 295). *)
UserShutdown ==
    /\ instDown = "no" /\ rel < 2
    /\ instDown' = "self"
    /\ IF Owning
       THEN /\ apiDown' = TRUE
            /\ sdkPending' = FALSE
            /\ IF serving /\ ~stackShut
               THEN StackShutBy("ordered")
               ELSE UNCHANGED <<shutdowns, usedClosed, stackShut, fb, ghost>>
       ELSE UNCHANGED <<apiDown, sdkPending, shutdowns, usedClosed, stackShut, fb, ghost>>
    /\ UNCHANGED <<pc, rel, real, serving, owned, closed, composed>>
    /\ UNCHANGED attempts
    /\ UNCHANGED <<relBegun, rej, swappedAway>>

(* The API's owner tears down, by its shutdown() or its scope's close (FFF:75, 80-81; FFL:1119-1121): it retires this
   instance first if it is still in service (ApiInstances.retireSiblings → retire, FFL:1126), then shuts the API down,
   which stops this instance's switch if it is still bound, and so a serving stack. *)
OwnerTearsDown ==
    /\ ~Owning /\ ~apiDown
    /\ apiDown' = TRUE
    /\ instDown' = IF instDown = "no" /\ rel < 2 THEN "retired" ELSE instDown
    /\ IF serving /\ ~stackShut /\ ~swappedAway
       THEN StackShutBy("owner")
       ELSE UNCHANGED <<shutdowns, usedClosed, stackShut, fb, ghost>>
    /\ UNCHANGED <<pc, rel, real, serving, owned, closed, composed>>
    /\ UNCHANGED attempts
    /\ UNCHANGED <<relBegun, rej, swappedAway, sdkPending>>

ExtDone == Done /\ UNCHANGED extVars

-----------------------------------------------------------------------------

ExtFiber ==
    \/ ExtAttemptOk \/ ExtVerifyFails \/ ExtCompose \/ ExtInitOk \/ ExtInitFails \/ ExtSwitchOk \/ ExtSwitchRefused
    \/ ExtTimeout \/ ExtAcquireFails
    \/ ComposeThrows \/ VerifyRejects \/ RejectReleased \/ TimeoutDuringRelease

ExtAbandoned == \E a \in Attempts : ExtLateArrive(a) \/ ExtLateFail(a) \/ RejectReleasedLate(a)

ExtRelease ==
    \/ ReleaseBegins \/ ExtFixRelease1 \/ InterruptDuringRelease \/ ExtFixRelease2 \/ ApiShutdownElapsed
    \/ ExtFixRelease3

Environment == UserSwapAway \/ SdkShutDownRuns \/ UserShutdown \/ OwnerTearsDown

BaseNext == ExtFiber \/ ExtAbandoned \/ ExtRelease \/ Environment \/ ExtDone

BaseSpec == BaseInit /\ [][BaseNext]_allVars

-----------------------------------------------------------------------------
(* Structural *)

ExtTypeOK ==
    /\ pc \in {"attempt", "accepted", "composed", "initialized", "live", "failed", "interrupted"}
    /\ rel \in 0..3
    /\ real \in BOOLEAN /\ serving \in BOOLEAN /\ closed \in BOOLEAN /\ usedClosed \in BOOLEAN
    /\ composed \in BOOLEAN /\ stackShut \in BOOLEAN
    /\ owned \in {"none", "real", "stack"}
    /\ shutdowns \in Nat
    /\ att \in Attempts /\ realFrom \in Attempts
    /\ ab \in [Attempts -> [st : {"none", "running", "over"}, provider : BOOLEAN, shuts : Nat,
                            scopeClosed : BOOLEAN, shutAfterClose : BOOLEAN]]
    /\ relBegun \in BOOLEAN /\ (rel > 0 => relBegun)
    /\ fb \in [scope : {"none", "open", "closed"}, shuts : Nat, shutAfterClose : BOOLEAN]
    /\ composed => fb.scope /= "none"
    /\ rej \in [Attempts -> {"none", "releasing", "released"}]
    /\ \A a \in Attempts : rej[a] = "releasing" => ab[a] = NoAttempt
    /\ swappedAway \in BOOLEAN /\ sdkPending \in BOOLEAN
    /\ sdkPending => (swappedAway \/ rel >= 2)
    /\ instDown \in {"no", "self", "retired"} /\ (instDown = "retired" => ~Owning)
    /\ apiDown \in BOOLEAN /\ (apiDown => (instDown /= "no" \/ rel >= 2))
    /\ ghost \in [switchedClosed : BOOLEAN, lateOwnerShut : BOOLEAN, fbLateOwnerShut : BOOLEAN,
                  lateSdkShut : BOOLEAN, fbLateSdkShut : BOOLEAN, rejLate : BOOLEAN]
    /\ (ghost.lateSdkShut \/ ghost.fbLateSdkShut) => (~Owning /\ swappedAway)

-----------------------------------------------------------------------------
(* Acquire's leak checks with the new state: a stack the user swapped off is no longer "still bound" for the API's
   owner, and a shutdown the SDK still runs, or a rejected candidate still being released, is not yet a leak. *)

ExtStillBound == serving /\ ~Owning /\ ~swappedAway

ExtQuiescent ==
    /\ Finished /\ ~sdkPending
    /\ \A a \in Attempts : ab[a].st /= "running" /\ rej[a] /= "releasing"

ExtNoLeak ==
    /\ (Finished /\ ~sdkPending /\ real /\ ~ExtStillBound) => shutdowns >= 1
    /\ ExtQuiescent => \A a \in Attempts : ab[a].provider => ab[a].shuts >= 1

(* The stack, and the fresh fallback whether or not a stack holds it, are shut down. *)
ExtNoStackLeak ==
    /\ (Finished /\ ~sdkPending /\ composed /\ ~ExtStillBound) => stackShut
    /\ (Finished /\ ~sdkPending /\ fb.scope /= "none" /\ ~(composed /\ ExtStillBound)) => fb.shuts >= 1

(* Q2: an instance still in service never serves a stack that was shut down. *)
LiveNotShutDown ==
    (serving /\ instDown = "no" /\ ~swappedAway /\ ~apiDown /\ rel < 2) => ~stackShut

-----------------------------------------------------------------------------
(* S1: the fresh fallback's Scope *)

(* The fresh fallback is shut down before its Scope's resources go away (AC:13-16, FFF:799-802). *)
FreshFallbackShutDownBeforeResources == ~fb.shutAfterClose

(* While an owning instance's stack serves and is not shut down, the fresh fallback in it has its resources. *)
ServingKeepsFallbackResources ==
    (Owning /\ serving /\ ~stackShut /\ ~swappedAway /\ instDown = "no") => fb.scope /= "closed"

(* The switch never flips to a stack whose fresh fallback's resources are gone (FFF:801-802). *)
NoSwitchToClosedResources == ~ghost.switchedClosed

(* S2: a rejected candidate is released before the attempt's failure is acted on (FF:1069-1070, 1098-1100; AC:21-23) *)

RejectedReleasedBeforeRetry == \A a \in Attempts : a < att => rej[a] /= "releasing"

RejectedReleasedBeforeOutcome == pc = "failed" => \A a \in Attempts : rej[a] /= "releasing"

RejectedReleasedBeforeRelease == Finished => \A a \in Attempts : rej[a] /= "releasing"

(* S3's target is Acquire's ShutDownBeforeResources (usedClosed), with ExtNoLeak and ExtNoStackLeak. usedClosed counts
   every shutdown the library performs, on both kinds of instance, and the SDK's or the API's shutdown of the stack on
   an instance that owns the API: the shutdowns whose order against the Scope's close the library promises. A
   non-owning instance's swapped-in stack, shut down by the API's owner or by the SDK after a user setProvider, is
   StackShutBy's documented exception (RR-001). *)

-----------------------------------------------------------------------------
(* Witness predicates: each is violated once its branch is reached (MC_witness*.cfg) *)

NoServingWithClosedFallback == ~(serving /\ ~stackShut /\ fb.scope = "closed")
NoSwitchAfterFallbackClosed == ~ghost.switchedClosed
NoComposeThrown             == ~(fb.shuts > 0 /\ ~composed)
NoRetryAfterRejection       == ~\E a \in Attempts : rej[a] = "released" /\ a < att
NoReleaseOutlivesAttempt    == ~\E a \in Attempts : rej[a] = "releasing" /\ (a < att \/ pc \in Stopped)
NoLateRejectRelease         == ~ghost.rejLate
NoUserSwapAway              == ~swappedAway
NoSdkShutDownBeforeRelease  == ~(swappedAway /\ stackShut /\ rel < 2 /\ instDown = "no")
NoApiWaitElapsed            == ~(sdkPending /\ ~swappedAway)
NoUserShutdown              == instDown /= "self"
NoShutdownStopsStack        == ~(instDown = "self" /\ serving /\ stackShut /\ rel < 2)
NoOwnerTeardown             == ~(apiDown /\ ~Owning)
NoRefusalAfterRetire        == ~(instDown = "retired" /\ pc = "failed" /\ composed)
NoLateOwnerShutDown         == ~(ghost.lateOwnerShut \/ ghost.fbLateOwnerShut)
NoLateSdkShutDown           == ~(ghost.lateSdkShut \/ ghost.fbLateSdkShut)
(* The SDK's task after a user swap, on an owning instance, reaches the provider after acquire's Scope closed: still
   counted in usedClosed (RR-001's owning half). *)
NoSwapShutAfterClose        == ~(swappedAway /\ usedClosed)
=============================================================================
