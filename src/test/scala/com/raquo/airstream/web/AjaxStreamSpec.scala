package com.raquo.airstream.web

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.EventStream
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, TestableOwner}

class AjaxStreamSpec extends UnitSpec with FailOnUnhandledErrors {

  // The browser throws right away in these cases, so no request is made
  List(
    "invalid URL" -> AjaxStream.get("http://[bad"),
    "invalid header name" -> AjaxStream.get("http://localhost:1/", headers = Map("bad header" -> "x"))
  ).foreach { case (name, stream) =>
    it(s"$name: emits the error every time it's started, and other streams still work") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val bus = new EventBus[String]
      // The error message depends on the environment
      val responses = stream.map(_.responseText).recover { case _ => Some("failed") }
      val merged = EventStream.merge(responses, bus.events)

      merged.addObserver(log.observer("obs1"))
      assert(log.flush() == "obs1: failed")

      bus.emit("a")
      assert(log.flush() == "obs1: a")

      owner.killSubscriptions()
      merged.addObserver(log.observer("obs2"))
      assert(log.flush() == "obs2: failed")
    }
  }
}
