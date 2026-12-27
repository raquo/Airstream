package com.raquo.airstream

import org.scalatest.funspec.AsyncFunSpec

import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.scalajs.js
import scala.util.Try

abstract class AsyncUnitSpec extends AsyncFunSpec with Matchers {

  override implicit def executionContext: ExecutionContext = scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

  def delay[V](value: => V): Future[V] = {
    delay(0)(value)
  }

  /** Timers can be late on a busy machine, and then timers with different delays can fire
    * in the wrong order. Only timers with equal delays always fire in the order they were
    * set, and JS runs all pending promise callbacks between them.
    *
    * To make async tests reliable:
    *  - To check what a stream emits after N ms, call `delay(N)` right after the stream
    *    sets its own N ms timer. Don't add a few ms "to be safe".
    *    See `PeriodicStreamSpec`.
    *  - To check that a stream has not emitted yet, call `delay` with a shorter time than
    *    the stream's timer, and do it before the stream sets that timer.
    *    See `StatusSpec`.
    *  - To do several things in order, e.g. emit events, do each one after the previous
    *    one was processed, not on separate timers. See [[runInOrder]].
    *  - To check that an event is not too early, measure the time since the previous one.
    *    Timers can be late, but not early, except for 1-2ms of rounding.
    *    See `ThrottleStreamSpec`.
    *  - Stop streams that keep setting timers after each test, e.g. `periodic`. Otherwise,
    *    they can change the order of timers in the next tests.
    */
  def delay[V](millis: Int)(value: => V): Future[V] = {
    val promise = Promise[V]()
    js.timers.setTimeout(millis.toDouble) {
      promise.complete(Try(value))
    }
    promise.future.map(identity)(executionContext)
  }

  /** Runs the given actions one by one, waiting for a `delay(0)` timer after each one.
    * If an action throws, e.g. in an assertion, the next ones don't run.
    *
    * If an action sets a `delay(0)` timer, e.g. in `EventStream.fromFuture(delay(0)(1))`,
    * that timer fires before the next action, even on a busy machine. Longer delays
    * don't have this guarantee. To wait for those, call `delay(N)` after `runInOrder`.
    *
    * Don't call `delay` inside an action: this doesn't wait for the `Future` that it
    * returns, so if an assertion fails in there, the test still passes.
    */
  def runInOrder(actions: (() => Unit)*): Future[Unit] = {
    actions.foldLeft(Future.unit) { (previous, action) =>
      previous.flatMap { _ =>
        action()
        delay(0)(())
      }
    }
  }
}
