package com.raquo.airstream.timing

import com.raquo.airstream.core.{Transaction, WritableSignal}

import scala.scalajs.js
import scala.util.{Failure, Success, Try}

/** This signal's value is `None` until the promise resolves, and then `Some(value)`,
  * or an error if the promise is rejected. Once this signal has been started, it updates
  * its value even if it's stopped by then.
  *
  * @param promise Only evaluated once, on the first start. Note: guarded against
  *                exceptions, they are treated like a rejected promise.
  */
class JsPromiseSignal[A](promise: => js.Promise[A]) extends WritableSignal[Option[A]] {

  override protected val topoRank: Int = 1

  private var promiseSubscribed: Boolean = false

  private lazy val lazyPromise: js.Promise[A] = {
    try promise catch {
      // Treat this like any other rejected promise
      case err: Throwable => js.Promise.reject(err)
    }
  }

  // #Note: It is not possible to synchronously get a Javascript promise's value,
  //  or even to check if it has been resolved, so we have to start this signal with None
  //  to avoid creating an infinite loop with our initialValueFromParent implementation.
  setCurrentValue(Success(None))

  // #Note: We can't pull data from JS Promise on demand, this async access below is the best we can do.
  override protected def initialValueFromParent(): Try[Option[A]] = tryNow() // noop

  // We evaluate `promise` in `onStart`, because that can do actual work, e.g. send a
  // request.
  override protected def onWillStart(): Unit = ()

  override protected def onStart(): Unit = {
    if (!promiseSubscribed) {
      promiseSubscribed = true
      lazyPromise.`then`[Unit](
        (nextValue: A) => {
          onPromiseResolved(Success(nextValue))
        },
        js.defined { (rawException: Any) =>
          val nextError = rawException match {
            case th: Throwable => th
            case _ => js.JavaScriptException(rawException)
          }
          onPromiseResolved(Failure(nextError))
        }
      )
    }
    super.onStart()
  }

  private def onPromiseResolved(nextPromiseValue: Try[A]): Unit = {
    // #Note fireTry sets current value even if the signal has no observers
    val nextValue = nextPromiseValue.map(Some(_))
    // println(s"> init trx from FutureSignal($value)")
    Transaction(fireTry(nextValue, _)) // #Note[onStart,trx,async]
  }
}
