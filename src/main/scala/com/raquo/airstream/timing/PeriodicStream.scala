package com.raquo.airstream.timing

import com.raquo.airstream.core.{Transaction, WritableStream}

import scala.scalajs.js
import scala.util.{Failure, Success, Try}

// #TODO[API] Since this has an initial value, should this be a signal perhaps?

/** @param next `(currentState => (nextState, nextIntervalMs)`
  *             Note: guarded against exceptions.
  *             If `next` throws, stream will emit that error
  */
class PeriodicStream[A](
  initial: A,
  next: A => Option[(A, Int)],
  resetOnStop: Boolean
) extends WritableStream[A] {

  override protected val topoRank: Int = 1

  private var currentValue: A = initial

  private var maybeTimeoutHandle: js.UndefOr[js.timers.SetTimeoutHandle] = js.undefined

  /** Updated on every [[tick]] and [[resetTo]]. If this has changed since a tick was
    * scheduled, that tick is outdated: it must not emit, or schedule the next tick.
    * Otherwise, we would have several timers, and tick too often.
    */
  private var lastTickId: Int = 0

  // @TODO[API] Not a fan of exposing the ability to write to a stream on the stream itself,
  //  we separate this out on EventBus and Var
  def resetTo(value: A): Unit = {
    resetTo(value, tickNext = true)
  }

  private def resetTo(value: A, tickNext: Boolean): Unit = {
    clearTimeout()
    lastTickId += 1
    currentValue = value
    if (tickNext && hasObservers) {
      tick()
    }
  }

  private def clearTimeout(): Unit = {
    maybeTimeoutHandle.foreach(js.timers.clearTimeout)
    maybeTimeoutHandle = js.undefined
  }

  private def tick(): Unit = {
    lastTickId += 1
    val tickId = lastTickId
    Transaction { trx => // #Note[onStart,trx,async]
      // Before this runs, we could have been stopped, reset or restarted. `clearTimeout`
      // can't cancel this transaction, so we need to check that here.
      if (hasObservers && tickId == lastTickId) {
        fireValue(currentValue, trx)
        // Our observers could have called `resetTo`
        if (tickId == lastTickId) {
          setNext(tickId)
        }
      }
    }
  }

  private def setNext(tickId: Int): Unit = {
    Try(next(currentValue)) match {
      case Failure(err) =>
        Transaction(fireError(err, _)) // #Note[onStart,trx,async]
      case _ if tickId != lastTickId =>
        () // `next` has called `resetTo` or restarted this stream, so ignore its result
      case Success(Some((nextValue, nextIntervalMs))) =>
        currentValue = nextValue
        // If our observers have stopped us, only remember the next value
        if (hasObservers) {
          maybeTimeoutHandle = js.timers.setTimeout(nextIntervalMs.toDouble) {
            tick()
          }
        }
      case Success(None) =>
        resetTo(initial, tickNext = false)
    }
  }

  override protected def onWillStart(): Unit = () // noop

  override protected def onStart(): Unit = {
    super.onStart()
    tick()
  }

  override protected def onStop(): Unit = {
    super.onStop()
    clearTimeout()
    if (resetOnStop) {
      resetTo(initial)
    }
  }
}
