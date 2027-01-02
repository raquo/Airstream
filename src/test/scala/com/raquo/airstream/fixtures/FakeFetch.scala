package com.raquo.airstream.fixtures

import org.scalajs.dom

import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint8Array

/** A `fetch` that lets the test decide when the server responds, sends the body, or fails.
  *
  * Only the network is fake. `Response`, `ReadableStream` and `TextDecoder` are the real
  * ones from Node.js, so e.g. reading a body twice fails like in the browser. jsdom doesn't
  * expose them, see [[FakeFetch.native]].
  *
  * We compared this with the real `fetch` in Chrome 156, see `FakeFetchSpec`. These are the
  * known differences:
  *  - The browser can join chunks that nobody has read yet. We never do that.
  *  - The messages of errors are different.
  *
  * Logs "fetch-1", "fetch-2", etc. for every request, and "text-1" when its `text()` is
  * called.
  *
  * @param logAborts Also log "abort-1" etc. when the signal of a request is aborted, even if
  *                  the request is done by then.
  */
class FakeFetch(log: Log, logAborts: Boolean = false) {

  private val requests: js.Array[FakeFetch.Request] = js.Array()

  /** The real `fetch` doesn't throw, but e.g. a replacement for it can. */
  var shouldThrow: Boolean = false

  /** Return a promise that has already failed, e.g. like for an unsupported URL. */
  var shouldFailImmediately: Boolean = false

  /** The first request has index 1. */
  def request(index: Int): FakeFetch.Request = requests(index - 1)

  def lastRequest: FakeFetch.Request = requests.last

  /** Indices of the requests whose signal was aborted, even if they were done by then. */
  def abortedRequests: List[Int] = requests.filter(_.isAborted).map(_.index).toList

  val fetch: js.Function2[String, dom.RequestInit, js.Promise[dom.Response]] = (_, init) => {
    val index = requests.length + 1
    log += s"fetch-$index"
    val request = new FakeFetch.Request(index, init.signal, log, logAborts)
    requests.push(request)
    if (shouldThrow) {
      throw new Exception(s"fetch-$index-error")
    }
    if (shouldFailImmediately) {
      request.fail()
    }
    request.promise
  }
}

object FakeFetch {

  /** The global object of Node.js. Tests run in jsdom, which has its own global object, but
    * the constructors of its classes are functions from Node.js. They can create a new
    * function that runs there.
    */
  lazy val native: js.Dynamic = {
    js.Dynamic.global.Event.constructor.asInstanceOf[js.Function1[String, js.Function0[js.Dynamic]]](
      "return globalThis"
    )()
  }

  /** "response-1" for the response to the first request, etc. */
  def show(response: dom.Response): String = s"response-${response.headers.get("x-index")}"

  /** If the request has already failed, or was aborted, these methods do nothing. */
  class Request(
    val index: Int,
    maybeSignal: js.UndefOr[dom.AbortSignal],
    log: Log,
    logAborts: Boolean
  ) {

    private var isDone: Boolean = false

    private var bodyController: js.Dynamic = js.Dynamic.literal()

    private var resolvePromise: dom.Response => Unit = _ => ()

    private var rejectPromise: Any => Unit = _ => ()

    /** Rejects the promise of `text()`, does nothing if it's done. */
    private var rejectText: Any => Unit = _ => ()

    val promise: js.Promise[dom.Response] = new js.Promise[dom.Response]((resolve, reject) => {
      resolvePromise = response => resolve(response)
      rejectPromise = err => reject(err)
    })

    private val response: dom.Response = {
      val start: js.Function1[js.Dynamic, Unit] = bodyController = _
      val body = js.Dynamic.newInstance(native.ReadableStream)(js.Dynamic.literal(start = start))
      val response = js.Dynamic.newInstance(native.Response)(
        body, js.Dynamic.literal(headers = js.Dynamic.literal("x-index" -> index.toString))
      )
      val readText = response.text.bind(response).asInstanceOf[js.Function0[js.Promise[String]]]
      response.text = (() => {
        log += s"text-$index"
        new js.Promise[String]((resolve, reject) => {
          rejectText = err => reject(err)
          readText().asInstanceOf[js.Dynamic].applyDynamic("then")(resolve, reject)
        })
      }): js.Function0[js.Promise[String]]
      response.asInstanceOf[dom.Response]
    }

    maybeSignal.foreach { signal =>
      if (signal.aborted) {
        abort(signal)
      } else {
        // Several requests can have the same signal, so we can't use `onabort`
        signal.asInstanceOf[dom.EventTarget].addEventListener[dom.Event]("abort", (_: dom.Event) => {
          if (logAborts) {
            log += s"abort-$index"
          }
          abort(signal)
        })
      }
    }

    def isAborted: Boolean = maybeSignal.exists(_.aborted)

    /** Send the headers of the response. The body can still be loading after that. */
    def respond(): Unit = resolvePromise(response)

    /** Send all of the body: "body-1" for the first request, etc. */
    def loadBody(): Unit = {
      sendChunk(s"body-$index")
      finishBody()
    }

    def sendChunk(text: String): Unit = {
      sendBytes(js.Dynamic.newInstance(native.TextEncoder)().encode(text).asInstanceOf[Uint8Array])
    }

    def sendBytes(bytes: Uint8Array): Unit = {
      if (!isDone) {
        bodyController.enqueue(bytes)
      }
    }

    def finishBody(): Unit = {
      if (!isDone) {
        isDone = true
        bodyController.close()
      }
    }

    /** The connection fails, before or after we get the response. */
    def fail(): Unit = {
      if (!isDone) {
        failWith(js.TypeError(s"network-$index"))
      }
    }

    /** Unlike [[fail]], this also matters if all of the body was sent, but not read yet. */
    private def abort(signal: dom.AbortSignal): Unit = {
      failWith(signal.asInstanceOf[js.Dynamic].reason)
    }

    private def failWith(err: js.Any): Unit = {
      isDone = true
      // `readText` would only fail a bit later. In Chrome, if several requests have the same
      // signal, they fail in the order they were sent, even if we're already reading the body.
      rejectText(err)
      rejectPromise(err) // Does nothing if we already have the response
      bodyController.error(err) // Does nothing if the body was already read
    }
  }
}
