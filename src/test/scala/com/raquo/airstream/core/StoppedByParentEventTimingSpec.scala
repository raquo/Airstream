package com.raquo.airstream.core

import com.raquo.airstream.AsyncUnitSpec
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{Log, TestableOwner}
import com.raquo.airstream.ownership.Subscription

/** Same as `StoppedByParentEventSpec`, for streams that emit asynchronously. */
class StoppedByParentEventTimingSpec extends AsyncUnitSpec {

  private val intervalMs: Int = 30

  /** Enough for all timers to fire */
  private val waitMs: Int = 80

  // `onStop` clears the timers, but then the event that stopped the stream sets a new
  // one, so if it's started again before that fires, the new observer gets that event.
  //
  // Ideally, the new observer would not get the event if the stream is restarted later,
  // and would get it only once if the stream is restarted right away.
  for {
    (name, makeChild, restartedLater, restartedRightAway) <-
      List[(String, EventStream[Int] => EventStream[Int], String, String)](
        ("delay(0)", _.delay(0), "obs2: 1", "obs2: 1, obs2: 1"),
        ("delay", _.delay(intervalMs), "obs2: 1", "obs2: 1, obs2: 1"),
        ("debounce", _.debounce(intervalMs), "obs2: 1", "obs2: 1"),
        ("throttle", _.throttle(intervalMs), "obs2: 1", "obs2: 1, obs2: 1"),
        ("throttle, leading = false", _.throttle(intervalMs, leading = false), "obs2: 1", "obs2: 1")
      )
    isRestartedLater <- List(true, false)
  } {
    val expected = if (isRestartedLater) restartedLater else restartedRightAway
    val label = if (!isRestartedLater && expected == "obs2: 1") "" else "[known limitation] "
    val action = if (isRestartedLater) "stopped" else "stopped and restarted"

    it(s"$label$name: $action by an observer of the source") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val bus = new EventBus[Int]
      val child = makeChild(bus.events)
      var maybeSub: Option[Subscription] = None
      bus.events.foreach { value =>
        if (value == 1) {
          log += "kill"
          maybeSub.get.kill()
          if (!isRestartedLater) maybeSub = Some(child.addObserver(log.observer("obs2")))
        }
      }
      maybeSub = Some(child.addObserver(log.observer("obs1")))

      bus.emit(1)
      assert(log.flush() == "kill")

      if (isRestartedLater) maybeSub = Some(child.addObserver(log.observer("obs2")))
      assert(log.flush() == "-")

      for {
        _ <- delay(waitMs) {
          assert(log.flush() == expected)
          bus.emit(2)
          assert(log.flush() == "-")
        }
        _ <- delay(waitMs) {
          assert(log.flush() == "obs2: 2")
          maybeSub.get.kill()
        }
        result <- delay(waitMs) {
          assert(log.flush() == "-")
        }
      } yield result
    }
  }
}
