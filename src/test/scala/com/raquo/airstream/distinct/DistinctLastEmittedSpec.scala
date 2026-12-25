package com.raquo.airstream.distinct

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observer, Signal}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, TestableOwner}
import com.raquo.airstream.map.MapSignal
import com.raquo.airstream.state.Var

import scala.util.{Failure, Success, Try}

/** `distinct*` compares each value to the last value that it emitted, not to the last
  * value that it received from its parent. This only makes a difference if `isSame` isn't
  * symmetric and transitive like `==` is. In these tests, it isn't transitive: 1 is the
  * same as 2, and 2 is the same as 3, but 1 isn't the same as 3.
  *
  * Streams and signals must emit the same values.
  */
class DistinctLastEmittedSpec extends UnitSpec with FailOnUnhandledErrors {

  /** Logs what is compared to what. Can't compare negative numbers. */
  private def isClose(log: Log)(prev: Int, next: Int): Boolean = {
    log += s"isClose($prev, $next)"
    if (next < 0) throw ExpectedError(s"isClose($next)") else math.abs(prev - next) < 2
  }

  private def isCloseTry(log: Log)(prev: Try[Int], next: Try[Int]): Boolean = {
    (prev, next) match {
      case (Success(p), Success(n)) => isClose(log)(p, n)
      case _ => false
    }
  }

  private def show(value: Try[Int]): String = value.fold(err => s"ERR ${err.getMessage}", _.toString)

  private def logTo(log: Log): Observer[Int] = {
    Observer.fromTry { case value => log += s"obs: ${show(value)}" }
  }

  private def error(code: Int): Try[Int] = Failure(ExpectedError(code.toString))

  /** Checks a stream and a signal with the same steps: (parent's next value, expected log).
    * Before the first step, both of them have already emitted `first`.
    */
  private def itEmits(name: String, first: Try[Int] = Success(1))(
    makeStream: (EventStream[Int], Log) => EventStream[Int],
    makeSignal: (Signal[Int], Log) => Signal[Int]
  )(
    steps: (Try[Int], String)*
  ): Unit = {

    def check(log: Log, emit: Try[Int] => Unit): Unit = {
      assert(log.flush() == s"obs: ${show(first)}")
      steps.zipWithIndex.foreach { case ((value, expected), ix) =>
        emit(value)
        assert((ix, log.flush()) == (ix, expected))
      }
    }

    it(s"stream: $name") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val bus = new EventBus[Int]
      makeStream(bus.events, log).addObserver(logTo(log))
      bus.writer.onTry(first)
      check(log, bus.writer.onTry)
    }

    it(s"signal: $name") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val sourceVar = Var(first)
      // Not `sourceVar.signal.map`, because that's a strict signal
      val parent = new MapSignal[Try[Int], Int](sourceVar.signal, project = _.get, recover = None)
      makeSignal(parent, log).addObserver(logTo(log))
      check(log, sourceVar.set)
    }
  }

  itEmits("distinctByFn: small changes in the same direction add up")(
    (stream, log) => stream.distinctByFn(isClose(log)),
    (signal, log) => signal.distinctByFn(isClose(log))
  )(
    Success(2) -> "isClose(1, 2)",
    Success(3) -> "isClose(1, 3), obs: 3",
    Success(4) -> "isClose(3, 4)",
    Success(5) -> "isClose(3, 5), obs: 5",
    // Several skipped values in a row, in both directions
    Success(6) -> "isClose(5, 6)",
    Success(5) -> "isClose(5, 5)",
    Success(4) -> "isClose(5, 4)",
    Success(6) -> "isClose(5, 6)", // Not close to the 4, but the 4 was skipped
    Success(4) -> "isClose(5, 4)",
    Success(3) -> "isClose(5, 3), obs: 3",
    Success(3) -> "isClose(3, 3)"
  )

  itEmits("distinctTry: small changes in the same direction add up")(
    (stream, log) => stream.distinctTry(isCloseTry(log)),
    (signal, log) => signal.distinctTry(isCloseTry(log))
  )(
    Success(2) -> "isClose(1, 2)",
    Success(3) -> "isClose(1, 3), obs: 3",
    Success(4) -> "isClose(3, 4)",
    Success(5) -> "isClose(3, 5), obs: 5"
  )

  itEmits("distinctErrors: each error is compared to the last emitted error", first = error(1))(
    (stream, log) => stream.distinctErrors((a, b) => isClose(log)(a.getMessage.toInt, b.getMessage.toInt)),
    (signal, log) => signal.distinctErrors((a, b) => isClose(log)(a.getMessage.toInt, b.getMessage.toInt))
  )(
    error(2) -> "isClose(1, 2)",
    error(3) -> "isClose(1, 3), obs: ERR 3",
    error(4) -> "isClose(3, 4)",
    Success(4) -> "obs: 4",
    Success(4) -> "obs: 4",
    error(4) -> "obs: ERR 4",
    error(5) -> "isClose(4, 5)",
    error(6) -> "isClose(4, 6), obs: ERR 6"
  )

  itEmits("an error from the parent replaces the last emitted value")(
    (stream, log) => stream.distinctByFn(isClose(log)),
    (signal, log) => signal.distinctByFn(isClose(log))
  )(
    Success(2) -> "isClose(1, 2)",
    error(0) -> "obs: ERR 0",
    Success(2) -> "obs: 2",
    Success(3) -> "isClose(2, 3)",
    Success(4) -> "isClose(2, 4), obs: 4"
  )

  itEmits("an error thrown by the callback replaces the last emitted value")(
    (stream, log) => stream.distinctByFn(isClose(log)),
    (signal, log) => signal.distinctByFn(isClose(log))
  )(
    Success(2) -> "isClose(1, 2)",
    Success(-1) -> "isClose(1, -1), obs: ERR isClose(-1)",
    Success(2) -> "obs: 2", // Always emitted after a thrown error
    Success(3) -> "isClose(2, 3)",
    Success(4) -> "isClose(2, 4), obs: 4"
  )

  it("stream: after a restart, compares to the last emitted event, unless resetOnStop") {
    implicit val owner: TestableOwner = new TestableOwner

    def check(resetOnStop: Boolean)(expectedAfterRestart: (Int, String)*): Unit = {
      val log = new Log
      val bus = new EventBus[Int]
      val stream = new DistinctStream[Int](bus.events, isCloseTry(log), resetOnStop)
      val sub = stream.addObserver(logTo(log))
      bus.emit(1)
      assert(log.flush() == "obs: 1")
      bus.emit(2)
      assert(log.flush() == "isClose(1, 2)")

      sub.kill()
      bus.emit(10) // Nobody is listening
      stream.addObserver(logTo(log))
      assert(log.flush() == "-")

      expectedAfterRestart.foreach { case (value, expected) =>
        bus.emit(value)
        assert((value, log.flush()) == (value, expected))
      }
    }

    check(resetOnStop = false)(
      2 -> "isClose(1, 2)",
      3 -> "isClose(1, 3), obs: 3",
      4 -> "isClose(3, 4)"
    )
    check(resetOnStop = true)(
      2 -> "obs: 2",
      3 -> "isClose(2, 3)",
      4 -> "isClose(2, 4), obs: 4"
    )
  }

  it("signal: after a restart, compares to the last emitted value, unless resetOnStop") {
    implicit val owner: TestableOwner = new TestableOwner

    /** Emits 1, skips 2, then the parent's value changes to `whileStopped` */
    def check(resetOnStop: Boolean, whileStopped: Int)(expectedOnRestart: String)(steps: (Int, String)*): Unit = {
      val log = new Log
      val sourceVar = Var(1)
      val signal = new DistinctSignal[Int](sourceVar.signal.map(identity), isCloseTry(log), resetOnStop)
      val sub = signal.addObserver(logTo(log))
      assert(log.flush() == "obs: 1")
      sourceVar.set(2)
      assert(log.flush() == "isClose(1, 2)")

      sub.kill()
      sourceVar.set(whileStopped)
      assert(log.flush() == "-")
      signal.addObserver(logTo(log))
      assert(log.flush() == expectedOnRestart)

      steps.foreach { case (value, expected) =>
        sourceVar.set(value)
        assert((value, log.flush()) == (value, expected))
      }
    }

    // #Note: On restart, the arguments of `isSame` are swapped, this is a known bug (#29)
    check(resetOnStop = false, whileStopped = 0)("isClose(0, 1), obs: 1")(
      2 -> "isClose(1, 2)",
      3 -> "isClose(1, 3), obs: 3"
    )
    check(resetOnStop = false, whileStopped = 3)("isClose(3, 1), obs: 3")(
      4 -> "isClose(3, 4)",
      5 -> "isClose(3, 5), obs: 5"
    )
    check(resetOnStop = true, whileStopped = 0)("obs: 0")(
      1 -> "isClose(0, 1)",
      2 -> "isClose(0, 2), obs: 2"
    )
  }
}
