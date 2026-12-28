package com.raquo.airstream.flatten

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observer, Signal, Transaction}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, LoggedSignal, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.Var

import scala.util.{Failure, Success, Try}

/** What happens if [[SwitchStream]]'s parent emits while `SwitchStream` is stopping, or if
  * something starts it again at that time. See also: `RestartWhileStoppingSpec`.
  */
class SwitchStreamStoppingSpec extends UnitSpec with FailOnUnhandledErrors {

  private class Fixture {

    implicit val owner: TestableOwner = new TestableOwner

    val log: Log = new Log

    val inner1: LoggedStream = new LoggedStream("inner1", log)

    val inner2: LoggedStream = new LoggedStream("inner2", log)

    def observer(name: String): Observer[Int] = Observer.fromTry {
      case Success(value) => log += s"$name: $value"
      case Failure(err) => log += s"$name: ${err.getMessage}"
    }

    /** Check that nothing observes either of the inner streams */
    def assertInnersAreStopped(): Unit = {
      assert(!inner1.isRunning)
      assert(!inner2.isRunning)
    }
  }

  private val error: ExpectedError = ExpectedError("parent error")

  // -- Stopped while the parent is emitting

  for {
    // The observer that stops SwitchStream gets the parent's event before SwitchStream does
    (observerKind, transform) <- List[(String, Signal[EventStream[Int]] => Signal[EventStream[Int]])](
      ("an external observer", identity),
      ("an internal observer", _.map(identity))
    )
    isRestarted <- List(false, true)
  } {
    val action = if (isRestarted) "stops and restarts" else "stops"

    it(s"Signal parent: $observerKind of the parent's new stream $action SwitchStream") {
      val f = new Fixture
      import f._
      val parent = Var[EventStream[Int]](inner1.observable)
      val switchStream = parent.signal.flattenSwitch
      var maybeSub1: Option[Subscription] = None
      var maybeSub2: Option[Subscription] = None
      transform(parent.signal).addObserver(Observer { stream =>
        if (stream eq inner2.observable) {
          log += "kill obs1"
          maybeSub1.get.kill()
          if (isRestarted) maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
        }
      })

      maybeSub1 = Some(switchStream.addObserver(observer("obs1")))
      assert(log.flush() == "inner1-start-1")

      inner1.emit(1)
      assert(log.flush() == "obs1: 1")

      parent.set(inner2.observable)
      if (isRestarted) {
        assert(log.flush() == "kill obs1, inner1-stop-1, inner2-start-1")
      } else {
        assert(log.flush() == "kill obs1, inner1-stop-1")
        assertInnersAreStopped()

        maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
        assert(log.flush() == "inner2-start-1")
      }

      inner1.emit(2)
      assert(log.flush() == "-")

      inner2.emit(3)
      assert(log.flush() == "obs2: 3")

      parent.set(inner1.observable)
      assert(log.flush() == "inner1-start-2, inner2-stop-1")

      maybeSub2.get.kill()
      assert(log.flush() == "inner1-stop-2")
      assertInnersAreStopped()
    }
  }

  it("Stream parent: an observer of the parent's new stream stops SwitchStream") {
    val f = new Fixture
    import f._
    val parent = new EventBus[EventStream[Int]]
    val switchStream = parent.events.flattenSwitch
    var maybeSub1: Option[Subscription] = None
    parent.events.foreach { stream =>
      if (stream eq inner2.observable) {
        log += "kill obs1"
        maybeSub1.get.kill()
      }
    }

    maybeSub1 = Some(switchStream.addObserver(observer("obs1")))
    parent.emit(inner1.observable)
    assert(log.flush() == "inner1-start-1")

    parent.emit(inner2.observable)
    assert(log.flush() == "kill obs1, inner1-stop-1")
    assertInnersAreStopped()

    withClue("The parent's event was missed, like any event emitted while stopped:") {
      val sub2 = switchStream.addObserver(observer("obs2"))
      assert(log.flush() == "inner1-start-2")

      inner1.emit(1)
      assert(log.flush() == "obs2: 1")

      sub2.kill()
      assert(log.flush() == "inner1-stop-2")
      assertInnersAreStopped()
    }
  }

  it("Stream parent: an observer of the parent's new stream stops and restarts SwitchStream") {
    val f = new Fixture
    import f._
    val parent = new EventBus[EventStream[Int]]
    val switchStream = parent.events.flattenSwitch
    var maybeSub1: Option[Subscription] = None
    var maybeSub2: Option[Subscription] = None
    parent.events.foreach { stream =>
      if (stream eq inner2.observable) {
        log += "kill obs1"
        maybeSub1.get.kill()
        maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
      }
    }

    maybeSub1 = Some(switchStream.addObserver(observer("obs1")))
    parent.emit(inner1.observable)
    assert(log.flush() == "inner1-start-1")

    // It restarts with the last stream it knows, and then gets the parent's new stream
    parent.emit(inner2.observable)
    assert(log.flush() ==
      "kill obs1, inner1-stop-1, inner1-start-2, inner2-start-1, inner1-stop-2"
    )

    inner1.emit(1)
    assert(log.flush() == "-")

    inner2.emit(2)
    assert(log.flush() == "obs2: 2")

    maybeSub2.get.kill()
    assert(log.flush() == "inner2-stop-1")
    assertInnersAreStopped()
  }

  it("Signal parent: an observer of the parent's error stops SwitchStream") {
    val f = new Fixture
    import f._
    val parent = Var[EventStream[Int]](inner1.observable)
    val switchStream = parent.signal.flattenSwitch
    var maybeSub1: Option[Subscription] = None
    parent.signal.addObserver(Observer.fromTry[EventStream[Int]] {
      case Failure(_) =>
        log += "kill obs1"
        maybeSub1.get.kill()
      case Success(_) => ()
    })

    maybeSub1 = Some(switchStream.addObserver(observer("obs1")))
    assert(log.flush() == "inner1-start-1")

    parent.setTry(Failure(error))
    assert(log.flush() == "kill obs1, inner1-stop-1")
    assertInnersAreStopped()

    val sub2 = switchStream.addObserver(observer("obs2"))
    assert(log.flush() == "obs2: parent error")

    parent.set(inner1.observable)
    assert(log.flush() == "inner1-start-2")

    inner1.emit(1)
    assert(log.flush() == "obs2: 1")

    sub2.kill()
    assert(log.flush() == "inner1-stop-2")
    assertInnersAreStopped()
  }

  it("Stream parent: an observer of the parent's error stops SwitchStream") {
    val f = new Fixture
    import f._
    val parent = new EventBus[EventStream[Int]]
    val switchStream = parent.events.flattenSwitch
    var maybeSub1: Option[Subscription] = None
    parent.events.addObserver(Observer.fromTry[EventStream[Int]] {
      case Failure(_) =>
        log += "kill obs1"
        maybeSub1.get.kill()
      case Success(_) => ()
    })

    maybeSub1 = Some(switchStream.addObserver(observer("obs1")))
    parent.emit(inner1.observable)
    assert(log.flush() == "inner1-start-1")

    parent.emitTry(Failure(error))
    assert(log.flush() == "kill obs1, inner1-stop-1")
    assertInnersAreStopped()

    withClue("The error was missed, so this continues with the last stream:") {
      val sub2 = switchStream.addObserver(observer("obs2"))
      assert(log.flush() == "inner1-start-2")

      inner1.emit(1)
      assert(log.flush() == "obs2: 1")

      sub2.kill()
      assert(log.flush() == "inner1-stop-2")
      assertInnersAreStopped()
    }
  }

  // -- Stopped while the inner stream is emitting

  it("[known limitation] restarted by another observer of the inner stream's event: the new observer gets that event twice") {
    val f = new Fixture
    import f._
    val parent = Var[EventStream[Int]](inner1.observable)
    val switchStream = parent.signal.flattenSwitch
    var maybeSub1: Option[Subscription] = None
    var maybeSub2: Option[Subscription] = None
    inner1.observable.foreach { value =>
      if (value == 2) {
        log += "kill obs1"
        maybeSub1.get.kill()
        maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
      }
    }
    maybeSub1 = Some(switchStream.addObserver(observer("obs1")))
    assert(log.flush() == "inner1-start-1")

    inner1.emit(1)
    assert(log.flush() == "obs1: 1")

    // SwitchStream is in inner1's list of observers twice until inner1 is done emitting,
    // so obs2 gets the same event twice. obs1 doesn't get it, because it's already killed.
    inner1.emit(2)
    assert(log.flush() == "kill obs1, obs2: 2, obs2: 2")

    inner1.emit(3)
    assert(log.flush() == "obs2: 3")

    maybeSub2.get.kill()
    owner.killSubscriptions()
    assert(log.flush() == "inner1-stop-1")
    assertInnersAreStopped()
  }

  // -- Inner stream's `stop` callback updates the parent

  for (isInTransaction <- List(false, true)) {
    val where = if (isInTransaction) "inside" else "outside of"

    it(s"Signal parent: inner stream's stop callback sets another stream, $where a transaction") {
      val f = new Fixture
      import f._
      val parent = Var[EventStream[Int]](inner1.observable)
      val switchStream = parent.signal.flattenSwitch
      inner1.onStop = _ => parent.set(inner2.observable)

      val sub1 = switchStream.addObserver(observer("obs1"))
      assert(log.flush() == "inner1-start-1")

      if (isInTransaction) {
        Transaction(_ => sub1.kill())
      } else {
        sub1.kill()
      }
      assert(log.flush() == "inner1-stop-1")
      assertInnersAreStopped()

      val sub2 = switchStream.addObserver(observer("obs2"))
      assert(log.flush() == "inner2-start-1")

      inner2.emit(1)
      assert(log.flush() == "obs2: 1")

      sub2.kill()
      assert(log.flush() == "inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  for ((what, nextParentValue) <- List[(String, LoggedStream => Try[EventStream[Int]])](
    ("another stream", inner2 => Success(inner2.observable)),
    ("an error", _ => Failure(error))
  )) {
    it(s"Stream parent: inner stream's stop callback emits $what from the parent") {
      val f = new Fixture
      import f._
      val parent = new EventBus[EventStream[Int]]
      val switchStream = parent.events.flattenSwitch
      inner1.onStop = startIndex => {
        if (startIndex == 1) parent.emitTry(nextParentValue(inner2))
      }

      val sub1 = switchStream.addObserver(observer("obs1"))
      parent.emit(inner1.observable)
      assert(log.flush() == "inner1-start-1")

      sub1.kill()
      assert(log.flush() == "inner1-stop-1")
      assertInnersAreStopped()

      val sub2 = switchStream.addObserver(observer("obs2"))
      assert(log.flush() == "inner1-start-2")

      inner1.emit(1)
      assert(log.flush() == "obs2: 1")

      sub2.kill()
      assert(log.flush() == "inner1-stop-2")
      assertInnersAreStopped()
    }
  }

  // -- Restarted from a `stop` callback, with another inner stream

  for (isUpdatedFirst <- List(true, false)) {
    val action = if (isUpdatedFirst) {
      "sets another stream, then restarts SwitchStream"
    } else {
      "restarts SwitchStream, then sets another stream"
    }

    it(s"Parent's stop callback $action") {
      val f = new Fixture
      import f._
      var maybeSub2: Option[Subscription] = None
      var setParentValue: EventStream[Int] => Unit = _ => ()
      lazy val parent: Signal[EventStream[Int]] = Signal.fromCustomSource[EventStream[Int]](
        initial = Success(inner1.observable),
        start = (setValue, _, getStartIndex, _) => {
          setParentValue = stream => setValue(Success(stream))
          log += s"parent-start-${getStartIndex()}"
        },
        stop = startIndex => {
          log += s"parent-stop-$startIndex"
          if (startIndex == 1) {
            if (isUpdatedFirst) setParentValue(inner2.observable)
            maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
            if (!isUpdatedFirst) setParentValue(inner2.observable)
          }
        }
      )
      lazy val switchStream: EventStream[Int] = parent.flattenSwitch

      val sub1 = switchStream.addObserver(observer("obs1"))
      assert(log.flush() == "parent-start-1, inner1-start-1")

      sub1.kill()
      if (isUpdatedFirst) {
        assert(log.flush() ==
          "inner1-stop-1, parent-stop-1, parent-start-2, inner2-start-1"
        )
      } else {
        assert(log.flush() ==
          "inner1-stop-1, parent-stop-1, parent-start-2, inner1-start-2, inner2-start-1, inner1-stop-2"
        )
      }

      inner1.emit(1)
      assert(log.flush() == "-")

      inner2.emit(2)
      assert(log.flush() == "obs2: 2")

      maybeSub2.get.kill()
      assert(log.flush() == "inner2-stop-1, parent-stop-2")
      assertInnersAreStopped()
    }
  }

  it("Parent's stop callback restarts SwitchStream, then makes the inner stream emit") {
    val f = new Fixture
    import f._
    var maybeSub2: Option[Subscription] = None
    lazy val parent: Signal[EventStream[Int]] = Signal.fromCustomSource[EventStream[Int]](
      initial = Success(inner1.observable),
      start = (_, _, getStartIndex, _) => log += s"parent-start-${getStartIndex()}",
      stop = startIndex => {
        log += s"parent-stop-$startIndex"
        if (startIndex == 1) {
          maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
          inner1.emit(1)
        }
      }
    )
    lazy val switchStream: EventStream[Int] = parent.flattenSwitch

    val sub1 = switchStream.addObserver(observer("obs1"))
    assert(log.flush() == "parent-start-1, inner1-start-1")

    sub1.kill()
    assert(log.flush() ==
      "inner1-stop-1, parent-stop-1, parent-start-2, inner1-start-2, obs2: 1"
    )

    maybeSub2.get.kill()
    assert(log.flush() == "inner1-stop-2, parent-stop-2")
    assertInnersAreStopped()
  }

  it("Inner stream's stop callback restarts SwitchStream, then sets another stream") {
    val f = new Fixture
    import f._
    val parent = Var[EventStream[Int]](inner1.observable)
    val switchStream = parent.signal.flattenSwitch
    var maybeSub2: Option[Subscription] = None
    inner1.onStop = startIndex => {
      if (startIndex == 1) {
        maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
        parent.set(inner2.observable)
      }
    }

    val sub1 = switchStream.addObserver(observer("obs1"))
    assert(log.flush() == "inner1-start-1")

    sub1.kill()
    assert(log.flush() == "inner1-stop-1, inner1-start-2, inner2-start-1, inner1-stop-2")

    inner1.emit(1)
    assert(log.flush() == "-")

    inner2.emit(2)
    assert(log.flush() == "obs2: 2")

    maybeSub2.get.kill()
    assert(log.flush() == "inner2-stop-1")
    assertInnersAreStopped()
  }

  // -- New inner stream fails to start

  for (parentIsSignal <- List(false, true)) {
    it(s"new inner stream's `shouldStart` throws: previous inner stream stops (parentIsSignal = $parentIsSignal)") {
      val f = new Fixture
      import f._
      val failing = EventStream.fromCustomSource[Int](
        shouldStart = _ => throw ExpectedError("shouldStart error"),
        start = (_, _, _, _) => log += "failing-start",
        stop = _ => log += "failing-stop"
      )
      val parent = Var[EventStream[Int]](inner1.observable)
      val switched = if (parentIsSignal) parent.signal.flattenSwitch else parent.signal.toStream.flattenSwitch
      val sub = switched.addObserver(observer("obs"))
      assert(log.flush() == "inner1-start-1")

      parent.set(failing)
      assert(log.flush() == "inner1-stop-1, obs: shouldStart error")

      parent.set(inner2.observable)
      assert(log.flush() == "inner2-start-1")

      inner2.emit(2)
      assert(log.flush() == "obs: 2")

      sub.kill()
      assert(log.flush() == "inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  // -- Restarted after the parent has switched

  for (parentIsSignal <- List(false, true)) {
    // Same as with other streams: they don't remember their events, signals do
    it(s"restarted after the parent's error: ${if (parentIsSignal) "emits it again" else "doesn't emit it again"} (parentIsSignal = $parentIsSignal)") {
      val f = new Fixture
      import f._
      val parent = Var[EventStream[Int]](inner1.observable)
      val switched = if (parentIsSignal) parent.signal.flattenSwitch else parent.signal.updates.flattenSwitch
      val sub = switched.addObserver(observer("obs1"))
      parent.setError(ExpectedError("parent error"))
      assert(log.flush() == (
        if (parentIsSignal) "inner1-start-1, inner1-stop-1, obs1: parent error"
        else "obs1: parent error"
      ))
      sub.kill()

      switched.addObserver(observer("obs2"))
      assert(log.flush() == (if (parentIsSignal) "obs2: parent error" else "-"))

      parent.set(inner2.observable)
      inner2.emit(2)
      assert(log.flush() == "inner2-start-1, obs2: 2")

      owner.killSubscriptions()
      assert(log.flush() == "inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  // Uses signals' updates, because in case of a regression, a custom stream could be
  // started without `onWillStart`, and then it wouldn't log anything.
  it("Signal parent switched while SwitchStream was stopped: only the new inner stream starts") {
    val f = new Fixture
    import f._
    val source1 = new LoggedSignal("source1", log)
    val source2 = new LoggedSignal("source2", log)
    val parent = Var[EventStream[Int]](source1.observable.updates)
    val switchStream = parent.signal.flattenSwitch

    val sub1 = switchStream.addObserver(observer("obs1"))
    assert(log.flush() == "source1-start-1")
    sub1.kill()
    assert(log.flush() == "source1-stop-1")

    parent.set(source2.observable.updates)
    val sub2 = switchStream.addObserver(observer("obs2"))
    assert(log.flush() == "source2-start-1")

    source2.emit(2)
    assert(log.flush() == "obs2: 2")

    sub2.kill()
    assert(log.flush() == "source2-stop-1")
  }
}
