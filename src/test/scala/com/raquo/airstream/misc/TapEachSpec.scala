package com.raquo.airstream.misc

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{AirstreamError, Observable, Observer}
import com.raquo.airstream.core.AirstreamError.ErrorHandlingError
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{Effect, ExpectedError, Log, TestableOwner}
import com.raquo.airstream.state.Var
import org.scalatest.BeforeAndAfter

import scala.collection.mutable
import scala.util.{Failure, Success}

class TapEachSpec extends UnitSpec with BeforeAndAfter {

  implicit val owner: TestableOwner = new TestableOwner

  private val effects = mutable.Buffer[Effect[Int]]()
  private val tapEffects = mutable.Buffer[Effect[Int]]()
  private val tapErrorEffects = mutable.Buffer[Effect[Throwable]]()
  private val errorEffects = mutable.Buffer[Effect[Throwable]]()

  val err1 = new Exception("err1")
  val err2 = new Exception("err2")

  private val errorCallback = (err: Throwable) => {
    errorEffects += Effect("unhandled", err)
    ()
  }

  before {
    AirstreamError.registerUnhandledErrorCallback(errorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
  }

  after {
    AirstreamError.registerUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(errorCallback)
    effects.clear()
    tapEffects.clear()
    tapErrorEffects.clear()
    errorEffects.clear()
    owner.killSubscriptions()
  }

  it("tapEach runs callback for every event on a stream") {

    val bus = new EventBus[Int]

    val stream = bus.events.tapEach { v => tapEffects += Effect("tap", v) }

    // Laziness: the callback does not run until there is an observer

    bus.writer.onNext(1)

    tapEffects shouldBe mutable.Buffer()

    stream.addObserver(Observer(effects += Effect("sub", _)))

    bus.writer.onNext(2)
    bus.writer.onNext(3)

    tapEffects shouldBe mutable.Buffer(
      Effect("tap", 2),
      Effect("tap", 3)
    )
    // tapEach passes the original value through unchanged
    effects shouldBe mutable.Buffer(
      Effect("sub", 2),
      Effect("sub", 3)
    )
    errorEffects shouldBe mutable.Buffer()
  }

  it("tapEach passes errors through without running the callback") {

    val bus = new EventBus[Int]

    val stream = bus.events.tapEach { v => tapEffects += Effect("tap", v) }

    stream.addObserver(Observer.withRecover(
      effects += Effect("sub", _),
      err => errorEffects += Effect("sub-err", err)
    ))

    bus.writer.onError(err1)

    tapEffects shouldBe mutable.Buffer()
    effects shouldBe mutable.Buffer()
    errorEffects shouldBe mutable.Buffer(
      Effect("sub-err", err1)
    )
  }

  it("tapEach exceptions are emitted as errors") {

    val bus = new EventBus[Int]

    val stream = bus.events.tapEach { v =>
      tapEffects += Effect("tap", v)
      if (v < 0) throw err1
    }

    stream.addObserver(Observer.withRecover(
      effects += Effect("sub", _),
      err => errorEffects += Effect("sub-err", err)
    ))

    bus.writer.onNext(-1)
    bus.writer.onNext(2)

    tapEffects shouldBe mutable.Buffer(
      Effect("tap", -1),
      Effect("tap", 2)
    )
    effects shouldBe mutable.Buffer(
      Effect("sub", 2)
    )
    errorEffects shouldBe mutable.Buffer(
      Effect("sub-err", err1)
    )
  }

  it("tapEach runs callback on a signal's current value and updates") {

    val myVar = Var(1)

    val signal = myVar.signal.tapEach { v => tapEffects += Effect("tap", v) }

    signal.addObserver(Observer(effects += Effect("sub", _)))

    // Callback runs for the initial (current) value on subscription

    tapEffects shouldBe mutable.Buffer(
      Effect("tap", 1)
    )
    effects shouldBe mutable.Buffer(
      Effect("sub", 1)
    )

    myVar.set(2)
    myVar.set(3)

    tapEffects shouldBe mutable.Buffer(
      Effect("tap", 1),
      Effect("tap", 2),
      Effect("tap", 3)
    )
    effects shouldBe mutable.Buffer(
      Effect("sub", 1),
      Effect("sub", 2),
      Effect("sub", 3)
    )
  }

  it("tapEachError runs callback for every error on a stream, without affecting propagation") {

    val bus = new EventBus[Int]

    val stream = bus.events.tapEachError { err => tapErrorEffects += Effect("tap-err", err) }

    stream.addObserver(Observer.withRecover(
      effects += Effect("sub", _),
      err => errorEffects += Effect("sub-err", err)
    ))

    // Values pass through untouched, and the callback is not run for them

    bus.writer.onNext(1)

    tapErrorEffects shouldBe mutable.Buffer()
    effects shouldBe mutable.Buffer(Effect("sub", 1))
    errorEffects shouldBe mutable.Buffer()

    effects.clear()

    // Errors trigger the callback, but still propagate downstream unchanged

    bus.writer.onError(err1)
    bus.writer.onError(err2)

    tapErrorEffects shouldBe mutable.Buffer(
      Effect("tap-err", err1),
      Effect("tap-err", err2)
    )
    effects shouldBe mutable.Buffer()
    errorEffects shouldBe mutable.Buffer(
      Effect("sub-err", err1),
      Effect("sub-err", err2)
    )
  }

  it("tapEachError callback runs exactly once per error") {

    val bus = new EventBus[Int]

    var callCount = 0

    val stream = bus.events.tapEachError { _ => callCount += 1 }

    stream.addObserver(Observer.withRecover(
      effects += Effect("sub", _),
      err => errorEffects += Effect("sub-err", err)
    ))

    bus.writer.onError(err1)

    callCount shouldBe 1
    errorEffects shouldBe mutable.Buffer(
      Effect("sub-err", err1)
    )
  }

  it("tapEachError runs callback for a signal's error updates") {

    val myVar = Var(1)

    val signal = myVar.signal.tapEachError { err => tapErrorEffects += Effect("tap-err", err) }

    signal.addObserver(Observer.withRecover(
      effects += Effect("sub", _),
      err => errorEffects += Effect("sub-err", err)
    ))

    tapErrorEffects shouldBe mutable.Buffer()
    effects shouldBe mutable.Buffer(Effect("sub", 1))

    effects.clear()

    myVar.setError(err1)

    tapErrorEffects shouldBe mutable.Buffer(
      Effect("tap-err", err1)
    )
    effects shouldBe mutable.Buffer()
    errorEffects shouldBe mutable.Buffer(
      Effect("sub-err", err1)
    )
  }

  for (isSignal <- List(false, true)) {
    val kind = if (isSignal) "signal" else "stream"

    def makeSource(v: Var[Int]): Observable[Int] = {
      if (isSignal) v.signal else v.signal.updates
    }

    it(s"tapEachError on a $kind: if the callback throws, both errors are emitted as one") {

      val log = new Log
      val v = Var(1)
      val parentError = ExpectedError("parent")
      val callbackError = ExpectedError("callback")
      val observable = makeSource(v).tapEachError { err =>
        log += s"tap $err"
        throw callbackError
      }
      observable.addObserver(Observer.fromTry { case value => log += value.toString })
      assert(log.flush() == (if (isSignal) "Success(1)" else "-"))

      v.setError(parentError)
      assert(log.flush() == s"tap $parentError, ${Failure(ErrorHandlingError(error = callbackError, cause = parentError))}")

      v.set(2)
      assert(log.flush() == "Success(2)")
    }

    it(s"tapEachTry runs callback once for every event and error on a $kind, without affecting propagation") {

      val log = new Log
      val v = Var(1)
      val observable = makeSource(v).tapEachTry { value => log += s"tap $value" }
      assert(log.flush() == "-")

      observable.addObserver(log.observer("obs"))
      assert(log.flush() == (if (isSignal) "tap Success(1), obs: 1" else "-"))

      v.set(2)
      assert(log.flush() == "tap Success(2), obs: 2")

      v.setError(ExpectedError("bad"))
      assert(log.flush() == s"tap ${Failure(ExpectedError("bad"))}, obs: ERR bad")

      v.set(3)
      assert(log.flush() == "tap Success(3), obs: 3")
    }

    it(s"tapEachTry on a $kind: exceptions are emitted as errors, and don't run the callback again") {

      val log = new Log
      val v = Var(1)
      val parentError = ExpectedError("parent")
      val callbackError = ExpectedError("callback")
      val observable = makeSource(v).tapEachTry { value =>
        log += s"tap ${value.isSuccess}"
        if (value != Success(1)) throw callbackError
      }
      observable.addObserver(Observer.fromTry { case value => log += value.toString })
      log.flush()

      v.set(2)
      assert(log.flush() == s"tap true, ${Failure(callbackError)}")

      v.setError(parentError)
      assert(log.flush() == s"tap false, ${Failure(ErrorHandlingError(error = callbackError, cause = parentError))}")

      v.set(1)
      assert(log.flush() == "tap true, Success(1)")
    }
  }

  it("tapEachError runs callback for a signal's initial error, and again only when it updates") {

    val log = new Log
    val v = Var.fromTry[Int](Failure(ExpectedError("initial")))
    val signal = v.signal.tapEachError { err => log += s"tap $err" }
    assert(log.flush() == "-")

    signal.addObserver(log.observer("obs1"))
    assert(log.flush() == s"tap ${ExpectedError("initial")}, obs1: ERR initial")

    signal.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: ERR initial")

    // Restarted without any updates
    owner.killSubscriptions()
    signal.addObserver(log.observer("obs3"))
    assert(log.flush() == "obs3: ERR initial")

    v.setError(ExpectedError("next"))
    assert(log.flush() == s"tap ${ExpectedError("next")}, obs3: ERR next")
  }
}
