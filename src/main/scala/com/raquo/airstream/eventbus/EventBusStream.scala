package com.raquo.airstream.eventbus

import com.raquo.airstream.common.InternalNextErrorObserver
import com.raquo.airstream.core.{EventStream, Protected, Transaction, WritableStream}
import com.raquo.airstream.util.{removeAt, FeatureFlags}
import com.raquo.ew.JsArray

import scala.annotation.nowarn

class EventBusStream[A] private[eventbus] (
  parentDisplayName: => String
) extends WritableStream[A] with InternalNextErrorObserver[A] {

  private val sourceStreams: JsArray[EventStream[A]] = JsArray()

  /** Made more public to allow usage from WriteBus */
  override protected[eventbus] def hasObservers: Boolean = super.hasObservers

  override protected val topoRank: Int = 1

  @inline private[eventbus] def addSource(sourceStream: EventStream[A]): Unit = {
    sourceStreams.push(sourceStream)
    if (!isStopped) {
      sourceStream.addInternalObserver(this, shouldStart = true)
    }
  }

  private[eventbus] def removeSource(sourceStream: EventStream[A]): Unit = {
    val index = sourceStreams.indexOf(sourceStream)
    if (index != -1) {
      removeAt(sourceStreams, index)
      if (!isStopped) {
        // This weird call to `maybeStart` after `removeInternalObserver` is because of an
        // edge case: if this EventBusStream is between its own `onWillStart` and
        // `onStart`, then `sourceStream` is half-started: it's already observing its
        // parents, but it's waiting for EventBusStream's `onStart` to fully start it.
        // Half-started observables can't just stop, they need to first finish starting,
        // only then can they be stopped. EventBusStream won't start this `sourceStream`
        // after we remove it from `sourceStreams`, so we need to `maybeStart` it here
        // ourselves (only for `maybeStart` to then check if it still has observers, and
        // stop it if not).
        sourceStream.removeInternalObserver(observer = this)
        Protected.maybeStart(sourceStream)
      }
    }
  }

  /** @param ignoredTransaction normally EventBus emits all events in a new transaction, so it ignores whatever is provided. */
  override protected def onNext(nextValue: A, ignoredTransaction: Transaction): Unit = {
    // dom.console.log(s">>>>WBS.onNext($nextValue): hasObservers=$hasObservers")
    // dom.console.log(sources)

    // println(s"> init trx from EventBusStream(${nextValue})")

    Transaction { trx =>
      // #Note: see https://github.com/raquo/Airstream/issues/155 about hasObservers check
      if (hasObservers || (!FeatureFlags.V18_EVENTBUS_ISSTARTED_FIX_155: @nowarn("msg=deprecated"))) {
        fireValue(nextValue, trx)
      }
    }
  }

  /** Helper method to support batch emit using `WriteBus.emit` / `WriteBus.emitTry` */
  private[eventbus] def onNextWithSharedTransaction(nextValue: A, sharedTransaction: Transaction): Unit = {
    fireValue(nextValue, sharedTransaction)
  }

  /** Helper method to support batch emit using `WriteBus.emit` / `WriteBus.emitTry` */
  private[eventbus] def onErrorWithSharedTransaction(nextError: Throwable, sharedTransaction: Transaction): Unit = {
    fireError(nextError, sharedTransaction)
  }

  override protected def onError(nextError: Throwable, transaction: Transaction): Unit = {
    Transaction { trx =>
      // #Note: see https://github.com/raquo/Airstream/issues/155 about hasObservers check
      if (hasObservers || (!FeatureFlags.V18_EVENTBUS_ISSTARTED_FIX_155: @nowarn("msg=deprecated"))) {
        fireError(nextError, trx)
      }
    }
  }

  override protected def onWillStart(): Unit = {
    sourceStreams.forEach(_.addInternalObserver(this, shouldStart = false))
  }

  override protected def onStart(): Unit = {
    sourceStreams.forEach(Protected.maybeStart(_))
    super.onStart()
  }

  override protected def onStop(): Unit = {
    // dom.console.log("EventBusStream STOPPED!", this.toString)
    sourceStreams.forEach(_.removeInternalObserver(observer = this))
    super.onStop()
  }

  override protected def defaultDisplayName: String = parentDisplayName + ".events"
}
