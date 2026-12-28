package com.raquo.airstream.distinct

import com.raquo.airstream.common.SignalWithSignalParent
import com.raquo.airstream.core.{Protected, Signal}

import scala.scalajs.js
import scala.util.{Failure, Try}

/** Emits only values that are distinct from the last emitted value, according to isSame function
  *
  * This is a filter: values that are not distinct never become this signal's current value,
  * whether it has observers or not. See [[DistinctOps]].
  *
  * @param isSame If `isSame` throws, that error becomes this signal's current value.
  *               The value after that is always emitted, without calling `isSame`.
  */
class DistinctSignal[A](
  override protected val parent: Signal[A],
  isSame: (Try[A], Try[A]) => Boolean,
  resetOnStop: Boolean
) extends SignalWithSignalParent[A, A] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  /** True if the current value is an error thrown by `isSame`.
    *
    * If so, the next value is always distinct. We don't compare it to anything, otherwise
    * `isSame` could keep throwing on every update, and this signal would get stuck.
    */
  private var isSameThrew: Boolean = false

  override protected def valueFromParent(parentValue: Try[A]): Try[A] = parentValue

  /** Applies the distinct-ness filter, whether this signal has observers or not */
  override protected def nextValueFromParent(
    lastSeenCurrentValue: Try[A],
    parentValue: Try[A]
  ): js.UndefOr[Try[A]] = {
    // While we're stopped, `resetOnStop` accepts any update. While running, we always filter.
    val shouldReset = resetOnStop && !hasObservers
    try {
      // #Note We check this signal's standard distinction condition with !isSame instead of `==`
      //  because isSame might be something incompatible, e.g. reference equality
      val isDistinct = shouldReset || isSameThrew || !isSame(lastSeenCurrentValue, parentValue)
      if (isDistinct) {
        isSameThrew = false
        parentValue
      } else {
        js.undefined
      }
    } catch {
      case err: Throwable =>
        isSameThrew = true
        Failure(err)
    }
  }
}
