# Acquire.tla actions and the code

Each action of `Acquire.tla` under `Fix`, the code that takes it in `FeatureFlagsFactories.scala` (`FFF`), and the
`LifecycleProbe.Point` a run records for it. Every point is recorded right after the step's effect: a shutdown has
returned, a scope has closed, a reference is set. `trace_labels.py` turns the points into labels; its docstring gives
the exact rules.

| Action | Code | Probe point |
|:--|:--|:--|
| (none: numbers the attempts) | `acquireAttempt`, its scope made | `AcquireAttemptStart(attempt)` |
| `AttemptOk` | `acquireAttempt`: `verify` passed, `owned` and `candidate` set | `AcquireAccepted(attempt, provider)` |
| `VerifyFails` | `verify` failed (`AcquireVerifyFailed`), and the attempt's caller releases the provider (`Arrival.Rejected`): `shutDownOwned`, then the scope's close | `AcquireRejected(attempt, provider)` |
| `Timeout` | `Timeouts.failAfter` fires, `abandonable` gives up, and the attempt's `catchAllCause` marks it `Abandoned` | `AcquireAbandoned(attempt, interrupted = false)` |
| `AcquireFails` | `acquire` fails: the attempt's caller closes its scope (`Arrival.AcquireFailed`), in its `catchAllCause` | `AcquireFailed(attempt)`, then `AcquireAbandoned` |
| `LateArrive(a)` | an abandoned attempt's constructor, or its `verify`, returns: `release`, then `ZIO.interrupt`; a `verify` the abandonment interrupted is released by the attempt's caller, as a rejected one is. An attempt abandoned after `verify` passed is released by its handler | `AcquireLateArrival(attempt, provider)`, or `AcquireRejected` without `AcquireVerifyFailed`. Either may be recorded before the attempt's `AcquireAbandoned`, which is then taken first |
| `LateFail(a)` | an abandoned attempt's constructor fails, or is interrupted once it suspends: its scope closes | `AcquireFailed(attempt)` after `AcquireAbandoned` |
| `Compose` | `constructAndSwitch`: `compose`, then `owned := stack`, uninterruptible | `AcquireComposed(stack)` |
| `InitOk` | `boundedInitialize` and `verifyProviderState` of the stack | `AcquireStackInit(true)` |
| `InitFails` | they fail: `recordConstructionOutcome` runs `discardOwned` | `AcquireStackInit(false)`, then `AcquireDiscarded` |
| `SwitchOk` | `switchProvider` with `owned := None`, uninterruptible | `AcquireSwitched(true)` |
| `SwitchRefused` | the switch refuses: `discardOwned` | `AcquireSwitched(false)`, then `AcquireDiscarded` |
| `FixRelease1` (`InterruptBetween`, `InterruptInInit`) | the release interrupts the `forkScoped` fiber; a finalizer registered just before `forkScoped` runs once it has ended. An attempt still waiting for its constructor is abandoned by it | `AcquireReleaseInterrupted`, or `AcquireAbandoned(attempt, interrupted = true)` |
| `FixRelease2` | `build`'s scope finalizer, `scopeFinalizer`: the API's shutdown | `ScopeClose` (the lifecycle point) |
| `StackReturns` | the SDK's call into the stack's `shutdown()` returns, after `api.shutdown()` may have stopped waiting for it after 3 s; the finalizer `awaitSwitchShutDown`, registered before `build`, waits for it before the scopes close | `ShutdownReturned` of the stack's `ProviderShutDown` recorded after `ScopeClose`; taken right after `FixRelease2` in a run that records neither |
| `FixRelease3` | the finalizer registered before `build`: `shutDownOwned` of what is owned, then the candidate's close | `AcquireReleaseOwned(owned)` |
| `FreshScope` (with every step) | `constructAndSwitch` makes the fresh fallback in a scope of its own (`freshScope`); `closeScopes` closes it, then the candidate, after the stack's shutdown, in `discardOwned` and in the acquisition finalizer; a compose that throws closes it in `constructAndSwitch` after the fallback's shutdown | none: its close is taken with the step that closes the candidate |
| (the outcome) | the test's counts once the layer was released | `End`, written by `AcquireRecording` |

`CurrentRelease1` to `CurrentRelease3`, and the other `Fix = FALSE` branches, are the code at 2.0.0: no code takes them.

## Runs the model does not cover

`trace_labels.py` skips these, naming the reason. A third, "a verify interrupted with its attempt in progress", is
defensive: only a `verify` that interrupts itself can record it, and no spec does.

| Reason | What happened | Why the model leaves it out |
|:--|:--|:--|
| an attempt after a rejected one | an attempt starts after `AcquireRejected` | `VerifyFails` ends construction |
| a compose that threw | `AcquireDiscarded` without `AcquireComposed` | the model's `Compose` cannot fail |
