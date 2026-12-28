package com.raquo.airstream.core

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{ExpectedError, FailOnUnhandledErrors, TestableOwner}
import com.raquo.airstream.ownership.Owner
import com.raquo.airstream.state.Var

import scala.collection.mutable
import scala.util.Success

/** For the big picture, see https://github.com/raquo/Airstream/blob/master/notes/onStart-batching-vs-ordering.md
  *
  * When several observers are added in one `Transaction.onStart.shared` block (like
  * Laminar does when mounting an element), the events that streams emit on start are
  * sent in the same order as if the observers were added one by one, without `shared`:
  * every event has its own transaction, and those run in the order they were created.
  *
  * This applies to new events, e.g. those of `fromValue` and `fromSeq`. But `toStream`
  * and restarted `updates` streams don't emit new events on start, they catch up with
  * their signals: all in one transaction, before any new events.
  * See `Transaction.onStart.add`.
  *
  * We used to have different logic, for https://github.com/raquo/Airstream/issues/144:
  * if a stream emitted exactly one event on start, that event was sent in a transaction
  * shared with other such events, before everything else. That made the merged stream in
  * #144 emit in the expected order, but broke most cases below. "#Batching:" comments
  * say what we got with that logic.
  *
  * See also: MergeStreamStartTransactionOrderSpec, SampleCombineStartOrderSpec, and
  * "restart emits the missed value before the inner stream's single start event" in
  * SwitchSignalStreamSpec.
  */
class StartEventOrderSpec extends UnitSpec with FailOnUnhandledErrors {

  /** Run the same code with and without `shared`, expecting the same result. */
  private def expectSameOrder(
    expected: Any*
  )(
    addObservers: (mutable.Buffer[Any], Owner) => Unit
  ): Unit = {
    for (isShared <- List(true, false)) {
      withClue(s"[isShared = $isShared] ") {
        val log = mutable.Buffer[Any]()
        val owner = new TestableOwner
        Transaction.onStart.shared(addObservers(log, owner), when = isShared)
        log.toList shouldBe expected.toList
        owner.killSubscriptions()
      }
    }
  }

  // -- Effects of earlier code are visible to later code

  it("event emitted on start is sent after an earlier Var update") {
    // Same as in Laminar's MountEventOrderSpec
    // #Batching: "loaded", "loading"
    expectSameOrder("loading", "loaded") { (log, owner) =>
      val v = Var("initial")
      v.signal.updates.foreach(log += _)(owner)
      v.set("loading")
      EventStream.fromValue("loaded").foreach(v.set)(owner)
    }
  }

  // E.g. AjaxStream with an invalid URL. If we emitted errors with
  // `Transaction.onStart.add`, the ones that are thrown would be sent first, and `v`
  // would be stuck at "loading".
  for (isThrown <- List(true, false)) {
    it(s"error emitted on start is sent after an earlier Var update (isThrown = $isThrown)") {
      expectSameOrder("loading", "failed: start error") { (log, owner) =>
        val v = Var("initial")
        val failing = EventStream.fromCustomSource[String](
          start = (_, fireError, _, _) => {
            val error = ExpectedError("start error")
            if (isThrown) throw error else fireError(error)
          },
          stop = _ => ()
        )
        v.signal.updates.foreach(log += _)(owner)
        v.set("loading")
        failing
          .recover { case err => Some(s"failed: ${err.getMessage}") }
          .foreach(v.set)(owner)
      }
    }
  }

  it("event emitted on start is sent after an earlier EventBus event") {
    // #Batching: 2, 1
    expectSameOrder(1, 2) { (log, owner) =>
      val bus = new EventBus[Int]
      bus.events.foreach(log += _)(owner)
      bus.emit(1)
      EventStream.fromValue(2).foreach(log += _)(owner)
    }
  }

  it("second observer sees the Var update made by the first one") {
    // #Batching: "loading", because both observers were called in the same
    // transaction, and the Var is only updated in the next one.
    expectSameOrder("loaded") { (log, owner) =>
      val v = Var("loading")
      EventStream.fromValue("loaded").foreach(v.set)(owner)
      EventStream.fromValue(()).foreach(_ => log += v.now())(owner)
    }
  }

  it("second observer doesn't undo the Var update made by the first one") {
    // #Batching: 0, 1, 10
    expectSameOrder(0, 1, 11) { (log, owner) =>
      val v = Var(0)
      v.signal.foreach(log += _)(owner)
      EventStream.fromValue(1).foreach(n => v.set(v.now() + n))(owner)
      EventStream.fromValue(10).foreach(n => v.set(v.now() + n))(owner)
    }
  }

  // -- Order of observers

  it("the number of events that a stream emits doesn't affect the order") {
    // #Batching: 3, 1, 2 – but if the first stream only emitted 1, it was 1, 3
    expectSameOrder(1, 2, 3) { (log, owner) =>
      EventStream.fromSeq(List(1, 2)).foreach(log += _)(owner)
      EventStream.fromValue(3).foreach(log += _)(owner)
    }
    expectSameOrder(1, 3) { (log, owner) =>
      EventStream.fromSeq(List(1)).foreach(log += _)(owner)
      EventStream.fromValue(3).foreach(log += _)(owner)
    }
  }

  it("the last observer to write to a Var wins") {
    // #Batching: "c", "a", "b"
    expectSameOrder("a", "b", "c") { (log, owner) =>
      val v = Var("initial")
      v.signal.updates.foreach(log += _)(owner)
      EventStream.fromSeq(List("a", "b")).foreach(v.set)(owner)
      EventStream.fromValue("c").foreach(v.set)(owner)
    }
  }

  it("operators that emit at the end of the transaction don't affect the order") {
    // #Batching: 3, 1, 2
    expectSameOrder(1, 2, 3) { (log, owner) =>
      EventStream.merge(EventStream.fromValue(1), EventStream.fromValue(2)).foreach(log += _)(owner)
      EventStream.fromValue(3).foreach(log += _)(owner)
    }
    // #Batching: 3, (1, 2)
    expectSameOrder((1, 2), 3) { (log, owner) =>
      EventStream.combine(EventStream.fromValue(1), EventStream.fromValue(2)).foreach(log += _)(owner)
      EventStream.fromValue(3).foreach(log += _)(owner)
    }
  }

  it("operators that emit in a new transaction don't affect the order") {
    // #Batching: 2, 1
    expectSameOrder(1, 2) { (log, owner) =>
      EventStream.fromValue(1).flatMapSwitch(EventStream.fromValue(_)).foreach(log += _)(owner)
      EventStream.fromValue(2).foreach(log += _)(owner)
    }
    // #Batching: 2, 1
    expectSameOrder(1, 2) { (log, owner) =>
      val bus = new EventBus[Int]
      bus.events.foreach(log += _)(owner)
      EventStream.fromValue(1).foreach(bus.emit)(owner)
      EventStream.fromValue(2).foreach(log += _)(owner)
    }
  }

  // -- Custom sources, and other sources that emit on start

  it("the number of events that a custom source emits on start doesn't affect the order") {
    // #Batching: 1, 3 for one item, but 3, 1, 2 for two items
    for (savedItems <- List(List(1), List(1, 2))) {
      expectSameOrder((savedItems :+ 3): _*) { (log, owner) =>
        val savedItemsStream = EventStream.fromCustomSource[Int](
          start = (fireValue, _, _, _) => savedItems.foreach(fireValue),
          stop = _ => ()
        )
        EventStream.merge(savedItemsStream, EventStream.fromValue(3)).foreach(log += _)(owner)
      }
    }
  }

  it("custom signals emit in order too") {
    // #Batching: 0, 2, 1 – custom signals were never batched, only custom streams
    expectSameOrder(0, 1, 2) { (log, owner) =>
      val customSignal = Signal.fromCustomSource[Int](
        initial = Success(0),
        start = (setCurrentValue, _, _, _) => setCurrentValue(Success(1)),
        stop = _ => ()
      )
      customSignal.foreach(log += _)(owner)
      EventStream.fromValue(2).foreach(log += _)(owner)
    }
  }

  it("periodic streams emit in order too") {
    // #Batching: 1, 0 – periodic streams were never batched
    expectSameOrder(0, 1) { (log, owner) =>
      EventStream.periodic(intervalMs = 1000).foreach(log += _)(owner)
      EventStream.fromValue(1).foreach(log += _)(owner)
    }
  }

  /** External data source with two related values, not using Airstream */
  private class PersonStore(var name: String, var age: Int) {

    private var listeners: List[() => Unit] = Nil

    def update(newName: String, newAge: Int): Unit = {
      name = newName
      age = newAge
      listeners.foreach(_())
    }

    /** Emits on start, and on every update */
    def stream[A](getValue: PersonStore => A): EventStream[A] = {
      var listener: () => Unit = () => ()
      EventStream.fromCustomSource[A](
        start = (fireValue, _, _, _) => {
          listener = () => fireValue(getValue(this))
          listeners = listeners :+ listener
          listener()
        },
        stop = _ => listeners = listeners.filterNot(_ eq listener)
      )
    }
  }

  /** Log what `makeCombined` emits on start, on update, and on restart after that */
  private def logPersonStore(
    makeCombined: PersonStore => EventStream[(String, Int)]
  ): List[Any] = {
    val log = mutable.Buffer[Any]()
    val store = new PersonStore("Ann", 30)
    val combined = makeCombined(store)
    val owner = new TestableOwner
    log += "start"
    combined.foreach(log += _)(owner)
    log += "update"
    store.update("Bob", 40)
    owner.killSubscriptions()
    store.update("Cat", 50)
    log += "restart"
    combined.foreach(log += _)(owner)
    owner.killSubscriptions()
    log.toList
  }

  it("[known limitation] two custom sources with related values have a glitch when combined") {
    // Ideally, this would not emit ("Bob", 30) and ("Cat", 40). But each source emits in
    // its own transaction. This happens on every update, not just on start, so batching
    // start events is not the solution. See the next test for that.
    // #Batching: no ("Cat", 40) on restart, but the same glitch on update
    logPersonStore { store =>
      store.stream(_.name).combineWith(store.stream(_.age))
    } shouldBe List(
      "start", ("Ann", 30),
      "update", ("Bob", 30), ("Bob", 40),
      "restart", ("Cat", 40), ("Cat", 50)
    )
  }

  it("related values derived from one custom source don't have a glitch when combined") {
    logPersonStore { store =>
      val person = store.stream(s => (s.name, s.age))
      person.map(_._1).combineWith(person.map(_._2))
    } shouldBe List(
      "start", ("Ann", 30),
      "update", ("Bob", 40),
      "restart", ("Cat", 50)
    )
  }

  // -- `toStream` and restarted `updates` catch up before any new events

  /** Make an `updates` stream that emits `value` when it's restarted. */
  private def makeRestartedUpdates[A](initial: A, value: A): EventStream[A] = {
    val v = Var(initial)
    val updates = v.signal.updates
    val tempOwner = new TestableOwner
    updates.foreach(_ => ())(tempOwner)
    tempOwner.killSubscriptions()
    v.set(value)
    updates
  }

  /** These streams emit `value` when started. #Note: call this outside of `shared`. */
  private def makeCatchingUpStreams[A](initial: A, value: A): List[(String, EventStream[A])] = {
    List(
      "toStream" -> Var(value).signal.toStream,
      "updates" -> makeRestartedUpdates(initial, value)
    )
  }

  it("toStream and restarted updates emit before other streams in merge") {
    // #Batching: 1, 5
    for {
      isShared <- List(true, false)
      (name, stream) <- makeCatchingUpStreams(initial = 0, value = 5)
    } {
      withClue(s"[$name, isShared = $isShared] ") {
        val log = mutable.Buffer[Int]()
        val merged = EventStream.merge(EventStream.fromValue(1), stream)
        Transaction.onStart.shared(
          merged.foreach(log += _)(new TestableOwner),
          when = isShared
        )
        log.toList shouldBe List(5, 1)
      }
    }
  }

  it("toStream and restarted updates emit before an earlier Var update") {
    // With `shared`, this doesn't match the order of the code, which can be surprising.
    // We could also send the Var update first. But the current order is consistent:
    // first catch up with the state, then process new updates. See the next test for
    // a case where this matters.
    // #Batching: same. Compare to "event emitted on start is sent after an earlier
    // Var update" above.
    for {
      isShared <- List(true, false)
      (name, stream) <- makeCatchingUpStreams(initial = "initial", value = "loaded")
    } {
      val label = if (isShared) "[characterization] " else ""
      withClue(s"$label[$name, isShared = $isShared] ") {
        val v = Var("initial")
        Transaction.onStart.shared({
          v.set("loading")
          stream.foreach(v.set)(new TestableOwner)
        }, when = isShared)
        v.now() shouldBe (if (isShared) "loading" else "loaded")
      }
    }
  }

  it("toStream and restarted updates catch up with a signal before it's updated") {
    // If the update was sent first, we would get 10, 10
    for {
      isShared <- List(true, false)
      isToStream <- List(true, false)
    } {
      withClue(s"[isToStream = $isToStream, isShared = $isShared] ") {
        val log = mutable.Buffer[Int]()
        val v = Var(0)
        val stream = if (isToStream) v.signal.toStream else v.signal.updates

        val tempOwner = new TestableOwner
        stream.foreach(_ => ())(tempOwner)
        tempOwner.killSubscriptions()
        v.set(5)

        Transaction.onStart.shared({
          v.set(10)
          stream.foreach(log += _)(new TestableOwner)
        }, when = isShared)

        // Without `shared`, the Var is updated before the stream is started
        log.toList shouldBe (if (isShared) List(5, 10) else List(10))
      }
    }
  }

  it("toStream and restarted updates emit before an earlier EventBus event") {
    // Same as for the Var update above
    for {
      isShared <- List(true, false)
      (name, stream) <- makeCatchingUpStreams(initial = 0, value = 2)
    } {
      val label = if (isShared) "[characterization] " else ""
      withClue(s"$label[$name, isShared = $isShared] ") {
        val log = mutable.Buffer[Int]()
        val owner = new TestableOwner
        val bus = new EventBus[Int]
        Transaction.onStart.shared({
          bus.events.foreach(log += _)(owner)
          bus.emit(1)
          stream.foreach(log += _)(owner)
        }, when = isShared)
        log.toList shouldBe (if (isShared) List(2, 1) else List(1, 2))
      }
    }
  }

  it("restarted flattenSwitch of a stream of signals catches up in order") {
    // Unlike `updates`, this stream always emits in a new transaction, not in the same
    // transaction as the signal, so it does that when catching up too.
    // #Batching: same
    for (isShared <- List(true, false)) {
      withClue(s"[isShared = $isShared] ") {
        val log = mutable.Buffer[Int]()
        val v = Var(0)
        val signalBus = new EventBus[Signal[Int]]
        val flattened = signalBus.events.flattenSwitch

        val tempOwner = new TestableOwner
        flattened.foreach(_ => ())(tempOwner)
        signalBus.emit(v.signal)
        tempOwner.killSubscriptions()
        v.set(5)

        val merged = EventStream.merge(EventStream.fromValue(1), flattened)
        Transaction.onStart.shared(
          merged.foreach(log += _)(new TestableOwner),
          when = isShared
        )
        log.toList shouldBe List(1, 5)
      }
    }
  }

  it("signal's current value is sent to a new observer after an earlier Var update") {
    // This is how to avoid the problem in "toStream and restarted updates emit before an
    // earlier Var update" above.
    expectSameOrder("loading", "loaded") { (log, owner) =>
      val v = Var("initial")
      v.signal.updates.foreach(log += _)(owner)
      v.set("loading")
      Var("loaded").signal.foreach(v.set)(owner)
    }
  }
}
