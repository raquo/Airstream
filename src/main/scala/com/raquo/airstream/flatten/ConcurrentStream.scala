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
          case Success(stream) =>
            maybeAddStream(stream, addInternalObserver = false)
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
      maybeAddStream(nextStream, addInternalObserver = true)
    }
  }

  override protected def onError(nextError: Throwable, transaction: Transaction): Unit = {
    fireError(nextError, transaction)
  }

  private def maybeAddStream(stream: EventStream[A], addInternalObserver: Boolean): Unit = {
    if (accumulatedStreams.indexOf(stream) == -1) {
      accumulatedStreams.push(stream)
      if (addInternalObserver) {
        stream.addInternalObserver(internalEventObserver, shouldStart = true)
      }
    }
  }

}
