package com.raquo.airstream.flatten

import com.raquo.airstream.common.InternalNextErrorObserver
import com.raquo.airstream.core.{EventStream, InternalObserver, Observable, Protected, Signal, Transaction, WritableStream}

import scala.scalajs.js
import scala.util.{Failure, Success, Try}

/** `parent` observable emits values that we convert into streams using `makeStream`.
  *
  * This stream emits the events from the last such stream created this way.
  *
  * Events are emitted at the same time as the currently tracked stream emits them (but in a new transaction).
  *
  * When `parent` emits a nextValue, this stream switches to emitting events from `makeStream(nextValue)` (which is a stream).
  *
  * If parent stream emits an error, this stream re-emits that error and unsubscribes from the last emitted stream
  *
  * If the stream created with makeStream emits an error, this stream re-emits it in a new transaction.
  *
  * If parent is a signal in a failed state when SwitchEventStream is created, parent's error is re-emitted in a new
  * transaction, as if makeStream returned a stream that emitted this error.
  *
  * Warning: Similar to [[com.raquo.airstream.eventbus.EventBus]], this stream emits events in
  * a new transaction because its proper topoRank would need to be dynamic, which we don't support.
  *
  * @param makeStream Note: Must not throw
  */
class SwitchStream[I, O](
  parent: Observable[I],
  makeStream: I => EventStream[O]
) extends WritableStream[O] with InternalNextErrorObserver[I] {

  override protected val topoRank: Int = 1

  private val parentIsSignal: Boolean = parent.isInstanceOf[Signal[?]]

  private var maybeCurrentEventStreamTry: js.UndefOr[Try[EventStream[O]]] = js.undefined

  // @TODO[Elegance] Maybe we should abstract away this kind of internal observer
  private val internalEventObserver: InternalObserver[O] = InternalObserver[O](
    onNext = (nextEvent, _) => {
      // println(s"> init trx from SwitchEventStream.onValue(${nextEvent})")
      Transaction(fireValue(nextEvent, _))
    },
    onError = (nextError, _) => {
      Transaction(fireError(nextError, _))
    }
  )

  override protected def onNext(nextValue: I, transaction: Transaction): Unit = {
    // `parent` can still emit to us after we've stopped, e.g. if we were stopped
    // by another observer of the same event, or while stopping the inner stream.
    if (hasObservers) {
      switchToNextStream(makeStream(nextValue))
    }
  }

  override protected def onError(nextError: Throwable, transaction: Transaction): Unit = {
    if (hasObservers) { // See the comment in `onNext`
      switchToNextError(nextError, transaction)
    }
  }

  override protected def onWillStart(): Unit = {
    parent.addInternalObserver(this, shouldStart = false)
    if (parentIsSignal) {
      val parentSignal = parent.asInstanceOf[Signal[I @unchecked]]
      maybeCurrentEventStreamTry = parentSignal.tryNow().map(makeStream)
    }
    maybeCurrentEventStreamTry.foreach(_.foreach(
      _.addInternalObserver(internalEventObserver, shouldStart = false)
    ))
  }

  override protected def onStart(): Unit = {
    Protected.maybeStart(parent)
    maybeCurrentEventStreamTry.foreach {
      case Success(currentStream) =>
        Protected.maybeStart(currentStream)
      case Failure(error) =>
        if (parentIsSignal) {
          Transaction(fireError(error, _)) // #Note[onStart,trx,loop]
        }
    }
    super.onStart()
  }

  override protected def onStop(): Unit = {
    removeInternalObserverFromCurrentEventStream()
    super.onStop()
    // Remove ourselves from `parent` last, because that can run user code that starts
    // this stream again, so everything else needs to be cleaned up by then.
    parent.removeInternalObserver(observer = this)
  }

  private def switchToNextStream(nextStream: EventStream[O]): Unit = {
    val isSameStream = maybeCurrentEventStreamTry.exists { currentStream =>
      currentStream.isSuccess && (currentStream.get eq nextStream)
    }
    val maybePrevEventStreamTry = maybeCurrentEventStreamTry
    if (!isSameStream) {
      maybePrevEventStreamTry.foreach(_.foreach { prevStream =>
        // Make-before-break semantics:
        // Before removing current observer from previous stream, we add an empty observer
        // to keep the previous stream running until we have started the next stream.
        // This is needed because if next and previous streams share a common ancestor observable,
        // we don't want that common ancestor observable to be briefly stopped during the switching.
        // (This mechanism was motivated by a similar change in SwitchSignal).
        prevStream.addInternalObserver(InternalObserver.empty, shouldStart = true)
      })
      removeInternalObserverFromCurrentEventStream()
      maybeCurrentEventStreamTry = Success(nextStream)
      try {
        nextStream.addInternalObserver(internalEventObserver, shouldStart = true)
      } finally {
        // Remove temporary observer that we added above, even if `nextStream` throws
        // while it's starting, e.g. in a custom source's `shouldStart`.
        maybePrevEventStreamTry.foreach(_.foreach { prevStream =>
          prevStream.removeInternalObserver(InternalObserver.empty)
        })
      }
    }
  }

  private def switchToNextError(nextError: Throwable, transaction: Transaction): Unit = {
    removeInternalObserverFromCurrentEventStream()
    maybeCurrentEventStreamTry = Failure(nextError)
    fireError(nextError, transaction)
  }

  private def removeInternalObserverFromCurrentEventStream(): Unit = {
    maybeCurrentEventStreamTry.foreach(_.foreach { currentStream =>
      currentStream.removeInternalObserver(internalEventObserver)
    })
  }

}
