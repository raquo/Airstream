package com.raquo.airstream.eventbus

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, WritableStream}
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, LoggedSignal, LoggedStream, TestableOneTimeOwner, TestableOwner}
import com.raquo.airstream.ownership.{DynamicOwner, DynamicSubscription, Owner, Subscription}
import com.raquo.airstream.state.Var

import scala.collection.mutable

/** User code can add and remove sources of an event bus, or start and stop the bus itself,
  * while the bus is starting or stopping its sources.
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

    private val subs: mutable.Map[LoggedStream, Subscription] = mutable.Map()

    def add(source: LoggedStream): Unit = {
      subs(source) = bus.writer.addSource(source.observable)(sourceOwner)
    }

    def remove(source: LoggedStream): Unit = subs(source).kill()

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

  /** Never emits. Runs the callback in its `onWillStart`. */
  private def onWillStartHook(callback: => Unit): EventStream[Int] = {
    // This `map` callback runs in `onWillStart`
    Var(0).signal.map { value =>
      callback
      value
    }.updates
  }

  /** Tests the change both in the start callback and in the stop callback of `source`.
    *
    * `onStart` and `onStop` are what we expect to be logged in each of these cases, at
    * every step: start, emit, stop, emit, and then the same again.
    *
    * @param change Changes the sources. Called once, from the callback of `source`.
    */
  private def testChange(
    name: String,
    source: Fixture => LoggedStream,
    change: Fixture => Unit
  )(
    onStart: List[String],
    onStop: List[String]
  ): Unit = {
    for (isOnStart <- List(true, false)) {
      it(s"$name, in its ${if (isOnStart) "start" else "stop"} callback") {
        val f = new Fixture
        var isDone = false
        val callback: Int => Unit = _ => {
          if (!isDone) {
            isDone = true
            change(f)
          }
        }
        if (isOnStart) {
          source(f).onStart = callback
        } else {
          source(f).onStop = callback
        }
        val actual = List(
          f.start(), f.emit(), f.stop(), f.emit(),
          f.start(), f.emit(), f.stop(), f.emit()
        )
        assert(actual == (if (isOnStart) onStart else onStop))
      }
    }
  }

  testChange("source removes itself", _.a, f => f.remove(f.a))(
    onStart = List(
      "a-start-1, a-stop-1, b-start-1, c-start-1", "obs: 2, obs: 3", "b-stop-1, c-stop-1", "-",
      "b-start-2, c-start-2", "obs: 2, obs: 3", "b-stop-2, c-stop-2", "-"
    ),
    onStop = List(
      "a-start-1, b-start-1, c-start-1", "obs: 1, obs: 2, obs: 3", "a-stop-1, b-stop-1, c-stop-1", "-",
      "b-start-2, c-start-2", "obs: 2, obs: 3", "b-stop-2, c-stop-2", "-"
    )
  )

  // On start, `b` is started and then stopped right away, because `onWillStart` was
  // already called on it.
  testChange("source removes the next one", _.a, f => f.remove(f.b))(
    onStart = List(
      "a-start-1, b-start-1, b-stop-1, c-start-1", "obs: 1, obs: 3", "a-stop-1, c-stop-1", "-",
      "a-start-2, c-start-2", "obs: 1, obs: 3", "a-stop-2, c-stop-2", "-"
    ),
    onStop = List(
      "a-start-1, b-start-1, c-start-1", "obs: 1, obs: 2, obs: 3", "a-stop-1, b-stop-1, c-stop-1", "-",
      "a-start-2, c-start-2", "obs: 1, obs: 3", "a-stop-2, c-stop-2", "-"
    )
  )

  testChange("source removes the previous one", _.b, f => f.remove(f.a))(
    onStart = List(
      "a-start-1, b-start-1, a-stop-1, c-start-1", "obs: 2, obs: 3", "b-stop-1, c-stop-1", "-",
      "b-start-2, c-start-2", "obs: 2, obs: 3", "b-stop-2, c-stop-2", "-"
    ),
    onStop = List(
      "a-start-1, b-start-1, c-start-1", "obs: 1, obs: 2, obs: 3", "a-stop-1, b-stop-1, c-stop-1", "-",
      "b-start-2, c-start-2", "obs: 2, obs: 3", "b-stop-2, c-stop-2", "-"
    )
  )

  // On start, `a` only stops after its start callback is done, so after the others.
  testChange("source removes all sources", _.a, _.sourceOwner.killSubscriptions())(
    onStart = List(
      "a-start-1, b-start-1, b-stop-1, c-start-1, c-stop-1, a-stop-1", "-", "-", "-",
      "-", "-", "-", "-"
    ),
    onStop = List(
      "a-start-1, b-start-1, c-start-1", "obs: 1, obs: 2, obs: 3", "a-stop-1, b-stop-1, c-stop-1", "-",
      "-", "-", "-", "-"
    )
  )

  testChange("source adds another one", _.a, f => f.add(f.d))(
    onStart = List(
      "a-start-1, d-start-1, b-start-1, c-start-1", "obs: 1, obs: 2, obs: 3, obs: 4",
      "a-stop-1, b-stop-1, c-stop-1, d-stop-1", "-",
      "a-start-2, b-start-2, c-start-2, d-start-2", "obs: 1, obs: 2, obs: 3, obs: 4",
      "a-stop-2, b-stop-2, c-stop-2, d-stop-2", "-"
    ),
    onStop = List(
      "a-start-1, b-start-1, c-start-1", "obs: 1, obs: 2, obs: 3", "a-stop-1, b-stop-1, c-stop-1", "-",
      "a-start-2, b-start-2, c-start-2, d-start-1", "obs: 1, obs: 2, obs: 3, obs: 4",
      "a-stop-2, b-stop-2, c-stop-2, d-stop-1", "-"
    )
  )

  // On start, `a` only stops after its start callback is done, so after `d` starts.
  testChange("source replaces itself", _.a, f => { f.remove(f.a); f.add(f.d) })(
    onStart = List(
      "a-start-1, d-start-1, a-stop-1, b-start-1, c-start-1", "obs: 2, obs: 3, obs: 4",
      "b-stop-1, c-stop-1, d-stop-1", "-",
      "b-start-2, c-start-2, d-start-2", "obs: 2, obs: 3, obs: 4", "b-stop-2, c-stop-2, d-stop-2", "-"
    ),
    onStop = List(
      "a-start-1, b-start-1, c-start-1", "obs: 1, obs: 2, obs: 3", "a-stop-1, b-stop-1, c-stop-1", "-",
      "b-start-2, c-start-2, d-start-1", "obs: 2, obs: 3, obs: 4", "b-stop-2, c-stop-2, d-stop-1", "-"
    )
  )

  // -- Same owner

  it("source kills its own DynamicSubscription in its start callback, bus is observed by the same DynamicOwner") {
    val log = new Log
    val bus = new EventBus[Int]
    val owner = new DynamicOwner(() => fail("Accessed after killed"))
    val a = new LoggedStream("a", log)
    val b = new LoggedStream("b", log)
    // The bus is observed last, so that it starts with both sources
    val subA = DynamicSubscription.subscribeBus(owner, a.observable, bus.writer)
    DynamicSubscription.subscribeBus(owner, b.observable, bus.writer)
    DynamicSubscription.subscribeObserver(owner, bus.events, log.observer[Int]("obs"))
    a.onStart = _ => subA.kill()

    def emit(): String = {
      a.emit(1)
      b.emit(2)
      log.flush()
    }

    owner.activate()
    assert(log.flush() == "a-start-1, a-stop-1, b-start-1")
    assert(emit() == "obs: 2")

    owner.deactivate()
    assert(log.flush() == "b-stop-1")
    assert(emit() == "-")

    owner.activate()
    assert(log.flush() == "b-start-2")
    assert(emit() == "obs: 2")

    owner.deactivate()
    assert(log.flush() == "b-stop-2")
    assert(emit() == "-")
  }

  it("source kills its own DynamicSubscription in its stop callback, bus is observed by the same DynamicOwner") {
    val log = new Log
    val bus = new EventBus[Int]
    val owner = new DynamicOwner(() => fail("Accessed after killed"))
    val a = new LoggedStream("a", log)
    val b = new LoggedStream("b", log)
    // The bus is observed first, so that it stops while it still has both sources
    DynamicSubscription.subscribeObserver(owner, bus.events, log.observer[Int]("obs"))
    val subA = DynamicSubscription.subscribeBus(owner, a.observable, bus.writer)
    DynamicSubscription.subscribeBus(owner, b.observable, bus.writer)
    a.onStop = _ => subA.kill()

    def emit(): String = {
      a.emit(1)
      b.emit(2)
      log.flush()
    }

    owner.activate()
    assert(log.flush() == "a-start-1, b-start-1")
    assert(emit() == "obs: 1, obs: 2")

    owner.deactivate()
    assert(log.flush() == "a-stop-1, b-stop-1")
    assert(emit() == "-")

    owner.activate()
    assert(log.flush() == "b-start-2")
    assert(emit() == "obs: 2")

    owner.deactivate()
    assert(log.flush() == "b-stop-2")
    assert(emit() == "-")
  }

  // -- Starting and stopping the bus

  it("source's stop callback starts the bus again") {
    val f = new Fixture
    import f._
    a.onStop = ix => if (ix == 1) observe("obs2")

    val sub1 = observe("obs1")
    assert(log.flush() == "a-start-1, b-start-1, c-start-1")

    // `b` and `c` were not stopped yet, so they just keep running
    sub1.kill()
    assert(log.flush() == "a-stop-1, a-start-2")
    assert(emit() == "obs2: 1, obs2: 2, obs2: 3")

    assert(stop() == "a-stop-2, b-stop-1, c-stop-1")
    assert(emit() == "-")

    assert(start() == "a-start-3, b-start-2, c-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
    assert(stop() == "a-stop-3, b-stop-2, c-stop-2")
  }

  it("source's stop callback replaces the source, and starts the bus again") {
    val f = new Fixture
    import f._
    b.onStop = ix => if (ix == 1) {
      remove(b)
      add(d)
      observe("obs2")
    }

    val sub1 = observe("obs1")
    assert(log.flush() == "a-start-1, b-start-1, c-start-1")

    sub1.kill()
    assert(log.flush() == "a-stop-1, b-stop-1, a-start-2, d-start-1")
    assert(emit() == "obs2: 1, obs2: 3, obs2: 4")

    assert(stop() == "a-stop-2, c-stop-1, d-stop-1")
    assert(emit() == "-")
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

  // -- onWillStart

  // A source that's added at this time is started in the bus' `onStart`, like the others.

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

    assert(start() == "a-start-1, b-start-1, c-start-1, d-start-1")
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

    assert(log.flush() == "a-start-1, b-start-1, c-start-1, d-start-1")
    assert(emit() == "obs: 1, obs: 2, obs: 3, obs: 4")

    sub.kill()
    assert(log.flush() == "a-stop-1, b-stop-1, c-stop-1, d-stop-1")
    assert(emit() == "-")
  }

  // `merge` isn't observing `other` yet when `d` is added. If we started `d` right away,
  // its start callback would make `other` restart needlessly.
  it("source added while the bus is starting doesn't start until all observables are ready") {
    val f = new Fixture
    import f._
    val other = new LoggedStream("other", log)
    val otherSub = other.observable.addObserver(log.observer("other-obs"))(sourceOwner)
    assert(log.flush() == "other-start-1")

    d.onStart = ix => if (ix == 1) otherSub.kill()
    var isAdded = false
    val hook = onWillStartHook {
      if (!isAdded) {
        isAdded = true
        add(d)
      }
    }
    val sub = EventStream.merge(bus.events, hook, other.observable)
      .addObserver(log.observer("obs"))(busOwner)

    assert(log.flush() == "a-start-1, b-start-1, c-start-1, d-start-1")
    other.emit(5)
    assert(log.flush() == "obs: 5")
    assert(emit() == "obs: 1, obs: 2, obs: 3, obs: 4")

    sub.kill()
    assert(log.flush() == "a-stop-1, b-stop-1, c-stop-1, d-stop-1, other-stop-1")
  }

  // Ideally, `other` would keep running, like in the test above. But when we remove `d`,
  // it has to start and stop right away, and `merge` isn't observing `other` yet then.
  it("[known limitation] source removed while the bus is starting makes another stream restart") {
    val f = new Fixture
    import f._
    val other = new LoggedStream("other", log)
    val otherSub = other.observable.addObserver(log.observer("other-obs"))(sourceOwner)
    // This way, `d` already has the bus as its observer when it's removed
    val subD = bus.writer.addSource(d.observable)(sourceOwner)
    assert(log.flush() == "other-start-1")

    d.onStart = ix => if (ix == 1) otherSub.kill()
    var isRemoved = false
    val hook = onWillStartHook {
      if (!isRemoved) {
        isRemoved = true
        subD.kill()
      }
    }
    val sub = EventStream.merge(bus.events, hook, other.observable)
      .addObserver(log.observer("obs"))(busOwner)

    assert(log.flush() ==
      "d-start-1, other-stop-1, d-stop-1, a-start-1, b-start-1, c-start-1, other-start-2"
    )
    other.emit(5)
    assert(log.flush() == "obs: 5")
    assert(emit() == "obs: 1, obs: 2, obs: 3")

    sub.kill()
    assert(log.flush() == "a-stop-1, b-stop-1, c-stop-1, other-stop-2")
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

  it("source removed after its onWillStart is up to date when it's used later") {
    val f = new Fixture
    import f._
    val v = Var(1)
    val switched = v.signal.flatMapSwitch(value => d.observable.map(_ * value))
    val sub = bus.writer.addSource(switched)(sourceOwner)
    a.onStart = ix => if (ix == 1) sub.kill()

    assert(start() == "a-start-1, d-start-1, d-stop-1, b-start-1, c-start-1")
    v.set(10)
    assert(emit() == "obs: 1, obs: 2, obs: 3")

    switched.addObserver(log.observer("switched"))(busOwner)
    assert(log.flush() == "d-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3, switched: 40")
  }

  it("source removed by another source's onWillStart is up to date when it's used later") {
    val f = new Fixture
    import f._
    val v = Var(1)
    val switched = v.signal.flatMapSwitch(value => d.observable.map(_ * value))
    val sub = bus.writer.addSource(switched)(sourceOwner)
    var isRemoved = false
    val remover = Var(0).signal.map { value =>
      if (!isRemoved) {
        isRemoved = true
        sub.kill()
      }
      value
    }
    bus.writer.addSource(remover.updates)(sourceOwner)

    assert(start() == "d-start-1, d-stop-1, a-start-1, b-start-1, c-start-1")
    v.set(10)
    assert(emit() == "obs: 1, obs: 2, obs: 3")

    switched.addObserver(log.observer("switched"))(busOwner)
    assert(log.flush() == "d-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3, switched: 40")
  }

  // The hook runs in the source's own onWillStart, before the bus' observer is added to it
  it("source removes itself in its own onWillStart") {
    val f = new Fixture
    import f._
    val subs = mutable.Buffer[Subscription]()
    var isRemoved = false
    val source = EventStream.merge(
      d.observable,
      onWillStartHook {
        if (!isRemoved) {
          isRemoved = true
          subs.foreach(_.kill())
        }
      }
    )
    subs += bus.writer.addSource(source)(sourceOwner)

    assert(start() == "d-start-1, d-stop-1, a-start-1, b-start-1, c-start-1")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
    assert(stop() == "a-stop-1, b-stop-1, c-stop-1")
    assert(emit() == "-")
  }

  it("source removes itself in its own onWillStart, when it's added to a running bus") {
    val f = new Fixture
    import f._
    start()
    val owner = new TestableOwner
    val source = EventStream.merge(d.observable, onWillStartHook(owner.killSubscriptions()))
    val sub = bus.writer.addSource(source)(owner)

    assert(log.flush() == "d-start-1, d-stop-1")
    assert(sub.isKilled)
    assert(emit() == "obs: 1, obs: 2, obs: 3")
    assert(stop() == "a-stop-1, b-stop-1, c-stop-1")
  }

  // The bus stops before its observer is added to the new source
  it("new source's onWillStart removes the only observer of a running bus") {
    val f = new Fixture
    import f._
    start()
    var isDone = false
    val source = EventStream.merge(
      d.observable,
      onWillStartHook {
        if (!isDone) {
          isDone = true
          busOwner.killSubscriptions()
        }
      }
    )
    val sub = bus.writer.addSource(source)(sourceOwner)

    assert(log.flush() == "a-stop-1, b-stop-1, c-stop-1, d-start-1, d-stop-1")
    assert(emit() == "-")

    assert(start() == "a-start-2, b-start-2, c-start-2, d-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3, obs: 4")

    sub.kill()
    assert(log.flush() == "d-stop-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
    assert(stop() == "a-stop-2, b-stop-2, c-stop-2")
  }

  // When the bus starts again, it adds its observer to the new source. It must not add
  // another one after that.
  it("new source's onWillStart restarts a running bus") {
    val f = new Fixture
    import f._
    start()
    var isDone = false
    val source = EventStream.merge(
      d.observable,
      onWillStartHook {
        if (!isDone) {
          isDone = true
          busOwner.killSubscriptions()
          observe("obs2")
        }
      }
    )
    val sub = bus.writer.addSource(source)(sourceOwner)

    assert(log.flush() ==
      "a-stop-1, b-stop-1, c-stop-1, a-start-2, b-start-2, c-start-2, d-start-1"
    )
    assert(emit() == "obs2: 1, obs2: 2, obs2: 3, obs2: 4")

    assert(stop() == "a-stop-2, b-stop-2, c-stop-2, d-stop-1")
    assert(emit() == "-")

    assert(start() == "a-start-3, b-start-3, c-start-3, d-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3, obs: 4")

    sub.kill()
    assert(log.flush() == "d-stop-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
  }

  // The bus hasn't got to `d` yet, so there is no need to start it
  it("source removes another one in onWillStart, before that one's turn") {
    val f = new Fixture
    import f._
    val subs = mutable.Buffer[Subscription]()
    bus.writer.addSource(onWillStartHook(if (!subs.head.isKilled) subs.head.kill()))(sourceOwner)
    subs += bus.writer.addSource(d.observable)(sourceOwner)

    assert(start() == "a-start-1, b-start-1, c-start-1")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
    assert(stop() == "a-stop-1, b-stop-1, c-stop-1")
    assert(emit() == "-")
  }

  // When a source is removed, the next one must not be skipped. It's already observing its
  // own parents then, so it would leak them.
  it("source removes itself in its start callback, next source is a signal's updates") {
    val f = new Fixture
    import f._
    val signalSource = new LoggedSignal("signal", log)
    remove(b)
    remove(c)
    bus.writer.addSource(signalSource.observable.map(_ * 10).updates)(sourceOwner)
    a.onStart = _ => remove(a)

    assert(start() == "a-start-1, a-stop-1, signal-start-1")
    signalSource.emit(1)
    assert(log.flush() == "obs: 10")

    assert(stop() == "signal-stop-1")

    // The bus and its source are not observing it anymore
    val sub = signalSource.observable.addObserver(log.observer("signal-obs"))(busOwner)
    assert(log.flush() == "signal-obs: 1, signal-start-2")
    sub.kill()
    assert(log.flush() == "signal-stop-2")
  }

  // -- Owners

  it("addSource with a dead owner doesn't start the source, and doesn't remove the others") {
    val f = new Fixture
    import f._
    start()
    val deadOwner = new TestableOneTimeOwner(() => throw ExpectedError("dead owner"))
    deadOwner.killSubscriptions()

    assert(intercept[ExpectedError](bus.writer.addSource(d.observable)(deadOwner)).getMessage == "dead owner")
    assert(log.flush() == "-")

    // Same stream as one of the existing sources
    assert(intercept[ExpectedError](bus.writer.addSource(a.observable)(deadOwner)).getMessage == "dead owner")
    assert(log.flush() == "-")

    assert(emit() == "obs: 1, obs: 2, obs: 3")
    assert(stop() == "a-stop-1, b-stop-1, c-stop-1")
    assert(start() == "a-start-2, b-start-2, c-start-2")
  }

  it("addSource whose onWillStart throws doesn't leave the source or the subscription behind") {
    val f = new Fixture
    import f._
    start()
    val owner = new TestableOwner
    val events = log // `log` is also a method of observables
    val throwing = new WritableStream[Int] {
      override protected val topoRank: Int = 1

      override protected def onWillStart(): Unit = {
        events += "will-start"
        throw ExpectedError("onWillStart")
      }

      override protected def onStop(): Unit = events += "throwing-stop"
    }

    assert(intercept[ExpectedError](bus.writer.addSource(throwing)(owner)).getMessage == "onWillStart")
    assert(owner.numSubscriptions == 0)
    assert(log.flush() == "will-start, throwing-stop")
    assert(emit() == "obs: 1, obs: 2, obs: 3")

    assert(stop() == "a-stop-1, b-stop-1, c-stop-1")
    assert(start() == "a-start-2, b-start-2, c-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
  }

  // The subscription's cleanup has already run then, so nothing would ever remove the
  // source if we added it after that.
  it("addSource whose owner kills the subscription right away doesn't add the source") {
    val f = new Fixture
    import f._
    start()
    val owner = new Owner {
      override protected def onOwned(subscription: Subscription): Unit = subscription.kill()
    }

    assert(bus.writer.addSource(d.observable)(owner).isKilled)
    assert(owner.numSubscriptions == 0)
    assert(log.flush() == "-")

    // Same stream as one of the existing sources
    assert(bus.writer.addSource(a.observable)(owner).isKilled)
    assert(owner.numSubscriptions == 0)
    assert(log.flush() == "-")

    assert(emit() == "obs: 1, obs: 2, obs: 3")
    assert(stop() == "a-stop-1, b-stop-1, c-stop-1")
    assert(start() == "a-start-2, b-start-2, c-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
  }

  // The subscription is already killed when we get the error. If we killed it again, that
  // would be reported as an unhandled error, and `FailOnUnhandledErrors` would catch it.
  it("addSource whose onWillStart kills the owner and then throws only reports that error") {
    val f = new Fixture
    import f._
    start()
    val owner = new TestableOwner
    val events = log // `log` is also a method of observables
    val throwing = new WritableStream[Int] {
      override protected val topoRank: Int = 1

      override protected def onWillStart(): Unit = {
        events += "will-start"
        owner.killSubscriptions()
        throw ExpectedError("onWillStart")
      }

      override protected def onStop(): Unit = events += "throwing-stop"
    }

    assert(intercept[ExpectedError](bus.writer.addSource(throwing)(owner)).getMessage == "onWillStart")
    assert(owner.numSubscriptions == 0)
    assert(log.flush() == "will-start, throwing-stop")
    assert(emit() == "obs: 1, obs: 2, obs: 3")

    assert(stop() == "a-stop-1, b-stop-1, c-stop-1")
    assert(start() == "a-start-2, b-start-2, c-start-2")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
  }

  // -- Changes while a source is emitting

  // Ideally, the bus would not emit 1, because `a` is already removed by then. But while
  // an observable is emitting, removing its observers is delayed until it's done.
  it("[known limitation] source removed while its stream is emitting, bus still emits that event") {
    val f = new Fixture
    import f._
    // This observer gets the event before the bus does
    a.observable.foreach(value => if (value == 1) remove(a))(new TestableOwner)
    start()

    a.emit(1)
    assert(log.flush() == "obs: 1")

    // Only that one event is affected
    a.emit(2)
    assert(log.flush() == "-")
    assert(stop() == "b-stop-1, c-stop-1")
  }

  // Ideally, the bus would emit 1 only once. But removing the old source is delayed, like
  // in the test above, and the new source gets the event too, because it's added before
  // its stream is done emitting.
  it("[known limitation] source replaced while its stream is emitting, bus emits that event twice") {
    val f = new Fixture
    import f._
    var isReplaced = false
    // This observer gets the event before the bus does
    a.observable.foreach { _ =>
      if (!isReplaced) {
        isReplaced = true
        remove(a)
        add(a)
      }
    }(new TestableOwner)
    start()

    a.emit(1)
    assert(log.flush() == "obs: 1, obs: 1")

    // Only that one event is affected
    a.emit(2)
    assert(log.flush() == "obs: 2")
    assert(stop() == "b-stop-1, c-stop-1")
  }

  // Ideally, `obs2` would get 1 only once. But the bus gets it from `a` twice, before and
  // after it's restarted. It emits each one in a new transaction, and the first one
  // doesn't know that the bus was restarted since then.
  // #TODO[Bug] Only emit the events that we got since we were last started.
  it("[known bug] bus restarted after it got an event, but before it emitted it, emits it twice") {
    val f = new Fixture
    import f._
    val sub1 = observe("obs1")
    var isRestarted = false
    // This observer gets the event after the bus does
    a.observable.map { value =>
      if (!isRestarted) {
        isRestarted = true
        sub1.kill()
        observe("obs2")
      }
      value
    }.foreach(_ => ())(new TestableOwner)
    log.flush()

    a.emit(1)
    assert(log.flush() == "b-stop-1, c-stop-1, b-start-2, c-start-2, obs2: 1, obs2: 1")

    // Only that one event is affected
    a.emit(2)
    assert(log.flush() == "obs2: 2")
    assert(stop() == "b-stop-2, c-stop-2")
  }

  // Ideally, the bus would emit 1, 2, 3, like `a` does. But it emits every event in a new
  // transaction. When it gets 2, the transaction in which `a` emits 3 is already waiting,
  // so it runs first, and the bus emits 3 right after it, before 2.
  // #TODO[Bug] Emit the events in the order in which we got them.
  it("[known bug] source's observer makes it emit again, bus emits the events in the wrong order") {
    val f = new Fixture
    import f._
    // This observer gets the event before the bus does
    a.observable.foreach { value =>
      log += s"a: $value"
      if (value == 2) a.emit(3)
    }(new TestableOwner)
    start()

    a.emit(1)
    assert(log.flush() == "a: 1, obs: 1")

    a.emit(2)
    assert(log.flush() == "a: 2, a: 3, obs: 3, obs: 2")
  }

  // -- Same stream

  it("same stream added twice") {
    val f = new Fixture
    import f._
    val sub1 = bus.writer.addSource(d.observable)(sourceOwner)
    val sub2 = bus.writer.addSource(d.observable)(sourceOwner)

    assert(start() == "a-start-1, b-start-1, c-start-1, d-start-1")
    assert(emit() == "obs: 1, obs: 2, obs: 3, obs: 4, obs: 4")

    sub2.kill()
    assert(log.flush() == "-")
    assert(emit() == "obs: 1, obs: 2, obs: 3, obs: 4")

    sub1.kill()
    assert(log.flush() == "d-stop-1")
    assert(emit() == "obs: 1, obs: 2, obs: 3")
  }

  it("same stream added twice, one of them is removed in onWillStart") {
    for (indexToRemove <- List(0, 1)) {
      withClue(s"indexToRemove=$indexToRemove: ") {
        val f = new Fixture
        import f._
        val subs = mutable.Buffer[Subscription]()
        subs += bus.writer.addSource(d.observable)(sourceOwner)
        bus.writer.addSource(onWillStartHook {
          val sub = subs(indexToRemove)
          if (!sub.isKilled) sub.kill()
        })(sourceOwner)
        subs += bus.writer.addSource(d.observable)(sourceOwner)

        // Ideally, `d` would start only once in both cases. But if we remove the first one,
        // the bus isn't observing the second one yet, so `d` briefly has no observers.
        withClue(if (indexToRemove == 0) "[known limitation] " else "") {
          assert(start() == (
            if (indexToRemove == 0) {
              "d-start-1, d-stop-1, a-start-1, b-start-1, c-start-1, d-start-2"
            } else {
              "a-start-1, b-start-1, c-start-1, d-start-1"
            }
          ))
        }
        assert(emit() == "obs: 1, obs: 2, obs: 3, obs: 4")

        subs(1 - indexToRemove).kill()
        assert(log.flush() == s"d-stop-${2 - indexToRemove}")
        assert(emit() == "obs: 1, obs: 2, obs: 3")
      }
    }
  }
}
