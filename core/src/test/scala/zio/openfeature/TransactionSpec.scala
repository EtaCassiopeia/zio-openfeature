package zio.openfeature

import zio._
import zio.test._
import java.time.Instant

object TransactionSpec extends ZIOSpecDefault {

  private val failedHook: FlagResolution[String] =
    FlagResolution.error("flag", "fallback", ErrorCode.General, "boom")

  def spec = suite("TransactionSpec")(
    suite("FlagEvaluation")(
      test("evaluated creates record with wasOverridden = false") {
        val resolution = FlagResolution.targetingMatch("test-flag", true, Some("variant-a"))
        for {
          eval <- FlagEvaluation.evaluated("test-flag", resolution)
        } yield assertTrue(eval.key == "test-flag") &&
          assertTrue(eval.value == true) &&
          assertTrue(eval.wasOverridden == false) &&
          assertTrue(eval.wasEvaluated == true)
      },
      test("overridden creates record with wasOverridden = true") {
        for {
          eval <- FlagEvaluation.overridden("override-flag", 42)
        } yield assertTrue(eval.key == "override-flag") &&
          assertTrue(eval.value == 42) &&
          assertTrue(eval.wasOverridden == true) &&
          assertTrue(eval.wasEvaluated == false)
      },
      test("evaluation has timestamp") {
        val resolution = FlagResolution.default("test", true)
        for {
          before <- Clock.instant
          eval   <- FlagEvaluation.evaluated("test", resolution)
          after  <- Clock.instant
        } yield assertTrue(!eval.timestamp.isBefore(before)) &&
          assertTrue(!eval.timestamp.isAfter(after))
      }
    ),
    suite("TransactionResult")(
      test("empty creates result with no evaluations") {
        val result = TransactionResult.empty("result-value")
        assertTrue(result.result == "result-value") &&
        assertTrue(result.flagCount == 0) &&
        assertTrue(result.overrideCount == 0) &&
        assertTrue(result.allFlagKeys.isEmpty)
      },
      test("flagCount returns number of evaluated flags") {
        val now    = Instant.now()
        val eval1  = FlagEvaluation("a", true, FlagResolution.default("a", true), false, now)
        val eval2  = FlagEvaluation("b", 42, FlagResolution.default("b", 42), false, now)
        val result = TransactionResult(
          result = "test",
          evaluatedFlags = Map("a" -> eval1, "b" -> eval2),
          overriddenFlags = Set.empty
        )
        assertTrue(result.flagCount == 2)
      },
      test("overrideCount returns number of overridden flags") {
        val now    = Instant.now()
        val eval1  = FlagEvaluation("a", true, FlagResolution.cached("a", true), true, now)
        val eval2  = FlagEvaluation("b", 42, FlagResolution.default("b", 42), false, now)
        val eval3  = FlagEvaluation("c", "x", FlagResolution.cached("c", "x"), true, now)
        val result = TransactionResult(
          result = "test",
          evaluatedFlags = Map("a" -> eval1, "b" -> eval2, "c" -> eval3),
          overriddenFlags = Set("a", "c")
        )
        assertTrue(result.overrideCount == 2)
      },
      test("allFlagKeys returns all evaluated flag keys") {
        val now    = Instant.now()
        val eval1  = FlagEvaluation("flag-a", true, FlagResolution.default("flag-a", true), false, now)
        val eval2  = FlagEvaluation("flag-b", 42, FlagResolution.default("flag-b", 42), false, now)
        val result = TransactionResult(
          result = "test",
          evaluatedFlags = Map("flag-a" -> eval1, "flag-b" -> eval2),
          overriddenFlags = Set.empty
        )
        assertTrue(result.allFlagKeys == Set("flag-a", "flag-b"))
      },
      test("providerEvaluatedKeys excludes overridden flags") {
        val now    = Instant.now()
        val eval1  = FlagEvaluation("provider", true, FlagResolution.default("provider", true), false, now)
        val eval2  = FlagEvaluation("override", 42, FlagResolution.cached("override", 42), true, now)
        val result = TransactionResult(
          result = "test",
          evaluatedFlags = Map("provider" -> eval1, "override" -> eval2),
          overriddenFlags = Set("override")
        )
        assertTrue(result.providerEvaluatedKeys == Set("provider"))
      },
      test("wasEvaluated returns true for evaluated flags") {
        val now    = Instant.now()
        val eval   = FlagEvaluation("checked", true, FlagResolution.default("checked", true), false, now)
        val result = TransactionResult(
          result = "test",
          evaluatedFlags = Map("checked" -> eval),
          overriddenFlags = Set.empty
        )
        assertTrue(result.wasEvaluated("checked")) &&
        assertTrue(!result.wasEvaluated("not-checked"))
      },
      test("wasOverridden returns true for overridden flags") {
        val now    = Instant.now()
        val eval   = FlagEvaluation("overridden", true, FlagResolution.cached("overridden", true), true, now)
        val result = TransactionResult(
          result = "test",
          evaluatedFlags = Map("overridden" -> eval),
          overriddenFlags = Set("overridden")
        )
        assertTrue(result.wasOverridden("overridden")) &&
        assertTrue(!result.wasOverridden("not-overridden"))
      },
      test("getEvaluation returns evaluation record") {
        val now    = Instant.now()
        val eval   = FlagEvaluation("get-test", "value", FlagResolution.default("get-test", "value"), false, now)
        val result = TransactionResult(
          result = "test",
          evaluatedFlags = Map("get-test" -> eval),
          overriddenFlags = Set.empty
        )
        assertTrue(result.getEvaluation("get-test").isDefined) &&
        assertTrue((result.getEvaluation("get-test").get.value: Any) == "value") &&
        assertTrue(result.getEvaluation("missing").isEmpty)
      },
      test("map transforms result value") {
        val result = TransactionResult.empty(10)
        val mapped = result.map(_ * 2)
        assertTrue(mapped.result == 20)
      },
      test("toValueMap returns simple value map") {
        val now    = Instant.now()
        val eval1  = FlagEvaluation("a", true, FlagResolution.default("a", true), false, now)
        val eval2  = FlagEvaluation("b", 42, FlagResolution.default("b", 42), false, now)
        val result = TransactionResult(
          result = "test",
          evaluatedFlags = Map("a" -> eval1, "b" -> eval2),
          overriddenFlags = Set.empty
        )
        val valueMap = result.toValueMap
        assertTrue(valueMap("a") == true) &&
        assertTrue(valueMap("b") == 42)
      }
    ),
    suite("TransactionState")(
      test("make creates empty state") {
        for {
          state <- TransactionState.make(Map.empty, EvaluationContext.empty)
          evals <- state.getEvaluations
        } yield assertTrue(evals.isEmpty)
      },
      test("make stores overrides") {
        for {
          state <- TransactionState.make(Map("a" -> 1, "b" -> "two"), EvaluationContext.empty)
        } yield assertTrue(state.getOverride("a").contains(1)) &&
          assertTrue(state.getOverride("b").contains("two")) &&
          assertTrue(state.getOverride("c").isEmpty)
      },
      test("make stores context") {
        val ctx = EvaluationContext("user-123")
        for {
          state <- TransactionState.make(Map.empty, ctx)
        } yield assertTrue(state.context.targetingKey.contains("user-123"))
      },
      test("record adds evaluation") {
        for {
          state <- TransactionState.make(Map.empty, EvaluationContext.empty)
          eval  <- FlagEvaluation.evaluated("test", FlagResolution.default("test", true))
          _     <- state.record(eval)
          evals <- state.getEvaluations
        } yield assertTrue(evals.size == 1) &&
          assertTrue(evals.contains("test"))
      },
      test("toResult builds TransactionResult") {
        for {
          state  <- TransactionState.make(Map("override" -> 42), EvaluationContext.empty)
          eval1  <- FlagEvaluation.evaluated("provider", FlagResolution.default("provider", true))
          eval2  <- FlagEvaluation.overridden("override", 42)
          _      <- state.record(eval1)
          _      <- state.record(eval2)
          result <- state.toResult("done")
        } yield assertTrue(result.result == "done") &&
          assertTrue(result.flagCount == 2) &&
          assertTrue(result.overrideCount == 1) &&
          assertTrue(result.wasOverridden("override")) &&
          assertTrue(!result.wasOverridden("provider"))
      },
      test("getCachedEvaluation returns None for uncached flag") {
        for {
          state  <- TransactionState.make(Map.empty, EvaluationContext.empty)
          cached <- state.getCachedEvaluation("nonexistent")
        } yield assertTrue(cached.isEmpty)
      },
      test("getCachedEvaluation returns the evaluation and its wire value after record") {
        // A String-backed domain type whose wire form differs, so the recorded wire is observably `encode(value)`.
        final case class Tag(name: String)
        implicit val tagFlagType: FlagType[Tag] =
          FlagType.mapped[Tag, String]("Tag", Tag(""))(s => Tag(s.stripPrefix("tag:")), "tag:" + _.name)
        for {
          state  <- TransactionState.make(Map.empty, EvaluationContext.empty)
          eval   <- FlagEvaluation.evaluated("cached-flag", FlagResolution.default("cached-flag", Tag("blue")))
          _      <- state.record(eval)
          cached <- state.getCachedEvaluation("cached-flag")
        } yield assertTrue(cached.size == 1) &&
          assertTrue((cached.head.evaluation.value: Any) == Tag("blue")) &&
          assertTrue((cached.head.wire: Any) == "tag:blue")
      },
      test("getCachedEvaluation returns None when cacheEvaluations is off, even after record") {
        for {
          state  <- TransactionState.make(Map.empty, EvaluationContext.empty, cacheEvaluations = false)
          eval   <- FlagEvaluation.evaluated("cached-flag", FlagResolution.default("cached-flag", "cached-value"))
          _      <- state.record(eval)
          cached <- state.getCachedEvaluation("cached-flag")
          evals  <- state.getEvaluations
        } yield assertTrue(cached.isEmpty) &&
          assertTrue(evals.contains("cached-flag"))
      },
      test("record returns nothing held for a first write and the first entry for a second, which it keeps") {
        for {
          state  <- TransactionState.make(Map.empty, EvaluationContext.empty)
          first  <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "one"))
          second <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "two"))
          before <- state.record(first)
          held   <- state.record(second)
          evals  <- state.getEvaluations
        } yield assertTrue(
          before.isEmpty,
          held.map(_.wire) == List[Any]("one"),
          evals.get("flag").map(e => e.value: Any) == Some("one")
        )
      },
      test("record holds one entry per kind of read and reports the first") {
        for {
          state  <- TransactionState.make(Map.empty, EvaluationContext.empty)
          bool   <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", true))
          text   <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "text"))
          _      <- state.record(bool)
          held   <- state.record(text)
          cached <- state.getCachedEvaluation("flag")
          evals  <- state.getEvaluations
        } yield assertTrue(
          held.map(_.wire) == List[Any](true),
          cached.map(_.wire) == List[Any](true, "text"),
          evals.get("flag").map(e => e.value: Any) == Some(true)
        )
      },
      test("record counts the numeric types as one kind of read") {
        for {
          state  <- TransactionState.make(Map.empty, EvaluationContext.empty)
          int    <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", 1))
          long   <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", 2L))
          _      <- state.record(int)
          held   <- state.record(long)
          cached <- state.getCachedEvaluation("flag")
        } yield assertTrue(held.map(_.wire) == List[Any](1), cached.map(_.wire) == List[Any](1))
      },
      test("record replaces an error-coded entry") {
        for {
          state <- TransactionState.make(Map.empty, EvaluationContext.empty)
          bad   <- FlagEvaluation.evaluated(
            "flag",
            FlagResolution.error("flag", "fallback", ErrorCode.General, "boom")
          )
          good  <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "good"))
          _     <- state.record(bad)
          held  <- state.record(good)
          evals <- state.getEvaluations
        } yield assertTrue(held.isEmpty, evals.get("flag").map(e => e.value: Any) == Some("good"))
      },
      test("record replaces the entry when caching is off") {
        for {
          state  <- TransactionState.make(Map.empty, EvaluationContext.empty, cacheEvaluations = false)
          first  <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "one"))
          second <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "two"))
          _      <- state.record(first)
          held   <- state.record(second)
          evals  <- state.getEvaluations
        } yield assertTrue(held.isEmpty, evals.get("flag").map(e => e.value: Any) == Some("two"))
      },
      test("record replaces the entry for an override") {
        for {
          state  <- TransactionState.make(Map("flag" -> "two"), EvaluationContext.empty)
          first  <- FlagEvaluation.overridden("flag", "one")
          second <- FlagEvaluation.overridden("flag", "two")
          _      <- state.record(first)
          held   <- state.record(second)
          evals  <- state.getEvaluations
        } yield assertTrue(held.isEmpty, evals.get("flag").map(e => e.value: Any) == Some("two"))
      },
      test("a closed state records and serves nothing, and keeps what it had") {
        for {
          state    <- TransactionState.make(Map("forced" -> "two"), EvaluationContext.empty)
          first    <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "one"))
          second   <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "two"))
          other    <- FlagEvaluation.evaluated("other", FlagResolution.default("other", "three"))
          forced   <- FlagEvaluation.overridden("forced", "two")
          _        <- state.record(first)
          _        <- state.close
          held     <- state.record(second)
          _        <- state.record(other)
          _        <- state.record(forced)
          cached   <- state.getCachedEvaluation("flag")
          open     <- state.isOpen
          answered <- state.openEvaluations
          evals    <- state.getEvaluations
        } yield assertTrue(
          held.isEmpty,
          cached.isEmpty,
          !open,
          answered.isEmpty,
          evals.keySet == Set("flag"),
          evals.get("flag").map(e => e.value: Any) == Some("one")
        )
      },
      test("withdraw replaces the entry of its only reader, which is then not served") {
        for {
          state  <- TransactionState.make(Map.empty, EvaluationContext.empty)
          first  <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "one"))
          _      <- state.record(first)
          _      <- state.withdraw("flag", List(first.resolution), failedHook)
          cached <- state.getCachedEvaluation("flag")
          evals  <- state.getEvaluations
          entry = evals.get("flag")
        } yield assertTrue(
          cached.isEmpty,
          entry.map(e => e.value: Any) == Some("fallback"),
          entry.flatMap(_.resolution.errorCode) == Some(ErrorCode.General),
          entry.map(_.wasOverridden) == Some(false),
          entry.map(_.timestamp) == Some(first.timestamp)
        )
      },
      test("withdraw keeps an entry until each of its readers has given it back") {
        for {
          state <- TransactionState.make(Map.empty, EvaluationContext.empty)
          first <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "one"))
          _     <- state.record(first)
          held  <- state.getCachedEvaluation("flag")
          again <- ZIO.foreach(held)(state.claim("flag", _))
          _     <- state.withdraw("flag", List(first.resolution), failedHook)
          kept  <- state.getEvaluations
          _     <- state.withdraw("flag", List(first.resolution), failedHook)
          gone  <- state.getEvaluations
        } yield assertTrue(
          again == List(true),
          kept.get("flag").map(e => e.value: Any) == Some("one"),
          gone.get("flag").map(e => e.value: Any) == Some("fallback")
        )
      },
      test("withdraw does not count a lookup that did not claim the entry") {
        for {
          state <- TransactionState.make(Map.empty, EvaluationContext.empty)
          first <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "one"))
          _     <- state.record(first)
          _     <- state.getCachedEvaluation("flag")
          _     <- state.withdraw("flag", List(first.resolution), failedHook)
          evals <- state.getEvaluations
        } yield assertTrue(evals.get("flag").map(e => e.value: Any) == Some("fallback"))
      },
      test("an entry withdrawn since it was looked up cannot be claimed, and the next record takes its place") {
        for {
          state  <- TransactionState.make(Map.empty, EvaluationContext.empty)
          first  <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "one"))
          second <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "two"))
          _      <- state.record(first)
          held   <- state.record(second)
          _      <- state.withdraw("flag", List(first.resolution), failedHook)
          late   <- ZIO.foreach(held)(state.claim("flag", _))
          again  <- state.record(second)
          evals  <- state.getEvaluations
        } yield assertTrue(
          held.map(_.wire) == List[Any]("one"),
          late == List(false),
          again.isEmpty,
          evals.get("flag").map(e => e.value: Any) == Some("two")
        )
      },
      test("withdraw ignores a resolution that is not an entry") {
        for {
          state <- TransactionState.make(Map.empty, EvaluationContext.empty)
          first <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "one"))
          _     <- state.record(first)
          _     <- state.withdraw("flag", List(FlagResolution.default("flag", "one")), failedHook)
          _     <- state.withdraw("other", List(first.resolution), failedHook)
          evals <- state.getEvaluations
        } yield assertTrue(evals.keySet == Set("flag"), evals.get("flag").map(e => e.value: Any) == Some("one"))
      },
      test("withdraw leaves a closed state as it was") {
        for {
          state <- TransactionState.make(Map.empty, EvaluationContext.empty)
          first <- FlagEvaluation.evaluated("flag", FlagResolution.default("flag", "one"))
          _     <- state.record(first)
          _     <- state.close
          _     <- state.withdraw("flag", List(first.resolution), failedHook)
          evals <- state.getEvaluations
        } yield assertTrue(evals.get("flag").map(e => e.value: Any) == Some("one"))
      }
    )
  )
}
