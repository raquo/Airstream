package com.raquo.airstream.misc

import com.raquo.airstream.common.{InternalTryObserver, SingleParentStream}
import com.raquo.airstream.core.{Protected, Signal, Transaction}

import scala.util.Try

/** This stream, derived from a [[Signal]], emits the signal's values.
  *
  *  - `Signal.updates` uses `updatesOnly = true`. It emits the signal's
  *    subsequent values, but NOT its initial value on first start.
  *  - `Signal.toStream` uses `updatesOnly = false`. It behaves the same as
  *    `updates`, EXCEPT it also emits the signal's current value on first start.
  *
  * In both cases, when re-starting this stream, it emits the signal's new
  * current value if and only if the parent signal's value was updated while
  * this stream was stopped (detected via `lastUpdateId`).
  *
  * This keeps this stream in sync with the parent signal even after restarting.
  */
class StreamFromSignal[A](
  override protected val parent: Signal[A],
  updatesOnly: Boolean
) extends SingleParentStream[A, A] with InternalTryObserver[A] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  private var lastSeenParentUpdateId: Int = 0

  private var isFirstPull: Boolean = true

  private var hasEmittedEvents: Boolean = false

  override protected def onStart(): Unit = {
    val newParentLastUpdateId = Protected.lastUpdateId(parent)
    if (isFirstPull && updatesOnly) {
      lastSeenParentUpdateId = newParentLastUpdateId
    } else {
      if (newParentLastUpdateId != lastSeenParentUpdateId || (!updatesOnly && !hasEmittedEvents)) {
        // #TODO[Integrity] In this branch, should lastSeenParentUpdateId be updated immediately,
        //  or once the transaction executes? If the latter – suppose the transaction doesn't execute,
        //  because this stream was stopped for whatever weird reason (is that even possible?).
        //  This would mean that on next onStart, this stream would treat the same
        //  `newParentLastUpdateId` value as unseen, and try to pull it again. Seems reasonable?
        Transaction.onStart.add { trx =>
          if (isStarted) {
            // #TODO[Integrity] Do we need to check `newParentLastUpdateId != lastSeenParentUpdateId` again here?
            // We fetch new parent value and new corresponding lastUpdateId, just in case,
            // to make sure that we're getting the latest value.
            fireTry(parent.tryNow(), trx)
            lastSeenParentUpdateId = Protected.lastUpdateId(parent)
            hasEmittedEvents = true
          }
        }
      }
    }
    isFirstPull = false

    super.onStart()
  }

  override protected def onTry(nextValue: Try[A], transaction: Transaction): Unit = {
    // `parent` can still emit to us after we've stopped, e.g. if we were stopped by
    // another observer of the same event. Don't mark the update as seen then, so that
    // we emit it when we're started again.
    if (isStarted) {
      fireTry(nextValue, transaction)
      lastSeenParentUpdateId = Protected.lastUpdateId(parent)
      isFirstPull = false
      hasEmittedEvents = true
    }
  }

}
