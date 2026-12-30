# Event lane model

`Lane.tla` is a PlusCal model of `OrderedEmitter` (`core/.../internal/OrderedEmitter.scala`), the single-thread lane
that `ManagedProvider`, `CachingProvider` and `CircuitBreakerProvider` re-emit their events through, as does the
multi-provider chain (`LongAwareMultiProvider`), which has one per initialization and closes it in `shutdown()` and in
the next `initialize()`, never holding its own lock while it waits. Its environment is
the OpenFeature Java SDK's (1.23.0) emitter pools and API lock. It checks the lane's two claims: the slot's state is
written in the order the wrapper received the events, and the lane cannot deadlock with the SDK's lock. It also checks
`ManagedProvider`'s hold on its lane (`Gated`): an event must not reach the state manager a `setProvider` bind just made
before the SDK's init task has read it, or the SDK skips the `initialize()` the wrapper counts as queued (MC-1 of the
Specular run over this model). And an emission the provider reported before that `initialize()` entered must not reach
the new state manager, however late it is delivered, since the call supersedes it (CR-7). Last, the SDK writes `READY`
for every `initialize()` that returns, so what a provider that states its own status (a chain) reports since that call
started waits for this write, which would otherwise overwrite it.

```sh
../fetch-tools.sh   # the jars CI pins
java -cp tla2tools.jar pcal.trans -nocfg Lane.tla   # after editing the algorithm
java -cp tla2tools.jar tlc2.TLC -workers auto -config Lane.cfg Lane.tla
python3 witness.py tla2tools.jar
python3 mutants.py tla2tools.jar
```

The PlusCal algorithm is in the comment at the top of `Lane.tla`, and its translation, between `BEGIN TRANSLATION`
and `END TRANSLATION`, is checked in. After editing the algorithm, run `pcal.trans` from the pinned jar and commit both.
TLC's deadlock check stays **on**, unlike in the lifecycle model: a state where some thread waits forever is an error here.

## Processes and the code

| Process | Code |
|:--|:--|
| `Delegate` | the wrapped provider's `emit`. With `DelegateAwaits` it awaits each emission before the next |
| `Forwarder` | the callback `EventProviderAccess.attach` registers on the delegate. The delegate's own emitter pool runs it, for any emission it holds, in any order. `OrderedEmitter.enqueue` submits to the lane's executor and returns. Once the lane is closed it is a no-op |
| `Lane` | `OrderedEmitter`'s single daemon thread: `emitAndAwait`, which is the owner's emit step and then `await()`, one emission at a time. `ManagedProvider`'s emit step (`emitWhenReleased`) checks its hold and calls `emit`, which captures the wrapper's listener, in one step under `cycleLock` (`LEmit`), waits outside every lock while held, and drops the emission while a cancelled call is queued, or when the epoch it was reported under (`tag`) has been replaced by a later `initialize()` entering. The callback, attached again at each entry, drops such a status before it is enqueued; the model drops it here, and sets `tag` where the delegate reports (`DIssue`), not where the callback runs. An emission enqueued since the call started (`under`) waits until the SDK has written `READY` for it, or is dropped once the wrapper has been shut down (`awaitsReady`). The model lets every provider's emissions wait; the code does so only for a provider that states its status. The model does not tell configuration changes apart, which the code always delivers. The extras wrappers' emit step (`DelegateEventChannel.emitIfCurrent`) makes the same epoch check, without the hold |
| `InitTask` | the SDK's init task for the `setProvider` bind (`ProviderRepository.java:257`): `initialize()` only if the new state manager is `NOT_READY`. The call's claim in `ManagedProvider.observeInit` ends the hold and replaces the wrapper's `epoch`. After the call has returned, the SDK writes `READY` to the state manager (`IWrite`). A call that throws, or that a shutdown ends, is not modelled apart |
| `Emitter` (one per emission) | the task `EventProvider.emit` submits to the wrapper's cached `emitterExecutor` (`EventProvider.java:109`). It takes the attachment's read lock, which is the API's lock (`:112`), writes the slot state (`onEmit`), submits the handlers (`runHandlersForProvider`, `OpenFeatureAPI.java:524`), releases the lock and calls `awaitable.wakeup()` (`:120`) |
| `Writer` | the API's write-lock holders: `setProvider` for its bind (`OpenFeatureAPI.java:222`, `:240`; `initialize()` runs on the SDK's task executor, outside the lock), and handler registration (`on`, `removeHandler`, `addHandler`, `:476-:501`) |
| `Writer` `"setProvider"` | `ProviderRegistration.bindSlot`: its last check starts the hold (`holdEventsForBind`, `WBody`); the SDK then installs the new state manager as the wrapper's listener and queues the init task (`WBind`), and the bound callback records the call (`registered`, `submitted`) and ends the binding's own hold (`WRecord`) |
| `Writer` `"setProviderAndWait"` | only with `LibraryCallsSetProviderAndWait`; the library never calls it. `setProviderAndWait` holds the write lock across `initialize()` (`:262`, `:284`), which with `InitAwaitsEmission` emits and awaits that emission |
| `Writer` `"setProviderAndWait"`, then | its `shutDownOld`, still under the write lock: the replaced wrapper's `shutdown()` closes its lane |
| `Shutdown` | `OpenFeatureAPI.shutdown`: the prepare step under the write lock (`:418`), then, outside it, the providers' `shutdown()` (`:425`, "to avoid deadlock"), which cancels a queued call (`ManagedProvider.endCycle`, `SCancel`) and calls `OrderedEmitter.close()`. That drains the lane, or cuts off what is still queued once its bound (3 s, `EventSupport.SHUTDOWN_TIMEOUT_SECONDS`) has elapsed |

The API lock is the SDK's `AutoCloseableReentrantReadWriteLock`, a non-fair `ReentrantReadWriteLock`. A reader waits
while a writer holds it, and also while a writer is queued (`CanRead`). That second rule is what makes a lane that
held a lock while waiting deadlock.

## What it checks

`Lane.cfg`: three delegate emissions, a delegate that does not await, the library's lock use, the wrapper's hold.

| Property | Kind | Meaning |
|:--|:--|:--|
| `SlotOrderFollowsReceipt` | invariant | The slot is written in the order the forwarder received the emissions. |
| `ForwardNeverBlocks` | invariant | Whenever the delegate's pool holds an emission, the forwarder can take it. |
| `NoDrop` | invariant | No emission the lane accepted is cut off by its close. Emissions enqueued once the lane has closed are no-ops by design, and are kept apart (`late`). This rests on the time abstraction: the bound elapses only when `Stalled == pc["lane"] = "LAwait" /\ pc[laneCur] = "ERead" /\ ~CanRead /\ writer = "setProviderAndWait" /\ pc[writer] \in {"WInit", "WClose"}`, that is, the lane's emission waits for the lock and the lock's holder is itself waiting. |
| `InitNotSkipped` | invariant | The SDK's init task never reads the state manager the bind made off `NOT_READY`, so it never skips the call the wrapper counts as queued. |
| `DroppedOnlyWhenSuperseded` | invariant | The lane drops an emission only while a shutdown has cancelled the queued call, whose registration never serves, or when it was reported before the last `initialize()` entered (`tag`), or when the wrapper is shut down while it waits for the SDK's `READY`. |
| `NoStaleStateOverReinit` | invariant | An emission reported before the queued `initialize()` entered (`before`) never reaches the new state manager. |
| `NoReportOverwritten` | invariant | The SDK's `READY` for a call never overwrites a state that was enqueued since the call started. |
| deadlock | TLC's check | Every state either has a step or has every thread finished. |
| `EmissionsLand` | under fairness | Every emission the forwarder received is written, or arrived once the lane had closed, or was dropped (`DroppedOnlyWhenSuperseded`). |
| `WritersProceed` | under fairness | Every writer that queues for the lock gets it. |

`witness.py` checks that the documented limits stay reachable, each with exactly the expected verdict:

| Witness | Expected |
|:--|:--|
| A delegate that does not await its own emissions (`Lane.cfg` plus `DelegateOrderKept`) | `DelegateOrderKept` violated: two of its emissions reach the slot swapped, before any lane sees them |
| The same delegate, awaiting them (control) | no error |
| `Witness.cfg`: `setProviderAndWait`, whose `shutDownOld` closes the replaced wrapper's lane under the write lock | `NoDrop` violated: the lane's emission waits for the read lock, the close's bound elapses, and the queue is cut off |
| `Witness.cfg` with `InitAwaitsEmission`, `NoDrop` left out | a deadlock: the writer holds the write lock while its `initialize()` waits for an emission that needs the read lock |

`mutants.py` puts in each bug the lane's design excludes:

| Bug | Caught by |
|:--|:--|
| Two lane threads per wrapper | `SlotOrderFollowsReceipt` |
| The lane holds the write lock while it waits | deadlock: the emitter task's read request waits for the lane, and the lane waits for the task |
| The lane holds the read lock while it waits | deadlock: a queued writer blocks the emitter task's read request under the non-fair lock, and waits for the lane's read lock |
| `shutdown` waits for the lane, without a bound, while it holds the write lock | deadlock |
| The forwarder waits for the lane to go idle | `ForwardNeverBlocks` |
| The library calls `setProviderAndWait` | `NoDrop` |
| The wrapper does not hold its emissions (`Gated = FALSE`) | `InitNotSkipped` or `NoStaleStateOverReinit`, whichever TLC reports first: MC-1, an emission handed over after the bind reaches the new manager first |
| The lane checks the hold, then captures the listener in a second step | `InitNotSkipped` or `NoStaleStateOverReinit`: the bind installs the new manager in between, before the bound callback records it |
| A shutdown that cancels the queued call releases the held emissions to the new manager | `InitNotSkipped`, the cancelled call being then skipped, never entering and reading as queued for good, or `NoStaleStateOverReinit`, whichever TLC reports first |
| The lane does not check the epoch an emission was reported under | `NoStaleStateOverReinit`: CR-7, an emission held across the bind reaches the new manager once the call has entered |
| The epoch is read when the callback runs, not when the delegate reported | `NoStaleStateOverReinit`: an emission the delegate's pool runs late looks current |
| The epoch is replaced when the binding records its call, not when the call enters | `NoStaleStateOverReinit`: an emission reported while the call is queued looks current |
| The lane does not wait for the SDK to write `READY` | `NoReportOverwritten`: a status reported during or right after `initialize()` lands first, and is lost |

The issue expected the `setProviderAndWait` mutant to deadlock. It is caught by `NoDrop` instead, because `Lane.cfg` keeps
`InitAwaitsEmission = FALSE`: `setProviderAndWait` itself never waits on an emission there. Its `shutDownOld` closes the
lane under the write lock, finds it stalled, and cuts the queue off. With `InitAwaitsEmission` it can also deadlock, as
`witness.py` checks. TLC may then report either, since a `shutdown` that closed the lane first turns the
`initialize()`'s emission into a late no-op and leaves only the cut-off.

The two "holds a lock while it waits" mutants are the negation of the class comment's claim, "the lane thread holds no
lock while it waits". The issue that added this model proposed "the lane takes the write lock", which was ill-posed.
Taking it around the submission only, and releasing it before the wait, is harmless: TLC finds no error, since nothing
waits on the lane while holding a lock and only one lane emission runs at a time. Holding either lock across the wait
deadlocks: the write lock always, the read lock only once a writer has queued.

## How it is compared with the code

Neither trace validation nor replay: most of the model is the SDK's, and its lock cannot be recorded or driven from this
repository. `OrderedEmitterSdkSpec` (core) runs the real lane against the real SDK (an isolated `OpenFeatureAPI`) and
checks the model's claims there:

| Check | What it ties to the model |
|:--|:--|
| "the slot follows the order of enqueue while writers keep taking the write lock" | `SlotOrderFollowsReceipt`, `EmissionsLand` and no deadlock, with `Writer`s taking the write lock throughout |
| "while a setProviderAndWait holds the write lock, one emission is handed over and none lands" | `ERead` waiting on `CanRead`, and `Lane` handing over one emission at a time |
| "close gives up within its bound behind a held write lock, and what was still queued is never delivered" | `Stalled` and the cut-off `Witness.cfg` shows (`NoDrop` fails under `setProviderAndWait`), with a `setProviderAndWait` on another slot holding the lock in place of one whose `shutDownOld` closes the lane |

The hold is checked against the code the same way: `EventBeforeInitTaskSpec` (core) holds a build, a swap and a
rollback after their bind, with the SDK's init-task thread started late, and has the provider report READY meanwhile;
each still initializes it once. `EventHoldSpec` (core) drives the hold directly: events stay held, in order, until the
queued call enters; a shutdown that cancels the call drops them and the lane stops at once; and the hold counts
overlapping bindings; and it drops a state event reported before a later `initialize()` entered, but not a
configuration change nor one a reused manager still holds. `ManagedProviderEventEpochSpec` (core) delivers callbacks
late across a later `initialize()` and a registry's retry, and `RollbackOldEventSpec` (core) does so across a failed
swap's rollback. `RollbackQueuedEventSpec` (core) has a provider report an
ERROR during a failed swap's rollback; the restored provider stays Ready. `MultiProviderStatusAfterInitSpec` (core) holds
the SDK's thread before it writes `READY` and has a chain's member report an ERROR meanwhile; the status ends as Error. Removing the release in the call's claim, the release in the shutdown, or turning the binding count into a flag each
fails one of them.

Each check fails when the lane's code is changed: dropping `.await()` from `emitAndAwait`, a lane of two threads, and a
`close()` without its bound. The SDK's own actions (`Emitter`, `Writer`, `Shutdown`) and the mutants where the lane
holds a lock cannot be put into the code, so they stay in the model only.

## What is outside the model

- **Time.** `close()`'s bound elapses only while the lane is stalled: its emission waits for the lock, and the lock's
  holder is itself waiting (`Stalled`). This assumes the bound is long next to one uncontended emission. Under that
  assumption the library's lock use never cuts an emission off (`NoDrop`), and only `setProviderAndWait` does. In real
  time, a lane that is slow but not stalled, with a long queue or a slow handler submission, can still be cut off at
  3 s.
- **Handler bodies.** The SDK submits them to another pool, after the lock is released. Their contents and order are
  not modelled.
- **The delegate's pool size.** It is unbounded, one thread per emission, as the SDK's cached pools are.
- **Interrupts.** `Awaitable.await()` ignores them, which is why the lane's thread is a daemon. `close()`'s
  `shutdownNow()` cannot cut a stalled wait short, and the model has no interrupt step.

## When its code changes

`code-paths` lists the code this model describes. A pull request that changes one of those files without changing this
directory states why in its description, with a line `formal/lane: unaffected because <reason>`; the `Formal model`
workflow's `model-or-reason` job checks it.
