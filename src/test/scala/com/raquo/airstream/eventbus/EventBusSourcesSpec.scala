package com.raquo.airstream.eventbus

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.EventStream
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.Var

/** User code can add sources to an event bus, or stop the bus itself, while the bus is
  * starting.
  *
  * All tests check the exact sequence of starts, stops and events.
  */
class EventBusSourcesSpec extends UnitSpec with FailOnUnhandledErrors {

  /** Event bus with sources `a`, `b` and `c`. `d` is not added yet. */
  private class Fixture {
    val log = new Log
    val busOwner: TestableOwner = new TestableOwner
    val sourceOwner: TestableOwner = new TestableOwner
    val bus: EventBus[Int] = new EventBus[Int]

    val a = new LoggedStream("a", log)
    val b = new LoggedStream("b", log)
    val c = new LoggedStream("c", log)
    val d = new LoggedStream("d", log)

    def add(source: LoggedStream): Unit = {
      bus.writer.addSource(source.observable)(sourceOwner)
    }

    def observe(name: String = "obs"): Subscription = {
      bus.events.addObserver(log.observer(name))(busOwner)
    }

    def start(): String = {
      observe()
      log.flush()
    }

    def stop(): String = {
      busOwner.killSubscriptions()
      log.flush()
    }

    /** `a` emits 1, `b` emits 2, `c` emits 3, `d` emits 4 */
    def emit(): String = {
      List(a, b, c, d).zipWithIndex.foreach { case (source, ix) => source.emit(ix + 1) }
      log.flush()
    }

    List(a, b, c).foreach(add)
  }

  // The bus finishes starting, and stops right after that.
  it("source's start callback removes the bus' only observer") {
    val f = new Fixture
    import f._
    a.onStart = ix => if (ix == 1) busOwner.killSubscriptions()

    assert(start() == "a-start-1, b-start-1, c-start-1, a-stop-1, b-stop-1, c-stop-1")
    assert(emit() == "-")

    // Starts and stops normally after that, without subscribing to any source twice
    assert(start() == "a-start-2, b-start-2, c-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
    assert(stop() == "a-stop-2, b-stop-2, c-stop-2")
    assert(emit() == "-")
  }

  // At that point, the bus has no observers, but it's still starting. It must still
  // remove its observer from the source.
  it("last source's start callback removes the bus' only observer, and then another source") {
    val f = new Fixture
    import f._
    val subD = bus.writer.addSource(d.observable)(sourceOwner)
    val last = new LoggedStream("last", log)
    add(last)
    last.onStart = ix => {
      if (ix == 1) {
        busOwner.killSubscriptions()
        subD.kill()
        log += "removed"
      }
    }

    assert(start() ==
      "a-start-1, b-start-1, c-start-1, d-start-1, last-start-1, d-stop-1, removed, " +
      "a-stop-1, b-stop-1, c-stop-1, last-stop-1"
    )
    assert(emit() == "-")

    assert(start() == "a-start-2, b-start-2, c-start-2, last-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
    assert(stop() == "a-stop-2, b-stop-2, c-stop-2, last-stop-2")
  }

  // A source that's added at this time is started right away, so before the other
  // sources.

  it("source added while the bus is about to start") {
    val f = new Fixture
    import f._
    val v = Var(0)
    var isAdded = false
    // This `map` callback runs in `onWillStart`
    val mapped = v.signal.map { value =>
      if (!isAdded) {
        isAdded = true
        add(d)
      }
      value
    }
    bus.writer.addSource(mapped.updates)(sourceOwner)

    assert(start() == "d-start-1, a-start-1, b-start-1, c-start-1")
    assert(emit() == "obs: 1, obs: 2, obs: 3, obs: 4")

    v.set(5)
    assert(log.flush() == "obs: 5")

    assert(stop() == "a-stop-1, b-stop-1, c-stop-1, d-stop-1")
    assert(emit() == "-")
  }

  it("source added after the bus' onWillStart, but before its onStart") {
    val f = new Fixture
    import f._
    val v = Var(0)
    var isAdded = false
    val mapped = v.signal.map { value =>
      if (!isAdded) {
        isAdded = true
        add(d)
      }
      value
    }
    // `merge` first calls `onWillStart` on all of its parents, and then starts them
    val sub = EventStream.merge(bus.events, mapped.updates).addObserver(log.observer("obs"))(busOwner)

    assert(log.flush() == "d-start-1, a-start-1, b-start-1, c-start-1")
    assert(emit() == "obs: 1, obs: 2, obs: 3, obs: 4")

    sub.kill()
    assert(log.flush() == "a-stop-1, b-stop-1, c-stop-1, d-stop-1")
    assert(emit() == "-")
  }

  // The source has the bus as its observer already, but it's not started yet. It's
  // started and stopped when it's removed, because that's how it leaves its own parents.
  it("source removed after the bus' onWillStart, but before its onStart") {
    val f = new Fixture
    import f._
    val subD = bus.writer.addSource(d.observable.map(identity))(sourceOwner)
    val other = new LoggedStream("other", log)
    other.onStart = _ => {
      subD.kill()
      log += "removed"
    }
    // `merge` first calls `onWillStart` on all of its parents, and then starts them
    val sub = EventStream.merge(other.observable, bus.events).addObserver(log.observer("obs"))(busOwner)

    assert(log.flush() == "other-start-1, d-start-1, d-stop-1, removed, a-start-1, b-start-1, c-start-1")
    assert(emit() == "obs: 1, obs: 2, obs: 3")

    sub.kill()
    assert(log.flush() == "other-stop-1, a-stop-1, b-stop-1, c-stop-1")
    assert(emit() == "-")
  }

  // Otherwise, `map` would get 1 while it's still handling 0, and the bus would miss it
  it("source updates its own Var in `onWillStart`: it gets the new value after it has started") {
    val f = new Fixture
    import f._
    start()
    val v = Var(0)
    // This `map` callback runs in `onWillStart`
    val mapped = v.signal.map { value =>
      log += s"map-begin: $value"
      if (value == 0) v.set(1)
      log += s"map-end: $value"
      value
    }

    bus.writer.addSource(mapped.updates)(sourceOwner)
    assert(log.flush() == "map-begin: 0, map-end: 0, map-begin: 1, map-end: 1, obs: 1")

    v.set(2)
    assert(log.flush() == "map-begin: 2, map-end: 2, obs: 2")
  }
}
