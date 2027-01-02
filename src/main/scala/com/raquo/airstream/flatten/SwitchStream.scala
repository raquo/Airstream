package com.raquo.airstream.flatten

import com.raquo.airstream.common.InternalNextErrorObserver
import com.raquo.airstream.core.{EventStream, InternalObserver, Observable, Protected, Signal, Transaction, WritableStream}

import scala.scalajs.js
import scala.util.{Failure, Success, Try}

/** `parent` observable emits streams. This stream emits the events from the last one.
  *
  * Events are emitted at the same time as the currently tracked stream emits them (but in a new transaction).
  *
  * When `parent` emits another stream, this stream switches to emitting events from that stream.
  *
  * If parent stream emits an error, this stream re-emits that error and unsubscribes from the last emitted stream
  *
  * If the currently tracked stream emits an error, this stream re-emits it in a new transaction.
  *
  * If parent is a signal in a failed state when this stream is started, parent's error is re-emitted in a new
  * transaction, as if it came from the currently tracked stream.
  *
  * Warning: Similar to [[com.raquo.airstream.eventbus.EventBus]], this stream emits events in
  * a new transaction because its proper topoRank would need to be dynamic, which we don't support.
  *
  * @param resetOnStop If true, stopping this stream makes it forget its current inner stream.
  *                    Otherwise, it resumes that stream when it's started again. THIS MAKES
  *                    NO DIFFERENCE IF `parent` IS A SIGNAL, because then, we always get
  *                    the inner stream from its current value on start.
  */
class SwitchStream[A](
  parent: Observable[EventStream[A]],
  resetOnStop: Boolean = false
) extends WritableStream[A] with InternalNextErrorObserver[EventStream[A]] {

  override protected val topoRank: Int = 1

  private val parentIsSignal: Boolean = parent.isInstanceOf[Signal[?]]

  private var maybeCurrentEventStreamTry: js.UndefOr[Try[EventStream[A]]] = js.undefined

  // @TODO[Elegance] Maybe we should abstract away this kind of internal observer
  private val internalEventObserver: InternalObserver[A] = InternalObserver[A](
    onNext = (nextEvent, _) => {
      // println(s"> init trx from SwitchEventStream.onValue(${nextEvent})")
      Transaction(fireValue(nextEvent, _))
    },
    onError = (nextError, _) => {
      Transaction(fireError(nextError, _))
    }
  )

  override protected def onNext(nextStream: EventStream[A], transaction: Transaction): Unit = {
    // `parent` can still emit to us after we've stopped, e.g. if we were stopped
    // by another observer of the same event, or while stopping the inner stream.
    if (hasObservers) {
      switchToNextStream(nextStream)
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
      val parentSignal = parent.asInstanceOf[Signal[EventStream[A] @unchecked]]
      maybeCurrentEventStreamTry = parentSignal.tryNow()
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
    super.onStop()
    // The order only matters if a `stop` callback of `parent` or of the inner stream adds
    // an observer to this stream. That starts this stream again, before we're done here.
    //
    // If `parent` is a signal, `resetOnStop` makes no difference: when we start, we always
    // use the inner stream from the signal's current value.
    if (resetOnStop && !parentIsSignal) {
      // Stop `parent` first, then the inner stream. Otherwise, if the inner stream's `stop`
      // callback starts us again, `parent` is still running, so it doesn't start again. But
      // we've forgotten our inner stream, so we may need that to get a new one. E.g. if
      // `parent` is a `FetchStream`, it only sends a new request when it starts.
      val maybeStoppedStreamTry = maybeCurrentEventStreamTry
      // Clear this before stopping `parent`. If that starts us again, `parent` can give us
      // a new inner stream, and we don't want to clear that one.
      maybeCurrentEventStreamTry = js.undefined
      // Stop listening to the inner stream right away, but keep it running with an empty
      // observer until `parent` is stopped. Otherwise, if the `stop` callback of `parent`
      // starts us again, we could still get events from the old inner stream.
      maybeStoppedStreamTry.foreach(_.foreach(
        _.addInternalObserver(InternalObserver.empty, shouldStart = false)
      ))
      removeInternalObserverFrom(maybeStoppedStreamTry)
      parent.removeInternalObserver(observer = this)
      maybeStoppedStreamTry.foreach(_.foreach(
        _.removeInternalObserver(InternalObserver.empty)
      ))
    } else {
      // Stop the inner stream first, then `parent`. Otherwise, if the `stop` callback of
      // `parent` starts us again, we observe the inner stream twice until we're done here,
      // so we can get the same event twice.
      removeInternalObserverFrom(maybeCurrentEventStreamTry)
      parent.removeInternalObserver(observer = this)
    }
  }

  private def switchToNextStream(nextStream: EventStream[A]): Unit = {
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
      removeInternalObserverFrom(maybeCurrentEventStreamTry)
      maybeCurrentEventStreamTry = Success(nextStream)
      try {
        observeNextStream(nextStream)
      } finally {
        // Remove temporary observer that we added above, even if `nextStream` throws
        // in its `onWillStart`.
        maybePrevEventStreamTry.foreach(_.foreach { prevStream =>
          prevStream.removeInternalObserver(InternalObserver.empty)
        })
      }
    }
  }

  private def observeNextStream(nextStream: EventStream[A]): Unit = {
    // `shared` for the same reason as in `addInternalObserver`
    Transaction.onStart.shared {
      val prevStartIndex = startIndex
      // This can run user code that stops us, e.g. `shouldStart` of a custom source. Then,
      // we must not observe `nextStream`, because our `onStop` is already done. If we were
      // also started again, our `onWillStart` has already observed what it needs to.
      Protected.maybeWillStart(nextStream)
      if (!isStopped && startIndex == prevStartIndex) {
        nextStream.addInternalObserver(internalEventObserver, shouldStart = false)
      }
      // Do this even if we were stopped, to finish what `maybeWillStart` began. Without any
      // observers, `nextStream` stops right after this.
      Protected.maybeStart(nextStream)
    }
  }

  private def switchToNextError(nextError: Throwable, transaction: Transaction): Unit = {
    val maybePrevEventStreamTry = maybeCurrentEventStreamTry
    // Update this before stopping the previous stream. If its `stop` callback stops us, or
    // starts us again, we must not use that stream anymore.
    maybeCurrentEventStreamTry = Failure(nextError)
    removeInternalObserverFrom(maybePrevEventStreamTry)
    fireError(nextError, transaction)
  }

  private def removeInternalObserverFrom(
    maybeInnerStreamTry: js.UndefOr[Try[EventStream[A]]]
  ): Unit = {
    maybeInnerStreamTry.foreach(_.foreach { currentStream =>
      currentStream.removeInternalObserver(internalEventObserver)
    })
  }

}
