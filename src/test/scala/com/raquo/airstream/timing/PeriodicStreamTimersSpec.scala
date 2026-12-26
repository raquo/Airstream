package com.raquo.airstream.timing

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observer, Transaction}
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.Var

import scala.collection.mutable
import scala.scalajs.js

/** `PeriodicStream` must never have more than one timer, otherwise it ticks too often.
  *
  * These tests use fake timers, so that they can check when exactly each event is emitted.
  * They must be synchronous, because the fake timers are global.
  */
class PeriodicStreamTimersSpec extends UnitSpec with FailOnUnhandledErrors {

  private class FakeTimers {
    private val pending = mutable.Map[Int, (Int, js.Function0[Any])]() // id -> (time, callback)
    private var lastId = 0
    var now: Int = 0

    def numPending: Int = pending.size

    val setTimeout: js.Function2[js.Function0[Any], Double, Int] = (callback, delayMs) => {
      lastId += 1
      pending.update(lastId, (now + delayMs.toInt, callback))
      lastId
    }

    val clearTimeout: js.Function1[Int, Unit] = id => {
      pending.remove(id)
      ()
    }

    def advance(ms: Int): Unit = {
      val end = now + ms
      def next: Option[(Int, (Int, js.Function0[Any]))] = {
        pending.toList.filter(_._2._1 <= end).sortBy { case (id, (time, _)) => (time, id) }.headOption
      }
      var maybeNext = next
      while (maybeNext.nonEmpty) {
        maybeNext.foreach { case (id, (time, callback)) =>
          pending.remove(id)
          now = time
          callback()
        }
        maybeNext = next
      }
      now = end
    }
  }

  private class Fixture(timers: FakeTimers) {
    implicit val owner: TestableOwner = new TestableOwner

    private val log = mutable.Buffer[(Int, Int)]()

    /** Logs (time, value), and then calls `onEvent` */
    def start(stream: EventStream[Int], onEvent: Int => Unit = _ => ()): Subscription = {
      stream.addObserver(Observer { value =>
        log += ((timers.now, value))
        onEvent(value)
      })
    }

    def flush(): List[(Int, Int)] = {
      val result = log.toList
      log.clear()
      result
    }

    def advance(ms: Int): List[(Int, Int)] = {
      timers.advance(ms)
      flush()
    }

    def numTimers: Int = timers.numPending
  }

  private def withFakeTimers(test: Fixture => Unit): Unit = {
    val global = js.Dynamic.global.globalThis
    val realSetTimeout = global.setTimeout
    val realClearTimeout = global.clearTimeout
    val timers = new FakeTimers
    global.setTimeout = timers.setTimeout
    global.clearTimeout = timers.clearTimeout
    try {
      test(new Fixture(timers))
    } finally {
      global.setTimeout = realSetTimeout
      global.clearTimeout = realClearTimeout
    }
  }

  it("ticks at the interval, and has no timers when stopped") {
    withFakeTimers { f =>
      import f._
      val sub = start(EventStream.periodic(100))
      assert(flush() == List((0, 0)))
      assert(advance(250) == List((100, 1), (200, 2)))
      assert(numTimers == 1)
      sub.kill()
      assert(numTimers == 0)
      assert(advance(500) == Nil)
    }
  }

  it("resetTo twice in one transaction emits the last value once") {
    withFakeTimers { f =>
      import f._
      val stream = EventStream.periodic(100)
      val sub = start(stream)
      assert(advance(150) == List((0, 0), (100, 1)))

      Transaction { _ =>
        stream.resetTo(10)
        stream.resetTo(20)
      }
      assert(flush() == List((150, 20)))
      assert(numTimers == 1)
      assert(advance(250) == List((250, 21), (350, 22)))

      // Same from an observer
      val number = Var(0)
      number.signal.updates.foreach { value =>
        stream.resetTo(value)
        stream.resetTo(value + 5)
      }
      number.set(30)
      assert(flush() == List((400, 35)))
      assert(numTimers == 1)
      assert(advance(200) == List((500, 36), (600, 37)))

      sub.kill()
      assert(numTimers == 0)
      assert(advance(500) == Nil)
    }
  }

  it("resetTo in the transaction that starts the stream") {
    withFakeTimers { f =>
      import f._
      val stream = EventStream.periodic(100)
      Transaction { _ =>
        start(stream)
        stream.resetTo(10)
      }
      assert(flush() == List((0, 10)))
      assert(numTimers == 1)
      assert(advance(200) == List((100, 11), (200, 12)))
    }
  }

  List(false, true).foreach { resetOnStop =>
    it(s"restarted before its first tick (resetOnStop = $resetOnStop)") {
      withFakeTimers { f =>
        import f._
        val stream = EventStream.periodic(100, resetOnStop)
        val sub1 = Transaction.onStart.shared {
          start(stream).kill()
          start(stream)
        }
        assert(flush() == List((0, 0)))
        assert(numTimers == 1)
        assert(advance(200) == List((100, 1), (200, 2)))
        sub1.kill()

        Transaction { _ =>
          start(stream).kill()
          start(stream).kill()
        }
        assert(flush() == Nil)
        assert(numTimers == 0)

        start(stream)
        val next = if (resetOnStop) 0 else 3
        assert(flush() == List((200, next)))
        assert(advance(100) == List((300, next + 1)))
        assert(numTimers == 1)
      }
    }

    it(s"stopped by its own observer, then restarted before the next tick (resetOnStop = $resetOnStop)") {
      withFakeTimers { f =>
        import f._
        val stream = EventStream.periodic(100, resetOnStop)
        lazy val sub: Subscription = start(stream, value => if (value == 1) sub.kill())
        sub
        assert(advance(100) == List((0, 0), (100, 1)))
        assert(numTimers == 0)
        assert(advance(50) == Nil)

        start(stream)
        val next = if (resetOnStop) 0 else 2
        assert(flush() == List((150, next)))
        assert(numTimers == 1)
        assert(advance(200) == List((250, next + 1), (350, next + 2)))
      }
    }
  }

  it("resetTo from its own observer") {
    withFakeTimers { f =>
      import f._
      val stream = EventStream.periodic(100)
      start(stream, value => if (value == 2) stream.resetTo(10))
      assert(advance(200) == List((0, 0), (100, 1), (200, 2), (200, 10)))
      assert(numTimers == 1)
      assert(advance(200) == List((300, 11), (400, 12)))
    }
  }

  it("resetTo from its own observer calls `next` once per emitted value") {
    withFakeTimers { f =>
      import f._
      val nextCalls = mutable.Buffer[Int]()
      val stream = new PeriodicStream[Int](
        initial = 0,
        next = value => {
          nextCalls += value
          Some((value + 1, 100))
        },
        resetOnStop = false
      )
      start(stream, value => if (value == 0) stream.resetTo(10))
      assert(flush() == List((0, 0), (0, 10)))
      assert(nextCalls.toList == List(10))
      assert(advance(100) == List((100, 11)))
      assert(nextCalls.toList == List(10, 11))
      assert(numTimers == 1)
    }
  }

  // Ideally, this would emit 2 when it's restarted, not 1 again. But it's restarted
  // before `next` returns, so we don't know the next value yet, and then we ignore what
  // `next` returns. Restarting the stream from `next` is too unlikely to handle this.
  it("[known limitation] restarted from its own `next` callback, emits the same value again") {
    withFakeTimers { f =>
      import f._
      val nextCalls = mutable.Buffer[Int]()
      var maybeSub: Option[Subscription] = None
      lazy val stream: PeriodicStream[Int] = new PeriodicStream[Int](
        initial = 0,
        next = value => {
          nextCalls += value
          if (nextCalls.toList == List(0, 1)) {
            maybeSub.foreach(_.kill())
            start(stream)
          }
          Some((value + 1, 100))
        },
        resetOnStop = false
      )
      maybeSub = Some(start(stream))
      assert(flush() == List((0, 0)))
      assert(advance(100) == List((100, 1), (100, 1)))
      assert(nextCalls.toList == List(0, 1, 1))
      assert(numTimers == 1)
      assert(advance(200) == List((200, 2), (300, 3)))
      assert(nextCalls.toList == List(0, 1, 1, 2, 3))
      assert(numTimers == 1)
    }
  }

  it("resetTo from its own `next` callback") {
    withFakeTimers { f =>
      import f._
      lazy val stream: PeriodicStream[Int] = new PeriodicStream[Int](
        initial = 0,
        next = value => {
          if (value == 1) stream.resetTo(10)
          Some((value + 1, 100))
        },
        resetOnStop = false
      )
      start(stream)
      assert(advance(100) == List((0, 0), (100, 1), (100, 10)))
      assert(numTimers == 1)
      assert(advance(200) == List((200, 11), (300, 12)))
    }
  }

  it("`next` callback that calls resetTo and then throws: the error is emitted too") {
    withFakeTimers { f =>
      import f._
      val err = ExpectedError("next")
      val errors = mutable.Buffer[Throwable]()
      lazy val stream: PeriodicStream[Int] = new PeriodicStream[Int](
        initial = 0,
        next = value => {
          if (value == 1) {
            stream.resetTo(10)
            throw err
          }
          Some((value + 1, 100))
        },
        resetOnStop = false
      )
      start(stream.recoverIgnoreErrors)
      stream.addObserver(Observer.withRecover[Int](_ => (), { case e => errors += e }))
      assert(advance(100) == List((0, 0), (100, 1), (100, 10)))
      assert(errors.toList == List(err))
      assert(numTimers == 1)
      assert(advance(100) == List((200, 11)))
    }
  }

  it("resetTo while stopped, and after `next` has ended the stream") {
    withFakeTimers { f =>
      import f._
      val stream = new PeriodicStream[Int](
        initial = 0,
        next = value => if (value < 2) Some((value + 1, 100)) else None,
        resetOnStop = false
      )
      stream.resetTo(1)
      assert(numTimers == 0)
      val sub = start(stream)
      assert(advance(300) == List((0, 1), (100, 2)))
      assert(numTimers == 0)

      stream.resetTo(1)
      assert(advance(300) == List((300, 1), (400, 2)))
      assert(numTimers == 0)

      sub.kill()
      start(stream)
      assert(advance(300) == List((600, 0), (700, 1), (800, 2)))
    }
  }
}
