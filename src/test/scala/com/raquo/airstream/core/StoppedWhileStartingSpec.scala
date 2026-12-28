package com.raquo.airstream.core

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedSignal, LoggedStream, TestableOwner}

/** A source's `start` callback can remove the last observer of the observable that's
  * being started. That observable should then finish starting, and stop right after that.
  *
  * All tests check the exact sequence of starts, stops and events.
  */
class StoppedWhileStartingSpec extends UnitSpec with FailOnUnhandledErrors {

  private class Sources {
    val owner: TestableOwner = new TestableOwner
    val log = new Log
    val signalA = new LoggedSignal("a", log)
    val signalB = new LoggedSignal("b", log)
    val streamA = new LoggedStream("a", log)
    val streamB = new LoggedStream("b", log)

    /** The first time that `a` is started, call this in the middle of its `start` */
    def onFirstStartOfA(callback: => Unit): Unit = {
      List(signalA, streamA).foreach(_.onStart = { startIndex =>
        if (startIndex == 1) {
          callback
          log += "a-start-1-done"
        }
      })
    }
  }

  /** `a`'s `start` callback removes the only observer, then we observe it again.
    *
    * @param onStopped events when it's stopped while starting
    * @param onRestart events when it's started again
    * @param onEmit    events when `a` emits 1, and then `b` emits 2
    * @param onStop    events when the new observer is removed
    */
  private def test(
    makeObservable: Sources => Observable[Int]
  )(
    onStopped: String,
    onRestart: String,
    onEmit: (String, String),
    onStop: String
  ): Unit = {
    val sources = new Sources
    import sources._
    onFirstStartOfA(owner.killSubscriptions())
    val observable = makeObservable(sources)

    observable.addObserver(log.observer("obs1"))(owner)
    assert(log.flush() == onStopped)

    observable.addObserver(log.observer("obs2"))(owner)
    assert(log.flush() == onRestart)

    signalA.emit(1)
    streamA.emit(1)
    assert(log.flush() == onEmit._1)

    signalB.emit(2)
    streamB.emit(2)
    assert(log.flush() == onEmit._2)

    owner.killSubscriptions()
    assert(log.flush() == onStop)
  }

  it("source: `stop` is called after `start` is done") {
    test(_.streamA.observable)(
      onStopped = "a-start-1, a-start-1-done, a-stop-1",
      onRestart = "a-start-2",
      onEmit = ("obs2: 1", "-"),
      onStop = "a-stop-2"
    )
  }

  it("map") {
    test(_.signalA.observable.map(_ * 10))(
      onStopped = "obs1: 0, a-start-1, a-start-1-done, a-stop-1",
      onRestart = "obs2: 0, a-start-2",
      onEmit = ("obs2: 10", "-"),
      onStop = "a-stop-2"
    )
  }

  it("combined signals: other parents are stopped") {
    test(s => s.signalA.observable.combineWithFn(s.signalB.observable)(_ + _))(
      onStopped = "obs1: 0, a-start-1, a-start-1-done, b-start-1, a-stop-1, b-stop-1",
      onRestart = "obs2: 0, a-start-2, b-start-2",
      onEmit = ("obs2: 1", "obs2: 3"),
      onStop = "a-stop-2, b-stop-2"
    )
  }

  it("combined streams: other parents are stopped") {
    test(s => s.streamA.observable.combineWithFn(s.streamB.observable)(_ + _))(
      onStopped = "a-start-1, a-start-1-done, b-start-1, a-stop-1, b-stop-1",
      onRestart = "a-start-2, b-start-2",
      onEmit = ("-", "obs2: 3"),
      onStop = "a-stop-2, b-stop-2"
    )
  }

  it("withCurrentValueOf: other parents are stopped") {
    test(s => s.signalA.observable.withCurrentValueOf(s.signalB.observable).mapN(_ + _))(
      onStopped = "obs1: 0, a-start-1, a-start-1-done, b-start-1, a-stop-1, b-stop-1",
      onRestart = "obs2: 0, a-start-2, b-start-2",
      onEmit = ("obs2: 1", "-"),
      onStop = "a-stop-2, b-stop-2"
    )
  }

  it("merge: other parents are stopped, and events are not duplicated after a restart") {
    test(s => s.streamA.observable.mergeWith(s.streamB.observable))(
      onStopped = "a-start-1, a-start-1-done, b-start-1, a-stop-1, b-stop-1",
      onRestart = "a-start-2, b-start-2",
      onEmit = ("obs2: 1", "obs2: 2"),
      onStop = "a-stop-2, b-stop-2"
    )
  }

  it("flatMapSwitch into a signal: inner signal is stopped, and events are not duplicated after a restart") {
    test(s => s.signalA.observable.flatMapSwitch(_ => s.signalB.observable))(
      onStopped = "obs1: 0, a-start-1, a-start-1-done, b-start-1, b-stop-1, a-stop-1",
      onRestart = "obs2: 0, a-start-2, b-start-2",
      onEmit = ("-", "obs2: 2"),
      onStop = "b-stop-2, a-stop-2"
    )
  }

  it("flatMapSwitch into a stream: inner stream is stopped, and events are not duplicated after a restart") {
    test(s => s.signalA.observable.flatMapSwitch(_ => s.streamB.observable))(
      onStopped = "a-start-1, a-start-1-done, b-start-1, b-stop-1, a-stop-1",
      onRestart = "a-start-2, b-start-2",
      onEmit = ("-", "obs2: 2"),
      onStop = "b-stop-2, a-stop-2"
    )
  }

  it("flatMapMerge into a stream: inner stream is stopped, and events are not duplicated after a restart") {
    test(s => s.signalA.observable.flatMapMerge(_ => s.streamB.observable))(
      onStopped = "a-start-1, a-start-1-done, b-start-1, b-stop-1, a-stop-1",
      onRestart = "a-start-2, b-start-2",
      onEmit = ("-", "obs2: 2"),
      onStop = "b-stop-2, a-stop-2"
    )
  }

  // This one only has an inner signal once its parent has emitted, so we stop it when
  // it's restarted, not when it's started for the first time.
  it("stream.flatMapSwitch into a signal: inner signal is stopped, and events are not duplicated after a restart") {
    val sources = new Sources
    import sources._
    streamA.onStart = { startIndex =>
      if (startIndex == 2) {
        owner.killSubscriptions()
        log += "a-start-2-done"
      }
    }
    val switched = streamA.observable.flatMapSwitch(_ => signalB.observable)

    switched.addObserver(log.observer("obs1"))(owner)
    streamA.emit(1)
    assert(log.flush() == "a-start-1, obs1: 0, b-start-1")
    owner.killSubscriptions()
    assert(log.flush() == "b-stop-1, a-stop-1")

    switched.addObserver(log.observer("obs2"))(owner)
    assert(log.flush() == "a-start-2, a-start-2-done, b-start-2, b-stop-2, a-stop-2")

    switched.addObserver(log.observer("obs3"))(owner)
    assert(log.flush() == "a-start-3, b-start-3")

    signalB.emit(2)
    assert(log.flush() == "obs3: 2")

    owner.killSubscriptions()
    assert(log.flush() == "b-stop-3, a-stop-3")
  }

  it("`start` replaces the last observer: observable keeps running") {
    val sources = new Sources
    import sources._
    val combined = signalA.observable.combineWithFn(signalB.observable)(_ + _)
    onFirstStartOfA {
      owner.killSubscriptions()
      combined.addObserver(log.observer("obs2"))(owner)
    }

    combined.addObserver(log.observer("obs1"))(owner)
    assert(log.flush() == "obs1: 0, a-start-1, obs2: 0, a-start-1-done, b-start-1")

    signalA.emit(1)
    assert(log.flush() == "obs2: 1")

    signalB.emit(2)
    assert(log.flush() == "obs2: 3")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1, b-stop-1")
  }

  it("`onStart` removes the last observer and throws: observable stops, and can start again") {
    val owner = new TestableOwner
    val events = new Log
    var shouldThrow = true
    val stream = new WritableStream[Int] {
      override protected val topoRank: Int = 1

      override protected def onWillStart(): Unit = ()

      override protected def onStart(): Unit = {
        events += "start"
        if (shouldThrow) {
          owner.killSubscriptions()
          throw new Exception("onStart error")
        }
      }

      override protected def onStop(): Unit = events += "stop"
    }

    // Nobody is left to get the error
    stream.addObserver(Observer.empty)(owner)
    assert(events.flush() == "start, stop")
    assertUnhandledErrors("onStart error")

    shouldThrow = false
    stream.addObserver(Observer.empty)(owner)
    assert(events.flush() == "start")

    owner.killSubscriptions()
    assert(events.flush() == "stop")
  }
}
