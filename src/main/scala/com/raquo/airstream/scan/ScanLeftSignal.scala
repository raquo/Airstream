package com.raquo.airstream.scan

import com.raquo.airstream.core.WritableSignal
import com.raquo.airstream.core.AirstreamError.InitialValueError
import com.raquo.airstream.util.tryOrFailure

import scala.scalajs.js
import scala.util.{Failure, Try}

/** The logic of `scanLeft` signals. It's the same for signal and stream parents, see
  * [[ScanLeftSignalFromSignal]] and [[ScanLeftSignalFromStream]].
  */
trait ScanLeftSignal[A, B] extends WritableSignal[B] {

  /** Note: Guarded against exceptions */
  protected val fn: (Try[B], Try[A]) => Try[B]

  /** If true, [[fn]] will be called with "last seen success value"
    * instead of "last seen value". In practice, if the user-facing
    * `fn` is actually `(B, A) => B`, this lets you recover from
    * exceptions in `fn` by using the previous (good) value of `B`.
    *
    * If `resumeOnError` is true, you should ensure that the initial
    * value is not an error. Otherwise, this signal will emit
    * [[com.raquo.airstream.core.AirstreamError.InitialValueError]].
    *
    * In contrast, if `resumeOnError` is false, then `(B, A) => B`
    * will never be able to recover from the exception, keeping
    * the signal in a failed state perpetually.
    */
  protected val resumeOnError: Boolean

  override protected def displayClassName: String = "ScanLeftSignal"

  /** If `resumeOnError` is `false`, this is just a copy of [[maybeLastSeenCurrentValue]].
    *
    * If  `resumeOnError` is `true`, this becomes "last seen Success value", and
    * will be used by [[fn]] instead of [[maybeLastSeenCurrentValue]]. Except if the
    * initial value is a Failure (or throws), then this can still contain a Failure.
    */
  private var maybeEffectiveLastSeenCurrentValue: js.UndefOr[Try[B]] = js.undefined

  /** Our next value, calculated from our previous value and the parent's new value. */
  protected def accumulate(parentValue: Try[A]): Try[B] = {
    // If parent is a stream, the initial value might not be evaluated yet
    val currentValue = maybeEffectiveLastSeenCurrentValue.getOrElse(tryNow())
    currentValue match {
      case Failure(err) if resumeOnError =>
        // #Note if `resumeOnError` is true, `currentValue` can contain an error
        //  if the error happened during evaluation of initial value. This is not supposed
        //  to happen in normal operation, so we emit it wrapped in InitialValueError.
        //  If we do get here, we'll likely get stuck.
        Failure(InitialValueError(err))
      case _ =>
        tryOrFailure(fn(currentValue, parentValue))
    }
  }

  override protected def setCurrentValue(newValue: Try[B]): Unit = {
    super.setCurrentValue(newValue)
    // Update `maybeEffectiveLastSeenCurrentValue` if ANY of the following cases:
    //  - if resumeOnError == false (then it just mirrors `maybeLastSeenCurrentValue`)
    //  - if newValue is a Success (as intended with resumeOnError = true)
    //  - if we're setting initial value now (`maybeEffectiveLastSeenCurrentValue` is empty)
    //     - this should not happen in normal operation, so we throw `InitialValueError` in this case.
    // Corollary:
    //  - `maybeLastSeenCurrentValue.isEmpty == maybeEffectiveLastSeenCurrentValue.isEmpty` is always true (outside of `setCurrentValue`).
    if (!resumeOnError || newValue.isSuccess || maybeEffectiveLastSeenCurrentValue.isEmpty) {
      maybeEffectiveLastSeenCurrentValue = newValue
    }
  }
}
