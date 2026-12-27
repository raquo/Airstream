package com.raquo.airstream.timing

import com.raquo.airstream.AsyncUnitSpec
import com.raquo.airstream.core.{EventStream, Observer}
import com.raquo.airstream.fixtures.{Effect, TestableOwner}
import org.scalajs.dom
import org.scalatest.BeforeAndAfter

import scala.collection.mutable

/** These tests wait for each tick with a `delay` of the same length as the stream's
  * interval, and set it right after the stream sets its own timer. Timers with equal
  * delays fire in the order they were set, so each check runs after the expected tick
  * and before the next one, even on a busy machine.
  *
  * Don't add extra waiting time to these delays, and don't wait between the ticks.
  */
class PeriodicStreamSpec extends AsyncUnitSpec with BeforeAndAfter {

  implicit val owner: TestableOwner = new TestableOwner

  private val effects = mutable.Buffer[Effect[Int]]()

  private val obs1 = Observer[Int](effects += Effect("obs1", _))

  private val done = assert(true)

  after {
    // Streams that keep ticking could change the order of timers in the next tests
    owner.killSubscriptions()
    effects.clear()
  }

  it("resetOnStop=true") {

    val testInterval = 50

    val stream = EventStream.periodic(intervalMs = testInterval, resetOnStop = true)

    val sub1 = stream.addObserver(obs1)

    effects shouldBe mutable.Buffer(Effect("obs1", 0))
    effects.clear()

    for {
      _ <- delay(testInterval) {
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ <- delay(testInterval) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
      }
      _ <- delay(testInterval) {
        effects shouldBe mutable.Buffer(Effect("obs1", 3))
        effects.clear()

        // --

        stream.resetTo(1)
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ <- delay(testInterval) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
      }
      _ = sub1.kill()
      _ <- delay(testInterval + testInterval) {
        effects shouldBe mutable.Buffer()
      }
      sub2 = stream.addObserver(obs1)
      _ = {
        effects shouldBe mutable.Buffer(Effect("obs1", 0))
        effects.clear()
      }
      _ <- delay(testInterval) {
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ = sub2.kill()
    } yield done
  }

  it("resetOnStop=true + drop(1)") {

    val source = EventStream.periodic(intervalMs = 15, resetOnStop = true)
    val stream = source.drop(1, resetOnStop = true)

    val sub1 = stream.addObserver(obs1)

    effects shouldBe mutable.Buffer()

    for {
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 3))
        effects.clear()

        // --

        source.resetTo(1)
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
      }
      _ = sub1.kill()
      _ <- delay(20) {
        effects shouldBe mutable.Buffer()
      }
      _ = stream.addObserver(obs1)
      _ = {
        effects shouldBe mutable.Buffer()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }

    } yield done
  }

  it("resetOnStop=false") {

    val stream = EventStream.periodic(intervalMs = 15, resetOnStop = false)

    val sub1 = stream.addObserver(obs1)

    effects shouldBe mutable.Buffer(Effect("obs1", 0))
    effects.clear()

    for {
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 3))
        effects.clear()

        // --

        stream.resetTo(1)
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
      }
      _ = sub1.kill()
      _ <- delay(20) {
        effects shouldBe mutable.Buffer()
      }
      _ = stream.addObserver(obs1)
      _ = {
        effects shouldBe mutable.Buffer(Effect("obs1", 3))
        effects.clear()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 4))
        effects.clear()
      }

    } yield done
  }

  it("resetOnStop=false + drop(1)") {

    val source = EventStream.periodic(intervalMs = 50, resetOnStop = false)
    val stream = source.drop(1, resetOnStop = true)

    val sub1 = stream.addObserver(obs1)

    effects shouldBe mutable.Buffer()
    effects.clear()

    for {
      _ <- delay(50) {
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ <- delay(50) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
      }
      _ <- delay(50) {
        effects shouldBe mutable.Buffer(Effect("obs1", 3))
        effects.clear()

        // --

        source.resetTo(1)
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ <- delay(50) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
      }
      _ = sub1.kill()
      _ <- delay(55) {
        effects shouldBe mutable.Buffer()
      }
      _ = stream.addObserver(obs1)
      _ = {
        effects shouldBe mutable.Buffer()
      }
      _ <- delay(50) {
        effects shouldBe mutable.Buffer(Effect("obs1", 4))
        effects.clear()
      }

    } yield done
  }

  it("dynamic interval") {

    val stream = new PeriodicStream[Int](
      initial = 0,
      next = index => {
        if (index < 5) {
          val nextIndex = index + 1
          val nextInterval = if (index <= 1) 15 else 30
          Some((nextIndex, nextInterval))
        } else {
          None
        }
      },
      resetOnStop = true
    )

    var resetAtMs = 0.0
    var lastEventAtMs = 0.0

    val timedObs1 = obs1.contramap[Int] { value =>
      lastEventAtMs = dom.window.performance.now()
      value
    }

    val sub1 = stream.addObserver(timedObs1)

    effects shouldBe mutable.Buffer(Effect("obs1", 0))
    effects.clear()

    for {
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
      }
      _ <- delay(30) {
        effects shouldBe mutable.Buffer(Effect("obs1", 3))
        effects.clear()
      }
      _ <- delay(30) {
        effects shouldBe mutable.Buffer(Effect("obs1", 4))
        effects.clear()
      }
      _ <- delay(30) {
        effects shouldBe mutable.Buffer(Effect("obs1", 5))
        effects.clear()
      }
      _ <- delay(30) {
        effects shouldBe mutable.Buffer()
      }
      _ = sub1.kill()
      _ = stream.addObserver(timedObs1)
      _ = {
        effects shouldBe mutable.Buffer(Effect("obs1", 0))
        effects.clear()
      }
      _ <- delay(15) {
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()

        // --

        resetAtMs = dom.window.performance.now()
        stream.resetTo(3)
        effects shouldBe mutable.Buffer(Effect("obs1", 3))
        effects.clear()
      }
      _ <- delay(30) {
        effects shouldBe mutable.Buffer(Effect("obs1", 4))
        effects.clear()

        // Make sure interval is updated. Timers can be late, but not early.
        // The 1ms is because Node.js rounds the current time to whole milliseconds.
        assert(lastEventAtMs - resetAtMs >= 30 - 1)
      }
      _ <- delay(30) {
        effects shouldBe mutable.Buffer(Effect("obs1", 5))
        effects.clear()
      }
      _ <- delay(30) {
        effects shouldBe mutable.Buffer()
      }

    } yield done
  }

}
