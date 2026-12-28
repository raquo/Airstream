package com.raquo.airstream.common

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{Observer, Signal}
import com.raquo.airstream.core.AirstreamError.InitialValueError
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, TestableOwner}
import com.raquo.airstream.map.MapSignal
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.{LazyStrictSignal, StrictSignal, Var}
import com.somebody.`else`.ExtensionSpec.{ExtSignal, ExtSignalFromStream}

import scala.collection.mutable
import scala.scalajs.js
import scala.util.{Failure, Success, Try}

/** Each update of the parent signal must be processed once, by whichever comes first: this
  * signal starting, or the parent's event. For strict signals, see `LazyStrictSignalReadSpec`.
  */
class SingleParentSignalSpec extends UnitSpec with FailOnUnhandledErrors {

  it("scanLeft: started while the parent is emitting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[Int]()
    val bus = new EventBus[Int]
    val signal = bus.events.startWith(1) // Not strict
    val sum = signal.reduceLeft[Int](_ + _)
    var sub: Subscription = null
    signal.foreach(v => if (v == 2) sub = sum.foreach(log += _))

    bus.emit(2)
    assert(log.toList == List(2))
    log.clear()
    bus.emit(3)
    assert(log.toList == List(5))
  }

  it("scanLeft: restarted while the parent is emitting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[String]()
    val bus = new EventBus[Int]
    val signal = bus.events.startWith(1)
    val sum = signal.reduceLeft[Int](_ + _)
    var sub: Subscription = null
    signal.foreach { v =>
      if (v == 2) {
        sub.kill()
        sub = sum.foreach(v => log += s"obs2: $v")
      }
    }
    sub = sum.foreach(v => log += s"obs1: $v")
    assert(log.toList == List("obs1: 1"))
    log.clear()

    bus.emit(2)
    assert(log.toList == List("obs2: 3"))
    log.clear()
    bus.emit(3)
    assert(log.toList == List("obs2: 6"))
  }

  it("scanLeft: restarting does not process the parent's initial value again") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[Int]()
    val signal = Signal.fromCustomSource[Int](
      initial = Success(1),
      start = (_, _, _, _) => (),
      stop = _ => ()
    )
    val sum = signal.foldLeft[Int](_ => 0)(_ + _)

    sum.foreach(log += _).kill()
    sum.foreach(log += _).kill()
    sum.foreach(log += _).kill()
    assert(log.toList == List(0, 0, 0))
  }

  it("scanLeft: read before it's started, processes the update that it missed once") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[Int]()
    val bus = new EventBus[Int]
    val source = bus.events.startWith(1, cacheInitialValue = true)
    val sum = source.reduceLeft[Int](_ + _)
    source.foreach(_ => ())
    assert(LazyStrictSignal(sum, "sum", ".strict").now() == 1)

    bus.emit(2)
    val sub = sum.foreach(log += _)
    assert(log.toList == List(3))
    log.clear()
    bus.emit(3)
    assert(log.toList == List(6))
    log.clear()
    sub.kill()
    sum.foreach(log += _)
    assert(log.toList == List(6))
  }

  it("split: a child signal that's read before it's started does not process its initial value again") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[String]()
    val sourceVar = Var(List(1))
    val signal = sourceVar.signal.splitSeq(identity, distinctOp = _.distinctTry((_, _) => false)) { child =>
      val count = child.scanLeftGenerated(_ => 1)((n, _) => n + 1)
      log += s"now: ${count.now()}"
      count.foreach(n => log += s"count: $n")
      child.key
    }
    signal.foreach(_ => ())
    assert(log.toList == List("now: 1", "count: 1"))
    log.clear()

    sourceVar.set(List(1))
    assert(log.toList == List("count: 2"))
    log.clear()
    sourceVar.set(List(1))
    assert(log.toList == List("count: 3"))
  }

  it("split: a child signal that's read in the callback, and started later, does not process its initial value again") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[String]()
    val counts = mutable.Buffer[Signal[Int]]()
    val sourceVar = Var(List(1))
    sourceVar.signal.splitSeq(identity, distinctOp = _.distinctTry((_, _) => false)) { child =>
      val count = child.scanLeftGenerated(_ => 1)((n, _) => n + 1)
      log += s"now: ${count.now()}"
      counts += count
      child.key
    }.foreach(_ => ())
    assert(log.toList == List("now: 1"))
    log.clear()

    counts.head.foreach(n => log += s"count: $n")
    assert(log.toList == List("count: 1"))
    log.clear()

    sourceVar.set(List(1))
    assert(log.toList == List("count: 2"))
    assert(counts.length == 1)
  }

  it("callback that reads its own signal gets the previous value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[String]()
    val sourceVar = Var(1)
    lazy val signal: StrictSignal[Int] = sourceVar.signal.map { v =>
      if (v != 1) log += s"prev: ${signal.now()}"
      v
    }
    signal.foreach(v => log += s"obs: $v")
    sourceVar.signal.foreach(v => if (v != 1) log += s"now: ${signal.now()}")
    assert(log.toList == List("obs: 1"))
    log.clear()

    sourceVar.set(2)
    assert(log.toList == List("prev: 1", "now: 2", "obs: 2"))
  }

  it("adding an observer does not make a running signal lose the parent's event") {
    // When `obs1` is removed while `child` is being added, `signal` keeps running,
    // because `child` is already observing it. The next observer must not call
    // `onWillStart` again.

    def test(signal: Signal[Int], source: Signal[Int], set: Int => Unit)(obs2Initial: Int): Unit = {
      implicit val owner: TestableOwner = new TestableOwner
      val log = mutable.Buffer[String]()
      val sub1 = signal.foreach(v => log += s"obs1: $v")
      signal.map(_ + 1).foreach { v =>
        log += s"child: $v"
        if (!sub1.isKilled) sub1.kill()
      }
      var sub2: Subscription = null
      source.foreach { v =>
        if (v == 2) sub2 = signal.foreach(v => log += s"obs2: $v")
      }
      assert(log.toList == List("obs1: 10", "child: 11"))
      log.clear()

      // #TODO[Bug] If `obs2` starts with 20, it should not get 20 again. But it's added
      //  while the signal's update is on its way, so it also gets that. This affects all
      //  signals.
      set(2)
      withClue(if (obs2Initial == 20) "[known bug] " else "") {
        assert(log.toList == List(s"obs2: $obs2Initial", "obs2: 20", "child: 21"))
      }
      log.clear()
      set(3)
      assert(log.toList == List("obs2: 30", "child: 31"))
    }

    val bus = new EventBus[Int]
    val regularSource = bus.events.startWith(1)
    // A running regular signal only updates when it gets the event
    test(regularSource.map(_ * 10), regularSource, bus.emit(_))(obs2Initial = 10)

    val sourceVar = Var(1)
    // A strict signal has the new value as soon as `obs2` reads it
    test(sourceVar.signal.map(_ * 10), sourceVar.signal, sourceVar.set)(obs2Initial = 20)
  }

  it("events do not read the parent again") {
    // In a chain of strict signals, each read goes all the way up to the first signal.
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[Int]()
    var numReads = 0
    val sourceVar = Var(1)
    val source = new MapSignal[Int, Int](sourceVar.signal, identity, recover = None) {
      override protected[airstream] def tryNow(): Try[Int] = {
        numReads += 1
        super.tryNow()
      }
    }
    val signal = LazyStrictSignal(source, "source", ".strict")
      .map(_ + 1)
      .distinct
      .reduceLeft[Int]((_, v) => v)
      .recoverIgnoreErrors
      .debugSpyEvents(_ => ())
      .map(_ + 1)
    signal.foreach(log += _)
    assert(log.toList == List(3))
    log.clear()
    numReads = 0

    sourceVar.set(2)
    assert(log.toList == List(4))
    assert(numReads == 0)
    assert(signal.now() == 4)
    assert(numReads == 1)
  }

  it("recoverIgnoreErrors: the initial value can't be ignored") {
    implicit val owner: TestableOwner = new TestableOwner
    val error = ExpectedError("initial")
    val sourceVar = Var.fromTry[Int](Failure(error))

    def test(signal: Signal[Int]): Unit = {
      val log = mutable.Buffer[Try[Int]]()
      sourceVar.setTry(Failure(error))
      signal.addObserver(Observer.fromTry { case v => log += v })
      assert(log.toList == List(Failure(InitialValueError(error))))
      log.clear()

      sourceVar.setTry(Failure(ExpectedError("ignored")))
      assert(log.toList == Nil)
      sourceVar.set(2)
      assert(log.toList == List(Success(2)))
    }

    test(sourceVar.signal.recoverIgnoreErrors) // Strict
    test(sourceVar.signal.updates.startWithTry(sourceVar.tryNow()).recoverIgnoreErrors)
  }

  it("split: started while the parent is emitting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[String]()
    val sourceVar = Var(List(1))
    val signal = sourceVar.signal.splitSeq(identity) { child =>
      log += s"render: ${child.key}"
      s"#${child.key}"
    }
    var sub: Subscription = null
    sourceVar.signal.foreach { v =>
      if (v.size == 2) sub = signal.foreach(v => log += s"obs: ${v.mkString(", ")}")
    }
    assert(log.toList == Nil)

    sourceVar.set(List(1, 2))
    assert(log.toList == List("render: 1", "render: 2", "obs: #1, #2"))
    log.clear()
    sourceVar.set(List(1, 2, 3))
    assert(log.toList == List("render: 3", "obs: #1, #2, #3"))
  }

  it("updates: started while the parent is emitting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[Int]()
    val sourceVar = Var(1)
    val updates = sourceVar.signal.map(_ * 10).updates
    var sub: Subscription = null
    sourceVar.signal.foreach(v => if (v == 2) sub = updates.foreach(log += _))

    // The mapped signal already had this value when it started, so it's not an update
    sourceVar.set(2)
    assert(log.toList == Nil)
    sourceVar.set(3)
    assert(log.toList == List(30))
  }

  it("custom signals emit each event once") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[Int]()
    val sourceVar = Var(1)
    val signal = new ExtSignal[Int, Int](sourceVar.signal, _ * 10)
    val sub1 = signal.foreach(log += _)
    sourceVar.set(2)
    sourceVar.set(3)
    assert(log.toList == List(10, 20, 30))
    log.clear()

    sub1.kill()
    sourceVar.set(4)
    assert(log.toList == Nil)
    signal.foreach(log += _)
    assert(log.toList == List(40))
    sourceVar.set(5)
    assert(log.toList == List(40, 50))
  }

  it("custom signals with a stream parent") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[Int]()
    val bus = new EventBus[Int]
    val signal = new ExtSignalFromStream[Int, Int](bus.events, initial = 0, _ * 10)
    val sub1 = signal.foreach(log += _)
    bus.emit(1)
    assert(log.toList == List(0, 10))
    log.clear()

    sub1.kill()
    bus.emit(2)
    assert(log.toList == Nil)
    signal.foreach(log += _)
    assert(log.toList == List(10))
    bus.emit(3)
    assert(log.toList == List(10, 30))
  }

  it("custom signals can ignore updates, but not the initial value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = mutable.Buffer[Int]()
    val sourceVar = Var(1)
    val prevValues = mutable.Buffer[Try[Int]]()
    val signal = new ExtSignal[Int, Int](sourceVar.signal, _ * 10) {
      override protected def nextValueFromParent(
        lastSeenCurrentValue: Try[Int],
        parentValue: Try[Int]
      ): js.UndefOr[Try[Int]] = {
        prevValues += lastSeenCurrentValue
        if (parentValue.toOption.exists(_ % 2 != 0)) js.undefined else valueFromParent(parentValue)
      }
    }
    val sub1 = signal.foreach(log += _)
    assert(log.toList == List(10))
    assert(prevValues.toList == Nil)
    log.clear()

    sourceVar.set(2)
    sourceVar.set(3)
    sourceVar.set(4)
    assert(log.toList == List(20, 40))
    assert(prevValues.toList == List(Success(10), Success(20), Success(20)))
    log.clear()
    prevValues.clear()

    sub1.kill()
    sourceVar.set(5)
    signal.foreach(log += _)
    assert(log.toList == List(40))
    assert(prevValues.toList == List(Success(40)))
  }
}
