package com.raquo.airstream.combine

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observable, Signal}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{Log, TestableOwner}
import com.raquo.airstream.state.Var
import com.raquo.ew.JsArray

import scala.util.{Failure, Success}

/** Errors that are thrown by the callbacks of `combineWithFn` and similar */
class CombineErrorSpec extends UnitSpec {

  private class Context {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val bus = new EventBus[Int]
    val number: Signal[Int] = bus.events.startWith(1)
    val ten: Var[Int] = Var(10)

    def sum(a: Int, b: Int): Int = {
      log += s"sum-$a-$b"
      if (a < 0) throw new Exception(s"sum error $a") else a + b
    }

    def sumArray(arr: JsArray[Int]): Int = sum(arr(0), arr(1))
  }

  private def testCallbackThrows(
    name: String,
    initial: Option[(String, String)]
  )(
    combine: Context => Observable[Int]
  ): Unit = {

    it(s"$name: callback throws, emits the error, and other combined observables get the event") {
      val ctx = new Context
      import ctx._

      // `product` has more steps between it and `bus`, so it always emits after `sum`.
      // Otherwise, `sum` could not prevent it from emitting.
      val product = bus.events.map(identity).map(identity).combineWithFn(bus.events)(_ * _)
      combine(ctx).addObserver(log.observer("sum"))
      product.addObserver(log.observer("product"))
      assert(log.flush() == initial.fold("-")(i => s"${i._1}, sum: ${i._2}"))

      bus.emit(2)
      assert(log.flush() == "sum-2-10, sum: 12, product: 4")

      bus.emit(-3)
      assert(log.flush() == "sum--3-10, sum: ERR sum error -3, product: 9")

      bus.emit(4)
      assert(log.flush() == "sum-4-10, sum: 14, product: 16")

      owner.killSubscriptions()
      bus.emit(5)
      assert(log.flush() == "-")
    }
  }

  testCallbackThrows("streams, combineWithFn", initial = None) { c =>
    c.bus.events.combineWithFn(c.bus.events.mapTo(10))(c.sum)
  }

  testCallbackThrows("signals, combineWithFn", initial = Some(("sum-1-10", "11"))) { c =>
    c.number.combineWithFn(c.ten)(c.sum)
  }

  testCallbackThrows("streams, SampleCombineStreamN", initial = None) { c =>
    new SampleCombineStreamN[Int, Int](c.bus.events, JsArray(c.ten.signal), c.sumArray)
  }

  testCallbackThrows("signals, SampleCombineSignalN", initial = Some(("sum-1-10", "11"))) { c =>
    new SampleCombineSignalN[Int, Int](c.number, JsArray(c.ten.signal), c.sumArray)
  }

  List[(String, Context => (Signal[Int], Signal[Int]) => Signal[Int])](
    ("combineWithFn", c => (a, b) => a.combineWithFn(b)(c.sum)),
    ("SampleCombineSignalN", c => (a, b) => new SampleCombineSignalN[Int, Int](a, JsArray(b), c.sumArray))
  ).foreach { case (name, makeCombine) =>

    it(s"signals, $name: callback throws when the signal is restarted, emits the error") {
      val ctx = new Context
      import ctx._
      val a = Var(1)
      val combined = makeCombine(ctx)(a.signal, ten.signal)

      combined.addObserver(log.observer("obs1"))
      assert(log.flush() == "sum-1-10, obs1: 11")

      owner.killSubscriptions()
      a.set(-2)
      assert(log.flush() == "-")

      // Started by another observable, not directly by `addObserver`
      combined.map(_ * 100).addObserver(log.observer("mapped"))
      assert(log.flush() == "sum--2-10, mapped: ERR sum error -2")

      // Its value is the error now. The callback doesn't run again for the same values.
      combined.addObserver(log.observer("obs2"))
      assert(log.flush() == "obs2: ERR sum error -2")

      a.set(3)
      assert(log.flush() == "sum-3-10, obs2: 13, mapped: 1300")

      // It doesn't observe its parents anymore
      owner.killSubscriptions()
      a.set(4)
      assert(log.flush() == "-")
    }

    it(s"signals, $name: callback throws when calculating the initial value, emits the error") {
      val ctx = new Context
      import ctx._
      val a = Var(-1)
      val combined = makeCombine(ctx)(a.signal, ten.signal)

      combined.addObserver(log.observer("obs"))
      assert(log.flush() == "sum--1-10, obs: ERR sum error -1")

      a.set(2)
      assert(log.flush() == "sum-2-10, obs: 12")
    }
  }

  it("signals, combineWithFn: callback's error is emitted as is, but parents' errors are wrapped in CombinedError") {
    val ctx = new Context
    import ctx._
    val parentError = new Exception("parent error")
    val a = Var(1)
    val combined = a.signal.combineWithFn(ten)(sum)

    combined
      .recover { case err if err.getMessage == "sum error -2" => Some(0) }
      .addObserver(log.observer("obs"))
    assert(log.flush() == "sum-1-10, obs: 11")

    a.set(-2)
    assert(log.flush() == "sum--2-10, obs: 0")

    // The callback isn't called then
    a.setError(parentError)
    assert(log.flush() == "obs: ERR CombinedError: Exception: parent error")
  }

  it("tupleCombinator: callback throws, returns the error") {
    val err = new Exception("error")
    val divide = CombineObservable.tupleCombinator[Int, Int, Int]((a, b) => if (b == 0) throw err else a / b) _
    assert(divide(Success(6), Success(2)) == Success(3))
    assert(divide(Success(6), Success(0)) == Failure(err))
  }
}
