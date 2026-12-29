Real coverage: 30/30 (100.0%); 25/30 without event-only actions

Counted by `python3 -I formal/specular/caching/harness/coverage.py` from the 31 traces in `traces/`, which `spec/Trace.tla` accepts in full. The
script fails if the line above, a status or a trace named for a path differs from what it finds.

**The denominator** is 30 of the 33 actions of `spec/base.tla`. `Expire` is the passing of time, `Done` is bookkeeping, and
`Change` is the delegate's configuration changing, which is outside the wrapper, zio-cache and the SDK. `Evict` counts:
zio-cache's code does it, on the evaluating thread.

**What is real.** The wrapper, its lane, zio-cache and the SDK's `InMemoryProvider` as the delegate, with the SDK's own event
emitter. The recorder stands where they meet (`INSTRUMENTATION.md`, Section 3) and passes every call on. Bad results are the
SDK's own: a flag whose targeting picks no variant (`DEFAULT`), or a value of the wrong type (`TypeMismatchError`). Interrupts
come from `Thread.interrupt` and from the timeout of a real `CircuitBreakerProvider`, expiry from a real `ttl` of 150 ms or
3 ms, evictions from `maxEntries = 1`.

**What `covered` means here.** The code has something of what the action writes, and the record, or a look at the state right
after it, carries what was read there. `python3 harness/negative_controls.py` gives each such field another value, one at a
time, and requires that `Trace.tla` rejects the trace. It also takes out the record of each `event only` action. 69 altered
traces, all rejected.

**Concurrency.** In each recording about 400 of the 2,700 pairs of calls on different threads overlap in time, in 28 of the
31 traces.

Short names, as in `spec/base.tla`: CP `CachingProvider.scala`, DC `DelegateEventChannel.scala`, OE `OrderedEmitter.scala`, at
85046bc; ZC zio-cache 0.2.8 `Cache.scala`; EP the SDK's `EventProvider.java`, 1.23.0.

## Actions

| Action | Status | Driven and observed by | Reason if not covered |
|--------|--------|------------------------|-----------------------|
| Change | excluded | | The delegate's configuration, outside the wrapper, zio-cache and the SDK. It has a record all the same, with the version read from the provider's flag store |
| DelegateEmit | covered | `updateFlag` and `emitProvider*` of the SDK's provider run the real `emit()` (EP:97-125). The event's kind, and the version in the provider's flag store (`traces/events.ndjson`: all four kinds) | |
| EvReceive | event only | A thread of the provider's emitter runs the wrapper's callback (EP:117, CP:185). Its event is checked too (`traces/overlapping-callbacks.ndjson`) | |
| EvBump | covered | The callback bumps the epoch (CP:391): `currentGeneration` before it, and again when it goes on to `map.clear()` (`traces/overlapping-callbacks.ndjson`) | |
| EvClear | covered | The callback clears zio-cache's map (ZC:263). The entry under each epoch right after (`traces/overlapping-callbacks.ndjson`) | |
| EvEnqueue | covered | The lane's executor has taken the callback's task (OE:57), or the callback has returned and it has not. Then the executor's queue (`traces/events.ndjson`, `traces/event-after-close.ndjson`) | |
| LaneSend | covered | The wrapper's handler gets the event, on the wrapper's own emitter while the lane waits (OE:57, :112): which one, and its kind (`traces/events.ndjson`) | |
| CStart | covered | The wrapper passes the key it built to `cache.get`: the epoch in it (CP:304) (every trace with an evaluation) | |
| CGet | covered | What zio-cache's `map.get` or `putIfAbsent` returned (ZC:190-216): nothing, another's lookup, an expired entry or a hit, and whose (`traces/expired-read-race.ndjson` has all four) | |
| CExpired | covered | zio-cache removes the entry it read (ZC:211): whether it was still there (`traces/expired-read-race.ndjson`: yes and no) | |
| CEval | covered | The SDK's provider evaluates the flag, or throws: the outcome, for whom, and the version of the flag it found (`traces/ordinary.ndjson`, `traces/shared-default.ndjson`, `traces/joined-failure.ndjson`) | |
| CWrite | covered | zio-cache writes the outcome back (ZC:283): what it writes, and the entry it replaces (`traces/evicted-pending.ndjson`: a newer one). A joiner shows what its promise was given | |
| CAwait | covered | The joiner's fiber resumes (ZC:207), and ends with the outcome it was given (`traces/joined-failure.ndjson`) | |
| CTail | covered | The end of the lookup's fiber: whether it called `cache.invalidate` (CP:312, :317), and the entry that removed (`traces/shared-default.ndjson`: another's running lookup) | |
| CInterrupted | covered | The waiting thread is interrupted: the entry its fiber removed (CP:312), and what the caller got (`traces/interrupted-joiner.ndjson`, `traces/breaker-timeout.ndjson`) | |
| CRetry | covered | `cache.invalidate` before the second evaluation (CP:329): the entry it removed (`traces/shared-failure.ndjson`) | |
| CRetryEval | covered | The second evaluation, past the cache (CP:330), as `CEval` (`traces/joined-failure.ndjson`) | |
| Expire | excluded | | The passing of time. A read that finds the entry expired shows it (`CGet`, `saw` = `old`) |
| Evict | covered | zio-cache removes the flag's key while another flag is evaluated (ZC:306-313): the epoch and the entry (`traces/evicted-pending.ndjson`, `traces/evicted-complete.ndjson`) | |
| DirectBump | covered | The application's `invalidateAll` (CP:389-391), as `EvBump` (`traces/expiry-and-invalidation.ndjson`) | |
| DirectClear | covered | As `EvClear` (`traces/expiry-and-invalidation.ndjson`) | |
| StopEnter | covered | The wrapper releases the channel (CP:217, DC:36-42), or a later call returns with nothing done: `shutdownRan`, and the attachment in the SDK (`traces/second-shutdown.ndjson`) | |
| StopLaneClose | covered | `lane.close()` shuts the lane's executor down (OE:77-86): the lane's own state (`traces/second-shutdown.ndjson`) | |
| StopDrain | event only | Its wait for the lane has ended (OE:88). The executor's queue is read, and is empty (`traces/events.ndjson`) | |
| StopBump | covered | `invalidateAllNow()` of `shutdown()` (CP:219), as `EvBump` (`traces/lookup-across-shutdown.ndjson`) | |
| StopClear | covered | As `EvClear` (`traces/lookup-across-shutdown.ndjson`) | |
| StopDelegateEnter | event only | The wrapper calls the provider's `shutdown()` (CP:220). Its emitter still runs (`traces/cached-across-shutdown.ndjson`) | |
| StopDelegateReturn | covered | The SDK's `shutdown()` has ended: the provider's emitter has terminated (`traces/cached-across-shutdown.ndjson`) | |
| StopSuper | event only | `super.shutdown()` (CP:221) has ended: the wrapper's own emitter has terminated, for which the model has no variable (`traces/second-shutdown.ndjson`) | |
| InitAttach | covered | The wrapper takes the provider's channel (CP:193-196, DC:25-33), has it already, or refuses: which, and the attachment in the SDK (`traces/initialized-twice.ndjson`) | |
| InitDelegateEnter | event only | The wrapper calls the provider's `initialize()` (CP:200). Its state, and whether its emitter had terminated (`traces/late-init.ndjson`) | |
| InitDelegateReturn | covered | The SDK's `initialize()` has ended: the provider's state is `READY` (`traces/late-init.ndjson`) | |
| Done | excluded | | Bookkeeping: everything has ended |

## Unobservable Fields

| Field | Why it has no code counterpart |
|-------|--------------------------------|
| `received`, `em[e].after` | Which callbacks began or ended before which: the history that `ReemitInReceivedOrder` compares with |
| `em[e].covers`, `dcov`, `scov`, `invalidatedAt` | The version an invalidation covers. The code counts epochs, not versions |
| `dropped`, `top` | Which lookups lost their entry, and the newest version written under an epoch: what `SingleFlight` and `CachedReadsNeverGoBack` compare with |
| `floor`, `newest`, `late` | What an evaluation may be held to, noted when it starts |
| `sentLate`, `initLate` | That a delivery or an `initialize()` came too late |
| `cpc`, `dpc`, `spc`, `ipc`, `em[e].st`, and "running" in `dinit` and `dshut` | Where a thread or a call is. No variable of the code says so; the record itself does |

## Bug-Relevant Paths

`coverage.py` checks that each trace takes the steps of the path in order, and which Scenario invariants of `base.tla` it
breaks. For the `D-` rows that is the same set in every order in which `Trace.tla` accepts the trace. The held traces of the
Scenarios break none.

**With nothing held.** In the `contended` runs callers, changes, interrupts and `shutdown()` come at random moments, and the
delegate takes 0 to 3 ms to answer. What such a run breaks differs from one recording to the next. Over ten recordings, D-1
happened in 4 of the 20 `contended-interrupt` runs (`SingleFlight`) and D-5 in 3 of the 20 `contended-shutdown` runs
(`NoCacheAcrossShutdown`), in every accepted order and by the same steps as in the held traces. The other 80 runs broke none.
`coverage.py` lists what the present ones break: `contended-interrupt-1` is a run with D-1, and for `contended-shutdown-2` it
depends on whether an evaluation began before or after `shutdown()` returned.

| Scenario or ledger row | Trace that reaches the trigger path | Reason if none |
|------------------------|-------------------------------------|----------------|
| Scenario 1 | `traces/expired-read-race.ndjson`: two readers of one expired entry, and a lookup that outlasts the ttl. `traces/expiry-and-invalidation.ndjson`: an expired read between the bump and the clear. `traces/evicted-pending.ndjson`: the entry of a running lookup evicted. `traces/evicted-complete.ndjson`: a `DEFAULT` result evicted before its caller removes it. With nothing held: `traces/contended-expiry-*.ndjson`, `traces/contended-eviction-*.ndjson` | |
| Scenario 2 | `traces/joined-failure.ndjson`: joiners of a failed lookup evaluate again. D-1 and D-2 below. With nothing held: `traces/contended-interrupt-*.ndjson` | |
| Scenario 3 | `traces/events.ndjson`: the four kinds, with evaluations from the wrapper's handler. `traces/overlapping-callbacks.ndjson`: a callback overtakes another, and two invalidations overlap. `traces/event-after-close.ndjson`: callbacks that end, or begin, after the lane has closed | |
| Scenario 4 | `traces/lookup-across-shutdown.ndjson`: lookups that an `invalidateAll` and a `shutdown()` overtake. D-5 below. With nothing held: `traces/contended-shutdown-*.ndjson` | |
| Scenario 5 | `traces/initialized-twice.ndjson`: a second `shutdown()` after the first. During it: D-3 below | |
| Scenario 6 | `traces/initialized-twice.ndjson`: `initialize()` twice, and refused after `shutdown()`. Overlapping it: D-4 below | |
| D-1 | `traces/interrupted-joiner.ndjson` breaks `SingleFlight` and `CachedReadsNeverGoBack`. `traces/breaker-timeout.ndjson`, through a real circuit breaker, breaks `SingleFlight` | |
| D-2 | `traces/shared-default.ndjson` (a `DEFAULT` result) breaks `SingleFlight` and `CachedReadsNeverGoBack`. `traces/shared-failure.ndjson` (a failed lookup) breaks `SingleFlight`, twice | |
| D-3 | `traces/second-shutdown.ndjson` breaks `ShutdownWaits` and `NothingReemittedAfterShutdown` | |
| D-4 | `traces/late-init.ndjson` breaks `NoInitAfterShutdown`. The hold is at the start of the delegate's `initialize()`: the wrapper has no hook between CP:199 and :200 | |
| D-5 | `traces/cached-across-shutdown.ndjson` breaks `NoCacheAcrossShutdown` | |

D-6, D-7 and D-8 are `CR` rows: they are not in the model and need no trace. `spec/experiments/output.txt` shows them.
