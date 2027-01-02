package com.raquo.airstream.flatten

import com.raquo.airstream.common.InternalNextErrorObserver
import com.raquo.airstream.core.{EventStream, InternalObserver, Observable, Protected, Signal, Transaction, WritableStream}
import com.raquo.ew.JsArray

import scala.util.{Failure, Success}

/** This is essentially a dynamic version of `EventStream.merge`.
  *  - The resulting stream re-emits all the events emitted by all of the streams
  *    previously emitted by the input observable.
  *  - If you restart the resulting stream, it will remember and resubscribe to all of the
  *    streams it previously listened to.
  *  - If the input observable emits the same stream more than once, that stream will only be added once.
  */
class ConcurrentStream[A](
  parent: Observable[EventStream[A]]
) extends WritableStream[A] with InternalNextErrorObserver[EventStream[A]] {

  // #TODO[Naming]
  private val accumulatedStreams: JsArray[EventStream[A]] = JsArray()

  private val internalEventObserver: InternalObserver[A] = InternalObserver[A](
    onNext = (nextEvent, _) => Transaction(fireValue(nextEvent, _)),
    onError = (nextError, _) => Transaction(fireError(nextError, _))
  )

  override protected val topoRank: Int = 1

  override protected def onWillStart(): Unit = {
    parent.addInternalObserver(this, shouldStart = false)
    parent match {
      case signal: Signal[EventStream[A @unchecked] @unchecked] =>
        signal.tryNow() match {
          case Success(stream) if !isAccumulated(stream) =>
            accumulatedStreams.push(stream)
          case _ => ()
        }
      case _ => ()
    }
    // Do this last, to include the stream that we've just added
    accumulatedStreams.forEach(
      _.addInternalObserver(internalEventObserver, shouldStart = false)
    )
  }

  override protected def onStart(): Unit = {
    Protected.maybeStart(parent)
    accumulatedStreams.forEach(Protected.maybeStart(_))
    parent match {
      case signal: Signal[EventStream[A @unchecked] @unchecked] =>
        signal.tryNow() match {
          case Failure(err) =>
            // @TODO[API] Not 100% sure that we should emit this error, but since
            //  we expect to use signal's current value, I think this is right.
            Transaction(fireError(err, _)) // #Note[onStart,trx,loop]
          case _ => ()
        }
      case _ => ()
    }
  }

  override protected def onStop(): Unit = {
    accumulatedStreams.forEach(_.removeInternalObserver(internalEventObserver))
    parent.removeInternalObserver(observer = this)
    super.onStop()
  }

  override protected def onNext(nextStream: EventStream[A], transaction: Transaction): Unit = {
    // `parent` can still emit to us after we've stopped, e.g. if we were stopped by
    // another observer of the same event, or while stopping the inner streams. If we
    // started `nextStream` then, nothing would ever stop it.
    if (hasObservers) {
      maybeObserveNewStream(nextStream)
    }
  }

  override protected def onError(nextError: Throwable, transaction: Transaction): Unit = {
    fireError(nextError, transaction)
  }

  /** Only call this when we're running. In `onWillStart`, all streams are observed together. */
  private def maybeObserveNewStream(stream: EventStream[A]): Unit = {
    if (!isAccumulated(stream)) {
      // `shared` for the same reason as in `addInternalObserver`
      Transaction.onStart.shared {
        // This can run user code that stops us, or also starts us again, e.g. `shouldStart`
        // of a custom source. Don't add `stream` to the list before this. Otherwise, if we're
        // started again while `onStop` is still going through the list, `onWillStart` would
        // add our observer to `stream`, and then `onStop` would remove it, so we'd lose events.
        Protected.maybeWillStart(stream)
        // Check again, because if `parent` is a signal, and we were stopped and started
        // again, our `onWillStart` has already added this stream.
        if (!isAccumulated(stream)) {
          accumulatedStreams.push(stream)
          // If we were stopped, we will observe it when we're started again
          if (!isStopped) {
            stream.addInternalObserver(internalEventObserver, shouldStart = false)
          }
        }
        // Do this even if we were stopped, to finish what `maybeWillStart` began.
        // Without any observers, `stream` stops right after this.
        Protected.maybeStart(stream)
      }
    }
  }

  private def isAccumulated(stream: EventStream[A]): Boolean = {
    accumulatedStreams.indexOf(stream) != -1
  }

}
