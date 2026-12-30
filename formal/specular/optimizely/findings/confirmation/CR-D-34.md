# CR-D-34

Status: REPRODUCED
Run: zof-optimizely-1

# CR-D-34: An interrupted `make` leaves a datafile poller that nobody can stop

- **Source**: Code Review
- **Novelty**: NEW
- **Status**: REPRODUCED
- **Severity**: High. The harm is bounded but visible outside the process: extra threads and extra requests to the datafile host. No flag value is wrong.
- **Location**: optimizely/src/main/scala/zio/openfeature/optimizely/OptimizelyProvider.scala:274-288 (the poller starts at `:499`)
- **Reproduction test**: `repro/test_bugCR-D-34_interrupted_make.sh` with its harness `.scala`, reached at Level 0

I searched all 582 issues and 698 PRs, the advisories, and the reports committed in the repository. None describes this mechanism at this site. The nearest, #813/#817, is the same kind of leak in `fromAcquireAsync` and was fixed only there.

## Description

`make` builds the client in one `ZIO.attempt`, and that build starts the SDK's datafile poller. An interrupt that arrives meanwhile doesn't stop the build; it discards the result, which is the only handle to the poller. The caller gets no provider to shut down, so the poller keeps fetching until the JVM ends.

## Trigger scenario

1. An application builds the published quick-start layer (`examples/docs/src/main/scala-3/snippets/Optimizely.scala:17-24`) next to another layer, such as a database.
2. The database refuses the connection while `make` is running. ZIO builds the two layers in parallel, so it interrupts the flags layer.
3. The client build finishes with its poller started, and ZIO drops the result.
4. The application retries its layers. Each attempt can leave another poller.

A `timeout` around `make` can do the same, but only a very short one: 10 ms on a cold `make`. The harm also needs a process that lives on, because the poller's thread is a daemon.

## Developer intent

- **`make`'s scaladoc** (`OptimizelyProvider.scala:224-231`) makes the caller responsible for shutting down "the returned provider". It recommends `scoped` or `layer`, but doesn't mention interruption. The quick start itself uses `make`.
- **`OptimizelyPollingLifecycleSpec.scala:11-14`** promises that no background retry loop "survives the provider's lifecycle".
- **`CHANGELOG.md:2929-2933`** lists "a provider that was merely constructed … left a retry loop polling forever" as a fixed bug. #238 later made construction poll again, for a good reason.
- **`FeatureFlagsFactories.scala:650-653`** describes this exact hazard and guards against it, but only for `fromAcquireAsync`.

## Reproduction result

**PASS: the bug triggered at Level 0.** The module's classes are unmodified, with no added delays and no injected state. The run took 64 s on JDK 21.0.5:

```
timeout 400 bash repro/test_bugCR-D-34_interrupted_make.sh > repro/test_bugCR-D-34_interrupted_make.log 2>&1
```

Excerpts from the log:

```
commit: f5621196ce3d0a6a8e4ec08432adf559a6006c52; changed files: 0

watch: one interrupted call of `make` left a poller; watched for 30 s, with a full GC every 5 s
  its datafile requests per 5 s: 50, 50, 50, 51, 50, 50 (its interval makes 50)
  RESULT still fetching at the end: true; config managers reachable after a full GC: 1

outage: quick start via `make`, next to a backend that is down (tcp) for 20000 ms; layers retried every 1000 ms
  while the application serves (flag = true): 191 datafile requests in 1 s from 19 poller(s), its own provider makes 10 per second; SDK threads: [1 optimizely-staleness-watchdog, 19 pool-N-thread-N]
  make calls: 21; handed over a provider: 3; failed with an error: 0; interrupted before either: 18
  every scope closed: 18 poller(s) still fetching, 180 requests in 1 s
  after OpenFeatureAPI.shutdown() and 3 GCs: 18 poller(s) still fetching, 180 requests in 1 s; SDK threads left: [18 pool-N-thread-N]
  RESULT lost by make: 16; returned by make, then lost by its caller: 2; config managers left: 18

outage: quick start via `scoped`, next to a backend that is down (tcp) for 3000 ms; layers retried every 50 ms
  while the application serves (flag = true): 10 datafile requests in 1 s from 1 poller(s), its own provider makes 10 per second; SDK threads: [1 optimizely-staleness-watchdog, 1 pool-N-thread-N]
  make calls: 50; handed over a provider: 3; failed with an error: 0; interrupted before either: 47
  every scope closed: 0 poller(s) still fetching, 0 requests in 1 s
  after OpenFeatureAPI.shutdown() and 3 GCs: 0 poller(s) still fetching, 0 requests in 1 s; SDK threads left: []
  RESULT lost by make: 0; returned by make, then lost by its caller: 0; config managers left: 0

scenario                       | make calls               | pollers lost by make     | returned by make, then lost by its caller
outage make tcp 20000 1000     | 21                       | 16                       | 2
outage make tcp 3000 50        | 50 50 46                 | 46 43 37                 | 3 4 8
outage defaults tcp 3000 50    | 50                       | at least 44              |
outage make http 3000 50       | 46                       | 0                        | 4
random make                    | 297                      | 50                       | 0
timeout make 10                | 1 1 1 1                  | 0 0 0 1                  | 1 0 1 0
startup make tcp               | 1 1 1 1 1 1 1 1 1 1 1 1  | 0 0 1 1 0 0 0 0 0 0 1 0  | 0 0 0 0 0 0 0 0 0 0 0 0

make: 282 poller(s) lost in 877 calls.
controls (scoped): 0 lost in 402 calls.
scenarios that failed to run: 0
BUG REPRODUCED
```

- **What shows the bug:** the `RESULT lost by make` lines, and the pollers still fetching after every scope closed.
- **Expected:** one poller while the application serves and none afterwards, which is what `scoped` gives.
- **Right bug:** every call that lost a poller had been interrupted, and none ended with an error. That rules out CR-D-22, where a later build step throws.

**Limits of this evidence**
- It is a race, so the counts vary. Next to a service that answers 503, `make` itself lost none in this run.
- The test polls every 100 ms; the SDK default is 5 minutes. Real extra traffic is far lower, but threads and config managers pile up the same way (`outage defaults` row).
- The test calls `make` through the module's own test seam, because the rules require the `failFast` client. The public `make(config)` runs the same code (`:232-240`).

**Checklist**
1. **Did Level 0 or 1 alone trigger it?** Yes, Level 0.
2. **Real-API sequence, if not:** not applicable.
3. **Who observes the wrong outcome?** An application using the quick-start layer (`Optimizely.scala:17-24`). After the outage it runs 19 pollers instead of 1, and the datafile server gets 191 requests per second instead of 10.
4. **Is it permanent?** Yes, until the JVM exits. Closing every scope, `OpenFeatureAPI.shutdown()` and full GCs don't stop it. `scoped`, `layer` and `fromAcquireAsync` avoid the leak, but nothing protects a direct `make`.

## Recommendation

1. **Use `OptimizelyProvider.scoped` in the quick start** and in the scaladoc example (`OptimizelyProvider.scala:30-41`). It lost nothing in 402 calls.
2. **Make `make` clean up after itself:** finish the build uninterruptibly, then release the provider if an interrupt is pending. I tried this only in the harness: 0 lost in 349 calls, though two earlier runs lost 1 and 2 of about 295.
   - `.uninterruptible` alone does not work: it still lost 59 of 296.
   - Because a tiny window remains, the scaladoc should also say that a bare `make` is not safe to interrupt.
3. **To close the window completely,** start the poller in `initialize()`, as #208 intended. I have not tested this.

**Separate defect, not counted here:** the quick start can also lose a provider after `make` has returned, before `fromProviderAsync` registers it (`FeatureFlagsFactories.scala:603`). That happened in 4 of 46 calls next to the 503 service, and 22 of 44 in an earlier run. A fix inside `make` cannot cover it; `scoped` covers both.

`issue.json` is written and passes `specular findings validate`. The full evidence is in `investigation.md` and `reproduction.md` in the work directory.
