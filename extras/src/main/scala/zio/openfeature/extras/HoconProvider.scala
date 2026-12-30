package zio.openfeature.extras

import com.typesafe.config.{Config, ConfigException, ConfigFactory, ConfigValueType}
import dev.openfeature.sdk.{
  ErrorCode,
  EvaluationContext => OFEvaluationContext,
  FeatureProvider,
  Metadata,
  ProviderEvaluation,
  ProviderState,
  Structure,
  Value
}
import dev.openfeature.sdk.exceptions.{ParseError, TypeMismatchError}
import zio.openfeature.internal.{NothingToShutDown, ProviderEvaluations}
import zio._
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters._

/** A feature flag provider that reads values from Typesafe Config (HOCON).
  *
  * Reads flags from a configurable path in `application.conf` / `reference.conf`. Supports all flag types (boolean,
  * string, int, double, object). Returns `ResolutionReason.Static` since values are loaded from config.
  *
  * @param config
  *   The Typesafe Config object scoped to the feature flags path
  */
final class HoconProvider private (
  private val configRef: AtomicReference[Config],
  // Re-reads the config from the ORIGINAL construction source, so `reload()` refreshes what the provider was built
  // from — the classpath path for `apply`, or the injected `Config` (which has no external source) for `fromConfig`.
  private val reloadSource: () => Config
) extends FeatureProvider
    with NothingToShutDown {

  private val state = new AtomicReference[ProviderState](ProviderState.READY)

  private def config: Config = configRef.get()

  @scala.annotation.nowarn("msg=deprecated")
  override def getMetadata: Metadata = new Metadata {
    override def getName: String = "HoconProvider"
  }

  override def getState: ProviderState = state.get()

  // Translate Typesafe Config's typed-read failures into the OpenFeature error model, so callers do not see a GENERAL
  // error wrapping a ConfigException (spec 7.3.6). A value that does not parse as the type asked for is a WrongType
  // too: no value is known to raise BadValue here.
  private def typedRead[A](key: String, read: => A): A =
    try read
    catch {
      case e: ConfigException.WrongType => throw new TypeMismatchError(s"Flag '$key': ${e.getMessage}")
      case e: ConfigException.BadValue  => throw new ParseError(s"Flag '$key': ${e.getMessage}")
    }

  /** Read a number and convert it to the getter's type only when nothing is lost.
    *
    * HOCON has a single number type, so an int, long or double read accepts any number (and, by the HOCON spec's
    * automatic conversions, a string that parses as one). What it must not do is change the value: Typesafe Config's
    * own `getInt`/`getLong` truncate `1.5` to `1`, saturate `1e300` to `Long.MaxValue` and turn `NaN` into `0`, and
    * `getDouble` rounds a long beyond 2^53. Any such conversion is a `TYPE_MISMATCH` instead, as a typed provider
    * reports it.
    */
  private def exactNumber[A](key: String, expected: String)(convert: PartialFunction[Number, A]): A = {
    val n = typedRead(key, config.getNumber(key))
    convert.applyOrElse(
      n,
      (_: Number) => throw new TypeMismatchError(s"Flag '$key': $n cannot be read as $expected without changing it")
    )
  }

  private val asInt: PartialFunction[Number, Int] = {
    case i: java.lang.Integer                            => i.intValue
    case l: java.lang.Long if l.longValue.isValidInt     => l.intValue
    case d: java.lang.Double if d.doubleValue.isValidInt => d.intValue
  }

  // 2^63: the first double beyond the long range (`Long.MaxValue.toDouble` rounds up to it).
  private val TwoTo63 = 9.223372036854775807e18

  private val asLong: PartialFunction[Number, Long] = {
    case i: java.lang.Integer => i.longValue
    case l: java.lang.Long    => l.longValue
    case d: java.lang.Double
        if d.doubleValue == math.floor(d.doubleValue) && d.doubleValue >= -TwoTo63 && d.doubleValue < TwoTo63 =>
      d.longValue
  }

  private val asDouble: PartialFunction[Number, Double] = {
    case i: java.lang.Integer                                                                => i.doubleValue
    case l: java.lang.Long if l.doubleValue < TwoTo63 && l.doubleValue.toLong == l.longValue => l.doubleValue
    case d: java.lang.Double                                                                 => d.doubleValue
  }

  // `hasPath` parses its argument as a HOCON path and throws for a key that is not one (`a:b`, `flag@v2`, an empty
  // element); such a key cannot be present, so it is not found like any other absent key. A dotted key still reads a
  // nested path.
  private def present(key: String): Boolean =
    try config.hasPath(key)
    catch { case _: ConfigException.BadPath => false }

  /** A key this config does not contain is `FLAG_NOT_FOUND`, not a `DEFAULT`-reason answer.
    *
    * That is what lets a `MultiProvider` chain distinguish "not configured here" from "configured to this value" and
    * move on to the next provider, and what lets an operator tell the two apart.
    *
    * The returned '''value''' is still the caller's default and no evaluation fails. Two things do change for
    * observers, though: the resolution carries `reason = Error` with `errorCode = FlagNotFound`, and hooks see the
    * `error` stage rather than `after` — so `Hook.logging()` reports an absent key at error level where it previously
    * reported it at info. That is the spec-correct stage for an error-coded resolution (§4.3.6/§4.4.6).
    *
    * The message names the flag key rather than a config path: `key` is relative to whatever sub-config this provider
    * was scoped to, so it is not the line an operator would add to `application.conf`.
    */
  private def notFound[T](key: String, defaultValue: T): ProviderEvaluation[T] =
    ProviderEvaluations.error(defaultValue, ErrorCode.FLAG_NOT_FOUND, s"Flag '$key' is not present in this config")

  override def getBooleanEvaluation(
    key: String,
    defaultValue: java.lang.Boolean,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Boolean] =
    if (present(key))
      ProviderEvaluations.of(java.lang.Boolean.valueOf(typedRead(key, config.getBoolean(key))), "STATIC")
    else
      notFound(key, defaultValue)

  override def getStringEvaluation(
    key: String,
    defaultValue: String,
    context: OFEvaluationContext
  ): ProviderEvaluation[String] =
    if (present(key))
      ProviderEvaluations.of(typedRead(key, config.getString(key)), "STATIC")
    else
      notFound(key, defaultValue)

  override def getIntegerEvaluation(
    key: String,
    defaultValue: java.lang.Integer,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Integer] =
    if (present(key))
      ProviderEvaluations.of(java.lang.Integer.valueOf(exactNumber(key, "an int")(asInt)), "STATIC")
    else
      notFound(key, defaultValue)

  override def getLongEvaluation(
    key: String,
    defaultValue: java.lang.Long,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Long] =
    if (present(key))
      ProviderEvaluations.of(java.lang.Long.valueOf(exactNumber(key, "a long")(asLong)), "STATIC")
    else
      notFound(key, defaultValue)

  override def getDoubleEvaluation(
    key: String,
    defaultValue: java.lang.Double,
    context: OFEvaluationContext
  ): ProviderEvaluation[java.lang.Double] =
    if (present(key))
      ProviderEvaluations.of(java.lang.Double.valueOf(exactNumber(key, "a double")(asDouble)), "STATIC")
    else
      notFound(key, defaultValue)

  override def getObjectEvaluation(
    key: String,
    defaultValue: Value,
    context: OFEvaluationContext
  ): ProviderEvaluation[Value] =
    if (present(key)) {
      val value = typedRead(key, configValueToSdkValue(config.getValue(key)))
      ProviderEvaluations.of(value, "STATIC")
    } else
      notFound(key, defaultValue)

  private def configValueToSdkValue(cv: com.typesafe.config.ConfigValue): Value =
    cv.valueType() match {
      case ConfigValueType.BOOLEAN => new Value(cv.unwrapped().asInstanceOf[java.lang.Boolean])
      case ConfigValueType.NUMBER  =>
        cv.unwrapped() match {
          case i: java.lang.Integer => new Value(i.intValue())
          // int-range long → Integer so it keeps an integer type (matching provider `instanceof Integer` targeting);
          // a larger one stays a Long, which the SDK carries exactly. Mostly defensive: HOCON parses int-range numbers
          // as Integer already, so this branch typically sees only large values.
          case l: java.lang.Long =>
            if (l.longValue().isValidInt) new Value(l.intValue()) else new Value(l.longValue())
          case d: java.lang.Double => new Value(d)
          case other               => new Value(other.toString)
        }
      case ConfigValueType.STRING => new Value(cv.unwrapped().asInstanceOf[String])
      case ConfigValueType.OBJECT =>
        val obj                                    = cv.asInstanceOf[com.typesafe.config.ConfigObject]
        val javaMap: java.util.Map[String, Object] = obj
          .entrySet()
          .asScala
          .map(e => e.getKey -> configValueToSdkValue(e.getValue).asObject())
          .toMap
          .asJava
        new Value(Structure.mapToStructure(javaMap))
      case ConfigValueType.LIST =>
        val list = cv.asInstanceOf[com.typesafe.config.ConfigList]
        new Value(list.asScala.map(configValueToSdkValue).asJava)
      case ConfigValueType.NULL => new Value()
    }

  /** Reload the config by re-parsing from the original construction source (the classpath path passed to `apply`, or
    * the injected `Config` from `fromConfig` — which has no external source, so `reload` keeps it rather than
    * discarding it to the classpath).
    *
    * On failure, the existing config is preserved and provider state transitions to `ERROR`. The state remains `ERROR`
    * until a subsequent `reload` succeeds — callers must re-invoke to recover.
    */
  def reload(): Task[Unit] =
    ZIO
      .attempt(reloadSource())
      .tapBoth(
        _ => ZIO.succeed(state.set(ProviderState.ERROR)),
        newCfg => ZIO.succeed { configRef.set(newCfg); state.set(ProviderState.READY) }
      )
      .unit
}

object HoconProvider {

  /** Create from the default `application.conf` at the given path. `reload()` re-reads this same path (after
    * invalidating the config cache, so on-disk/classpath changes are picked up).
    */
  def apply(path: String = "feature-flags"): HoconProvider = {
    def extract(root: Config): Config = if (root.hasPath(path)) root.getConfig(path) else ConfigFactory.empty()
    new HoconProvider(
      new AtomicReference(extract(ConfigFactory.load())),
      () => { ConfigFactory.invalidateCaches(); extract(ConfigFactory.load()) }
    )
  }

  /** Create from a specific `Config` object. An injected config has no external source, so `reload()` keeps it as-is
    * rather than discarding it — use `apply(path)` for a reloadable classpath-backed provider.
    *
    * The config is resolved here, as `ConfigFactory.load` resolves the one `apply` reads, so one built with
    * `ConfigFactory.parseString` that uses substitutions reads normally.
    *
    * @throws com.typesafe.config.ConfigException.UnresolvedSubstitution
    *   if a required substitution cannot be resolved
    */
  def fromConfig(config: Config): HoconProvider = {
    val resolved = config.resolve()
    new HoconProvider(new AtomicReference(resolved), () => resolved)
  }
}
