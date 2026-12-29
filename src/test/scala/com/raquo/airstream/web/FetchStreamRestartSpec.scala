package com.raquo.airstream.web

import com.raquo.airstream.AsyncUnitSpec
import com.raquo.airstream.core.EventStream
import com.raquo.airstream.fixtures.{Log, TestableOwner}
import org.scalajs.dom

import scala.scalajs.js

/** Requests are emitted asynchronously, so unlike `FetchStreamSpec`, this needs to wait. */
class FetchStreamRestartSpec extends AsyncUnitSpec {

  private class Fixture {

    implicit val owner: TestableOwner = new TestableOwner

    val log: Log = new Log

    var shouldFetchThrow: Boolean = false

    private var numRequests = 0

    private val fakeFetch: js.Function2[String, dom.RequestInit, js.Promise[dom.Response]] = (_, init) => {
      numRequests += 1
      val requestIndex = numRequests
      log += s"fetch-$requestIndex"
      if (shouldFetchThrow) {
        throw new Exception(s"fetch-$requestIndex-error")
      }
      // Our responses are errors too, because we don't have a real `dom.Response` here
      val response = new js.Promise[dom.Response]((_, reject) => {
        // Like the real `fetch`, fail when the request is aborted
        init.signal.foreach(_.onabort = () => reject(js.Error(s"abort-$requestIndex")))
        js.timers.setTimeout(5) {
          reject(js.Error(s"response-$requestIndex"))
        }
      })
      // This handles the error. Without this, Node.js could exit before `FetchStream`
      // gets to it.
      response.toFuture
      response
    }

    /** `fetch` is only called when the stream is started, so we don't need the fake one
      * after that, and it can't affect other tests.
      */
    def withFakeFetch[A](run: => A): A = {
      val globalThis = js.Dynamic.global.globalThis
      val previousFetch = globalThis.fetch
      globalThis.fetch = fakeFetch
      try run finally globalThis.fetch = previousFetch
    }
  }

  // The first request is emitted in `setTimeout`. That must not happen after the
  // restart, otherwise `obs2` would also get the first request's error.
  it("abortOnStop: stopped and restarted right away, only emits the new request") {
    val f = new Fixture
    import f._
    val stream: EventStream[String] = FetchStream.get("https://example.invalid", _.abortOnStop())
    val sub2 = withFakeFetch {
      stream.addObserver(log.observer("obs1")).kill()
      stream.addObserver(log.observer("obs2"))
    }
    assert(log.flush() == "fetch-1, fetch-2")

    delay(50) {
      sub2.kill()
      assert(log.flush() == "obs2: ERR Error: response-2")
    }
  }

  it("stopped and restarted right away, but `fetch` throws: only emits that error") {
    val f = new Fixture
    import f._
    val stream: EventStream[String] = FetchStream.get("https://example.invalid")
    val sub2 = withFakeFetch {
      stream.addObserver(log.observer("obs1")).kill()
      shouldFetchThrow = true
      stream.addObserver(log.observer("obs2"))
    }
    assert(log.flush() == "fetch-1, fetch-2, obs2: ERR fetch-2-error")

    delay(50) {
      sub2.kill()
      assert(log.flush() == "-")
    }
  }

  // Here, there's no new request, so the restarted stream must still emit the first one.
  it("emitOnce: stopped and restarted right away, emits the first request") {
    val f = new Fixture
    import f._
    val stream: EventStream[String] = FetchStream.get("https://example.invalid", _.emitOnce(true))
    val sub2 = withFakeFetch {
      stream.addObserver(log.observer("obs1")).kill()
      stream.addObserver(log.observer("obs2"))
    }
    assert(log.flush() == "fetch-1")

    delay(50) {
      sub2.kill()
      assert(log.flush() == "obs2: ERR Error: response-1")
    }
  }
}
