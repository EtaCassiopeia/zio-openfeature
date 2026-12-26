package zio.openfeature.testkit

import zio._
import zio.test._
import zio.openfeature._
import dev.openfeature.sdk.{
  FeatureProvider,
  OpenFeatureAPI,
  ProviderEvent => OFProviderEvent,
  ProviderEventDetails,
  ProviderState,
  ProviderStateAccess
}
import dev.openfeature.sdk.exceptions.FatalError

// FeatureFlagRegistry under provider faults: a failed build must leave nothing running and must not stop a later
// getClient from initializing the provider again.
object RegistryFaultSpec extends ZIOSpecDefault {

  private def registry(default: FeatureProvider) =
    RegistryRecording.registryProbe.flatMap { probe =>
      FeatureFlagRegistry.fromProvider(default, FeatureFlagsConfig.default, probe).build.map(_.get[FeatureFlagRegistry])
    }

  private def bounded[R, E, A](label: String)(effect: ZIO[R, E, A]): ZIO[R, Any, A] =
    effect.timeoutFail(s"$label did not finish")(60.seconds)

  // Fibers still running among those a supervised region forked, after giving teardown a moment to land.
  private def stillRunning(tracker: Supervisor[Chunk[Fiber.Runtime[Any, Any]]]): UIO[Int] = {
    val running = tracker.value.flatMap(fs => ZIO.foreach(fs)(_.poll).map(_.count(_.isEmpty)))
    running
      .repeat(Schedule.spaced(20.millis) *> Schedule.recurWhile[Int](_ > 0))
      .timeout(3.seconds)
      .someOrElseZIO(running)
  }

  def spec = suite("RegistryFaultSpec")(
    test("getClient retries a domain whose provider failed to initialize, without shutting it down") {
      bounded("domain retry") {
        for {
          flaky <- FaultyProvider.scoped(Map("x" -> true), name = "flaky")
          _     <- flaky.script(Op.Initialize, Fault.Throw(new RuntimeException("transient")), Fault.Succeed)
          dflt  <- TestFeatureProvider.makeNamed("default", Map.empty)
          out   <- ZIO.scoped {
            registry(dflt).flatMap { reg =>
              for {
                _      <- reg.setProvider("d", flaky)
                first  <- reg.getClient("d").either
                second <- reg.getClient("d").either
                value  <- ZIO.foreach(second.toOption)(_.boolean("x", false))
                inits  <- flaky.entered(Op.Initialize)
                downs  <- flaky.entered(Op.Shutdown)
              } yield (first, value, inits, downs)
            }
          }
        } yield assertTrue(
          out._1.left.exists(_.isInstanceOf[FeatureFlagError.ProviderInitializationFailed]),
          out._2.contains(true),
          out._3 == 2,
          out._4 == 0 // a provider that owns its client (Optimizely) cannot come back from a shutdown
        )
      }
    },
    test("defaultClient retries after the default provider failed to initialize") {
      bounded("default retry") {
        for {
          flaky <- FaultyProvider.scoped(Map("x" -> true), name = "flaky-default")
          _     <- flaky.script(Op.Initialize, Fault.Throw(new RuntimeException("transient")), Fault.Succeed)
          out   <- ZIO.scoped {
            registry(flaky).flatMap { reg =>
              for {
                first  <- reg.defaultClient.either
                second <- reg.defaultClient.either
                value  <- ZIO.foreach(second.toOption)(_.boolean("x", false))
                inits  <- flaky.entered(Op.Initialize)
              } yield (first.isLeft, value, inits)
            }
          }
        } yield assertTrue(out._1, out._2.contains(true), out._3 == 2)
      }
    },
    test("each failed getClient initializes the provider again and leaves none of its fibers running") {
      bounded("failed build teardown") {
        for {
          broken  <- FaultyProvider.scoped(Map("x" -> true), name = "broken")
          _       <- broken.script(Op.Initialize, Fault.Throw(new RuntimeException("down")))
          dflt    <- TestFeatureProvider.makeNamed("default", Map.empty)
          tracker <- Supervisor.track(weak = false)
          out     <- ZIO.scoped {
            registry(dflt).flatMap { reg =>
              for {
                _       <- reg.setProvider("d", broken)
                results <- ZIO.foreach(1 to 3)(_ => reg.getClient("d").either).supervised(tracker)
                running <- stillRunning(tracker)
                inits   <- broken.entered(Op.Initialize)
              } yield (results.forall(_.isLeft), running, inits)
            }
          }
        } yield assertTrue(out._1, out._2 == 0, out._3 == 3) // a leaked build left its init watchdog running
      }
    },
    test("domains retrying a failed default provider at the same time all get a working client") {
      bounded("concurrent retry") {
        for {
          flaky <- FaultyProvider.scoped(Map("x" -> true), name = "flaky-shared")
          _     <- flaky.script(Op.Initialize, Fault.Throw(new RuntimeException("transient")), Fault.Delay(500.millis))
          out   <- ZIO.scoped {
            registry(flaky).flatMap { reg =>
              for {
                first <- reg.defaultClient.either
                both  <- reg.getClient("a").either.zipPar(reg.getClient("b").either)
                inits <- flaky.entered(Op.Initialize)
              } yield (first.isLeft, both._1.isRight, both._2.isRight, inits)
            }
          }
        } yield assertTrue(out._1, out._2, out._3, out._4 == 2)
      }
    },
    test("a client for a second domain sharing a provider still initializing is not ready early") {
      bounded("shared initialization") {
        for {
          slow <- FaultyProvider.scoped(Map("x" -> true), name = "slow-default")
          _    <- slow.script(Op.Initialize, Fault.Delay(2.seconds))
          out  <- ZIO.scoped {
            registry(slow).flatMap { reg =>
              for {
                a     <- reg.getClient("a").fork
                _     <- slow.awaitEntered(Op.Initialize)
                b     <- reg.getClient("b")
                value <- b.boolean("x", false).either
                _     <- a.join
              } yield value
            }
          }
        } yield assertTrue(out == Right(true))
      }
    },
    test("a client reusing a ready registration of a named provider is ready at once") {
      bounded("reused ready registration") {
        for {
          named <- FaultyProvider.scoped(Map("x" -> true), name = "named")
          dflt  <- TestFeatureProvider.makeNamed("default", Map.empty)
          out   <- ZIO.scoped {
            registry(dflt).flatMap { reg =>
              for {
                _     <- reg.setProvider("live", named)
                _     <- reg.getClient("live")
                _     <- reg.setProvider("other", named)
                other <- reg.getClient("other").timed
                value <- other._2.boolean("x", false)
              } yield (other._1, value)
            }
          }
        } yield assertTrue(out._1 < 5.seconds, out._2)
      }
    },
    test("a client reusing a shared provider's failed registration fails at once and leaves the provider running") {
      bounded("reused failed registration") {
        for {
          shared <- FaultyProvider.scoped(Map("x" -> true), name = "shared")
          dflt   <- TestFeatureProvider.makeNamed("default", Map.empty)
          out    <- ZIO.scoped {
            registry(dflt).flatMap { reg =>
              for {
                _    <- reg.setProvider("live", shared)
                live <- reg.getClient("live")
                _    <- ZIO.attempt(shared.emit(OFProviderEvent.PROVIDER_ERROR, ProviderEventDetails.builder().build()))
                erred <- live.providerStatus.repeatUntil(_ == ProviderStatus.Error).timeout(5.seconds)
                _     <- reg.setProvider("other", shared)
                other <- reg.getClient("other").either.timed
                downs <- shared.entered(Op.Shutdown)
              } yield (erred.isDefined, other._1, other._2.isLeft, downs)
            }
          }
        } yield assertTrue(out._1, out._2 < 5.seconds, out._3, out._4 == 0)
      }
    },
    test("a domain's failed retry with another provider leaves the shared provider running for another domain") {
      sharedFailedProviderOutlivesReplacement(_.getClient("e"))
    },
    test("a domain's failed retry with another provider leaves the default provider running for the default client") {
      sharedFailedProviderOutlivesReplacement(_.defaultClient)
    },
    test("a domain's failed retry with another provider shuts down its own failed provider at once") {
      bounded("single holder") {
        for {
          default <- FaultyProvider.scoped(Map("x" -> true), name = "default")
          first   <- FaultyProvider.scoped(Map("x" -> true), name = "first")
          _       <- first.script(Op.Initialize, Fault.Throw(new RuntimeException("down")))
          next    <- FaultyProvider.scoped(Map("x" -> true), name = "next")
          _       <- next.script(Op.Initialize, Fault.Throw(new RuntimeException("down too")))
          out     <- ZIO.scoped {
            registry(default).flatMap { reg =>
              for {
                _      <- reg.setProvider("d", first)
                dFirst <- reg.getClient("d").either
                _      <- reg.setProvider("d", next)
                dRetry <- reg.getClient("d").either
                downs  <- first.entered(Op.Shutdown)
              } yield (dFirst.isLeft, dRetry.isLeft, downs)
            }
          }
        } yield assertTrue(out == ((true, true, 1)))
      }
    },
    test("the provider a failed retry spared is released once the last slot moves off it") {
      bounded("spared then released") {
        for {
          shared <- FaultyProvider.scoped(Map("x" -> true), name = "shared-default")
          _      <- shared.script(Op.Initialize, Fault.Throw(new RuntimeException("down")))
          q      <- FaultyProvider.scoped(Map("x" -> true), name = "q")
          _      <- q.script(Op.Initialize, Fault.Throw(new RuntimeException("down too")))
          r      <- FaultyProvider.scoped(Map("x" -> true), name = "r")
          _      <- r.script(Op.Initialize, Fault.Throw(new RuntimeException("down three")))
          out    <- ZIO.scoped {
            registry(shared).flatMap { reg =>
              for {
                _      <- reg.getClient("d").either
                _      <- reg.getClient("e").either
                _      <- reg.setProvider("d", q)
                _      <- reg.getClient("d").either
                spared <- shared.entered(Op.Shutdown)
                _      <- reg.setProvider("e", r)
                eRetry <- reg.getClient("e").either
                downs  <- shared.entered(Op.Shutdown)
              } yield (spared, eRetry.isLeft, downs)
            }
          }
        } yield assertTrue(out == ((0, true, 1)))
      }
    },
    suite("retrying a registration")(
      test("re-runs a failed initialization") {
        withRegistered(Fault.Throw(new RuntimeException("transient")), Fault.Succeed) { (api, p) =>
          for {
            _     <- ZIO.attemptBlocking(ProviderStateAccess.retryFailedInit(api, "d", p))
            state <- ZIO.attemptBlocking(api.getClient("d").getProviderState)
            inits <- p.entered(Op.Initialize)
            downs <- p.entered(Op.Shutdown)
          } yield assertTrue(state == ProviderState.READY, inits == 2, downs == 0)
        }
      },
      test("fails at once, without initializing again, after a fatal initialization") {
        withRegistered(Fault.Throw(new FatalError("bad key")), Fault.Succeed) { (api, p) =>
          for {
            res   <- ZIO.attemptBlocking(ProviderStateAccess.retryFailedInit(api, "d", p)).either
            inits <- p.entered(Op.Initialize)
          } yield assertTrue(res.left.exists(_.isInstanceOf[FatalError]), inits == 1)
        }
      },
      test("leaves a provider that initialized and later reported an error to recover on its own") {
        withRegistered(Fault.Succeed) { (api, p) =>
          for {
            _     <- ZIO.attempt(p.emit(OFProviderEvent.PROVIDER_ERROR, ProviderEventDetails.builder().build()))
            _     <- ZIO.attemptBlocking(api.getClient("d").getProviderState).repeatUntil(_ == ProviderState.ERROR)
            _     <- ZIO.attemptBlocking(ProviderStateAccess.retryFailedInit(api, "d", p))
            inits <- p.entered(Op.Initialize)
            downs <- p.entered(Op.Shutdown)
          } yield assertTrue(inits == 1, downs == 0)
        }
      },
      test("leaves a ready provider alone") {
        withRegistered(Fault.Succeed) { (api, p) =>
          for {
            _     <- ZIO.attemptBlocking(ProviderStateAccess.retryFailedInit(api, "d", p))
            state <- ZIO.attemptBlocking(api.getClient("d").getProviderState)
            inits <- p.entered(Op.Initialize)
          } yield assertTrue(state == ProviderState.READY, inits == 1)
        }
      },
      test("leaves a slot that holds another provider alone") {
        withRegistered(Fault.Throw(new RuntimeException("down"))) { (api, p) =>
          for {
            other <- FaultyProvider.scoped(name = "other")
            _     <- ZIO.attemptBlocking(ProviderStateAccess.retryFailedInit(api, "d", other))
            inits <- p.entered(Op.Initialize)
            mine  <- other.entered(Op.Initialize)
          } yield assertTrue(inits == 1, mine == 0)
        }
      }
    )
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(120.seconds) @@
    RegistryRecording.eachTest("registry-fault")

  // Domain "d" and `holder` both fall back to the default provider, whose initialize() fails, so both builds fail and
  // each slot keeps it for its own retry. Then "d" is given another provider that fails too. The default provider must
  // not be shut down while `holder`'s slot still holds it: a provider that owns its client cannot come back from that.
  private def sharedFailedProviderOutlivesReplacement(
    holder: FeatureFlagRegistry => IO[FeatureFlagError, FeatureFlags]
  ): ZIO[Scope, Any, TestResult] =
    bounded("shared failed provider") {
      for {
        shared <- FaultyProvider.scoped(Map("x" -> true), name = "shared-default")
        _      <- shared.script(Op.Initialize, Fault.Throw(new RuntimeException("down")))
        other  <- FaultyProvider.scoped(Map("x" -> true), name = "replacement")
        _      <- other.script(Op.Initialize, Fault.Throw(new RuntimeException("down too")))
        out    <- ZIO.scoped {
          registry(shared).flatMap { reg =>
            for {
              dFirst      <- reg.getClient("d").either
              holderFirst <- holder(reg).either
              _           <- reg.setProvider("d", other)
              dRetry      <- reg.getClient("d").either
              downs       <- shared.entered(Op.Shutdown)
              _           <- shared.script(Op.Initialize, Fault.Succeed)
              recovered   <- holder(reg).flatMap(_.boolean("x", false)).either
              inits       <- shared.entered(Op.Initialize)
            } yield (dFirst.isLeft, holderFirst.isLeft, dRetry.isLeft, downs, recovered, inits)
          }
        }
      } yield assertTrue(
        out._1,
        out._2,
        out._3,
        out._4 == 0, // shut down while the holder's slot keeps it for its retry
        out._5 == Right(true),
        out._6 >= 2
      )
    }

  // A provider registered for domain "d" on an isolated API, its initialize() scripted, after that first
  // initialization has settled.
  private def withRegistered[E](init: Fault*)(
    body: (OpenFeatureAPI, FaultyProvider[TestFeatureProvider]) => ZIO[Scope, E, TestResult]
  ): ZIO[Scope, Any, TestResult] =
    bounded("retry") {
      ZIO
        .acquireRelease(ZIO.succeed(OpenFeatureAPI.createIsolated()))(api => ZIO.attemptBlocking(api.shutdown()).ignore)
        .flatMap { api =>
          for {
            p <- FaultyProvider.scoped(Map("x" -> true), name = "registered")
            _ <- p.script(Op.Initialize, init: _*)
            _ <- ZIO.attemptBlocking(api.setProviderAndWait("d", p)).ignore
            r <- body(api, p)
          } yield r
        }
    }
}
