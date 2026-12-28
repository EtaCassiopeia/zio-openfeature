package zio.openfeature.internal

import zio.openfeature.FlagType

import scala.util.control.NonFatal

/** Every call evaluation makes to a [[FlagType]]'s functions. `FlagType.mapped` takes plain functions, so throwing is
  * the only way they can reject a value: what they throw is a `Left`, which the caller reports as a mismatch. Fatal
  * throwables and `InterruptedException` are not caught.
  */
private[openfeature] object Codecs {

  def decode[A](flagType: FlagType[A], raw: Any): Either[String, A] =
    guarded("decode")(flagType.decode(raw)).flatMap(decoded => decoded)

  def encode[A](flagType: FlagType[A], value: => A): Either[String, Any] =
    guarded("encode")(flagType.encode(value))

  def guarded[A](step: String)(run: => A): Either[String, A] =
    try Right(run)
    catch { case NonFatal(t) => Left(s"$step threw ${t.getClass.getSimpleName}: ${t.getMessage}") }
}
