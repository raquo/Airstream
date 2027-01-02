package com.raquo.airstream.web

import com.raquo.airstream.core.{AirstreamError, EventStream, InternalObserver, Protected, Transaction, WritableStream}
import com.raquo.airstream.flatten.SwitchStream
import org.scalajs.dom

import scala.scalajs.js

/** Note: [[dom.BodyInit]] is a union type that includes String
  * and some other Javascript-specific data types.
  */
object FetchStream extends FetchBuilder[dom.BodyInit, String](
  encodeRequest = identity,
  decodeResponse = response => EventStream.fromJsPromise(response.text())
) {

  lazy val raw: FetchBuilder[dom.BodyInit, dom.Response] = {
    new FetchBuilder(identity, EventStream.fromValue(_))
  }

  def withCodec[In, Out](
    encodeRequest: In => dom.BodyInit,
    decodeResponse: dom.Response => EventStream[Out]
  ): FetchBuilder[In, Out] = {
    new FetchBuilder(encodeRequest, decodeResponse)
  }

  def withEncoder[In](
    encodeRequest: In => dom.BodyInit,
  ): FetchBuilder[In, String] = {
    new FetchBuilder(encodeRequest, response => EventStream.fromJsPromise(response.text()))
  }

  def withDecoder[Out](
    decodeResponse: dom.Response => EventStream[Out]
  ): FetchBuilder[dom.BodyInit, Out] = {
    new FetchBuilder(encodeRequest = identity, decodeResponse)
  }

}

class FetchBuilder[In, Out](
  encodeRequest: In => dom.BodyInit,
  decodeResponse: dom.Response => EventStream[Out]
) {

  /** Make GET HTTP request */
  def get(
    url: String,
    setOptions: (FetchOptions[In] => Unit)*
  ): EventStream[Out] = {
    apply(_.GET, url, setOptions: _*)
  }

  /** Make POST HTTP request */
  def post(
    url: String,
    setOptions: (FetchOptions[In] => Unit)*
  ): EventStream[Out] = {
    apply(_.POST, url, setOptions: _*)
  }

  /** Make PUT HTTP request */
  def put(
    url: String,
    setOptions: (FetchOptions[In] => Unit)*
  ): EventStream[Out] = {
    apply(_.PUT, url, setOptions: _*)
  }

  /** Make PATCH HTTP request */
  def patch(
    url: String,
    setOptions: (FetchOptions[In] => Unit)*
  ): EventStream[Out] = {
    apply(_.PATCH, url, setOptions: _*)
  }

  /** Make DELETE HTTP request */
  def delete(
    url: String,
    setOptions: (FetchOptions[In] => Unit)*
  ): EventStream[Out] = {
    apply(_.DELETE, url, setOptions: _*)
  }

  /** Make QUERY HTTP request */
  def query(
    url: String,
    setOptions: (FetchOptions[In] => Unit)*
  ): EventStream[Out] = {
    apply(_.QUERY, url, setOptions: _*)
  }

  /** Make HTTP request */
  def apply(
    method: dom.HttpMethod.type => dom.HttpMethod,
    url: String,
    setOptions: (FetchOptions[In] => Unit)*
  ): EventStream[Out] = {
    // #Note: `request` may be mutated by FetchStream to update
    //  its abort `signal`, so keep it private here.
    val (
      request, maybeAbortStream, shouldAbortOnStop, emitOnce, resetOnStop
    ) = {
      val options = new FetchOptions[In](encodeRequest)
      setOptions.foreach(setOption => setOption(options))
      options.request.method = method(dom.HttpMethod)
      (
        options.request,
        options.maybeAbortStream,
        options.shouldAbortOnStop,
        options.shouldEmitOnce,
        options.shouldResetOnStop
      )
    }
    // new FetchSignal(url, request, maybeAbortController, maybeAbortStream, shouldAbortOnStop).flatMap {
    //   case None =>
    //     Val(None)
    //   case Some(promise) =>
    //     Signal.fromJsPromise(promise).flatMap {
    //       case None =>
    //         Val(None)
    //       case Some(response) =>
    //         decodeResponse(response).startWithNone
    //     }
    // }
    // Unlike `flattenSwitch`, this forgets the previous response when it's stopped, so that
    // a restart doesn't emit it twice. If it still needs to be emitted after the restart,
    // `FetchStream` takes care of that with its own `resetOnStop` etc.
    new SwitchStream[Out](
      parent = new FetchStream(
        url = url,
        requestInit = request,
        decodeResponse = decodeResponse,
        maybeAbortStream = maybeAbortStream,
        shouldAbortOnStop = shouldAbortOnStop,
        emitOnce = emitOnce,
        resetOnStop = resetOnStop
      ),
      resetOnStop = true
    )
  }
}

/** Make requests using the Fetch API, the modern alternative to Ajax.
  *
  * @see https://developer.mozilla.org/en-US/docs/Web/API/Fetch_API
  *
  * Use get / post / apply / etc. methods on FetchStream companion object to make Fetch requests.
  */
class FetchStream[Out] private[web] (
  url: String,
  requestInit: dom.RequestInit,
  decodeResponse: dom.Response => EventStream[Out],
  maybeAbortStream: js.UndefOr[EventStream[Any]],
  shouldAbortOnStop: Boolean,
  emitOnce: Boolean,
  resetOnStop: Boolean
) extends WritableStream[EventStream[Out]] {

  // TODO[API] Not sure if this should be a stream or a signal
  //  - If signal, the value would be cached. It's hard to cache stream value
  //  - If stream, we can cancel (e.g. a large download) by stopping the stream
  //  - The desired behaviour is kinda self-contradictory, and depends on user
  //    preferences and even the specific use case. I think we need to solve this
  //    with completion and keepAlive operators:
  //    - https://github.com/raquo/Airstream/issues/23
  //    - https://github.com/raquo/Airstream/issues/70

  override protected val topoRank: Int = 1

  private var hasSentRequest: Boolean = false

  /** The latest request, until its response arrives. We keep it even while we're stopped. */
  private var maybePendingRequest: js.UndefOr[js.Promise[dom.Response]] = js.undefined

  /** The decoded latest response, or the error if the request failed. We keep it until it
    * emits something, e.g. while its body is loading, or while we're stopped.
    *
    * If the decoder never emits anything, we keep it until the next response arrives, and
    * run the decoder again on every restart.
    */
  private var maybePendingResponse: js.UndefOr[EventStream[Out]] = js.undefined

  /** All requests share this controller, so aborting it also aborts the previous requests
    * that are still running. An aborted controller can't be reused, so after that, we
    * create a new one for the next request.
    */
  private var maybeAbortController: js.UndefOr[dom.AbortController] = js.undefined

  private val maybeAbortStreamObserver: js.UndefOr[InternalObserver[Any]] = {
    maybeAbortStream.map { _ =>
      InternalObserver[Any](
        onNext = (_, trx) => {
          maybeAbortController.get.abort() // #Safe: onWillStart creates maybeAbortController before observing maybeAbortStream
          if (isStopped) {
            // The same event stopped us just before this. The requests weren't aborted yet
            // in `onStop`, so it didn't drop them.
            maybePendingRequest = js.undefined
            maybePendingResponse = js.undefined
          } else if (maybePendingRequest.nonEmpty) {
            // If the body of the previous response is still loading, that's aborted too. Drop
            // that response, so that we only emit one `AbortError`, from the pending request.
            maybePendingResponse = js.undefined
            fireValue(EventStream.empty, trx)
          }
        },
        // Don't emit this error: the request isn't aborted, so we can still get a response.
        onError = (err, _) => AirstreamError.sendUnhandledError(err)
      )
    }
  }

  /** Whether [[onStart]] should do anything. It's false if:
    *  - `emitOnce` is set, and we have already emitted or dropped the response, or
    *  - [[onWillStart]] has thrown. [[onStart]] is called even then, but it shouldn't send
    *    a request, because we might not be observing the abort stream.
    */
  private var isReadyToStart: Boolean = false

  private def shouldSendRequest: Boolean = !(emitOnce && hasSentRequest)

  override protected def onWillStart(): Unit = {
    isReadyToStart = false
    if (shouldSendRequest || maybePendingRequest.nonEmpty || maybePendingResponse.nonEmpty) {
      val needsAbortController = maybeAbortStream.nonEmpty || shouldAbortOnStop
      if (shouldSendRequest && needsAbortController && !maybeAbortController.exists(!_.signal.aborted)) {
        val controller = new dom.AbortController
        maybeAbortController = controller
        requestInit.signal = controller.signal
      }
      maybeAbortStream.foreach { abortStream =>
        abortStream.addInternalObserver(
          observer = maybeAbortStreamObserver.get, // #Safe: maybeAbortStream.nonEmpty guarantees maybeAbortStreamObserver.nonEmpty
          shouldStart = false
        )
      }
      isReadyToStart = true
    }
  }

  override protected def onStart(): Unit = {
    if (isReadyToStart) {
      maybeAbortStream.foreach(Protected.maybeStart(_))
      // If we haven't emitted the previous response yet, do it before sending a new request.
      // If its body is still loading when the new response arrives, we only emit the new one.
      emitPendingResponse()
      if (shouldSendRequest) {
        sendRequest()
      }
    }
    super.onStart()
  }

  override protected def onStop(): Unit = {
    if (shouldAbortOnStop) {
      maybeAbortController.get.abort() // #Safe: onWillStart creates maybeAbortController if shouldAbortOnStop==true
    }
    // If the requests were aborted, don't emit their `AbortError`s after a restart.
    if (resetOnStop || maybeAbortController.exists(_.signal.aborted)) {
      maybePendingRequest = js.undefined
      maybePendingResponse = js.undefined
    }
    // Do this last, because stopping `abortStream` can run user code that restarts this
    // stream. The code above would then abort or drop the new request.
    maybeAbortStream.foreach { abortStream =>
      abortStream.removeInternalObserver(maybeAbortStreamObserver.get) // #Safe: maybeAbortStream.nonEmpty guarantees maybeAbortStreamObserver.nonEmpty
    }
    super.onStop()
  }

  private def sendRequest(): Unit = {
    val request: js.Promise[dom.Response] = try {
      dom.Fetch.fetch(url, requestInit)
    } catch {
      case err: Throwable => js.Promise.reject(err) // Treat this like any other failed request
    }
    hasSentRequest = true
    maybePendingRequest = request // From now on, we ignore the previous request
    def onSettled(callback: Any => Unit): Unit = {
      request.`then`[Unit](callback(_), js.defined { (err: Any) => callback(err) })
    }
    // If we've just restarted, the previous response might need a moment to read its body.
    // Without this timeout, if `request` failed immediately, we'd only emit that error.
    // We start the timeout now, not when the response arrives, because that would delay
    // every response, by up to a second in background tabs.
    js.timers.setTimeout(0) {
      onSettled(_ => onResponse(request))
    }
    // If `request` fails before the timeout, this prevents an "unhandled rejection" error.
    onSettled(_ => ())
  }

  /** This is called asynchronously, so we could be stopped, or already restarted. */
  private def onResponse(request: js.Promise[dom.Response]): Unit = {
    // Ignore this response if we've sent a newer request, or dropped this one.
    if (maybePendingRequest.exists(_ eq request)) {
      maybePendingRequest = js.undefined
      // `emitOnce = true` prevents this from decoding the same response again on restart.
      // Usually, that would fail, because the body can only be read once.
      maybePendingResponse = EventStream
        .fromJsPromise(request, emitOnce = true)
        .flatMapSwitch(decodeResponse)
        .tapEachTry(_ => maybePendingResponse = js.undefined)
      emitPendingResponse()
    }
  }

  /** It's ok to call this again for the same response: our `SwitchStream` ignores the stream
    * if it's already observing it.
    */
  private def emitPendingResponse(): Unit = {
    Transaction { trx =>
      // This can run later, so check again if we still have the response
      maybePendingResponse.foreach(fireValue(_, trx))
    }
  }
}

class FetchOptions[In] private[web] (
  encodeRequest: In => dom.BodyInit
) {

  private[web] val request: dom.RequestInit = new dom.RequestInit {}

  private var maybeHeaders: js.UndefOr[dom.Headers] = js.undefined

  private[web] var maybeAbortStream: js.UndefOr[EventStream[Any]] = js.undefined

  private[web] var shouldAbortOnStop: Boolean = false

  private[web] var shouldEmitOnce: Boolean = false

  private[web] var shouldResetOnStop: Boolean = false

  /** Set headers, overriding previous values for the corresponding keys.
    * @param kvs (key1 -> value1, key2 -> value2)
    */
  def headers(kvs: (String, String)*): Unit = {
    if (maybeHeaders.isEmpty) {
      val headers = new dom.Headers()
      maybeHeaders = headers
      request.headers = headers
    }
    kvs.foreach { kv =>
      maybeHeaders.get.set(name = kv._1, value = kv._2)
    }
  }

  /** Append headers – this is like setting headers, but for those keys that
    * accept multiple values, the provided value(s) will be added to the key
    * without removing the previously set value.
    *
    * @param kvs (key1 -> value1, key2 -> value2)
    */
  def headersAppend(kvs: (String, String)*): Unit = {
    if (maybeHeaders.isEmpty) {
      val headers = new dom.Headers()
      maybeHeaders = headers
      request.headers = headers
    }
    kvs.foreach { kv =>
      maybeHeaders.get.append(name = kv._1, value = kv._2)
    }
  }

  /** Abort the Fetch request when `abortStream` emits. If FetchStream was restarted, this
    * also aborts its previous requests that are still running.
    * This is a wrapper for https://developer.mozilla.org/en-US/docs/Web/API/AbortSignal
    *
    * If the request is aborted before FetchStream emits the response, it emits the browser's
    * `AbortError` instead, wrapped in [[js.JavaScriptException]].
    *
    * Errors emitted by abortStream don't abort the request, and FetchStream doesn't emit
    * them. They are reported as unhandled errors, see [[AirstreamError.sendUnhandledError]].
    * If you need to handle them, observe your abortStream directly.
    */
  def abortStream(source: EventStream[Any]): Unit = {
    maybeAbortStream = source
  }

  /** Abort the fetch request if FetchStream is stopped.
    *
    * By default, stopping the stream does not affect the underlying Fetch request.
    *
    * Aborting on stop might yield a marginal efficiency gain in certain scenarios.
    *
    * If the stream is started again, it only emits the response to the new request, not
    * the `AbortError` of the old one. With `emitOnce(true)`, there is no new request, so
    * the stream doesn't emit anything after it's stopped.
    */
  def abortOnStop(): Unit = {
    shouldAbortOnStop = true
  }

  /** By default, the fetch stream initiates a new request every time it is started.
    *
    * Set `emitOnce(true)` to make it initiate a new request only once (the first time
    * it's started), and emit its response only once.
    *
    * If the stream is stopped before it emits the response, the response is emitted after
    * the stream is started again, unless you also set [[resetOnStop]] or [[abortOnStop]].
    */
  def emitOnce(v: Boolean): Unit = {
    shouldEmitOnce = v
  }

  /** Whether to forget the current request when the stream is stopped. This only matters if
    * its response (or error) wasn't emitted yet. No response is ever emitted twice.
    *
    * By default (`false`), when the stream is started again:
    *  - If the old response has already arrived, the stream emits it, and then the response
    *    to the new request. But if the new response arrives while the body of the old one is
    *    still loading, the stream only emits the new one.
    *  - If the old response hasn't arrived yet, the stream only emits the new one.
    *  - With `emitOnce(true)`, there is no new request, so the stream emits the old response
    *    whenever it arrives.
    *
    * With `resetOnStop(true)`, the stream only emits the response to the new request. If you
    * also set `emitOnce(true)`, the stream doesn't emit anything after it's stopped.
    */
  def resetOnStop(v: Boolean): Unit = {
    shouldResetOnStop = v
  }

  def body(content: In): Unit = {
    request.body = encodeRequest(content)
  }

  def mode(get: dom.RequestMode.type => dom.RequestMode): Unit = {
    request.mode = get(dom.RequestMode)
  }

  def credentials(get: dom.RequestCredentials.type => dom.RequestCredentials): Unit = {
    request.credentials = get(dom.RequestCredentials)
  }

  def cache(get: dom.RequestCache.type => dom.RequestCache): Unit = {
    request.cache = get(dom.RequestCache)
  }

  def redirect(get: dom.RequestRedirect.type => dom.RequestRedirect): Unit = {
    request.redirect = get(dom.RequestRedirect)
  }

  def referrer(url: String): Unit = {
    request.referrer = url
  }

  def referrerClear(): Unit = {
    request.referrer = ""
  }

  def referrerPolicy(get: dom.ReferrerPolicy.type => dom.ReferrerPolicy): Unit = {
    request.referrerPolicy = get(dom.ReferrerPolicy)
  }

  def integrity(hash: String): Unit = {
    request.integrity = hash
  }

  def keepAlive(value: Boolean): Unit = {
    request.keepalive = value
  }

  def empty(): Unit = {
    // Do nothing. Just a helper for easier composition
  }

}
