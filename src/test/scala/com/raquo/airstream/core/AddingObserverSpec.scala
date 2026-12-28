package com.raquo.airstream.core

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedSignal, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.{DynamicOwner, DynamicSubscription, Subscription}
import com.raquo.airstream.state.Var

import scala.util.Success

/** While an observer is being added, user code can add and remove other observers of the
  * same observables, e.g. when the new observer gets the signal's initial value.
  *
  * All tests check the exact sequence of starts, stops and events.
  */
class AddingObserverSpec extends UnitSpec with FailOnUnhandledErrors {

  // -- Observers of the same signal

  it("observer adds another observer of the same signal on its first value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)
    var isFirst = true

    a.observable.foreach { v =>
      log += s"obs1: $v"
      if (isFirst) {
        isFirst = false
        a.observable.addObserver(log.observer("obs2"))
      }
    }
    assert(log.flush() == "obs1: 0, obs2: 0, a-start-1")

    a.emit(1)
    assert(log.flush() == "obs1: 1, obs2: 1")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1")
  }

  it("observer restarts its owner on its first value") {
    val log = new Log
    val a = new LoggedSignal("a", log)
    val signal = a.observable.map { v =>
      log += s"map: $v"
      v
    }
    val dynamicOwner = new DynamicOwner(() => fail("Accessed dynamic owner after it was killed"))
    dynamicOwner.activate()
    var isFirst = true

    DynamicSubscription.subscribeFn[Int](
      dynamicOwner,
      signal,
      { v =>
        log += s"obs: $v"
        if (isFirst) {
          isFirst = false
          dynamicOwner.deactivate()
          dynamicOwner.activate()
        }
      }
    )
    assert(log.flush() == "map: 0, obs: 0, obs: 0, a-start-1")

    a.emit(1)
    assert(log.flush() == "map: 1, obs: 1")

    dynamicOwner.deactivate()
    assert(log.flush() == "a-stop-1")

    dynamicOwner.activate()
    assert(log.flush() == "obs: 1, a-start-2")

    dynamicOwner.deactivate()
    assert(log.flush() == "a-stop-2")
  }

  it("new observer of a running signal removes all observers on its first value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)

    a.observable.addObserver(log.observer("obs1"))
    assert(log.flush() == "obs1: 0, a-start-1")

    a.observable.foreach { v =>
      log += s"obs2: $v"
      owner.killSubscriptions()
    }
    assert(log.flush() == "obs2: 0, a-stop-1")

    a.observable.addObserver(log.observer("obs3"))
    assert(log.flush() == "obs3: 0, a-start-2")
  }

  it("first observer adds another one, and then removes both") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)

    a.observable.foreach { v =>
      log += s"obs1: $v"
      a.observable.addObserver(log.observer("obs2"))
      owner.killSubscriptions()
    }
    assert(log.flush() == "obs1: 0, obs2: 0, a-start-1, a-stop-1")
  }

  // `outer`'s observer replaces the inner observer on every value, like Laminar's
  // `child <-- a.map(v => div(a.map(f) --> observer))`.
  //
  // `outer` starts observing `a` before the first `inner` does, not only before the later
  // ones. So, the replaced inner observer never gets the update that replaces it. We
  // could also send it that update first, like in the next test, but it must be the same
  // each time.
  it("[characterization] observer of a derived signal doesn't get the update that replaces it") {
    val log = new Log
    val a = new LoggedSignal("a", log)
    val outerOwner = new TestableOwner
    val innerOwner = new TestableOwner

    a.observable.map(identity).foreach { v =>
      log += s"outer: $v"
      innerOwner.killSubscriptions()
      a.observable.map(identity).addObserver(log.observer(s"inner-$v"))(innerOwner)
    }(outerOwner)
    assert(log.flush() == "outer: 0, inner-0: 0, a-start-1")

    a.emit(1)
    assert(log.flush() == "outer: 1, inner-1: 1")

    a.emit(2)
    assert(log.flush() == "outer: 2, inner-2: 2")
  }

  // This is inconsistent with the test above. A signal sends its updates to its external
  // observers first, and only then to the observables that depend on it.
  it("[characterization] direct observer of the source gets the update that replaces it") {
    val log = new Log
    val a = new LoggedSignal("a", log)
    val outerOwner = new TestableOwner
    val innerOwner = new TestableOwner

    a.observable.map(identity).foreach { v =>
      log += s"outer: $v"
      innerOwner.killSubscriptions()
      a.observable.addObserver(log.observer(s"inner-$v"))(innerOwner)
    }(outerOwner)
    assert(log.flush() == "outer: 0, inner-0: 0, a-start-1")

    a.emit(1)
    assert(log.flush() == "inner-0: 1, outer: 1, inner-1: 1")

    a.emit(2)
    assert(log.flush() == "inner-1: 2, outer: 2, inner-2: 2")
  }

  it("signal's `map` callback adds an observer to that signal while it's starting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)
    var isFirst = true

    lazy val signal: Signal[Int] = a.observable.map { v =>
      if (isFirst) {
        isFirst = false
        signal.addObserver(log.observer("inner"))
      }
      v
    }

    signal.addObserver(log.observer("obs"))
    assert(log.flush() == "inner: 0, obs: 0, a-start-1")

    a.emit(1)
    assert(log.flush() == "inner: 1, obs: 1")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1")

    signal.addObserver(log.observer("obs"))
    assert(log.flush() == "obs: 1, a-start-2")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-2")
  }

  it("signal's `map` callback adds an observer to that signal while it's restarting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)
    var shouldAddObserver = false

    lazy val signal: Signal[Int] = a.observable.map { v =>
      if (shouldAddObserver) {
        shouldAddObserver = false
        signal.addObserver(log.observer("inner"))
      }
      v
    }

    a.observable.addObserver(log.observer("a"))
    signal.addObserver(log.observer("obs1")).kill()
    assert(log.flush() == "a: 0, a-start-1, obs1: 0")

    a.emit(1)
    assert(log.flush() == "a: 1")

    // `signal` missed that update, so its `map` callback runs when it restarts. Ideally,
    // the inner observer would get 1 too. But it's added before the callback returns, so
    // it can only get the old value.
    shouldAddObserver = true
    signal.addObserver(log.observer("obs2"))
    withClue("[known limitation] ") {
      assert(log.flush() == "inner: 0, obs2: 1")
    }

    a.emit(2)
    assert(log.flush() == "a: 2, inner: 2, obs2: 2")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1")
  }

  // The owner kills its subscriptions in the order that they were created
  it("[characterization] signal's observer is removed before those that its `map` callback added while starting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)
    val b = new LoggedSignal("b", log)
    val signal = a.observable.map { v =>
      b.observable.addObserver(log.observer("inner"))
      v
    }

    signal.addObserver(log.observer("outer"))
    assert(log.flush() == "inner: 0, b-start-1, outer: 0, a-start-1")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1, b-stop-1")
  }

  it("source's `start` callback adds another observer of the same source") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    var isFirst = true
    lazy val a: Signal[Int] = Signal.fromCustomSource[Int](
      Success(0),
      start = (_, _, _, _) => {
        log += "start"
        if (isFirst) {
          isFirst = false
          a.addObserver(log.observer("obs2"))
        }
      },
      stop = _ => log += "stop"
    )
    a.addObserver(log.observer("obs1"))
    assert(log.flush() == "obs1: 0, start, obs2: 0")

    owner.killSubscriptions()
    assert(log.flush() == "stop")
  }

  it("signal whose observer is replaced doesn't miss the event on its way to it") {
    // When `prev` is removed, `parent` keeps running, because `child` is already
    // observing it. If it restarted, it would update its value, and then it would skip
    // the event.

    def test(makeParent: Signal[Int] => Signal[Int])(expected: String*): Unit = {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val a = new LoggedSignal("a", log)
      val parent = makeParent(a.observable)
      val child = parent.map(identity)
      var maybePrev: Option[Subscription] = None

      // Gets the event before `parent`
      a.observable.foreach { v =>
        if (v == 1) {
          child.foreach { childValue =>
            log += s"child: $childValue"
            maybePrev.foreach(_.kill())
            maybePrev = None
          }
        }
      }
      maybePrev = Some(parent.foreach(_ => ()))
      assert(log.flush() == "a-start-1")

      // The first value is outdated, because `parent` didn't get the event yet
      a.emit(1)
      val log1 = log.flush()
      a.emit(2)
      val log2 = log.flush()
      assert(List(log1, log2) == expected.toList)

      owner.killSubscriptions()
      assert(log.flush() == "a-stop-1")
    }

    test(_.map(_ * 10))("child: 0, child: 10", "child: 20")
    test(_.foldLeft(identity)(_ + _))("child: 0, child: 1", "child: 3")
  }

  // -- Observer removes itself on its first value

  it("observer removes itself on its first value, next observer gets the current value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val number = Var(1)
    val a = new LoggedSignal("a", log)
    val parent = number.signal.combineWithFn(a.observable)(_ * 10 + _)
    val child = parent.map(_ + 1)

    child.foreach { v =>
      log += s"early: $v"
      owner.killSubscriptions()
    }
    assert(log.flush() == "early: 11, a-start-1, a-stop-1")

    number.set(2)
    assert(log.flush() == "-")

    child.addObserver(log.observer("late"))
    assert(log.flush() == "late: 21, a-start-2")

    number.set(3)
    assert(log.flush() == "late: 31")

    a.emit(4)
    assert(log.flush() == "late: 35")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-2")
  }

  it("observer removes itself on its first value, distinct parent doesn't repeat its value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val number = Var(1)
    val distinct = number.signal.distinct

    distinct.map(identity).foreach { v =>
      log += s"early: $v"
      owner.killSubscriptions()
    }
    assert(log.flush() == "early: 1")

    number.set(2)
    assert(distinct.now() == 2)
    distinct.addObserver(log.observer("late"))
    assert(log.flush() == "late: 2")

    number.set(2)
    assert(log.flush() == "-")

    number.set(3)
    assert(log.flush() == "late: 3")
  }

  // Ideally, `a` would not start here, because nobody needs it anymore. But starting and
  // stopping it is the simplest way to reset it and its parents, so that the next observer
  // gets the current value.
  it("[known limitation] source starts and stops if its only observer removes itself on its first value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)

    a.observable.foreach { v =>
      log += s"obs1: $v"
      owner.killSubscriptions()
    }
    assert(log.flush() == "obs1: 0, a-start-1, a-stop-1")

    a.observable.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: 0, a-start-2")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-2")
  }

  // Same cause as above. Ideally, `obs2` would get `1`, because `obs1` didn't.
  it("[known limitation] observer removes itself on its first value, one-time event is lost") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val signal = EventStream.fromValue(1, emitOnce = true).startWith(0)

    signal.foreach { v =>
      log += s"obs1: $v"
      owner.killSubscriptions()
    }
    assert(log.flush() == "obs1: 0")

    signal.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: 0")
  }

  // `y` starts and stops while `x` is starting. `a` must not stop then, because `x` needs
  // it.
  it("sibling's observer removes itself on its first value, source keeps running") {
    implicit val owner: TestableOwner = new TestableOwner
    val owner2 = new TestableOwner
    val log = new Log
    val a = new LoggedStream("a", log)
    val parent = a.observable.startWith(0)
    val x = parent.map(identity)
    val y = parent.map(_ + 100)

    val sub = x.foreach { v =>
      log += s"x: $v"
      y.foreach { w =>
        log += s"y: $w"
        owner2.killSubscriptions()
      }(owner2)
    }
    assert(log.flush() == "x: 0, y: 100, a-start-1")

    a.emit(1)
    assert(log.flush() == "x: 1, y: 101")

    sub.kill()
    assert(log.flush() == "a-stop-1")
  }

  it("observer removes itself on its first value while the parent is emitting") {
    implicit val owner: TestableOwner = new TestableOwner
    val owner2 = new TestableOwner
    val log = new Log
    val number = Var(1)
    val a = new LoggedSignal("a", log)
    val child = number.signal.combineWithFn(a.observable)(_ * 10 + _)

    number.signal.foreach { n =>
      if (n == 2) child.foreach { v =>
        log += s"early: $v"
        owner2.killSubscriptions()
      }(owner2)
    }
    number.set(2)
    assert(log.flush() == "early: 20, a-start-1, a-stop-1")

    number.set(3)
    child.addObserver(log.observer("late"))
    assert(log.flush() == "late: 30, a-start-2")

    number.set(4)
    assert(log.flush() == "late: 40")
  }

  // -- Observers that update a Var when they get the initial value

  it("observer that updates its own source gets the new value after it's done with the initial one") {
    List(false, true).foreach { isRunning =>
      withClue(s"isRunning = $isRunning: ") {
        implicit val owner: TestableOwner = new TestableOwner
        val log = new Log
        val x = Var(0)

        if (isRunning) {
          x.signal.addObserver(Observer.empty)
        }

        x.signal.foreach { v =>
          log += s"obs-begin: $v"
          if (v == 0) {
            x.set(1)
          }
          log += s"obs-end: $v"
        }
        assert(log.flush() == "obs-begin: 0, obs-end: 0, obs-begin: 1, obs-end: 1")

        x.set(2)
        assert(log.flush() == "obs-begin: 2, obs-end: 2")
      }
    }
  }

  it("another Var is updated after the observer is done with the initial value") {
    List(false, true).foreach { isRunning =>
      withClue(s"isRunning = $isRunning: ") {
        implicit val owner: TestableOwner = new TestableOwner
        val log = new Log
        val x = Var(1)
        val other = Var(0)

        other.signal.addObserver(log.observer("other"))
        assert(log.flush() == "other: 0")

        if (isRunning) {
          x.signal.addObserver(Observer.empty)
        }

        x.signal.foreach { v =>
          log += s"obs-begin: $v"
          other.set(v)
          log += s"obs-end: $v (other = ${other.now()})"
        }
        log += "added"
        assert(log.flush() == "obs-begin: 1, obs-end: 1 (other = 0), other: 1, added")

        x.set(2)
        assert(log.flush() == "obs-begin: 2, obs-end: 2 (other = 1), other: 2")
      }
    }
  }

  // -- flatMapSwitch

  it("flatMapSwitch observes the new inner signal once if it changed while stopped") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)
    val b = new LoggedSignal("b", log)
    val isA = Var(true)
    val switched = isA.signal.flatMapSwitch(if (_) a.observable else b.observable)

    switched.addObserver(log.observer("obs1")).kill()
    assert(log.flush() == "obs1: 0, a-start-1, a-stop-1")

    isA.set(false)
    assert(log.flush() == "-")

    switched.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: 0, b-start-1")

    b.emit(1)
    assert(log.flush() == "obs2: 1")

    owner.killSubscriptions()
    assert(log.flush() == "b-stop-1")
  }

  it("flatMapSwitch stops the new inner signal if its observer removed itself") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)
    val b = new LoggedSignal("b", log)
    val isA = Var(true)
    val switched = isA.signal.flatMapSwitch(if (_) a.observable else b.observable)

    switched.addObserver(log.observer("obs1")).kill()
    assert(log.flush() == "obs1: 0, a-start-1, a-stop-1")

    isA.set(false)
    switched.foreach { v =>
      log += s"obs2: $v"
      owner.killSubscriptions()
    }
    // Ideally, `b` would not start here, see "source starts and stops if its only observer
    // removes itself on its first value" above.
    withClue("[known limitation] ") {
      assert(log.flush() == "obs2: 0, b-start-1, b-stop-1")
    }

    switched.addObserver(log.observer("obs3"))
    assert(log.flush() == "obs3: 0, b-start-2")

    b.emit(1)
    assert(log.flush() == "obs3: 1")

    owner.killSubscriptions()
    assert(log.flush() == "b-stop-2")
  }

  it("flatMapSwitch restarts with the new inner signal's updated value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val isA = Var(true)
    val a = Var(10)
    val b = Var(20)
    // Not strict
    val innerA = a.signal.combineWithFn(isA.signal)((n, _) => n)
    val innerB = b.signal.combineWithFn(isA.signal)((n, _) => n)
    val switched = isA.signal.map(identity).flatMapSwitch(if (_) innerA else innerB)

    switched.addObserver(log.observer("obs1")).kill()
    assert(log.flush() == "obs1: 10")

    isA.set(false)
    b.set(21)
    switched.foreach { v =>
      log += s"obs2: $v"
      owner.killSubscriptions()
    }
    assert(log.flush() == "obs2: 21")

    b.set(22)
    switched.addObserver(log.observer("obs3"))
    assert(log.flush() == "obs3: 22")

    b.set(23)
    assert(log.flush() == "obs3: 23")
  }
}
