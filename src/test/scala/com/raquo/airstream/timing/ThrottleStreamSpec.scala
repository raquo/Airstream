package com.raquo.airstream.timing

import com.raquo.airstream.AsyncUnitSpec
import com.raquo.airstream.core.{EventStream, Observer}
import com.raquo.airstream.fixtures.{Effect, TestableOwner}
import org.scalatest.{Assertion, BeforeAndAfter}

import scala.collection.mutable
import scala.concurrent.Future
import scala.scalajs.js

class ThrottleStreamSpec extends AsyncUnitSpec with BeforeAndAfter {

  implicit val owner: TestableOwner = new TestableOwner

  private val effects = mutable.Buffer[Effect[Int]]()

  private var lastEmitAtMs: Double = 0

  private var lastEffectAtMs: Double = 0

  private val obs1 = Observer[Int] { value =>
    lastEffectAtMs = js.Date.now()
    effects += Effect("obs1", value)
  }

  private val intervalMs = 100

  before {
    owner.killSubscriptions()
    effects.clear()
  }

  /** Remembers the time right before each `emit` call, see [[assertThrottledSince]] */
  private def withEmitTime(emit: Int => Unit): Int => Unit = { value =>
    lastEmitAtMs = js.Date.now()
    emit(value)
  }

  /** Emits `firstValue`, `firstValue + 1`, etc. every 10ms, until the throttled stream
    * emits. Checks that it emits only the latest value, and not too early.
    *
    * We don't know which value that will be, because timers can be late.
    *
    * @return the next value to emit
    */
  private def emitUntilThrottled(emit: Int => Unit, firstValue: Int): Future[Int] = {
    val prevEmitAtMs = lastEmitAtMs

    def loop(value: Int): Future[Int] = {
      // Unlike debounce, throttle should not wait for the source to stop emitting.
      // Normally, this takes up to about 12 events. If timers are late, it takes fewer.
      assert(value - firstValue < 20)

      emit(value)
      assert(effects.isEmpty)

      delay(10) {
        effects.toList
      }.flatMap {
        case Nil => loop(value + 1)
        case emitted =>
          assert(emitted == List(Effect("obs1", value)))
          assertThrottledSince(prevEmitAtMs)
          effects.clear()
          Future.successful(value + 1)
      }
    }

    loop(firstValue)
  }

  /** Timers can be late, but not early. The 2ms are because both `Date.now()` and
    * Node.js timers round the current time to whole milliseconds.
    *
    * @param startMs time right before we emitted the event that caused the previous effect.
    *                Don't use the time of that effect: the stream records its own time
    *                before that, and the process can pause in between. Then, the interval
    *                would look too short.
    */
  private def assertThrottledSince(startMs: Double): Assertion = {
    assert(lastEffectAtMs - startMs >= intervalMs - 2)
  }

  it("throttling with leading = true") {
    val (source, emitToSource) = EventStream.withCallback[Int]
    val emit = withEmitTime(emitToSource)
    val throttled = source.throttle(intervalMs, leading = true)

    throttled.addObserver(obs1)

    var firstEventAtMs = 0.0

    for {
      _ <- delay {
        firstEventAtMs = js.Date.now()
        emit(1)
        assert(effects.isEmpty)
      }

      _ <- delay(50) {
        assert(effects.toList == List(Effect("obs1", 1)))
        effects.clear()

        emit(2)
        emit(3)

        assert(effects.isEmpty)
      }

      _ <- delay(intervalMs) {
        assert(effects.toList == List(Effect("obs1", 3)))
        assertThrottledSince(firstEventAtMs)
        effects.clear()
      }

      nextValue1 <- emitUntilThrottled(emit, firstValue = 4)

      nextValue2 <- emitUntilThrottled(emit, firstValue = nextValue1)

      prevEmitAtMs = lastEmitAtMs

      _ = emit(nextValue2)

      _ <- delay(intervalMs) {
        // The last event is emitted even if the source doesn't emit anything after it
        assert(effects.toList == List(Effect("obs1", nextValue2)))
        assertThrottledSince(prevEmitAtMs)
        effects.clear()
      }

      end <- delay(intervalMs) { // a bit extra, to catch any late events
        assert(effects.isEmpty)
      }

    } yield {
      end
    }
  }

  it("throttling with leading = false") {
    val (source, emitToSource) = EventStream.withCallback[Int]
    val emit = withEmitTime(emitToSource)
    val throttled = source.throttle(intervalMs, leading = false)

    throttled.addObserver(obs1)

    // Set this timer before the stream sets its own, so that it always fires first
    val nextEventsEmitted = delay(50) {
      assert(effects.isEmpty)

      emit(2)
      emit(3)

      assert(effects.isEmpty)
    }

    val firstEventAtMs = js.Date.now()
    emit(1)

    for {
      _ <- nextEventsEmitted

      _ <- delay(intervalMs) {
        assert(effects.toList == List(Effect("obs1", 3)))
        assertThrottledSince(firstEventAtMs)
        effects.clear()
      }

      nextValue1 <- emitUntilThrottled(emit, firstValue = 4)

      nextValue2 <- emitUntilThrottled(emit, firstValue = nextValue1)

      prevEmitAtMs = lastEmitAtMs

      _ = emit(nextValue2)

      _ <- delay(intervalMs) {
        // The last event is emitted even if the source doesn't emit anything after it
        assert(effects.toList == List(Effect("obs1", nextValue2)))
        assertThrottledSince(prevEmitAtMs)
        effects.clear()
      }

      end <- delay(intervalMs) { // a bit extra, to catch any late events
        assert(effects.isEmpty)
      }

    } yield {
      end
    }
  }

}
