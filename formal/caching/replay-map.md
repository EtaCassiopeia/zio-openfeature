# Replay map: model action to code

`CachingReplaySpec` replays the behaviours of `Generate.tla` through the real `CachingProvider`
(`extras/src/main/scala/zio/openfeature/extras/CachingProvider.scala`) and its `AnswerCache`, under a schedule the test
controls. Not trace validation: a probe could not be recorded atomically with its step.

What the test controls or observes:

- **The delegate** (`ReplayDelegate`, a `GatedProvider` of `CachingInvalidationRaceSpec`) holds every call at two gates.
  Gate A sits before it reads its version `pv`: reaching it is a `CGet` miss, and releasing it is `CEval`. Gate B sits
  before it returns: releasing it is `CFinish`, with the model's result `r`. Each caller passes its number as the default
  value, which reaches the delegate through its own call, so every call is told to its caller.
- **Callers**: one thread each. A caller starts at `CGet`.
- **Hit, join or miss**: the cache's hit count and the caller's thread. A miss reaches gate A. A join counts a hit and
  parks without returning. A hit counts a hit and returns.
- **Invalidation**: the delegate's `emitProviderConfigurationChanged(...).await()`, which reaches `onDelegateEvent`.
- **Giving up**: the test interrupts the caller's thread while it waits.
- **State**: the `private[extras]` `probe` on `CachingProvider`: whether an entry is held for the key, the number of
  entries, and the hit and miss counts.

## Fused steps

The test cannot split a joiner's wake-up once the call it shares has finished (`CAwait`, `CShared`): its thread runs on
to its return, or to the delegate. `Generate.tla`'s `GNext` restricts `Next`: while a joiner is in the middle of this
(`Busy`), only the processes in the middle of one may step, and a waiter gives up only before the call has finished.
Every generated behaviour is still a behaviour of `Caching`. The replay compares the state only when `Busy` is empty
(`Settled`).

| Model action | Code | Replay |
|:--|:--|:--|
| `Change` | no library code: the delegate's version bump | bump `pv`; the loop's exit does nothing |
| `IQueued` | the event is queued | nothing: the event is held until `IClear` |
| `IClear` | `onDelegateEvent`: `answers.clear()` | emit `CONFIGURATION_CHANGED` and await it |
| `CGet` | `AnswerCache.get` | start the caller; wait for gate A (miss), a hit counted and the thread parked (join), or a return (hit) |
| `CEval` | `attempt(call)` | release gate A; wait for gate B |
| `CFinish` | `finish` | release gate B with the model's `r`; wait for the caller to return |
| `CAwait` | `await` | to give up, interrupt the thread and wait for it to return; a wake-up does nothing |
| `CShared` | the `Shared` cases of `cached` | wait for the caller to return, or for its retry to reach gate A |
| `CRetryEval` | `AnswerCache.attempt(call)` | release gate A, wait for gate B, release it with the model's `r`, wait for the return |
| `Done` | | nothing: the end of a behaviour, repeated to its depth |

The delegate answers `r@pv`. `ok` is reason `STATIC`. `soft` is reason `DEFAULT`. `fail` throws, or answers with error
code `GENERAL`, chosen per behaviour from its name.

## Compared once settled

- Each caller's answer, once the model's has returned: `ok`, `soft`, `fail` with its `pv`, or the error of a caller that
  gave up. An `ok` has reason `CACHED` iff the model's `~ran`; a `soft` has reason `DEFAULT`, shared or not. A caller the
  model has not returned must not have returned.
- The delegate calls of each caller: the model's `CEval` and `CRetryEval` steps.
- The model's `entry.st = "absent"` against the cache holding no entry, and the number of entries.
- The cache's hit and miss counts against the model's `CGet` steps.

Every wait is bounded (5s; the delegate holds a gate for 30s on its own, so a held call never lets itself go): a gate
that is never reached fails the behaviour. At the end of a behaviour every step the model did not take stays untaken (a
caller held at a gate stays held, an event not handled is not emitted) until the final state has been compared.

## What the spec requires

It fails when a label above or a named case is never reached: a call that finishes after its entry was cleared; a join on
a failed call, then its retry; a hit on a kept `ok`; a `soft` result that gets removed; `fail` as an exception and as an
error code; a waiter that gives up; a behaviour that ends with a caller held. `targets.py` writes the targeted behaviours
in `mbt-regressions/`, among them the counterexample of witness.py's `InFlightNeverStale`.

`codemutants.py` puts four bugs into the source, one at a time, and requires the replay to turn red with a mismatch of
the named field among both the generated and the targeted behaviours:

| Mutant | Field |
|:--|:--|
| a kept answer is `put` under its key when its call finishes, cleared or not | `map`: the cache holds an entry the model does not |
| a bad answer is not removed | `map` |
| a sharing caller never retries | `retry`: it returns instead |
| the retry goes through `answers.get` | `map`: the retry's entry stays in the cache |
