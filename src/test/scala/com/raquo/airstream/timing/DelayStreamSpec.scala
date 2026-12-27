package com.raquo.airstream.timing

import com.raquo.airstream.AsyncUnitSpec
import com.raquo.airstream.core.{EventStream, Observer}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{Effect, TestableOwner}
import org.scalatest.BeforeAndAfter

import scala.collection.mutable

class DelayStreamSpec extends AsyncUnitSpec with BeforeAndAfter {

  implicit val owner: TestableOwner = new TestableOwner

  val effects = mutable.Buffer[Effect[Int]]()

  val obs1 = Observer[Int](effects += Effect("obs1", _))

  before {
    owner.killSubscriptions()
    effects.clear()
  }

  it("events are delayed, and purged on stop") {
    val bus = new EventBus[Int]
    val stream = bus.events.delay(30)

    val sub = stream.addObserver(obs1)

    delay {
      effects shouldBe mutable.Buffer()

      // --

      bus.writer.onNext(1)

      effects shouldBe mutable.Buffer()

    }.flatMap[Unit] { _ =>
      delay(30) {
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()

        bus.writer.onNext(2)
        bus.writer.onNext(3)

        assert(effects.isEmpty)
        ()
      }
    }.flatMap[Unit] { _ =>
      delay(30) {
        effects shouldBe mutable.Buffer(Effect("obs1", 2), Effect("obs1", 3))
        effects.clear()

        bus.writer.onNext(4)
        bus.writer.onNext(5)

        sub.kill() // this kills pending events even if we immediately restart

        assert(effects.isEmpty)

        stream.addObserver(obs1)

        bus.writer.onNext(6)
      }
    }.flatMap { _ =>
      delay(40) { // a bit extra margin for the last check just to be sure that we caught any events
        effects shouldBe mutable.Buffer(Effect("obs1", 6))
        effects.clear()
        assert(true)
      }
    }
  }

  it("EventStream.delay(ms, event) evaluates event by-name after the delay, and re-evaluates on restart (#138)") {
    var numEvaluations = 0

    val stream = EventStream.delay(30, {
      numEvaluations += 1
      numEvaluations
    })

    // The event must not be evaluated eagerly, only after the stream is started and the delay elapses.
    numEvaluations shouldBe 0

    // Set this timer before the stream sets its own, so that it always fires first
    val notEvaluatedYet = delay {
      // Still nothing right after starting, the delay hasn't elapsed yet.
      numEvaluations shouldBe 0
      effects shouldBe mutable.Buffer()
    }

    val sub = stream.addObserver(obs1)

    notEvaluatedYet.flatMap[Unit] { _ =>
      delay(40) {
        numEvaluations shouldBe 1
        effects shouldBe mutable.Buffer(Effect("obs1", 1))
        effects.clear()

        // Restart the stream – the by-name event should be evaluated again.
        sub.kill()
        stream.addObserver(obs1)
        ()
      }
    }.flatMap { _ =>
      delay(40) {
        numEvaluations shouldBe 2
        effects shouldBe mutable.Buffer(Effect("obs1", 2))
        effects.clear()
        assert(true)
      }
    }
  }

}
