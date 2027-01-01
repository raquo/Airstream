package com.raquo.airstream.web

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.EventStream
import com.raquo.airstream.fixtures.{Log, OnWillStartStream}
import com.raquo.airstream.ownership.ManualOwner
import org.scalajs.dom

import scala.collection.mutable
import scala.scalajs.js

final class FetchStreamSpec extends UnitSpec {

  it("stopping a fetch unsubscribes from its cancellation source") {
    val previousFetch = js.Dynamic.global.globalThis.fetch
    val owner = new ManualOwner()
    var abortSourceActive = false
    val abortSource = EventStream.fromCustomSource[Any](
      start = (_, _, _, _) => { abortSourceActive = true },
      stop = _ => { abortSourceActive = false }
    )

    // Keep the request pending. This test exercises subscriptions, not networking.
    js.Dynamic.global.globalThis.fetch = (
      (_: String, _: dom.RequestInit) => {
        new js.Promise[dom.Response]((_, _) => ())
      }
    ): js.Function2[String, dom.RequestInit, js.Promise[dom.Response]]

    try {
      val stream = FetchStream.get("https://example.invalid", _.abortStream(abortSource))
      stream.foreach(_ => ())(owner)
      assert(abortSourceActive)

      owner.killSubscriptions()
      assert(!abortSourceActive, "Cancellation source remains subscribed after the fetch stops")
    } finally {
      owner.killSubscriptions()
      js.Dynamic.global.globalThis.fetch = previousFetch
    }
  }

  it("restarting an abortOnStop fetch uses a non-aborted signal") {
    val previousFetch = js.Dynamic.global.globalThis.fetch
    val owner = new ManualOwner()
    val requestSignals = mutable.Buffer.empty[dom.AbortSignal]
    val abortedAtRequest = mutable.Buffer.empty[Boolean]

    js.Dynamic.global.globalThis.fetch = (
      (_: String, init: dom.RequestInit) => {
        val signal = init.signal.get
        requestSignals += signal
        abortedAtRequest += signal.aborted
        new js.Promise[dom.Response]((_, _) => ())
      }
    ): js.Function2[String, dom.RequestInit, js.Promise[dom.Response]]

    try {
      val stream = FetchStream.get("https://example.invalid", _.abortOnStop())
      stream.foreach(_ => ())(owner)
      assert(abortedAtRequest.toList == List(false))

      owner.killSubscriptions()
      assert(requestSignals.head.aborted, "Stopping must actually abort the first request")

      stream.foreach(_ => ())(owner)
      assert(abortedAtRequest.toList == List(false, false))
      assert(requestSignals(0) ne requestSignals(1))
    } finally {
      owner.killSubscriptions()
      js.Dynamic.global.globalThis.fetch = previousFetch
    }
  }

  it("restarting from the abort source's stop callback aborts the old request, not the new one") {
    val previousFetch = js.Dynamic.global.globalThis.fetch
    val owner = new ManualOwner()
    val log = new Log
    var numRequests = 0
    var emitAbort: Any => Unit = _ => ()

    js.Dynamic.global.globalThis.fetch = (
      (_: String, init: dom.RequestInit) => {
        numRequests += 1
        val requestIndex = numRequests
        val signal = init.signal.get
        log += s"fetch-$requestIndex(aborted=${signal.aborted})"
        signal.asInstanceOf[dom.EventTarget].addEventListener[dom.Event](
          "abort",
          (_: dom.Event) => log += s"abort-$requestIndex"
        )
        new js.Promise[dom.Response]((_, _) => ())
      }
    ): js.Function2[String, dom.RequestInit, js.Promise[dom.Response]]

    try {
      lazy val abortSource: EventStream[Any] = EventStream.fromCustomSource[Any](
        start = (fireEvent, _, getStartIndex, _) => {
          emitAbort = fireEvent
          log += s"abortSource-start-${getStartIndex()}"
        },
        stop = startIndex => {
          log += s"abortSource-stop-$startIndex"
          if (startIndex == 1) {
            stream.foreach(_ => ())(owner)
          }
        }
      )
      lazy val stream: EventStream[String] = {
        FetchStream.get("https://example.invalid", _.abortStream(abortSource), _.abortOnStop())
      }

      val sub1 = stream.foreach(_ => ())(owner)
      assert(log.flush() == "abortSource-start-1, fetch-1(aborted=false)")

      sub1.kill()
      assert(log.flush() ==
        "abort-1, abortSource-stop-1, abortSource-start-2, fetch-2(aborted=false)"
      )

      // The abort source still works for the new request
      emitAbort(())
      assert(log.flush() == "abort-2")

      owner.killSubscriptions()
      assert(log.flush() == "abortSource-stop-2")

      stream.foreach(_ => ())(owner)
      assert(log.flush() == "abortSource-start-3, fetch-3(aborted=false)")

      owner.killSubscriptions()
      assert(log.flush() == "abort-3, abortSource-stop-3")
    } finally {
      owner.killSubscriptions()
      js.Dynamic.global.globalThis.fetch = previousFetch
    }
  }

  /** Logs what the streams do when they're starting and stopping. */
  private class StartFixture {

    val owner: ManualOwner = new ManualOwner

    val log: Log = new Log

    var shouldFetchThrow: Boolean = false

    private var numRequests = 0

    private val fakeFetch: js.Function2[String, dom.RequestInit, js.Promise[dom.Response]] = (_, init) => {
      numRequests += 1
      val requestIndex = numRequests
      log += s"fetch-$requestIndex"
      init.signal.foreach(_.onabort = () => log += s"abort-$requestIndex")
      if (shouldFetchThrow) {
        throw new Exception(s"fetch-$requestIndex-error")
      }
      new js.Promise[dom.Response]((_, _) => ())
    }

    /** `shouldStart` is called in `onWillStart`, and `start` is called in `onStart`. */
    def source(name: String): EventStream[String] = {
      EventStream.fromCustomSource[String](
        shouldStart = _ => {
          log += s"$name-willStart"
          true
        },
        start = (_, _, _, _) => log += s"$name-start",
        stop = _ => log += s"$name-stop"
      )
    }

    def withFakeFetch(run: => Unit): Unit = {
      val globalThis = js.Dynamic.global.globalThis
      val previousFetch = globalThis.fetch
      globalThis.fetch = fakeFetch
      try run finally {
        owner.killSubscriptions()
        globalThis.fetch = previousFetch
      }
    }
  }

  it("sends the request and starts the abort source in onStart, not in onWillStart") {
    val f = new StartFixture
    import f._

    withFakeFetch {
      val stream = EventStream.merge(
        FetchStream.get("https://example.invalid", _.abortStream(source("abortSource"))),
        source("other")
      )

      val sub1 = stream.addObserver(log.observer("obs"))(owner)
      assert(log.flush() ==
        "abortSource-willStart, other-willStart, abortSource-start, fetch-1, other-start"
      )

      sub1.kill()
      assert(log.flush() == "abortSource-stop, other-stop")

      // Same when restarting
      val sub2 = stream.addObserver(log.observer("obs"))(owner)
      assert(log.flush() ==
        "abortSource-willStart, other-willStart, abortSource-start, fetch-2, other-start"
      )

      sub2.kill()
      assert(log.flush() == "abortSource-stop, other-stop")
    }
  }

  it("emitOnce: doesn't start the abort source again if there's no new request") {
    val f = new StartFixture
    import f._

    withFakeFetch {
      val stream = FetchStream.get(
        "https://example.invalid",
        _.abortStream(source("abortSource")),
        _.emitOnce(true)
      )

      val sub1 = stream.addObserver(log.observer("obs"))(owner)
      assert(log.flush() == "abortSource-willStart, abortSource-start, fetch-1")

      sub1.kill()
      assert(log.flush() == "abortSource-stop")

      val sub2 = stream.addObserver(log.observer("obs"))(owner)
      assert(log.flush() == "-")

      sub2.kill()
      assert(log.flush() == "-")
    }
  }

  it("if `fetch` throws, emits the error, and tries again on the next start") {
    val f = new StartFixture
    import f._

    withFakeFetch {
      val stream = FetchStream.get(
        "https://example.invalid",
        _.abortStream(source("abortSource")),
        _.emitOnce(true)
      )

      shouldFetchThrow = true
      val sub1 = stream.addObserver(log.observer("obs"))(owner)
      assert(log.flush() ==
        "abortSource-willStart, abortSource-start, fetch-1, obs: ERR fetch-1-error"
      )

      sub1.kill()
      assert(log.flush() == "abortSource-stop")

      // The first request wasn't sent, so `emitOnce` doesn't prevent this one
      shouldFetchThrow = false
      val sub2 = stream.addObserver(log.observer("obs"))(owner)
      assert(log.flush() == "abortSource-willStart, abortSource-start, fetch-2")

      sub2.kill()
      assert(log.flush() == "abortSource-stop")
    }
  }

  it("if another parent throws in onWillStart, the request is sent and then aborted") {
    val f = new StartFixture
    import f._

    withFakeFetch {
      val stream = EventStream.merge(
        FetchStream.get(
          "https://example.invalid",
          _.abortStream(source("abortSource")),
          _.abortOnStop()
        ),
        new OnWillStartStream[String]({
          log += "other-willStart"
          throw new Exception("other-error")
        })
      )

      val error = intercept[Exception] {
        stream.addObserver(log.observer("obs"))(owner)
      }
      assert(error.getMessage == "other-error")

      // It's surprising that we send the request even though `stream` fails to start. This
      // is because observables always finish starting before they stop, even if `onWillStart`
      // throws, so that they can clean up. Undecided if we should avoid this.
      withClue("[characterization] ") {
        assert(log.flush() ==
          "abortSource-willStart, other-willStart, abortSource-start, fetch-1, abort-1, abortSource-stop"
        )
      }
    }
  }

  // We couldn't abort the request then, because we're not observing the abort source
  it("if the abort source throws in onWillStart, the request is not sent until the next start") {
    val f = new StartFixture
    import f._

    withFakeFetch {
      var shouldThrow = true
      val stream = FetchStream.get(
        "https://example.invalid",
        _.abortStream(EventStream.merge(
          new OnWillStartStream[String](if (shouldThrow) throw new Exception("abortSource-error")),
          source("abortSource")
        )),
        _.abortOnStop(),
        _.emitOnce(true)
      )

      val error = intercept[Exception] {
        stream.addObserver(log.observer("obs"))(owner)
      }
      assert(error.getMessage == "abortSource-error")
      assert(log.flush() == "-")

      // The request wasn't sent, so `emitOnce` doesn't prevent this one
      shouldThrow = false
      val sub = stream.addObserver(log.observer("obs"))(owner)
      assert(log.flush() == "abortSource-willStart, abortSource-start, fetch-1")

      sub.kill()
      assert(log.flush() == "abort-1, abortSource-stop")
    }
  }

  // Same as if it emits an error, or its `start` throws: the request is not affected
  it("if the abort source's `shouldStart` throws, sends the request, and emits the error") {
    val f = new StartFixture
    import f._

    withFakeFetch {
      val abortSource = EventStream.fromCustomSource[String](
        shouldStart = _ => throw new Exception("abortSource-error"),
        start = (_, _, _, _) => log += "abortSource-start",
        stop = _ => log += "abortSource-stop"
      )
      val stream = FetchStream.get(
        "https://example.invalid",
        _.abortStream(abortSource),
        _.abortOnStop()
      )

      val sub = stream.addObserver(log.observer("obs"))(owner)
      assert(log.flush() == "fetch-1, obs: ERR abortSource-error")

      sub.kill()
      assert(log.flush() == "abort-1")
    }
  }
}
