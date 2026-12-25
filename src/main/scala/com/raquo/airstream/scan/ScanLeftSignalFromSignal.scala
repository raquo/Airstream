package com.raquo.airstream.scan

import com.raquo.airstream.common.SignalWithSignalParent
import com.raquo.airstream.core.{Protected, Signal}
import com.raquo.airstream.util.tryOrFailure

import scala.scalajs.js
import scala.util.Try

/** See [[ScanLeftSignal]] for the other params.
  *
  * @param makeInitial
  *     Note: Guarded against exceptions
  *     MUST RETURN SUCCESS IF `resumeOnError = true`, otherwise
  *     signal will be broken
  */
class ScanLeftSignalFromSignal[A, B](
  override protected val parent: Signal[A],
  makeInitial: Try[A] => Try[B],
  override protected val fn: (Try[B], Try[A]) => Try[B],
  override protected val resumeOnError: Boolean
) extends SignalWithSignalParent[A, B] with ScanLeftSignal[A, B] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  override protected def valueFromParent(parentValue: Try[A]): Try[B] = {
    tryOrFailure(makeInitial(parentValue))
  }

  override protected def nextValueFromParent(
    lastSeenCurrentValue: Try[B],
    parentValue: Try[A]
  ): js.UndefOr[Try[B]] = {
    // Not using `lastSeenCurrentValue`, because with `resumeOnError`
    // we need the last good value
    accumulate(parentValue)
  }
}
