package com.raquo.airstream.custom

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observable, Observer, Signal}
import com.raquo.airstream.custom.CustomSource.{GetIsStarted, GetStartIndex}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, TestableOwner}
import com.raquo.airstream.ownership.Subscription

import scala.collection.mutable
import scala.util.Success

/** `getIsStarted` and `getStartIndex` let the source's delayed callbacks check whether
  * they still belong to the current start.
  */
class CustomSourceIsStartedSpec extends UnitSpec with FailOnUnhandledErrors {

  /** Logs `getIsStarted()`, and for each start so far, if it's still the current one. */
  private class Source(isSignal: Boolean, log: Log) {

    var onStart: Int => Unit = _ => ()

    var onStop: Int => Unit = _ => ()

    private var getIsStarted: GetIsStarted = () => false

    private val isCurrentChecks: mutable.Buffer[() => Boolean] = mutable.Buffer()

    private def start(getStartIndex: GetStartIndex, _getIsStarted: GetIsStarted): Unit = {
      getIsStarted = _getIsStarted
      val startIndex = getStartIndex()
      isCurrentChecks += (() => getIsStarted() && getStartIndex() == startIndex)
      logState(s"start-$startIndex")
      onStart(startIndex)
    }

    private def stop(startIndex: Int): Unit = {
      logState(s"stop-$startIndex")
      onStop(startIndex)
    }

    val observable: Observable[Int] = {
      if (isSignal) {
        Signal.fromCustomSource[Int](
          initial = Success(0),
          start = (_, _, getStartIndex, getIsStarted) => start(getStartIndex, getIsStarted),
          stop = stop(_)
        )
      } else {
        EventStream.fromCustomSource[Int](
          start = (_, _, getStartIndex, getIsStarted) => start(getStartIndex, getIsStarted),
          stop = stop(_)
        )
      }
    }

    def logState(name: String): Unit = {
      val current = isCurrentChecks.zipWithIndex.collect { case (check, ix) if check() => ix + 1 }
      log += s"$name: isStarted=${getIsStarted()} current=${current.mkString("/")}"
    }
  }

  for (isSignal <- List(false, true)) {
    val name = if (isSignal) "signal" else "stream"

    it(s"$name: started, stopped, and restarted") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val source = new Source(isSignal, log)

      val sub1 = source.observable.addObserver(Observer.empty)
      source.logState("running")
      assert(log.flush() == "start-1: isStarted=true current=1, running: isStarted=true current=1")

      sub1.kill()
      source.logState("stopped")
      assert(log.flush() == "stop-1: isStarted=false current=, stopped: isStarted=false current=")

      source.observable.addObserver(Observer.empty)
      source.logState("running")
      assert(log.flush() == "start-2: isStarted=true current=2, running: isStarted=true current=2")
    }

    it(s"$name: restarted by its own stop callback") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val source = new Source(isSignal, log)
      source.onStop = startIndex => {
        if (startIndex == 1) {
          source.observable.addObserver(Observer.empty)
          source.logState("stop-1-end")
        }
      }

      val sub1 = source.observable.addObserver(Observer.empty)
      assert(log.flush() == "start-1: isStarted=true current=1")

      sub1.kill()
      assert(log.flush() == (
        "stop-1: isStarted=false current=, " +
          "start-2: isStarted=true current=2, " +
          "stop-1-end: isStarted=true current=2"
      ))
    }

    it(s"$name: still started if its only observer is replaced inside the start callback") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val source = new Source(isSignal, log)
      val bus = new EventBus[Observable[Int]]
      var maybeSub1: Option[Subscription] = None
      source.onStart = _ => {
        maybeSub1.foreach(_.kill())
        source.logState("removed")
        source.observable.addObserver(Observer.empty)
        source.logState("added")
      }

      // Merge it later, so that we have `sub1` when the source starts
      maybeSub1 = Some(
        bus.events
          .flatMapMerge(_.toStreamIfSignal(_.updates))
          .addObserver(Observer.empty)
      )
      bus.emit(source.observable)
      assert(log.flush() == (
        "start-1: isStarted=true current=1, " +
          "removed: isStarted=true current=1, " +
          "added: isStarted=true current=1"
      ))

      owner.killSubscriptions()
      assert(log.flush() == "stop-1: isStarted=false current=")
    }

    it(s"$name: stops after the start callback if that removes its only observer") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val source = new Source(isSignal, log)
      source.onStart = _ => {
        owner.killSubscriptions()
        source.logState("removed")
      }

      source.observable.addObserver(Observer.empty)
      assert(log.flush() == (
        "start-1: isStarted=true current=1, " +
          "removed: isStarted=true current=1, " +
          "stop-1: isStarted=false current="
      ))
    }
  }
}
