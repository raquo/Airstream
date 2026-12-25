package com.raquo.airstream.scan

import com.raquo.airstream.common.SignalWithStreamParent
import com.raquo.airstream.core.{EventStream, Protected}
import com.raquo.airstream.util.tryOrFailure

import scala.scalajs.js
import scala.util.Try

/** See [[ScanLeftSignal]] for the other params.
  *
  * @param makeInitialValue
  *     Note: Guarded against exceptions
  *     MUST RETURN SUCCESS IF `resumeOnError = true`, otherwise
  *     signal will be broken
  */
class ScanLeftSignalFromStream[A, B](
  override protected val parent: EventStream[A],
  makeInitialValue: () => Try[B],
  override protected val fn: (Try[B], Try[A]) => Try[B],
  override protected val resumeOnError: Boolean
) extends SignalWithStreamParent[A, B] with ScanLeftSignal[A, B] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  /** #Note: this is called from tryNow(), make sure to avoid infinite loop. */
  override protected def initialValueFromParent(): Try[B] = tryOrFailure(makeInitialValue())

  override protected def nextValueFromParent(parentValue: Try[A]): js.UndefOr[Try[B]] = {
    accumulate(parentValue)
  }
}
