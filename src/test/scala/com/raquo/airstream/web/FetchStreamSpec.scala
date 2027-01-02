package com.raquo.airstream.web

import com.raquo.airstream.core.EventStream
import com.raquo.airstream.fixtures.OnWillStartStream

/** When `FetchStream` sends its request, and when it observes and aborts what. About its
  * responses, see [[FetchStreamResponseSpec]].
  */
final class FetchStreamSpec extends FetchStreamTestBase {

  private class StartFixture extends Fixture(logAborts = true) {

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
  }

  it("restarting from the abort source's stop callback aborts the old request, not the new one") {
    val f = new Fixture(logAborts = true)
    import f._
    var emitAbort: Any => Unit = _ => ()
    lazy val abortSource: EventStream[Any] = EventStream.fromCustomSource[Any](
      start = (fireEvent, _, getStartIndex, _) => {
        emitAbort = fireEvent
        log += s"abortSource-start-${getStartIndex()}"
      },
      stop = startIndex => {
        log += s"abortSource-stop-$startIndex"
        if (startIndex == 1) {
          stream.addObserver(log.observer("obs"))
        }
      }
    )
    lazy val stream: EventStream[String] = {
      FetchStream.get(url, _.abortStream(abortSource), _.abortOnStop())
    }

    val sub1 = stream.addObserver(log.observer("obs"))
    assert(log.flush() == "abortSource-start-1, fetch-1")

    sub1.kill()
    assert(log.flush() ==
      "abort-1, abortSource-stop-1, abortSource-start-2, fetch-2"
    )

    // The abort source still works for the new request
    emitAbort(())
    assert(log.flush() == "abort-2")

    owner.killSubscriptions()
    assert(log.flush() == "abortSource-stop-2")

    stream.addObserver(log.observer("obs"))
    assert(log.flush() == "abortSource-start-3, fetch-3")

    owner.killSubscriptions()
    assert(log.flush() == "abort-3, abortSource-stop-3")
  }

  it("sends the request and starts the abort source in onStart, not in onWillStart") {
    val f = new StartFixture
    import f._

    val stream = EventStream.merge(
      FetchStream.get(url, _.abortStream(source("abortSource"))),
      source("other")
    )

    val sub1 = stream.addObserver(log.observer("obs"))
    assert(log.flush() ==
      "abortSource-willStart, other-willStart, abortSource-start, fetch-1, other-start"
    )

    sub1.kill()
    assert(log.flush() == "abortSource-stop, other-stop")

    // Same when restarting
    val sub2 = stream.addObserver(log.observer("obs"))
    assert(log.flush() ==
      "abortSource-willStart, other-willStart, abortSource-start, fetch-2, other-start"
    )

    sub2.kill()
    assert(log.flush() == "abortSource-stop, other-stop")
  }

  // After a restart, there's no new request, but the first one can still be aborted. Unless
  // `resetOnStop` is set, because then, we don't need its response anymore.
  for (isReset <- List(false, true)) {
    it(s"emitOnce: only starts the abort source again if it can still emit the response, resetOnStop = $isReset") {
      val f = new StartFixture
      import f._

      val stream = FetchStream.get(
        url,
        _.abortStream(source("abortSource")),
        _.emitOnce(true),
        _.resetOnStop(isReset)
      )

      val sub1 = stream.addObserver(log.observer("obs"))
      assert(log.flush() == "abortSource-willStart, abortSource-start, fetch-1")

      sub1.kill()
      assert(log.flush() == "abortSource-stop")

      val sub2 = stream.addObserver(log.observer("obs"))
      assert(log.flush() == (if (isReset) "-" else "abortSource-willStart, abortSource-start"))

      sub2.kill()
      assert(log.flush() == (if (isReset) "-" else "abortSource-stop"))
    }
  }

  it("if another parent throws in onWillStart, the request is sent and then aborted") {
    val f = new StartFixture
    import f._

    val stream = EventStream.merge(
      FetchStream.get(
        url,
        _.abortStream(source("abortSource")),
        _.abortOnStop()
      ),
      new OnWillStartStream[String]({
        log += "other-willStart"
        throw new Exception("other-error")
      })
    )

    val error = intercept[Exception] {
      stream.addObserver(log.observer("obs"))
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

  // We couldn't abort the request then, because we're not observing the abort source
  it("if the abort source throws in onWillStart, the request is not sent until the next start") {
    val f = new StartFixture
    import f._

    var shouldThrow = true
    val stream = FetchStream.get(
      url,
      _.abortStream(EventStream.merge(
        new OnWillStartStream[String](if (shouldThrow) throw new Exception("abortSource-error")),
        source("abortSource")
      )),
      _.abortOnStop(),
      _.emitOnce(true)
    )

    val error = intercept[Exception] {
      stream.addObserver(log.observer("obs"))
    }
    assert(error.getMessage == "abortSource-error")
    assert(log.flush() == "-")

    // The request wasn't sent, so `emitOnce` doesn't prevent this one
    shouldThrow = false
    val sub = stream.addObserver(log.observer("obs"))
    assert(log.flush() == "abortSource-willStart, abortSource-start, fetch-1")

    sub.kill()
    assert(log.flush() == "abort-1, abortSource-stop")
  }

  // Same as if it emits an error, or its `start` throws: the request is not affected
  it("if the abort source's `shouldStart` throws, sends the request, and reports the error as unhandled") {
    val f = new StartFixture
    import f._

    val abortSource = EventStream.fromCustomSource[String](
      shouldStart = _ => throw new Exception("abortSource-error"),
      start = (_, _, _, _) => log += "abortSource-start",
      stop = _ => log += "abortSource-stop"
    )
    val stream = FetchStream.get(url, _.abortStream(abortSource), _.abortOnStop())

    val sub = stream.addObserver(log.observer("obs"))
    assert(log.flush() == "fetch-1, unhandled: abortSource-error")

    sub.kill()
    assert(log.flush() == "abort-1")
  }
}
