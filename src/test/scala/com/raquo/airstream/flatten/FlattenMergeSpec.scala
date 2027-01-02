package com.raquo.airstream.flatten

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{BaseObservable, EventStream, Observer, Signal}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{Calculation, Effect, Log, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.{ManualOwner, Owner, Subscription}
import com.raquo.airstream.state.{Val, Var}

import scala.collection.mutable

/** Tests for `flattenMerge` / `flatMapMerge`, i.e. `ConcurrentStream`.
  *
  * See also the "Flattening Observables" section of the README for the intended semantics.
  */
class FlattenMergeSpec extends UnitSpec {

  it("ConcurrentEventStream (input=stream)") {
    implicit val owner: Owner = new TestableOwner

    val calculations = mutable.Buffer[Calculation[Int]]()

    val bus1 = new EventBus[Int]
    val bus2 = new EventBus[Int]
    val bus3 = new EventBus[Int]

    val stream1 = bus1.events.map(Calculation.log("stream1", calculations))
    val stream2 = bus2.events.map(Calculation.log("stream2", calculations))
    val stream3 = bus3.events.map(Calculation.log("stream3", calculations))

    val mergeBus = new EventBus[EventStream[Int]]

    val mergeStream = mergeBus.events.flattenMerge.map(Calculation.log("merge", calculations))

    val sub1 = mergeStream.addObserver(Observer.empty)

    calculations shouldBe mutable.Buffer()

    // --

    bus1.writer.onNext(0)
    calculations shouldBe mutable.Buffer()

    // --

    mergeBus.writer.onNext(stream1)
    calculations shouldBe mutable.Buffer()

    // --

    bus1.writer.onNext(1)
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 1),
      Calculation("merge", 1)
    )
    calculations.clear()

    // --

    bus1.writer.onNext(2)
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 2),
      Calculation("merge", 2)
    )
    calculations.clear()

    // --

    mergeBus.writer.onNext(stream2)
    mergeBus.writer.onNext(stream3)
    bus1.writer.onNext(3)
    bus2.writer.onNext(10)
    bus3.writer.onNext(100)
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 3),
      Calculation("merge", 3),
      Calculation("stream2", 10),
      Calculation("merge", 10),
      Calculation("stream3", 100),
      Calculation("merge", 100)
    )
    calculations.clear()

    // --

    bus2.writer.onNext(20)
    calculations shouldBe mutable.Buffer(
      Calculation("stream2", 20),
      Calculation("merge", 20)
    )
    calculations.clear()

    // --

    sub1.kill()
    bus1.writer.onNext(4)
    calculations shouldBe mutable.Buffer()

    // --

    // We don't reset list of streams anymore

    mergeStream.addObserver(Observer.empty)
    bus1.writer.onNext(5)
    bus2.writer.onNext(30)
    bus3.writer.onNext(200)
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 5),
      Calculation("merge", 5),
      Calculation("stream2", 30),
      Calculation("merge", 30),
      Calculation("stream3", 200),
      Calculation("merge", 200)
    )

    calculations.clear()

    // --

    mergeBus.writer.onNext(stream1)
    bus1.writer.onNext(6)
    bus1.writer.onNext(7)
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 6),
      Calculation("merge", 6),
      Calculation("stream1", 7),
      Calculation("merge", 7)
    )
    calculations.clear()
  }

  it("ConcurrentStream (input=signal)") {
    implicit val owner: Owner = new TestableOwner

    val calculations = mutable.Buffer[Calculation[Int]]()

    val bus1 = new EventBus[Int]
    val bus2 = new EventBus[Int]
    val bus3 = new EventBus[Int]

    val stream1 = bus1.events.map(Calculation.log("stream1", calculations))
    val stream2 = bus2.events.map(Calculation.log("stream2", calculations))
    val stream3 = bus3.events.map(Calculation.log("stream3", calculations))

    val streamVar = Var[EventStream[Int]](stream1)

    val mergeSignal = streamVar
      .signal
      .distinct
      .flattenMerge
      .map(Calculation.log("merge", calculations))

    val sub1 = mergeSignal.addObserver(Observer.empty)

    calculations shouldBe mutable.Buffer()

    // --

    bus1.writer.onNext(0) // writing to initial stream
    bus2.writer.onNext(-1) // writing to unrelated stream
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 0),
      Calculation("merge", 0)
    )
    calculations.clear()

    // --

    streamVar.writer.onNext(stream1)
    calculations shouldBe mutable.Buffer()

    // --

    bus1.writer.onNext(1)
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 1),
      Calculation("merge", 1)
    )
    calculations.clear()

    // --

    bus1.writer.onNext(2)
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 2),
      Calculation("merge", 2)
    )
    calculations.clear()

    // --

    streamVar.writer.onNext(stream2)
    streamVar.writer.onNext(stream3)
    bus1.writer.onNext(3)
    bus2.writer.onNext(10)
    bus3.writer.onNext(100)
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 3),
      Calculation("merge", 3),
      Calculation("stream2", 10),
      Calculation("merge", 10),
      Calculation("stream3", 100),
      Calculation("merge", 100)
    )
    calculations.clear()

    // --

    bus2.writer.onNext(20)
    calculations shouldBe mutable.Buffer(
      Calculation("stream2", 20),
      Calculation("merge", 20)
    )
    calculations.clear()

    // --

    sub1.kill()
    bus1.writer.onNext(4)
    calculations shouldBe mutable.Buffer()

    // --

    // We don't reset the list of streams on stop anymore

    mergeSignal.addObserver(Observer.empty)
    bus1.writer.onNext(5)
    bus2.writer.onNext(30)
    bus3.writer.onNext(200) // `stream3` is current value of mergeSignal
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 5),
      Calculation("merge", 5),
      Calculation("stream2", 30),
      Calculation("merge", 30),
      Calculation("stream3", 200),
      Calculation("merge", 200)
    )
    calculations.clear()

    // --

    streamVar.writer.onNext(stream1) // Adding this stream a second time – there is no deduplication, that's why we see duplicate output events
    bus1.writer.onNext(6)
    bus1.writer.onNext(7)
    calculations shouldBe mutable.Buffer(
      Calculation("stream1", 6),
      Calculation("merge", 6),
      Calculation("stream1", 7),
      Calculation("merge", 7)
    )
    calculations.clear()
  }

  // https://github.com/raquo/Airstream/pull/158
  it("flattenMerge starts the initial inner stream that emits on start") {
    // Regression test: previously, when the parent was a Signal, the inner stream
    // provided by the signal's initial value was added to `accumulatedStreams` in
    // `onWillStart` but never had its own `willStart` phase run, so an inner stream
    // that emits on start (e.g. `EventStream.fromValue`) would silently fail to emit.
    val owner = new ManualOwner
    val received = mutable.Buffer.empty[Int]
    val parent: Signal[EventStream[Int]] = Val(EventStream.fromValue(42))
    val stream = parent.flattenMerge

    try {
      stream.foreach { value =>
        received += value
      }(using owner)

      // fromValue emits synchronously once the shared start transaction finishes.
      received.toList shouldBe List(42)
    } finally {
      owner.killSubscriptions()
    }
  }

  for (parentIsSignal <- List(false, true)) {
    it(s"parent emits the same stream again: flattenMerge only observes it once, also after a restart (parentIsSignal = $parentIsSignal)") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val inner1 = new LoggedStream("inner1", log)
      val inner2 = new LoggedStream("inner2", log)
      val parentBus = new EventBus[EventStream[Int]]
      val merged = if (parentIsSignal) {
        parentBus.events.startWith(inner1.observable).flattenMerge
      } else {
        parentBus.events.flattenMerge
      }

      merged.addObserver(log.observer("obs1"))
      if (!parentIsSignal) {
        parentBus.emit(inner1.observable)
      }
      assert(log.flush() == "inner1-start-1")

      parentBus.emit(inner1.observable)
      assert(log.flush() == "-")

      parentBus.emit(inner2.observable)
      assert(log.flush() == "inner2-start-1")

      parentBus.emit(inner1.observable)
      assert(log.flush() == "-")

      inner1.emit(1)
      assert(log.flush() == "obs1: 1")

      inner2.emit(2)
      assert(log.flush() == "obs1: 2")

      owner.killSubscriptions()
      assert(log.flush() == "inner1-stop-1, inner2-stop-1")

      // If the parent is a signal, we get its current stream, `inner1`, once more here
      merged.addObserver(log.observer("obs2"))
      assert(log.flush() == "inner1-start-2, inner2-start-2")

      inner1.emit(3)
      assert(log.flush() == "obs2: 3")

      inner2.emit(4)
      assert(log.flush() == "obs2: 4")

      owner.killSubscriptions()
      assert(log.flush() == "inner1-stop-2, inner2-stop-2")
    }
  }

  for {
    callback <- List("shouldStart", "start")
    parentIsSignal <- List(false, true)
    isRestarted <- List(false, true)
  } {
    val action = if (isRestarted) "stops and restarts" else "stops"

    it(s"new inner stream's `$callback` $action flattenMerge: that stream doesn't leak (parentIsSignal = $parentIsSignal)") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val inner1 = new LoggedStream("inner1", log)
      val parentBus = new EventBus[EventStream[Int]]
      val merged = if (parentIsSignal) {
        parentBus.events.startWith(inner1.observable).flattenMerge
      } else {
        parentBus.events.flattenMerge
      }
      var emitNext: Int => Unit = _ => ()

      def killObs1(): Unit = {
        log += "kill obs1"
        owner.killSubscriptions()
        if (isRestarted) merged.addObserver(log.observer("obs2"))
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

      merged.addObserver(log.observer("obs1"))
      if (!parentIsSignal) {
        parentBus.emit(inner1.observable)
      }
      assert(log.flush() == "inner1-start-1")

      // `next` always finishes starting before it can stop
      parentBus.emit(next)
      if (isRestarted) {
        assert(log.flush() == (
          if (callback == "start") "next-start-1, kill obs1, inner1-stop-1, inner1-start-2"
          else "kill obs1, inner1-stop-1, inner1-start-2, next-start-1"
        ))
      } else {
        assert(log.flush() == (
          if (callback == "start") "next-start-1, kill obs1, inner1-stop-1, next-stop-1"
          else "kill obs1, inner1-stop-1, next-start-1, next-stop-1"
        ))
        assert(BaseObservable.numObservers(next) == 0)

        merged.addObserver(log.observer("obs2"))
        assert(log.flush() == "inner1-start-2, next-start-2")
      }

      emitNext(1)
      assert(log.flush() == "obs2: 1")

      inner1.emit(2)
      assert(log.flush() == "obs2: 2")

      owner.killSubscriptions()
      assert(log.flush() == s"inner1-stop-2, next-stop-${if (isRestarted) 1 else 2}")
      assert(BaseObservable.numObservers(next) == 0)
    }
  }

  for (parentIsSignal <- List(false, true)) {
    it(s"new inner stream's `shouldStart` stops flattenMerge, and the old one's `stop` restarts it: observes both of them once (parentIsSignal = $parentIsSignal)") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val inner1 = new LoggedStream("inner1", log)
      val parentBus = new EventBus[EventStream[Int]]
      val merged = if (parentIsSignal) {
        parentBus.events.startWith(inner1.observable).flattenMerge
      } else {
        parentBus.events.flattenMerge
      }
      var maybeSub1: Option[Subscription] = None
      var emitNext: Int => Unit = _ => ()
      val next = EventStream.fromCustomSource[Int](
        shouldStart = startIndex => {
          if (startIndex == 1) maybeSub1.get.kill()
          true
        },
        start = (fireValue, _, getStartIndex, _) => {
          log += s"next-start-${getStartIndex()}"
          emitNext = fireValue
        },
        stop = startIndex => log += s"next-stop-$startIndex"
      )
      inner1.onStop = startIndex => {
        if (startIndex == 1) merged.addObserver(log.observer("obs2"))
      }

      maybeSub1 = Some(merged.addObserver(log.observer("obs1")))
      if (!parentIsSignal) {
        parentBus.emit(inner1.observable)
      }
      assert(log.flush() == "inner1-start-1")

      parentBus.emit(next)
      assert(log.flush() == "inner1-stop-1, inner1-start-2, next-start-1")
      assert(BaseObservable.numObservers(next) == 1)

      emitNext(1)
      assert(log.flush() == "obs2: 1")

      inner1.emit(2)
      assert(log.flush() == "obs2: 2")

      owner.killSubscriptions()
      assert(log.flush() == "inner1-stop-2, next-stop-1")
      assert(BaseObservable.numObservers(next) == 0)
    }
  }

  // Same as when starting it with `addObserver`: streams of signals catch up first, and
  // new events come after that, see `notes/onStart-batching-vs-ordering.md`.
  it("new inner stream's `shouldStart` updates a Var: the inner stream first emits the update that it missed while it was stopped") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val number = Var(0)
    val source = EventStream.fromCustomSource[Int](
      shouldStart = startIndex => { if (startIndex == 2) number.set(6); true },
      start = (_, _, _, _) => (),
      stop = _ => ()
    )
    val next = number.signal.combineWithFn(source.startWith(0))((n, _) => n).updates
    val parentBus = new EventBus[EventStream[Int]]

    next.addObserver(log.observer("obs1")).kill()
    number.set(5)

    parentBus.events.flattenMerge.addObserver(log.observer("obs2"))
    parentBus.emit(next)
    assert(log.flush() == "obs2: 5, obs2: 6")

    owner.killSubscriptions()
    assert(BaseObservable.numObservers(next) == 0)
  }
}
