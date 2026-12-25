package com.raquo.airstream.map

import com.raquo.airstream.common.SignalWithSignalParent
import com.raquo.airstream.core.{Protected, Signal}
import com.raquo.airstream.core.AirstreamError.{ErrorHandlingError, InitialValueError}

import scala.scalajs.js
import scala.util.{Failure, Success, Try}

// @TODO[Elegance] Is this right that we shoved .recover into Map observables? Maybe it deserves its own class? But it's so many classes...

/** This signal emits an error if the parent observable emits an error or if `project` throws
  *
  * If `recover` is defined and needs to be called, it can do the following:
  *  - Return Some(value) to make this signal emit value
  *  - Return None to make this signal ignore (swallow) this error
  *    - #Warning: Except if this error is the Signal's initial value, then we'll use it anyway.
  *  - Not handle the error (meaning .isDefinedAt(error) must be false) to emit the original error
  *
  * @param project Note: guarded against exceptions
  * @param recover Note: guarded against exceptions
  */
class MapSignal[I, O](
  protected val parent: Signal[I],
  protected val project: I => O,
  protected val recover: Option[PartialFunction[Throwable, Option[O]]]
) extends SignalWithSignalParent[I, O] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  override protected def valueFromParent(parentValue: Try[I]): Try[O] = {
    projectOrRecover(parentValue).getOrElse {
      // `recover` ignored the parent's error, but there is no previous value to keep,
      // because this is the initial value, so we're forced to use the original error.
      Failure(InitialValueError(error = parentValue.failed.get))
    }
  }

  override protected def nextValueFromParent(
    lastSeenCurrentValue: Try[O],
    parentValue: Try[I]
  ): js.UndefOr[Try[O]] = {
    projectOrRecover(parentValue)
  }

  /** Returns `undefined` if `recover` ignored the parent's error.
    *
    * #TODO[Integrity,API] – this is like having `filter` on signals, but in the error channel
    */
  private def projectOrRecover(parentValue: Try[I]): js.UndefOr[Try[O]] = {
    val nextValue = parentValue.map(project)
    (parentValue, recover) match {
      case (Failure(nextError), Some(pf)) =>
        Try(pf.lift(nextError)) match {
          case Success(Some(Some(recoveredValue))) =>
            // If recover was applicable and resulted in a new value, use that value
            Success(recoveredValue)
          case Success(Some(None)) =>
            // If recover was applicable and resulted in None, keep the signal's previous value.
            js.undefined
          case Success(None) =>
            // If recover was not applicable, use original error
            nextValue
          case Failure(pfError) =>
            // If recover throws error, use wrapped error
            Failure(ErrorHandlingError(error = pfError, cause = nextError))
        }
      case _ =>
        // If parent has no error, or no `recover` specified, use the mapped value / original error
        nextValue
    }
  }
}
