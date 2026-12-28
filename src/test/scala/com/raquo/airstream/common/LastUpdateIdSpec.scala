package com.raquo.airstream.common

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{Observable, Observer, Signal, Transaction}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, Log, TestableOwner}
import com.raquo.airstream.map.MapSignal
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.{LazyStrictSignal, StrictSignal, Val, Var}

import scala.collection.mutable
import scala.util.{Success, Try}

/** Observables that depend on a signal remember which of its updates they've used, by its
  * `lastUpdateId`. The saved ID must always belong to the value that they've used,
  * otherwise they miss updates, or process the same update twice.
  *
  * See also: `SingleParentSignalSpec`, `StreamFromSignalSpec`, `SwitchSignalTimingSpec`.
  */
class LastUpdateIdSpec extends UnitSpec with FailOnUnhandledErrors {

  private class Fixture {

    implicit val owner: TestableOwner = new TestableOwner

    val log: Log = new Log

    def start[A](name: String, observable: Observable[A]): Subscription = {
      observable.addObserver(log.observer(name))
    }
  }

  private def strict[A](signal: Signal[A]): StrictSignal[A] = {
    LazyStrictSignal(signal, "signal", ".strict")
  }

  private def custom(value: => Int): Signal[Int] = Signal.fromCustomSource[Int](
    initial = Success(value),
    start = (_, _, _, _) => (),
    stop = _ => ()
  )

  // -- `split` child signals --

  for (isRead <- List(false, true)) {
    it(s"split: child signal that's restarted after its key was removed keeps its last value (isRead = $isRead)") {
      val f = new Fixture
      import f._
      val items = Var(List(1 -> "a"))
      val children = mutable.Buffer[StrictSignal[(Int, String)]]()
      items.signal.splitSeq(_._1) { child =>
        if (isRead) assert(child.now() == (1 -> "a"))
        children += child
        child.key
      }.foreach(_ => ())
      val child = children.head

      val sub = start("obs1", child)
      assert(log.flush() == "obs1: (1,a)")

      items.set(List(1 -> "b"))
      assert(log.flush() == "obs1: (1,b)")

      items.set(Nil)
      assert(log.flush() == "-")

      sub.kill()
      start("obs2", child)
      assert(log.flush() == "obs2: (1,b)")
      assert(child.now() == (1 -> "b"))
      assert(children.length == 1)
    }
  }

  // The render callback updates the source, so the items that are being rendered are
  // already outdated by the time that the callback returns.
  it("split: callback that updates the source while the signal is being read") {
    val f = new Fixture
    import f._
    val items = Var(List(1 -> "a", 2 -> "a"))
    val children = mutable.Buffer[StrictSignal[(Int, String)]]()
    val split = items.signal.splitSeq(_._1) { child =>
      children += child
      if (child.key == 1) items.set(List(1 -> "b", 2 -> "b"))
      child.key
    }
    assert(strict(split).now() == List(1, 2))
    assert(items.now() == List(1 -> "b", 2 -> "b"))
    val child1 = children(0)
    val child2 = children(1)

    assert(child1.now() == (1 -> "b"))
    assert(child2.now() == (2 -> "b"))
    start("obs1", child1)
    start("obs2", child2)
    assert(log.flush() == "obs1: (1,b), obs2: (2,b)")

    items.set(List(1 -> "c", 2 -> "b"))
    assert(log.flush() == "obs1: (1,c)")
    assert(children.length == 2)
  }

  it("split: callback reads its child signal after another item's callback has updated the source") {
    val f = new Fixture
    import f._
    val items = Var(List(1 -> "a", 2 -> "a"))
    val children = mutable.Buffer[StrictSignal[(Int, String)]]()
    val split = items.signal.splitSeq(_._1) { child =>
      children += child
      if (child.key == 1) items.set(List(1 -> "b", 2 -> "b"))
      assert(child.now() == (child.key -> "a"))
      child.key
    }
    assert(strict(split).now() == List(1, 2))
    assert(children.length == 2)

    start("obs1", children(0))
    start("obs2", children(1))
    assert(log.flush() == "obs1: (1,b), obs2: (2,b)")
  }

  it("split: callback for a new item updates the source while an existing child signal is being read") {
    val f = new Fixture
    import f._
    val items = Var(List(1 -> "a"))
    val children = mutable.Buffer[StrictSignal[(Int, String)]]()
    val split = items.signal.splitSeq(_._1) { child =>
      children += child
      if (child.key == 2) items.set(List(2 -> "c", 1 -> "c"))
      child.key
    }
    assert(strict(split).now() == List(1))
    assert(children.length == 1)

    // This renders the new item too
    items.set(List(2 -> "b", 1 -> "b"))
    assert(children(0).now() == (1 -> "b"))
    assert(children.length == 2)

    start("obs1", children(0))
    start("obs2", children(1))
    assert(log.flush() == "obs1: (1,c), obs2: (2,c)")
  }

  // While the callbacks are running, child signals must not render the items again, even
  // if the source has updated. Otherwise, item 2 would be rendered twice, because it
  // isn't saved yet. The child signals catch up when they're started.
  it("split: callback reads a sibling after another callback has updated the source, each item is rendered once") {
    val f = new Fixture
    import f._
    val items = Var(List(1 -> "a", 2 -> "a"))
    val children = mutable.Map[Int, StrictSignal[(Int, String)]]()
    val split = items.signal.splitSeq(_._1) { child =>
      log += s"render ${child.key}"
      children.update(child.key, child)
      if (child.key == 1) items.set(List(1 -> "b", 2 -> "b"))
      if (child.key == 2) log += s"read ${children(1).now()}"
      child.key
    }
    assert(strict(split).now() == List(1, 2))
    assert(log.flush() == "render 1, render 2, read (1,a)")

    start("obs1", children(1))
    start("obs2", children(2))
    assert(log.flush() == "obs1: (1,b), obs2: (2,b)")

    items.set(List(1 -> "c", 2 -> "b"))
    assert(log.flush() == "obs1: (1,c)")
  }

  // Starting the split signal in its own callback runs the callbacks for the new items.
  // When that's done, the outer callbacks are still running, so child signals still must
  // not render the items again. Otherwise, item 2 would be rendered twice.
  it("split: callback briefly starts the split signal, and then the next callback starts a sibling, each item is rendered once") {
    val f = new Fixture
    import f._
    val items = Var(List(3 -> "a"))
    val children = mutable.Map[Int, StrictSignal[(Int, String)]]()
    lazy val split: Signal[List[Int]] = items.signal.splitSeq(_._1) { child =>
      log += s"render ${child.key}"
      children.update(child.key, child)
      if (child.key == 1) {
        items.set(List(3 -> "c"))
        start("inner", split).kill()
      }
      if (child.key == 2) {
        items.set(List(2 -> "d", 3 -> "d"))
        start("sibling", children(3)).kill()
      }
      child.key
    }
    assert(strict(split).now() == List(3))
    assert(log.flush() == "render 3")

    items.set(List(1 -> "b", 2 -> "b", 3 -> "b"))
    assert(children(3).now() == (3 -> "b"))
    assert(log.flush() == "render 1, inner: List(3), render 2, sibling: (3,c)")
  }

  // Same as above, but here, item 2 comes first, so item 1 is always outdated when it's
  // read. If that rendered the items again, this would never end. `maxRenders` is only
  // there to make this test fail instead.
  it("split: new item's callback reads the next item while that's being read, each item is rendered once") {
    val f = new Fixture
    import f._
    val maxRenders = 4
    val items = Var(List(1 -> "a"))
    val children = mutable.Map[Int, StrictSignal[(Int, String)]]()
    var numRenders = 0
    val split = items.signal.splitSeq(_._1) { child =>
      log += s"render ${child.key}"
      children.update(child.key, child)
      if (child.key == 2) {
        numRenders += 1
        if (numRenders < maxRenders) log += s"read ${children(1).now()}"
      }
      child.key
    }
    assert(strict(split).now() == List(1))
    assert(log.flush() == "render 1")

    items.set(List(2 -> "b", 1 -> "b"))
    assert(log.flush() == "-")
    assert(children(1).now() == (1 -> "b"))
    assert(log.flush() == "render 2, read (1,a)")

    start("obs1", children(1))
    start("obs2", children(2))
    assert(log.flush() == "obs1: (1,b), obs2: (2,b)")

    items.set(List(2 -> "c", 1 -> "b"))
    assert(log.flush() == "obs2: (2,c)")
  }

  // `items` emits twice in one transaction: when it's started, it already has the new
  // `page`, but not the new `name`. The child signal must not ignore the second update.
  it("split: started while its source is emitting, child signal gets another update in the same transaction") {
    val f = new Fixture
    import f._
    val page = Var(1)
    val name = Var("a")
    val items = page.signal.combineWithFn(name.signal)((p, n) => List(1 -> s"$p$n"))
    val split = items.splitSeq(_._1) { child =>
      start("child", child)
      child.key
    }
    page.signal.foreach(p => if (p == 2) split.foreach(_ => ()))
    assert(log.flush() == "-")

    // This is a limitation of `combineWith`, not of `split`: ideally, this would only
    // get "2b". "2a" has the new `page`, but the old `name`, because `name` hasn't
    // emitted yet.
    Var.set(page -> 2, name -> "b")
    withClue("[known limitation] ") {
      assert(log.flush() == "child: (1,2a), child: (1,2b)")
    }

    name.set("c")
    assert(log.flush() == "child: (1,2c)")
  }

  it("split: child signal that's restarted while its source is emitting processes the update once") {
    val f = new Fixture
    import f._
    val items = Var(List(1 -> "a"))
    val children = mutable.Buffer[StrictSignal[(Int, String)]]()
    val split = items.signal.splitSeq(_._1, distinctOp = _.distinctTry((_, _) => false)) { child =>
      children += child
      child.key
    }
    split.foreach(_ => ()).kill()
    val count = children.head.scanLeftGenerated(_ => 1)((n, _) => n + 1)

    items.signal.foreach(list => if (list.head._2 == "b") start("count", count))
    items.set(List(1 -> "b"))
    assert(log.flush() == "count: 1")

    items.set(List(1 -> "c"))
    assert(log.flush() == "count: 2")
  }

  // -- Errors --

  it("signal.flatMapSwitch(signal): error does not count as an update when it's restarted") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val updates = number.signal
      .flatMapSwitch(v => if (v == 1) throw ExpectedError("one") else Val(v))
      .updates

    start("obs1", updates).kill()
    start("obs2", updates).kill()
    assert(log.flush() == "-")

    number.set(2)
    val sub3 = start("obs3", updates)
    assert(log.flush() == "obs3: 2")

    number.set(1)
    assert(log.flush() == "obs3: ERR one")

    sub3.kill()
    start("obs4", updates)
    assert(log.flush() == "-")
  }

  it("signal.flatMapSwitch(signal): error is processed once if it's read before the signal is started") {
    val f = new Fixture
    import f._
    val switched = Var(1).signal.flatMapSwitch(v => if (v == 1) throw ExpectedError("one") else Val(v))
    val count = strict(switched).scanLeftGeneratedRecover[Int]((_: Try[Int]) => Success(1))((n: Try[Int], _: Try[Int]) => n.map(_ + 1))
    assert(count.now() == 1)

    start("obs1", count).kill()
    assert(log.flush() == "obs1: 1")
    start("obs2", count).kill()
    assert(log.flush() == "obs2: 1")
  }

  it("signal.flatMapSwitch(signal): error is evaluated again only if the parent has updated") {
    val f = new Fixture
    import f._
    val number = Var(1)
    var numCalls = 0
    val switched = number.signal.flatMapSwitch { v =>
      numCalls += 1
      if (numCalls < 3) throw ExpectedError(s"$v-$numCalls") else Val(v)
    }
    val updates = switched.updates
    start("updates1", updates).kill()
    start("obs1", switched).kill()
    start("obs2", switched).kill()
    assert(log.flush() == "obs1: ERR 1-1, obs2: ERR 1-1")
    assert(numCalls == 1)

    // A new error is an update
    number.set(2)
    start("obs3", switched).kill()
    start("updates2", updates).kill()
    start("updates3", updates).kill()
    assert(log.flush() == "obs3: ERR 2-2, updates2: ERR 2-2")
    assert(numCalls == 2)

    number.set(3)
    start("updates4", updates).kill()
    start("obs4", switched)
    assert(log.flush() == "updates4: 3, obs4: 3")
    assert(numCalls == 3)
  }

  // The error is the same instance, so we need to check if the parent has updated.
  it("signal.flatMapSwitch(signal): gets a missed update with the same error when it's restarted") {
    val f = new Fixture
    import f._
    val err = ExpectedError("same")
    val number = Var(1)
    val mapped = number.signal.map(v => if (v < 10) throw err else v).updates
    val switched = number.signal.flatMapSwitch(v => if (v < 10) throw err else Val(v)).updates
    val sub1 = start("mapped1", mapped)
    val sub2 = start("switched1", switched)
    assert(log.flush() == "-")

    number.set(2)
    assert(log.flush() == "mapped1: ERR same, switched1: ERR same")
    sub1.kill()
    sub2.kill()

    number.set(3)
    start("mapped2", mapped)
    assert(log.flush() == "mapped2: ERR same")
    val sub3 = start("switched2", switched)
    assert(log.flush() == "switched2: ERR same")

    // Nothing has changed
    sub3.kill()
    start("switched3", switched)
    assert(log.flush() == "-")

    number.set(10)
    assert(log.flush() == "mapped2: 10, switched3: 10")
  }

  it("signal.flatMapSwitch(signal): stopped before switching to an error, gets it when it's restarted") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val switched = number.signal.flatMapSwitch(v => if (v == 2) throw ExpectedError("two") else Val(v))
    val sub = start("obs1", switched)
    number.signal.map(identity).foreach(v => if (v == 2) sub.kill())
    assert(log.flush() == "obs1: 1")

    number.set(2)
    assert(log.flush() == "-")

    start("obs2", switched)
    assert(log.flush() == "obs2: ERR two")

    number.set(3)
    assert(log.flush() == "obs2: 3")
  }

  List(false, true).foreach { isRestarted =>
    it(s"signal.flatMapSwitch(signal): emits the error if a custom inner signal's initial value throws (isRestarted = $isRestarted)") {
      val f = new Fixture
      import f._
      val inner = custom(throw ExpectedError("initial"))
      val parent = Var[Signal[Int]](if (isRestarted) Val(0) else inner)
      val switched = parent.signal.flattenSwitch
      if (isRestarted) {
        start("obs1", switched).kill()
        assert(log.flush() == "obs1: 0")
        parent.set(inner)
      }

      start("obs2", switched)
      assert(log.flush() == "obs2: ERR initial")
    }
  }

  // -- Order of reading the parent's value and its ID --

  // The parent is a strict signal that has missed an update, so reading its value also
  // changes its ID. The ID must be read after the value.
  List[(String, Signal[Int] => Signal[Int])](
    "map" -> (new MapSignal[Int, Int](_, identity, recover = None)),
    "flatMapSwitch" -> (inner => custom(0).flatMapSwitch(_ => inner)),
    "combineWithFn" -> (_.combineWithFn(custom(0))(_ + _))
  ).foreach { case (name, makeSignal) =>
    it(s"$name: read before it's started, when its strict parent has missed an update") {
      val f = new Fixture
      import f._
      val number = Var(1)
      val parent = number.signal.map(_ * 10)
      assert(parent.now() == 10)
      number.set(2)

      val sum = strict(makeSignal(parent)).reduceLeft[Int](_ + _)
      assert(sum.now() == 20)

      start("obs1", sum).kill()
      assert(log.flush() == "obs1: 20")
      start("obs2", sum).kill()
      assert(log.flush() == "obs2: 20")
    }
  }

  it("signal.flatMapSwitch(signal): started and stopped while the strict inner signal's parent is emitting") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val inner = number.signal.map(_ * 10)
    val sum = custom(0).flatMapSwitch(_ => inner).reduceLeft[Int](_ + _)
    // Gets the event before `inner` does
    number.signal.foreach(v => if (v == 2) start("obs1", sum).kill())
    start("inner", inner)
    assert(log.flush() == "inner: 10")

    number.set(2)
    assert(log.flush() == "obs1: 20, inner: 20")

    start("obs2", sum)
    assert(log.flush() == "obs2: 20")
    number.set(3)
    assert(log.flush() == "inner: 30, obs2: 50")
  }

  it("map: callback that updates the source while the initial value is being read does not lose the update") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val signal = new MapSignal[Int, Int](
      number.signal,
      v => { if (v == 1) number.set(2); v * 10 },
      recover = None
    )
    assert(strict(signal).now() == 10)

    start("obs1", signal)
    assert(log.flush() == "obs1: 20")
    number.set(3)
    assert(log.flush() == "obs1: 30")
  }

  // -- Several observers, errors, and stopping before the transaction --

  List("updates", "toStream").foreach { name =>
    it(s"Signal.$name: errors, several observers, and several missed updates") {
      val f = new Fixture
      import f._
      val number = Var(1)
      val signal = number.signal
        .combineWithFn(custom(0))(_ + _)
        .map(v => if (v % 2 == 0) throw ExpectedError(v.toString) else v)
      val stream = if (name == "updates") signal.updates else signal.toStream
      val initial = if (name == "updates") "-" else "obs1: 1"

      val sub1 = start("obs1", stream)
      assert(log.flush() == initial)
      val sub2 = start("obs2", stream)
      assert(log.flush() == "-")

      number.set(2)
      assert(log.flush() == "obs1: ERR 2, obs2: ERR 2")

      // Still running
      sub1.kill()
      val sub3 = start("obs3", stream)
      assert(log.flush() == "-")
      sub2.kill()
      sub3.kill()

      // Has not updated since the error
      start("obs4", stream).kill()
      assert(log.flush() == "-")

      number.set(3)
      number.set(4)
      start("obs5", stream).kill()
      assert(log.flush() == "obs5: ERR 4")
      start("obs6", stream).kill()
      assert(log.flush() == "-")
    }
  }

  it("Signal.toStream, Signal.updates: stopped before they catch up, catch up when they're restarted") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val toStream = number.signal.toStream
    val updates = number.signal.updates

    Transaction.onStart.shared {
      start("obs1", toStream).kill()
      start("obs1u", updates).kill()
    }
    assert(log.flush() == "-")

    start("obs2", toStream).kill()
    start("obs2u", updates).kill()
    assert(log.flush() == "obs2: 1")

    number.set(2)
    Transaction.onStart.shared {
      start("obs3", toStream).kill()
      start("obs3u", updates).kill()
    }
    assert(log.flush() == "-")

    start("obs4", toStream).kill()
    start("obs4u", updates).kill()
    assert(log.flush() == "obs4: 2, obs4u: 2")

    start("obs5", toStream).kill()
    start("obs5u", updates).kill()
    assert(log.flush() == "-")
  }

  it("Signal.toStream, Signal.updates: started twice in one `shared` block, emit the update once") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val toStream = number.signal.toStream
    val updates = number.signal.updates
    start("obs0u", updates).kill()

    Transaction.onStart.shared {
      start("obs1", toStream).kill()
      start("obs2", toStream).kill()
      start("obs3", toStream)
    }.kill()
    assert(log.flush() == "obs3: 1")

    number.set(2)
    val sub = Transaction.onStart.shared {
      start("obs1u", updates).kill()
      start("obs2u", updates)
    }
    assert(log.flush() == "obs2u: 2")

    number.set(3)
    assert(log.flush() == "obs2u: 3")
    sub.kill()
    start("obs3u", updates)
    assert(log.flush() == "-")
  }

  // The inner signal updates after `switched` was restarted, but before it catches up
  List(false, true).foreach { hasMissedUpdate =>
    it(s"stream.flatMapSwitch(signal): inner signal updates while it's restarting (hasMissedUpdate = $hasMissedUpdate)") {
      val f = new Fixture
      import f._
      val bus = new EventBus[Unit]
      val number = Var(1)
      val switched = bus.events.flatMapSwitch(_ => number.signal)
      val sub1 = start("obs1", switched)
      bus.emit(())
      assert(log.flush() == "obs1: 1")
      sub1.kill()
      if (hasMissedUpdate) number.set(2)

      val sub2 = Transaction.onStart.shared {
        Transaction(_ => number.set(3))
        start("obs2", switched)
      }
      assert(log.flush() == "obs2: 3")

      number.set(4)
      assert(log.flush() == "obs2: 4")
      sub2.kill()

      // Nothing has changed
      start("obs3", switched).kill()
      assert(log.flush() == "-")

      number.set(5)
      start("obs4", switched).kill()
      assert(log.flush() == "obs4: 5")
    }
  }

  it("Signal.updates, stream.flatMapSwitch(signal): restarted while the source is emitting, before the signal updates") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val inner = number.signal.map(identity)
    start("inner", inner) // Keeps `inner` running, so that it isn't updated when we're started
    val bus = new EventBus[Unit]
    val updates = inner.updates
    val switched = bus.events.flatMapSwitch(_ => inner)

    val sub = start("switched1", switched)
    start("updates1", updates).kill()
    bus.emit(())
    sub.kill()
    assert(log.flush() == "inner: 1, switched1: 1")

    // This observer gets the event before `inner` does
    number.signal.foreach { value =>
      if (value == 2) {
        start("switched2", switched)
        start("updates2", updates)
      }
    }
    number.set(2)
    assert(log.flush() == "inner: 2, updates2: 2, switched2: 2")

    number.set(3)
    assert(log.flush() == "inner: 3, updates2: 3, switched2: 3")
  }

  for (name <- List("updates", "toStream")) {
    it(s"Signal.$name: restarted after a missed update, while the source is emitting") {
      val f = new Fixture
      import f._
      val number = Var(1)
      val inner = number.signal.map(identity)
      start("inner", inner)
      val stream = if (name == "updates") inner.updates else inner.toStream
      start("obs1", stream).kill()
      assert(log.flush() == (if (name == "updates") "inner: 1" else "inner: 1, obs1: 1"))

      number.set(2)
      assert(log.flush() == "inner: 2")

      // This observer gets the event before `inner` does
      number.signal.foreach(v => if (v == 3) start("obs2", stream))
      number.set(3)
      assert(log.flush() == "inner: 3, obs2: 3")

      number.set(4)
      assert(log.flush() == "inner: 4, obs2: 4")
    }
  }

  // When `switched` is restarted, it's already behind (or `inner` was already read), so
  // it catches up. Then it also gets the same update as an event, and must ignore that.
  for (hasMissedUpdate <- List(true, false)) {
    val reason = if (hasMissedUpdate) "after a missed update" else "after the signal was read"

    it(s"stream.flatMapSwitch(signal): restarted $reason, while the source is emitting, emits the update once") {
      val f = new Fixture
      import f._
      val number = Var(1)
      val inner = number.signal.map(identity)
      start("inner", inner)
      val bus = new EventBus[Unit]
      val switched = bus.events.flatMapSwitch(_ => inner)
      val sub1 = start("obs1", switched)
      bus.emit(())
      assert(log.flush() == "inner: 1, obs1: 1")
      sub1.kill()

      if (hasMissedUpdate) {
        number.set(2)
        assert(log.flush() == "inner: 2")
      }

      // This observer gets the event before `inner` does
      number.signal.foreach { v =>
        if (v == 3) {
          if (!hasMissedUpdate) assert(inner.now() == 3)
          start("obs2", switched)
        }
      }
      number.set(3)
      assert(log.flush() == "inner: 3, obs2: 3")

      number.set(4)
      assert(log.flush() == "inner: 4, obs2: 4")
    }
  }

  // When `switched` is started, it reads the new value of `inner`. Then it also gets it
  // as an event, and must ignore that.
  it("signal.flatMapSwitch(signal): started while the strict inner signal's parent is emitting, counts the update once") {
    val f = new Fixture
    import f._
    val number = Var(1)
    val inner = number.signal.map(_ * 10)
    start("inner", inner)
    val mapped = inner.map(identity).reduceLeft[Int](_ + _)
    val switched = custom(0).flatMapSwitch(_ => inner).reduceLeft[Int](_ + _)
    // Gets the event before `inner` does
    number.signal.foreach { v =>
      if (v == 2) {
        start("mapped", mapped)
        start("switched", switched)
      }
    }
    assert(log.flush() == "inner: 10")

    number.set(2)
    assert(log.flush() == "mapped: 20, switched: 20, inner: 20")

    number.set(3)
    assert(log.flush() == "inner: 30, mapped: 50, switched: 50")
  }

  // -- All sequences of a few steps --

  // Every value of the source is new, so nothing should process two equal values in a row.
  List[(String, Signal[Int] => Signal[Int])](
    "Var's signal" -> (s => s),
    "map" -> (_.map(identity)),
    "custom map" -> (new MapSignal[Int, Int](_, identity, recover = None)),
    "scanLeft" -> (_.combineWithFn(custom(0))(_ + _).scanLeftGenerated(identity[Int])((_: Int, next) => next)),
    "distinct" -> (_.combineWithFn(custom(0))(_ + _).distinct),
    "map of combineWithFn" -> (s => s.combineWithFn(Val(0))(_ + _).map(identity)),
    "distinct that never filters" -> (s => s.combineWithFn(Val(0))(_ + _).distinctByFn((_, _) => false)),
    "combineWithFn" -> (s => s.combineWithFn(custom(0))(_ + _)),
    "withCurrentValueOf" -> (s => s.withCurrentValueOf(custom(0)).map { case (a, b) => a + b }),
    "flatMapSwitch to the same signal" -> (s => custom(0).flatMapSwitch(_ => s)),
    "flatMapSwitch to new signals" -> (s => s.combineWithFn(custom(0))(_ + _).flatMapSwitch(custom(_))),
    "splitSeq" -> (s => s.map(List(_)).splitSeq(identity)(_.key).map(_.sum)),
    "child of splitSeq" -> (s => s.combineWithFn(custom(0))((v, _) => List(v)).splitSeq(_ => 1)(c => c).flatMapSwitch(_.head))
  ).foreach { case (name, makeSignal) =>
    it(s"$name: processes each update once, for any order of reads, starts, stops and updates") {
      val steps = List("set", "signal", "fold", "updates", "toStream", "readFold", "readSignal")

      def sequences(length: Int): List[List[String]] = {
        if (length == 0) List(Nil) else for (s <- steps; rest <- sequences(length - 1)) yield s :: rest
      }

      sequences(4).foreach { sequence =>
        implicit val owner: TestableOwner = new TestableOwner
        val number = Var(1)
        val signal = makeSignal(number.signal)
        val strictSignal = strict(signal)
        val fold = strictSignal.scanLeftGenerated[List[Int]]((v: Int) => List(v))((acc: List[Int], v: Int) => acc :+ v)
        val updates = signal.updates
        val toStream = signal.toStream
        val subs = mutable.Map[String, Subscription]()

        // Checks that the stream emits every update while it's running, and when it's
        // started, the current value, if it hasn't emitted it yet.
        class StreamCheck(name: String, skipsFirstValue: Boolean) {

          val actual: mutable.Buffer[Int] = mutable.Buffer()

          private val expected = mutable.Buffer[Int]()

          private var maybeLastSeen: Option[Int] = None

          def check(): Unit = {
            val value = number.now()
            if (subs.contains(name) && !maybeLastSeen.contains(value)) {
              if (maybeLastSeen.nonEmpty || !skipsFirstValue) expected += value
              maybeLastSeen = Some(value)
            }
            withClue(s"$name, $sequence: ")(assert(actual.toList == expected.toList))
          }
        }

        val updatesCheck = new StreamCheck("updates", skipsFirstValue = true)
        val toStreamCheck = new StreamCheck("toStream", skipsFirstValue = false)

        def toggle(key: String)(start: => Subscription): Unit = {
          subs.remove(key) match {
            case Some(sub) => sub.kill()
            case None => subs.update(key, start)
          }
        }

        def run(step: String): Unit = step match {
          case "set" => number.update(_ + 1)
          case "signal" => toggle("signal")(signal.addObserver(Observer.empty))
          case "fold" =>
            toggle("fold")(fold.addObserver(Observer.empty))
            if (subs.contains("fold")) withClue(sequence)(assert(fold.now().last == number.now()))
          case "updates" => toggle("updates")(updates.addObserver(Observer(updatesCheck.actual += _)))
          case "toStream" => toggle("toStream")(toStream.addObserver(Observer(toStreamCheck.actual += _)))
          case "readFold" => fold.now()
          case _ => strictSignal.now()
        }

        sequence.foreach { step =>
          run(step)
          updatesCheck.check()
          toStreamCheck.check()
        }

        val foldedValues = fold.now()
        withClue(s"$sequence, $foldedValues: ") {
          assert(foldedValues.zip(foldedValues.drop(1)).forall { case (prev, next) => prev != next })
        }
        owner.killSubscriptions()
      }
    }
  }
}
