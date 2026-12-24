package com.raquo.airstream.misc

import com.raquo.airstream.common.{InternalNextErrorObserver, SingleParentStream}
import com.raquo.airstream.core.{AirstreamError, EventStream, Protected, Transaction}

/** Event stream that mimics the parent event stream, except that first it skips (drops) the parent's events, for as
  * long as `dropWhile` returns true. As soon as it returns false for the first time, it starts mirroring the parent
  * stream faithfully.
  *
  * Note: only events are dropped, not errors.
  *
  * @param dropWhile     `nextEvent => shouldDrop`
  *                      Function which determines whether this stream should drop the given event.
  *                      If it throws, this stream emits the error instead of the event, and keeps
  *                      dropping.
  *
  * @param reset         This is called when this stream is stopped if resetOnStop is true. Use it to
  *                      reset your `dropWhile` function's internal state, if needed.
  *                      Should not throw. If it does, the error is reported to
  *                      [[AirstreamError.sendUnhandledError]].
  *
  * @param resetOnStop   If true, stopping this stream will reset the stream's memory of previously
  *                      dropped events (up to you to implement the `reset` as far as your `dropWhile`
  *                      function is concerned though).
  */
class DropStream[A](
  override protected val parent: EventStream[A],
  dropWhile: A => Boolean,
  reset: () => Unit,
  resetOnStop: Boolean
) extends SingleParentStream[A, A] with InternalNextErrorObserver[A] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  private var disableDropping: Boolean = false

  override protected def onNext(nextValue: A, transaction: Transaction): Unit = {
    val shouldDropNextValue = !disableDropping && {
      try {
        val dropNext = dropWhile(nextValue)
        disableDropping = !dropNext
        dropNext
      } catch {
        case err: Throwable =>
          fireError(err, transaction)
          true
      }
    }
    // Must be outside of the `try` block, so we only catch errors from `dropWhile`
    if (!shouldDropNextValue) {
      fireValue(nextValue, transaction)
    }
  }

  override protected def onError(nextError: Throwable, transaction: Transaction): Unit = {
    fireError(nextError, transaction)
  }

  override protected def onStop(): Unit = {
    if (resetOnStop) {
      disableDropping = false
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
