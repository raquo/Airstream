package com.raquo.airstream.flatten

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{Observer, Signal, Transaction}
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, LoggedSignal, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.Var

import scala.util.{Failure, Success}

/** What happens if [[SwitchSignal]]'s parent emits while `SwitchSignal` is stopping, or if
  * something starts it again at that time. See also: [[SwitchStreamStoppingSpec]] and
  * `RestartWhileStoppingSpec`.
  */
class SwitchSignalStoppingSpec extends UnitSpec with FailOnUnhandledErrors {

  private class Fixture {

    implicit val owner: TestableOwner = new TestableOwner

    val log: Log = new Log

    val source1: LoggedSignal = new LoggedSignal("inner1", log)

    val source2: LoggedSignal = new LoggedSignal("inner2", log)

    val inner1: Signal[Int] = source1.observable

    /** Its values are different from `inner1`, so that we can tell them apart */
    val inner2: Signal[Int] = source2.observable.map(_ + 100)

    /** Check that nothing observes either of the inner signals */
    def assertInnersAreStopped(): Unit = {
      assert(!source1.isRunning)
      assert(!source2.isRunning)
    }
  }

  private val error: ExpectedError = ExpectedError("parent error")

  // -- Stopped while the parent is emitting

  for {
    // The observer that stops SwitchSignal gets the parent's event before SwitchSignal does
    (observerKind, transform) <- List[(String, Signal[Signal[Int]] => Signal[Signal[Int]])](
      ("an external observer", identity),
      ("an internal observer", _.map(identity))
    )
    isRestarted <- List(false, true)
  } {
    val action = if (isRestarted) "stops and restarts" else "stops"

    it(s"$observerKind of the parent's new signal $action SwitchSignal") {
      val f = new Fixture
      import f._
      val parent = Var[Signal[Int]](inner1)
      val switchSignal = parent.signal.flattenSwitch
      var maybeSub1: Option[Subscription] = None
      var maybeSub2: Option[Subscription] = None
      transform(parent.signal).addObserver(Observer { signal =>
        if (signal eq inner2) {
          log += "kill obs1"
          maybeSub1.get.kill()
          if (isRestarted) maybeSub2 = Some(switchSignal.addObserver(log.observer("obs2")))
        }
      })

      maybeSub1 = Some(switchSignal.addObserver(log.observer("obs1")))
      assert(log.flush() == "obs1: 0, inner1-start-1")

      source1.emit(1)
      assert(log.flush() == "obs1: 1")

      parent.set(inner2)
      if (isRestarted) {
        assert(log.flush() == "kill obs1, inner1-stop-1, obs2: 100, inner2-start-1")
      } else {
        assert(log.flush() == "kill obs1, inner1-stop-1")
        assertInnersAreStopped()

        maybeSub2 = Some(switchSignal.addObserver(log.observer("obs2")))
        assert(log.flush() == "obs2: 100, inner2-start-1")
      }

      source1.emit(2)
      assert(log.flush() == "-")

      source2.emit(3)
      assert(log.flush() == "obs2: 103")

      maybeSub2.get.kill()
      assert(log.flush() == "inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  it("An observer of the parent's new signal stops SwitchSignal, next observer gets the new value") {
    // Inner signals that never update, so their update IDs are the same
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val val1 = Signal.fromValue(1)
    val val2 = Signal.fromValue(2)
    val parent = Var[Signal[Int]](val1)
    val switchSignal = parent.signal.flattenSwitch
    var maybeSub1: Option[Subscription] = None
    parent.signal.foreach { signal =>
      if (signal eq val2) maybeSub1.get.kill()
    }

    maybeSub1 = Some(switchSignal.addObserver(log.observer("obs1")))
    assert(log.flush() == "obs1: 1")

    parent.set(val2)
    assert(log.flush() == "-")

    switchSignal.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: 2")
  }

  it("An observer of the parent's error stops SwitchSignal") {
    val f = new Fixture
    import f._
    val parent = Var[Signal[Int]](inner1)
    val switchSignal = parent.signal.flattenSwitch
    var maybeSub1: Option[Subscription] = None
    parent.signal.addObserver(Observer.fromTry[Signal[Int]] {
      case Failure(_) =>
        log += "kill obs1"
        maybeSub1.get.kill()
      case Success(_) => ()
    })

    maybeSub1 = Some(switchSignal.addObserver(log.observer("obs1")))
    assert(log.flush() == "obs1: 0, inner1-start-1")

    parent.setTry(Failure(error))
    assert(log.flush() == "kill obs1, inner1-stop-1")
    assertInnersAreStopped()

    val sub2 = switchSignal.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: ERR parent error")

    parent.set(inner2)
    assert(log.flush() == "obs2: 100, inner2-start-1")

    sub2.kill()
    assert(log.flush() == "inner2-stop-1")
    assertInnersAreStopped()
  }

  // -- Inner signal's `stop` callback updates the parent

  for (isInTransaction <- List(false, true)) {
    val where = if (isInTransaction) "inside" else "outside of"

    it(s"Inner signal's stop callback sets another signal, $where a transaction") {
      val f = new Fixture
      import f._
      val parent = Var[Signal[Int]](inner1)
      val switchSignal = parent.signal.flattenSwitch
      source1.onStop = _ => parent.set(inner2)

      val sub1 = switchSignal.addObserver(log.observer("obs1"))
      assert(log.flush() == "obs1: 0, inner1-start-1")

      if (isInTransaction) {
        Transaction(_ => sub1.kill())
      } else {
        sub1.kill()
      }
      assert(log.flush() == "inner1-stop-1")
      assertInnersAreStopped()

      val sub2 = switchSignal.addObserver(log.observer("obs2"))
      assert(log.flush() == "obs2: 100, inner2-start-1")

      source2.emit(1)
      assert(log.flush() == "obs2: 101")

      sub2.kill()
      assert(log.flush() == "inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  // -- Restarted from a `stop` callback, with another inner signal

  for (isUpdatedFirst <- List(true, false)) {
    val action = if (isUpdatedFirst) {
      "sets another signal, then restarts SwitchSignal"
    } else {
      "restarts SwitchSignal, then sets another signal"
    }

    it(s"Parent's stop callback $action") {
      val f = new Fixture
      import f._
      var maybeSub2: Option[Subscription] = None
      val parent = new LoggedSignal("parent", log)
      val switchSignal = parent.observable.flatMapSwitch(v => if (v == 0) inner1 else inner2)
      parent.onStop = startIndex => {
        if (startIndex == 1) {
          if (isUpdatedFirst) parent.emit(1)
          maybeSub2 = Some(switchSignal.addObserver(log.observer("obs2")))
          if (!isUpdatedFirst) parent.emit(1)
        }
      }

      val sub1 = switchSignal.addObserver(log.observer("obs1"))
      assert(log.flush() == "obs1: 0, parent-start-1, inner1-start-1")

      sub1.kill()
      if (isUpdatedFirst) {
        assert(log.flush() ==
          "inner1-stop-1, parent-stop-1, obs2: 100, parent-start-2, inner2-start-1"
        )
      } else {
        assert(log.flush() ==
          "inner1-stop-1, parent-stop-1, obs2: 0, parent-start-2, inner1-start-2, " +
            "obs2: 100, inner2-start-1, inner1-stop-2"
        )
      }

      source1.emit(1)
      assert(log.flush() == "-")

      source2.emit(2)
      assert(log.flush() == "obs2: 102")

      maybeSub2.get.kill()
      assert(log.flush() == "inner2-stop-1, parent-stop-2")
      assertInnersAreStopped()
    }

    it(s"Inner signal's stop callback $action") {
      val f = new Fixture
      import f._
      val parent = Var[Signal[Int]](inner1)
      val switchSignal = parent.signal.flattenSwitch
      var maybeSub2: Option[Subscription] = None
      source1.onStop = startIndex => {
        if (startIndex == 1) {
          if (isUpdatedFirst) parent.set(inner2)
          maybeSub2 = Some(switchSignal.addObserver(log.observer("obs2")))
          if (!isUpdatedFirst) parent.set(inner2)
        }
      }

      val sub1 = switchSignal.addObserver(log.observer("obs1"))
      assert(log.flush() == "obs1: 0, inner1-start-1")

      sub1.kill()
      if (isUpdatedFirst) {
        assert(log.flush() == "inner1-stop-1, obs2: 100, inner2-start-1")
      } else {
        assert(log.flush() ==
          "inner1-stop-1, obs2: 0, inner1-start-2, obs2: 100, inner2-start-1, inner1-stop-2"
        )
      }

      source1.emit(1)
      assert(log.flush() == "-")

      source2.emit(2)
      assert(log.flush() == "obs2: 102")

      maybeSub2.get.kill()
      assert(log.flush() == "inner2-stop-1")
      assertInnersAreStopped()
    }
  }

  it("Parent's stop callback restarts SwitchSignal, then makes the inner signal emit") {
    val f = new Fixture
    import f._
    var maybeSub2: Option[Subscription] = None
    val parent = new LoggedSignal("parent", log)
    val switchSignal = parent.observable.flatMapSwitch(_ => inner1)
    parent.onStop = startIndex => {
      if (startIndex == 1) {
        maybeSub2 = Some(switchSignal.addObserver(log.observer("obs2")))
        source1.emit(1)
      }
    }

    val sub1 = switchSignal.addObserver(log.observer("obs1"))
    assert(log.flush() == "obs1: 0, parent-start-1, inner1-start-1")

    sub1.kill()
    assert(log.flush() ==
      "inner1-stop-1, parent-stop-1, obs2: 0, parent-start-2, inner1-start-2, obs2: 1"
    )

    maybeSub2.get.kill()
    assert(log.flush() == "inner1-stop-2, parent-stop-2")
    assertInnersAreStopped()
  }
}
