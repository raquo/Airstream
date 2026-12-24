package com.raquo.airstream.misc

import com.raquo.airstream.common.{InternalNextErrorObserver, SingleParentStream}
import com.raquo.airstream.core.{AirstreamError, EventStream, Protected, Transaction}

/** Event stream that mimics the parent event stream (both events and errors) for as long as `takeWhile` returns true.
  * As soon as `takeWhile` returns `false` for the first time, it stops emitting anything.
  *
  * @param takeWhile     nextEvent => shouldTake
  *                      Function which determines whether this stream should take the given event.
  *                      If it throws, this stream emits the error instead of the event, and keeps
  *                      taking.
  *
  * @param reset         This is called when this stream is stopped if resetOnStop is true. Use it to
  *                      reset your `takeWhile` function's internal state, if needed.
  *                      Should not throw. If it does, the error is reported to
  *                      [[AirstreamError.sendUnhandledError]].
  *
  * @param resetOnStop   If true, stopping this stream will reset the stream's memory of previously
  *                      taken events (up to you to implement the `reset` as far as your `takeWhile`
  *                      function is concerned though).
  */
class TakeStream[A](
  override protected val parent: EventStream[A],
  takeWhile: A => Boolean,
  reset: () => Unit,
  resetOnStop: Boolean
) extends SingleParentStream[A, A] with InternalNextErrorObserver[A] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  private var disableTaking: Boolean = false

  override protected def onNext(nextValue: A, transaction: Transaction): Unit = {
    if (!disableTaking) {
      val shouldTakeNextValue = try {
        val takeNext = takeWhile(nextValue)
        disableTaking = !takeNext
        takeNext
      } catch {
        case err: Throwable =>
          fireError(err, transaction)
          false
      }
      // Must be outside of the `try` block, so we only catch errors from `takeWhile`
      if (shouldTakeNextValue) {
        fireValue(nextValue, transaction)
      }
    }
  }

  override protected def onError(nextError: Throwable, transaction: Transaction): Unit = {
    if (!disableTaking) {
      fireError(nextError, transaction)
    }
  }

  override protected def onStop(): Unit = {
    if (resetOnStop) {
      disableTaking = false
      // Must catch errors here, because the caller likely has more to do
      // after this, e.g. stop other streams.
      try {
        reset()
      } catch {
        case err: Throwable => AirstreamError.sendUnhandledError(err)
      }
    }
    super.onStop()
  }
}
