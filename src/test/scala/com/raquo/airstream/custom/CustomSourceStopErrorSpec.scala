package com.raquo.airstream.custom

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observable}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, LoggedSignal, LoggedSource, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.Subscription

/** An error in a custom source's `stop` callback must not affect anything except that
  * callback. It's sent to unhandled errors.
  */
class CustomSourceStopErrorSpec extends UnitSpec with FailOnUnhandledErrors {

  private def throwOnStop(name: String, source: LoggedSource): Unit = {
    source.onStop = startIndex => throw ExpectedError(s"$name-stop-$startIndex-error")
  }

  // -- The source itself

  it("stream: kill() does not throw, and the stream can start again") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedStream("a", log)
    throwOnStop("a", a)

    val sub1 = a.observable.foreach(v => log += s"obs1: $v")
    a.emit(1)
    assert(log.flush() == "a-start-1, obs1: 1")

    sub1.kill()
    assert(log.flush() == "a-stop-1")
    assertUnhandledErrors("a-stop-1-error")

    val sub2 = a.observable.foreach(v => log += s"obs2: $v")
    a.emit(2)
    assert(log.flush() == "a-start-2, obs2: 2")

    sub2.kill()
    assert(log.flush() == "a-stop-2")
    assertUnhandledErrors("a-stop-2-error")
  }

  it("signal: kill() does not throw, and the signal can start again") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedSignal("a", log)
    throwOnStop("a", a)

    val sub1 = a.observable.foreach(v => log += s"obs1: $v")
    a.emit(1)
    assert(log.flush() == "obs1: 0, a-start-1, obs1: 1")

    sub1.kill()
    assert(log.flush() == "a-stop-1")
    assertUnhandledErrors("a-stop-1-error")

    val sub2 = a.observable.foreach(v => log += s"obs2: $v")
    a.emit(2)
    assert(log.flush() == "obs2: 1, a-start-2, obs2: 2")

    sub2.kill()
    assert(log.flush() == "a-stop-2")
    assertUnhandledErrors("a-stop-2-error")
  }

  it("the stop callback starts the source again, and then throws") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedStream("a", log)
    var maybeSub2: Option[Subscription] = None
    a.onStop = startIndex => {
      if (startIndex == 1) {
        maybeSub2 = Some(a.observable.foreach(v => log += s"obs2: $v"))
        throw ExpectedError("a-stop-1-error")
      }
    }

    a.observable.foreach(v => log += s"obs1: $v").kill()
    assert(log.flush() == "a-start-1, a-stop-1, a-start-2")
    assertUnhandledErrors("a-stop-1-error")

    a.emit(1)
    assert(log.flush() == "obs2: 1")

    maybeSub2.get.kill()
    assert(log.flush() == "a-stop-2")
  }

  it("the stop callback starts a merged stream again, and then throws") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedStream("a", log)
    val b = new LoggedStream("b", log)
    val merged = EventStream.merge(a.observable, b.observable)
    var maybeSub2: Option[Subscription] = None
    a.onStop = startIndex => {
      if (startIndex == 1) {
        maybeSub2 = Some(merged.foreach(v => log += s"obs2: $v"))
        throw ExpectedError("a-stop-1-error")
      }
    }

    val sub1 = merged.foreach(v => log += s"obs1: $v")
    assert(log.flush() == "a-start-1, b-start-1")

    sub1.kill()
    assert(log.flush() == "a-stop-1, a-start-2")
    assertUnhandledErrors("a-stop-1-error")

    a.emit(1)
    assert(log.flush() == "obs2: 1")

    b.emit(2)
    assert(log.flush() == "obs2: 2")

    maybeSub2.get.kill()
    assert(log.flush() == "a-stop-2, b-stop-1")
  }

  // -- Other sources that are stopped at the same time

  for ((throwing, expectedErrors) <- List[(Set[String], Int => List[String])](
    (Set("a"), ix => List(s"a-stop-$ix-error")),
    (Set("b"), ix => List(s"b-stop-$ix-error")),
    (Set("a", "b"), ix => List(s"a-stop-$ix-error", s"b-stop-$ix-error"))
  )) {

    def testBothStop(name: String)(
      make: (LoggedStream, LoggedSignal) => Observable[Any]
    )(
      expectedStart: Int => String,
      expectedStop: Int => String
    ): Unit = {
      it(s"$name: both sources stop if this throws: ${throwing.mkString(", ")}") {
        implicit val owner: TestableOwner = new TestableOwner
        val log = new Log
        val a = new LoggedStream("a", log)
        val b = new LoggedSignal("b", log)
        if (throwing("a")) throwOnStop("a", a)
        if (throwing("b")) throwOnStop("b", b)
        val observable = make(a, b)

        for (ix <- 1 to 2) {
          val sub = observable.foreach(_ => ())
          assert(log.flush() == expectedStart(ix))

          sub.kill()
          assert(log.flush() == expectedStop(ix))
          assertUnhandledErrors(expectedErrors(ix): _*)
        }
      }
    }

    testBothStop("merge")(
      (a, b) => EventStream.merge(a.observable, b.observable.updates)
    )(
      expectedStart = ix => s"a-start-$ix, b-start-$ix",
      expectedStop = ix => s"a-stop-$ix, b-stop-$ix"
    )

    testBothStop("combineWith")(
      (a, b) => a.observable.startWith(0).combineWith(b.observable)
    )(
      expectedStart = ix => s"a-start-$ix, b-start-$ix",
      expectedStop = ix => s"a-stop-$ix, b-stop-$ix"
    )

    testBothStop("withCurrentValueOf")(
      (a, b) => a.observable.withCurrentValueOf(b.observable)
    )(
      expectedStart = ix => s"a-start-$ix, b-start-$ix",
      expectedStop = ix => s"a-stop-$ix, b-stop-$ix"
    )
  }

  for ((throwing, expectedErrors) <- List(
    ("inner", List("inner-stop-1-error")),
    ("parent", List("parent-stop-1-error"))
  )) {
    it(s"flatMapSwitch: the parent and the inner stream both stop if the $throwing stream throws") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val parent = new LoggedStream("parent", log)
      val inner = new LoggedStream("inner", log)
      throwOnStop(throwing, if (throwing == "inner") inner else parent)

      val sub = parent.observable.flatMapSwitch(_ => inner.observable).foreach(_ => ())
      parent.emit(1)
      assert(log.flush() == "parent-start-1, inner-start-1")

      sub.kill()
      assert(log.flush() == "inner-stop-1, parent-stop-1")
      assertUnhandledErrors(expectedErrors: _*)
    }
  }

  // -- Stopped while another observable is emitting

  it("flatMapSwitch: the previous inner stream throws when switching to the next one") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val parent = new LoggedStream("parent", log)
    val inner1 = new LoggedStream("inner1", log)
    val inner2 = new LoggedStream("inner2", log)
    throwOnStop("inner1", inner1)

    val sub1 = parent.observable
      .flatMapSwitch(v => if (v == 1) inner1.observable else inner2.observable)
      .foreach(v => log += s"obs1: $v")
    // This observer gets the parent's events after flatMapSwitch does
    val sub2 = parent.observable.map(identity).foreach(v => log += s"obs2: $v")
    assert(log.flush() == "parent-start-1")

    parent.emit(1)
    assert(log.flush() == "inner1-start-1, obs2: 1")

    parent.emit(2)
    assert(log.flush() == "inner2-start-1, inner1-stop-1, obs2: 2")
    assertUnhandledErrors("inner1-stop-1-error")

    inner2.emit(3)
    assert(log.flush() == "obs1: 3")

    sub1.kill()
    assert(log.flush() == "inner2-stop-1")

    sub2.kill()
    assert(log.flush() == "parent-stop-1")
  }

  it("flattenSwitch: the previous inner stream throws when switching to the next one") {
    // Unlike flatMapSwitch, this observes the parent directly, without a `map` in between
    // that could catch the error.
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val parent = new EventBus[EventStream[Int]]
    val inner1 = new LoggedStream("inner1", log)
    val inner2 = new LoggedStream("inner2", log)
    throwOnStop("inner1", inner1)

    val sub1 = parent.events.flattenSwitch.foreach(v => log += s"obs1: $v")
    // This observer gets the parent's events after flattenSwitch does
    val sub2 = parent.events.map(_ eq inner2.observable).foreach(v => log += s"obs2: $v")

    parent.emit(inner1.observable)
    assert(log.flush() == "inner1-start-1, obs2: false")

    parent.emit(inner2.observable)
    assert(log.flush() == "inner2-start-1, inner1-stop-1, obs2: true")
    assertUnhandledErrors("inner1-stop-1-error")

    inner2.emit(1)
    assert(log.flush() == "obs1: 1")

    sub1.kill()
    assert(log.flush() == "inner2-stop-1")

    parent.emit(inner1.observable)
    assert(log.flush() == "obs2: false")

    sub2.kill()
    parent.emit(inner2.observable)
    assert(log.flush() == "-")
  }

  it("flatMapSwitch into a signal: the previous inner signal throws when switching to the next one") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val parent = new LoggedSignal("parent", log)
    val inner1 = new LoggedSignal("inner1", log)
    val inner2 = new LoggedSignal("inner2", log)
    throwOnStop("inner1", inner1)

    val sub1 = parent.observable
      .flatMapSwitch(v => if (v < 2) inner1.observable else inner2.observable)
      .foreach(v => log += s"obs1: $v")
    val sub2 = parent.observable.map(identity).foreach(v => log += s"obs2: $v")
    assert(log.flush() == "obs1: 0, parent-start-1, inner1-start-1, obs2: 0")

    inner1.emit(1)
    assert(log.flush() == "obs1: 1")

    parent.emit(2)
    assert(log.flush() == "obs2: 2, obs1: 0, inner2-start-1, inner1-stop-1")
    assertUnhandledErrors("inner1-stop-1-error")

    inner2.emit(3)
    assert(log.flush() == "obs1: 3")

    sub1.kill()
    assert(log.flush() == "inner2-stop-1")

    sub2.kill()
    assert(log.flush() == "parent-stop-1")
  }

  it("source is stopped by its own event, and started again later") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedStream("a", log)
    a.onStop = startIndex => {
      if (startIndex == 1) throw ExpectedError("a-stop-1-error")
    }
    val mapped = a.observable.map(identity)
    var maybeSub1: Option[Subscription] = None
    maybeSub1 = Some(mapped.foreach { v =>
      log += s"obs1: $v"
      maybeSub1.get.kill()
    })

    a.emit(1)
    assert(log.flush() == "a-start-1, obs1: 1, a-stop-1")
    assertUnhandledErrors("a-stop-1-error")

    val sub2 = mapped.foreach(v => log += s"obs2: $v")
    assert(log.flush() == "a-start-2")

    a.emit(2)
    assert(log.flush() == "obs2: 2")

    a.emit(3)
    assert(log.flush() == "obs2: 3")

    sub2.kill()
    assert(log.flush() == "a-stop-2")
  }

  it("source is stopped by its own event, together with another source") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedStream("a", log)
    val b = new LoggedStream("b", log)
    throwOnStop("a", a)
    val merged = EventStream.merge(a.observable, b.observable)
    var maybeSub1: Option[Subscription] = None
    maybeSub1 = Some(merged.foreach { v =>
      log += s"obs1: $v"
      maybeSub1.get.kill()
    })
    assert(log.flush() == "a-start-1, b-start-1")

    a.emit(1)
    assert(log.flush() == "obs1: 1, a-stop-1, b-stop-1")
    assertUnhandledErrors("a-stop-1-error")
  }

  // -- Config

  it("Config.when: a throwing stop callback does not affect the next run's condition") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = EventStream.fromCustomSource[Int](
      shouldStart = _ != 2,
      start = (_, _, getStartIndex, _) => log += s"start-${getStartIndex()}",
      stop = startIndex => {
        log += s"stop-$startIndex"
        throw ExpectedError(s"stop-$startIndex-error")
      }
    )

    source.foreach(_ => ()).kill()
    assert(log.flush() == "start-1, stop-1")
    assertUnhandledErrors("stop-1-error")

    source.foreach(_ => ()).kill()
    assert(log.flush() == "-")
    assertUnhandledErrors()

    source.foreach(_ => ()).kill()
    assert(log.flush() == "start-3, stop-3")
    assertUnhandledErrors("stop-3-error")
  }
}
