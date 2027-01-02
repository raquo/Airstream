package com.raquo.airstream.fixtures

import com.raquo.airstream.AsyncUnitSpec
import org.scalajs.dom

import scala.scalajs.js

/** The expected results are what the real `fetch` did in Chrome 156. */
class FakeFetchSpec extends AsyncUnitSpec {

  private class Fixture {

    val log: Log = new Log

    val fakeFetch: FakeFetch = new FakeFetch(log)

    val controller: dom.AbortController = new dom.AbortController

    def fetch(): js.Promise[dom.Response] = {
      val init = new dom.RequestInit {}
      init.signal = controller.signal
      fakeFetch.fetch("https://example.invalid", init)
    }

    def logResult(name: String, promise: js.Promise[?]): Unit = {
      val onError: js.Function1[js.Any, Unit] = err => {
        val isReason = err eq controller.signal.asInstanceOf[js.Dynamic].reason.asInstanceOf[AnyRef]
        log += s"$name: ${if (isReason) "abort reason" else err.asInstanceOf[js.Dynamic].name}"
      }
      val onValue: js.Function1[Any, Unit] = {
        case value: String => log += s"$name: $value"
        case _ => log += s"$name: ok"
      }
      promise.asInstanceOf[js.Dynamic].applyDynamic("then")(onValue, onError)
    }
  }

  it("aborted before the request, or while waiting for the response") {
    val f = new Fixture
    import f._
    logResult("waiting", fetch())
    controller.abort()
    logResult("aborted before", fetch())

    delay(0) {
      assert(log.flush() == "fetch-1, fetch-2, waiting: abort reason, aborted before: abort reason")
    }
  }

  for {
    isLoaded <- List(false, true)
    isReadBefore <- List(false, true)
  } {
    it(s"aborted after we got the response, isLoaded = $isLoaded, isReadBefore = $isReadBefore") {
      val f = new Fixture
      import f._
      val promise = fetch()
      fakeFetch.request(1).respond()
      promise.toFuture.flatMap { response =>
        assert(log.flush() == "fetch-1")
        if (isLoaded) {
          fakeFetch.request(1).loadBody()
        }
        if (isReadBefore) {
          logResult("text", response.text())
        }
        delay(0) {
          assert(log.flush() == (
            if (!isReadBefore) "-" else if (isLoaded) "text-1, text: body-1" else "text-1"
          ))
          controller.abort()
          if (!isReadBefore) {
            logResult("text", response.text())
          }
        }.flatMap(_ => delay(0) {
          // Even if the whole body has arrived, it can't be read anymore
          assert(log.flush() == (
            if (!isReadBefore) "text-1, text: abort reason" else if (isLoaded) "-" else "text: abort reason"
          ))
        })
      }
    }
  }

  for (isBodyFirst <- List(true, false)) {
    it(s"several requests are aborted: they fail in the order they were sent, isBodyFirst = $isBodyFirst") {
      val f = new Fixture
      import f._
      if (!isBodyFirst) {
        logResult("waiting", fetch())
      }
      val promise = fetch()
      if (isBodyFirst) {
        logResult("waiting", fetch())
      }
      fakeFetch.request(if (isBodyFirst) 1 else 2).respond()
      promise.toFuture.flatMap { response =>
        logResult("text", response.text())
        delay(0) {
          assert(log.flush() == s"fetch-1, fetch-2, text-${if (isBodyFirst) 1 else 2}")
          controller.abort()
        }.flatMap(_ => delay(0) {
          assert(log.flush() == (
            if (isBodyFirst) "text: abort reason, waiting: abort reason"
            else "waiting: abort reason, text: abort reason"
          ))
        })
      }
    }
  }

  it("the body can only be read once") {
    val f = new Fixture
    import f._
    val promise = fetch()
    fakeFetch.request(1).respond()
    fakeFetch.request(1).loadBody()

    promise.toFuture.flatMap { response =>
      logResult("first", response.text())
      logResult("second", response.text())
      delay(0) {
        logResult("third", response.text())
      }
    }.flatMap(_ => delay(0) {
      assert(log.flush() ==
        "fetch-1, text-1, text-1, second: TypeError, first: body-1, text-1, third: TypeError"
      )
    })
  }
}
