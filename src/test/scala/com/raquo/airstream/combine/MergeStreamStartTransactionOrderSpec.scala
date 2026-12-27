package com.raquo.airstream.combine

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Transaction}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{Effect, TestableOwner}
import com.raquo.airstream.state.Var
import com.raquo.airstream.util.FeatureFlags

import scala.annotation.nowarn
import scala.collection.mutable

/** For the big picture, see https://github.com/raquo/Airstream/blob/master/notes/onStart-batching-vs-ordering.md
  *
  * Order of events that merged streams emit on start. See StartEventOrderSpec for how
  * those events are scheduled in general, and what "#Batching:" comments mean.
  *
  * Streams like `fromValue` and `fromSeq` emit each event in its own transaction, in the
  * order in which they were started. The merged stream starts its parents in the order
  * they were passed to `merge`, and so its events are in that order too – unless some
  * parent was already started earlier in the same `Transaction.onStart.shared` block
  * (e.g. while mounting the same Laminar element), or in the same transaction.
  * This is what https://github.com/raquo/Airstream/issues/144 is about.
  *
  * If several parents DO emit in the same transaction, like restarted `updates` streams,
  * the merged stream sorts the events by the parents' topoRank, then by the parents'
  * order in `merge`, regardless of which one emitted first. The latter is gated by
  * [[FeatureFlags.V18_MERGE_TIE_BREAK_FIX_144]].
  */
class MergeStreamStartTransactionOrderSpec extends UnitSpec {

  /** Run `body` with the feature flag forced on/off, restoring it afterwards. */
  private def withTieBreakFix[T](enabled: Boolean)(body: => T): T = {
    val original: Boolean = FeatureFlags.V18_MERGE_TIE_BREAK_FIX_144: @nowarn("msg=deprecated")
    (FeatureFlags.V18_MERGE_TIE_BREAK_FIX_144 = enabled): @nowarn("msg=deprecated")
    try {
      body
    } finally {
      (FeatureFlags.V18_MERGE_TIE_BREAK_FIX_144 = original): @nowarn("msg=deprecated")
    }
  }

  /** Merge the streams, and return the events that the merged stream emits on start. */
  private def startMerged(isShared: Boolean)(streams: EventStream[Int]*): List[Int] = {
    val events = mutable.Buffer[Int]()
    Transaction.onStart.shared(
      EventStream.merge(streams: _*).foreach(events += _)(new TestableOwner),
      when = isShared
    )
    events.toList
  }

  // --- Parents started by the merged stream ---

  it("emits in the order of merge arguments") {
    import EventStream.{fromSeq, fromValue}
    for (isShared <- List(true, false)) {
      withClue(s"[isShared = $isShared] ") {
        startMerged(isShared)(fromValue(1), fromValue(2)) shouldBe List(1, 2)

        // #Batching: 2, 1 – the merged stream sorted these events by topoRank
        startMerged(isShared)(fromValue(1).map(identity), fromValue(2)) shouldBe List(1, 2)

        startMerged(isShared)(fromSeq(List(1)), fromValue(3)) shouldBe List(1, 3)

        // #Batching: 3, 1, 2 because only single-event streams were batched
        startMerged(isShared)(fromSeq(List(1, 2)), fromValue(3)) shouldBe List(1, 2, 3)
        startMerged(isShared)(fromValue(3), fromSeq(List(1, 2))) shouldBe List(3, 1, 2)

        startMerged(isShared)(
          fromSeq(List(1, 2, 3)),
          fromSeq(List(10, 20))
        ) shouldBe List(1, 2, 3, 10, 20)
      }
    }
  }

  it("delaySync doesn't affect events that are emitted on start in separate transactions") {
    // `delaySync` only affects the order of events in the same transaction
    // #Batching: "b", "a"
    for (isShared <- List(true, false)) {
      withClue(s"[isShared = $isShared] ") {
        val events = mutable.Buffer[String]()
        val streamA = EventStream.fromValue("a")
        val streamB = EventStream.fromValue("b")
        Transaction.onStart.shared(
          EventStream.merge(streamA.delaySync(after = streamB), streamB)
            .foreach(events += _)(new TestableOwner),
          when = isShared
        )
        events.toList shouldBe List("a", "b")
      }
    }
  }

  it("if stream2 is already started, merge misses its (already-emitted) value") {
    val effects = mutable.Buffer[Effect[Int]]()
    val owner = new TestableOwner

    val stream1 = EventStream.fromValue(1)
    val stream2 = EventStream.fromValue(2)

    // Starting stream2 makes it emit `2` as part of its own start (its
    // addObserver wraps starting in its own onStart.shared block, which
    // resolves right away since it isn't nested in another one). mergeStream
    // doesn't exist yet, so nobody hears it.
    stream2.foreach(_ => ())(owner)

    val mergeStream = stream1.mergeWith(stream2)

    mergeStream.foreach(v => effects += Effect("merge", v))(owner)

    // stream2 stays started, so it doesn't re-emit; only stream1's `1` is seen.
    effects.toList shouldBe List(
      Effect("merge", 1)
    )
  }

  // --- Parent started earlier in the same `shared` block (#144) ---

  // We could also emit in the order of `merge` arguments here. We emit in the order in
  // which the parents were started, because each event has its own transaction.
  it("[characterization] inside onStart.shared, merge emits in the order in which its parents were started") {
    // #Batching: 1, 2 for the first pair of streams, as requested in #144, but the other
    // two were the same as now. So, adding `.map` or a second event changed the order.
    val cases = List(
      (
        EventStream.fromValue(1),
        EventStream.fromValue(2),
        List(2, 1)
      ),
      (
        EventStream.fromValue(1).map(identity),
        EventStream.fromValue(2),
        List(2, 1)
      ),
      (
        EventStream.fromSeq(List(1, 10)),
        EventStream.fromSeq(List(2, 20)),
        List(2, 20, 1, 10)
      )
    )
    for (((stream1, stream2, expected), index) <- cases.zipWithIndex) {
      withClue(s"[case $index] ") {
        val events = mutable.Buffer[Int]()
        val owner = new TestableOwner

        Transaction.onStart.shared {
          stream2.foreach(_ => ())(owner) // start stream2 first
          EventStream.merge(stream1, stream2).foreach(events += _)(owner)
        }

        events.toList shouldBe expected
      }
    }
  }

  // Same as above: we could also emit in the order of `merge` arguments.
  it("[characterization] inside onStart.shared, merging a derived stream instead of the started one doesn't affect the order") {
    // stream2 is still started first, regardless of when `stream2.map` is started
    // #Batching: 1, 2
    val events = mutable.Buffer[Int]()
    val owner = new TestableOwner

    val stream1 = EventStream.fromValue(1)
    val stream2 = EventStream.fromValue(2)

    Transaction.onStart.shared {
      stream2.foreach(_ => ())(owner)
      EventStream.merge(stream1, stream2.map(identity)).foreach(events += _)(owner)
    }

    events.toList shouldBe List(2, 1)
  }

  it("inside onStart.shared, adding the other observer after merge preserves merge order") {
    // #Batching: stream2 = 2, merge = 1, merge = 2
    val effects = mutable.Buffer[Effect[Int]]()
    val owner = new TestableOwner

    val stream1 = EventStream.fromValue(1)
    val stream2 = EventStream.fromValue(2)

    Transaction.onStart.shared {
      stream1.mergeWith(stream2).foreach(v => effects += Effect("merge", v))(owner)
      stream2.foreach(v => effects += Effect("stream2", v))(owner)
    }

    effects.toList shouldBe List(
      Effect("merge", 1),
      Effect("stream2", 2),
      Effect("merge", 2)
    )
  }

  it("starting stream2 first doesn't affect the order of subsequent events, with one exception") {
    def log(makeStreams: EventBus[Int] => (EventStream[String], EventStream[String])): List[String] = {
      val events = mutable.Buffer[String]()
      val owner = new TestableOwner
      val bus = new EventBus[Int]
      val (stream1, stream2) = makeStreams(bus)
      Transaction.onStart.shared {
        stream2.foreach(_ => ())(owner) // start stream2 first
        EventStream.merge(stream1, stream2).foreach(events += _)(owner)
      }
      bus.emit(1)
      bus.emit(2)
      events.toList
    }

    // Both streams emit in the same transaction, so the merged stream sorts their events
    log { bus =>
      (bus.events.map(n => s"a$n"), bus.events.map(n => s"b$n"))
    } shouldBe List("a1", "b1", "a2", "b2")

    // Exception: the same source, but each stream emits in its own new transaction.
    // Those are created in the order in which the streams were started. We could also
    // emit in the order of `merge` arguments, like above.
    withClue("[characterization] ") {
      log { bus =>
        (
          bus.events.flatMapSwitch(n => EventStream.fromValue(s"a$n")),
          bus.events.flatMapSwitch(n => EventStream.fromValue(s"b$n"))
        )
      } shouldBe List("b1", "a1", "b2", "a2")
    }
  }

  // --- Contrast: signal.updates orders by topoRank, NOT start order ----------

  it("CONTRAST: merge of two signal.updates emits in topoRank order regardless of start order") {
    // Restarted signal.updates streams emit the values they missed in one shared
    // transaction, so the merge queue orders them by topoRank, not start order. Here
    // updates2 has a HIGHER topoRank (extra `.map`) and starts FIRST, proving that
    // topoRank wins over start order. Holds with and without the tie-break fix,
    // since distinct ranks need no tie-break.
    for (fixEnabled <- Seq(true, false)) withTieBreakFix(fixEnabled) {
      withClue(s"[V18_MERGE_TIE_BREAK_FIX_144 = $fixEnabled] ") {
        val effects = mutable.Buffer[Effect[Int]]()
        val liveOwner = new TestableOwner // keeps the vars' signals alive
        val owner = new TestableOwner

        val var1 = Var(0)
        val var2 = Var(0)

        val updates1 = var1.signal.updates // lower topoRank
        val updates2 = var2.signal.map(identity).map(identity).updates // higher topoRank

        // Keep the source signals permanently started, so they retain their
        // state, then start & stop the `updates` streams so they'll need to
        // re-sync.
        var1.signal.foreach(_ => ())(liveOwner)
        var2.signal.foreach(_ => ())(liveOwner)

        val startStopOwner = new TestableOwner
        updates1.foreach(_ => ())(startStopOwner)
        updates2.foreach(_ => ())(startStopOwner)
        startStopOwner.killSubscriptions() // stop both `updates` streams

        // Update both vars while their `updates` streams are stopped, so each
        // `updates` stream has a missed value to re-emit when restarted.
        var1.set(1)
        var2.set(2)

        assert(updates1.debugTopoRank < updates2.debugTopoRank)

        val mergeStream = updates1.mergeWith(updates2)

        Transaction.onStart.shared {
          // Start updates2 (the HIGHER-rank stream) FIRST, to prove that start
          // order does NOT drive the emit order here - topoRank does.
          updates2.foreach(_ => ())(owner)
          mergeStream.foreach(v => effects += Effect("merge", v))(owner)
        }

        // Emits in topoRank order: updates1 (1, lower rank) then updates2 (2),
        // even though updates2 was started first.
        effects.toList shouldBe List(
          Effect("merge", 1),
          Effect("merge", 2)
        )
      }
    }
  }

  it("equal-rank signal.updates tie-break by merge argument index (only when fixed)") {
    // Without the fix, ties are broken by which parent emitted first, which in this
    // case is the one that was started first.
    for (fixEnabled <- Seq(true, false)) withTieBreakFix(fixEnabled) {
      withClue(s"[V18_MERGE_TIE_BREAK_FIX_144 = $fixEnabled] ") {
        val effects = mutable.Buffer[Effect[Int]]()
        val liveOwner = new TestableOwner
        val owner = new TestableOwner

        val var1 = Var(0)
        val var2 = Var(0)

        val updates1 = var1.signal.updates
        val updates2 = var2.signal.updates // same topoRank as updates1

        var1.signal.foreach(_ => ())(liveOwner)
        var2.signal.foreach(_ => ())(liveOwner)

        val startStopOwner = new TestableOwner
        updates1.foreach(_ => ())(startStopOwner)
        updates2.foreach(_ => ())(startStopOwner)
        startStopOwner.killSubscriptions()

        var1.set(1)
        var2.set(2)

        assert(updates1.debugTopoRank == updates2.debugTopoRank)

        val mergeStream = updates1.mergeWith(updates2)

        Transaction.onStart.shared {
          updates2.foreach(_ => ())(owner) // start updates2 first
          mergeStream.foreach(v => effects += Effect("merge", v))(owner)
        }

        val expected =
          if (fixEnabled) {
            // Tie broken by merge argument index: updates1 is arg 0, so `1`
            // comes first, even though updates2 was started first.
            List(Effect("merge", 1), Effect("merge", 2))
          } else {
            // Tie broken by insertion (= start) order: updates2 started first.
            List(Effect("merge", 2), Effect("merge", 1))
          }

        effects.toList shouldBe expected
      }
    }
  }

  it("tie-break by merge argument index applies to regular events too (only when fixed)") {
    // Both parents emit in the same transaction, because they have the same source
    for (fixEnabled <- Seq(true, false)) withTieBreakFix(fixEnabled) {
      withClue(s"[V18_MERGE_TIE_BREAK_FIX_144 = $fixEnabled] ") {
        val events = mutable.Buffer[String]()
        val owner = new TestableOwner

        val bus = new EventBus[Int]
        val stream1 = bus.events.map(n => s"a$n")
        val stream2 = bus.events.map(n => s"b$n")

        stream2.foreach(_ => ())(owner) // start stream2 first
        EventStream.merge(stream1, stream2).foreach(events += _)(owner)

        bus.emit(1)

        events.toList shouldBe (if (fixEnabled) List("a1", "b1") else List("b1", "a1"))
      }
    }
  }

  it("tie-break by merge argument index overrides the order in EventBus.emit and Var.set (only when fixed)") {
    for (fixEnabled <- Seq(true, false)) withTieBreakFix(fixEnabled) {
      withClue(s"[V18_MERGE_TIE_BREAK_FIX_144 = $fixEnabled] ") {
        val events = mutable.Buffer[Int]()
        val owner = new TestableOwner
        val expected = if (fixEnabled) List(1, 2) else List(2, 1)

        val bus1 = new EventBus[Int]
        val bus2 = new EventBus[Int]
        EventStream.merge(bus1.events, bus2.events).foreach(events += _)(owner)
        EventBus.emit(bus2 -> 2, bus1 -> 1)
        events.toList shouldBe expected
        events.clear()

        val var1 = Var(0)
        val var2 = Var(0)
        EventStream.merge(var1.signal.updates, var2.signal.updates).foreach(events += _)(owner)
        Var.set(var2 -> 2, var1 -> 1)
        events.toList shouldBe expected
      }
    }
  }

  // --- combining streams is not affected ---
  //
  // `combine` emits one combined value from the LATEST of each parent, only once
  // all parents have a value, so parent firing order can't reorder anything.
  // For `withCurrentValueOf`, and for combining signals made from streams that
  // emit on start, see SampleCombineStartOrderSpec.

  it("combineStream(fromValue, fromValue) is start-order-independent") {
    for (preStartSecond <- List(false, true)) {
      withClue(s"[preStartSecond=$preStartSecond] ") {
        val effects = mutable.Buffer[(Int, Int)]()
        val owner = new TestableOwner
        val s1 = EventStream.fromValue(1)
        val s2 = EventStream.fromValue(2)

        Transaction.onStart.shared {
          if (preStartSecond) {
            s2.foreach(_ => ())(owner)
          }
          s1.combineWith(s2).foreach(effects += _)(owner)
        }

        effects.toList shouldBe List((1, 2))
      }
    }
  }

  it("combineSignal(sig1, sig2) is start-order-independent") {
    for (preStartSecond <- List(false, true)) {
      withClue(s"[preStartSecond=$preStartSecond] ") {
        val effects = mutable.Buffer[(Int, Int)]()
        val owner = new TestableOwner
        val v1 = Var(1)
        val v2 = Var(2)

        Transaction.onStart.shared {
          if (preStartSecond) {
            v2.signal.foreach(_ => ())(owner)
          }
          v1.signal.combineWith(v2.signal).foreach(effects += _)(owner)
        }

        effects.toList shouldBe List((1, 2))
      }
    }
  }
}
