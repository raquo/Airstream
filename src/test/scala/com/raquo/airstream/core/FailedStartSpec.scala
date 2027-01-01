package com.raquo.airstream.core

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.custom.{CustomSignalSource, CustomSource, CustomStreamSource}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedSignal, LoggedStream, OnWillStartStream, TestableOneTimeOwner, TestableOwner}
import com.raquo.airstream.ownership.{DynamicOwner, DynamicSubscription, Owner, Subscription}

import scala.util.{Success, Try}

/** An observable adds its observers to its parents before it's started. If something
  * throws after that, it must still remove them, otherwise the parents would never stop.
  *
  * See also: [[StoppedWhileStartingSpec]], [[NeededWhileStartingSpec]]
  */
class FailedStartSpec extends UnitSpec with FailOnUnhandledErrors {

  private class Context {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)
    val s = new LoggedStream("s", log)

    /** Two levels above `a`, to check that all ancestors are cleaned up */
    val aUpdates: EventStream[Int] = a.observable
      .map { v => log += s"map: $v"; v }
      .updates

    var shouldThrow = true

    def throwIfNeeded(message: String): Unit = {
      if (shouldThrow) throw new Exception(message)
    }

    /** Throws in its `start`. [[EventStream.fromCustomSource]] can't do that. */
    def throwsOnStart(name: String): EventStream[Int] = {
      val events = log // `log` is also a method of observables
      new WritableStream[Int] {
        override protected val topoRank: Int = 1

        override protected def onWillStart(): Unit = ()

        override protected def onStart(): Unit = {
          events += s"$name-start"
          throwIfNeeded(s"$name error")
        }

        override protected def onStop(): Unit = events += s"$name-stop"
      }
    }

    /** Expects this to throw, and returns what was logged, followed by the error */
    def logFailure(code: => Any): String = {
      val result = Try(code)
      log += result.fold(err => s"THROWN ${err.getMessage}", _ => "not thrown")
      log.flush()
    }

    /** `a` still works normally, and nobody else is observing it */
    def assertOnlyObservedByTest(startIndex: Int): Unit = {
      val sub = a.observable.addObserver(log.observer("a-obs"))
      assert(log.flush() == s"a-obs: 0, a-start-$startIndex")
      a.emit(100)
      assert(log.flush() == "a-obs: 100")
      sub.kill()
      assert(log.flush() == s"a-stop-$startIndex")
    }
  }

  // -- addObserver

  it("owner is already killed, and throws") {
    val ctx = new Context
    import ctx._
    val deadOwner = new TestableOneTimeOwner(() => throw new Exception("dead owner"))
    deadOwner.killSubscriptions()

    // Nothing is started, not even `map` runs
    assert(logFailure(aUpdates.addObserver(log.observer("obs"))(deadOwner)) ==
      "THROWN dead owner"
    )
    assertOnlyObservedByTest(startIndex = 1)
  }

  it("owner is already killed, but doesn't throw") {
    val ctx = new Context
    import ctx._
    val deadOwner = new TestableOneTimeOwner(() => log += "dead owner")
    deadOwner.killSubscriptions()

    // The observer doesn't get the initial value
    val sub = a.observable.addObserver(log.observer("obs"))(deadOwner)
    assert(sub.isKilled)
    assert(log.flush() == "dead owner")
    assertOnlyObservedByTest(startIndex = 1)
  }

  it("owner is already killed: one-time events are not used up") {
    val ctx = new Context
    import ctx._
    val deadOwner = new TestableOneTimeOwner(() => throw new Exception("dead owner"))
    deadOwner.killSubscriptions()
    val stream = EventStream.fromValue(1, emitOnce = true)

    assert(logFailure(stream.addObserver(log.observer("obs1"))(deadOwner)) == "THROWN dead owner")

    stream.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: 1")
  }

  it("owner is already killed: the same observer that was added with another owner stays") {
    val ctx = new Context
    import ctx._
    val deadOwner = new TestableOneTimeOwner(() => throw new Exception("dead owner"))
    deadOwner.killSubscriptions()
    val obs = log.observer[Int]("obs")

    a.observable.addObserver(obs)
    assert(log.flush() == "obs: 0, a-start-1")

    assert(logFailure(a.observable.addObserver(obs)(deadOwner)) == "THROWN dead owner")

    a.emit(1)
    assert(log.flush() == "obs: 1")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1")
  }

  // This doesn't throw. The owner was alive when it got the subscription, so it's the
  // same as killing the owner right after `addObserver`.
  it("owner is killed while the observable is starting") {
    val ctx = new Context
    import ctx._
    val dyingOwner = new TestableOneTimeOwner(() => throw new Exception("dead owner"))
    val signal = a.observable.map { v =>
      dyingOwner.killSubscriptions()
      v
    }

    val sub = signal.addObserver(log.observer("obs"))(dyingOwner)
    assert(sub.isKilled)
    // Ideally, `a` would not start here, because nobody needs it anymore. But starting
    // and stopping it is the simplest way to clean up, see the same case in
    // `AddingObserverSpec`.
    withClue("[known limitation] ") {
      assert(log.flush() == "a-start-1, a-stop-1")
    }
    assertOnlyObservedByTest(startIndex = 2)
  }

  it("owner's `onOwned` throws") {
    val ctx = new Context
    import ctx._
    val throwingOwner = new Owner {
      override protected def onOwned(subscription: Subscription): Unit = {
        throw new Exception("onOwned error")
      }
    }

    assert(logFailure(aUpdates.addObserver(log.observer("obs"))(throwingOwner)) ==
      "THROWN onOwned error"
    )
    assertOnlyObservedByTest(startIndex = 1)
  }

  // Unlike a dead owner, this one keeps the subscription, and only kills it later
  it("owner's `onOwned` throws: the same observer that was added with another owner stays") {
    val ctx = new Context
    import ctx._
    val throwingOwner = new TestableOwner {
      override protected def onOwned(subscription: Subscription): Unit = {
        throw new Exception("onOwned error")
      }
    }
    val obs = log.observer[Int]("obs")

    a.observable.addObserver(obs)
    assert(log.flush() == "obs: 0, a-start-1")

    assert(logFailure(a.observable.addObserver(obs)(throwingOwner)) == "THROWN onOwned error")
    a.emit(1)
    assert(log.flush() == "obs: 1")

    throwingOwner.killSubscriptions()
    a.emit(2)
    assert(log.flush() == "obs: 2")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1")
  }

  // The observer is already added when it throws, so it stays until its owner is killed
  it("observer throws when it gets the initial value") {
    val ctx = new Context
    import ctx._
    // Observers made with Observer.apply and similar don't throw, they report the error
    val throwing = new Observer[Int] {
      override def onNext(nextValue: Int): Unit = onTry(Success(nextValue))

      override def onError(err: Throwable): Unit = throw err

      override def onTry(nextValue: Try[Int]): Unit = {
        throwIfNeeded("observer error")
        log += s"obs: ${Log.show(nextValue)}"
      }
    }

    assert(logFailure(a.observable.map(identity).addObserver(throwing)) ==
      "a-start-1, THROWN observer error"
    )

    shouldThrow = false
    a.emit(1)
    assert(log.flush() == "obs: 1")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1")
  }

  // -- onWillStart

  // Observables should not throw in `onWillStart`, see `notes/observables-principles.md`.
  // But if they do, e.g. in a custom subclass, `addObserver` and `addSource` throw that
  // error, and we clean up.

  it("a parent's `onWillStart` throws: other parents are stopped, and events are not duplicated later") {
    val ctx = new Context
    import ctx._
    val throwing = new OnWillStartStream[Int](throwIfNeeded("onWillStart error"))
    val merged = EventStream.merge(s.observable, aUpdates, throwing)

    // Other parents are started too, because we always finish starting before we stop
    assert(logFailure(merged.addObserver(log.observer("obs1"))) ==
      "map: 0, s-start-1, a-start-1, s-stop-1, a-stop-1, THROWN onWillStart error"
    )
    assert(owner._testSubscriptions.isEmpty)
    assertOnlyObservedByTest(startIndex = 2)

    shouldThrow = false
    merged.addObserver(log.observer("obs2"))
    // `updates` emits 100, because `a` has changed since `updates` was stopped
    assert(log.flush() == "map: 100, s-start-2, a-start-3, obs2: 100")

    s.emit(1)
    assert(log.flush() == "obs2: 1")

    owner.killSubscriptions()
    assert(log.flush() == "s-stop-2, a-stop-3")
  }

  it("owner is killed while the observable is starting, and then `onWillStart` throws") {
    val ctx = new Context
    import ctx._
    val throwing = new OnWillStartStream[Int]({
      owner.killSubscriptions()
      throw new Exception("onWillStart error")
    })

    // The subscription is already killed, so we must not try to kill it again. That would
    // be reported as an unhandled error.
    assert(logFailure(EventStream.merge(s.observable, throwing).addObserver(log.observer("obs"))) ==
      "s-start-1, s-stop-1, THROWN onWillStart error"
    )
    assert(owner._testSubscriptions.isEmpty)
  }

  // Here, the failed observable is started by another observable, not by `addObserver`
  it("a new source's `onWillStart` throws while the bus is running: its other parents are stopped") {
    val ctx = new Context
    import ctx._
    val throwing = new OnWillStartStream[Int](throw new Exception("onWillStart error"))
    val bus = new EventBus[Int]
    bus.events.addObserver(log.observer("obs"))

    assert(logFailure(bus.writer.addSource(EventStream.merge(s.observable, throwing))) ==
      "s-start-1, s-stop-1, THROWN onWillStart error"
    )
    assert(BaseObservable.numObservers(s.observable) == 0)
  }

  // Nobody observes `merged` when it's done starting, so nobody can get the `t` error
  it("a parent's `onStart` throws, and another parent's `onWillStart` too: the former is reported") {
    val ctx = new Context
    import ctx._
    val throwing = new OnWillStartStream[Int](throw new Exception("onWillStart error"))
    val merged = EventStream.merge(throwsOnStart("t"), throwing)

    assert(logFailure(merged.addObserver(log.observer("obs"))) ==
      "t-start, t-stop, THROWN onWillStart error"
    )
    assertUnhandledErrors("t error")
    assert(owner._testSubscriptions.isEmpty)
  }

  it("`onWillStart` throws: the observable can start again") {
    val ctx = new Context
    import ctx._
    val events = log // `log` is also a method of observables
    val stream = new WritableStream[Int] {
      override protected val topoRank: Int = 1

      override protected def onWillStart(): Unit = {
        events += "will-start"
        throwIfNeeded("onWillStart error")
      }

      override protected def onStart(): Unit = events += "start"

      override protected def onStop(): Unit = events += "stop"
    }
    val child = stream.map(identity)

    // We always finish starting before we stop
    assert(logFailure(child.addObserver(log.observer("obs1"))) ==
      "will-start, start, stop, THROWN onWillStart error"
    )

    shouldThrow = false
    child.addObserver(log.observer("obs2"))
    assert(log.flush() == "will-start, start")

    owner.killSubscriptions()
    assert(log.flush() == "stop")
  }

  // -- Custom source's `shouldStart`

  // It's called in `onWillStart`, but custom sources emit its errors in `onStart`

  it("a parent's `shouldStart` throws: emits the error, other parents keep running") {
    val ctx = new Context
    import ctx._
    val throwing = EventStream.fromCustomSource[Int](
      shouldStart = ix => { log += s"shouldStart-$ix"; throwIfNeeded("shouldStart error"); true },
      start = (_, _, _, _) => log += "throwing-start",
      stop = _ => log += "throwing-stop"
    )
    val merged = EventStream.merge(throwing, s.observable)

    val sub1 = merged.addObserver(log.observer("obs1"))
    assert(log.flush() == "shouldStart-1, s-start-1, obs1: ERR shouldStart error")

    s.emit(1)
    assert(log.flush() == "obs1: 1")

    // `start` wasn't called, so neither is `stop`
    sub1.kill()
    assert(log.flush() == "s-stop-1")

    // The old error is not emitted again
    shouldThrow = false
    val sub2 = merged.addObserver(log.observer("obs2"))
    assert(log.flush() == "shouldStart-2, throwing-start, s-start-2")

    sub2.kill()
    assert(log.flush() == "throwing-stop, s-stop-2")

    shouldThrow = true
    val sub3 = merged.addObserver(log.observer("obs3"))
    assert(log.flush() == "shouldStart-3, s-start-3, obs3: ERR shouldStart error")

    sub3.kill()
    assert(log.flush() == "s-stop-3")
  }

  it("owner is killed while the observable is starting, and then `shouldStart` throws") {
    val ctx = new Context
    import ctx._
    val throwing = EventStream.fromCustomSource[Int](
      shouldStart = _ => { owner.killSubscriptions(); throw new Exception("shouldStart error") },
      start = (_, _, _, _) => log += "throwing-start",
      stop = _ => log += "throwing-stop"
    )

    val sub = EventStream.merge(s.observable, throwing).addObserver(log.observer("obs"))
    assert(sub.isKilled)
    assert(log.flush() == "s-start-1, s-stop-1")
    // There's nobody to emit it to
    assertUnhandledErrors("shouldStart error")
    assert(owner._testSubscriptions.isEmpty)
  }

  it("a new source's `shouldStart` throws while the bus is running: emits the error") {
    val ctx = new Context
    import ctx._
    val throwing = EventStream.fromCustomSource[Int](
      shouldStart = _ => throw new Exception("shouldStart error"),
      start = (_, _, _, _) => log += "throwing-start",
      stop = _ => log += "throwing-stop"
    )
    val bus = new EventBus[Int]
    bus.events.addObserver(log.observer("obs"))

    bus.writer.addSource(EventStream.merge(s.observable, throwing))
    assert(log.flush() == "s-start-1, obs: ERR shouldStart error")

    s.emit(1)
    assert(log.flush() == "obs: 1")

    owner.killSubscriptions()
    assert(log.flush() == "s-stop-1")
  }

  it("a parent's `onStart` throws, and another parent's `shouldStart` too: emits both errors") {
    val ctx = new Context
    import ctx._
    val throwing = EventStream.fromCustomSource[Int](
      shouldStart = _ => throw new Exception("shouldStart error"),
      start = (_, _, _, _) => log += "throwing-start",
      stop = _ => log += "throwing-stop"
    )

    EventStream.merge(throwsOnStart("t"), throwing).addObserver(log.observer("obs"))
    assert(log.flush() == "t-start, obs: ERR t error, obs: ERR shouldStart error")

    owner.killSubscriptions()
    assert(log.flush() == "t-stop")
  }

  // Unlike with `flatMapSwitch`, nothing between `parent` and `flattenSwitch` can catch an
  // error here. So if the inner stream threw it, it would interrupt `parent`.
  it("flattenSwitch: inner stream's `shouldStart` throws: emits the error, and can still switch and stop") {
    val ctx = new Context
    import ctx._
    val throwing = EventStream.fromCustomSource[Int](
      shouldStart = ix => { log += s"shouldStart-$ix"; throw new Exception("shouldStart error") },
      start = (_, _, _, _) => log += "throwing-start",
      stop = _ => log += "throwing-stop"
    )
    var emitStream: EventStream[Int] => Unit = _ => ()
    val parent = EventStream.fromCustomSource[EventStream[Int]](
      start = (fireValue, _, _, _) => { log += "parent-start"; emitStream = fireValue },
      stop = _ => log += "parent-stop"
    )

    val sub = parent.flattenSwitch.addObserver(log.observer("obs"))
    emitStream(throwing)
    assert(log.flush() == "parent-start, shouldStart-1, obs: ERR shouldStart error")

    emitStream(s.observable)
    assert(log.flush() == "s-start-1")

    s.emit(1)
    assert(log.flush() == "obs: 1")

    emitStream(throwing)
    assert(log.flush() == "shouldStart-2, s-stop-1, obs: ERR shouldStart error")

    // Must not call `shouldStart` again
    sub.kill()
    assert(log.flush() == "parent-stop")
  }

  // Unlike when `shouldStart` throws, `onStop` is called, because `onWillStart` could have
  // done something before it threw, and `onStop` needs to clean that up.
  for {
    isSignal <- List(false, true)
    hasWhen <- List(false, true)
  } {
    it(s"a custom source's own `onWillStart` throws: emits the error, skips `onStart`, calls `onStop` (isSignal = $isSignal, hasWhen = $hasWhen)") {
      val ctx = new Context
      import ctx._
      val baseConfig = CustomSource.Config(
        onWillStart = () => { log += "will-start"; throwIfNeeded("onWillStart error") },
        onStart = () => log += "start",
        onStop = () => log += "stop"
      )
      val config = if (hasWhen) baseConfig.when(() => true) else baseConfig
      val source: Observable[Int] = if (isSignal) {
        new CustomSignalSource[Int](Success(0), (_, _, _, _) => config)
      } else {
        new CustomStreamSource[Int]((_, _, _, _) => config)
      }

      val sub1 = source.addObserver(log.observer("obs1"))
      assert(log.flush() ==
        (if (isSignal) "will-start, obs1: 0, obs1: ERR onWillStart error" else "will-start, obs1: ERR onWillStart error")
      )

      sub1.kill()
      assert(log.flush() == "stop")

      // The signal remembers the error as its value, but the source doesn't emit it again
      shouldThrow = false
      val sub2 = source.addObserver(log.observer("obs2"))
      assert(log.flush() ==
        (if (isSignal) "will-start, obs2: ERR onWillStart error, start" else "will-start, start")
      )

      sub2.kill()
      assert(log.flush() == "stop")
    }
  }

  // -- initial

  it("a parent's `initial` throws: emits the error, same as if `initial` was a `Failure`") {
    val ctx = new Context
    import ctx._
    var setThrowing: Try[Int] => Unit = _ => ()
    val throwing = Signal.fromCustomSource[Int](
      initial = { log += "initial"; throw new Exception("initial error") },
      start = (setCurrentValue, _, _, _) => {
        log += "throwing-start"
        setThrowing = setCurrentValue
      },
      stop = _ => log += "throwing-stop"
    )
    val combined = a.observable.combineWithFn(throwing)(_ + _)

    combined.addObserver(log.observer("obs1"))
    assert(log.flush() ==
      "initial, obs1: ERR CombinedError: Exception: initial error, a-start-1, throwing-start"
    )

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1, throwing-stop")
    assertOnlyObservedByTest(startIndex = 2)

    // `initial` is not evaluated again
    combined.addObserver(log.observer("obs2"))
    assert(log.flush() ==
      "obs2: ERR CombinedError: Exception: initial error, a-start-3, throwing-start"
    )

    setThrowing(Success(5))
    assert(log.flush() == "obs2: 105")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-3, throwing-stop")
  }

  List[(String, (Context, () => Int) => Signal[Int])](
    "startWith" -> ((c, initial) => c.s.observable.startWith(initial())),
    "startWithTry" -> ((c, initial) => c.s.observable.startWithTry(Success(initial()))),
    "startWith with cacheInitialValue" -> ((c, initial) =>
      c.s.observable.startWith(initial(), cacheInitialValue = true)
    ),
    "composeAll" -> ((c, initial) =>
      c.a.observable.composeAll(_ => c.s.observable, initialOperator = _ => Success(initial()))
    )
  ).foreach { case (name, makeSignal) =>
    it(s"$name: initial value throws, emits the error once, and works as usual after that") {
      val ctx = new Context
      import ctx._
      val signal = makeSignal(ctx, () => {
        log += "initial"
        throw new Exception("initial error")
      })

      signal.map(identity).addObserver(log.observer("obs"))
      assert(log.flush() == "initial, obs: ERR initial error, s-start-1")

      s.emit(1)
      assert(log.flush() == "obs: 1")

      owner.killSubscriptions()
      assert(log.flush() == "s-stop-1")
    }
  }

  it("startWith: initial value throws when it's evaluated again on restart, emits the error") {
    val ctx = new Context
    import ctx._
    shouldThrow = false
    val signal = s.observable.startWith { throwIfNeeded("initial error"); 1 }

    signal.addObserver(log.observer("obs1")).kill()
    assert(log.flush() == "obs1: 1, s-start-1, s-stop-1")

    shouldThrow = true
    signal.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: ERR initial error, s-start-2")

    s.emit(2)
    assert(log.flush() == "obs2: 2")

    owner.killSubscriptions()
    assert(log.flush() == "s-stop-2")
  }

  // -- onStart

  /** The first parent throws in its `onStart`, but `a` is still started. */
  private def testThrowingOnStart(
    name: String
  )(
    makeObservable: Context => Observable[Int]
  )(
    onStart: String,
    onEmit: String,
    onStop: String
  ): Unit = {
    it(s"a parent's `onStart` throws: $name gets the error, and stops normally") {
      val ctx = new Context
      import ctx._

      makeObservable(ctx).addObserver(log.observer("obs"))
      assert(log.flush() == onStart)

      a.emit(1)
      assert(log.flush() == onEmit)

      owner.killSubscriptions()
      assert(log.flush() == onStop)
      assert(BaseObservable.numObservers(a.observable) == 0)
    }
  }

  testThrowingOnStart("merge")(c =>
    EventStream.merge(c.throwsOnStart("t"), c.aUpdates)
  )(
    onStart = "map: 0, t-start, a-start-1, obs: ERR t error",
    onEmit = "map: 1, obs: 1",
    onStop = "t-stop, a-stop-1"
  )

  // `t` is still in a failed state when `a` emits
  testThrowingOnStart("combineWith on signals")(c =>
    c.throwsOnStart("t").startWith(10).combineWithFn(c.aUpdates.startWith(0))(_ + _)
  )(
    onStart = "map: 0, obs: 10, t-start, a-start-1, obs: ERR CombinedError: Exception: t error",
    onEmit = "map: 1, obs: ERR CombinedError: Exception: t error",
    onStop = "t-stop, a-stop-1"
  )

  // As with any other error, `flatMapSwitch` stops observing its current observable when
  // its parent emits an error, and `flatMapMerge` doesn't.

  testThrowingOnStart("flatMapSwitch from a signal into a stream")(c =>
    c.throwsOnStart("t").startWith(10).flatMapSwitch(_ => c.aUpdates)
  )(
    onStart = "map: 0, t-start, a-start-1, a-stop-1, obs: ERR t error",
    onEmit = "-",
    onStop = "t-stop"
  )

  testThrowingOnStart("flatMapSwitch from a signal into a signal")(c =>
    c.throwsOnStart("t").startWith(10).flatMapSwitch(_ => c.aUpdates.startWith(0))
  )(
    onStart = "map: 0, obs: 0, t-start, a-start-1, obs: ERR t error, a-stop-1",
    onEmit = "-",
    onStop = "t-stop"
  )

  testThrowingOnStart("flatMapMerge")(c =>
    c.throwsOnStart("t").startWith(10).flatMapMerge(_ => c.aUpdates)
  )(
    onStart = "map: 0, t-start, a-start-1, obs: ERR t error",
    onEmit = "map: 1, obs: 1",
    onStop = "a-stop-1, t-stop"
  )

  testThrowingOnStart("EventBus") { c =>
    val bus = new EventBus[Int]
    val sourceOwner = new TestableOwner
    bus.writer.addSource(c.throwsOnStart("t"))(sourceOwner)
    bus.writer.addSource(c.aUpdates)(sourceOwner)
    bus.events
  }(
    onStart = "map: 0, t-start, a-start-1, obs: ERR t error",
    onEmit = "map: 1, obs: 1",
    onStop = "t-stop, a-stop-1"
  )

  it("a new source's `onStart` throws while the bus is running: the bus emits the error") {
    val ctx = new Context
    import ctx._
    val bus = new EventBus[Int]
    bus.events.addObserver(log.observer("obs"))

    val sourceSub = bus.writer.addSource(throwsOnStart("t"))
    assert(log.flush() == "t-start, obs: ERR t error")

    sourceSub.kill()
    assert(log.flush() == "t-stop")
  }

  // Only a restart can throw here. When it's started for the first time, the stream
  // doesn't have an inner signal yet.
  it("a parent's `onStart` throws on restart: stream.flatMapSwitch into a signal gets the error, and can switch again") {
    val ctx = new Context
    import ctx._
    shouldThrow = false
    val bus = new EventBus[Int]
    val switched = EventStream.merge(throwsOnStart("t"), bus.events).flatMapSwitch(_ => a.observable)
    switched.addObserver(log.observer("obs1"))
    bus.emit(1)
    assert(log.flush() == "t-start, obs1: 0, a-start-1")
    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1, t-stop")

    shouldThrow = true
    switched.addObserver(log.observer("obs2"))
    assert(log.flush() == "t-start, a-start-2, obs2: ERR t error, a-stop-2")

    bus.emit(2)
    assert(log.flush() == "obs2: 0, a-start-3")

    a.emit(1)
    assert(log.flush() == "obs2: 1")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-3, t-stop")
  }

  it("a parent's `onStart` throws on restart: split signal's child signals still work") {
    val ctx = new Context
    import ctx._
    shouldThrow = false
    val bus = new EventBus[List[Int]]
    val source = EventStream.merge(throwsOnStart("t").map(List(_)), bus.events).startWith(List(1, 2))
    var children = List[Signal[Int]]()
    val split = source.splitSeq(identity) { child =>
      children = children :+ child
      child.key
    }
    split.addObserver(log.observer("obs1"))
    owner.killSubscriptions()
    assert(log.flush() == "obs1: List(1, 2), t-start, t-stop")

    shouldThrow = true
    split.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: List(1, 2), t-start, obs2: ERR t error")

    bus.emit(List(2))
    assert(log.flush() == "obs2: List(2)")

    owner.killSubscriptions()
    assert(log.flush() == "t-stop")
    assert(children.map(BaseObservable.numObservers(_)) == List(0, 0))
  }

  it("several parents throw in `onStart`: each error is emitted") {
    val ctx = new Context
    import ctx._
    val merged = EventStream.merge(throwsOnStart("t1"), throwsOnStart("t2"), aUpdates)

    merged.addObserver(log.observer("obs"))
    assert(log.flush() == "map: 0, t1-start, t2-start, a-start-1, obs: ERR t1 error, obs: ERR t2 error")

    a.emit(1)
    assert(log.flush() == "map: 1, obs: 1")

    owner.killSubscriptions()
    assert(log.flush() == "t1-stop, t2-stop, a-stop-1")
  }

  // Same order as if `onStart` caught the error, and emitted it
  it("`onStart` emits events, then throws: the error comes after them, and before later parents' events") {
    val ctx = new Context
    import ctx._
    val events = log
    val throwing = new WritableStream[Int] {
      override protected val topoRank: Int = 1

      override protected def onWillStart(): Unit = ()

      override protected def onStart(): Unit = {
        Transaction(fireValue(2, _))
        Transaction(fireValue(3, _))
        throw new Exception("onStart error")
      }

      override protected def onStop(): Unit = events += "stop"
    }
    val merged = EventStream.merge(EventStream.fromValue(1), throwing, EventStream.fromValue(4))

    merged.addObserver(log.observer("obs"))
    assert(log.flush() == "obs: 1, obs: 2, obs: 3, obs: ERR onStart error, obs: 4")

    owner.killSubscriptions()
    assert(log.flush() == "stop")
  }

  // Same as for any other event that a stream emits when it starts. The source isn't
  // started again until all of its observers are gone, so `obs3` doesn't find out that it
  // has failed.
  it("`onStart` throws: a stream's observers get the error if they were added in the same `shared` block") {
    val ctx = new Context
    import ctx._
    val throwing = throwsOnStart("t")

    Transaction.onStart.shared {
      throwing.addObserver(log.observer("obs1"))
      throwing.addObserver(log.observer("obs2"))
    }
    assert(log.flush() == "t-start, obs1: ERR t error, obs2: ERR t error")

    throwing.addObserver(log.observer("obs3"))
    assert(log.flush() == "-")

    owner.killSubscriptions()
    assert(log.flush() == "t-stop")

    throwing.addObserver(log.observer("obs4"))
    assert(log.flush() == "t-start, obs4: ERR t error")

    owner.killSubscriptions()
    assert(log.flush() == "t-stop")
  }

  // -- Stopped or restarted before the error is emitted

  it("`onStart` throws, but the stream is stopped before it emits the error: reported") {
    val ctx = new Context
    import ctx._
    Transaction.onStart.shared {
      throwsOnStart("t").addObserver(log.observer("obs")).kill()
    }
    assert(log.flush() == "t-start, t-stop")
    assertUnhandledErrors("t error")
  }

  it("`onStart` throws, but the stream is restarted before it emits the error: only gets the new error") {
    val ctx = new Context
    import ctx._
    val stream = throwsOnStart("t")

    Transaction.onStart.shared {
      stream.addObserver(log.observer("obs1")).kill()
      stream.addObserver(log.observer("obs2"))
    }
    assert(log.flush() == "t-start, t-stop, t-start, obs2: ERR t error")
    assertUnhandledErrors("t error")

    owner.killSubscriptions()
    assert(log.flush() == "t-stop")
  }

  // Otherwise, a working signal would be stuck with the old error as its current value
  List(
    "custom signal" -> ((c: Context) =>
      Signal.fromCustomSource[Int](
        initial = Success(1),
        start = (_, _, _, _) => { c.log += "t-start"; c.throwIfNeeded("t error") },
        stop = _ => c.log += "t-stop"
      )
    ),
    "startWith" -> ((c: Context) => c.throwsOnStart("t").startWith(1))
  ).foreach { case (name, makeSignal) =>
    it(s"$name: `start` throws, but it's restarted successfully before it emits the error: keeps its value") {
      val ctx = new Context
      import ctx._
      val signal = makeSignal(ctx)

      Transaction.onStart.shared {
        signal.addObserver(log.observer("obs1")).kill()
        shouldThrow = false
        signal.addObserver(log.observer("obs2"))
      }
      assert(log.flush() == "obs1: 1, t-start, t-stop, obs2: 1, t-start")
      assertUnhandledErrors("t error")

      signal.addObserver(log.observer("obs3"))
      assert(log.flush() == "obs3: 1")

      owner.killSubscriptions()
      assert(log.flush() == "t-stop")
    }
  }

  // -- DynamicSubscription

  // If `addObserver` threw, DynamicSubscription would not get the subscription to kill
  it("`onStart` throws in a DynamicSubscription: killing it removes the observer") {
    val ctx = new Context
    import ctx._
    val dynamicOwner = new DynamicOwner(() => throw new Exception("dead owner"))
    val merged = EventStream.merge(throwsOnStart("t"), s.observable)
    val sub = DynamicSubscription.subscribeObserver(dynamicOwner, merged, log.observer[Int]("obs"))

    dynamicOwner.activate()
    assert(log.flush() == "t-start, s-start-1, obs: ERR t error")

    s.emit(1)
    assert(log.flush() == "obs: 1")

    sub.kill()
    assert(log.flush() == "t-stop, s-stop-1")
  }
}
