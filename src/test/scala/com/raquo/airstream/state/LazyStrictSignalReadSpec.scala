package com.raquo.airstream.state

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{Observer, Signal}
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, TestableOwner}
import com.raquo.airstream.fixtures.Log.show
import com.raquo.airstream.ownership.Subscription

import scala.util.{Failure, Success}

/** Reading a running strict signal while its parent's event is on its way to it must return
  * the up-to-date value, and must not affect what the signal emits after that.
  *
  * In these tests, external observers of `sourceVar.signal` run before the signals derived
  * from it get the event, because external observers are called before internal ones.
  */
class LazyStrictSignalReadSpec extends UnitSpec with FailOnUnhandledErrors {

  /** Run `f` on every update of the signal, but not on its initial value */
  private def onUpdate[A](signal: Signal[A])(f: => Unit)(implicit owner: TestableOwner): Subscription = {
    var isInitial = true
    val sub = signal.addObserver(Observer.fromTry { case _ => if (!isInitial) f })
    isInitial = false
    sub
  }

  it("distinct: now() does not make observers miss the update") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val signal = sourceVar.signal.distinct
    signal.addObserver(log.observer("obs"))
    onUpdate(sourceVar.signal)(log += s"now: ${signal.now()}")
    assert(log.flush() == "obs: 1")

    sourceVar.set(2)
    assert(log.flush() == "now: 2, obs: 2")
    sourceVar.set(2)
    assert(log.flush() == "now: 2")
    sourceVar.set(1)
    assert(log.flush() == "now: 1, obs: 1")
    assert(signal.now() == 1)
  }

  it("distinct Var: now() does not make observers miss the update") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val distinctVar = sourceVar.distinctBy(_ % 10)
    distinctVar.signal.addObserver(log.observer("obs"))
    onUpdate(sourceVar.signal)(log += s"now: ${distinctVar.now()}")
    assert(log.flush() == "obs: 1")

    sourceVar.set(2)
    assert(log.flush() == "now: 2, obs: 2")
    sourceVar.set(12) // Skipped, so it must not be used as the current value either
    assert(log.flush() == "now: 2")
    distinctVar.set(3)
    assert(log.flush() == "now: 3, obs: 3")
  }

  it("distinct: adding an observer does not make other observers miss the update") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val signal = sourceVar.signal.distinct
    signal.addObserver(log.observer("obs1"))
    var sub2: Subscription = null
    onUpdate(sourceVar.signal) {
      if (sub2 == null) sub2 = signal.addObserver(log.observer("obs2"))
    }
    assert(log.flush() == "obs1: 1")

    // #TODO[Bug] `obs2` should get 2 only once: as its initial value. But it's added
    //  while the signal's update is on its way, so it also gets that. This affects all
    //  signals.
    sourceVar.set(2)
    withClue("[known bug] ") {
      assert(log.flush() == "obs2: 2, obs1: 2, obs2: 2")
    }
    sourceVar.set(3)
    assert(log.flush() == "obs1: 3, obs2: 3")
  }

  it("distinct: if the callback throws, observers get the error, not the parent's value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val signal = sourceVar.signal.distinctBy { v =>
      if (v < 0) throw ExpectedError(s"key($v)") else v
    }
    signal.addObserver(log.observer("obs"))
    onUpdate(sourceVar.signal)(log += s"now: ${show(signal.tryNow())}")
    assert(log.flush() == "obs: 1")

    sourceVar.set(-1)
    assert(log.flush() == "now: ERR key(-1), obs: ERR key(-1)")
    sourceVar.set(-2) // Always distinct, because it comes after an error
    assert(log.flush() == "now: -2, obs: -2")
    sourceVar.set(3)
    assert(log.flush() == "now: ERR key(-2), obs: ERR key(-2)")
    sourceVar.set(3)
    assert(log.flush() == "now: 3, obs: 3")
    sourceVar.set(3)
    assert(log.flush() == "now: 3")
  }

  it("scanLeft: now() does not process the update twice") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val signal = sourceVar.signal.reduceLeft[Int](_ + _)
    signal.addObserver(log.observer("obs"))
    onUpdate(sourceVar.signal)(log += s"now: ${signal.now()}, ${signal.now()}")
    assert(log.flush() == "obs: 1")

    sourceVar.set(2)
    assert(log.flush() == "now: 3, 3, obs: 3")
    sourceVar.set(2)
    assert(log.flush() == "now: 5, 5, obs: 5")
    assert(signal.now() == 5)
  }

  it("scanLeft: an error does not affect the last good value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val signal = sourceVar.signal.reduceLeft[Int] { (acc, v) =>
      if (v < 0) throw ExpectedError(s"add($v)") else acc + v
    }
    signal.addObserver(log.observer("obs"))
    onUpdate(sourceVar.signal)(log += s"now: ${show(signal.tryNow())}")
    assert(log.flush() == "obs: 1")

    sourceVar.set(-1)
    assert(log.flush() == "now: ERR add(-1), obs: ERR add(-1)")
    sourceVar.set(2)
    assert(log.flush() == "now: 3, obs: 3")
  }

  it("recoverIgnoreErrors: now() returns the previous value for ignored errors") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val signal = sourceVar.signal.recoverIgnoreErrors.reduceLeft[Int](_ + _)
    signal.addObserver(log.observer("obs"))
    onUpdate(sourceVar.signal)(log += s"now: ${show(signal.tryNow())}")
    assert(log.flush() == "obs: 1")

    sourceVar.setTry(Failure(ExpectedError("E")))
    assert(log.flush() == "now: 1")
    sourceVar.set(2)
    assert(log.flush() == "now: 3, obs: 3")
  }

  it("chain of derived signals") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val mapped = sourceVar.signal.map(_ * 10)
    val distinct = mapped.distinct
    val sum = distinct.reduceLeft[Int](_ + _)
    distinct.addObserver(log.observer("distinct"))
    sum.addObserver(log.observer("sum"))
    onUpdate(sourceVar.signal) {
      log += s"now: ${sum.now()}, ${distinct.now()}, ${mapped.now()}"
    }
    assert(log.flush() == "distinct: 10, sum: 10")

    sourceVar.set(2)
    assert(log.flush() == "now: 30, 20, 20, distinct: 20, sum: 30")
    sourceVar.set(2)
    assert(log.flush() == "now: 30, 20, 20")
    sourceVar.set(3)
    assert(log.flush() == "now: 60, 30, 30, distinct: 30, sum: 60")
  }

  it("a signal without observers does not process an update of its running parent twice") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val mapped = sourceVar.signal.map(_ * 10)
    val sum = mapped.reduceLeft[Int](_ + _) // No observers
    mapped.addObserver(log.observer("mapped"))
    onUpdate(sourceVar.signal)(log += s"sum: ${sum.now()}")
    assert(sum.now() == 10)
    assert(log.flush() == "mapped: 10")

    sourceVar.set(2)
    assert(log.flush() == "sum: 30, mapped: 20")
    assert(sum.now() == 30)
    sourceVar.set(2)
    assert(log.flush() == "sum: 50, mapped: 20")
    assert(sum.now() == 50)
  }

  it("the same error instance emitted twice is still two updates") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val distinct = sourceVar.signal.distinct // Errors are always distinct
    val count = distinct.foldLeftRecover[Int](_ => Success(1))((acc, _) => acc.map(_ + 1)) // No observers
    val error = Failure(ExpectedError("E"))
    distinct.addObserver(log.observer("distinct"))
    onUpdate(sourceVar.signal)(log += s"now: ${show(distinct.tryNow())}")
    assert(count.now() == 1)
    assert(log.flush() == "distinct: 1")

    sourceVar.setTry(error)
    assert(log.flush() == "now: ERR E, distinct: ERR E")
    assert(count.now() == 2)
    sourceVar.setTry(error)
    assert(log.flush() == "now: ERR E, distinct: ERR E")
    assert(count.now() == 3)
  }

  it("signal is stopped and restarted after a read") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val signal = sourceVar.signal.reduceLeft[Int](_ + _)
    val sub = signal.addObserver(log.observer("obs1"))
    onUpdate(sourceVar.signal) {
      log += s"now: ${signal.now()}"
      if (!sub.isKilled) sub.kill()
    }
    assert(log.flush() == "obs1: 1")

    sourceVar.set(2)
    assert(log.flush() == "now: 3")
    assert(signal.now() == 3)
    signal.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: 3")
    sourceVar.set(3)
    assert(log.flush() == "now: 6, obs2: 6")
  }

  it("signal is stopped while the parent is emitting, and then read") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val mapped = sourceVar.signal.map(_ * 10)
    val signal = mapped.reduceLeft[Int](_ + _)
    val sub = signal.addObserver(log.observer("obs1"))
    onUpdate(sourceVar.signal) {
      if (!sub.isKilled) sub.kill()
      log += s"now: ${signal.now()}"
    }
    assert(log.flush() == "obs1: 10")

    sourceVar.set(2)
    assert(log.flush() == "now: 30")
    assert(signal.now() == 30)
    signal.addObserver(log.observer("obs2"))
    assert(log.flush() == "obs2: 30")
    sourceVar.set(3)
    assert(log.flush() == "now: 60, obs2: 60")
  }

  it("split: now() of a distinct child signal does not make its observers miss the update") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(List((1, "a")))
    var child: StrictSignal[(Int, String)] = null
    sourceVar.signal
      .splitSeq(_._1) { s =>
        child = s
        s.addObserver(log.observer("child"))
        // Runs before `child.distinct` gets the event
        onUpdate(s)(log += s"now: ${distinctChild.now()}")
        lazy val distinctChild = s.distinct
        distinctChild.addObserver(log.observer("distinct"))
        s.key
      }
      .addObserver(Observer.empty)
    assert(log.flush() == "child: (1,a), distinct: (1,a)")

    sourceVar.set(List((1, "b")))
    assert(log.flush() == "child: (1,b), now: (1,b), distinct: (1,b)")
    assert(child.tryNow() == Success((1, "b")))
  }

  it("each update is processed once, and now() returns the instance that is then emitted") {
    implicit val owner: TestableOwner = new TestableOwner
    val sourceVar = Var(1)
    var numCalls = 0
    var emitted: AnyRef = null
    var read: AnyRef = null
    val mapped = sourceVar.signal.map { _ =>
      numCalls += 1
      new Object
    }
    val child = mapped.map(identity) // No observers
    mapped.addObserver(Observer(emitted = _))
    onUpdate(sourceVar.signal) { read = child.now() }
    assert(numCalls == 1)

    sourceVar.set(2)
    assert(numCalls == 2)
    assert(read eq emitted)
    assert(child.now() eq emitted)
    assert(mapped.now() eq emitted)
  }

  it("scanLeft: started while the parent is emitting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val signal = sourceVar.signal.reduceLeft[Int](_ + _)
    var sub: Subscription = null
    assert(signal.now() == 1)
    onUpdate(sourceVar.signal) {
      if (sub == null) sub = signal.addObserver(log.observer("obs"))
    }

    sourceVar.set(2)
    assert(log.flush() == "obs: 3")
    assert(signal.now() == 3)
    sourceVar.set(3)
    assert(log.flush() == "obs: 6")
  }

  it("scanLeft: started while the parent's running parent is emitting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(1)
    val mapped = sourceVar.signal.map(_ * 10)
    val signal = mapped.reduceLeft[Int](_ + _)
    var sub: Subscription = null
    mapped.addObserver(log.observer("mapped"))
    assert(signal.now() == 10)
    assert(log.flush() == "mapped: 10")
    onUpdate(sourceVar.signal) {
      if (sub == null) sub = signal.addObserver(log.observer("obs"))
    }

    sourceVar.set(2)
    assert(log.flush() == "obs: 30, mapped: 20")
    assert(signal.now() == 30)
    sourceVar.set(3)
    assert(log.flush() == "mapped: 30, obs: 60")
  }

  it("recoverIgnoreErrors: ignored errors are not updates, even without observers") {
    val sourceVar = Var(1)
    val signal = sourceVar.signal.recoverIgnoreErrors.reduceLeft[Int](_ + _)
    assert(signal.now() == 1)

    sourceVar.setTry(Failure(ExpectedError("E")))
    assert(signal.now() == 1)
    sourceVar.set(2)
    assert(signal.now() == 3)
  }

  it("recover: an error that was not ignored is an update, even if it's the same instance") {
    val sourceVar = Var(1)
    val error = Failure(ExpectedError("E"))
    val count = sourceVar.signal
      .recover { case err if err.getMessage == "ignored" => None }
      .foldLeftRecover[Int](_ => Success(1))((acc, _) => acc.map(_ + 1))
    assert(count.now() == 1)

    sourceVar.setTry(error)
    assert(count.now() == 2)
    sourceVar.setTry(Failure(ExpectedError("ignored")))
    assert(count.now() == 2)
    sourceVar.setTry(error)
    assert(count.now() == 3)
    sourceVar.setTry(error)
    assert(count.now() == 4)
  }
}
