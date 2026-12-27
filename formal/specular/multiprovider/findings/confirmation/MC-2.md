# MC-2

Status: REPRODUCED
Run: zof-multiprovider-1

# MC-2: chain members come up after the chain has shut them down, and stay up

- **Source**: MC
- **Novelty**: NEW
- **Location**: `core/src/main/scala/zio/openfeature/internal/LongAwareMultiProvider.scala:129` (also `:135` and `:111`)
- **Severity**: Medium (the finding says High)
- **Reproduction**: Level 0, `repro/test_bugMC-2_members_left_up.sh` and `repro/test_bugMC-2_unleash_member.sh`

D-2, its interrupt variant and D-3 each reproduce separately, using only the public API.

## Description

`shutdown()` shuts each member down once and records only that it ran. Two kinds of member survive it:

- **D-2:** the member's `initialize()` is still running, and then succeeds. Interrupting the initializing thread has the same effect without a call from the owner.
- **D-3:** the member's `initialize()` is still queued in the SDK's pool, because there are fewer processors than members. It starts after the member's own `shutdown()` has returned.

The flag at `:129` then absorbs every later `shutdown()`. That includes the cleanup the SDK's `initialize` makes when another member fails (`MultiProvider.java:159-166`). The member keeps polling its flag server, and the library logs nothing at INFO or above.

**How much of this is the library's own:**
- **D-3** breaks the library's own rule from #1055. The SDK's `MultiProvider` also starts the queued call, but there the next `shutdown()` stops the member.
- **D-2 with a failing member** happens only with this class. The SDK's own cleanup would have stopped the member.
- **D-2 without a failure, and the interrupt variant,** also leave a member up on the SDK's class, but only until the next `shutdown()`. The chain makes it permanent.

**Assumption in `formal/acquire/README.md:41`** ("A failing chain has already shut itself down, and `LongAwareMultiProvider.shutdown` absorbs the second call"): the run **breaks** it.
- In `D2-chain` the owner's call comes first, and the chain's own cleanup is the one absorbed.
- In `D2-acquire` the timeout discards the stack while it is still initializing.
- It holds when nobody calls `shutdown()` during `initialize`.

**Why Medium:** it needs an initialization that outlives `initTimeout`, or a release during start-up. It also needs a member that doesn't abort (D-2) or fewer processors than members (D-3). No flag value is wrong; each failed attempt can leak a running client.

**Prior reports:** I searched this repo's issues and PRs in all states, and `open-feature/java-sdk`. The closest are #1055 (same shape, fixed in the wrapper only) and #813 (why the flag exists). #1125 and #1126 are other mechanisms.

## Trigger scenario

**D-2** (`MC_hunt_s1_members_start.MemberNotLeftUp.out`)
1. The chain initializes A and B. A fails while B waits for its backend.
2. The owner calls `chain.shutdown()`, and B's `shutdown()` returns.
3. B's backend answers, and B's `initialize()` returns.
4. The SDK's cleanup call is absorbed, and `chain.initialize()` throws.

The only difference from the counterexample is that the owner's call returns before B's `initialize()` does, not after.

**D-2, interrupt** (`MC_hunt_s1_interrupt.MemberNotLeftUp.out`): the interrupt makes the SDK clean up while B is still initializing, and B then comes up.

**D-3** (`MC_hunt_s1_members_start_pool1.NoQueuedInitAfterShutdown.out`): with one processor, B is queued behind A. The chain is shut down, A finishes, and B's `initialize()` starts.

In practice the early shutdown comes from:
- a sync build past `initTimeout` (`FeatureFlagsFactories.scala:317-327`)
- a discarded `fromAcquireAsync` stack (`FeatureFlagsFactories.scala:756-768`)
- a layer released during an async start

## Developer intent

These say the member should not be left running:
- `ManagedProvider.scala:452-454`: "the provider is never initialized after its shutdown".
- `DeferredProvider.scala:30-31` (extras): "`shutdown()` racing an in-flight `initialize()` shuts the delegate down once construction completes, instead of leaking its poller / HTTP client."
- `FeatureFlagsFactories.scala:751`: "A provider that does not make it into service is dead: shut it down".
- `docs/providers.md:66`: "Either way the provider is shut down once it has failed".

These accept part of D-2, but not that later shutdowns are absorbed:
- #1055: "A shutdown that arrives while a call is *running* is a different case and stays as it is".
- `FeatureFlagsFactories.scala:821`: "best-effort against an init still running".

No existing test shuts a chain down during `initialize`.

## Reproduction result

```
bash .specular-output/repro/test_bugMC-2_members_left_up.sh    # exit 0, about 11 s
bash .specular-output/repro/test_bugMC-2_unleash_member.sh     # exit 0
```

Both scripts exit 0 while the defect exists, so they will start failing once it is fixed. All 33 scenarios in the main script ended as predicted in six full runs, two of them with the final code.

```
=== D2-chain: A fails; the owner's shutdown lands while B initializes
   1. B.initialize() starts
   2. A.initialize() threw
   3. the owner calls chain.shutdown()
   4. B.shutdown() returned
   5. chain.shutdown() returned to the owner
   6. B's backend answers its first request
   7. B.initialize() returned: B is up and polls
   8. chain.initialize() threw java.util.concurrent.ExecutionException: java.lang.RuntimeException: A's backend refused it
   9. everyone has let go: B.initialize() x1, B.shutdown() x1, STILL POLLING
  10. shutdown() called again: B.initialize() x1, B.shutdown() x1, STILL POLLING
   => LEFT UP for good
=== D2-interrupt: the initializing thread is interrupted, no call by the owner
   1. B.initialize() starts
   2. the initializing thread is interrupted
   3. B.shutdown() returned
   4. chain.initialize() threw java.lang.InterruptedException
   5. B's backend answers its first request
   6. B.initialize() returned: B is up and polls
   7. everyone has let go: B.initialize() x1, B.shutdown() x1, STILL POLLING
   8. shutdown() called again: B.initialize() x1, B.shutdown() x1, STILL POLLING
   => LEFT UP for good
=== D3-chain: B, queued behind A, is initialized after its shutdown()
   1. A is initializing; B.initialize() has not started
   2. the owner calls chain.shutdown()
   3. B.shutdown() returned
   4. chain.shutdown() returned to the owner
   5. A's backend answers its first request
   6. B.initialize() starts, AFTER its shutdown() has returned
   7. B.initialize() returned: B is up and polls
   8. chain.initialize() returned
   9. everyone has let go: B.initialize() x1, B.shutdown() x1, STILL POLLING
  10. shutdown() called again: B.initialize() x1, B.shutdown() x1, STILL POLLING
   => LEFT UP for good
```

Selected summary rows, first with four processors, then with one:

```
D2-chain                LEFT UP for good              A fails; the owner's shutdown lands while B initializes
D2-chain-sdk            came up, then shut down       control: the SDK's MultiProvider, whose own cleanup reaches B
D2-chain-aborting       never came up                 control: B aborts its initialize() when shut down
D2-none-fails           LEFT UP for good              no member fails
D2-none-fails-sdk       up until the next shutdown()  comparison: the SDK's MultiProvider
D2-interrupt            LEFT UP for good              the initializing thread is interrupted, no call by the owner
D2-interrupt-sdk        up until the next shutdown()  comparison: the SDK's MultiProvider
D2-build                LEFT UP for good              fromProvider past initTimeout; B's backend answers within the SDK's 3 s
D2-build-late-intr      never came up                 mask: the SDK's interrupt ends B's I/O
D2-release              LEFT UP for good              no failure: the app is released while the chain starts asynchronously
D2-acquire              LEFT UP for good              fromAcquireAsync, default compose, real provider slower than initTimeout

D3-chain                LEFT UP for good              B, queued behind A, is initialized after its shutdown()
D3-chain-sdk            up until the next shutdown()  comparison: the SDK's MultiProvider
D3-chain-deferred       never came up                 control: B behind a DeferredProvider, which refuses a late initialize()
D3-build                LEFT UP for good              fromProvider past initTimeout; A's backend answers within the SDK's 3 s
D3-build-late           never came up                 mask: A's backend answers after the SDK's interrupt cancelled B's call
D3-release              LEFT UP for good              no failure: the app is released while the chain starts asynchronously
D3-acquire              LEFT UP for good              fromAcquireAsync, default compose: the fresh fallback is the queued member
D3-race                 LEFT UP for good              no latch at all: A's wait ends because of the shutdown
```

`D3-race` left B up in 14 to 47 of 100 rounds, depending on the run. With four processors, the D-3 controls all end "came up, then shut down".

The same defect with the unmodified OpenFeature Unleash provider (0.1.3-alpha) against a stub Unleash server:

```
=== acquire left-up, availableProcessors = 4
   1. the app builds fromAcquireAsync(unleash, fallback) with initTimeout = 300 ms
   2. AcquireStatus is Failed(zio.openfeature.ProviderSwapFailed: Provider swap failed: ProviderInitializationFailed(java.util.concurrent.TimeoutException: Provider initialization exceeded PT0.3S))
   3. the Unleash server answers the first fetch
   4. the app reads greeting = 'served by the fallback'
   5. the app is released
   6. after the release: 2 polls from 'unleash' so far, then 3 more => STILL POLLING
   => LEFT UP
=== queued left-up, availableProcessors = 1
   1. the app builds fromProvider(multiProvider(List(primary, secondary))) with initTimeout = 300 ms
   2. the build failed and its scope closed: java.util.concurrent.TimeoutException: Provider initialization exceeded PT0.3S
   3. polls from 'secondary' so far: 0
   4. the primary server answers the first fetch
   5. after the build failed: 2 polls from 'secondary' so far, then 3 more => STILL POLLING
   6. after one more chain.shutdown(): 5 polls from 'secondary' so far, then 3 more => STILL POLLING
   => LEFT UP
```

By reading only, ConfigCat 0.2.1 and GO Feature Flag 2.3.0 (in-process evaluation) are exposed in the same way.

## Recommendation

Have the chain track each member's `initialize()` call:
- **Not started when the chain is shut down:** refuse it.
- **Running at that point and then succeeds:** shut that member down once more.

In a scratch copy with this change, none of the 16 left-up scenarios stayed up and no control changed. I did not run the repo's test suite, on either the original or the scratch copy.

**Decision for the maintainers:** how to treat a member that is still initializing.
- **Shut it down at once, and again if it comes up (recommended).** Members that abort still stop early, but this makes an exception to "once per initialization" (#813).
- **Shut it down only after `initialize()` returns.** This keeps a single call, but a stuck member is never told to stop.

**Also needed:**
- Correct the comment at `LongAwareMultiProvider.scala:121-122` and the README assumption.
- Add regression tests from `D2-chain`, `D2-interrupt` and `D3-chain`. The last needs `-XX:ActiveProcessorCount=1` or more members than processors.

**Workaround for D-3:** wrap members in `DeferredProvider`, which forwards no events.

## Checklist

1. **Did Level 0 or 1 alone trigger it? Yes, Level 0.** The tests control when the stub flag server answers. The chain-level cases also make the owner's `shutdown()` call or the interrupt themselves. D-3 uses `-XX:ActiveProcessorCount=1`, which gives the JVM the processor count of a one-CPU container.
2. **Injected state:** not applicable; there was no state injection or source patch.
3. **Who sees the wrong outcome?** The application whose build or swap failed, or that was released, and its flag server, which keeps receiving polls. The library callers are `FeatureFlagsFactories.scala:317-327` and `:756-768`, shown with the real Unleash provider.
4. **Is it permanent? Yes, on these paths.** The member still polls after the build failed or the layer was released, and after another `shutdown()`. By reading, only a new initialize-and-shutdown cycle of the same chain would reach it, and these paths never make one.
   - **Partial mask:** on an API the instance owns, the SDK's interrupt after 3 s hides some cases (`D2-build-late-intr`, `D3-build-late`).
   - It does not cover shared APIs, `fromAcquireAsync`, I/O that ignores interrupts, or members that come up within 3 s, so this is not `MASKED`.

The logs are `repro/MC-2.*.log`.
