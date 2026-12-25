package com.raquo.airstream.javaflow

import com.raquo.airstream.core.EventStream

import java.util.concurrent.Flow

object FlowPublisherStream {

  def apply[A](publisher: Flow.Publisher[A], emitOnce: Boolean = false): EventStream[A] = {
    var subscription: Flow.Subscription = null

    EventStream.fromCustomSource[A](
      shouldStart = startIndex => if (emitOnce) startIndex == 1 else true,
      start = (fireEvent, fireError, getStartIndex, getIsStarted) => {
        val startIndex = getStartIndex()

        // Every time our stream starts, `startIndex` increases, and we create a new
        // subscriber. If `startIndex` has changed, this subscriber is from a previous
        // start, so we don't want its subscription, or any late events sent to it.
        //
        // Publishers can take a while to start: they give us the subscription (by calling
        // `onSubscribe`) when they are ready, e.g. after connecting to a server. By then,
        // our stream may have already been stopped. We couldn't cancel the subscription at
        // the time that we stopped the stream because we didn't have it yet then, so we
        // cancel it when we receive it in `onSubscribe` in such cases.
        def isCurrent: Boolean = {
          getIsStarted() && getStartIndex() == startIndex
        }

        val subscriber = new Flow.Subscriber[A] {

          def onNext(value: A): Unit = {
            if (isCurrent) {
              fireEvent(value)
            }
          }

          def onError(err: Throwable): Unit = {
            if (isCurrent) {
              fireError(err)
            }
          }

          def onComplete(): Unit = ()

          def onSubscribe(sub: Flow.Subscription): Unit = {
            if (isCurrent) {
              // Save this first, because `request` can emit an event that stops the stream.
              subscription = sub
              sub.request(Long.MaxValue) // unlimited demand for events
            } else {
              sub.cancel()
            }
          }
        }
        publisher.subscribe(subscriber)
      },
      stop = _ => {
        if (subscription ne null) {
          // Reset this first, because `cancel` can start the stream again.
          val prevSubscription = subscription
          subscription = null
          prevSubscription.cancel()
        }
      }
    )
  }
}
