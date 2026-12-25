package com.raquo.airstream.core

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.custom.{CustomSource, CustomStreamSource}
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedSignal, LoggedSource, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.Subscription

import scala.collection.mutable

/** A custom source's `stop` callback can add observers. If they observe the same source,
  * directly or via other observables, everything that was stopping needs to start again.
  *
  * All tests check the exact sequence of starts, stops and events.
  */
class RestartWhileStoppingSpec extends UnitSpec with FailOnUnhandledErrors {

  private val stream: (String, Log) => LoggedStream = new LoggedStream(_, _)

  private val signal: (String, Log) => LoggedSignal = new LoggedSignal(_, _)

  /** Each test does this, and logs what happens at every step:
    *
    *  1. start `obs1`                                     | a emits 10 | b emits 11
    *  2. stop `obs1`. `a` or `b`'s `stop` starts `obs2`   | a emits 20 | b emits 21
    *  3. stop `obs2`
    *  4. start `obs3`                                     | a emits 30 | b emits 31
    *  5. stop `obs3`
    *
    * If there is no `b`, `a` emits both values.
    */
  private def testRestart(
    name: String,
    a: LoggedSource,
    maybeB: Option[LoggedSource],
    log: Log,
    observable: Observable[Any],
    isRestartedByA: Boolean,
    expected: List[String]
  ): Unit = {
    it(s"$name restarted from the stop callback of `${if (isRestartedByA) "a" else "b"}`") {
      implicit val owner: TestableOwner = new TestableOwner

      def start(observerName: String): Subscription = {
        observable.foreach(v => log += s"$observerName: $v")
      }

      def emitFromAll(value: Int): String = {
        a.emit(value)
        val log1 = log.flush()
        maybeB.getOrElse(a).emit(value + 1)
        s" | $log1 | ${log.flush()}"
      }

      var maybeSub2: Option[Subscription] = None
      val stoppingSource = if (isRestartedByA) a else maybeB.get
      stoppingSource.onStop = _ => {
        if (maybeSub2.isEmpty) {
          maybeSub2 = Some(start("obs2"))
        }
      }

      val sub1 = start("obs1")
      val run1 = log.flush() + emitFromAll(10)

      sub1.kill()
      val run2 = log.flush() + emitFromAll(20)

      maybeSub2.get.kill()
      val stop2 = log.flush()

      val sub3 = start("obs3")
      val run3 = log.flush() + emitFromAll(30)

      sub3.kill()
      val stop3 = log.flush()

      assert(List(run1, run2, stop2, run3, stop3) == expected)
    }
  }

  /** `a` is the only parent */
  private def testOneParent[A <: LoggedSource](
    name: String,
    makeA: (String, Log) => A
  )(
    make: A => Observable[Any]
  )(
    expected: String*
  ): Unit = {
    val log = new Log
    val a = makeA("a", log)
    testRestart(name, a, None, log, make(a), isRestartedByA = true, expected.toList)
  }

  private def testTwoParents[A <: LoggedSource, B <: LoggedSource](
    name: String,
    makeA: (String, Log) => A,
    makeB: (String, Log) => B
  )(
    make: (A, B) => Observable[Any]
  )(
    restartedByA: List[String],
    restartedByB: List[String]
  ): Unit = {
    for (isRestartedByA <- List(true, false)) {
      val log = new Log
      val a = makeA("a", log)
      val b = makeB("b", log)
      val expected = if (isRestartedByA) restartedByA else restartedByB
      testRestart(name, a, Some(b), log, make(a, b), isRestartedByA, expected)
    }
  }

  // -- One parent

  testOneParent("stream", stream)(_.observable)(
    "a-start-1 | obs1: 10 | obs1: 11",
    "a-stop-1, a-start-2 | obs2: 20 | obs2: 21",
    "a-stop-2",
    "a-start-3 | obs3: 30 | obs3: 31",
    "a-stop-3"
  )

  testOneParent("signal", signal)(_.observable)(
    "obs1: 0, a-start-1 | obs1: 10 | obs1: 11",
    "a-stop-1, obs2: 11, a-start-2 | obs2: 20 | obs2: 21",
    "a-stop-2",
    "obs3: 21, a-start-3 | obs3: 30 | obs3: 31",
    "a-stop-3"
  )

  testOneParent("stream.map", stream)(_.observable.map(_ + 1))(
    "a-start-1 | obs1: 11 | obs1: 12",
    "a-stop-1, a-start-2 | obs2: 21 | obs2: 22",
    "a-stop-2",
    "a-start-3 | obs3: 31 | obs3: 32",
    "a-stop-3"
  )

  testOneParent("signal.map", signal)(_.observable.map(_ + 1))(
    "obs1: 1, a-start-1 | obs1: 11 | obs1: 12",
    "a-stop-1, obs2: 12, a-start-2 | obs2: 21 | obs2: 22",
    "a-stop-2",
    "obs3: 22, a-start-3 | obs3: 31 | obs3: 32",
    "a-stop-3"
  )

  testOneParent("stream.startWith", stream)(_.observable.startWith(0))(
    "obs1: 0, a-start-1 | obs1: 10 | obs1: 11",
    "a-stop-1, obs2: 11, a-start-2 | obs2: 20 | obs2: 21",
    "a-stop-2",
    "obs3: 21, a-start-3 | obs3: 30 | obs3: 31",
    "a-stop-3"
  )

  testOneParent("signal.updates", signal)(_.observable.updates)(
    "a-start-1 | obs1: 10 | obs1: 11",
    "a-stop-1, a-start-2 | obs2: 20 | obs2: 21",
    "a-stop-2",
    "a-start-3 | obs3: 30 | obs3: 31",
    "a-stop-3"
  )

  testOneParent("stream.distinct", stream)(_.observable.distinct)(
    "a-start-1 | obs1: 10 | obs1: 11",
    "a-stop-1, a-start-2 | obs2: 20 | obs2: 21",
    "a-stop-2",
    "a-start-3 | obs3: 30 | obs3: 31",
    "a-stop-3"
  )

  testOneParent("stream.take(resetOnStop)", stream)(_.observable.take(1, resetOnStop = true))(
    "a-start-1 | obs1: 10 | -",
    "a-stop-1, a-start-2 | obs2: 20 | -",
    "a-stop-2",
    "a-start-3 | obs3: 30 | -",
    "a-stop-3"
  )

  testOneParent("stream.drop(resetOnStop)", stream)(_.observable.drop(1, resetOnStop = true))(
    "a-start-1 | - | obs1: 11",
    "a-stop-1, a-start-2 | - | obs2: 21",
    "a-stop-2",
    "a-start-3 | - | obs3: 31",
    "a-stop-3"
  )

  testOneParent("signal.scanLeft", signal)(_.observable.scanLeft(0)(_ + _))(
    "obs1: 0, a-start-1 | obs1: 10 | obs1: 21",
    "a-stop-1, obs2: 21, a-start-2 | obs2: 41 | obs2: 62",
    "a-stop-2",
    "obs3: 62, a-start-3 | obs3: 92 | obs3: 123",
    "a-stop-3"
  )

  // #TODO[Bug] This only checks the observable itself. The debugger calls its own start and
  //  stop callbacks in the wrong order in this case.
  testOneParent("stream.debugSpyLifecycle", stream)(_.observable.debugSpyLifecycle(_ => (), () => ()))(
    "a-start-1 | obs1: 10 | obs1: 11",
    "a-stop-1, a-start-2 | obs2: 20 | obs2: 21",
    "a-stop-2",
    "a-start-3 | obs3: 30 | obs3: 31",
    "a-stop-3"
  )

  testOneParent("signal.splitSeq.flatMapSwitch", signal)(_.observable.map(List(_)).splitSeq(_ => "key")(identity).flatMapSwitch(_.head))(
    "obs1: 0, a-start-1 | obs1: 10 | obs1: 11",
    "a-stop-1, obs2: 11, a-start-2 | obs2: 20 | obs2: 21",
    "a-stop-2",
    "obs3: 21, a-start-3 | obs3: 30 | obs3: 31",
    "a-stop-3"
  )

  // -- Several parents

  testTwoParents("merge", stream, stream)(
    (a, b) => EventStream.merge(a.observable, b.observable)
  )(
    restartedByA = List(
      "a-start-1, b-start-1 | obs1: 10 | obs1: 11",
      "a-stop-1, a-start-2 | obs2: 20 | obs2: 21",
      "a-stop-2, b-stop-1",
      "a-start-3, b-start-2 | obs3: 30 | obs3: 31",
      "a-stop-3, b-stop-2"
    ),
    restartedByB = List(
      "a-start-1, b-start-1 | obs1: 10 | obs1: 11",
      "a-stop-1, b-stop-1, a-start-2, b-start-2 | obs2: 20 | obs2: 21",
      "a-stop-2, b-stop-2",
      "a-start-3, b-start-3 | obs3: 30 | obs3: 31",
      "a-stop-3, b-stop-3"
    )
  )

  testTwoParents("stream.combineWith(stream)", stream, stream)(
    (a, b) => a.observable.combineWith(b.observable)
  )(
    restartedByA = List(
      "a-start-1, b-start-1 | - | obs1: (10,11)",
      "a-stop-1, a-start-2 | obs2: (20,11) | obs2: (20,21)",
      "a-stop-2, b-stop-1",
      "a-start-3, b-start-2 | obs3: (30,21) | obs3: (30,31)",
      "a-stop-3, b-stop-2"
    ),
    restartedByB = List(
      "a-start-1, b-start-1 | - | obs1: (10,11)",
      "a-stop-1, b-stop-1, a-start-2, b-start-2 | obs2: (20,11) | obs2: (20,21)",
      "a-stop-2, b-stop-2",
      "a-start-3, b-start-3 | obs3: (30,21) | obs3: (30,31)",
      "a-stop-3, b-stop-3"
    )
  )

  testTwoParents("signal.combineWith(signal)", signal, signal)(
    (a, b) => a.observable.combineWith(b.observable)
  )(
    restartedByA = List(
      "obs1: (0,0), a-start-1, b-start-1 | obs1: (10,0) | obs1: (10,11)",
      "a-stop-1, obs2: (10,11), a-start-2 | obs2: (20,11) | obs2: (20,21)",
      "a-stop-2, b-stop-1",
      "obs3: (20,21), a-start-3, b-start-2 | obs3: (30,21) | obs3: (30,31)",
      "a-stop-3, b-stop-2"
    ),
    restartedByB = List(
      "obs1: (0,0), a-start-1, b-start-1 | obs1: (10,0) | obs1: (10,11)",
      "a-stop-1, b-stop-1, obs2: (10,11), a-start-2, b-start-2 | obs2: (20,11) | obs2: (20,21)",
      "a-stop-2, b-stop-2",
      "obs3: (20,21), a-start-3, b-start-3 | obs3: (30,21) | obs3: (30,31)",
      "a-stop-3, b-stop-3"
    )
  )

  testTwoParents("stream.withCurrentValueOf(signal)", stream, signal)(
    (a, b) => a.observable.withCurrentValueOf(b.observable)
  )(
    restartedByA = List(
      "a-start-1, b-start-1 | obs1: (10,0) | -",
      "a-stop-1, a-start-2 | obs2: (20,11) | -",
      "a-stop-2, b-stop-1",
      "a-start-3, b-start-2 | obs3: (30,21) | -",
      "a-stop-3, b-stop-2"
    ),
    restartedByB = List(
      "a-start-1, b-start-1 | obs1: (10,0) | -",
      "a-stop-1, b-stop-1, a-start-2, b-start-2 | obs2: (20,11) | -",
      "a-stop-2, b-stop-2",
      "a-start-3, b-start-3 | obs3: (30,21) | -",
      "a-stop-3, b-stop-3"
    )
  )

  testTwoParents("merge(a, a.map, b)", stream, stream)(
    (a, b) => EventStream.merge(a.observable, a.observable.map(_ + 100), b.observable)
  )(
    restartedByA = List(
      "a-start-1, b-start-1 | obs1: 10, obs1: 110 | obs1: 11",
      "a-stop-1, a-start-2 | obs2: 20, obs2: 120 | obs2: 21",
      "a-stop-2, b-stop-1",
      "a-start-3, b-start-2 | obs3: 30, obs3: 130 | obs3: 31",
      "a-stop-3, b-stop-2"
    ),
    restartedByB = List(
      "a-start-1, b-start-1 | obs1: 10, obs1: 110 | obs1: 11",
      "a-stop-1, b-stop-1, a-start-2, b-start-2 | obs2: 20, obs2: 120 | obs2: 21",
      "a-stop-2, b-stop-2",
      "a-start-3, b-start-3 | obs3: 30, obs3: 130 | obs3: 31",
      "a-stop-3, b-stop-3"
    )
  )

  // -- Flattening. `a` is the parent, `b` is the inner observable.

  testTwoParents("stream.flatMapSwitch(same stream)", stream, stream)(
    (a, b) => a.observable.flatMapSwitch(_ => b.observable)
  )(
    restartedByA = List(
      "a-start-1 | b-start-1 | obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1 | b-start-1 | obs1: 11",
      "b-stop-1, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("stream.flatMapSwitch(new stream)", stream, stream)(
    (a, b) => a.observable.flatMapSwitch(_ => b.observable.map(identity))
  )(
    restartedByA = List(
      "a-start-1 | b-start-1 | obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1 | b-start-1 | obs1: 11",
      "b-stop-1, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("signal.flatMapSwitch(same stream)", signal, stream)(
    (a, b) => a.observable.flatMapSwitch(_ => b.observable)
  )(
    restartedByA = List(
      "a-start-1, b-start-1 | - | obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1, b-start-1 | - | obs1: 11",
      "b-stop-1, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("signal.flatMapSwitch(new stream)", signal, stream)(
    (a, b) => a.observable.flatMapSwitch(_ => b.observable.map(identity))
  )(
    restartedByA = List(
      "a-start-1, b-start-1 | - | obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1, b-start-1 | - | obs1: 11",
      "b-stop-1, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("stream.flatMapSwitch(same signal)", stream, signal)(
    (a, b) => a.observable.flatMapSwitch(_ => b.observable)
  )(
    restartedByA = List(
      "a-start-1 | obs1: 0, b-start-1 | obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1 | obs1: 0, b-start-1 | obs1: 11",
      "b-stop-1, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("stream.flatMapSwitch(new signal)", stream, signal)(
    (a, b) => a.observable.flatMapSwitch(_ => b.observable.map(identity))
  )(
    restartedByA = List(
      "a-start-1 | obs1: 0, b-start-1 | obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | obs2: 11 | obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | obs3: 21 | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1 | obs1: 0, b-start-1 | obs1: 11",
      "b-stop-1, b-start-2 | obs2: 11 | obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | obs3: 21 | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("signal.flatMapSwitch(same signal)", signal, signal)(
    (a, b) => a.observable.flatMapSwitch(_ => b.observable)
  )(
    restartedByA = List(
      "obs1: 0, a-start-1, b-start-1 | - | obs1: 11",
      "b-stop-1, a-stop-1, obs2: 11, a-start-2, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-2",
      "obs3: 21, a-start-3, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "obs1: 0, a-start-1, b-start-1 | - | obs1: 11",
      "b-stop-1, obs2: 11, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-1",
      "obs3: 21, a-start-2, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("signal.flatMapSwitch(new signal)", signal, signal)(
    (a, b) => a.observable.flatMapSwitch(_ => b.observable.map(identity))
  )(
    restartedByA = List(
      "obs1: 0, a-start-1, b-start-1 | obs1: 0 | obs1: 11",
      "b-stop-1, a-stop-1, obs2: 11, a-start-2, b-start-2 | obs2: 11 | obs2: 21",
      "b-stop-2, a-stop-2",
      "obs3: 21, a-start-3, b-start-3 | obs3: 21 | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "obs1: 0, a-start-1, b-start-1 | obs1: 0 | obs1: 11",
      "b-stop-1, obs2: 11, b-start-2 | obs2: 11 | obs2: 21",
      "b-stop-2, a-stop-1",
      "obs3: 21, a-start-2, b-start-3 | obs3: 21 | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("stream.flatMapMerge(same stream)", stream, stream)(
    (a, b) => a.observable.flatMapMerge(_ => b.observable)
  )(
    restartedByA = List(
      "a-start-1 | b-start-1 | obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1 | b-start-1 | obs1: 11",
      "b-stop-1, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("stream.flatMapMerge(new stream)", stream, stream)(
    (a, b) => a.observable.flatMapMerge(_ => b.observable.map(identity))
  )(
    restartedByA = List(
      "a-start-1 | b-start-1 | obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | - | obs2: 21, obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | - | obs3: 31, obs3: 31, obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1 | b-start-1 | obs1: 11",
      "b-stop-1, b-start-2 | - | obs2: 21, obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | - | obs3: 31, obs3: 31, obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("signal.flatMapMerge(same stream)", signal, stream)(
    (a, b) => a.observable.flatMapMerge(_ => b.observable)
  )(
    restartedByA = List(
      "a-start-1, b-start-1 | - | obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1, b-start-1 | - | obs1: 11",
      "b-stop-1, b-start-2 | - | obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | - | obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  testTwoParents("signal.flatMapMerge(new stream)", signal, stream)(
    (a, b) => a.observable.flatMapMerge(_ => b.observable.map(identity))
  )(
    restartedByA = List(
      "a-start-1, b-start-1 | - | obs1: 11, obs1: 11",
      "b-stop-1, a-stop-1, a-start-2, b-start-2 | - | obs2: 21, obs2: 21, obs2: 21",
      "b-stop-2, a-stop-2",
      "a-start-3, b-start-3 | - | obs3: 31, obs3: 31, obs3: 31, obs3: 31",
      "b-stop-3, a-stop-3"
    ),
    restartedByB = List(
      "a-start-1, b-start-1 | - | obs1: 11, obs1: 11",
      "b-stop-1, b-start-2 | - | obs2: 21, obs2: 21, obs2: 21",
      "b-stop-2, a-stop-1",
      "a-start-2, b-start-3 | - | obs3: 31, obs3: 31, obs3: 31, obs3: 31",
      "b-stop-3, a-stop-2"
    )
  )

  // -- Other ways to restart

  for ((kind, makeSource) <- List[(String, (String, Log) => LoggedSource)](
    ("stream", stream),
    ("signal", signal)
  )) {

    it(s"$kind restarted from its stop callback several times in a row") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val a = makeSource("a", log)
      a.onStop = startIndex => {
        if (startIndex < 4) a.observable.foreach(_ => ()).kill()
      }

      a.observable.foreach(_ => ()).kill()
      assert(log.flush() ==
        "a-start-1, a-stop-1, a-start-2, a-stop-2, a-start-3, a-stop-3, a-start-4, a-stop-4"
      )
    }

    it(s"$kind restarted from its stop callback by several observers") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val a = makeSource("a", log)
      val subs = mutable.Buffer[Subscription]()
      a.onStop = startIndex => {
        if (startIndex == 1) {
          subs += a.observable.foreach(v => log += s"obs2: $v")
          subs += a.observable.foreach(v => log += s"obs3: $v")
        }
      }

      a.observable.foreach(_ => ()).kill()
      if (kind == "stream") {
        assert(log.flush() == "a-start-1, a-stop-1, a-start-2")
      } else {
        assert(log.flush() == "a-start-1, a-stop-1, obs2: 0, a-start-2, obs3: 0")
      }

      a.emit(1)
      assert(log.flush() == "obs2: 1, obs3: 1")

      subs(0).kill()
      assert(log.flush() == "-")

      a.emit(2)
      assert(log.flush() == "obs3: 2")

      subs(1).kill()
      assert(log.flush() == "a-stop-2")
    }

    it(s"$kind stopped by its own event, and restarted from its stop callback") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val a = makeSource("a", log)
      var maybeSub2: Option[Subscription] = None
      a.onStop = startIndex => {
        if (startIndex == 1) {
          maybeSub2 = Some(a.observable.foreach(v => log += s"obs2: $v"))
        }
      }
      var maybeSub1: Option[Subscription] = None
      maybeSub1 = Some(a.observable.foreach { v =>
        log += s"obs1: $v"
        if (v == 1) maybeSub1.get.kill()
      })
      log.flush()

      a.emit(1)
      if (kind == "stream") {
        assert(log.flush() == "obs1: 1, a-stop-1, a-start-2")
      } else {
        // obs2 gets the signal's current value once
        assert(log.flush() == "obs1: 1, a-stop-1, obs2: 1, a-start-2")
      }

      a.emit(2)
      assert(log.flush() == "obs2: 2")

      maybeSub2.get.kill()
      assert(log.flush() == "a-stop-2")
    }
  }

  it("[known limitation] merge: emits an event twice, if it's emitted right after the restart") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = stream("a", log)
    val b = stream("b", log)
    val merged = EventStream.merge(a.observable, b.observable)
    var maybeSub2: Option[Subscription] = None
    a.onStop = startIndex => {
      if (startIndex == 1) {
        maybeSub2 = Some(merged.foreach(v => log += s"obs2: $v"))
        // `b` has the same observer twice until `merged` is done stopping
        b.emit(1)
      }
    }

    val sub1 = merged.foreach(v => log += s"obs1: $v")
    assert(log.flush() == "a-start-1, b-start-1")

    sub1.kill()
    assert(log.flush() == "a-stop-1, a-start-2, obs2: 1, obs2: 1")

    b.emit(2)
    assert(log.flush() == "obs2: 2")

    maybeSub2.get.kill()
    assert(log.flush() == "a-stop-2, b-stop-1")
  }

  it("Config.when is evaluated for each start") {
    // The second run is started from inside the first run's stop callback
    for (shouldStart <- List(Set(1), Set(2), Set(1, 2), Set.empty[Int])) {
      withClue(s"shouldStart = $shouldStart:") {
        implicit val owner: TestableOwner = new TestableOwner
        val log = mutable.Buffer[String]()
        var maybeSub2: Option[Subscription] = None

        lazy val source: EventStream[Int] = new CustomStreamSource[Int](
          (_, _, getStartIndex, _) =>
            CustomSource.Config(
              onWillStart = () => log += s"willStart-${getStartIndex()}",
              onStart = () => log += s"start-${getStartIndex()}",
              onStop = () => {
                log += s"stop-${getStartIndex()}"
                if (getStartIndex() == 1) {
                  maybeSub2 = Some(source.foreach(_ => ()))
                }
              }
            ).when(() => shouldStart(getStartIndex()))
        )

        source.foreach(_ => ()).kill()
        val sub2 = maybeSub2.getOrElse(source.foreach(_ => ()))
        sub2.kill()

        val expected = List(1, 2).filter(shouldStart).flatMap { ix =>
          List(s"willStart-$ix", s"start-$ix", s"stop-$ix")
        }
        assert(log.toList == expected)
      }
    }
  }
}
