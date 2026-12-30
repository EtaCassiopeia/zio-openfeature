# MC-7

Status: REPRODUCED
Run: zof-extras-1

## Description

A second `initialize()` on a `DeferredProvider` returns normally while the first is still building the real provider. `doInitialize` throws only if it finds `Shutdown` (`:85`). A call that loses the `compareAndSet` at `:67` and finds `Constructing` falls through, and the caller takes that for a completed start.

If the second caller has an SDK state manager of its own, the SDK stores READY for it. That is the case when one instance sits in two multi-provider chains or wrappers. `awaitReady` then succeeds, `FeatureFlagRegistry.getClient` hands out a client and `onProviderReady` handlers run. Meanwhile every read that needs this provider fails with `ProviderNotReady`.

- **The start fails:** the second domain stays Ready for good over a provider that is already shut down. No error event arrives and the init watchdog does not fire.
- **The start succeeds:** reads work once the provider is up, but the second domain's READY handlers ran too early and are not run again.
- **During the hand-over:** an evaluation can be answered by the real provider without that provider's own hooks.

Two domains that bind the same instance directly share one state manager and are not affected.

## Trigger scenario

1. Domains `checkout` and `search` each get their own chain, `multiProvider(List(EnvVarProvider(), vendor))`, where `vendor` is one shared `DeferredProvider`. Their layers are built in parallel.
2. `checkout` initializes first, and the vendor's constructor starts its network work.
3. `search` initializes, finds `Constructing` and returns. Its state manager stores READY.
4. The constructor throws. `checkout` reports the failure; `search` stays Ready.

The lasting effect needs an application that outlives the first domain's failed start, such as one with an async start or a registry. Flags that another chain member answers, such as an environment override, are still served.

## Developer intent

**For the finding**
- The comment at `:62-65` says that returning normally after a failed start "would make the SDK mark a provider that answers PROVIDER_NOT_READY forever as ready". That is what happens here.
- The ScalaDoc (`:33-35`) says `initialize` fails "so the SDK does not report a provider that can never serve as ready".
- #563 (fixed by #588) treated Ready-while-still-initializing as a defect, for domains that share a state manager.

**Against it**
- The no-op during `Constructing` was deliberate. The triage of #448 kept it because "the documented contract is 'second initialize is a no-op'". It does not consider a second state manager or a start that fails later.
- `docs/providers.md:466` says "A provider belongs to one wrapper at a time". Read alone, that would rule out this setup, but the passage is about replacing one wrapper with another in a swap. The docs ask for one instance per domain only for domain-scoped providers (`docs/extras.md:243-246`), and nothing in the library or SDK refuses it.

**Known status**
- I searched the upstream issues and PRs in all states, including those merged on 2026-12-28 and 2026-12-29, plus the file's git history and the archived reports. None reports this mechanism.
- #1085, which tracks this review, lists the scenario only as a question to check.
- It looks unfixed on `main` (`400cf93b`): `DeferredProvider.scala` is identical, and the chain still marks a member READY when its `initialize()` returns. I compared the code there but did not run the test against it.

From reading `DeferredProviderSpec`, no test covers a second registration's readiness during `Constructing`.

## Reproduction result

The test uses the public API only, on the unmodified worktree at `f5621196`. Five logged full runs all exited 0, with `startup` hitting 20 of 20 rounds each time. A sixth run after the interruption gave the same output apart from timings. "Every read" in the log means reads of `new-checkout`, which only the vendor knows.

`repro/test_bugMC-7_second_init_reports_ready.sh`:

```
source: f5621196ce3d0a6a8e4ec08432adf559a6006c52
worktree: unmodified

[startup] round 1, 3.5 s after the start, 2.8 s after the vendor failed:
[startup]   checkout: /ready=false after 1964 ms, providerStatus=Fatal, boolean(new-checkout)=Left(ProviderFatal)
[startup]   search: /ready=true after 57 ms, providerStatus=Ready, boolean(new-checkout)=Left(ProviderNotReady(NotReady))
[startup]   observed      one domain passed /ready before the vendor was built and is still Ready, with every read failing: 20 of 20 rounds

[handlers] while the vendor's constructor runs: checkout=NotReady, search /ready=true, read=Left(ProviderNotReady(NotReady))
[handlers]   search's onProviderReady handler ran 1 time(s); its read answered Left(ProviderNotReady(NotReady))
[handlers]   observed      search is Ready while the first registration is NotReady
[handlers]   observed      a read through the Ready domain fails with ProviderNotReady
[handlers]   observed      its READY handler ran while it could not serve
[handlers] once the vendor is up: search reads Right(true); READY handler reads: checkout=List(Right(true)), search=List(Left(ProviderNotReady(NotReady)))
[handlers]   observed      checkout's handler ran once and could read the flag
[handlers]   observed      search's handler is never run again when the provider really comes up

[registry]   observed      getClient(search) handed out a client while the vendor was still starting
[registry] getClient(checkout) failed: ProviderInitializationFailed
[registry] 1 s later: search status=Ready, reads=Left(ProviderNotReady(NotReady)), vendor shutdown() calls=1
[registry]   observed      the first registration reports the failure
[registry]   observed      the second one stays Ready over a provider that is shut down
[registry]   observed      every read through it fails with ProviderNotReady
[registry]   observed      the registry keeps handing that client out

[sdk] CE states 2-5:  Bind(d1) .. Claim(d1); construct() is running
[sdk] CE states 6-11: setProviderAndWait(d2) returned=true; mState=(d1 -> NOT_READY, d2 -> READY)
[sdk]   d2 answers errorCode=PROVIDER_NOT_READY, message=Provider 'vendor' is not yet initialized
[sdk]   observed      ReadyImpliesServing is violated as in state 11
[sdk] _c2 states 11-15: construct() threw; mState=(d1 -> ERROR, d2 -> READY); d2 answers PROVIDER_NOT_READY
[sdk]   observed      SettledReadyServes is violated: d2 stays READY for good

[handover] during the hand-over: value=true, errorCode=null, vendor hook runs=0
[handover]   observed      the vendor answered without its own hook
[handover]   observed      the next evaluation runs that hook

[control] one instance bound to two domains: while building=(NotReady,NotReady), after the failure=(Fatal,Fatal)
[control]   observed      both domains wait
[control]   observed      both domains report the failure
[control] a chain over that instance, bound after the failure: failed: DeferredProvider 'vendor' was shut down or failed to start
[control]   observed      a second registration that finds Shutdown is refused by DeferredProvider
[control] one chain, sync build: failed: vendor: 401 Unauthorized
[control]   observed      the only chain over such a vendor fails to build

startup   BUG TRIGGERED
handlers  BUG TRIGGERED
registry  BUG TRIGGERED
sdk       BUG TRIGGERED
handover  BUG TRIGGERED
control   control clean
```

`repro/test_bugMC-7_second_init_reports_ready.sh permanent` (default timeouts, watched past the 30 s watchdog):

```
source: f5621196ce3d0a6a8e4ec08432adf559a6006c52
worktree: unmodified

[permanent] after 1 s: checkout=(Error,Left(ProviderNotReady(NotReady)))  search=(Ready,Left(ProviderNotReady(NotReady)))
[permanent] after 10 s: checkout=(Error,Left(ProviderNotReady(NotReady)))  search=(Ready,Left(ProviderNotReady(NotReady)))
[permanent] after 20 s: checkout=(Error,Left(ProviderNotReady(NotReady)))  search=(Ready,Left(ProviderNotReady(NotReady)))
[permanent] after 34 s: checkout=(Fatal,Left(ProviderFatal))  search=(Ready,Left(ProviderNotReady(NotReady)))
[permanent]   observed      the same domain was Ready, with its read failing, at every sample
[permanent]   observed      the init watchdog ended the other one only

permanent BUG TRIGGERED
```

The control isolates the cause. The same second registration, made after the failure instead of during construction, is refused, because `:85` then finds `Shutdown`.

## Recommendation

This fix has not been tried.

- **Fix:** a call that finds `Constructing` should wait for the first call's outcome. It then returns if the state became `Active`, and otherwise throws the same `FatalError` as `:85`. `shutdown()` during construction must release the waiting calls.
- **Not recommended:** throwing at once for `Constructing`. That would mark a registration as failed when it is about to work.
- **Docs and tests:** update the comment at `:62-65`, the ScalaDoc at `:33-35` and `docs/extras.md`. Turn `startup`, `handlers` and `registry` into regression tests in `DeferredProviderSpec`.

Medium severity fits: it needs one instance shared through two chains or wrappers, and the lasting effect also needs a failed start.

## Checklist

1. **Did Level 0 or Level 1 alone trigger it?** Yes, Level 0. `startup` and `permanent` have no timing control: the vendor's constructor takes 700 ms and throws. The other scenarios are Level 1, with latches only in the test's own vendor or hook code.
2. **Injected pre-condition?** Not applicable: no state injection and no source patch. The `sdk` scenario follows counterexample states 2-11, and `_c2` states 11-15, through real API calls.
3. **Which real consumer sees a wrong outcome?**
   - `FeatureFlagRegistry.awaitReady` (`core/src/main/scala/zio/openfeature/FeatureFlagRegistry.scala:366`) hands out a client that cannot read the vendor's flags.
   - `FeatureFlagsLive.awaitReady` (`core/src/main/scala/zio/openfeature/FeatureFlagsLive.scala:732`) makes the documented `/ready` probe (`examples/docs/src/main/scala-3/snippets/Lifecycle.scala:12`) return true.
4. **Is the bad state permanent?** Yes, when the start fails. The domain was still Ready at 34 s, nothing corrects it, and the instance cannot be restarted (`docs/extras.md:242`). When the start succeeds, the wrong status is temporary and only the early READY notification is lasting; the verdict rests on the failed start.
