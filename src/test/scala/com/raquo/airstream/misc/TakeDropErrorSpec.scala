package com.raquo.airstream.misc

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.common.InternalParentObserver
import com.raquo.airstream.core.{EventStream, Observer}
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.Subscription

import scala.util.Try

/** An error thrown by a `take*` / `drop*` callback is emitted instead of the event that was
  * being checked, and the stream keeps taking / dropping. Other observers of the parent
  * must not be affected.
  */
class TakeDropErrorSpec extends UnitSpec with FailOnUnhandledErrors {

  /** Can't check negative numbers */
  private def isSmall(value: Int): Boolean = {
    if (value < 0) throw ExpectedError(s"isSmall($value)") else value < 10
  }

  private def isBig(value: Int): Boolean = !isSmall(value)

  private def logTo[A](log: Log, name: String): Observer[A] = {
    Observer.fromTry { case value =>
      log += s"$name: ${(value: Try[Any]).fold(err => s"ERR ${err.getMessage}", _.toString)}"
    }
  }

  private def checkTake(makeStream: EventStream[Int] => EventStream[Int]): Unit = {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    val sub1 = makeStream(source.observable).addObserver(logTo(log, "take"))
    val sub2 = source.observable.map(identity).addObserver(logTo(log, "later"))
    assert(log.flush() == "a-start-1")

    source.emit(-1)
    assert(log.flush() == "take: ERR isSmall(-1), later: -1")
    source.emit(1)
    assert(log.flush() == "take: 1, later: 1")
    source.emit(-2)
    assert(log.flush() == "take: ERR isSmall(-2), later: -2")
    source.emit(2)
    assert(log.flush() == "take: 2, later: 2")

    // Done taking. The callback isn't called anymore, so there are no errors.
    source.emit(10)
    assert(log.flush() == "later: 10")
    source.emit(3)
    assert(log.flush() == "later: 3")
    source.emit(-3)
    assert(log.flush() == "later: -3")

    sub1.kill()
    assert(log.flush() == "-")
    sub2.kill()
    assert(log.flush() == "a-stop-1")
  }

  private def checkDrop(makeStream: EventStream[Int] => EventStream[Int]): Unit = {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    val sub1 = makeStream(source.observable).addObserver(logTo(log, "drop"))
    val sub2 = source.observable.map(identity).addObserver(logTo(log, "later"))
    assert(log.flush() == "a-start-1")

    source.emit(-1)
    assert(log.flush() == "drop: ERR isSmall(-1), later: -1")
    source.emit(1)
    assert(log.flush() == "later: 1")
    source.emit(-2)
    assert(log.flush() == "drop: ERR isSmall(-2), later: -2")
    source.emit(2)
    assert(log.flush() == "later: 2")

    // Done dropping. The callback isn't called anymore, so there are no errors.
    source.emit(10)
    assert(log.flush() == "drop: 10, later: 10")
    source.emit(3)
    assert(log.flush() == "drop: 3, later: 3")
    source.emit(-3)
    assert(log.flush() == "drop: -3, later: -3")

    sub1.kill()
    assert(log.flush() == "-")
    sub2.kill()
    assert(log.flush() == "a-stop-1")
  }

  it("takeWhile: the callback throws")(checkTake(_.takeWhile(isSmall)))

  it("takeUntil: the callback throws")(checkTake(_.takeUntil(isBig)))

  it("dropWhile: the callback throws")(checkDrop(_.dropWhile(isSmall)))

  it("dropUntil: the callback throws")(checkDrop(_.dropUntil(isBig)))

  it("the parent is stopped right away, even if the last event caused an error") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)

    val takeSub = source.observable.takeWhile(isSmall).addObserver(logTo(log, "take"))
    source.emit(-1)
    assert(log.flush() == "a-start-1, take: ERR isSmall(-1)")
    takeSub.kill()
    assert(log.flush() == "a-stop-1")

    val dropSub = source.observable.dropWhile(isSmall).addObserver(logTo(log, "drop"))
    source.emit(-2)
    assert(log.flush() == "a-start-2, drop: ERR isSmall(-2)")
    dropSub.kill()
    assert(log.flush() == "a-stop-2")
  }

  it("the event is mapped before the callback throws: only the throwing stream emits the error") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    val mapped = source.observable.map(_ * 1)
    mapped.addObserver(logTo(log, "mapped"))
    mapped.takeWhile(isSmall).addObserver(logTo(log, "take"))
    mapped.dropWhile(isSmall).addObserver(logTo(log, "drop"))
    mapped.map(identity).addObserver(logTo(log, "later"))
    assert(log.flush() == "a-start-1")

    source.emit(-1)
    assert(log.flush() == "mapped: -1, take: ERR isSmall(-1), drop: ERR isSmall(-1), later: -1")
  }

  // Internal observers should never throw, but if they do, it's not an error in our callback
  it("errors thrown by internal observers are not treated as errors in the callback") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log

    def check(name: String, makeStream: EventStream[Int] => EventStream[Int]): Unit = {
      val source = new LoggedStream("a", log)
      val stream = makeStream(source.observable)
      stream.addObserver(logTo(log, name))
      val internalObserver = InternalParentObserver.fromTry[Int](
        stream,
        (_, _) => throw ExpectedError(s"$name-observer")
      )
      internalObserver.addToParent()
      internalObserver.startParent()
      source.emit(5)
      assert(log.flush() == s"a-start-1, $name: 5")
      assertUnhandledErrors(s"$name-observer")
    }

    check("take", _.takeWhile(isSmall))
    check("drop", _.dropWhile(isBig))
  }

  it("dropWhile: an observer kills its subscription while the event is emitted, with resetOnStop") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedStream("a", log)
    val stream = source.observable.dropWhile(isSmall, resetOnStop = true)

    lazy val sub1: Subscription = stream.foreach { value =>
      log += s"obs1: $value"
      sub1.kill()
    }
    sub1
    source.emit(1)
    source.emit(10)
    assert(log.flush() == "a-start-1, obs1: 10, a-stop-1")

    // Dropping starts again
    stream.addObserver(logTo(log, "obs2"))
    source.emit(1)
    assert(log.flush() == "a-start-2")
    source.emit(10)
    assert(log.flush() == "obs2: 10")
  }

  // -- The `reset` callback (only available when using `new`)

  private def checkReset(
    makeStream: (EventStream[Int], () => Unit) => EventStream[Int],
    expectedOnFirstEvent: String
  ): Unit = {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedStream("a", log)
    val b = new LoggedStream("b", log)
    val stream = makeStream(a.observable, () => {
      log += "reset"
      throw ExpectedError("reset")
    })
    val merged = EventStream.merge(stream, b.observable)

    val sub1 = merged.addObserver(logTo(log, "obs1"))
    assert(log.flush() == "a-start-1, b-start-1")
    a.emit(1)
    a.emit(10)
    assert(log.flush() == expectedOnFirstEvent.replace("obs", "obs1"))

    // Both parents are stopped
    sub1.kill()
    assert(log.flush() == "reset, a-stop-1, b-stop-1")
    assertUnhandledErrors("reset")

    // The stream's own state was reset
    val sub2 = merged.addObserver(logTo(log, "obs2"))
    a.emit(1)
    a.emit(10)
    assert(log.flush() == s"a-start-2, b-start-2, ${expectedOnFirstEvent.replace("obs", "obs2")}")
    sub2.kill()
    assert(log.flush() == "reset, a-stop-2, b-stop-2")
    assertUnhandledErrors("reset")
  }

  it("TakeStream: reset throws") {
    checkReset(new TakeStream[Int](_, isSmall, _, resetOnStop = true), "obs: 1")
  }

  it("DropStream: reset throws") {
    checkReset(new DropStream[Int](_, isSmall, _, resetOnStop = true), "obs: 10")
  }
}
