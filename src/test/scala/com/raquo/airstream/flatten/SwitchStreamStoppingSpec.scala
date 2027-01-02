package com.raquo.airstream.flatten

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{BaseObservable, EventStream, Observable, Observer, Signal, Transaction}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, LoggedSignal, LoggedStream, OnWillStartStream, TestableOwner}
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

  // -- resetOnStop

  for (resetOnStop <- List(false, true)) {
    val action = if (resetOnStop) "forgets" else "resumes"

    it(s"resetOnStop = $resetOnStop: $action the inner stream when restarted") {
      val f = new Fixture
      import f._
      val parent = new EventBus[EventStream[Int]]
      val switchStream = new SwitchStream[Int](parent.events, resetOnStop)

      val sub1 = switchStream.addObserver(observer("obs1"))
      parent.emit(inner1.observable)
      inner1.emit(1)
      assert(log.flush() == "inner1-start-1, obs1: 1")

      sub1.kill()
      assert(log.flush() == "inner1-stop-1")

      val sub2 = switchStream.addObserver(observer("obs2"))
      assert(log.flush() == (if (resetOnStop) "-" else "inner1-start-2"))

      // Same stream as before, it must still work after we forgot it
      parent.emit(inner1.observable)
      assert(log.flush() == (if (resetOnStop) "inner1-start-2" else "-"))

      inner1.emit(2)
      assert(log.flush() == "obs2: 2")

      parent.emit(inner2.observable)
      assert(log.flush() == "inner2-start-1, inner1-stop-2")

      sub2.kill()
      assert(log.flush() == "inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  for (resetOnStop <- List(false, true)) {

    it(s"Signal parent: resetOnStop makes no difference, resetOnStop = $resetOnStop") {
      val f = new Fixture
      import f._
      val parent = Var[EventStream[Int]](inner1.observable)
      val switchStream = new SwitchStream[Int](parent.signal, resetOnStop)

      val sub1 = switchStream.addObserver(observer("obs1"))
      assert(log.flush() == "inner1-start-1")

      sub1.kill()
      assert(log.flush() == "inner1-stop-1")

      // Parent hasn't updated, so this resumes the same stream
      val sub2 = switchStream.addObserver(observer("obs2"))
      assert(log.flush() == "inner1-start-2")

      inner1.emit(1)
      assert(log.flush() == "obs2: 1")

      sub2.kill()
      assert(log.flush() == "inner1-stop-2")

      parent.set(inner2.observable)
      assert(log.flush() == "-")

      val sub3 = switchStream.addObserver(observer("obs3"))
      assert(log.flush() == "inner2-start-1")

      inner2.emit(2)
      assert(log.flush() == "obs3: 2")

      sub3.kill()
      assert(log.flush() == "inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  // Like `FetchStream`, this parent emits a new inner stream every time it starts. So, we
  // only get a new inner stream if the parent really restarts.
  for (isParentCallback <- List(false, true)) {
    val name = if (isParentCallback) "parent" else "inner stream"

    it(s"resetOnStop: started again in the $name's stop callback: restarts the parent, and uses its new inner stream") {
      val f = new Fixture
      import f._
      var maybeSub2: Option[Subscription] = None
      def restart(): Unit = maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
      lazy val parent: EventStream[EventStream[Int]] = EventStream.fromCustomSource[EventStream[Int]](
        start = (fireValue, _, getStartIndex, _) => {
          log += s"parent-start-${getStartIndex()}"
          fireValue(if (getStartIndex() == 1) inner1.observable else inner2.observable)
        },
        stop = startIndex => {
          log += s"parent-stop-$startIndex"
          if (isParentCallback && startIndex == 1) restart()
        }
      )
      lazy val switchStream: EventStream[Int] = new SwitchStream(parent, resetOnStop = true)
      inner1.onStop = _ => if (!isParentCallback) restart()

      val sub1 = switchStream.addObserver(observer("obs1"))
      assert(log.flush() == "parent-start-1, inner1-start-1")

      sub1.kill()
      assert(log.flush() == (
        if (isParentCallback) "parent-stop-1, parent-start-2, inner2-start-1, inner1-stop-1"
        else "parent-stop-1, inner1-stop-1, parent-start-2, inner2-start-1"
      ))

      inner1.emit(1)
      assert(log.flush() == "-")

      inner2.emit(2)
      assert(log.flush() == "obs2: 2")

      maybeSub2.get.kill()
      assert(log.flush() == "parent-stop-2, inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  // The old inner stream is still running while the parent's stop callback runs, but
  // SwitchStream must not listen to it anymore, see its `onStop`.
  for (isSameStream <- List(false, true)) {
    val (newStream, result) =
      if (isSameStream) ("the same stream", "gets its event once")
      else ("another stream", "doesn't get the old one's event")

    it(s"resetOnStop: parent's stop callback restarts SwitchStream with $newStream, then makes the old one emit: the new observer $result") {
      val f = new Fixture
      import f._
      var maybeSub2: Option[Subscription] = None
      val nextInner = if (isSameStream) inner1 else inner2
      lazy val parent: EventStream[EventStream[Int]] = EventStream.fromCustomSource[EventStream[Int]](
        start = (fireValue, _, getStartIndex, _) => {
          log += s"parent-start-${getStartIndex()}"
          fireValue(if (getStartIndex() == 1) inner1.observable else nextInner.observable)
        },
        stop = startIndex => {
          log += s"parent-stop-$startIndex"
          if (startIndex == 1) {
            maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
            inner1.emit(1)
          }
        }
      )
      lazy val switchStream: EventStream[Int] = new SwitchStream(parent, resetOnStop = true)

      val sub1 = switchStream.addObserver(observer("obs1"))
      assert(log.flush() == "parent-start-1, inner1-start-1")

      sub1.kill()
      assert(log.flush() == (
        if (isSameStream) "parent-stop-1, parent-start-2, obs2: 1"
        else "parent-stop-1, parent-start-2, inner2-start-1, inner1-stop-1"
      ))

      // From now on, it only observes the new inner stream, once
      nextInner.emit(2)
      assert(log.flush() == "obs2: 2")

      if (!isSameStream) {
        inner1.emit(3)
        assert(log.flush() == "-")
      }

      maybeSub2.get.kill()
      assert(log.flush() == (
        if (isSameStream) "parent-stop-2, inner1-stop-1"
        else "parent-stop-2, inner2-stop-1"
      ))
      assertInnersAreStopped()
    }
  }

  it("resetOnStop: started again and switched while stopping: keeps the new inner stream") {
    val f = new Fixture
    import f._
    val parent = new EventBus[EventStream[Int]]
    val switchStream = new SwitchStream[Int](parent.events, resetOnStop = true)
    var maybeSub2: Option[Subscription] = None
    val restartingInner = EventStream.fromCustomSource[Int](
      start = (_, _, _, _) => log += "inner-start",
      stop = _ => {
        log += "inner-stop"
        maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
        parent.emit(inner2.observable)
      }
    )

    val sub1 = switchStream.addObserver(observer("obs1"))
    parent.emit(restartingInner)
    assert(log.flush() == "inner-start")

    sub1.kill()
    assert(log.flush() == "inner-stop, inner2-start-1")

    inner2.emit(1)
    assert(log.flush() == "obs2: 1")

    // This only works if it still knows its current inner stream
    maybeSub2.get.kill()
    assert(log.flush() == "inner2-stop-1")
    assertInnersAreStopped()
  }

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

    // Ideally, obs2 would only get 2 once. But SwitchStream is in inner1's list of observers
    // twice until inner1 is done emitting. obs1 doesn't get 2, because it's already killed.
    inner1.emit(2)
    assert(log.flush() == "kill obs1, obs2: 2, obs2: 2")

    inner1.emit(3)
    assert(log.flush() == "obs2: 3")

    maybeSub2.get.kill()
    owner.killSubscriptions()
    assert(log.flush() == "inner1-stop-1")
    assertInnersAreStopped()
  }

  // Otherwise, it would be in the inner stream's list of observers twice, as above
  it("parent emits the same inner stream while that stream is emitting: the event is only emitted once") {
    val f = new Fixture
    import f._
    val switchStream = inner1.observable.map(_ => inner1.observable).flattenSwitch
    val sub = switchStream.addObserver(observer("obs"))
    inner1.emit(1)
    assert(log.flush() == "inner1-start-1, obs: 1")

    inner1.emit(2)
    assert(log.flush() == "obs: 2")

    sub.kill()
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

  for (resetOnStop <- List(false, true)) {
    it(s"Parent's stop callback restarts SwitchStream, then makes the inner stream emit, resetOnStop = $resetOnStop") {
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
      lazy val switchStream: EventStream[Int] = new SwitchStream(parent, resetOnStop)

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

  // -- Stopped while switching

  for {
    callback <- List("shouldStart", "start")
    parentIsSignal <- List(false, true)
    resetOnStop <- List(false, true)
    isRestarted <- List(false, true)
  } {
    val action = if (isRestarted) "stops and restarts" else "stops"

    it(s"new inner stream's `$callback` $action SwitchStream: that stream doesn't leak (parentIsSignal = $parentIsSignal, resetOnStop = $resetOnStop)") {
      val f = new Fixture
      import f._
      var maybeSub1: Option[Subscription] = None
      var maybeSub2: Option[Subscription] = None
      var emitNext: Int => Unit = _ => ()
      val parent = Var[EventStream[Int]](inner1.observable)
      val switchStream = new SwitchStream[Int](
        if (parentIsSignal) parent.signal else parent.signal.toStream,
        resetOnStop
      )
      def killObs1(): Unit = {
        log += "kill obs1"
        maybeSub1.get.kill()
        if (isRestarted) maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
      }
      val next = EventStream.fromCustomSource[Int](
        shouldStart = startIndex => {
          if (callback == "shouldStart" && startIndex == 1) killObs1()
          true
        },
        start = (fireValue, _, getStartIndex, _) => {
          log += s"next-start-${getStartIndex()}"
          emitNext = fireValue
          if (callback == "start" && getStartIndex() == 1) killObs1()
        },
        stop = startIndex => log += s"next-stop-$startIndex"
      )

      maybeSub1 = Some(switchStream.addObserver(observer("obs1")))
      assert(log.flush() == "inner1-start-1")

      // `next` always finishes starting before it can stop
      parent.set(next)
      val started = if (callback == "start") "next-start-1, kill obs1" else "kill obs1, next-start-1"
      if (isRestarted) {
        // If it has forgotten `next`, it gets it again, because the parent is still emitting
        // it, and the restart has added SwitchStream to the parent's observers again.
        assert(log.flush() == (
          if (resetOnStop && !parentIsSignal) s"$started, next-stop-1, inner1-stop-1, next-start-2"
          else s"$started, inner1-stop-1"
        ))
      } else {
        assert(log.flush() == s"$started, next-stop-1, inner1-stop-1")
        assert(BaseObservable.numObservers(next) == 0)

        maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
        if (resetOnStop && !parentIsSignal) {
          assert(log.flush() == "-")
          parent.set(next)
        }
        assert(log.flush() == "next-start-2")
      }

      emitNext(1)
      assert(log.flush() == "obs2: 1")

      parent.set(inner2.observable)
      assert(log.flush() == (
        if (isRestarted && !(resetOnStop && !parentIsSignal)) "inner2-start-1, next-stop-1"
        else "inner2-start-1, next-stop-2"
      ))

      emitNext(2)
      assert(log.flush() == "-")

      inner2.emit(3)
      assert(log.flush() == "obs2: 3")

      maybeSub2.get.kill()
      assert(log.flush() == "inner2-stop-1")
      assert(BaseObservable.numObservers(next) == 0)
      assertInnersAreStopped()
    }
  }

  for {
    parentIsSignal <- List(false, true)
    resetOnStop <- List(false, true)
    numRestarts <- List(1, 2, 3)
    isStoppedLast <- List(false, true)
  } {
    val action = s"restarts SwitchStream $numRestarts times" + (if (isStoppedLast) ", then stops it" else "")

    it(s"new inner stream's `shouldStart` $action: SwitchStream observes that stream ${if (isStoppedLast) "0 times" else "once"} (parentIsSignal = $parentIsSignal, resetOnStop = $resetOnStop)") {
      val f = new Fixture
      import f._
      var maybeSub: Option[Subscription] = None
      var emitNext: Int => Unit = _ => ()
      val parent = Var[EventStream[Int]](inner1.observable)
      val switchStream = new SwitchStream[Int](
        if (parentIsSignal) parent.signal else parent.signal.toStream,
        resetOnStop
      )
      val next = EventStream.fromCustomSource[Int](
        shouldStart = startIndex => {
          if (startIndex == 1) {
            (1 to numRestarts).foreach { i =>
              maybeSub.get.kill()
              maybeSub = Some(switchStream.addObserver(observer(s"restart$i")))
            }
            if (isStoppedLast) maybeSub.get.kill()
          }
          true
        },
        start = (fireValue, _, getStartIndex, _) => {
          log += s"next-start-${getStartIndex()}"
          emitNext = fireValue
        },
        stop = startIndex => log += s"next-stop-$startIndex"
      )

      maybeSub = Some(switchStream.addObserver(observer("obs")))
      assert(log.flush() == "inner1-start-1")

      // With `resetOnStop`, it gets `next` from the parent again, as in the test above
      parent.set(next)
      assert(log.flush() == (
        if (isStoppedLast) "next-start-1, next-stop-1, inner1-stop-1"
        else if (resetOnStop && !parentIsSignal) "next-start-1, next-stop-1, inner1-stop-1, next-start-2"
        else "next-start-1, inner1-stop-1"
      ))
      assert(BaseObservable.numObservers(next) == (if (isStoppedLast) 0 else 1))

      emitNext(1)
      assert(log.flush() == (if (isStoppedLast) "-" else s"restart$numRestarts: 1"))

      if (!isStoppedLast) {
        maybeSub.get.kill()
        assert(log.flush() == (
          if (resetOnStop && !parentIsSignal) "next-stop-2" else "next-stop-1"
        ))
      }
      assert(BaseObservable.numObservers(next) == 0)
      assertInnersAreStopped()
    }
  }

  for {
    parentIsSignal <- List(false, true)
    isRestarted <- List(false, true)
  } {
    val action = if (isRestarted) "restarts SwitchStream, and then" else "stops SwitchStream, and then"

    it(s"new inner stream's `shouldStart` $action makes the parent emit another stream: the new inner stream doesn't leak (parentIsSignal = $parentIsSignal)") {
      val f = new Fixture
      import f._
      var maybeSub: Option[Subscription] = None
      val parent = Var[EventStream[Int]](inner1.observable)
      val switchStream = new SwitchStream[Int](
        if (parentIsSignal) parent.signal else parent.signal.toStream
      )
      val next = EventStream.fromCustomSource[Int](
        shouldStart = _ => {
          maybeSub.get.kill()
          if (isRestarted) maybeSub = Some(switchStream.addObserver(observer("obs2")))
          parent.set(inner2.observable)
          true
        },
        start = (_, _, _, _) => log += "next-start",
        stop = _ => log += "next-stop"
      )

      maybeSub = Some(switchStream.addObserver(observer("obs1")))
      assert(log.flush() == "inner1-start-1")

      // The parent only emits `inner2` after SwitchStream has switched to `next`
      parent.set(next)
      assert(log.flush() == (
        if (isRestarted) "next-start, inner1-stop-1, inner2-start-1, next-stop"
        else "next-start, next-stop, inner1-stop-1"
      ))
      assert(BaseObservable.numObservers(next) == 0)

      inner2.emit(1)
      assert(log.flush() == (if (isRestarted) "obs2: 1" else "-"))

      if (isRestarted) {
        maybeSub.get.kill()
        assert(log.flush() == "inner2-stop-1")
      }
      assertInnersAreStopped()
    }
  }

  // Same as when starting it with `addObserver`: streams of signals catch up first, and
  // new events come after that, see `notes/onStart-batching-vs-ordering.md`.
  it("new inner stream's `shouldStart` updates a Var: the inner stream first emits the update that it missed while it was stopped") {
    val f = new Fixture
    import f._
    val number = Var(0)
    val source = EventStream.fromCustomSource[Int](
      shouldStart = startIndex => { if (startIndex == 2) number.set(6); true },
      start = (_, _, _, _) => (),
      stop = _ => ()
    )
    val next = number.signal.combineWithFn(source.startWith(0))((n, _) => n).updates
    val parent = new EventBus[EventStream[Int]]

    next.addObserver(observer("obs1")).kill()
    number.set(5)

    val sub2 = parent.events.flattenSwitch.addObserver(observer("obs2"))
    parent.emit(next)
    assert(log.flush() == "obs2: 5, obs2: 6")

    sub2.kill()
    assert(BaseObservable.numObservers(next) == 0)
  }

  for {
    resetOnStop <- List(false, true)
    isRestarted <- List(false, true)
  } {
    val action = if (isRestarted) "stops and restarts" else "stops"

    it(s"Stream parent emits an error, and then the inner stream's stop callback $action SwitchStream: the inner stream doesn't leak (resetOnStop = $resetOnStop)") {
      val f = new Fixture
      import f._
      val parent = new EventBus[EventStream[Int]]
      val switchStream = new SwitchStream[Int](parent.events, resetOnStop)
      // Two sources, because if `merged` was started again while it's stopping, and then
      // not stopped, it would still observe `inner2`.
      val merged = EventStream.merge(inner1.observable, inner2.observable)
      var maybeSub1: Option[Subscription] = None
      var maybeSub2: Option[Subscription] = None
      inner1.onStop = startIndex => {
        if (startIndex == 1) {
          log += "kill obs1"
          maybeSub1.get.kill()
          if (isRestarted) maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
        }
      }

      maybeSub1 = Some(switchStream.addObserver(observer("obs1")))
      parent.emit(merged)
      assert(log.flush() == "inner1-start-1, inner2-start-1")

      parent.emitTry(Failure(error))
      if (isRestarted) {
        // Ideally, obs2 would only get the error once. But SwitchStream is in the parent's
        // list of observers twice until the parent is done emitting.
        withClue("[known limitation] ") {
          assert(log.flush() ==
            "inner1-stop-1, kill obs1, inner2-stop-1, obs2: parent error, obs2: parent error"
          )
        }
      } else {
        assert(log.flush() == "inner1-stop-1, kill obs1, inner2-stop-1")
      }
      assert(BaseObservable.numObservers(merged) == 0)
      assertInnersAreStopped()

      if (!isRestarted) {
        maybeSub2 = Some(switchStream.addObserver(observer("obs2")))
        assert(log.flush() == "-")
      }

      parent.emit(merged)
      assert(log.flush() == "inner1-start-2, inner2-start-2")

      inner2.emit(1)
      assert(log.flush() == "obs2: 1")

      maybeSub2.get.kill()
      assert(log.flush() == "inner1-stop-2, inner2-stop-2")
      assertInnersAreStopped()
    }
  }

  // -- Parent or inner stream fails on restart

  for (resetOnStop <- List(false, true)) {
    it(s"Signal parent's `combineWithFn` callback throws on restart: emits the error once, and can recover (resetOnStop = $resetOnStop)") {
      val f = new Fixture
      import f._
      val number = Var(1)
      val parent = number.signal.combineWithFn(Signal.fromValue(0)) { (n, _) =>
        if (n < 0) throw error
        if (n == 1) inner1.observable else inner2.observable
      }
      val switchStream = new SwitchStream[Int](parent, resetOnStop)

      val sub1 = switchStream.addObserver(observer("obs1"))
      assert(log.flush() == "inner1-start-1")
      sub1.kill()
      assert(log.flush() == "inner1-stop-1")

      // The previous inner stream doesn't start
      number.set(-1)
      val sub2 = switchStream.addObserver(observer("obs2"))
      assert(log.flush() == "obs2: parent error")

      number.set(1)
      assert(log.flush() == "inner1-start-2")
      inner1.emit(1)
      assert(log.flush() == "obs2: 1")
      sub2.kill()
      assert(log.flush() == "inner1-stop-2")

      number.set(-1)
      val sub3 = switchStream.addObserver(observer("obs3"))
      assert(log.flush() == "obs3: parent error")
      sub3.kill()
      assert(log.flush() == "-")

      // Now it returns another inner stream
      number.set(2)
      val sub4 = switchStream.addObserver(observer("obs4"))
      assert(log.flush() == "inner2-start-1")
      inner2.emit(2)
      assert(log.flush() == "obs4: 2")
      sub4.kill()
      assert(log.flush() == "inner2-stop-1")
      assert(BaseObservable.numObservers(parent) == 0)
      assertInnersAreStopped()
    }
  }

  for {
    parentIsSignal <- List(false, true)
    (name, makeInner) <- List[(String, (LoggedStream, Signal[Int], () => Unit) => EventStream[Int])](
      ("`start`", (source, _, throwIfNeeded) => EventStream.merge(
        source.observable,
        EventStream.fromCustomSource[Int](start = (_, _, _, _) => throwIfNeeded(), stop = _ => ())
      )),
      ("`shouldStart`", (source, _, throwIfNeeded) => EventStream.merge(
        source.observable,
        EventStream.fromCustomSource[Int](
          shouldStart = _ => { throwIfNeeded(); true }, start = (_, _, _, _) => (), stop = _ => ()
        )
      )),
      ("`combineWithFn` callback", (source, signal, throwIfNeeded) =>
        source.observable.startWith(0).combineWithFn(signal) { (n, _) => throwIfNeeded(); n }.updates
      )
    )
  } {
    it(s"inner stream's $name throws on restart: emits the error once, and can switch and stop (parentIsSignal = $parentIsSignal)") {
      val f = new Fixture
      import f._
      var shouldThrow = false
      // Changes while `switchStream` is stopped, so that `combineWithFn` runs its callback
      // on restart
      val number = Var(0)
      val failing = makeInner(inner1, number.signal, () => if (shouldThrow) throw ExpectedError("inner error"))
      val parent = Var[EventStream[Int]](failing)
      val parentObservable: Observable[EventStream[Int]] =
        if (parentIsSignal) parent.signal else parent.signal.toStream
      val switchStream = new SwitchStream[Int](parentObservable)

      val sub1 = switchStream.addObserver(observer("obs1"))
      assert(log.flush() == "inner1-start-1")
      inner1.emit(1)
      assert(log.flush() == "obs1: 1")
      sub1.kill()
      assert(log.flush() == "inner1-stop-1")

      shouldThrow = true
      number.set(1)
      val sub2 = switchStream.addObserver(observer("obs2"))
      assert(log.flush() == "inner1-start-2, obs2: inner error")

      parent.set(inner2.observable)
      assert(log.flush() == "inner2-start-1, inner1-stop-2")
      inner2.emit(3)
      assert(log.flush() == "obs2: 3")

      sub2.kill()
      assert(log.flush() == "inner2-stop-1")
      assert(BaseObservable.numObservers(parentObservable) == 0)
      assertInnersAreStopped()
    }
  }

  // -- New inner stream fails to start

  for (parentIsSignal <- List(false, true)) {
    it(s"new inner stream's `onWillStart` throws: previous inner stream stops (parentIsSignal = $parentIsSignal)") {
      val f = new Fixture
      import f._
      val failing = new OnWillStartStream[Int](throw ExpectedError("onWillStart error"))
      val parent = Var[EventStream[Int]](inner1.observable)
      val switched = if (parentIsSignal) parent.signal.flattenSwitch else parent.signal.toStream.flattenSwitch
      val sub = switched.addObserver(observer("obs"))
      assert(log.flush() == "inner1-start-1")

      parent.set(failing)
      assert(log.flush() == "inner1-stop-1, obs: onWillStart error")

      parent.set(inner2.observable)
      assert(log.flush() == "inner2-start-1")

      inner2.emit(2)
      assert(log.flush() == "obs: 2")

      sub.kill()
      assert(log.flush() == "inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  // See also the same test for `flattenSwitch` in `FailedStartSpec`
  it("resetOnStop: inner stream's `shouldStart` throws: emits the error, and doesn't call it again when stopping") {
    val f = new Fixture
    import f._
    val failing = EventStream.fromCustomSource[Int](
      shouldStart = ix => { log += s"shouldStart-$ix"; throw ExpectedError("shouldStart error") },
      start = (_, _, _, _) => log += "failing-start",
      stop = _ => log += "failing-stop"
    )
    val parent = new EventBus[EventStream[Int]]
    val switchStream = new SwitchStream[Int](parent.events, resetOnStop = true)

    val sub1 = switchStream.addObserver(observer("obs1"))
    parent.emit(failing)
    assert(log.flush() == "shouldStart-1, obs1: shouldStart error")

    sub1.kill()
    assert(log.flush() == "-")

    val sub2 = switchStream.addObserver(observer("obs2"))
    parent.emit(inner1.observable)
    inner1.emit(1)
    assert(log.flush() == "inner1-start-1, obs2: 1")

    sub2.kill()
    assert(log.flush() == "inner1-stop-1")
    assertInnersAreStopped()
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
