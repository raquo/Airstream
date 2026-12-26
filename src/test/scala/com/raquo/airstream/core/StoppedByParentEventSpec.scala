package com.raquo.airstream.core

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.distinct.DistinctStream
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, LoggedSignal, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.{Val, Var}

import scala.util.{Failure, Success, Try}

/** Observables that are stopped by another observer of the event that their parent is
  * emitting. They still get that event after they're stopped, because the parent only
  * removes observers when it's done emitting. Some of them need to ignore it.
  *
  * In these tests, a "killer" gets the event first, and kills an observer of `child`.
  *
  * See also: `StoppedWhilePendingSpec`, `StoppedByParentEventTimingSpec`,
  * `SwitchStreamStoppingSpec`, `SwitchSignalStoppingSpec`.
  */
class StoppedByParentEventSpec extends UnitSpec with FailOnUnhandledErrors {

  private val error: ExpectedError = ExpectedError("bad")

  /** How the killer observes the source: directly, or via another observable */
  private val killerKinds: List[(String, Observable[Int] => Observable[Int])] = List(
    ("external", identity),
    ("internal", _.map(identity))
  )

  private class Fixture(killerKind: Observable[Int] => Observable[Int]) {

    implicit val owner: TestableOwner = new TestableOwner

    val log: Log = new Log

    private var maybeSub: Option[Subscription] = None

    def start[A](name: String, observable: Observable[A]): Unit = {
      maybeSub = Some(observable.addObserver(log.observer(name)))
    }

    def kill(): Unit = maybeSub.get.kill()

    /** The first time that `source` emits `killOn`, kill the last observer, then run
      * `onKill`.
      */
    def addKiller(source: Observable[Int], killOn: Try[Int])(onKill: => Unit): Unit = {
      var isDone = false
      killerKind(source).addObserver(Observer.fromTry { case value =>
        if (!isDone && value == killOn) {
          isDone = true
          log += "kill"
          kill()
          onKill
        }
      })
    }

    /** Like `addKiller`, but the observer is killed when `source` emits an error */
    def addErrorKiller[A](source: EventStream[A], isInternal: Boolean): Unit = {
      (if (isInternal) source.map(identity) else source).addObserver(Observer.fromTry { case value =>
        if (value.isFailure) {
          log += "kill"
          kill()
        }
      })
    }
  }

  // -- signal.updates, signal.toStream

  for {
    (killerKind, observeSource) <- killerKinds
    isStrict <- List(true, false)
    (name, makeChild, expected) <- List[(String, Signal[Int] => EventStream[Int], List[String])](
      ("updates", _.updates, List("-", "kill", "obs2: 2", "obs2: 3")),
      ("toStream", _.toStream, List("obs1: 1", "kill", "obs2: 2", "obs2: 3")),
      // `map` doesn't get the event, so this doesn't get it either
      ("map + updates", _.map(_ * 10).updates, List("-", "kill", "obs2: 20", "obs2: 30"))
    )
  } {
    val source = if (isStrict) "strict signal" else "signal from stream"

    it(s"$source, $name: stopped by the source's $killerKind observer, emits the update when restarted") {
      val f = new Fixture(observeSource)
      import f._
      val bus = new EventBus[Int]
      val number = Var(1)
      val signal = if (isStrict) number.signal else bus.events.startWith(1)
      def setValue(value: Int): Unit = if (isStrict) number.set(value) else bus.emit(value)
      val child = makeChild(signal)
      addKiller(signal, killOn = Success(2))(())

      val actual = List[() => Unit](
        () => start("obs1", child),
        () => setValue(2),
        () => start("obs2", child),
        () => setValue(3)
      ).map { step => step(); log.flush() }
      assert(actual == expected)

      // It has already emitted the latest update
      kill()
      start("obs3", child)
      assert(log.flush() == "-")
    }
  }

  for ((killerKind, observeSource) <- killerKinds) {
    it(s"signal.updates: stopped by the source's $killerKind observer on an error, emits the error when restarted") {
      val f = new Fixture(observeSource)
      import f._
      val number = Var(1)
      val updates = number.signal.updates
      addKiller(number.signal, killOn = Failure(error))(())
      start("obs1", updates)
      assert(log.flush() == "-")

      number.setError(error)
      assert(log.flush() == "kill")

      start("obs2", updates)
      assert(log.flush() == "obs2: ERR bad")

      number.set(2)
      assert(log.flush() == "obs2: 2")
    }
  }

  // -- Flattening

  for (isRestarted <- List(false, true)) {
    val action = if (isRestarted) "stopped and restarted" else "stopped"

    it(s"signal.flattenMerge: $action by an observer of the parent's new stream") {
      val f = new Fixture(identity)
      import f._
      val inner1 = new LoggedStream("inner1", log)
      val inner2 = new LoggedStream("inner2", log)
      val parent = Var(inner1.observable)
      val merged = parent.signal.flattenMerge
      parent.signal.foreach { stream =>
        if (stream eq inner2.observable) {
          log += "kill"
          kill()
          if (isRestarted) start("obs2", merged)
        }
      }
      start("obs1", merged)
      assert(log.flush() == "inner1-start-1")

      parent.set(inner2.observable)
      if (isRestarted) {
        assert(log.flush() == "kill, inner1-stop-1, inner1-start-2, inner2-start-1")
      } else {
        assert(log.flush() == "kill, inner1-stop-1")
        start("obs2", merged)
        assert(log.flush() == "inner1-start-2, inner2-start-1")
      }

      inner1.emit(1)
      assert(log.flush() == "obs2: 1")

      inner2.emit(2)
      assert(log.flush() == "obs2: 2")

      kill()
      assert(log.flush() == "inner1-stop-2, inner2-stop-1")
    }

    it(s"stream.flattenMerge: $action by an observer of the parent's new stream") {
      val f = new Fixture(identity)
      import f._
      val inner1 = new LoggedStream("inner1", log)
      val inner2 = new LoggedStream("inner2", log)
      val parent = new EventBus[EventStream[Int]]
      val merged = parent.events.flattenMerge
      parent.events.foreach { stream =>
        if (stream eq inner2.observable) {
          log += "kill"
          kill()
          if (isRestarted) start("obs2", merged)
        }
      }
      start("obs1", merged)
      parent.emit(inner1.observable)
      assert(log.flush() == "inner1-start-1")

      parent.emit(inner2.observable)
      if (isRestarted) {
        assert(log.flush() == "kill, inner1-stop-1, inner1-start-2, inner2-start-1")
      } else {
        assert(log.flush() == "kill, inner1-stop-1")
        // The new stream was missed, like any event emitted while stopped
        start("obs2", merged)
        assert(log.flush() == "inner1-start-2")
      }

      inner1.emit(1)
      assert(log.flush() == "obs2: 1")

      inner2.emit(2)
      assert(log.flush() == (if (isRestarted) "obs2: 2" else "-"))

      kill()
      assert(log.flush() == (if (isRestarted) "inner1-stop-2, inner2-stop-1" else "inner1-stop-2"))
    }

    it(s"stream.flattenSwitch with signals: $action by an observer of the parent's new signal") {
      val f = new Fixture(identity)
      import f._
      val inner1 = new LoggedSignal("inner1", log)
      val inner2 = new LoggedSignal("inner2", log)
      val parent = new EventBus[Signal[Int]]
      val switched = parent.events.flattenSwitch
      parent.events.foreach { signal =>
        if (signal eq inner2.observable) {
          log += "kill"
          kill()
          if (isRestarted) start("obs2", switched)
        }
      }
      start("obs1", switched)
      parent.emit(inner1.observable)
      assert(log.flush() == "obs1: 0, inner1-start-1")

      parent.emit(inner2.observable)
      if (isRestarted) {
        assert(log.flush() ==
          "kill, inner1-stop-1, inner1-start-2, obs2: 0, inner2-start-1, inner1-stop-2"
        )
      } else {
        assert(log.flush() == "kill, inner1-stop-1")
        // The new signal was missed, like any event emitted while stopped
        start("obs2", switched)
        assert(log.flush() == "inner1-start-2")
      }

      inner1.emit(1)
      assert(log.flush() == (if (isRestarted) "-" else "obs2: 1"))

      inner2.emit(2)
      assert(log.flush() == (if (isRestarted) "obs2: 2" else "-"))

      kill()
      assert(log.flush() == (if (isRestarted) "inner2-stop-1" else "inner1-stop-2"))
    }
  }

  // The inner observable stops first, while we're still observing `parent`

  it("signal.flattenMerge: inner stream's `stop` callback updates the parent") {
    val f = new Fixture(identity)
    import f._
    val inner1 = new LoggedStream("inner1", log)
    val inner2 = new LoggedStream("inner2", log)
    val parent = Var(inner1.observable)
    val merged = parent.signal.flattenMerge
    inner1.onStop = startIndex => if (startIndex == 1) parent.set(inner2.observable)
    start("obs1", merged)
    assert(log.flush() == "inner1-start-1")

    kill()
    assert(log.flush() == "inner1-stop-1")

    start("obs2", merged)
    assert(log.flush() == "inner1-start-2, inner2-start-1")

    inner2.emit(1)
    assert(log.flush() == "obs2: 1")

    kill()
    assert(log.flush() == "inner1-stop-2, inner2-stop-1")
  }

  it("stream.flattenMerge: inner stream's `stop` callback makes the parent emit") {
    val f = new Fixture(identity)
    import f._
    val inner1 = new LoggedStream("inner1", log)
    val inner2 = new LoggedStream("inner2", log)
    val parent = new EventBus[EventStream[Int]]
    val merged = parent.events.flattenMerge
    inner1.onStop = startIndex => if (startIndex == 1) parent.emit(inner2.observable)
    start("obs1", merged)
    parent.emit(inner1.observable)
    assert(log.flush() == "inner1-start-1")

    kill()
    assert(log.flush() == "inner1-stop-1")

    // The new stream was missed, like any event emitted while stopped
    start("obs2", merged)
    assert(log.flush() == "inner1-start-2")

    kill()
    assert(log.flush() == "inner1-stop-2")
  }

  it("stream.flattenSwitch with signals: inner signal's `stop` callback makes the parent emit") {
    val f = new Fixture(identity)
    import f._
    val inner1 = new LoggedSignal("inner1", log)
    val inner2 = new LoggedSignal("inner2", log)
    val parent = new EventBus[Signal[Int]]
    val switched = parent.events.flattenSwitch
    inner1.onStop = startIndex => if (startIndex == 1) parent.emit(inner2.observable)
    start("obs1", switched)
    parent.emit(inner1.observable)
    assert(log.flush() == "obs1: 0, inner1-start-1")

    kill()
    assert(log.flush() == "inner1-stop-1")

    // The new signal was missed, like any event emitted while stopped
    start("obs2", switched)
    assert(log.flush() == "inner1-start-2")

    inner1.emit(1)
    assert(log.flush() == "obs2: 1")

    kill()
    assert(log.flush() == "inner1-stop-2")
  }

  for ((killerKind, observeSource) <- killerKinds) {
    it(s"stream.flattenMerge: stopped by the parent's $killerKind observer on an error") {
      val f = new Fixture(identity)
      import f._
      val inner = new LoggedStream("inner", log)
      val parent = new EventBus[EventStream[Int]]
      val merged = parent.events.flattenMerge
      addErrorKiller(parent.events, isInternal = killerKind == "internal")
      start("obs1", merged)
      parent.emit(inner.observable)
      assert(log.flush() == "inner-start-1")

      parent.emitTry(Failure(error))
      assert(log.flush() == "kill, inner-stop-1")

      start("obs2", merged)
      assert(log.flush() == "inner-start-2")

      inner.emit(1)
      assert(log.flush() == "obs2: 1")

      kill()
      assert(log.flush() == "inner-stop-2")
    }

    it(s"stream.flattenSwitch with signals: stopped by the parent's $killerKind observer on an error") {
      val f = new Fixture(identity)
      import f._
      val inner = new LoggedSignal("inner", log)
      val parent = new EventBus[Signal[Int]]
      val switched = parent.events.flattenSwitch
      addErrorKiller(parent.events, isInternal = killerKind == "internal")
      start("obs1", switched)
      parent.emit(inner.observable)
      assert(log.flush() == "obs1: 0, inner-start-1")

      parent.emitTry(Failure(error))
      assert(log.flush() == "kill, inner-stop-1")

      // The error was missed, like any event emitted while stopped
      start("obs2", switched)
      assert(log.flush() == "inner-start-2")

      inner.emit(1)
      assert(log.flush() == "obs2: 1")

      kill()
      assert(log.flush() == "inner-stop-2")
    }
  }

  // -- Not stopped, because there is another observer

  it("signal.updates: only one of its observers is killed") {
    val f = new Fixture(identity)
    import f._
    val number = Var(1)
    val updates = number.signal.updates
    addKiller(number.signal, killOn = Success(2))(())
    updates.addObserver(log.observer("other"))
    start("obs1", updates)

    number.set(2)
    assert(log.flush() == "kill, other: 2")

    start("obs2", updates)
    assert(log.flush() == "-")

    number.set(3)
    assert(log.flush() == "other: 3, obs2: 3")
  }

  it("stream.flattenMerge: only one of its observers is killed") {
    val f = new Fixture(identity)
    import f._
    val inner = new LoggedStream("inner", log)
    val parent = new EventBus[EventStream[Int]]
    val merged = parent.events.flattenMerge
    parent.events.foreach { _ => log += "kill"; kill() }
    merged.addObserver(log.observer("other"))
    start("obs1", merged)

    parent.emit(inner.observable)
    assert(log.flush() == "kill, inner-start-1")

    inner.emit(1)
    assert(log.flush() == "other: 1")
  }

  it("stream.flattenSwitch with signals: only one of its observers is killed") {
    val f = new Fixture(identity)
    import f._
    val inner = new LoggedSignal("inner", log)
    val parent = new EventBus[Signal[Int]]
    val switched = parent.events.flattenSwitch
    parent.events.foreach { _ => log += "kill"; kill() }
    switched.addObserver(log.observer("other"))
    start("obs1", switched)

    parent.emit(inner.observable)
    assert(log.flush() == "kill, other: 0, inner-start-1")

    inner.emit(1)
    assert(log.flush() == "other: 1")
  }

  // -- Known limitations

  // Ideally, observables would not process events after they're stopped. But they can
  // only be removed from the parent after it's done emitting, and most of them don't
  // check for this. Each case below says what should ideally happen instead.

  /** `child` is stopped by event 2, and started again after that.
    *
    * @param expected Logs: start, emit 1, emit 2, start again, emit 2, emit 4, emit 5
    */
  private class StoppedCase(
    val name: String,
    val makeChild: (EventStream[Int], Log) => Observable[Int],
    val expected: List[String]
  )

  private val stoppedCases: List[StoppedCase] = List(
    // Should not call `project` on the event that stopped it
    new StoppedCase(
      "map",
      (source, log) => source.map { v => log += s"map($v)"; v * 10 },
      List("-", "map(1), obs1: 10", "kill, map(2)", "-", "map(2), obs2: 20", "map(4), obs2: 40", "map(5), obs2: 50")
    ),
    // `obs2` should get two events: 2 and 4
    new StoppedCase(
      "take(2, resetOnStop = true)",
      (source, _) => source.take(2, resetOnStop = true),
      List("-", "obs1: 1", "kill", "-", "obs2: 2", "-", "-")
    ),
    // `obs2` should get 2
    new StoppedCase(
      "take(2, resetOnStop = false)",
      (source, _) => source.take(2, resetOnStop = false),
      List("-", "obs1: 1", "kill", "-", "-", "-", "-")
    ),
    // `obs2` should not get 2, but should get 4 and 5
    new StoppedCase(
      "drop(1, resetOnStop = true)",
      (source, _) => source.drop(1, resetOnStop = true),
      List("-", "-", "kill", "-", "obs2: 2", "obs2: 4", "obs2: 5")
    ),
    // `obs2` should not get 2, but should get 4 and 5
    new StoppedCase(
      "drop(2, resetOnStop = false)",
      (source, _) => source.drop(2, resetOnStop = false),
      List("-", "-", "kill", "-", "obs2: 2", "obs2: 4", "obs2: 5")
    ),
    // `obs2` should get 2, no observer has seen it
    new StoppedCase(
      "distinct",
      (source, _) => source.distinct,
      List("-", "obs1: 1", "kill", "-", "-", "obs2: 4", "obs2: 5")
    ),
    // `obs2` should get 2, no observer has seen it
    new StoppedCase(
      "distinct, resetOnStop = true",
      (source, _) => new DistinctStream[Int](source, _ == _, resetOnStop = true),
      List("-", "obs1: 1", "kill", "-", "-", "obs2: 4", "obs2: 5")
    ),
    // `obs2` should get 101, 103, 107, 112
    new StoppedCase(
      "scanLeft",
      (source, _) => source.scanLeft(100)(_ + _),
      List("obs1: 100", "obs1: 101", "kill", "obs2: 103", "obs2: 105", "obs2: 109", "obs2: 114")
    ),
    // `obs2` should start with 1
    new StoppedCase(
      "startWith",
      (source, _) => source.startWith(0),
      List("obs1: 0", "obs1: 1", "kill", "obs2: 2", "obs2: 2", "obs2: 4", "obs2: 5")
    )
  )

  for {
    (killerKind, observeSource) <- killerKinds
    stoppedCase <- stoppedCases
  } {
    it(s"[known limitation] stream, ${stoppedCase.name}: processes the event after the source's $killerKind observer stopped it") {
      val f = new Fixture(observeSource)
      import f._
      val bus = new EventBus[Int]
      val child = stoppedCase.makeChild(bus.events, log)
      addKiller(bus.events, killOn = Success(2))(())

      val actual = List[() => Unit](
        () => start("obs1", child),
        () => bus.emit(1),
        () => bus.emit(2),
        () => start("obs2", child),
        () => bus.emit(2),
        () => bus.emit(4),
        () => bus.emit(5)
      ).map { step => step(); log.flush() }
      assert(actual == stoppedCase.expected)
    }
  }

  // `child` is in the source's list of observers twice until the source is done
  // emitting: the old one that wasn't removed yet, and the new one. So it gets the
  // event twice. Ideally, it would only get it once, as if `obs2` was the first
  // observer.

  /** Event 2 stops `child`, and starts it again.
    *
    * @param expected Logs: start, emit 1, emit 2, emit 2, emit 4, emit 5
    */
  private class RestartedCase(
    val name: String,
    val makeChild: (EventStream[Int], Log) => Observable[Int],
    val expected: List[String]
  )

  private val restartedCases: List[RestartedCase] = List(
    // `obs2` should get event 2 once
    new RestartedCase(
      "map",
      (source, log) => source.map { v => log += s"map($v)"; v * 10 },
      List("-", "map(1), obs1: 10", "kill, map(2), obs2: 20, map(2), obs2: 20", "map(2), obs2: 20", "map(4), obs2: 40", "map(5), obs2: 50")
    ),
    // `obs2` should get each event 2 once
    new RestartedCase(
      "take(2, resetOnStop = true)",
      (source, _) => source.take(2, resetOnStop = true),
      List("-", "obs1: 1", "kill, obs2: 2, obs2: 2", "-", "-", "-")
    ),
    // `obs2` should not get the first event 2
    new RestartedCase(
      "drop(1, resetOnStop = true)",
      (source, _) => source.drop(1, resetOnStop = true),
      List("-", "-", "kill, obs2: 2", "obs2: 2", "obs2: 4", "obs2: 5")
    ),
    // `obs2` should get 101, 103, 105, 109, 114
    new RestartedCase(
      "scanLeft",
      (source, _) => source.scanLeft(100)(_ + _),
      List("obs1: 100", "obs1: 101", "kill, obs2: 101, obs2: 103, obs2: 105", "obs2: 107", "obs2: 111", "obs2: 116")
    ),
    // `obs2` should get 1 and 2 first, and then 2 again
    new RestartedCase(
      "startWith",
      (source, _) => source.startWith(0),
      List("obs1: 0", "obs1: 1", "kill, obs2: 1, obs2: 2, obs2: 2", "obs2: 2", "obs2: 4", "obs2: 5")
    )
  )

  for {
    (killerKind, observeSource) <- killerKinds
    restartedCase <- restartedCases
  } {
    it(s"[known limitation] stream, ${restartedCase.name}: stopped and restarted by the source's $killerKind observer, processes the event twice") {
      val f = new Fixture(observeSource)
      import f._
      val bus = new EventBus[Int]
      val child = restartedCase.makeChild(bus.events, log)
      addKiller(bus.events, killOn = Success(2))(start("obs2", child))

      start("obs1", child)
      val initial = log.flush()
      val actual = initial :: List(1, 2, 2, 4, 5).map { v => bus.emit(v); log.flush() }
      assert(actual == restartedCase.expected)
    }
  }

  // #TODO[Bug] `obs2` should get 2 only once. It gets it twice for the same reason as
  //  above, and then again, because `child` also catches up with the signal when it's
  //  restarted, although the signal's event is still on its way.
  for {
    (killerKind, observeSource) <- killerKinds
    (name, makeChild, initial) <- List[(String, Signal[Int] => EventStream[Int], String)](
      ("updates", _.updates, "-"),
      ("toStream", _.toStream, "obs1: 1")
    )
  } {
    it(s"[known bug] signal.$name: stopped and restarted by the signal's $killerKind observer, emits the update three times") {
      val f = new Fixture(observeSource)
      import f._
      val number = Var(1)
      val child = makeChild(number.signal)
      addKiller(number.signal, killOn = Success(2))(start("obs2", child))
      start("obs1", child)
      assert(log.flush() == initial)

      number.set(2)
      assert(log.flush() == "kill, obs2: 2, obs2: 2, obs2: 2")

      number.set(3)
      assert(log.flush() == "obs2: 3")
    }
  }

  // When it switches, it stops observing the parent as an inner observable, but still
  // gets the event that made it switch. Ideally, `obs` would only get 100 then, and
  // never 2.

  it("[known limitation] signal.flatMapSwitch(signal): switches away from the parent, but still emits its event") {
    val f = new Fixture(identity)
    import f._
    val number = Var(1)
    val switched = number.signal.flatMapSwitch(n => if (n == 1) number.signal else Val(100))
    start("obs", switched)
    assert(log.flush() == "obs: 1")

    number.set(2)
    assert(log.flush() == "obs: 100, obs: 2")

    // It did switch, so it doesn't get 3
    number.set(3)
    assert(log.flush() == "obs: 100")
  }

  it("[known limitation] stream.flatMapSwitch(signal): switches away from the parent, but still emits its event") {
    val f = new Fixture(identity)
    import f._
    val number = Var(0)
    val switched = number.signal.updates.flatMapSwitch(n => if (n == 1) number.signal else Val(100))
    start("obs", switched)
    number.set(1)
    assert(log.flush() == "obs: 1")

    number.set(2)
    assert(log.flush() == "obs: 100, obs: 2")

    // It did switch, so it doesn't get 3
    number.set(3)
    assert(log.flush() == "obs: 100")
  }

  it("[known limitation] stream.flatMapSwitch(stream): switches away from the parent, but still emits its event") {
    val f = new Fixture(identity)
    import f._
    val bus = new EventBus[Int]
    val inner = new LoggedStream("inner", log)
    val switched = bus.events.flatMapSwitch(n => if (n == 1) bus.events else inner.observable)
    start("obs", switched)
    bus.emit(1)
    assert(log.flush() == "obs: 1")

    bus.emit(1)
    assert(log.flush() == "obs: 1")

    // Ideally, `obs` would not get 2
    bus.emit(2)
    assert(log.flush() == "inner-start-1, obs: 2")

    inner.emit(100)
    assert(log.flush() == "obs: 100")

    bus.emit(3)
    assert(log.flush() == "-")
  }
}
