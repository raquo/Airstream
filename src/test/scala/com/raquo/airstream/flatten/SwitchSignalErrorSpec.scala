package com.raquo.airstream.flatten

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.AirstreamError.TransactionDepthExceeded
import com.raquo.airstream.core.{AirstreamError, Observable, Observer, Signal, Transaction, WritableSignal}
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, LoggedSignal, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.{Val, Var}

import scala.collection.mutable
import scala.util.{Success, Try}

/** [[SwitchSignal]] and [[SwitchSignalStream]]: errors that are outdated by the time we
  * emit them, and switches that fail halfway. After those, it should be possible to
  * switch to another signal, and to restart, as usual.
  *
  * See also: `SwitchErrorSpec`, `SwitchSignalTimingSpec`, `CustomSourceStopErrorSpec`.
  */
class SwitchSignalErrorSpec extends UnitSpec with FailOnUnhandledErrors {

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

  for (isStream <- List(false, true)) {

    val name = if (isStream) "stream.flatMapSwitch(signal)" else "signal.flatMapSwitch(signal)"

    /** `toStream` emits the initial value too, but not when it's restarted. */
    def makeSwitched[A, B](parent: Signal[A])(project: A => Signal[B]): Observable[B] = {
      if (isStream) parent.toStream.flatMapSwitch(project) else parent.flatMapSwitch(project)
    }

    // -- Outdated errors

    // Ideally, we wouldn't swallow errors: `obs1` would get "no admin", then "login". But
    // for that, we'd need a queue of pending switches. Now, nobody gets this error, and
    // it's not reported as unhandled either.
    it(s"[known limitation] $name: parent's observer switches it from an error to a signal, the error is lost") {
      val f = new Fixture
      import f._
      val page = Var("home")
      page.signal.foreach(p => if (p == "admin") page.set("login"))
      val switched = makeSwitched(page.signal) { p =>
        if (p == "admin") throw ExpectedError(s"no $p") else Val(p)
      }
      start("obs1", switched)
      assert(log.flush() == "obs1: home")

      page.set("admin")
      assert(log.flush() == "obs1: login")
      assertUnhandledErrors()

      page.set("home")
      assert(log.flush() == "obs1: home")

      kill()
      start("obs2", switched)
      assert(log.flush() == (if (isStream) "kill" else "kill, obs2: home"))
      assertUnhandledErrors()
    }

    // Same as above, but here, it's the inner signal's error, and its own observer gets it.
    // Ideally, `obs1` would get "two", then 3.
    it(s"[known limitation] $name: inner signal's observer replaces its error, only emits the latest update") {
      val f = new Fixture
      import f._
      val inner = Var(1)
      val switched = makeSwitched(Val(0))(_ => inner.signal)
      inner.signal.addObserver(log.observer("inner"))
      inner.signal.recoverToTry.foreach(v => if (v.isFailure) inner.set(3))
      start("obs1", switched)
      assert(log.flush() == "inner: 1, obs1: 1")

      inner.setError(ExpectedError("two"))
      assert(log.flush() == "inner: ERR two, inner: 3, obs1: 3")

      inner.set(4)
      assert(log.flush() == "inner: 4, obs1: 4")
    }

    it(s"$name: inner signal's error, then stopped before emitting it, gets it when it's restarted") {
      val f = new Fixture
      import f._
      val inner = Var(1)
      val switched = makeSwitched(Val(0))(_ => inner.signal)
      inner.signal.recoverToTry.foreach(v => if (v.isFailure) kill())
      start("obs1", switched)
      assert(log.flush() == "obs1: 1")

      inner.setError(ExpectedError("two"))
      assert(log.flush() == "kill")

      start("obs2", switched)
      assert(log.flush() == "obs2: ERR two")

      inner.set(3)
      assert(log.flush() == "obs2: 3")
    }

    // We're removed from the parent and added again while it's emitting the error, so we
    // get that event twice.
    it(s"$name: parent's observer restarts it on an error") {
      val f = new Fixture
      import f._
      val inner = new LoggedSignal("inner", log)
      val page = Var("home")
      val parent = page.signal.map(p => if (p == "admin") throw ExpectedError(s"no $p") else inner.observable)
      val switched = if (isStream) parent.toStream.flattenSwitch else parent.flattenSwitch
      parent.recoverToTry.foreach { signalTry =>
        if (signalTry.isFailure) {
          kill()
          start("obs2", switched)
        }
      }
      start("obs1", switched)
      assert(log.flush() == "obs1: 0, inner-start-1")

      page.set("admin")
      if (isStream) {
        // When it's restarted, it hasn't received the error yet, so it's still on `inner`
        assert(log.flush() == "kill, inner-stop-1, inner-start-2, obs2: ERR no admin, inner-stop-2")
      } else {
        // #TODO[Bug] `obs2` should get the error only once. It gets it as the initial value,
        //  and then as an event. Two equal errors are two updates, so we don't ignore it.
        withClue("[known bug] ") {
          assert(log.flush() == "kill, inner-stop-1, obs2: ERR no admin, obs2: ERR no admin")
        }
      }

      page.set("home")
      assert(log.flush() == s"obs2: 0, inner-start-${if (isStream) 3 else 2}")

      kill()
      assert(log.flush() == s"kill, inner-stop-${if (isStream) 3 else 2}")
    }

    it(s"$name: parent emits several errors in a row, emits each of them") {
      val f = new Fixture
      import f._
      val inner = new LoggedSignal("inner", log)
      val error = ExpectedError("same")
      val parent = Var.fromTry[Signal[Int]](Success(inner.observable))
      val switched = if (isStream) parent.signal.toStream.flattenSwitch else parent.signal.flattenSwitch
      start("obs1", switched)
      assert(log.flush() == "obs1: 0, inner-start-1")

      parent.setError(error)
      assert(log.flush() == "obs1: ERR same, inner-stop-1")

      parent.setError(error)
      assert(log.flush() == "obs1: ERR same")

      parent.setError(ExpectedError("other"))
      assert(log.flush() == "obs1: ERR other")

      parent.set(inner.observable)
      assert(log.flush() == "obs1: 0, inner-start-2")

      kill()
      assert(log.flush() == "kill, inner-stop-2")
    }

    // -- Inner signal throws

    for (throwIn <- List("initial", "start", "stop")) {
      it(s"$name: inner signal's `$throwIn` callback throws, then switches and restarts as usual") {
        val f = new Fixture
        import f._
        val other = new LoggedSignal("other", log)
        def maybeThrow(callback: String): Unit = {
          log += s"bad-$callback"
          if (callback == throwIn) throw ExpectedError(s"$callback error")
        }
        val bad = Signal.fromCustomSource[Int](
          initial = { maybeThrow("initial"); Success(-1) },
          start = (_, _, _, _) => maybeThrow("start"),
          stop = _ => maybeThrow("stop")
        )
        val page = Var("home")
        val switched = makeSwitched(page.signal) {
          case "bad" => bad
          case "other" => other.observable
          case _ => Val(100)
        }
        start("obs1", switched)
        assert(log.flush() == "obs1: 100")

        page.set("bad")
        throwIn match {
          case "initial" =>
            assert(log.flush() == "bad-initial, obs1: ERR initial error, bad-start")
          case "start" =>
            assert(log.flush() == "bad-initial, obs1: -1, bad-start, obs1: ERR start error")
          case _ =>
            assert(log.flush() == "bad-initial, obs1: -1, bad-start")
        }

        page.set("other")
        assert(log.flush() == "obs1: 0, other-start-1, bad-stop")
        if (throwIn == "stop") assertUnhandledErrors("stop error")

        other.emit(1)
        assert(log.flush() == "obs1: 1")

        kill()
        assert(log.flush() == "kill, other-stop-1")

        start("obs2", switched)
        assert(log.flush() == (if (isStream) "other-start-2" else "obs2: 1, other-start-2"))

        page.set("home")
        assert(log.flush() == "obs2: 100, other-stop-2")
      }
    }

    // -- Switches that don't finish

    // Not possible with regular signals, but users can make their own.
    it(s"$name: inner signal throws in `onWillStart`, then switches and restarts as usual") {
      val f = new Fixture
      import f._
      val home = new LoggedSignal("home", log)
      val other = new LoggedSignal("other", log)
      val bad: Signal[Int] = new WritableSignal[Int] {
        override protected val topoRank: Int = 1
        override protected def onWillStart(): Unit = throw ExpectedError("onWillStart error")
        override protected def initialValueFromParent(): Try[Int] = Success(-1)
      }
      val page = Var("home")
      val switched = makeSwitched(page.signal) {
        case "bad" => bad
        case "other" => other.observable
        case _ => home.observable
      }
      start("obs1", switched)
      assert(log.flush() == "obs1: 0, home-start-1")

      // Ideally, `obs1` would get this error, like it does if `start` throws. Instead,
      // it's unhandled, and we stay at the previous signal's value, even though it has
      // stopped.
      page.set("bad")
      withClue("[known limitation] ") {
        assert(log.flush() == "home-stop-1")
        assertUnhandledErrors("onWillStart error")
      }

      page.set("other")
      assert(log.flush() == "obs1: 0, other-start-1")

      other.emit(1)
      assert(log.flush() == "obs1: 1")

      kill()
      assert(log.flush() == "kill, other-stop-1")

      start("obs2", switched)
      assert(log.flush() == (if (isStream) "other-start-2" else "obs2: 1, other-start-2"))
    }

    // Observers made with `Observer.apply` and similar don't throw, they report the error
    it(s"$name: custom observer throws on the new signal's first value, but the new signal still starts, and the previous one stops") {
      val f = new Fixture
      import f._
      val a = new LoggedSignal("a", log)
      val b = new LoggedSignal("b", log)
      val isB = Var(false)
      val switched = makeSwitched(isB.signal)(if (_) b.observable else a.observable)
      var shouldThrow = false
      val observer = new Observer[Int] {
        override def onNext(nextValue: Int): Unit = onTry(Success(nextValue))

        override def onError(err: Throwable): Unit = throw err

        override def onTry(nextValue: Try[Int]): Unit = {
          log += s"obs: ${Log.show(nextValue)}"
          if (shouldThrow) throw ExpectedError("observer error")
        }
      }
      val sub = switched.addObserver(observer)
      assert(log.flush() == "obs: 0, a-start-1")

      shouldThrow = true
      isB.set(true)
      assert(log.flush() == "obs: 0, b-start-1, a-stop-1")
      assertUnhandledErrors(if (isStream) "ObserverError: ExpectedError: observer error" else "observer error")

      shouldThrow = false
      b.emit(1)
      assert(log.flush() == "obs: 1")

      sub.kill()
      assert(log.flush() == "b-stop-1")
    }

    // Airstream drops transactions that are nested too deep, to break infinite loops. The
    // user gets an error about that. If the dropped transaction was about to switch, that
    // must not prevent us from switching later.
    it(s"$name: the switch is dropped because of `Transaction.maxDepth`, then switches as usual") {
      val f = new Fixture
      import f._
      val a = new LoggedSignal("a", log)
      val b = new LoggedSignal("b", log)
      val c = new LoggedSignal("c", log)
      val signals = Map("a" -> a, "b" -> b, "c" -> c)
      val page = Var("a")
      val switched = makeSwitched(page.signal)(signals(_).observable)
      start("obs1", switched)
      assert(log.flush() == "obs1: 0, a-start-1")

      val depthErrors = mutable.Buffer[Throwable]()
      val onError: Throwable => Unit = err => depthErrors += err
      val prevMaxDepth = Transaction.maxDepth
      AirstreamError.registerUnhandledErrorCallback(onError)
      Transaction.maxDepth = 1
      try {
        page.set("b")
      } finally {
        Transaction.maxDepth = prevMaxDepth
        AirstreamError.unregisterUnhandledErrorCallback(onError)
      }
      assert(log.flush() == "-")
      assert(depthErrors.toList.collect { case err: TransactionDepthExceeded => err.depth } == List(1))
      assertUnhandledErrors(depthErrors.toList.map(_.getMessage): _*)

      // Ideally, this would switch to `b`. But we think that a transaction is already
      // scheduled for that, because `b` is the parent's latest signal.
      page.set("b")
      withClue("[known limitation] ") {
        assert(log.flush() == "-")
      }

      page.set("c")
      assert(log.flush() == "obs1: 0, c-start-1")

      c.emit(1)
      assert(log.flush() == "obs1: 1")

      kill()
      assert(log.flush() == "kill, c-stop-1")
      assert(!b.isRunning)
      // Ideally, `a` would have stopped when we switched to `c`. But the transaction that was
      // supposed to stop it was dropped.
      withClue("[known limitation] ") {
        assert(a.isRunning)
      }

      start("obs2", switched)
      assert(log.flush() == (if (isStream) "c-start-2" else "obs2: 1, c-start-2"))
    }
  }
}
