package com.raquo.airstream.web

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.EventStream
import com.raquo.airstream.fixtures.Log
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
}
