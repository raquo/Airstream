package com.raquo.airstream.combine

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observable, Observer, Signal}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.{Val, Var}

import scala.util.{Failure, Success, Try}

/** Observables that are stopped after a parent emitted, but before they got to emit
  * their own event in the same transaction (see `syncFire`).
  *
  * Combined observables must not calculate their value then: another parent may have
  * stopped before it updated, so they would combine a new and an old value that don't
  * belong together.
  *
  * See also: `StoppedByParentEventSpec`, `SwitchSignalTimingSpec`.
  */
class StoppedWhilePendingSpec extends UnitSpec with FailOnUnhandledErrors {

  private val error: ExpectedError = ExpectedError("bad")

  private class Fixture {

    implicit val owner: TestableOwner = new TestableOwner

    val log: Log = new Log

    private var maybeSub: Option[Subscription] = None

    def start[A](name: String, observable: Observable[A]): Unit = {
      maybeSub = Some(observable.addObserver(log.observer(name)))
    }

    /** Stop the observable that was last started */
    def stop(): Unit = {
      log += "kill"
      maybeSub.get.kill()
    }

    /** The first time that `source` emits `killOn`, stop the last observable, and run
      * `onKill`.
      *
      * @param isInternal If true, and you call this after starting an observable, that
      *                   one gets the event from `source` first, so it's already pending
      *                   when we kill it. If false, the killer gets the event first.
      */
    def addKiller(source: Observable[Int], killOn: Try[Int], isInternal: Boolean = true)(onKill: => Unit): Unit = {
      var isDone = false
      (if (isInternal) source.map(identity) else source).addObserver(Observer.fromTry { case value =>
        if (!isDone && value == killOn) {
          isDone = true
          stop()
          onKill
        }
      })
    }

    def combine(x: Int, y: Int): Int = {
      log += s"combine($x, $y)"
      x + y
    }
  }

  // -- Signals

  /** `b` is always `a * 10 + offset`, but it gets the event after `a` */
  private class SignalFixture(makeChild: SignalFixture => Observable[?]) extends Fixture {

    val number: Var[Int] = Var(1)

    val offset: Var[Int] = Var(0)

    val a: Signal[Int] = number.signal.map(identity)

    // Not a strict signal, so it only updates when it gets the event
    val b: Signal[Int] = number.signal.combineWithFn(offset.signal)(_ * 10 + _)

    val child: Observable[?] = makeChild(this)
  }

  /** `child` is stopped by update 2 of `a`. After that, `number` updates to 4, and
    * `offset` to 7. That's what the last two logs are always about.
    *
    * @param restarted           Logs: stop, restart, …
    * @param restartedAfterOne   Logs: stop, update only `b`, restart, …
    * @param restartedAfterBoth  Logs: stop, update both `a` and `b`, restart, …
    * @param restartedPending    Logs: stop and restart in the same transaction, …
    */
  private class SignalCase(
    val name: String,
    val makeChild: SignalFixture => Observable[?],
    val started: String,
    val restarted: List[String],
    val restartedAfterOne: List[String],
    val restartedAfterBoth: List[String],
    val restartedPending: List[String]
  )

  private val signalCases: List[SignalCase] = List(
    new SignalCase(
      "combineWithFn",
      f => f.a.combineWithFn(f.b)(f.combine),
      started = "combine(1, 10), obs1: 11",
      restarted = List("kill", "combine(2, 20), obs2: 22", "combine(4, 40), obs2: 44", "combine(4, 47), obs2: 51"),
      restartedAfterOne = List("kill", "-", "combine(2, 25), obs2: 27", "combine(4, 45), obs2: 49", "combine(4, 47), obs2: 51"),
      restartedAfterBoth = List("kill", "-", "combine(3, 30), obs2: 33", "combine(4, 40), obs2: 44", "combine(4, 47), obs2: 51"),
      restartedPending = List("kill, obs2: 11, combine(2, 20), obs2: 22", "combine(4, 40), obs2: 44", "combine(4, 47), obs2: 51")
    ),
    new SignalCase(
      "combineWithFn + scanLeft",
      f => f.a.combineWithFn(f.b)(f.combine).scanLeftGenerated(identity)(_ + _),
      started = "combine(1, 10), obs1: 11",
      restarted = List("kill", "combine(2, 20), obs2: 33", "combine(4, 40), obs2: 77", "combine(4, 47), obs2: 128"),
      restartedAfterOne = List("kill", "-", "combine(2, 25), obs2: 38", "combine(4, 45), obs2: 87", "combine(4, 47), obs2: 138"),
      restartedAfterBoth = List("kill", "-", "combine(3, 30), obs2: 44", "combine(4, 40), obs2: 88", "combine(4, 47), obs2: 139"),
      restartedPending = List("kill, obs2: 11, combine(2, 20), obs2: 33", "combine(4, 40), obs2: 77", "combine(4, 47), obs2: 128")
    ),
    new SignalCase(
      "combineWithFn + updates",
      f => f.a.combineWithFn(f.b)(f.combine).updates,
      started = "combine(1, 10)",
      restarted = List("kill", "combine(2, 20), obs2: 22", "combine(4, 40), obs2: 44", "combine(4, 47), obs2: 51"),
      restartedAfterOne = List("kill", "-", "combine(2, 25), obs2: 27", "combine(4, 45), obs2: 49", "combine(4, 47), obs2: 51"),
      restartedAfterBoth = List("kill", "-", "combine(3, 30), obs2: 33", "combine(4, 40), obs2: 44", "combine(4, 47), obs2: 51"),
      // #TODO[Bug] `obs2` should get 22 only once. See the "[known bug]" test for
      //  `updates` below: it catches up when it's restarted, although it hasn't missed
      //  anything yet.
      restartedPending = List("kill, combine(2, 20), obs2: 22, obs2: 22", "combine(4, 40), obs2: 44", "combine(4, 47), obs2: 51")
    ),
    new SignalCase(
      "withCurrentValueOf",
      f => f.a.withCurrentValueOf(f.b),
      started = "obs1: (1,10)",
      restarted = List("kill", "obs2: (2,20)", "obs2: (4,40)", "-"),
      restartedAfterOne = List("kill", "-", "obs2: (2,25)", "obs2: (4,45)", "-"),
      restartedAfterBoth = List("kill", "-", "obs2: (3,30)", "obs2: (4,40)", "-"),
      restartedPending = List("kill, obs2: (1,10), obs2: (2,20)", "obs2: (4,40)", "-")
    ),
    new SignalCase(
      "withCurrentValueOf + scanLeft",
      f => f.a.withCurrentValueOf(f.b).mapN(_ + _).scanLeftGenerated(identity)(_ + _),
      started = "obs1: 11",
      restarted = List("kill", "obs2: 33", "obs2: 77", "-"),
      restartedAfterOne = List("kill", "-", "obs2: 38", "obs2: 87", "-"),
      restartedAfterBoth = List("kill", "-", "obs2: 44", "obs2: 88", "-"),
      restartedPending = List("kill, obs2: 11, obs2: 33", "obs2: 77", "-")
    )
  )

  for (signalCase <- signalCases) {
    for {
      isInternal <- List(true, false)
      (when, updateParents, expected) <- List[(String, SignalFixture => List[() => Unit], List[String])](
        ("later", _ => Nil, signalCase.restarted),
        ("after one parent updated", f => List(() => f.offset.set(5)), signalCase.restartedAfterOne),
        ("after both parents updated", f => List(() => f.number.set(3)), signalCase.restartedAfterBoth)
      )
    } {
      val stopped = if (isInternal) "stopped" else "stopped before it gets the event"

      it(s"signal, ${signalCase.name}: $stopped, restarted $when") {
        val f = new SignalFixture(signalCase.makeChild)
        import f._
        start("obs1", child)
        addKiller(a, killOn = Success(2), isInternal)(())
        assert(log.flush() == signalCase.started)

        val steps = List[() => Unit](() => number.set(2)) ++ updateParents(f) ++ List[() => Unit](
          () => start("obs2", child),
          () => number.set(4),
          () => offset.set(7)
        )
        val actual = steps.map { step => step(); log.flush() }
        assert(actual == expected)
      }
    }

    // If we calculated the new value when restarting, we would combine 2 and 10,
    // because `b` doesn't have its new value yet. So the new observer first gets the
    // old value.
    it(s"signal, ${signalCase.name}: restarted by the same observer that stopped it") {
      val f = new SignalFixture(signalCase.makeChild)
      import f._
      start("obs1", child)
      addKiller(a, killOn = Success(2))(start("obs2", child))
      assert(log.flush() == signalCase.started)

      val actual = List[() => Unit](
        () => number.set(2),
        () => number.set(4),
        () => offset.set(7)
      ).map { step => step(); log.flush() }
      assert(actual == signalCase.restartedPending)
    }

    it(s"signal, ${signalCase.name}: restarted when both parents are up to date, but before it emits") {
      val f = new SignalFixture(signalCase.makeChild)
      import f._
      start("obs1", child)
      addKiller(a, killOn = Success(2))(())
      var isKilled = false
      a.map(identity).foreach(v => isKilled = v == 2)
      b.map(identity).foreach { _ =>
        if (isKilled) {
          start("obs2", child)
        }
      }
      assert(log.flush() == signalCase.started)

      val actual = List[() => Unit](
        () => number.set(2),
        () => { isKilled = false; number.set(4) },
        () => offset.set(7)
      ).map { step => step(); log.flush() }
      assert(actual == signalCase.restartedPending)
    }

    // It's not pending anymore then, so it catches up with its parents right away
    it(s"signal, ${signalCase.name}: restarted in the same transaction, after it would have emitted") {
      val f = new SignalFixture(signalCase.makeChild)
      import f._
      start("obs1", child)
      addKiller(a, killOn = Success(2))(())
      assert(log.flush() == signalCase.started)

      // Emits after `child`, because its topoRank is higher
      val late = b.combineWithFn(Val(0))(_ + _).combineWithFn(Val(0))(_ + _).combineWithFn(Val(0))(_ + _)
      late.foreach { v =>
        if (v == 20) {
          log += "late"
          start("obs2", child)
        }
      }

      val expected = signalCase.restarted match {
        case kill :: restart :: next => s"$kill, late, $restart" :: next
        case other => other
      }
      val actual = List[() => Unit](
        () => number.set(2),
        () => number.set(4),
        () => offset.set(7)
      ).map { step => step(); log.flush() }
      assert(actual == expected)
    }
  }

  it("signal, combineWithFn: stopped by an update of only one parent") {
    val f = new SignalFixture(f => f.a.combineWithFn(f.b)(f.combine))
    import f._
    start("obs1", child)
    addKiller(b, killOn = Success(15))(())
    assert(log.flush() == "combine(1, 10), obs1: 11")

    offset.set(5)
    assert(log.flush() == "kill")

    start("obs2", child)
    assert(log.flush() == "combine(1, 15), obs2: 16")

    number.set(2)
    assert(log.flush() == "combine(2, 25), obs2: 27")
  }

  it("signal, combineWithFn: stopped by an error, and restarted when it's gone") {
    val f = new SignalFixture(f => f.a.combineWithFn(f.b)(f.combine))
    import f._
    start("obs1", child)
    addKiller(a, killOn = Failure(error))(())
    assert(log.flush() == "combine(1, 10), obs1: 11")

    number.setError(error)
    assert(log.flush() == "kill")

    number.set(2)
    assert(log.flush() == "-")

    start("obs2", child)
    assert(log.flush() == "combine(2, 20), obs2: 22")
  }

  it("signal, combineWithFn: stopped by an error, and restarted with it") {
    val f = new SignalFixture(f => f.a.combineWithFn(f.b)(f.combine).recover { case _ => Some(-1) })
    import f._
    start("obs1", child)
    addKiller(a, killOn = Failure(error))(())
    assert(log.flush() == "combine(1, 10), obs1: 11")

    number.setError(error)
    assert(log.flush() == "kill")

    start("obs2", child)
    assert(log.flush() == "obs2: -1")

    number.set(2)
    assert(log.flush() == "combine(2, 20), obs2: 22")
  }

  // Ideally, `now()` would return 22 right after the update. But `observe` does not
  // update after it's stopped, and it's stopped before `sum` emits. `other` shows that
  // this is about `observe`: with another observer, `sum` itself is up to date.
  for (hasOtherObserver <- List(false, true)) {
    it(s"[known limitation] signal, combineWithFn: now() after observe() is stopped returns the value from before the event (hasOtherObserver = $hasOtherObserver)") {
      val f = new SignalFixture(f => f.a.combineWithFn(f.b)(f.combine))
      import f._
      val sum = a.combineWithFn(b)(combine)
      val observedOwner = new TestableOwner
      val observed = sum.observe(observedOwner)
      if (hasOtherObserver) {
        sum.addObserver(log.observer("other"))
      }
      a.map(identity).foreach { v =>
        if (v == 2) {
          log += "kill"
          observedOwner.killSubscriptions()
        }
      }
      assert(log.flush() == (if (hasOtherObserver) "combine(1, 10), other: 11" else "combine(1, 10)"))
      assert(observed.now() == 11)

      number.set(2)
      assert(log.flush() == (if (hasOtherObserver) "kill, combine(2, 20), other: 22" else "kill"))
      assert(observed.now() == 11)

      observed.addObserver(log.observer("obs2"))
      assert(log.flush() == (if (hasOtherObserver) "obs2: 22" else "combine(2, 20), obs2: 22"))
      assert(observed.now() == 22)
    }
  }

  for ((name, makeChild) <- List[(String, SignalFixture => Observable[?])](
    ("combineWithFn", f => f.a.combineWithFn(f.b)(f.combine)),
    ("withCurrentValueOf", f => f.a.withCurrentValueOf(f.b).mapN(f.combine))
  )) {
    // When it's restarted while it's pending, it doesn't use its parents' new values
    // yet. So if it's stopped again before it emits, it still needs to catch up later.
    it(s"signal, $name: stopped, restarted, and stopped again before it emits, then restarted later") {
      val f = new SignalFixture(makeChild)
      import f._
      start("obs1", child)
      addKiller(a, killOn = Success(2)) {
        start("obs2", child)
        stop()
      }
      assert(log.flush() == "combine(1, 10), obs1: 11")

      number.set(2)
      assert(log.flush() == "kill, obs2: 11, kill")

      start("obs3", child)
      assert(log.flush() == "combine(2, 20), obs3: 22")

      number.set(3)
      assert(log.flush() == "combine(3, 30), obs3: 33")
    }
  }

  // The sampled signal doesn't update here, so it can't be the reason why we catch up
  it("signal, withCurrentValueOf: stopped by an update of only the sampling signal") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val a = number.signal.map(identity)
    val child = a.withCurrentValueOf(Val(10)).mapN(combine)
    start("obs1", child)
    addKiller(a, killOn = Success(2))(())
    assert(log.flush() == "combine(1, 10), obs1: 11")

    number.set(2)
    assert(log.flush() == "kill")

    start("obs2", child)
    assert(log.flush() == "combine(2, 10), obs2: 12")

    number.set(3)
    assert(log.flush() == "combine(3, 10), obs2: 13")
  }

  it("signal, withCurrentValueOf: an update of the sampled signal isn't emitted, but it's included after a restart") {
    val f = new Fixture
    import f._
    val a = Var(1)
    val b = Var(10)
    val child = a.signal.withCurrentValueOf(b.signal).mapN(combine)
    start("obs1", child)
    assert(log.flush() == "combine(1, 10), obs1: 11")

    b.set(20)
    assert(log.flush() == "-")

    stop()
    assert(log.flush() == "kill")

    start("obs2", child)
    assert(log.flush() == "combine(1, 20), obs2: 21")

    a.set(2)
    assert(log.flush() == "combine(2, 20), obs2: 22")
  }

  // These tests stop and restart `child` while `x` and `y` update in one transaction:
  // `y` emits, then `x` stops `child`, then `child` is restarted. `parentX` is not a
  // strict signal, so it doesn't have its new value yet at that time.
  private class TwoVarsFixture(
    makeParentY: Signal[Int] => Signal[Int],
    makeChild: (Fixture, Signal[Int], Signal[Int]) => Signal[Int]
  ) extends Fixture {

    val x: Var[Int] = Var(1)

    val y: Var[Int] = Var(10)

    private val restart: Var[Boolean] = Var(false)

    private val parentX: Signal[Int] = x.signal.combineWithFn(Val(0))(_ + _)

    val child: Signal[Int] = makeChild(this, parentX, makeParentY(y.signal))

    addKiller(x.signal, killOn = Success(2))(())

    restart.signal.foreach { shouldRestart =>
      if (shouldRestart) {
        start("obs2", child)
      }
    }

    start("obs1", child)

    def stopAndRestart(): Unit = Var.set(y -> 20, x -> 2, restart -> true)
  }

  it("signal, combineWithFn: restarted in the same transaction, both parents update, only one is pending") {
    val f = new TwoVarsFixture(_.map(identity), (f, a, b) => a.combineWithFn(b)(f.combine))
    import f._
    assert(log.flush() == "combine(1, 10), obs1: 11")

    // `child` is still pending because of `y`
    stopAndRestart()
    assert(log.flush() == "kill, obs2: 11, combine(2, 20), obs2: 22")

    x.set(3)
    assert(log.flush() == "combine(3, 20), obs2: 23")
  }

  it("signal, combineWithFn: restarted in the same transaction, while both parents are pending") {
    val f = new TwoVarsFixture(_.combineWithFn(Val(0))(_ + _), (f, a, b) => a.combineWithFn(b)(f.combine))
    import f._
    assert(log.flush() == "combine(1, 10), obs1: 11")

    stopAndRestart()
    assert(log.flush() == "kill, obs2: 11, combine(2, 20), obs2: 22")

    x.set(3)
    assert(log.flush() == "combine(3, 20), obs2: 23")
  }

  it("signal, withCurrentValueOf: restarted in the same transaction, while both parents are pending") {
    val f = new TwoVarsFixture(_.combineWithFn(Val(0))(_ + _), (f, a, b) => a.withCurrentValueOf(b).mapN(f.combine))
    import f._
    assert(log.flush() == "combine(1, 10), obs1: 11")

    stopAndRestart()
    assert(log.flush() == "kill, obs2: 11, combine(2, 20), obs2: 22")

    x.set(3)
    assert(log.flush() == "combine(3, 20), obs2: 23")
  }

  // `child` is stopped before its parents emit, so it's not pending. It's started again
  // when `a` has already emitted, but `b` is still waiting to emit. Both are kept
  // running by other observers.
  //
  // #TODO[Bug] `obs2` should never get 12: it's the new value of `a` with the old value
  //  of `b`. After that, `b` corrects `combineWithFn`, but `scanLeft` has counted both
  //  values, and `withCurrentValueOf` keeps the wrong value until `a` emits again.
  for ((name, makeChild, restarted, next) <- List[(String, SignalFixture => Observable[?], String, String)](
    (
      "combineWithFn",
      f => f.a.combineWithFn(f.b)(f.combine),
      "kill, combine(2, 10), obs2: 12, combine(2, 20), obs2: 22",
      "combine(3, 30), obs2: 33"
    ),
    (
      "combineWithFn + scanLeft",
      f => f.a.combineWithFn(f.b)(f.combine).scanLeftGenerated(identity)(_ + _),
      "kill, combine(2, 10), obs2: 23, combine(2, 20), obs2: 45",
      "combine(3, 30), obs2: 78"
    ),
    (
      "withCurrentValueOf",
      f => f.a.withCurrentValueOf(f.b).mapN(f.combine),
      "kill, combine(2, 10), obs2: 12",
      "combine(3, 30), obs2: 33"
    )
  )) {
    it(s"[known bug] signal, $name: restarted while a parent is pending, combines a new and an old value") {
      val f = new SignalFixture(makeChild)
      import f._
      addKiller(number.signal, killOn = Success(2), isInternal = false)(())
      // The order matters: these get the event from `number` one after another
      a.addObserver(Observer.empty)
      number.signal.map(identity).foreach(v => if (v == 2) start("obs2", child))
      b.addObserver(Observer.empty)
      start("obs1", child)
      assert(log.flush() == "combine(1, 10), obs1: 11")

      number.set(2)
      assert(log.flush() == restarted)

      number.set(3)
      assert(log.flush() == next)
    }
  }

  // `child` isn't pending when it's restarted, because `a` hasn't sent it the event
  // yet. So it starts with the new values, and then `a` makes it emit them again.
  //
  // #TODO[Bug] `obs2` should get this update only once, and `scanLeft` should count it
  //  once.
  for ((name, makeChild, restarted, next) <- List[(String, SignalFixture => Observable[?], String, String)](
    (
      "combineWithFn",
      f => f.a.combineWithFn(f.b)(f.combine),
      "kill, combine(2, 20), obs2: 22, combine(2, 20), obs2: 22",
      "combine(3, 30), obs2: 33"
    ),
    (
      "combineWithFn + scanLeft",
      f => f.a.combineWithFn(f.b)(f.combine).scanLeftGenerated(identity)(_ + _),
      "kill, combine(2, 20), obs2: 33, combine(2, 20), obs2: 55",
      "combine(3, 30), obs2: 88"
    ),
    (
      "withCurrentValueOf",
      f => f.a.withCurrentValueOf(f.b).mapN(f.combine),
      "kill, combine(2, 20), obs2: 22, combine(2, 20), obs2: 22",
      "combine(3, 30), obs2: 33"
    )
  )) {
    it(s"[known bug] signal, $name: stopped and restarted before it gets the event, emits the update twice") {
      val f = new SignalFixture(makeChild)
      import f._
      addKiller(a, killOn = Success(2), isInternal = false)(start("obs2", child))
      start("obs1", child)
      assert(log.flush() == "combine(1, 10), obs1: 11")

      number.set(2)
      assert(log.flush() == restarted)

      number.set(3)
      assert(log.flush() == next)
    }
  }

  it("signal, combineWithFn: other observers of the combined signal still get the event") {
    val f = new SignalFixture(f => f.a.combineWithFn(f.b)(f.combine))
    import f._
    child.addObserver(log.observer("other"))
    start("obs1", child)
    addKiller(a, killOn = Success(2))(())
    assert(log.flush() == "combine(1, 10), other: 11, obs1: 11")

    number.set(2)
    assert(log.flush() == "kill, combine(2, 20), other: 22")

    start("obs2", child)
    assert(log.flush() == "obs2: 22")
  }

  // -- Restarted without any updates

  it("signal, withCurrentValueOf: an update that it already emitted is not counted again after a restart") {
    val f = new SignalFixture(f => f.a.withCurrentValueOf(f.b).mapN(_ + _).scanLeftGenerated(identity)(_ + _))
    import f._
    start("obs1", child)
    assert(log.flush() == "obs1: 11")

    number.set(2)
    assert(log.flush() == "obs1: 33")

    owner.killSubscriptions()
    start("obs2", child)
    assert(log.flush() == "obs2: 33")
  }

  it("signal, combineWithFn: the initial value of a parent that's evaluated lazily is not counted again after a restart") {
    val f = new Fixture
    import f._
    val number = Var(1)
    // Only gets its initial value, and `lastUpdateId`, when `child` reads that value
    val parent = number.signal.combineWithFn(number.signal)(_ + _)
    val child = parent.combineWithFn(parent)(_ + _).scanLeftGenerated(identity)(_ + _)
    start("obs1", child)
    assert(log.flush() == "obs1: 4")

    owner.killSubscriptions()
    start("obs2", child)
    assert(log.flush() == "obs2: 4")

    number.set(2)
    assert(log.flush() == "obs2: 12")
  }

  // #TODO[Bug] `obs2` should not get 11, because nothing has changed. When `updates`
  //  starts, it saves the parent's `lastUpdateId` before the parent evaluates its
  //  initial value, which changes that ID. Works fine if the parent was already
  //  evaluated.
  for (isEvaluated <- List(false, true)) {
    val label = if (isEvaluated) "" else "[known bug] "

    it(s"${label}signal, combineWithFn + updates: restarted without any updates (isEvaluated = $isEvaluated)") {
      val f = new SignalFixture(_ => Val(0))
      import f._
      val sum = a.combineWithFn(b)(combine)
      if (isEvaluated) {
        sum.addObserver(Observer.empty).kill()
        assert(log.flush() == "combine(1, 10)")
      }
      val updates = sum.updates
      start("obs1", updates)
      assert(log.flush() == (if (isEvaluated) "-" else "combine(1, 10)"))

      stop()
      start("obs2", updates)
      assert(log.flush() == (if (isEvaluated) "kill" else "kill, obs2: 11"))

      stop()
      start("obs3", updates)
      assert(log.flush() == "kill")
    }
  }

  it("signal, combineWithFn + updates: restarted by the same observer that stopped it, already evaluated") {
    val f = new SignalFixture(f => f.a.combineWithFn(f.b)(f.combine).updates)
    import f._
    val sum = a.combineWithFn(b)(combine)
    sum.addObserver(Observer.empty).kill()
    val updates = sum.updates
    start("obs1", updates)
    addKiller(a, killOn = Success(2))(start("obs2", updates))
    assert(log.flush() == "combine(1, 10)")

    number.set(2)
    assert(log.flush() == "kill, combine(2, 20), obs2: 22")

    number.set(3)
    assert(log.flush() == "combine(3, 30), obs2: 33")
  }

  // -- Streams

  /** `b` is always `a * 10`, but it gets the event after `a`. `other` is only merged
    * into `b`.
    */
  private class StreamFixture(makeChild: StreamFixture => Observable[?]) extends Fixture {

    val bus: EventBus[Int] = new EventBus

    val other: EventBus[Int] = new EventBus

    val a: EventStream[Int] = bus.events.map(identity)

    val b: EventStream[Int] = EventStream.merge(bus.events.map(_ * 10), other.events)

    val child: Observable[?] = makeChild(this)
  }

  private val streamCases: List[(String, StreamFixture => Observable[?], List[String], List[String])] = List(
    (
      "combineWithFn",
      f => f.a.combineWithFn(f.b)(f.combine),
      List("combine(1, 10), obs1: 11", "kill", "-", "combine(3, 30), obs2: 33", "combine(3, 7), obs2: 10"),
      // #TODO[Bug] `obs2` should get 22 only once. See the "[known bug]" test for
      //  `merge` below: it gets the same event again, and it still has the first one.
      List("combine(1, 10), obs1: 11", "kill, combine(2, 20), obs2: 22, combine(2, 20), obs2: 22", "combine(3, 30), obs2: 33", "combine(3, 7), obs2: 10")
    ),
    (
      "withCurrentValueOf",
      f => f.a.withCurrentValueOf(f.b.startWith(0)).mapN(f.combine),
      List("combine(1, 10), obs1: 11", "kill", "-", "combine(3, 30), obs2: 33", "-"),
      List("combine(1, 10), obs1: 11", "kill, combine(2, 20), obs2: 22", "combine(3, 30), obs2: 33", "-")
    )
  )

  for ((name, makeChild, restarted, restartedPending) <- streamCases) {
    it(s"stream, $name: restarted later") {
      val f = new StreamFixture(makeChild)
      import f._
      start("obs1", child)
      addKiller(a, killOn = Success(2))(())

      val actual = List[() => Unit](
        () => bus.emit(1),
        () => bus.emit(2),
        () => start("obs2", child),
        () => bus.emit(3),
        () => other.emit(7)
      ).map { step => step(); log.flush() }
      assert(actual == restarted)
    }

    it(s"stream, $name: restarted by the same observer that stopped it") {
      val f = new StreamFixture(makeChild)
      import f._
      start("obs1", child)
      addKiller(a, killOn = Success(2))(start("obs2", child))

      val actual = List[() => Unit](
        () => bus.emit(1),
        () => bus.emit(2),
        () => bus.emit(3),
        () => other.emit(7)
      ).map { step => step(); log.flush() }
      assert(actual == restartedPending)
    }
  }

  // Ideally, `obs2` would not get a combination of `a` = 2 and `b` = 7, because `b`
  // emitted 20 in between. But streams have no current value, so when `child` is
  // restarted, it can't know that it has missed an event.
  it("[known limitation] stream, combineWithFn: remembers the events that it got before it was stopped") {
    val f = new StreamFixture(f => f.a.combineWithFn(f.b)(f.combine))
    import f._
    start("obs1", child)
    addKiller(a, killOn = Success(2))(())

    bus.emit(1)
    assert(log.flush() == "combine(1, 10), obs1: 11")

    bus.emit(2)
    assert(log.flush() == "kill")

    start("obs2", child)
    assert(log.flush() == "-")

    other.emit(7)
    assert(log.flush() == "combine(2, 7), obs2: 9")
  }

  it("stream, combineWithFn: stopped by an error") {
    val f = new StreamFixture(f => f.a.combineWithFn(f.b)(f.combine))
    import f._
    start("obs1", child)
    addKiller(a, killOn = Failure(error))(())

    bus.emit(1)
    assert(log.flush() == "combine(1, 10), obs1: 11")

    bus.emitTry(Failure(error))
    assert(log.flush() == "kill")

    start("obs2", child)
    assert(log.flush() == "-")

    bus.emit(3)
    assert(log.flush() == "combine(3, 30), obs2: 33")
  }

  // -- Other streams that emit in `syncFire`

  private val otherStreamCases: List[(String, StreamFixture => EventStream[Int], String, String)] = List(
    ("merge", f => EventStream.merge(f.bus.events, f.bus.events.map(_ * 10)), "obs1: 1, obs1: 10", "obs2: 3, obs2: 30"),
    ("delaySync", f => f.bus.events.delaySync(f.b), "obs1: 1", "obs2: 3")
  )

  for ((name, makeChild, first, last) <- otherStreamCases) {
    it(s"stream, $name: event that it got before it was stopped isn't emitted when it's restarted") {
      val f = new StreamFixture(makeChild)
      import f._
      start("obs1", child)
      addKiller(bus.events, killOn = Success(2))(())

      val actual = List[() => Unit](
        () => bus.emit(1),
        () => bus.emit(2),
        () => start("obs2", child),
        () => bus.emit(3)
      ).map { step => step(); log.flush() }
      assert(actual == List(first, "kill", "-", last))
    }
  }

  it("stream, delaySync: restarted by the same observer that stopped it") {
    val f = new StreamFixture(f => f.bus.events.delaySync(f.b))
    import f._
    start("obs1", child)
    addKiller(bus.events, killOn = Success(2))(start("obs2", child))

    val actual = List(1, 2, 3).map { v => bus.emit(v); log.flush() }
    assert(actual == List("obs1: 1", "kill, obs2: 2", "obs2: 3"))
  }

  // #TODO[Bug] `obs2` should get 2 and 20 only once. When `merge` is started again, it's
  //  added to its parents again, so it gets the same event again, but it still has the
  //  first one.
  it("[known bug] stream, merge: restarted by the same observer that stopped it, emits the event twice") {
    val f = new StreamFixture(f => EventStream.merge(f.bus.events, f.bus.events.map(_ * 10)))
    import f._
    start("obs1", child)
    addKiller(bus.events, killOn = Success(2))(start("obs2", child))

    val actual = List(1, 2, 3).map { v => bus.emit(v); log.flush() }
    assert(actual == List(
      "obs1: 1, obs1: 10",
      "kill, obs2: 2, obs2: 2, obs2: 20, obs2: 20",
      "obs2: 3, obs2: 30"
    ))
  }
}
