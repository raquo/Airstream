package com.raquo.airstream.combine

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Signal, Transaction}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.TestableOwner
import com.raquo.airstream.state.Var

import scala.collection.mutable

/** For the big picture, see https://github.com/raquo/Airstream/blob/master/notes/onStart-batching-vs-ordering.md
  *
  * `withCurrentValueOf` emits when the SAMPLING stream emits, and reads the current
  * value of the sampled signal. So, if both emit on start, their order matters. Each
  * event is sent in its own transaction, in the order in which the streams were started,
  * and the sampling stream is started first.
  *
  * "#Batching:" comments say what we got with the logic that we used to have for
  * https://github.com/raquo/Airstream/issues/144 – see StartEventOrderSpec.
  */
class SampleCombineStartOrderSpec extends UnitSpec {

  it("samples the Var update made by an earlier observer") {
    // #Batching: ("x", 0)
    val log = mutable.Buffer[(String, Int)]()
    val owner = new TestableOwner
    val v = Var(0)

    Transaction.onStart.shared {
      EventStream.fromValue(1).foreach(v.set)(owner)
      EventStream.fromValue("x").withCurrentValueOf(v.signal).foreach(log += _)(owner)
    }

    log.toList shouldBe List(("x", 1))
  }

  it("[known limitation] samples the initial value of a signal that updates on start, however it does that") {
    // Ideally, this would sample the updated value, 20. But every event emitted on start
    // has its own transaction, and the sampling stream emits first. This is consistent,
    // and can be avoided – see the next test.
    // #Batching: (10, 20) for the first stream, but still (10, 0) for the other two.
    val sampledStreams = List(
      "one event" -> (() => EventStream.fromValue(20)),
      "two events" -> (() => EventStream.fromSeq(List(20, 21))),
      "flatMapSwitch" -> (() => EventStream.fromValue(20).flatMapSwitch(EventStream.fromValue(_)))
    )
    for ((name, makeStream) <- sampledStreams) {
      withClue(s"[$name] ") {
        val log = mutable.Buffer[(Int, Int)]()
        val owner = new TestableOwner

        EventStream.fromValue(10)
          .withCurrentValueOf(makeStream().startWith(0))
          .foreach(log += _)(owner)

        log.toList shouldBe List((10, 0))
      }
    }
  }

  it("samples the updated value if the sampled signal is started first") {
    val log = mutable.Buffer[(Int, Int)]()
    val owner = new TestableOwner
    val sampled = EventStream.fromValue(20).startWith(0)

    Transaction.onStart.shared {
      sampled.foreach(_ => ())(owner)
      EventStream.fromValue(10).withCurrentValueOf(sampled).foreach(log += _)(owner)
    }

    log.toList shouldBe List((10, 20))
  }

  it("restarted signal.updates samples the value from before the start events") {
    // `signal.updates` catches up with its signal before any new events are sent, even
    // those from streams that were started earlier. So `combined` emits before `foo`.
    // #Batching: "foo: 100", "combined: (5,100)" – but only if `foo` emits
    // just one event
    for (fooEvents <- List(List(100), List(100, 101))) {
      withClue(s"[fooEvents = $fooEvents] ") {
        val log = mutable.Buffer[String]()
        val liveOwner = new TestableOwner
        val owner = new TestableOwner

        val v = Var(0)
        v.signal.foreach(_ => ())(liveOwner)

        // Start and stop `updates`, then update the signal, so that `updates` has
        // a missed value to emit when it's restarted.
        val updates = v.signal.updates
        updates.foreach(_ => ())(owner)
        owner.killSubscriptions()
        v.set(5)

        val foo = EventStream.fromSeq(fooEvents)
        val combined = updates.withCurrentValueOf(foo.startWith(0))

        Transaction.onStart.shared {
          foo.foreach(v => log += s"foo: $v")(owner)
          combined.foreach(v => log += s"combined: $v")(owner)
        }

        log.toList shouldBe "combined: (5,0)" :: fooEvents.map(v => s"foo: $v")
      }
    }
  }

  it("samples the updated value if the sampling stream emits later") {
    val log = mutable.Buffer[(Int, Int)]()
    val owner = new TestableOwner
    val clicks = new EventBus[Int]

    clicks.events
      .withCurrentValueOf(EventStream.fromValue(100).startWith(0))
      .foreach(log += _)(owner)

    log.toList shouldBe Nil

    clicks.emit(1)

    log.toList shouldBe List((1, 100))
  }

  it("[known limitation] signal.toStream samples the initial value of a signal that updates on start") {
    // Similar to "samples the initial value of a signal that updates on start…" above
    // #Batching: (5, 1)
    val log = mutable.Buffer[(Int, Int)]()

    Var(5).signal.toStream
      .withCurrentValueOf(EventStream.fromValue(1).startWith(0))
      .foreach(log += _)(new TestableOwner)

    log.toList shouldBe List((5, 0))
  }

  it("[known limitation] combining signals that update on start emits an intermediate state") {
    // Ideally, this would not emit (1, 0). But each update has its own transaction, as
    // if they came from two unrelated event buses.
    // #Batching: no (1, 0)
    val log = mutable.Buffer[(Int, Int)]()

    EventStream.fromValue(1).startWith(0)
      .combineWith(EventStream.fromValue(2).startWith(0))
      .foreach(log += _)(new TestableOwner)

    log.toList shouldBe List((0, 0), (1, 0), (1, 2))
  }

  it("signals that already have their value on start don't have these problems") {
    val sampled = mutable.Buffer[(Int, Int)]()
    val combined = mutable.Buffer[(Int, Int)]()
    val owner = new TestableOwner

    Transaction.onStart.shared {
      Signal.fromValue(1).withCurrentValueOf(Signal.fromValue(100)).foreach(sampled += _)(owner)
      Signal.fromValue(1).combineWith(Signal.fromValue(2)).foreach(combined += _)(owner)
    }

    sampled.toList shouldBe List((1, 100))
    combined.toList shouldBe List((1, 2))
  }
}
