package com.raquo.airstream.combine

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.Observer
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{Calculation, Effect, TestableOwner}
import com.raquo.airstream.state.Var

import scala.collection.mutable

/** See also – diamond test case for this in GlitchSpec */
class SampleCombineSignal2Spec extends UnitSpec {

  it("gets current value of Signal") {

    implicit val testOwner: TestableOwner = new TestableOwner

    val samplingVar = Var(100)
    val sampledVar = Var(10)

    val calculations = mutable.Buffer[Calculation[Int]]()
    val effects = mutable.Buffer[Effect[Int]]()

    val sampledSignal = sampledVar.signal.map(Calculation.log("sampled", calculations))

    val combinedSignal = samplingVar.signal
      .map(Calculation.log("sampling", calculations))
      .withCurrentValueOf(sampledSignal)
      .mapN(_ + _)
      .map(Calculation.log("combined", calculations))

    val sampledObserver = Observer[Int](effects += Effect("sampled", _))
    val combinedObserver = Observer[Int](effects += Effect("combined", _))

    // --

    calculations shouldBe mutable.Buffer()
    effects shouldBe mutable.Buffer()

    // --

    val subCombined = combinedSignal.addObserver(combinedObserver)

    calculations shouldBe mutable.Buffer(
      Calculation("sampling", 100),
      Calculation("sampled", 10),
      Calculation("combined", 110),
    )
    effects shouldBe mutable.Buffer(
      Effect("combined", 110),
    )

    calculations.clear()
    effects.clear()

    // --

    samplingVar.writer.onNext(200)

    calculations shouldBe mutable.Buffer(
      Calculation("sampling", 200),
      Calculation("combined", 210)
    )
    effects shouldBe mutable.Buffer(
      Effect("combined", 210)
    )

    calculations.clear()
    effects.clear()

    // --

    sampledVar.writer.onNext(20)

    calculations shouldBe mutable.Buffer(
      Calculation("sampled", 20)
    )
    effects shouldBe mutable.Buffer()

    calculations.clear()

    // --

    samplingVar.writer.onNext(300)

    calculations shouldBe mutable.Buffer(
      Calculation("sampling", 300),
      Calculation("combined", 320)
    )
    effects shouldBe mutable.Buffer(
      Effect("combined", 320)
    )

    calculations.clear()
    effects.clear()

    // --

    subCombined.kill()
    sampledSignal.addObserver(sampledObserver)

    calculations shouldBe mutable.Buffer()
    effects shouldBe mutable.Buffer(
      Effect("sampled", 20)
    )

    calculations.clear()
    effects.clear()

    // --

    sampledVar.writer.onNext(30)

    calculations shouldBe mutable.Buffer(
      Calculation("sampled", 30)
    )
    effects shouldBe mutable.Buffer(
      Effect("sampled", 30)
    )

    calculations.clear()
    effects.clear()

    // --

    combinedSignal.addObserver(combinedObserver)

    calculations shouldBe mutable.Buffer(
      Calculation("combined", 330)
    )
    effects shouldBe mutable.Buffer(
      Effect("combined", 330)
    )

    calculations.clear()
    effects.clear()

    // --

    samplingVar.writer.onNext(400)

    calculations shouldBe mutable.Buffer(
      Calculation("sampling", 400),
      Calculation("combined", 430)
    )
    effects shouldBe mutable.Buffer(
      Effect("combined", 430)
    )

    calculations.clear()
    effects.clear()
  }

  // Ideally, `combined` would start with (20, 200). But when it starts, `sampled` didn't get
  // the event yet, and can't know that it's coming. We could look for a newer value in the
  // parents of `sampled`, but that can't work in general, e.g. streams have no current value.
  // We also don't want to emit (20, 200) later, because `combined` should only emit when
  // `sampling` does.
  it("[known limitation] starts with an outdated value if the sampled signal didn't get the current event yet") {

    implicit val testOwner: TestableOwner = new TestableOwner

    val effects = mutable.Buffer[Effect[(Int, Int)]]()

    val bus = new EventBus[Int]
    val source = bus.events.startWith(1)
    val sampling = source.map(_ * 10)
    val sampled = source.map(_ * 100)
    val combined = sampling.withCurrentValueOf(sampled)

    source.foreach { v =>
      if (v == 2) combined.addObserver(Effect.logObserver("combined", effects))
    }
    sampled.foreach(_ => ())

    // --

    bus.emit(2)

    // `sampled` is updated to 200 after this, but that does not trigger an update
    effects shouldBe mutable.Buffer(
      Effect("combined", (20, 100))
    )
    effects.clear()

    // --

    bus.emit(3)

    effects shouldBe mutable.Buffer(
      Effect("combined", (30, 300))
    )
  }
}
