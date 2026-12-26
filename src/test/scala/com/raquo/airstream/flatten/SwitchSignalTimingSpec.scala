package com.raquo.airstream.flatten

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observable, Signal}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedSignal, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.{Val, Var}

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

    // #TODO[Bug] `obs2` should get every event only once, and `inner2` should stop at
    //  the end. `onStart` has already added our observer to `inner2`, but then the
    //  transaction that was supposed to do the switch sees that we're running, and adds
    //  it again.
    it(s"[known bug] $name: stopped and restarted before switching, observes the inner signal twice, and leaks it") {
      val f = new SwitchFixture
      import f._
      start("obs1", switched)
      switchTo(inner1)
      addKiller(start("obs2", switched))
      assert(log.flush() == "obs1: 0, inner1-start-1")

      switchTo(inner2)
      assert(log.flush() == (
        if (isStream) "kill, inner2-start-1, obs2: 0, inner1-stop-1, obs2: 0"
        else "kill, obs2: 0, inner2-start-1, obs2: 0, inner1-stop-1"
      ))

      inner2.emit(5)
      assert(log.flush() == "obs2: 5, obs2: 5")

      kill()
      assert(log.flush() == "kill")
      assert(inner2.isRunning)
    }
  }

  // #TODO[Bug] `obs2` should get 100. The switch resets the last seen `lastUpdateId` to
  //  0, but that's also the ID of a signal that wasn't evaluated yet, so when it's
  //  restarted, it looks like it already has the latest value.
  it("[known bug] signal.flatMapSwitch(signal): stopped before switching, shows the previous signal's value when it's restarted") {
    val f = new Fixture
    import f._
    val isA = Var(true)
    val a = Var(1)
    val other = Var(100)
    val b = other.signal.combineWithFn(Val(0))(_ + _)
    val switched = isA.signal.flatMapSwitch(if (_) a.signal else b)
    start("obs1", switched)
    isA.signal.map(identity).foreach(v => if (!v) kill())
    assert(log.flush() == "obs1: 1")

    isA.set(false)
    assert(log.flush() == "kill")

    start("obs2", switched)
    assert(log.flush() == "obs2: 1")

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
