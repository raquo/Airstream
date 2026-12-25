package com.raquo.airstream.distinct

import com.raquo.airstream.common.SingleParentSignal
import com.raquo.airstream.core.{Protected, Signal, Transaction}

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
) extends SingleParentSignal[A, A] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  /** True if the current value is an error thrown by `isSame`.
    *
    * If so, the next value is always distinct. We don't compare it to anything, otherwise
    * `isSame` could keep throwing on every update, and this signal would get stuck.
    */
  private var isSameThrew: Boolean = false

  override protected def onTry(nextParentValue: Try[A], transaction: Transaction): Unit = {
    super.onTry(nextParentValue, transaction)
    var nextTry = nextParentValue
    var didThrow = false
    val isDistinct = try {
      isSameThrew || !isSame(tryNow(), nextParentValue)
    } catch {
      case err: Throwable =>
        nextTry = Failure(err)
        didThrow = true
        true
    }
    if (isDistinct) {
      isSameThrew = didThrow
      fireTry(nextTry, transaction)
    }
  }

  override protected def currentValueFromParent(): Try[A] = parent.tryNow()

  /** Special implementation to add the distinct-ness filter */
  override protected def updateCurrentValueFromParent(
    nextValue: Try[A],
    nextParentLastUpdateId: Int
  ): Unit = {
    // #TODO[Integrity] should I also check for lastUpdateId in addition to isSame?
    //  - if isSame, then it doesn't matter if the parent emitted, right? No event anyway.
    //  - if not isSame, then I don't think it's possible that the parent has NOT emitted,
    //    unless you're using some super weird isSame function where a != a.
    // #Note We check this signal's standard distinction condition with !isSame instead of `==`
    //  because isSame might be something incompatible, e.g. reference equality
    // #Warning: LazyStrictSignal's tryNow() calls into updateCurrentValueFromParent
    //  - therefore, when mixing `LazyStrictSignal` with `DistinctSignal` in one instance,
    //    this `updateCurrentValueFromParent` MUST NOT CALL INTO tryNow()
    //  - But then, how do we apply isSame
    var nextTry = nextValue
    var didThrow = false
    val shouldUpdate = try {
      resetOnStop || isSameThrew || maybeLastSeenCurrentValue.forall(!isSame(_, nextValue))
    } catch {
      case err: Throwable =>
        nextTry = Failure(err)
        didThrow = true
        true
    }
    if (shouldUpdate) {
      isSameThrew = didThrow
      super.updateCurrentValueFromParent(nextTry, nextParentLastUpdateId)
    }
  }
}
