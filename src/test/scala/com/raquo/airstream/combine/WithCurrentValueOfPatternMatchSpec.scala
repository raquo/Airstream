package com.raquo.airstream.combine

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.Observer
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.TestableOwner
import com.raquo.airstream.state.Var

import scala.collection.mutable

/** Guards against false "unreachable case" warnings (E030, E121) when pattern
  * matching on tuples produced by `withCurrentValueOf` / `combineWith`.
  *
  * Scala 3.8+ does not reduce match types (e.g. tuplez's `Tuple.Concat`) in
  * `c.Composed` when checking pattern reachability, so a match-typed `Composed`
  * makes reachable cases look unreachable. tuplez 0.5.0-M3 has this problem;
  * tulz-app/tuplez#184 fixes it by inferring `Composed` as a plain
  * tuple type.
  *
  * On Scala 3, warnings in this file are fatal (see `-Wconf:src=...` in build.sbt),
  * so a regression fails compilation. The assertions check that the cases match.
  */
class WithCurrentValueOfPatternMatchSpec extends UnitSpec {

  it("`.map` with a Some/None pattern and a trailing `case _` (E030 + E121)") {

    implicit val testOwner: TestableOwner = new TestableOwner

    val bus = new EventBus[Int]
    val preset = Var("preset")
    val maybeA = Var(Option("a"))
    val maybeB = Var(Option(1L))

    val results = mutable.Buffer[String]()

    val stream =
      bus.events
        .withCurrentValueOf(preset.signal, maybeA.signal, maybeB.signal)
        .map {
          case (n, p, Some(a), Some(b)) => s"$n-$p-$a-$b"
          case _                        => "none"
        }

    stream.addObserver(Observer(results += _))

    bus.writer.onNext(7)
    // The Some/Some case is reachable
    results shouldBe mutable.Buffer("7-preset-a-1")

    results.clear()

    maybeA.set(None)
    bus.writer.onNext(8)
    // ...and so is the `case _`
    results shouldBe mutable.Buffer("none")
  }

  it("`.collect` with a Some pattern across a 5-tuple (E030)") {

    implicit val testOwner: TestableOwner = new TestableOwner

    val bus = new EventBus[Int]
    val maybeX = Var(Option("x"))
    val maybeY = Var(Option("y"))
    val lup = Var("lup")
    val maybeZ = Var(Option("z"))

    val results = mutable.Buffer[(Int, String, String, String, String)]()

    val stream =
      bus.events
        .withCurrentValueOf(maybeX.signal, maybeY.signal, lup.signal, maybeZ.signal)
        .collect { case (ev, Some(x), Some(y), l, Some(z)) => (ev, x, y, l, z) }

    stream.addObserver(Observer(results += _))

    bus.writer.onNext(5)
    // The collected case is reachable
    results shouldBe mutable.Buffer((5, "x", "y", "lup", "z"))

    results.clear()

    maybeY.set(None)
    bus.writer.onNext(6)
    // Some(y) no longer matches, so nothing is collected
    results shouldBe mutable.Buffer()
  }
}
