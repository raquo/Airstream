package com.raquo.airstream.timing

import com.raquo.airstream.core.{Transaction, WritableStream}

import scala.scalajs.js
import scala.scalajs.js.|

/** This stream emits a value that the promise resolves with, even if the promise
  * was already resolved.
  *
  * This stream emits only once every time it's started. If you want to remember the
  * value, use [[JsPromiseSignal]] instead.
  *
  * @param promise  Only evaluated once, on the first start. Note: guarded against
  *                 exceptions, they are treated like a rejected promise.
  *
  * @param emitOnce If true, this stream only emits once in total. If it's stopped before
  *                 it emits, then it emits when it's started again, even if the promise
  *                 was resolved while it was stopped.
  */
class JsPromiseStream[A](
  promise: => js.Promise[A],
  emitOnce: Boolean
) extends WritableStream[A] {

  override protected val topoRank: Int = 1

  // #Note: It is not possible to synchronously check if a Javascript promise has been resolved or not,
  //  so we can't base our logic on whether the promise was resolved or not at a particular time.

  private var hasEmittedEvents: Boolean = false

  /** Are we waiting for our `then` callback? If we're restarted in the meantime, we don't
    * need another one: the same callback emits to our new observers.
    */
  private var isPending: Boolean = false

  private lazy val lazyPromise: js.Promise[A] = {
    try promise catch {
      // Treat this like any other rejected promise
      case err: Throwable => js.Promise.reject(err)
    }
  }

  // We evaluate `promise` in `onStart`, because that can do actual work, e.g. send a
  // request.
  override protected def onWillStart(): Unit = ()

  override protected def onStart(): Unit = {
    if (!isPending && !(emitOnce && hasEmittedEvents)) {
      isPending = true
      lazyPromise.`then`[Unit](
        (nextValue: A) => {
          onSettled()
          // println(s"> init trx from FutureEventStream.init($nextValue)")
          Transaction(fireValue(nextValue, _))
          (): Unit | js.Thenable[Unit]
        },
        js.defined { (rawException: Any) =>
          onSettled()
          val nextError = rawException match {
            case th: Throwable => th
            case _ => js.JavaScriptException(rawException)
          }
          // println(s"> init trx from JsPromiseEventStream.init($nextError)")
          Transaction(fireError(nextError, _))
          (): Unit | js.Thenable[Unit]
        }
      )
    }
    super.onStart()
  }

  private def onSettled(): Unit = {
    isPending = false
    // If we're stopped, nobody gets this event, so we still need to emit it on restart.
    if (hasObservers) {
      hasEmittedEvents = true
    }
  }
}
