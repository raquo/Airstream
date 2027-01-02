package com.raquo.airstream.web

import com.raquo.airstream.core.EventStream
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.FakeFetch
import org.scalajs.dom

import scala.concurrent.Future
import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint8Array
import scala.util.{Failure, Success}

/** Shows how to use `FetchStream` to read a response in chunks, as they arrive, e.g. to
  * show the text while it's still loading. See [[readChunks]] for the decoder.
  *
  *  - `FetchStream.withDecoder(readChunks).get(url)` is enough if you don't need to
  *    continue reading the same response after the stream is stopped and restarted.
  *  - `FetchStream.raw.get(url).flatMapSwitch(readChunks(_))` continues where it
  *    stopped.
  *
  * #Note: We also ran these cases manually in Chrome 156, with a real chunked response, and
  *  they work the same, except that the browser can join chunks that nobody has read yet.
  *  So after a pause, you can get several of them as one event. Nothing is lost.
  *
  * #TODO[API] Consider adding `withStreamingDecoder` and `withStreamingCodec` to
  *  `FetchStream`.
  *  - They would only differ from `withDecoder` and `withCodec` if the stream is
  *    restarted after the decoder has emitted its first event. Regular decoders are not
  *    resumed then, because most of them would emit the same event again, e.g.
  *    `fromJsPromise(response.json())`. Streaming ones would be resumed, until the
  *    response to the new request arrives. With `emitOnce`, there's no new request, so
  *    they'd just continue.
  *  - The decoder would have to continue where it stopped, like [[readChunks]] does, and
  *    not emit old events again. `FetchStream` can't check that.
  *  - This would fix the known limitations below: `raw` with `flatMapSwitch` also
  *    resumes the decoder, but it doesn't respect `abortOnStop` and `resetOnStop`, and
  *    with `emitOnce`, `abortStream` doesn't work after a restart.
  */
class FetchStreamChunksSpec extends FetchStreamTestBase {

  /** Emits every chunk of the response's body.
    *
    * This stream can be paused: if it's stopped, it doesn't read any more chunks, and if
    * it's started again, it continues where it stopped, without losing any chunks. To do
    * that, it keeps using the same reader, because a body can't have more than one, and
    * it remembers the read that was pending when it was stopped.
    */
  private def readChunks(response: dom.Response): EventStream[String] = {
    lazy val reader = response.body.getReader()
    val textDecoder = newTextDecoder()
    var maybePendingRead: js.UndefOr[Future[dom.Chunk[Uint8Array]]] = js.undefined

    EventStream.fromCustomSource[String](
      start = (fireValue, fireError, getStartIndex, getIsStarted) => {
        val startIndex = getStartIndex()

        def readNext(): Unit = {
          val read = maybePendingRead.getOrElse(reader.read().toFuture)
          maybePendingRead = read
          read.onComplete { result =>
            // Otherwise, we were stopped. Then, the next start handles this result.
            if (getIsStarted() && getStartIndex() == startIndex) {
              maybePendingRead = js.undefined
              result match {
                case Success(chunk) =>
                  if (!chunk.done) {
                    // A character can be split between two chunks. With `stream`, we get it
                    // with the second one. We can get "" for the first one.
                    fireValue(textDecoder.decode(
                      chunk.value, js.Dynamic.literal(stream = true)
                    ).asInstanceOf[String])
                    readNext()
                  }
                case Failure(err) =>
                  fireError(err)
              }
            }
          }
        }

        readNext()
      },
      stop = _ => ()
    )
  }

  // jsdom doesn't have `TextDecoder`. In the browser, it's `js.Dynamic.global.TextDecoder`.
  private def newTextDecoder(): js.Dynamic = {
    js.Dynamic.newInstance(FakeFetch.native.TextDecoder)()
  }

  it("withDecoder: emits the chunks as they arrive") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream.withDecoder(readChunks).get(url)
    stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      request(1).sendChunk("a")
      request(1).sendChunk("b")
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "obs1: a, obs1: b")
        request(1).sendChunk("c")
        assert(log.flush() == "-")
      },
      () => {
        assert(log.flush() == "obs1: c")
        request(1).finishBody()
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == "-")
    )
  }

  it("withDecoder: a character is split between two chunks") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream.withDecoder(readChunks).get(url)
    stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      request(1).sendBytes(new Uint8Array(js.Array[Short](0x61, 0xC3))) // "a", half of "é"
      request(1).sendBytes(new Uint8Array(js.Array[Short](0xA9)))
      assert(log.flush() == "fetch-1")
    }(
      () => assert(log.flush() == "obs1: a, obs1: é")
    )
  }

  it("withDecoder: abortStream aborts between two chunks") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val abortBus = new EventBus[Unit]
    val stream = FetchStream.withDecoder(readChunks).get(url, _.abortStream(abortBus.events))
    stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      request(1).sendChunk("a")
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "obs1: a")
        abortBus.emit(())
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == s"obs1: $abortError")
    )
  }

  it("[known limitation] withDecoder, emitOnce: restarted between two chunks: doesn't continue") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream.withDecoder(readChunks).get(url, _.emitOnce(true))
    val sub1 = stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      request(1).sendChunk("a")
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "obs1: a")
        sub1.kill()
        stream.addObserver(log.observer("obs2"))
        request(1).sendChunk("b")
        assert(log.flush() == "-")
      },
      // Ideally, this would continue, like the `raw` version below. But most decoders
      // aren't made for that, e.g. `fromJsPromise(response.json())` would emit the same
      // value again.
      () => assert(log.flush() == "-")
    )
  }

  it("raw, emitOnce: restarted between two chunks: continues, without losing any") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream.raw.get(url, _.emitOnce(true)).flatMapSwitch(readChunks(_))
    val sub1 = stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      request(1).sendChunk("a")
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "obs1: a")
        sub1.kill()
        request(1).sendChunk("b")
        request(1).sendChunk("c")
        assert(log.flush() == "-")
      },
      () => {
        assert(log.flush() == "-")
        stream.addObserver(log.observer("obs2"))
        assert(log.flush() == "-")
      },
      () => {
        assert(log.flush() == "obs2: b, obs2: c")
        request(1).sendChunk("d")
        request(1).finishBody()
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == "obs2: d")
    )
  }

  it("raw: restarted between two chunks: continues until the new response arrives") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream.raw.get(url).flatMapSwitch(readChunks(_))
    val sub1 = stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      request(1).sendChunk("a1")
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "obs1: a1")
        sub1.kill()
        stream.addObserver(log.observer("obs2"))
        request(1).sendChunk("b1")
        assert(log.flush() == "fetch-2")
      },
      () => {
        assert(log.flush() == "obs2: b1")
        request(2).respond()
        assert(log.flush() == "-")
      },
      () => {
        assert(log.flush() == "-")
        request(1).sendChunk("c1")
        request(2).sendChunk("a2")
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == "obs2: a2")
    )
  }

  it("[known limitation] raw, emitOnce: abortStream can't abort after a restart") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val abortBus = new EventBus[Unit]
    val stream = FetchStream.raw
      .get(url, _.emitOnce(true), _.abortStream(abortBus.events))
      .flatMapSwitch(readChunks(_))
    val sub1 = stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      request(1).sendChunk("a")
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "obs1: a")
        sub1.kill()
        stream.addObserver(log.observer("obs2"))
        abortBus.emit(())
        request(1).sendChunk("b")
        assert(log.flush() == "-")
      },
      // Ideally, this would emit the abort error instead. But for `FetchStream.raw`,
      // there's nothing left to abort after it has emitted the response.
      () => assert(log.flush() == "obs2: b")
    )
  }

  it("[known limitation] raw, abortOnStop: restarted between two chunks: emits the old abort error") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream.raw.get(url, _.abortOnStop()).flatMapSwitch(readChunks(_))
    val sub1 = stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      request(1).sendChunk("a1")
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "obs1: a1")
        sub1.kill()
        stream.addObserver(log.observer("obs2"))
        assert(log.flush() == "fetch-2")
      },
      () => {
        // Ideally, this wouldn't emit anything, same as `withDecoder`. But
        // `flatMapSwitch` doesn't know that the old response was aborted, so it
        // continues reading it.
        assert(log.flush() == s"obs2: $abortError")
        request(2).respond()
        request(2).sendChunk("a2")
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == "obs2: a2")
    )
  }
}
