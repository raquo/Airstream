package com.raquo.airstream.flatten

import com.raquo.airstream.{AsyncUnitSpec, Matchers}
import com.raquo.airstream.core.{EventStream, Observer}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{Effect, TestableOwner}
import com.raquo.airstream.ownership.Owner

import scala.annotation.nowarn
import scala.collection.mutable
import scala.concurrent.Future

class EventStreamFlattenSpec extends AsyncUnitSpec with Matchers {

  private val done = assert(true)

  it("sync map-flatten") {

    implicit val owner: Owner = new TestableOwner

    val range = 0 to 3
    val stream = EventStream.fromSeq(range, emitOnce = true)
    val flatStream =
      stream.setDisplayName("SRC-FS")
        .map { v =>
          EventStream.fromSeq(Seq(v * 3), emitOnce = true).setDisplayName(s"INT-FS-$v")
        }.setDisplayName("META")
        .flattenSwitch.setDisplayName("FLAT")

    val effects = mutable.Buffer[Effect[?]]()
    val obs0 = Observer[Int](newValue => effects += Effect("obs0", newValue)).setDisplayName("obs0")
    val subscription0 = flatStream.addObserver(obs0)

    subscription0.kill()
    effects.toList shouldBe range.map(i => Effect("obs0", i * 3))
  }

  it("sync map-flatten without fromSeq") {

    implicit val owner: Owner = new TestableOwner

    val bus = new EventBus[Int]
    val stream = bus.events
    val flatStream =
      stream
        .map { v =>
          EventStream.fromValue(v * 3, emitOnce = true).setDisplayName(s"S-${v}")
        }
        .setDisplayName("MO")
        .flattenSwitch.setDisplayName("FS")

    val effects = mutable.Buffer[Effect[?]]()
    val obs = Observer[Int](v => effects += Effect("obs0", v)).setDisplayName("obs")
    val subscription0 = flatStream.addObserver(obs)

    bus.emit(0)
    bus.emit(1)
    bus.emit(2)

    subscription0.kill()

    effects.toList shouldBe List(
      Effect("obs0", 0 * 3),
      Effect("obs0", 1 * 3),
      Effect("obs0", 2 * 3),
    )
  }

  it("sync three-level map-flatten") {

    implicit val owner: Owner = new TestableOwner

    val range = 0 to 3
    val stream = EventStream.fromSeq(range, emitOnce = true)
    val flatStream =
      stream
        .map { v =>
          EventStream.fromSeq(Seq(v * 3), emitOnce = true).map { vv =>
            EventStream.fromSeq(Seq(vv * 7), emitOnce = true)
          }.flattenSwitch
        }
        .flattenSwitch

    val effects = mutable.Buffer[Effect[?]]()
    val subscription0 = flatStream.foreach(newValue => effects += Effect("obs0", newValue))

    subscription0.kill()
    effects.toList shouldBe range.map(i => Effect("obs0", i * 3 * 7))
  }

  /** Emits the given events one by one, waiting for a `delay(0)` timer after each one.
    *
    * Timers with equal delays fire in the order they were set, and JS runs all pending
    * promise callbacks between them. So, if emitting an event creates a stream from a
    * `delay(0)` future, that stream emits before the next event here, even on a busy
    * machine. Don't use longer delays in such futures.
    */
  private def emitInOrder(events: (EventBus[Int], Int)*): Future[Unit] = {
    events.foldLeft(Future.unit) { case (previous, (bus, value)) =>
      previous.flatMap { _ =>
        bus.emit(value)
        delay(0)(())
      }
    }
  }

  it("async map-flatten") {
    implicit val owner: Owner = new TestableOwner

    val outerBus = new EventBus[Int]
    val innerBus1 = new EventBus[Int]
    val innerBus2 = new EventBus[Int]
    val innerBus3 = new EventBus[Int]
    val innerBuses = Map(1 -> innerBus1, 2 -> innerBus2, 3 -> innerBus3)

    val flatStream =
      outerBus.events
        .map { v =>
          innerBuses(v).events.map(_ * v)
        }
        .flattenSwitch

    val effects = mutable.Buffer[Effect[?]]()
    val subscription0 = flatStream.foreach(newValue => effects += Effect("obs0", newValue))

    emitInOrder(
      outerBus -> 1,
      innerBus1 -> 1,
      innerBus1 -> 2,
      // --
      outerBus -> 2,
      innerBus2 -> 1,
      innerBus2 -> 2,
      // --
      outerBus -> 3,
      innerBus3 -> 1,
      innerBus3 -> 2,
    ).flatMap { _ =>
      // Wait a bit to make sure that no unexpected events arrive late
      delay(20) {
        subscription0.kill()
        effects.toList shouldBe List(
          Effect("obs0", 1 * 1),
          Effect("obs0", 1 * 2),
          Effect("obs0", 2 * 1),
          Effect("obs0", 2 * 2),
          Effect("obs0", 3 * 1),
          Effect("obs0", 3 * 2),
        )
      }
    }
  }

  it("three-level from-future map-flatten") {
    implicit val owner: Owner = new TestableOwner

    val outerBus = new EventBus[Int]
    val innerBus1 = new EventBus[Int]
    val innerBus2 = new EventBus[Int]
    val innerBus3 = new EventBus[Int]
    val innerBuses = Map(1 -> innerBus1, 2 -> innerBus2, 3 -> innerBus3)

    val flatStream =
      outerBus.events
        .map { v =>
          innerBuses(v).events.map(_ * v).map { vv =>
            EventStream.fromFuture(delay(0)(vv * 7))
          }.flattenSwitch
        }
        .flattenSwitch

    val effects = mutable.Buffer[Effect[?]]()
    val subscription0 = flatStream.foreach(newValue => effects += Effect("obs0", newValue))

    emitInOrder(
      outerBus -> 1,
      innerBus1 -> 1,
      innerBus1 -> 2,
      // --
      outerBus -> 2,
      innerBus2 -> 1,
      innerBus2 -> 2,
      // --
      outerBus -> 3,
      innerBus3 -> 1,
      innerBus3 -> 2,
    ).flatMap { _ =>
      // Wait a bit to make sure that no unexpected events arrive late
      delay(20) {
        subscription0.kill()
        effects.toList shouldBe List(
          Effect("obs0", 1 * 1 * 7),
          Effect("obs0", 1 * 2 * 7),
          Effect("obs0", 2 * 1 * 7),
          Effect("obs0", 2 * 2 * 7),
          Effect("obs0", 3 * 1 * 7),
          Effect("obs0", 3 * 2 * 7),
        )
      }
    }
  }

  it("sync flatMapSwitch") {

    implicit val owner: Owner = new TestableOwner

    val range = 0 to 3
    val stream = EventStream.fromSeq(range, emitOnce = true)
    val flatStream =
      stream
        .flatMapSwitch { v =>
          EventStream.fromSeq(Seq(v * 3), emitOnce = true)
        }

    val effects = mutable.Buffer[Effect[?]]()
    val subscription0 = flatStream.foreach(newValue => effects += Effect("obs0", newValue))

    subscription0.kill()
    effects.toList shouldBe range.map(i => Effect("obs0", i * 3))
  }

  it("sync three-level flatMapSwitch") {

    implicit val owner: Owner = new TestableOwner

    val range = 0 to 3
    val stream = EventStream.fromSeq(range, emitOnce = true)
    val flatStream =
      stream
        .flatMapSwitch { v =>
          EventStream.fromSeq(Seq(v * 3), emitOnce = true).flatMapSwitch { vv =>
            EventStream.fromSeq(Seq(vv * 7), emitOnce = true)
          }
        }

    val effects = mutable.Buffer[Effect[?]]()
    val subscription0 = flatStream.foreach(newValue => effects += Effect("obs0", newValue))

    subscription0.kill()
    effects.toList shouldBe range.map(i => Effect("obs0", i * 3 * 7))
  }

  it("async flatMapSwitch") {
    implicit val owner: Owner = new TestableOwner

    val outerBus = new EventBus[Int]
    val innerBus1 = new EventBus[Int]
    val innerBus2 = new EventBus[Int]
    val innerBus3 = new EventBus[Int]
    val innerBuses = Map(1 -> innerBus1, 2 -> innerBus2, 3 -> innerBus3)

    val flatStream =
      outerBus.events
        .flatMapSwitch { v =>
          innerBuses(v).events.map(_ * v)
        }

    val effects = mutable.Buffer[Effect[?]]()
    val subscription0 = flatStream.foreach(newValue => effects += Effect("obs0", newValue))

    emitInOrder(
      outerBus -> 1,
      innerBus1 -> 1,
      innerBus1 -> 2,
      // --
      outerBus -> 2,
      innerBus2 -> 1,
      innerBus2 -> 2,
      // --
      outerBus -> 3,
      innerBus3 -> 1,
      innerBus3 -> 2,
    ).flatMap { _ =>
      // Wait a bit to make sure that no unexpected events arrive late
      delay(20) {
        subscription0.kill()
        effects.toList shouldBe List(
          Effect("obs0", 1 * 1),
          Effect("obs0", 1 * 2),
          Effect("obs0", 2 * 1),
          Effect("obs0", 2 * 2),
          Effect("obs0", 3 * 1),
          Effect("obs0", 3 * 2),
        )
      }
    }
  }

  it("three-level from-future flatMapSwitch") {
    implicit val owner: Owner = new TestableOwner

    val outerBus = new EventBus[Int]
    val innerBus1 = new EventBus[Int]
    val innerBus2 = new EventBus[Int]
    val innerBus3 = new EventBus[Int]
    val innerBuses = Map(1 -> innerBus1, 2 -> innerBus2, 3 -> innerBus3)

    val flatStream =
      outerBus.events
        .flatMapSwitch { v =>
          innerBuses(v).events.map(_ * v).flatMapSwitch { vv =>
            EventStream.fromFuture(delay(0)(vv * 7))
          }
        }

    val effects = mutable.Buffer[Effect[?]]()
    val subscription0 = flatStream.foreach(newValue => effects += Effect("obs0", newValue))

    emitInOrder(
      outerBus -> 1,
      innerBus1 -> 1,
      innerBus1 -> 2,
      // --
      outerBus -> 2,
      innerBus2 -> 1,
      innerBus2 -> 2,
      // --
      outerBus -> 3,
      innerBus3 -> 1,
      innerBus3 -> 2,
    ).flatMap { _ =>
      // Wait a bit to make sure that no unexpected events arrive late
      delay(20) {
        subscription0.kill()
        effects.toList shouldBe List(
          Effect("obs0", 1 * 1 * 7),
          Effect("obs0", 1 * 2 * 7),
          Effect("obs0", 2 * 1 * 7),
          Effect("obs0", 2 * 2 * 7),
          Effect("obs0", 3 * 1 * 7),
          Effect("obs0", 3 * 2 * 7),
        )
      }
    }
  }

  it("legacy flatMap and flatten methods") {

    val bus = new EventBus[Int]

    assertTypeError("bus.events.flatMap(_ => EventStream.fromValue(1))")

    @nowarn("cat=deprecation")
    def flatMapCompileCheck() = {
      import com.raquo.airstream.flatten.FlattenStrategy.allowFlatMap
      bus.events.flatMap(_ => EventStream.fromValue(1))
    }

    // --

    assertTypeError("bus.events.map(_ => EventStream.fromValue(1)).flatten")

    @nowarn("cat=deprecation")
    def flattenCompileCheck() = {
      import com.raquo.airstream.flatten.FlattenStrategy.allowFlatten
      bus.events.map(_ => EventStream.fromValue(1)).flatten
    }

    done
  }
}
