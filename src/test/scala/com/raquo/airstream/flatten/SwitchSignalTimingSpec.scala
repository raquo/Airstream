package com.raquo.airstream.flatten

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observable, Signal}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedSignal, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.{Val, Var}

import scala.util.{Success, Try}

/** When [[SwitchSignal]] and [[SwitchSignalStream]] get an event from the parent, or
  * from the inner signal, they switch or emit later, in a new transaction. These tests
  * check what happens if something else changes before that.
  *
  * See also: `SwitchSignalStoppingSpec`, `StoppedByParentEventSpec`.
  */
class SwitchSignalTimingSpec extends UnitSpec with FailOnUnhandledErrors {

  private class Fixture {

    implicit val owner: TestableOwner = new TestableOwner

    val log: Log = new Log

    private var maybeSub: Option[Subscription] = None

    def start[A](name: String, observable: Observable[A]): Unit = {
      maybeSub = Some(observable.addObserver(log.observer(name)))
    }

    def kill(): Unit = {
      log += "kill"
      maybeSub.get.kill()
    }
  }

  // -- Two updates of the inner signal

  // `inner` emits twice for one update of `x`, in different transactions.
  // `flatMapSwitch` emits the first one in a new transaction, but that's scheduled
  // after the transaction in which `inner` emits the second one.
  //
  // #TODO[Bug] `obs` should get (2,1), then (2,2), like observers of `inner` do. Now, it
  //  stays at the outdated value until the next update.
  for ((name, makeChild, initial) <- List[(String, Signal[(Int, Int)] => Observable[(Int, Int)], String)](
    ("signal.flatMapSwitch(signal)", inner => Val(1).flatMapSwitch(_ => inner), "obs: (1,1)"),
    ("stream.flatMapSwitch(signal)", inner => EventStream.fromValue(1).flatMapSwitch(_ => inner), "obs: (1,1)"),
    ("signal.flatMapSwitch(stream)", inner => Val(1).flatMapSwitch(_ => inner.updates), "-")
  )) {
    it(s"[known bug] $name: emits two updates of the inner signal in the wrong order") {
      val f = new Fixture
      import f._
      val x = Var(1)
      val y = x.signal.flatMapSwitch(v => Val(v))
      val inner = x.signal.combineWith(y)
      start("obs", makeChild(inner))
      assert(log.flush() == initial)

      x.set(2)
      assert(log.flush() == "obs: (2,2), obs: (2,1)")

      x.set(3)
      assert(log.flush() == "obs: (3,3), obs: (3,2)")
    }
  }

  // Same as above, but here, `inner` has two updates, because its observer updates it.
  //
  // #TODO[Bug] `obs1` should end with 3. When it's restarted, `obs2` should get 3 if
  //  `inner` is a signal. With a stream parent it does, because we save the ID of the
  //  update that we've emitted last. With a signal parent, the saved ID is of the update
  //  to 3, so it doesn't look like we've missed anything.
  for ((name, makeChild, initial, afterRestart) <- List[(String, Signal[Int] => Observable[Int], String, String)](
    ("signal.flatMapSwitch(signal)", inner => Val(1).flatMapSwitch(_ => inner), "obs1: 1", "kill, obs2: 2"),
    ("stream.flatMapSwitch(signal)", inner => EventStream.fromValue(1, emitOnce = true).flatMapSwitch(_ => inner), "obs1: 1", "kill, obs2: 3"),
    ("signal.flatMapSwitch(stream)", inner => Val(1).flatMapSwitch(_ => inner.updates), "-", "kill")
  )) {
    it(s"[known bug] $name: inner signal's observer updates it, emits the updates in the wrong order") {
      val f = new Fixture
      import f._
      val inner = Var(1)
      inner.signal.foreach(v => if (v == 2) inner.set(3))
      val child = makeChild(inner.signal)
      start("obs1", child)
      assert(log.flush() == initial)

      inner.set(2)
      assert(log.flush() == "obs1: 3, obs1: 2")
      assert(inner.now() == 3)

      kill()
      start("obs2", child)
      assert(log.flush() == afterRestart)

      inner.set(4)
      assert(log.flush() == "obs2: 4")
    }
  }

  it("inner signal that emits twice for one update emits in the right order") {
    val f = new Fixture
    import f._
    val x = Var(1)
    val y = x.signal.flatMapSwitch(v => Val(v))
    start("obs", x.signal.combineWith(y))
    assert(log.flush() == "obs: (1,1)")

    x.set(2)
    assert(log.flush() == "obs: (2,1), obs: (2,2)")
  }

  // #TODO[Bug] `obs` should end with 100. The previous signal's event was already on
  //  its way when we switched, so it's emitted after the new signal's value.
  it("[known bug] signal.flatMapSwitch(signal): emits the previous signal's event after switching") {
    val f = new Fixture
    import f._
    val isA = Var(true)
    val a = Var(0)
    val b = Var(100)
    a.signal.foreach(v => if (v == 2) isA.set(false))
    start("obs", isA.signal.flatMapSwitch(if (_) a.signal else b.signal))
    assert(log.flush() == "obs: 0")

    a.set(2)
    assert(log.flush() == "obs: 100, obs: 2")

    a.set(3)
    assert(log.flush() == "-")

    b.set(101)
    assert(log.flush() == "obs: 101")
  }

  // -- Parent switches again before we've switched

  private class ThreeSignalsFixture extends Fixture {

    val a: LoggedSignal = new LoggedSignal("a", log)

    val b: LoggedSignal = new LoggedSignal("b", log)

    val c: LoggedSignal = new LoggedSignal("c", log)

    val signalA: Signal[Int] = a.observable.map(_ + 1)

    val signalB: Signal[Int] = b.observable.map(_ + 2)

    val signalC: Signal[Int] = c.observable.map(_ + 3)
  }

  // An observer of the parent makes it switch again, so when `switched` gets the parent's
  // event with `b`, the parent has already scheduled the update to `c`.
  //
  // #TODO[Bug] `obs` should not get 2 after 3, and `b` should not be running at the end.
  //  The transaction that switches to `b` runs after we've switched to `c`, and doesn't
  //  check that `b` is outdated.
  for (isStream <- List(false, true)) {
    val name = if (isStream) "stream.flattenSwitch with signals" else "signal.flattenSwitch"

    it(s"[known bug] $name: parent's observer switches it again, observes both signals, and leaks the outdated one") {
      val f = new ThreeSignalsFixture
      import f._
      val parent = Var(signalA)
      parent.signal.foreach(s => if (s eq signalB) parent.set(signalC))
      start("obs", if (isStream) parent.signal.toStream.flattenSwitch else parent.signal.flattenSwitch)
      assert(log.flush() == "obs: 1, a-start-1")

      parent.set(signalB)
      assert(log.flush() == "b-start-0, obs: 3, c-start-1, b-stop-0, obs: 2, b-start-1, a-stop-1")

      c.emit(30)
      assert(log.flush() == "obs: 33")
      b.emit(20)
      assert(log.flush() == "-")

      kill()
      assert(log.flush() == "kill, c-stop-1")
      assert(b.isRunning)
    }

    // Same, but the parent switches to `b`, `c`, and `b` again. Both times, `b` is in the
    // same `Success`, so comparing that is not enough to know which switch is outdated.
    //
    // #TODO[Bug] After switching, `obs` should only get 2, once. `b` and `c` should not
    //  be running at the end. All three switches run in their own transactions, in the
    //  wrong order, and each one adds our observer.
    it(s"[known bug] $name: parent's observer switches it to another signal and back, observes both signals, and leaks them") {
      val f = new ThreeSignalsFixture
      import f._
      val bTry: Try[Signal[Int]] = Success(signalB)
      val parent = Var(signalA)
      var nextSwitches = List[Try[Signal[Int]]](Success(signalC), bTry)
      parent.signal.updates.foreach { _ =>
        nextSwitches.headOption.foreach { next =>
          nextSwitches = nextSwitches.tail
          parent.setTry(next)
        }
      }
      // Not using `flattenSwitch`, because it would put the signals into new `Success`-es
      start("obs", if (isStream) new SwitchSignalStream(parent.signal.toStream) else new SwitchSignal(parent.signal))
      assert(log.flush() == "obs: 1, a-start-1")

      parent.setTry(bTry)
      assert(log.flush() == "b-start-0, c-start-0, obs: 2, c-stop-0, obs: 3, c-start-1, obs: 2, a-stop-1")

      b.emit(20)
      assert(log.flush() == "obs: 22")
      c.emit(30)
      assert(log.flush() == "-")

      kill()
      assert(log.flush() == "kill")
      assert(b.isRunning)
      assert(c.isRunning)
    }
  }

  // -- Stopped after the parent emitted, but before switching

  for (isStream <- List(false, true)) {
    val name = if (isStream) "stream.flattenSwitch with signals" else "signal.flattenSwitch"

    class SwitchFixture extends Fixture {

      val inner1: LoggedSignal = new LoggedSignal("inner1", log)

      val inner2: LoggedSignal = new LoggedSignal("inner2", log)

      private val parentVar: Var[Signal[Int]] = Var(inner1.observable)

      private val parentBus: EventBus[Signal[Int]] = new EventBus

      private val parent: Observable[Signal[Int]] = if (isStream) parentBus.events else parentVar.signal

      val switched: Observable[Int] = if (isStream) parentBus.events.flattenSwitch else parentVar.signal.flattenSwitch

      def switchTo(inner: LoggedSignal): Unit = {
        if (isStream) parentBus.emit(inner.observable) else parentVar.set(inner.observable)
      }

      /** Add this after starting `switched`, so that it gets the event after that. */
      def addKiller(onKill: => Unit): Unit = {
        parent.map(identity).foreach { inner =>
          if (inner eq inner2.observable) {
            kill()
            onKill
          }
        }
      }
    }

    it(s"$name: stopped before switching, restarted later") {
      val f = new SwitchFixture
      import f._
      start("obs1", switched)
      switchTo(inner1)
      addKiller(())
      assert(log.flush() == "obs1: 0, inner1-start-1")

      switchTo(inner2)
      assert(log.flush() == "kill, inner1-stop-1")

      start("obs2", switched)
      assert(log.flush() == (if (isStream) "inner2-start-1, obs2: 0" else "obs2: 0, inner2-start-1"))

      inner2.emit(5)
      assert(log.flush() == "obs2: 5")

      kill()
      assert(log.flush() == "kill, inner2-stop-1")
    }

    // #TODO[Bug] `inner2` should stop at the end, and with a signal parent, `obs2` should
    //  get its first value only once. `onStart` has already added our observer to
    //  `inner2`, but then the transaction that was supposed to do the switch sees that
    //  we're running, and adds it again.
    it(s"[known bug] $name: stopped and restarted before switching, observes the inner signal twice, and leaks it") {
      val f = new SwitchFixture
      import f._
      start("obs1", switched)
      switchTo(inner1)
      addKiller(start("obs2", switched))
      assert(log.flush() == "obs1: 0, inner1-start-1")

      switchTo(inner2)
      assert(log.flush() == (
        if (isStream) "kill, inner2-start-1, obs2: 0, inner1-stop-1"
        else "kill, obs2: 0, inner2-start-1, obs2: 0, inner1-stop-1"
      ))

      inner2.emit(5)
      assert(log.flush() == "obs2: 5")

      kill()
      assert(log.flush() == "kill")
      assert(inner2.isRunning)
    }
  }

  // `b` has not updated yet, so its `lastUpdateId` is still 0. We must not mistake that
  // for having seen its value.
  for ((name, makeB) <- List[(String, Var[Int] => Signal[Int])](
    ("Var's signal", _.signal),
    ("map", _.signal.map(identity)),
    ("combineWithFn", _.signal.combineWithFn(Val(0))(_ + _))
  )) {
    it(s"signal.flatMapSwitch(signal): stopped before switching, gets the new signal's value when it's restarted: $name") {
      val f = new Fixture
      import f._
      val isA = Var(true)
      val a = Var(1)
      val other = Var(100)
      val b = makeB(other)
      val switched = isA.signal.flatMapSwitch(if (_) a.signal else b)
      start("obs1", switched)
      isA.signal.map(identity).foreach(v => if (!v) kill())
      assert(log.flush() == "obs1: 1")

      isA.set(false)
      assert(log.flush() == "kill")

      start("obs2", switched)
      assert(log.flush() == "obs2: 100")

      a.set(2)
      assert(log.flush() == "-")

      other.set(101)
      assert(log.flush() == "obs2: 101")
    }
  }

  // Same as in the test above that leaks `inner2`: we've already caught up with `b` when
  // we were restarted, but then we still switch to it. It's still observed twice, but we
  // ignore the second event.
  //
  // #TODO[Bug] With a signal parent, `obs2` should get 100 only once. With a stream
  //  parent, we catch up later, after we've switched, so we don't emit it again.
  for {
    isStream <- List(false, true)
    hasUpdated <- List(false, true)
  } {
    val name = if (isStream) {
      "stream.flatMapSwitch(signal): stopped and restarted before switching, gets the new signal's value once"
    } else {
      "[known bug] signal.flatMapSwitch(signal): stopped and restarted before switching, gets the new signal's value twice"
    }

    it(s"$name (hasUpdated = $hasUpdated)") {
      val f = new Fixture
      import f._
      val isA = Var(true)
      val a = Var(1)
      val b = Var(if (hasUpdated) 99 else 100)
      if (hasUpdated) b.set(100)
      val switched = if (isStream) {
        isA.signal.updates.flatMapSwitch(if (_) a.signal else b.signal)
      } else {
        isA.signal.flatMapSwitch(if (_) a.signal else b.signal)
      }
      start("obs1", switched)
      isA.set(true)
      assert(log.flush() == "obs1: 1")

      isA.signal.map(identity).foreach { v =>
        if (!v) {
          kill()
          start("obs2", switched)
        }
      }
      isA.set(false)
      assert(log.flush() == (if (isStream) "kill, obs2: 100" else "kill, obs2: 100, obs2: 100"))

      a.set(2)
      assert(log.flush() == "-")

      b.set(102)
      assert(log.flush() == "obs2: 102")
    }
  }

  // The previous inner signal is the same signal as the parent, so its event is still on
  // its way when we switch. It makes us think that we've already used `other`'s value.
  //
  // #TODO[Bug] `obs2` should get 100.
  it("[known bug] signal.flatMapSwitch(signal): stopped before switching away from its parent, keeps the parent's value when it's restarted") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val other = Var(100)
    val switched = number.signal.flatMapSwitch(n => if (n == 1) number.signal else other.signal)
    start("obs1", switched)
    number.signal.map(identity).foreach(v => if (v == 2) kill())
    assert(log.flush() == "obs1: 1")

    number.set(2)
    assert(log.flush() == "kill")

    start("obs2", switched)
    assert(log.flush() == "obs2: 2")

    // It does observe the right signal
    other.set(101)
    assert(log.flush() == "obs2: 101")
  }

  // -- Parent switches while we're restarting

  // When this is restarted, `updates` makes it switch to `b`. But it was also about to
  // catch up with its previous signal, `a`, and it still does that after switching.
  //
  // #TODO[Bug] `obs2` should only get 100.
  it("[known bug] stream.flatMapSwitch(signal): emits the previous signal's value after switching, when it's restarted") {
    val f = new Fixture
    import f._
    val id = Var("a")
    val a = Var(1)
    val b = Var(100)
    val switched = id.signal.updates.flatMapSwitch(id => if (id == "a") a.signal else b.signal)
    start("obs1", switched)
    id.set("b")
    id.set("a")
    assert(log.flush() == "obs1: 100, obs1: 1")

    kill()
    id.set("b")
    a.set(2)
    start("obs2", switched)
    assert(log.flush() == "kill, obs2: 100, obs2: 2")

    // It does observe the right signal
    a.set(3)
    assert(log.flush() == "-")

    b.set(101)
    assert(log.flush() == "obs2: 101")
  }

  // #TODO[Bug] Same as above. It's stopped by the event that would have made it switch,
  //  so the previous signal is still `a`.
  it("[known bug] stream.flatMapSwitch(signal): same, if it's stopped by an observer of the parent's event") {
    val f = new Fixture
    import f._
    val id = Var("a")
    val a = Var(1)
    val b = Var(100)
    val switched = id.signal.updates.flatMapSwitch(id => if (id == "a") a.signal else b.signal)
    var isArmed = false
    id.signal.foreach(id => if (isArmed && id == "b") { isArmed = false; kill() })
    start("obs1", switched)
    id.set("b")
    id.set("a")
    assert(log.flush() == "obs1: 100, obs1: 1")

    isArmed = true
    id.set("b")
    assert(log.flush() == "kill")

    a.set(2)
    start("obs2", switched)
    assert(log.flush() == "obs2: 100, obs2: 2")

    a.set(3)
    assert(log.flush() == "-")

    b.set(101)
    assert(log.flush() == "obs2: 101")
  }
}
