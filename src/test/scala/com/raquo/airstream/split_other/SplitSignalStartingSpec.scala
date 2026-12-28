package com.raquo.airstream.split_other

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{BaseObservable, Observer, Signal}
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedSignal, TestableOwner}
import com.raquo.airstream.split.{DuplicateKeysConfig, KeyedStrictSignal}
import com.raquo.airstream.state.Var

/** `SplitSignal` keeps its child signals running, even if nobody observes them. These
  * tests check that it starts observing each of them once, at the right time, and that it
  * stops all of them.
  */
class SplitSignalStartingSpec extends UnitSpec with FailOnUnhandledErrors {

  it("new observer of a restarted split signal can read the latest values of child signals") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = Var(List(1 -> "a"))
    val split = source.signal.splitSeq(_._1)(identity)

    val sub = split.foreach(children => log += s"obs1: ${children.map(_.now())}")
    assert(log.flush() == "obs1: List((1,a))")
    sub.kill()

    source.set(List(1 -> "b"))
    split.foreach(children => log += s"obs2: ${children.map(_.now())}")
    assert(log.flush() == "obs2: List((1,b))")
  }

  it("duplicate keys: source stops when the split signal is stopped") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedSignal("src", log)
    val split = source.observable
      .map(v => List(v, v))
      .splitSeq(identity, duplicateKeys = DuplicateKeysConfig.noWarnings)(_.key)

    for (startIndex <- 1 to 2) {
      val sub = split.addObserver(log.observer("obs"))
      assert(log.flush() == s"obs: List(0, 0), src-start-$startIndex")

      sub.kill()
      assert(log.flush() == s"src-stop-$startIndex")
    }
  }

  it("render callback observes the split signal while it's restarting: source stops when it's stopped") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedSignal("src", log)
    var isNested = false
    lazy val split: Signal[List[Int]] = {
      source.observable.map(v => if (v == 0) List(0) else List(0, 1, 2)).splitSeq(identity) { child =>
        if (child.key == 1 && !isNested) {
          isNested = true
          split.addObserver(log.observer("nested"))
        }
        child.key
      }
    }

    val sub = split.addObserver(log.observer("obs1"))
    assert(log.flush() == "obs1: List(0), src-start-1")

    // Update the source while the split signal is stopped, so that it renders new items
    // when it's restarted
    source.observable.addObserver(Observer.empty)
    sub.kill()
    source.emit(1)
    assert(log.flush() == "-")

    // Ideally, `nested` would get the new list too. But it's added while the split signal
    // is still calculating it, so it can only get the old one.
    split.addObserver(log.observer("obs2"))
    withClue("[known limitation] ") {
      assert(log.flush() == "nested: List(0), obs2: List(0, 1, 2)")
    }

    owner.killSubscriptions()
    assert(log.flush() == "src-stop-1")
  }

  // The order is important here: users expect items to update in a predictable order.
  // After a restart, that's the order in which the split signal starts its child signals,
  // not the order in which they're observed. The keys are not sorted, and there are more
  // than a few of them, so that this fails if we use a map without a defined order.
  for (isReordered <- List(false, true)) {
    it(s"child signals update in the order in which their items were added, also after a restart (isReordered = $isReordered)") {
      val splitOwner: TestableOwner = new TestableOwner
      val childOwner: TestableOwner = new TestableOwner
      val log = new Log
      val keys = List(5, 30, 1, 17, 4, 2)
      val source = Var(keys.map(_ -> "a"))
      var children = List[KeyedStrictSignal[Int, (Int, String)]]()
      val split = source.signal.splitSeq(_._1) { child =>
        children = children :+ child
        child.key
      }

      def observeInReverse(): Unit = {
        children.reverse.foreach { child =>
          child.updates.foreach(v => log += s"${v._1}${v._2}")(childOwner)
        }
      }

      split.addObserver(Observer.empty)(splitOwner)
      observeInReverse()

      source.set(keys.map(_ -> "b"))
      withClue("order of child signals, first start: ") {
        assert(log.flush() == "5b, 30b, 1b, 17b, 4b, 2b")
      }

      childOwner.killSubscriptions()
      splitOwner.killSubscriptions()

      // If the list is reordered, the child signals keep their order, same as without a
      // restart.
      val nextKeys = if (isReordered) keys.sorted else keys
      source.set(nextKeys.map(_ -> "c"))
      split.addObserver(Observer.empty)(splitOwner)
      observeInReverse()
      assert(log.flush() == "-")

      source.set(nextKeys.map(_ -> "d"))
      withClue("order of child signals, after a restart: ") {
        assert(log.flush() == "5d, 30d, 1d, 17d, 4d, 2d")
      }

      childOwner.killSubscriptions()
      splitOwner.killSubscriptions()
      assert(BaseObservable.numObservers(source.signal) == 0)
    }
  }

  // The new observer updates the source, but that has to wait until the split signal is
  // done starting. So, no items are added or removed while it's starting.
  it("new observer replaces some items: they're replaced right after the split signal has started") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedSignal("src", log)
    // 0 -> items 0, 1; 1 -> items 1, 2, etc.
    val split = source.observable.map(v => List(v -> v, (v + 1) -> v)).splitSeq(_._1)(identity)

    source.observable.addObserver(Observer.empty)
    assert(log.flush() == "src-start-1")

    var isFirst = true
    split.foreach { children =>
      log += s"obs: ${children.map(_.key)}"
      if (isFirst) {
        isFirst = false
        source.emit(1)
        log += "emitted"
      }
    }
    assert(log.flush() == "obs: List(0, 1), emitted, obs: List(1, 2)")

    source.emit(2)
    assert(log.flush() == "obs: List(2, 3)")

    owner.killSubscriptions()
    assert(log.flush() == "src-stop-1")
  }

  /** Restarts the split signal when it has an error, but still has its old child signals.
    *
    * @param setError must update the source to something that `split` can't process
    */
  private def testRestartWithError(
    name: String
  )(
    setError: Var[List[(Int, String)]] => Unit
  )(
    expectedError: String
  ): Unit = {
    it(s"$name while the split signal is stopped: child signals are updated after it recovers") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val source = Var(List(1 -> "a", 2 -> "a"))
      var children = List[KeyedStrictSignal[Int, (Int, String)]]()
      val split = source.signal.splitSeq { v =>
        if (v._1 < 0) throw new Exception("key error") else v._1
      } { child =>
        children = children :+ child
        child.key
      }

      def childValues: String = children.map(_.now()._2).mkString(" ")

      split.addObserver(log.observer("obs1"))
      assert(log.flush() == "obs1: List(1, 2)")
      owner.killSubscriptions()

      setError(source)
      split.addObserver(log.observer("obs2"))
      assert(log.flush() == s"obs2: ERR $expectedError")

      // Same child signals, they're not rendered again
      source.set(List(1 -> "c", 2 -> "c"))
      assert(log.flush() == "obs2: List(1, 2)")
      assert(childValues == "c c")

      source.set(List(1 -> "d", 2 -> "d"))
      assert(log.flush() == "obs2: List(1, 2)")
      assert(childValues == "d d")

      owner.killSubscriptions()
      assert(children.map(BaseObservable.numObservers(_)) == List(0, 0))
      assert(BaseObservable.numObservers(source.signal) == 0)
    }
  }

  testRestartWithError("source gets an error")(
    _.setError(new Exception("source error"))
  )(expectedError = "source error")

  testRestartWithError("`key` function throws for the second item")(
    _.set(List(1 -> "b", -1 -> "b"))
  )(expectedError = "key error")

  it("`key` function throws while the split signal is starting") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val source = new LoggedSignal("src", log)
    val split = source.observable
      .map(v => List(v))
      .splitSeq(v => if (v == 0) throw new Exception("key error") else v)(_.key)

    split.addObserver(log.observer("obs"))
    assert(log.flush() == "obs: ERR key error, src-start-1")

    source.emit(1)
    assert(log.flush() == "obs: List(1)")

    owner.killSubscriptions()
    assert(log.flush() == "src-stop-1")
  }
}
