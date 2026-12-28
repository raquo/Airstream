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

  /** `lastUpdateId` of the last parent value that we've emitted, or skipped because it's
    * not an update. `-1` means that there was none yet.
    */
  private var lastSeenParentUpdateId: Int = -1

  override protected def onStart(): Unit = {
    def hasMissedUpdate: Boolean = {
      Protected.lastUpdateId(parent) != lastSeenParentUpdateId
    }

    if (updatesOnly && lastSeenParentUpdateId == -1) {
      // First start: skip the parent's current value
      lastSeenParentUpdateId = Protected.lastUpdateId(parent)
    } else if (hasMissedUpdate) { // this check for perf only
      Transaction.onStart.add { trx =>
        // This is the check that matters. By now, we could have been stopped, or have
        // already emitted the update, e.g. if we were restarted.
        if (hasObservers && hasMissedUpdate) {
          fireTry(parent.tryNow(), trx)
        }
      }
    }

    super.onStart()
  }

  override protected def onTry(nextValue: Try[A], transaction: Transaction): Unit = {
    // `parent` can still emit to us after we've stopped, e.g. if we were stopped by
    // another observer of the same event. Don't mark the update as seen then, so that
    // we emit it when we're started again.
    if (hasObservers) {
      fireTry(nextValue, transaction)
    }
  }

  // We only ever emit the parent's current value, so whenever we emit, we've seen the
  // parent's latest update. Save its ID first, because observers can restart us.

  override protected def fireValue(nextValue: A, transaction: Transaction): Unit = {
    lastSeenParentUpdateId = Protected.lastUpdateId(parent)
    super.fireValue(nextValue, transaction)
  }

  override protected def fireError(nextError: Throwable, transaction: Transaction): Unit = {
    lastSeenParentUpdateId = Protected.lastUpdateId(parent)
    super.fireError(nextError, transaction)
  }

}
