package com.raquo.airstream.distinct

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.common.InternalParentObserver
import com.raquo.airstream.core.{EventStream, Observer, Signal}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, LoggedSignal, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.Var

import scala.util.{Failure, Success, Try}

/** An error thrown by a `distinct*` callback is emitted instead of the event that was being
  * checked. The parent's next event is always emitted, without calling the callback. Other
  * observers of the parent must not be affected.
  */
class DistinctErrorSpec extends UnitSpec with FailOnUnhandledErrors {

  /** Can't get the key of negative numbers. Numbers with the same last digit have the same key. */
  private def key(value: Int): Int = {
    if (value < 0) throw ExpectedError(s"key($value)") else value % 10
  }

  private def show(value: Try[Any]): String = value.fold(err => s"ERR ${err.getMessage}", _.toString)

  private def logTo[A](log: Log, name: String): Observer[A] = {
    Observer.fromTry { case value => log += s"$name: ${show(value)}" }
  }

  // -- Errors from the parent (this is what thrown errors should be consistent with)

  it("stream: errors from the parent are always distinct") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    source.observable
      .map(v => if (v < 0) throw ExpectedError(s"map($v)") else v)
      .distinct
      .addObserver(logTo(log, "obs"))
    assert(log.flush() == "a-start-1")

    source.emit(1)
    assert(log.flush() == "obs: 1")
    source.emit(1)
    assert(log.flush() == "-")
    source.emit(-1)
    assert(log.flush() == "obs: ERR map(-1)")
    source.emit(-1)
    assert(log.flush() == "obs: ERR map(-1)")
    source.emit(1)
    assert(log.flush() == "obs: 1")
    source.emit(1)
    assert(log.flush() == "-")
  }

  it("signal: errors from the parent are always distinct") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    sourceVar.signal.distinct.addObserver(logTo(log, "obs"))
    assert(log.flush() == "obs: 1")

    sourceVar.set(1)
    assert(log.flush() == "-")
    sourceVar.setError(ExpectedError("E"))
    assert(log.flush() == "obs: ERR E")
    sourceVar.setError(ExpectedError("E"))
    assert(log.flush() == "obs: ERR E")
    sourceVar.set(1)
    assert(log.flush() == "obs: 1")
    sourceVar.set(1)
    assert(log.flush() == "-")
  }

  // -- Errors thrown by the callback: streams

  it("stream: distinctBy emits the error, and other observers of the parent get the event") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    val sub1 = source.observable.distinctBy(key).addObserver(logTo(log, "distinct"))
    val sub2 = source.observable.map(identity).addObserver(logTo(log, "later"))
    assert(log.flush() == "a-start-1")

    source.emit(1)
    assert(log.flush() == "distinct: 1, later: 1")
    source.emit(11)
    assert(log.flush() == "later: 11")
    source.emit(-1)
    assert(log.flush() == "distinct: ERR key(-1), later: -1")

    // Same key as before the error, but it's compared to the error, so it's distinct
    source.emit(21)
    assert(log.flush() == "distinct: 21, later: 21")
    source.emit(31)
    assert(log.flush() == "later: 31")
    source.emit(2)
    assert(log.flush() == "distinct: 2, later: 2")

    // The parent is stopped right away, even if the last event caused an error
    source.emit(-2)
    assert(log.flush() == "distinct: ERR key(-2), later: -2")
    sub1.kill()
    assert(log.flush() == "-")
    sub2.kill()
    assert(log.flush() == "a-stop-1")
  }

  it("stream: distinctBy does not get stuck if the first event is bad") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    source.observable.distinctBy(key).addObserver(logTo(log, "distinct"))
    assert(log.flush() == "a-start-1")

    source.emit(-1) // There's nothing to compare the first event to
    assert(log.flush() == "distinct: -1")
    source.emit(2) // Fails because of the previous event
    assert(log.flush() == "distinct: ERR key(-1)")
    source.emit(2)
    assert(log.flush() == "distinct: 2")
    source.emit(12)
    assert(log.flush() == "-")
    source.emit(3)
    assert(log.flush() == "distinct: 3")
  }

  it("stream: several bad events in a row") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    source.observable.distinctBy(key).addObserver(logTo(log, "distinct"))
    source.emit(1)
    assert(log.flush() == "a-start-1, distinct: 1")

    source.emit(-1)
    assert(log.flush() == "distinct: ERR key(-1)")
    source.emit(-2) // Compared to the error, so `key` isn't called
    assert(log.flush() == "distinct: -2")
    source.emit(-3)
    assert(log.flush() == "distinct: ERR key(-2)")
    source.emit(3)
    assert(log.flush() == "distinct: 3")
  }

  it("stream: distinctByFn") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    source.observable
      .distinctByFn { (prev, next) =>
        log += s"isSame($prev, $next)"
        key(prev) == key(next)
      }
      .addObserver(logTo(log, "distinct"))
    source.emit(1)
    assert(log.flush() == "a-start-1, distinct: 1")
    source.emit(-1)
    assert(log.flush() == "isSame(1, -1), distinct: ERR key(-1)")
    source.emit(1)
    assert(log.flush() == "distinct: 1")
    source.emit(11)
    assert(log.flush() == "isSame(1, 11)")
  }

  it("stream: the error can be recovered from") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    source.observable
      .distinctBy(key)
      .recover { case ExpectedError(msg) => Some(msg) }
      .addObserver(logTo(log, "obs"))
    source.emit(1)
    source.emit(-1)
    source.emit(1)
    assert(log.flush() == "a-start-1, obs: 1, obs: key(-1), obs: 1")
  }

  it("stream: distinctErrors and distinctTry emit the thrown error as-is, instead of the parent's error") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    val failing = source.observable.map(v => if (v < 0) throw ExpectedError(s"map($v)") else v)
    failing
      .distinctErrors { (prev, next) =>
        log += s"isSame(${prev.getMessage}, ${next.getMessage})"
        if (next.getMessage == "map(-2)") throw ExpectedError("distinctErrors") else prev == next
      }
      .addObserver(logTo(log, "distinctErrors"))
    failing
      .distinctTry { (prev, next) =>
        if (next == Failure(ExpectedError("map(-2)"))) throw ExpectedError("distinctTry") else prev == next
      }
      .addObserver(logTo(log, "distinctTry"))
    assert(log.flush() == "a-start-1")

    source.emit(-1)
    assert(log.flush() == "distinctErrors: ERR map(-1), distinctTry: ERR map(-1)")
    source.emit(-1)
    assert(log.flush() == "isSame(map(-1), map(-1))")
    source.emit(-2)
    assert(log.flush() == "isSame(map(-1), map(-2)), distinctErrors: ERR distinctErrors, distinctTry: ERR distinctTry")

    // Always distinct from the thrown error, so `isSame` isn't called
    source.emit(-1)
    assert(log.flush() == "distinctErrors: ERR map(-1), distinctTry: ERR map(-1)")

    // Compared as usual again
    source.emit(-1)
    assert(log.flush() == "isSame(map(-1), map(-1))")
    source.emit(1)
    assert(log.flush() == "distinctErrors: 1, distinctTry: 1")
  }

  it("stream: the first event after an error and a restart is always distinct") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)

    def isSame(name: String)(prev: Try[Int], next: Try[Int]): Boolean = {
      log += s"$name.isSame(${show(prev)}, ${show(next)})"
      prev.map(key) == next.map(key)
    }

    // `Try.map` catches errors, so get the key outside of it
    def throwingIsSame(name: String)(prev: Try[Int], next: Try[Int]): Boolean = {
      val same = isSame(name)(prev, next)
      next.foreach(v => if (v < 0) throw ExpectedError(s"$name($v)"))
      same
    }

    val keep = new DistinctStream[Int](source.observable, throwingIsSame("keep"), resetOnStop = false)
    val reset = new DistinctStream[Int](source.observable, throwingIsSame("reset"), resetOnStop = true)
    val subs1 = List(keep.addObserver(logTo(log, "keep")), reset.addObserver(logTo(log, "reset")))
    source.emit(1)
    assert(log.flush() == "a-start-1, keep: 1, reset: 1")
    source.emit(-1)
    // `foreach` does not catch errors
    assert(log.flush() == "keep.isSame(1, -1), keep: ERR keep(-1), reset.isSame(1, -1), reset: ERR reset(-1)")

    subs1.foreach(_.kill())
    assert(log.flush() == "a-stop-1")

    keep.addObserver(logTo(log, "keep"))
    reset.addObserver(logTo(log, "reset"))
    source.emit(1)
    assert(log.flush() == "a-start-2, keep: 1, reset: 1")

    // Compared as usual again
    source.emit(1)
    assert(log.flush() == "keep.isSame(1, 1), reset.isSame(1, 1)")
  }

  // -- Errors thrown by the callback: signals

  it("signal: distinctBy emits the error, and other observers of the parent get the update") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedSignal("a", log)
    val distinctSignal = source.observable.distinctBy(key)
    val sub1 = distinctSignal.addObserver(logTo(log, "distinct"))
    val sub2 = source.observable.map(identity).addObserver(logTo(log, "later"))
    val strictSignal = distinctSignal.observe
    assert(log.flush() == "distinct: 0, a-start-1, later: 0")
    assert(strictSignal.tryNow() == Success(0))

    source.emit(10)
    assert(log.flush() == "later: 10")
    assert(strictSignal.tryNow() == Success(0))

    source.emit(-1)
    assert(log.flush() == "distinct: ERR key(-1), later: -1")
    assert(strictSignal.tryNow() == Failure(ExpectedError("key(-1)")))

    // Same key as before the error, but it's compared to the error, so it's distinct
    source.emit(20)
    assert(log.flush() == "distinct: 20, later: 20")
    assert(strictSignal.tryNow() == Success(20))

    source.emit(30)
    assert(log.flush() == "later: 30")
    assert(strictSignal.tryNow() == Success(20))

    // The parent is stopped right away, even if the last event caused an error
    source.emit(-2)
    assert(log.flush() == "distinct: ERR key(-2), later: -2")
    sub1.kill()
    sub2.kill()
    assert(log.flush() == "-")
    strictSignal.killOriginalSubscription()
    assert(log.flush() == "a-stop-1")
  }

  it("signal: distinctBy does not get stuck if the initial value is bad") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(-1)
    sourceVar.signal.distinctBy(key).addObserver(logTo(log, "distinct"))
    assert(log.flush() == "distinct: -1")

    sourceVar.set(2)
    assert(log.flush() == "distinct: ERR key(-1)")
    sourceVar.set(2)
    assert(log.flush() == "distinct: 2")
    sourceVar.set(12)
    assert(log.flush() == "-")
  }

  it("signal: the parent gets a bad value while the signal is stopped") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val distinctSignal = sourceVar.signal.map(identity).distinctBy(key)

    val sub1 = distinctSignal.addObserver(logTo(log, "obs1"))
    assert(log.flush() == "obs1: 1")
    sub1.kill()
    sourceVar.set(-1)

    // Starting the signal does not throw, and the signal works after that
    val sub2 = distinctSignal.addObserver(logTo(log, "obs2"))
    assert(log.flush() == "obs2: ERR key(-1)")
    sub2.kill()

    // The parent hasn't changed, so the error is still the current value
    val sub3 = distinctSignal.addObserver(logTo(log, "obs3"))
    assert(log.flush() == "obs3: ERR key(-1)")

    sourceVar.set(1)
    assert(log.flush() == "obs3: 1")
    sub3.kill()

    // And the same with a good value: it's compared to the error
    sourceVar.set(-2)
    distinctSignal.addObserver(logTo(log, "obs4")).kill()
    assert(log.flush() == "obs4: ERR key(-2)")
    sourceVar.set(1)
    distinctSignal.addObserver(logTo(log, "obs5")).kill()
    assert(log.flush() == "obs5: 1")
  }

  it("strict signal: tryNow() without observers returns the error, and keeps returning it") {
    val sourceVar = Var(1)
    val distinctSignal = sourceVar.signal.distinctBy(key)
    assert(distinctSignal.tryNow() == Success(1))

    sourceVar.set(-1)
    assert(distinctSignal.tryNow() == Failure(ExpectedError("key(-1)")))
    assert(distinctSignal.tryNow() == Failure(ExpectedError("key(-1)")))

    sourceVar.set(1)
    assert(distinctSignal.tryNow() == Success(1))
    assert(distinctSignal.tryNow() == Success(1))
  }

  it("signal: distinctErrors and distinctTry emit the thrown error as-is, instead of the parent's error") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    sourceVar.signal
      .distinctErrors { (prev, next) =>
        log += s"isSame(${prev.getMessage}, ${next.getMessage})"
        if (next.getMessage == "E2") throw ExpectedError("distinctErrors") else prev == next
      }
      .addObserver(logTo(log, "distinctErrors"))
    sourceVar.signal
      .distinctTry { (prev, next) =>
        if (next == Failure(ExpectedError("E2"))) throw ExpectedError("distinctTry") else prev == next
      }
      .addObserver(logTo(log, "distinctTry"))
    assert(log.flush() == "distinctErrors: 1, distinctTry: 1")

    sourceVar.setError(ExpectedError("E1"))
    assert(log.flush() == "distinctErrors: ERR E1, distinctTry: ERR E1")
    sourceVar.setError(ExpectedError("E1"))
    assert(log.flush() == "isSame(E1, E1)")
    sourceVar.setError(ExpectedError("E2"))
    assert(log.flush() == "isSame(E1, E2), distinctErrors: ERR distinctErrors, distinctTry: ERR distinctTry")

    // Always distinct from the thrown error, so `isSame` isn't called
    sourceVar.setError(ExpectedError("E1"))
    assert(log.flush() == "distinctErrors: ERR E1, distinctTry: ERR E1")

    // Compared as usual again
    sourceVar.setError(ExpectedError("E1"))
    assert(log.flush() == "isSame(E1, E1)")
    sourceVar.set(1)
    assert(log.flush() == "distinctErrors: 1, distinctTry: 1")
  }

  // -- Emitting

  it("stream: an observer kills its subscription while the event is emitted, with resetOnStop") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    val distinctStream = new DistinctStream[Int](
      source.observable,
      isSame = (prev, next) => key(prev.get) == key(next.get),
      resetOnStop = true
    )

    def addSelfKillingObserver(name: String, killOn: Try[Int]): Unit = {
      lazy val sub: Subscription = distinctStream.addObserver(Observer.fromTry { case value =>
        log += s"$name: ${show(value)}"
        if (value == killOn) sub.kill()
      })
      sub
      ()
    }

    // The state is reset when the stream stops, so the first event after a restart is always distinct
    addSelfKillingObserver("obs1", killOn = Success(1))
    source.emit(1)
    assert(log.flush() == "a-start-1, obs1: 1, a-stop-1")

    addSelfKillingObserver("obs2", killOn = Failure(ExpectedError("key(-1)")))
    source.emit(1)
    assert(log.flush() == "a-start-2, obs2: 1")
    source.emit(-1)
    assert(log.flush() == "obs2: ERR key(-1), a-stop-2")

    addSelfKillingObserver("obs3", killOn = Success(1))
    source.emit(1)
    assert(log.flush() == "a-start-3, obs3: 1, a-stop-3")
  }

  // Internal observers should never throw, but if they do, it's not an error in our callback.
  // #Note: can't test this for streams, because `WritableStream.fireTry` has this problem itself.
  it("signal: errors thrown by internal observers are not treated as errors in the callback") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(0)
    val distinctSignal = sourceVar.signal.distinctBy(key)
    distinctSignal.addObserver(logTo(log, "obs"))
    InternalParentObserver.fromTry[Int](
      distinctSignal,
      (value, _) => if (value == Success(1)) throw ExpectedError("internal-observer")
    ).addToParent(shouldCallMaybeWillStart = true)
    assert(log.flush() == "obs: 0")

    sourceVar.set(1)
    assert(log.flush() == "obs: 1")
    assertUnhandledErrors("internal-observer")
    sourceVar.set(11) // The last value was remembered as usual
    assert(log.flush() == "-")
    sourceVar.set(2)
    assert(log.flush() == "obs: 2")
  }

  // -- Callbacks that throw because they don't expect errors, or some types of errors

  private def sameValue(log: Log)(prev: Try[Int], next: Try[Int]): Boolean = {
    log += s"isSame(${show(prev)}, ${show(next)})"
    prev.get == next.get
  }

  /** Only supports errors that start with "A" */
  private def sameErrorA(log: Log)(prev: Throwable, next: Throwable): Boolean = {
    log += s"isSame(${prev.getMessage}, ${next.getMessage})"
    List(prev, next).foreach { err =>
      if (!err.getMessage.startsWith("A")) throw ExpectedError(s"unsupported ${err.getMessage}")
    }
    prev == next
  }

  private val errorA: Try[Int] = Failure(ExpectedError("A"))

  private val errorB: Try[Int] = Failure(ExpectedError("B"))

  /** (value from the parent, expected log) */
  private val distinctTrySteps: List[(Try[Int], String)] = List(
    Success(1) -> "isSame(0, 1), obs: 1",
    errorA -> "isSame(1, ERR A), obs: ERR A", // Thrown by next.get
    Success(2) -> "obs: 2",
    Success(2) -> "isSame(2, 2)",
    Success(3) -> "isSame(2, 3), obs: 3",
    errorA -> "isSame(3, ERR A), obs: ERR A", // Thrown by next.get
    errorB -> "obs: ERR B", // Not thrown, this is the parent's error
    Success(3) -> "isSame(ERR B, 3), obs: ERR B", // Thrown by prev.get
    Success(3) -> "obs: 3",
    Success(3) -> "isSame(3, 3)"
  )

  private val distinctErrorsSteps: List[(Try[Int], String)] = List(
    errorA -> "obs: ERR A",
    errorA -> "isSame(A, A)",
    errorB -> "isSame(A, B), obs: ERR unsupported B",
    errorB -> "obs: ERR B", // Not thrown, this is the parent's error
    errorB -> "isSame(B, B), obs: ERR unsupported B",
    errorA -> "obs: ERR A",
    errorA -> "isSame(A, A)",
    errorB -> "isSame(A, B), obs: ERR unsupported B",
    Success(1) -> "obs: 1",
    errorB -> "obs: ERR B",
    errorA -> "isSame(B, A), obs: ERR unsupported B",
    Success(1) -> "obs: 1"
  )

  private def checkStream(
    steps: List[(Try[Int], String)],
    makeStream: (EventStream[Int], Log) => EventStream[Int]
  ): Unit = {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val bus = new EventBus[Try[Int]]
    val source = bus.events.map(_.get)
    makeStream(source, log).addObserver(logTo(log, "obs"))
    bus.emit(Success(0))
    assert(log.flush() == "obs: 0")
    steps.zipWithIndex.foreach { case ((value, expected), ix) =>
      bus.emit(value)
      assert((ix, log.flush()) == (ix, expected))
    }
  }

  private def checkSignal(
    steps: List[(Try[Int], String)],
    makeSignal: (Signal[Int], Log) => Signal[Int]
  ): Unit = {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(0)
    // `.map` because we don't want a strict signal here
    val signal = makeSignal(sourceVar.signal.map(identity), log)
    signal.addObserver(logTo(log, "obs"))
    assert(log.flush() == "obs: 0")
    steps.zipWithIndex.foreach { case ((value, expected), ix) =>
      sourceVar.setTry(value)
      assert((ix, log.flush()) == (ix, expected))
    }
  }

  it("stream: distinctTry does not get stuck if its callback does not expect errors") {
    checkStream(distinctTrySteps, (stream, log) => stream.distinctTry(sameValue(log)))
  }

  it("signal: distinctTry does not get stuck if its callback does not expect errors") {
    checkSignal(distinctTrySteps, (signal, log) => signal.distinctTry(sameValue(log)))
  }

  it("stream: distinctErrors does not get stuck if its callback does not support an error") {
    checkStream(distinctErrorsSteps, (stream, log) => stream.distinctErrors(sameErrorA(log)))
  }

  it("signal: distinctErrors does not get stuck if its callback does not support an error") {
    checkSignal(distinctErrorsSteps, (signal, log) => signal.distinctErrors(sameErrorA(log)))
  }

  it("stream: distinctTry does not get stuck if its callback always throws") {
    checkStream(
      List(1, 1, 1, 2).map(Success(_)).zip(List("obs: ERR always", "obs: 1", "obs: ERR always", "obs: 2")),
      (stream, _) => stream.distinctTry((_, _) => throw ExpectedError("always"))
    )
  }

  it("signal: distinctTry does not get stuck if its callback always throws") {
    checkSignal(
      List(1, 1, 1, 2).map(Success(_)).zip(List("obs: ERR always", "obs: 1", "obs: ERR always", "obs: 2")),
      (signal, _) => signal.distinctTry((_, _) => throw ExpectedError("always"))
    )
  }

  it("signal: distinctTry does not call its callback on the first value after a thrown error, even after a restart") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    // #Note: after a restart, the arguments are swapped. That's a known bug, not intended behaviour.
    val signal = sourceVar.signal.map(identity).distinctTry(sameValue(log))

    val sub1 = signal.addObserver(logTo(log, "obs1"))
    assert(log.flush() == "obs1: 1")
    sourceVar.setTry(errorA)
    assert(log.flush() == "isSame(1, ERR A), obs1: ERR A")
    sub1.kill()

    // Thrown while running, parent did not change
    val sub2 = signal.addObserver(logTo(log, "obs2"))
    assert(log.flush() == "obs2: ERR A")
    sub2.kill()

    // Thrown while running, parent changed while stopped
    sourceVar.set(2)
    val sub3 = signal.addObserver(logTo(log, "obs3"))
    assert(log.flush() == "obs3: 2")
    sourceVar.set(2)
    assert(log.flush() == "isSame(2, 2)")
    sub3.kill()

    // Thrown on restart, parent changed while running
    sourceVar.setTry(errorB)
    val sub4 = signal.addObserver(logTo(log, "obs4"))
    assert(log.flush() == "isSame(ERR B, 2), obs4: ERR B")
    sourceVar.set(2)
    assert(log.flush() == "obs4: 2")
    sourceVar.set(2)
    assert(log.flush() == "isSame(2, 2)")
    sub4.kill()

    // Thrown on restart, parent changed while stopped
    sourceVar.setTry(errorB)
    signal.addObserver(logTo(log, "obs5")).kill()
    assert(log.flush() == "isSame(ERR B, 2), obs5: ERR B")
    sourceVar.set(3)
    signal.addObserver(logTo(log, "obs6")).kill()
    assert(log.flush() == "obs6: 3")
  }

  it("stream: distinctTry does not call its callback on the first event after a thrown error, even after a restart") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val bus = new EventBus[Try[Int]]
    val stream = bus.events.map(_.get).distinctTry(sameValue(log))

    val sub1 = stream.addObserver(logTo(log, "obs1"))
    bus.emit(Success(1))
    bus.emit(errorA)
    assert(log.flush() == "obs1: 1, isSame(1, ERR A), obs1: ERR A")
    sub1.kill()

    stream.addObserver(logTo(log, "obs2"))
    assert(log.flush() == "-")
    bus.emit(Success(1))
    assert(log.flush() == "obs2: 1")
    bus.emit(Success(1))
    assert(log.flush() == "isSame(1, 1)")
  }

  it("strict signal: tryNow() without observers does not get stuck on a thrown error") {
    val log = new Log
    val sourceVar = Var(1)
    // #Note: here, the arguments are swapped. That's a known bug, not intended behaviour.
    val signal = sourceVar.signal.distinctTry(sameValue(log))
    assert(signal.tryNow() == Success(1))
    assert(log.flush() == "-")

    sourceVar.setTry(errorA)
    assert(signal.tryNow() == errorA)
    assert(signal.tryNow() == errorA)
    assert(log.flush() == "isSame(ERR A, 1)")

    sourceVar.set(2)
    assert(signal.tryNow() == Success(2))
    assert(signal.tryNow() == Success(2))
    assert(log.flush() == "-")

    sourceVar.set(3)
    assert(signal.tryNow() == Success(3))
    assert(log.flush() == "isSame(3, 2)")
  }

  it("signal: resetOnStop forgets the thrown error") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val signal = new DistinctSignal[Int](sourceVar.signal.map(identity), sameValue(log), resetOnStop = true)

    val sub1 = signal.addObserver(logTo(log, "obs1"))
    sourceVar.setTry(errorA)
    assert(log.flush() == "obs1: 1, isSame(1, ERR A), obs1: ERR A")
    sub1.kill()

    sourceVar.set(2)
    signal.addObserver(logTo(log, "obs2"))
    assert(log.flush() == "obs2: 2")
    sourceVar.set(2) // The restart got a good value, so this is compared to it
    assert(log.flush() == "isSame(2, 2)")
  }

  // -- Vars and split

  it("Var.distinctBy: the error is written into the Var, and the next value is accepted") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val distinctVar = sourceVar.distinctBy(key)
    sourceVar.signal.addObserver(logTo(log, "source"))
    distinctVar.signal.addObserver(logTo(log, "distinct"))
    assert(log.flush() == "source: 1, distinct: 1")

    distinctVar.set(-1)
    assert(log.flush() == "source: ERR key(-1), distinct: ERR key(-1)")
    distinctVar.set(1)
    assert(log.flush() == "source: 1, distinct: 1")

    // Writing to the source Var: only the distinct Var fails
    sourceVar.set(-2)
    assert(log.flush() == "source: -2, distinct: ERR key(-2)")
    assert(sourceVar.tryNow() == Success(-2))
    assert(distinctVar.tryNow() == Failure(ExpectedError("key(-2)")))
    sourceVar.set(1)
    assert(log.flush() == "source: 1, distinct: 1")
  }

  it("split: a throwing distinctOp only affects its own item") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val itemsVar = Var(List("a" -> 1, "b" -> 1, "c" -> 1))
    itemsVar.signal
      .splitSeq(_._1, _.distinctBy(item => key(item._2))) { itemSignal =>
        itemSignal.map(_._2).addObserver(logTo(log, itemSignal.key))
        itemSignal.key
      }
      .addObserver(logTo(log, "all"))
    assert(log.flush() == "a: 1, b: 1, c: 1, all: List(a, b, c)")

    itemsVar.set(List("a" -> 2, "b" -> -2, "c" -> 2))
    assert(log.flush() == "all: List(a, b, c), a: 2, b: ERR key(-2), c: 2")
    itemsVar.set(List("a" -> 3, "b" -> 3, "c" -> 3))
    assert(log.flush() == "all: List(a, b, c), a: 3, b: 3, c: 3")
    itemsVar.set(List("a" -> 3, "b" -> 13, "c" -> 4))
    assert(log.flush() == "all: List(a, b, c), c: 4")
  }

  it("Var.splitSeq: a throwing distinctOp only affects its own item") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val itemsVar = Var(List("a" -> 1, "b" -> 1, "c" -> 1))
    var childVars: Map[String, Var[(String, Int)]] = Map.empty
    itemsVar
      .splitSeq(_._1, _.distinctBy(item => key(item._2))) { itemVar =>
        childVars += itemVar.key -> itemVar
        itemVar.signal.map(_._2).addObserver(logTo(log, itemVar.key))
        itemVar.key
      }
      .addObserver(logTo(log, "all"))
    assert(log.flush() == "a: 1, b: 1, c: 1, all: List(a, b, c)")

    itemsVar.set(List("a" -> 2, "b" -> -2, "c" -> 2))
    assert(log.flush() == "all: List(a, b, c), a: 2, b: ERR key(-2), c: 2")
    assert(childVars("a").tryNow() == Success("a" -> 2))
    assert(childVars("b").tryNow() == Failure(ExpectedError("key(-2)")))
    assert(childVars("c").tryNow() == Success("c" -> 2))

    itemsVar.set(List("a" -> 3, "b" -> 3, "c" -> 3))
    assert(log.flush() == "all: List(a, b, c), a: 3, b: 3, c: 3")
    assert(childVars("b").tryNow() == Success("b" -> 3))
  }
}
