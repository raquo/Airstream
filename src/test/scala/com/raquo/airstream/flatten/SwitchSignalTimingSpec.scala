package com.raquo.airstream.flatten

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observable, Signal, Transaction}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedSignal, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.{LazyStrictSignal, Val, Var}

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
  // after the transaction in which `inner` emits the second one. By then, the first
  // update is outdated, so `flatMapSwitch` into a signal skips it.
  // Ideally, we wouldn't swallow updates: `obs` should get (2,1), then (2,2), like
  // observers of `inner` do. Same for (3,2), then (3,3). But for that, `flatMapSwitch`
  // would need to keep a queue of pending updates and switches.
  for ((name, makeChild) <- List[(String, Signal[(Int, Int)] => Observable[(Int, Int)])](
    ("signal.flatMapSwitch(signal)", inner => Val(1).flatMapSwitch(_ => inner)),
    ("stream.flatMapSwitch(signal)", inner => EventStream.fromValue(1).flatMapSwitch(_ => inner))
  )) {
    it(s"[known limitation] $name: inner signal emits twice for one update, only emits the latest one") {
      val f = new Fixture
      import f._
      val x = Var(1)
      val y = x.signal.flatMapSwitch(v => Val(v))
      val inner = x.signal.combineWith(y)
      start("obs", makeChild(inner))
      assert(log.flush() == "obs: (1,1)")

      x.set(2)
      assert(log.flush() == "obs: (2,2)")

      x.set(3)
      assert(log.flush() == "obs: (3,3)")
    }
  }

  // #TODO[Bug] `obs` should get (2,1), then (2,2), like observers of `inner` do. Now, it
  //  stays at the outdated value until the next update.
  it("[known bug] signal.flatMapSwitch(stream): emits two updates of the inner signal in the wrong order") {
    val f = new Fixture
    import f._
    val x = Var(1)
    val y = x.signal.flatMapSwitch(v => Val(v))
    val inner = x.signal.combineWith(y)
    start("obs", Val(1).flatMapSwitch(_ => inner.updates))
    assert(log.flush() == "-")

    x.set(2)
    assert(log.flush() == "obs: (2,2), obs: (2,1)")

    x.set(3)
    assert(log.flush() == "obs: (3,3), obs: (3,2)")
  }

  // Same as above, but here, `inner` has two updates, because its observer updates it.
  // Ideally, `obs1` would get 2, then 3.
  for ((name, makeChild, afterRestart) <- List[(String, Signal[Int] => Observable[Int], String)](
    ("signal.flatMapSwitch(signal)", inner => Val(1).flatMapSwitch(_ => inner), "kill, obs2: 3"),
    // We've already emitted 3, so this doesn't emit it again
    ("stream.flatMapSwitch(signal)", inner => EventStream.fromValue(1, emitOnce = true).flatMapSwitch(_ => inner), "kill")
  )) {
    it(s"[known limitation] $name: inner signal's observer updates it, only emits the latest update") {
      val f = new Fixture
      import f._
      val inner = Var(1)
      inner.signal.foreach(v => if (v == 2) inner.set(3))
      val child = makeChild(inner.signal)
      start("obs1", child)
      assert(log.flush() == "obs1: 1")

      inner.set(2)
      assert(log.flush() == "obs1: 3")
      assert(inner.now() == 3)

      kill()
      start("obs2", child)
      assert(log.flush() == afterRestart)

      inner.set(4)
      assert(log.flush() == "obs2: 4")
    }
  }

  // #TODO[Bug] `obs1` should end with 3.
  it("[known bug] signal.flatMapSwitch(stream): inner signal's observer updates it, emits the updates in the wrong order") {
    val f = new Fixture
    import f._
    val inner = Var(1)
    inner.signal.foreach(v => if (v == 2) inner.set(3))
    val child = Val(1).flatMapSwitch(_ => inner.signal.updates)
    start("obs1", child)
    assert(log.flush() == "-")

    inner.set(2)
    assert(log.flush() == "obs1: 3, obs1: 2")
    assert(inner.now() == 3)

    kill()
    start("obs2", child)
    assert(log.flush() == "kill")

    inner.set(4)
    assert(log.flush() == "obs2: 4")
  }

  // The updates come one after another, so none of them are outdated when we emit them.
  for (isStream <- List(false, true)) {
    val name = if (isStream) "stream.flatMapSwitch(signal)" else "signal.flatMapSwitch(signal)"

    it(s"$name: emits every update if the inner signal is updated several times in one transaction") {
      val f = new Fixture
      import f._
      val inner = Var(1)
      val trigger = new EventBus[Unit]
      start("obs", if (isStream) EventStream.fromValue(1).flatMapSwitch(_ => inner.signal) else Val(1).flatMapSwitch(_ => inner.signal))
      trigger.events.foreach { _ =>
        inner.set(2)
        inner.set(3)
        inner.set(4)
      }
      assert(log.flush() == "obs: 1")

      trigger.emit(())
      assert(log.flush() == "obs: 2, obs: 3, obs: 4")
    }
  }

  it("inner signal that emits twice for one update emits in the right order") {
    val f = new Fixture
    import f._
    val x = Var(1)
    val y = x.signal.flatMapSwitch(v => Val(v))
    start("obs", x.signal.combineWith(y))
    assert(log.flush() == "obs: (1,1)")

    // `y` updates in a new transaction, so `combineWith` emits twice, as expected.
    // What matters here is that (2,2) comes last.
    x.set(2)
    assert(log.flush() == "obs: (2,1), obs: (2,2)")
  }

  // The previous signal's event was already on its way when we switched, so it's
  // outdated.
  it("signal.flatMapSwitch(signal): does not emit the previous signal's event after switching") {
    val f = new Fixture
    import f._
    val isA = Var(true)
    val a = Var(0)
    val b = Var(100)
    a.signal.foreach(v => if (v == 2) isA.set(false))
    start("obs", isA.signal.flatMapSwitch(if (_) a.signal else b.signal))
    assert(log.flush() == "obs: 0")

    // Ideally, we wouldn't swallow updates: `obs` would get 2, then 100.
    a.set(2)
    withClue("[known limitation] ") {
      assert(log.flush() == "obs: 100")
    }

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
  // We only switch to `c`, and never start `b`.
  // Ideally, we wouldn't swallow the parent's events: we would switch to `b`, and then to
  // `c`, so `obs` would get 2, then 3. But for that, we'd need a queue of pending switches.
  for (isStream <- List(false, true)) {
    val name = if (isStream) "stream.flattenSwitch with signals" else "signal.flattenSwitch"

    it(s"[known limitation] $name: parent's observer switches it again, only switches to the latest signal") {
      val f = new ThreeSignalsFixture
      import f._
      val parent = Var(signalA)
      parent.signal.foreach(s => if (s eq signalB) parent.set(signalC))
      val switched = if (isStream) parent.signal.updates.flattenSwitch else parent.signal.flattenSwitch
      start("obs", switched)
      parent.set(signalA)
      assert(log.flush() == "obs: 1, a-start-1")

      parent.set(signalB)
      assert(log.flush() == "obs: 3, c-start-1, a-stop-1")

      c.emit(30)
      assert(log.flush() == "obs: 33")
      b.emit(20)
      assert(log.flush() == "-")

      kill()
      assert(log.flush() == "kill, c-stop-1")
      assert(!b.isRunning)

      start("obs2", switched)
      assert(log.flush() == (if (isStream) "c-start-2" else "obs2: 33, c-start-2"))
    }

    // Same, but the parent switches to `b`, `c`, and `b` again. Both times, `b` is in the
    // same `Success`.
    // Ideally, we would switch every time, so `obs` would get 2, 3, and 2 again.
    it(s"[known limitation] $name: parent's observer switches it to another signal and back, only switches once") {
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
      assert(log.flush() == "obs: 2, b-start-1, a-stop-1")

      b.emit(20)
      assert(log.flush() == "obs: 22")
      c.emit(30)
      assert(log.flush() == "-")

      kill()
      assert(log.flush() == "kill, b-stop-1")
      assert(!c.isRunning)
    }

    // Ideally, we would switch to `b`, and then back to `a`, so `obs` would get 2, then 1.
    it(s"[known limitation] $name: parent's observer switches it back to the previous signal, does not restart it") {
      val f = new ThreeSignalsFixture
      import f._
      val parent = Var(signalA)
      parent.signal.foreach(s => if (s eq signalB) parent.set(signalA))
      start("obs", if (isStream) parent.signal.toStream.flattenSwitch else parent.signal.flattenSwitch)
      assert(log.flush() == "obs: 1, a-start-1")

      parent.set(signalB)
      assert(log.flush() == "obs: 1")

      a.emit(10)
      assert(log.flush() == "obs: 11")
      b.emit(20)
      assert(log.flush() == "-")

      kill()
      assert(log.flush() == "kill, a-stop-1")
      assert(!b.isRunning)
    }

    it(s"$name: parent's observer switches it again, does not restart the common ancestor") {
      val f = new ThreeSignalsFixture
      import f._
      val otherA = a.observable.map(_ + 100)
      val parent = Var(signalA)
      parent.signal.foreach(s => if (s eq signalB) parent.set(otherA))
      start("obs", if (isStream) parent.signal.toStream.flattenSwitch else parent.signal.flattenSwitch)
      assert(log.flush() == "obs: 1, a-start-1")

      // Ideally, we wouldn't swallow the parent's events: `obs` would get 2, then 100.
      parent.set(signalB)
      withClue("[known limitation] ") {
        assert(log.flush() == "obs: 100")
      }

      a.emit(10)
      assert(log.flush() == "obs: 110")

      kill()
      assert(log.flush() == "kill, a-stop-1")
      assert(!b.isRunning)
    }

    // `obs2` starts first, so it gets the parent's event first. The previous signal of
    // `obs1` emits before the parent does, but that should not change the order.
    it(s"$name: two of them switch in the order in which they got the parent's event") {
      val f = new Fixture
      import f._
      val isPrev = Var(true)
      val prev = Var(1)
      val next = Var(100)
      def makeSwitched(prevSignal: Signal[Int]): Observable[Int] = {
        val project = (v: Boolean) => if (v) prevSignal else next.signal
        if (isStream) isPrev.signal.toStream.flatMapSwitch(project) else isPrev.signal.flatMapSwitch(project)
      }
      start("obs2", makeSwitched(Val(0)))
      start("obs1", makeSwitched(prev.signal))
      assert(log.flush() == "obs2: 0, obs1: 1")

      Var.set(prev -> 2, isPrev -> false)
      assert(log.flush() == "obs2: 100, obs1: 100")
    }

    it(s"$name: parent emits several times while it's starting, switches every time") {
      val f = new ThreeSignalsFixture
      import f._
      val parent = Var(signalA)
      val switched = if (isStream) parent.signal.toStream.flattenSwitch else parent.signal.flattenSwitch
      Transaction.onStart.shared {
        start("obs", switched)
        parent.set(signalB)
        parent.set(signalC)
      }
      // These are separate transactions, so none of the signals are outdated
      assert(log.flush() ==
        "obs: 1, a-start-1, obs: 2, b-start-1, a-stop-1, obs: 3, c-start-1, b-stop-1"
      )

      c.emit(30)
      assert(log.flush() == "obs: 33")

      kill()
      assert(log.flush() == "kill, c-stop-1")
    }

    // The parent's observer starts `child`, and when that emits its first value, `obs1`
    // is removed. `switched` keeps running, because `child` is already observing it.
    it(s"$name: observer is replaced by its own child before switching, only observes the new signal once") {
      val f = new ThreeSignalsFixture
      import f._
      val parent = Var(signalA)
      val switched = if (isStream) parent.signal.toStream.flattenSwitch else parent.signal.flattenSwitch
      val child = switched.matchStreamOrSignal(ifStream = _.startWith(-1), ifSignal = _.map(identity))
      var maybeChildSub: Option[Subscription] = None
      start("obs1", switched)
      assert(log.flush() == "obs1: 1, a-start-1")

      parent.signal.map(identity).foreach { s =>
        if (s eq signalB) {
          maybeChildSub = Some(child.foreach { v =>
            log += s"child: $v"
            if (maybeChildSub.isEmpty) kill()
          })
        }
      }
      // If the parent is a signal, `child` would ideally only get 2. But when it starts,
      // `switched` hasn't switched yet, so it still has the old value, 1.
      parent.set(signalB)
      withClue(if (isStream) "" else "[known limitation] ") {
        assert(log.flush() == s"child: ${if (isStream) -1 else 1}, kill, child: 2, b-start-1, a-stop-1")
      }

      b.emit(20)
      assert(log.flush() == "child: 22")

      maybeChildSub.get.kill()
      assert(log.flush() == "b-stop-1")
    }
  }

  // -- Stopped while switching

  // `b` is started after we emit its value. If that stops us, `b` would ideally not
  // start. But we've already added our observer to it by then, and starting and stopping
  // it is the simplest way to clean up, see the same case in `AddingObserverSpec`.
  for (isStream <- List(false, true)) {
    val name = if (isStream) "stream.flattenSwitch with signals" else "signal.flattenSwitch"

    /** `obs1` removes itself when it gets the first value of `b`, and calls `onKilled`. */
    class StoppedWhileSwitchingFixture(onKilled: StoppedWhileSwitchingFixture => Unit) extends ThreeSignalsFixture {

      val parent: Var[Signal[Int]] = Var(signalA)

      val switched: Observable[Int] = {
        if (isStream) parent.signal.toStream.flattenSwitch else parent.signal.flattenSwitch
      }

      private lazy val sub1: Subscription = switched.foreach { v =>
        log += s"obs1: $v"
        if (v == 2) {
          log += "kill obs1"
          sub1.kill()
          onKilled(this)
        }
      }

      sub1
    }

    for (isRestarted <- List(false, true)) {
      val action = if (isRestarted) "stopped, restarted, and stopped again" else "stopped"

      it(s"$name: $action by its own observer while switching, new signal starts and stops") {
        val f = new StoppedWhileSwitchingFixture(f => {
          if (isRestarted) {
            f.start("obs2", f.switched)
            f.kill()
          }
        })
        import f._
        assert(log.flush() == "obs1: 1, a-start-1")

        // Also, `obs2` would ideally not get 2 after it's killed, or twice. But it was
        // added and removed while `switched` was emitting 2.
        parent.set(signalB)
        withClue("[known limitation] ") {
          assert(log.flush() == (
            if (!isRestarted) "obs1: 2, kill obs1, b-start-1, b-stop-1, a-stop-1"
            else if (isStream) "obs1: 2, kill obs1, kill, obs2: 2, b-start-1, b-stop-1, a-stop-1"
            else "obs1: 2, kill obs1, obs2: 2, kill, obs2: 2, b-start-1, b-stop-1, a-stop-1"
          ))
        }
        assert(!b.isRunning)

        // The stream has already emitted 2
        start("obs3", switched)
        assert(log.flush() == (if (isStream) "b-start-2" else "obs3: 2, b-start-2"))

        b.emit(20)
        assert(log.flush() == "obs3: 22")

        kill()
        assert(log.flush() == "kill, b-stop-2")
      }
    }

    it(s"$name: stopped and restarted by its own observer while switching, only observes the new signal once") {
      val f = new StoppedWhileSwitchingFixture(f => f.start("obs2", f.switched))
      import f._
      assert(log.flush() == "obs1: 1, a-start-1")

      // If the parent is a signal, `obs2` would ideally not get 2 twice. But it was added
      // while `switched` was emitting 2.
      parent.set(signalB)
      withClue(if (isStream) "" else "[known limitation] ") {
        assert(log.flush() == (
          if (isStream) "obs1: 2, kill obs1, obs2: 2, b-start-1, a-stop-1"
          else "obs1: 2, kill obs1, obs2: 2, obs2: 2, b-start-1, a-stop-1"
        ))
      }

      b.emit(20)
      assert(log.flush() == "obs2: 22")

      parent.set(signalC)
      assert(log.flush() == "obs2: 3, c-start-1, b-stop-1")

      kill()
      assert(log.flush() == "kill, c-stop-1")
    }

    it(s"$name: stopped by its own observer while switching, restarted after the parent switches again") {
      val f = new StoppedWhileSwitchingFixture(_ => ())
      import f._
      assert(log.flush() == "obs1: 1, a-start-1")

      parent.set(signalB)
      withClue("[known limitation] ") {
        assert(log.flush() == "obs1: 2, kill obs1, b-start-1, b-stop-1, a-stop-1")
      }

      parent.set(signalC)
      assert(log.flush() == "-")

      // The stream only gets the parent's missed update after it's restarted, so it starts
      // with `b`, as usual.
      start("obs2", switched)
      assert(log.flush() == (if (isStream) "b-start-2, obs2: 3, c-start-1, b-stop-2" else "obs2: 3, c-start-1"))

      b.emit(20)
      assert(log.flush() == "-")
      c.emit(30)
      assert(log.flush() == "obs2: 33")

      kill()
      assert(log.flush() == "kill, c-stop-1")
      assert(!b.isRunning)
    }

    it(s"$name: stopped by its own observer while switching, restarted by the parent's `stop` callback") {
      val f = new ThreeSignalsFixture
      import f._
      var setParent: Signal[Int] => Unit = _ => ()
      var isRestarted = false
      lazy val parent: Signal[Signal[Int]] = Signal.fromCustomSource[Signal[Int]](
        initial = Success(signalA),
        start = (setValue, _, _, _) => setParent = s => setValue(Success(s)),
        stop = _ => {
          if (!isRestarted) {
            isRestarted = true
            start("obs2", switched)
          }
        }
      )
      lazy val switched: Observable[Int] = if (isStream) parent.toStream.flattenSwitch else parent.flattenSwitch
      lazy val sub1: Subscription = switched.foreach { v =>
        log += s"obs1: $v"
        if (v == 2) sub1.kill()
      }
      sub1
      assert(log.flush() == "obs1: 1, a-start-1")

      setParent(signalB)
      // The stream has already emitted 2
      assert(log.flush() == s"obs1: 2, ${if (isStream) "" else "obs2: 2, "}b-start-1, a-stop-1")

      b.emit(20)
      assert(log.flush() == "obs2: 22")

      kill()
      assert(log.flush() == "kill, b-stop-1")
    }

    // The parent's event comes while `switched` is still emitting the value of `b`
    it(s"$name: stopped and restarted by its own observer while switching, and switched again") {
      val f = new StoppedWhileSwitchingFixture(f => {
        f.start("obs2", f.switched)
        f.parent.set(f.signalC)
      })
      import f._
      assert(log.flush() == "obs1: 1, a-start-1")

      // Same as above: if the parent is a signal, `obs2` would ideally not get 2 twice.
      parent.set(signalB)
      withClue(if (isStream) "" else "[known limitation] ") {
        assert(log.flush() == (
          if (isStream) "obs1: 2, kill obs1, obs2: 2, b-start-1, a-stop-1, obs2: 3, c-start-1, b-stop-1"
          else "obs1: 2, kill obs1, obs2: 2, obs2: 2, b-start-1, a-stop-1, obs2: 3, c-start-1, b-stop-1"
        ))
      }

      c.emit(30)
      assert(log.flush() == "obs2: 33")

      kill()
      assert(log.flush() == "kill, c-stop-1")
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
      assert(log.flush() == "obs2: 0, inner2-start-1")

      inner2.emit(5)
      assert(log.flush() == "obs2: 5")

      kill()
      assert(log.flush() == "kill, inner2-stop-1")
    }

    // We've already switched when we were restarted, so the switch that was scheduled
    // before that has nothing to do.
    it(s"$name: stopped and restarted before switching, only switches once") {
      val f = new SwitchFixture
      import f._
      start("obs1", switched)
      switchTo(inner1)
      addKiller(start("obs2", switched))
      assert(log.flush() == "obs1: 0, inner1-start-1")

      switchTo(inner2)
      assert(log.flush() == "kill, obs2: 0, inner2-start-1, inner1-stop-1")

      inner2.emit(5)
      assert(log.flush() == "obs2: 5")

      kill()
      assert(log.flush() == "kill, inner2-stop-1")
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

  // Same, but restarted before the switch that was already scheduled runs.
  for {
    isStream <- List(false, true)
    hasUpdated <- List(false, true)
  } {
    val name = if (isStream) "stream.flatMapSwitch(signal)" else "signal.flatMapSwitch(signal)"

    it(s"$name: stopped and restarted before switching, gets the new signal's value once (hasUpdated = $hasUpdated)") {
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
      assert(log.flush() == "kill, obs2: 100")

      a.set(2)
      assert(log.flush() == "-")

      b.set(102)
      assert(log.flush() == "obs2: 102")
    }
  }

  // The previous inner signal is the same signal as the parent, so its event is still on
  // its way when we switch. It must not make us think that we've used `other`'s value.
  it("signal.flatMapSwitch(signal): stopped before switching away from its parent, gets the new signal's value when it's restarted") {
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
    assert(log.flush() == "obs2: 100")

    other.set(101)
    assert(log.flush() == "obs2: 101")
  }

  // -- Parent switches while we're restarting

  // When this is restarted, `updates` makes it switch to `b`. It was also about to catch
  // up with its previous signal, `a`, but that's outdated after switching.
  it("stream.flatMapSwitch(signal): does not emit the previous signal's value after switching, when it's restarted") {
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
    assert(log.flush() == "kill, obs2: 100")

    a.set(3)
    assert(log.flush() == "-")

    b.set(101)
    assert(log.flush() == "obs2: 101")
  }

  // Same as above, but it's stopped by the event that would have made it switch, so the
  // previous signal is still `a`.
  it("stream.flatMapSwitch(signal): same, if it's stopped by an observer of the parent's event") {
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
    assert(log.flush() == "obs2: 100")

    a.set(3)
    assert(log.flush() == "-")

    b.set(101)
    assert(log.flush() == "obs2: 101")
  }

  // `switched` hasn't missed anything when it's restarted, so it must not schedule a
  // transaction then: that would switch to `b` too early, and also emit 100.
  it("stream.flatMapSwitch(signal): restarted right before switching, only emits the new signal's latest value") {
    val f = new Fixture
    import f._
    val trigger = Var(1)
    val id = Var("a")
    val a = Var(1)
    val b = Var(100)
    val switched = id.signal.updates.flatMapSwitch(id => if (id == "a") a.signal else b.signal)
    start("obs1", switched)
    id.set("a")
    assert(log.flush() == "obs1: 1")

    kill()
    trigger.signal.updates.foreach(_ => start("obs2", switched))
    id.signal.updates.foreach(_ => b.set(101)) // Gets the event before `switched` does
    Var.set(trigger -> 2, id -> "b")
    assert(log.flush() == "kill, obs2: 101")

    a.set(2)
    assert(log.flush() == "-")

    b.set(102)
    assert(log.flush() == "obs2: 102")
  }

  // -- Several things change at once

  for (isStream <- List(false, true)) {

    val name = if (isStream) "stream.flatMapSwitch(signal)" else "signal.flatMapSwitch(signal)"

    /** Stream parents don't emit the initial value, so emit it again after starting. */
    def startSwitched[A, B](f: Fixture, parent: Var[A])(project: A => Signal[B]): Observable[B] = {
      val switched = if (isStream) {
        parent.signal.updates.flatMapSwitch(project)
      } else {
        parent.signal.flatMapSwitch(project)
      }
      f.start("obs1", switched)
      if (isStream) parent.set(parent.now())
      switched
    }

    // The outdated signal has its own observer, so it emits before the right one does.
    // We must not mistake its event for the right signal's update.
    it(s"$name: parent's observer switches it from a derived signal back to its source") {
      val f = new Fixture
      import f._
      val page = Var("raw")
      val price = Var(1)
      val formatted = price.signal.map(v => s"$$$v")
      val raw = price.signal.map(_.toString)
      formatted.foreach(_ => ())
      page.signal.foreach(p => if (p == "formatted") page.set("raw"))
      val switched = startSwitched(f, page)(p => if (p == "raw") raw else formatted)
      assert(log.flush() == "obs1: 1")

      // Ideally, we wouldn't swallow the parent's events: `obs1` would get $1, then 1.
      page.set("formatted")
      withClue("[known limitation] ") {
        assert(log.flush() == "obs1: 1")
      }

      price.set(2)
      assert(log.flush() == "obs1: 2")

      price.set(3)
      assert(log.flush() == "obs1: 3")

      kill()
      start("obs2", switched)
      assert(log.flush() == (if (isStream) "kill" else "kill, obs2: 3"))
    }

    it(s"$name: restarted before switching, then switches back") {
      val f = new Fixture
      import f._
      val page = Var("raw")
      val price = Var(1)
      val switched = startSwitched(f, page)(p => if (p == "raw") price.signal.map(_.toString) else price.signal.map(v => s"$$$v"))
      page.signal.map(identity).foreach { p =>
        if (p == "formatted") {
          kill()
          start("obs2", switched)
        }
      }
      assert(log.flush() == "obs1: 1")

      page.set("formatted")
      assert(log.flush() == "kill, obs2: $1")

      page.set("raw")
      assert(log.flush() == "obs2: 1")

      price.set(2)
      assert(log.flush() == "obs2: 2")

      price.set(3)
      assert(log.flush() == "obs2: 3")
    }

    // Same as "parent's observer switches it again", but with other kinds of signals
    for ((kind, makeInner) <- List[(String, Signal[Int] => Signal[Int])](
      ("Var's signal", identity),
      ("map", _.map(identity)),
      ("combineWithFn", _.combineWithFn(Val(0))(_ + _)),
      ("distinct", _.combineWithFn(Val(0))(_ + _).distinct),
      ("strict", s => LazyStrictSignal(s.combineWithFn(Val(0))(_ + _), "inner", ".strict")),
      ("splitOne", _.splitOne(_ => ())(child => child).flatMapSwitch(identity)),
      ("signal.flatMapSwitch(signal)", s => Val(0).flatMapSwitch(_ => s))
    )) {
      it(s"$name: parent's observer switches it again, inner signal: $kind") {
        val f = new Fixture
        import f._
        val page = Var("home")
        val home = Var(1)
        val admin = Var(10)
        val login = Var(100)
        val inners = Map("home" -> makeInner(home.signal), "admin" -> makeInner(admin.signal), "login" -> makeInner(login.signal))
        page.signal.foreach(p => if (p == "admin") page.set("login"))
        val switched = startSwitched(f, page)(inners)
        assert(log.flush() == "obs1: 1")

        // Ideally, we wouldn't swallow the parent's events: `obs1` would get 10, then 100.
        page.set("admin")
        withClue("[known limitation] ") {
          assert(log.flush() == "obs1: 100")
        }

        home.set(2)
        admin.set(11)
        assert(log.flush() == "-")

        login.set(101)
        assert(log.flush() == "obs1: 101")

        kill()
        login.set(102)
        start("obs2", switched)
        assert(log.flush() == "kill, obs2: 102")

        login.set(103)
        assert(log.flush() == "obs2: 103")

        page.set("home")
        assert(log.flush() == "obs2: 2")
      }
    }

    it(s"$name: nested, both switch at once") {
      val f = new Fixture
      import f._
      val outer = Var(1)
      val inner = Var(1)
      val a = Var("a1")
      val b = Var("b1")
      val nested = inner.signal.flatMapSwitch(v => if (v % 2 == 1) a.signal else b.signal)
      startSwitched(f, outer)(v => if (v % 2 == 1) nested else nested.map(_ + "!"))
      assert(log.flush() == "obs1: a1")

      // Ideally, this would only emit "b1!". But the outer one switches first, and then the
      // inner one, in another transaction.
      Var.set(outer -> 2, inner -> 2)
      withClue("[known limitation] ") {
        assert(log.flush() == "obs1: a1!, obs1: b1!")
      }

      b.set("b2")
      assert(log.flush() == "obs1: b2!")
      a.set("a2")
      assert(log.flush() == "-")

      // Here, the inner one switches first
      Var.set(inner -> 3, outer -> 3)
      assert(log.flush() == "obs1: a2")
    }

    it(s"$name: parent's observer switches it to signals that never updated") {
      val f = new Fixture
      import f._
      val page = Var("home")
      page.signal.foreach(p => if (p == "admin") page.set("login"))
      val switched = startSwitched(f, page)(p => Val(p))
      assert(log.flush() == "obs1: home")

      // Ideally, we wouldn't swallow the parent's events: `obs1` would get "admin" first.
      page.set("admin")
      withClue("[known limitation] ") {
        assert(log.flush() == "obs1: login")
      }

      kill()
      start("obs2", switched)
      assert(log.flush() == (if (isStream) "kill" else "kill, obs2: login"))
    }

    it(s"$name: parent's observer switches it to errors") {
      val f = new Fixture
      import f._
      val page = Var("home")
      page.signal.foreach(p => if (p == "admin") page.set("login"))
      val switched = startSwitched(f, page)(p => if (p == "home") Val(p) else throw new Exception(s"no $p"))
      assert(log.flush() == "obs1: home")

      // Ideally, we wouldn't swallow errors: `obs1` would get "no admin" first.
      page.set("admin")
      withClue("[known limitation] ") {
        assert(log.flush() == "obs1: ERR no login")
      }

      kill()
      start("obs2", switched)
      assert(log.flush() == (if (isStream) "kill" else "kill, obs2: ERR no login"))

      page.set("home")
      assert(log.flush() == "obs2: home")
    }

    it(s"$name: stopped after the inner signal's event, but before emitting it, gets the update when it's restarted") {
      val f = new Fixture
      import f._
      val inner = Var(1)
      val switched = startSwitched(f, Var(0))(_ => inner.signal)
      inner.signal.foreach(v => if (v == 2) kill())
      assert(log.flush() == "obs1: 1")

      inner.set(2)
      assert(log.flush() == "kill")

      start("obs2", switched)
      assert(log.flush() == "obs2: 2")

      inner.set(3)
      assert(log.flush() == "obs2: 3")
    }

    // The second start is so short that we don't switch then either.
    it(s"$name: stopped before switching, restarted and stopped again, gets the new signal's latest value later") {
      val f = new Fixture
      import f._
      val page = Var("a")
      val a = Var(1)
      val b = Var(100)
      val signalB = b.signal.combineWithFn(Val(0))(_ + _)
      signalB.foreach(_ => ()).kill() // So that it has a value, which can get outdated
      val switched = startSwitched(f, page)(p => if (p == "a") a.signal else signalB)
      page.signal.map(identity).foreach { p =>
        if (p == "b") {
          kill()
          start("obs2", switched)
          kill()
        }
      }
      assert(log.flush() == "obs1: 1")

      page.set("b")
      assert(log.flush() == (if (isStream) "kill, kill" else "kill, obs2: 100, kill"))

      b.set(101)
      assert(log.flush() == "-")

      start("obs3", switched)
      assert(log.flush() == "obs3: 101")

      b.set(102)
      assert(log.flush() == "obs3: 102")
    }

    it(s"$name: stopped before switching to an error, gets the error when it's restarted") {
      val f = new Fixture
      import f._
      val page = Var("home")
      val switched = startSwitched(f, page)(p => if (p == "home") Val(p) else throw new Exception(s"no $p"))
      page.signal.map(identity).foreach(p => if (p == "admin") kill())
      assert(log.flush() == "obs1: home")

      page.set("admin")
      assert(log.flush() == "kill")

      start("obs2", switched)
      assert(log.flush() == "obs2: ERR no admin")

      // The error is not an update anymore
      kill()
      start("obs3", switched)
      assert(log.flush() == (if (isStream) "kill" else "kill, obs3: ERR no admin"))
    }

    // The previous inner signal is the same signal as the parent, so we still get its
    // event after the parent's error. That should not affect the parent's observers.
    it(s"$name: switches from its own parent to an error") {
      val f = new Fixture
      import f._
      val number = Var(1)
      startSwitched(f, number)(n => if (n == 2) throw new Exception("two") else number.signal)
      start("obs2", number.signal.map(identity))
      assert(log.flush() == "obs1: 1, obs2: 1")

      number.set(2)
      assert(log.flush() == "obs2: 2, obs1: ERR two")

      number.set(3)
      assert(log.flush() == "obs2: 3, obs1: 3")
    }

    // In one transaction, `x` emits, the parent switches from `x` to `y`, and `y` emits.
    it(s"$name: all signals update at once") {
      val f = new Fixture
      import f._
      val page = Var("x")
      val x = Var("x1")
      val y = Var("y1")
      startSwitched(f, page)(p => if (p == "x") x.signal else y.signal)
      assert(log.flush() == "obs1: x1")

      Var.set(x -> "x2", page -> "y", y -> "y2")
      assert(log.flush() == "obs1: y2")

      y.set("y3")
      assert(log.flush() == "obs1: y3")

      Var.set(y -> "y4", x -> "x4", page -> "x")
      assert(log.flush() == "obs1: x4")

      x.set("x5")
      assert(log.flush() == "obs1: x5")

      Var.set(page -> "y", y -> "y6", x -> "x6")
      assert(log.flush() == "obs1: y6")

      x.set("x7")
      assert(log.flush() == "-")

      y.set("y7")
      assert(log.flush() == "obs1: y7")
    }

    // Same, but we're restarted while `y` is emitting, before we've switched to it. We
    // don't observe it yet, so stopping must not remove the observer that we add when
    // we're restarted.
    it(s"$name: all signals update at once, restarted while the new signal is emitting") {
      val f = new Fixture
      import f._
      val page = Var("x")
      val x = Var("x1")
      val y = Var("y1")
      val switched = startSwitched(f, page)(p => if (p == "x") x.signal else y.signal)
      y.signal.foreach { v =>
        if (v == "y2") {
          kill()
          start("obs2", switched)
        }
      }
      assert(log.flush() == "obs1: x1")

      Var.set(x -> "x2", page -> "y", y -> "y2")
      assert(log.flush() == "kill, obs2: y2")

      y.set("y3")
      assert(log.flush() == "obs2: y3")

      y.set("y4")
      assert(log.flush() == "obs2: y4")

      x.set("x3")
      assert(log.flush() == "-")

      kill()
      start("obs3", switched)
      assert(log.flush() == (if (isStream) "kill" else "kill, obs3: y4"))
    }

    // Same, but the previous inner signal is the same signal as the parent.
    it(s"$name: switches away from its parent, restarted while the new signal is emitting") {
      val f = new Fixture
      import f._
      val number = Var(1)
      val other = Var(100)
      val switched = startSwitched(f, number)(n => if (n == 1) number.signal else other.signal)
      other.signal.foreach { v =>
        if (v == 101) {
          kill()
          start("obs2", switched)
        }
      }
      assert(log.flush() == "obs1: 1")

      Var.set(number -> 2, other -> 101)
      assert(log.flush() == "kill, obs2: 101")

      number.set(3)
      assert(log.flush() == "-")

      other.set(102)
      assert(log.flush() == "obs2: 102")
    }
  }

  // -- Inner signals with streams that emit when they're started

  // These streams schedule their events with `Transaction.onStart`, and that only works
  // inside `Transaction.onStart.shared`.
  for ((name, isStream) <- List(
    ("signal.flatMapSwitch(signal)", false),
    ("stream.flatMapSwitch(signal)", true)
  )) {

    def startSwitched(f: Fixture, parent: Var[Int])(project: Int => Signal[Int]): Unit = {
      val switched = {
        if (isStream) parent.signal.updates.flatMapSwitch(project) else parent.signal.flatMapSwitch(project)
      }
      f.start("obs", switched)
    }

    it(s"$name: switches to a signal made from `toStream`, gets its on-start event") {
      val f = new Fixture
      import f._
      val parent = Var(0)
      val source = Var(10)
      val inner = source.signal.toStream.startWith(-1)
      startSwitched(f, parent)(v => if (v == 0) Val(0) else inner)
      assert(log.flush() == (if (isStream) "-" else "obs: 0"))

      parent.set(1)
      assert(log.flush() == "obs: -1, obs: 10")

      source.set(20)
      assert(log.flush() == "obs: 20")
    }

    it(s"$name: switches back to a signal made from `updates`, gets the update that it missed") {
      val f = new Fixture
      import f._
      val parent = Var(0)
      val source = Var(10)
      val inner = source.signal.updates.startWith(-1)
      startSwitched(f, parent)(v => if (v % 2 == 0) Val(0) else inner)
      assert(log.flush() == (if (isStream) "-" else "obs: 0"))

      parent.set(1)
      assert(log.flush() == "obs: -1")

      source.set(20)
      assert(log.flush() == "obs: 20")

      parent.set(2)
      assert(log.flush() == "obs: 0")

      source.set(30)
      assert(log.flush() == "-")

      parent.set(3)
      assert(log.flush() == "obs: 20, obs: 30")

      source.set(40)
      assert(log.flush() == "obs: 40")
    }
  }
}
