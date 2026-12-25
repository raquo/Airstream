package com.raquo.airstream.distinct

import com.raquo.airstream.common.{InternalTryObserver, SingleParentStream}
import com.raquo.airstream.core.{EventStream, Protected, Transaction}

import scala.scalajs.js
import scala.util.{Failure, Try}

/** Emits only values that are distinct from the last emitted value, according to isSame function
  *
  * If `isSame` throws, this stream emits that error instead of the next value. The value
  * after that is always emitted, without calling `isSame`.
  *
  * @param isSame Note: guarded against exceptions
  */
class DistinctStream[A](
  override protected val parent: EventStream[A],
  isSame: (Try[A], Try[A]) => Boolean,
  resetOnStop: Boolean
) extends SingleParentStream[A, A] with InternalTryObserver[A] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  /** If this is empty, the next value is always distinct.
    *  - Note: we may clear this out as needed (see below),
    *    so we can't use it as a "hasEmittedEvents" flag.
    *  - Note: skipped values are not remembered, since we
    *    never emitted them.
    */
  private var maybeLastEmittedValue: js.UndefOr[Try[A]] = js.undefined

  override protected def onTry(nextValue: Try[A], transaction: Transaction): Unit = {
    var nextTry = nextValue
    val isDistinct = try {
      val isDistinct = maybeLastEmittedValue.forall(!isSame(_, nextValue))
      if (isDistinct) {
        maybeLastEmittedValue = nextValue
      }
      isDistinct
    } catch {
      case err: Throwable =>
        // Don't compare the next value to anything, otherwise `isSame` could
        // keep throwing on every event, and this stream would get stuck.
        maybeLastEmittedValue = js.undefined
        nextTry = Failure(err)
        true
    }
    if (isDistinct) {
      fireTry(nextTry, transaction)
    }
  }

  override protected def onStop(): Unit = {
    if (resetOnStop) {
      maybeLastEmittedValue = js.undefined
    }
    super.onStop()
  }
}
