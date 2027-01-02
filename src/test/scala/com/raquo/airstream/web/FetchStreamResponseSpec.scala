package com.raquo.airstream.web

import com.raquo.airstream.core.{EventStream, Transaction}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{FakeFetch, OnWillStartStream}
import org.scalajs.dom

import scala.scalajs.js
import scala.util.Failure

/** What `FetchStream` does with its responses, especially when it's stopped and restarted.
  *
  * Every test decides when the fake server responds, and when the body is loaded.
  *
  * #Note: We also ran the main cases manually in Chrome 156, with real requests to a local
  *  server, and got the same results: restarts with both values of `resetOnStop`,
  *  `emitOnce`, aborting, and failed requests. If you change how `FetchStream` restarts
  *  or aborts, do that again. Some things can only be seen there, e.g. that aborting
  *  really closes the connection.
  */
class FetchStreamResponseSpec extends FetchStreamTestBase {

  // -- Without `emitOnce`: every start makes a new request

  // In these cases, `resetOnStop` makes no difference: the old response was either
  // already emitted, or it's still pending when we restart, and then the new one
  // replaces it.

  for (isReset <- List(false, true)) {

    it(s"restarted after the response: only emits the new response, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset))
      var sub = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).respond()
        request(1).loadBody()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "text-1, obs1: body-1")
          sub.kill()
          sub = stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "fetch-2")
        },
        () => {
          assert(log.flush() == "-")
          request(2).respond()
          request(2).loadBody()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "text-2, obs2: body-2")
      )
    }

    it(s"restarted after a failed request: doesn't emit the old error again, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).fail()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "obs1: ERR TypeError: network-1")
          sub1.kill()
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "fetch-2")
        },
        () => assert(log.flush() == "-")
      )
    }

    it(s"restarted while waiting for the response: the old one is dropped, even if it comes later, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        assert(log.flush() == "fetch-1")
      }(
        () => {
          sub1.kill()
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "fetch-2")
        },
        () => {
          request(2).respond()
          request(2).loadBody()
          assert(log.flush() == "-")
        },
        () => {
          assert(log.flush() == "text-2, obs2: body-2")
          request(1).respond()
          request(1).loadBody()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "-")
      )
    }
  }

  for (isReset <- List(false, true)) {

    it(s"restarted after the response arrived while stopped, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        sub1.kill()
        request(1).respond()
        request(1).loadBody()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "fetch-2")
        },
        () => {
          assert(log.flush() == (if (isReset) "-" else "text-1, obs2: body-1"))
          request(2).respond()
          request(2).loadBody()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "text-2, obs2: body-2")
      )
    }

    it(s"raw, restarted after the response arrived while stopped, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.raw
        .get(url, _.resetOnStop(isReset))
        .map(FakeFetch.show)
      var sub = stream.addObserver(log.observer("obs1"))

      steps {
        sub.kill()
        request(1).respond()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          sub = stream.addObserver(log.observer("obs2"))
          // The old response is also emitted asynchronously, like the new one
          assert(log.flush() == "fetch-2")
        },
        () => {
          assert(log.flush() == (if (isReset) "-" else "obs2: response-1"))
          sub.kill()
          // The old response was already emitted, and the second one is still pending
          stream.addObserver(log.observer("obs3"))
          assert(log.flush() == "fetch-3")
        },
        () => {
          assert(log.flush() == "-")
          request(3).respond()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "obs3: response-3")
      )
    }

    it(s"restarted after the request failed while stopped, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        sub1.kill()
        request(1).fail()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "fetch-2")
        },
        () => {
          assert(log.flush() == (if (isReset) "-" else "obs2: ERR TypeError: network-1"))
          request(2).respond()
          request(2).loadBody()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "text-2, obs2: body-2")
      )
    }

    // The old response stays pending until it's emitted, or until a new response arrives
    it(s"response arrived while stopped, restarted several times, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset))
      var sub = stream.addObserver(log.observer("obs1"))

      steps {
        sub.kill()
        request(1).respond()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          // Stopped before we could start reading the body
          stream.addObserver(log.observer("obs2")).kill()
          sub = stream.addObserver(log.observer("obs3"))
          assert(log.flush() == "fetch-2, fetch-3")
        },
        () => {
          assert(log.flush() == (if (isReset) "-" else "text-1"))
          // Stopped while loading the body
          sub.kill()
          stream.addObserver(log.observer("obs4"))
          request(1).loadBody()
          assert(log.flush() == "fetch-4")
        },
        () => {
          assert(log.flush() == (if (isReset) "-" else "obs4: body-1"))
          request(2).respond()
          request(2).loadBody()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "-")
      )
    }

    // Undecided if the old response should still be emitted here, now that there's a new
    // request. For now, it's emitted if its body is loaded before the new response
    // arrives. The new one is always emitted.
    it(s"restarted while loading the body, which loads before the new response, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).respond()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "text-1")
          sub1.kill()
          stream.addObserver(log.observer("obs2"))
          request(1).loadBody()
          assert(log.flush() == "fetch-2")
        },
        () => {
          withClue(if (isReset) "" else "[characterization] ") {
            assert(log.flush() == (if (isReset) "-" else "obs2: body-1"))
          }
          request(2).respond()
          request(2).loadBody()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "text-2, obs2: body-2")
      )
    }

    // Same as above, but the new response arrives first. We don't wait for the old body,
    // because then a slow old response would delay the new one.
    it(s"response arrived while stopped, but its body loads after the new response arrives, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        sub1.kill()
        request(1).respond()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "fetch-2")
        },
        () => {
          assert(log.flush() == (if (isReset) "-" else "text-1"))
          request(2).respond()
          assert(log.flush() == "-")
        },
        () => {
          assert(log.flush() == "text-2")
          request(1).loadBody()
          assert(log.flush() == "-")
        },
        () => {
          withClue(if (isReset) "" else "[characterization] ") {
            assert(log.flush() == "-")
          }
          request(2).loadBody()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "obs2: body-2")
      )
    }

    it(s"response arrived while stopped, restarted twice in one transaction, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.raw
        .get(url, _.resetOnStop(isReset))
        .map(FakeFetch.show)
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        sub1.kill()
        request(1).respond()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          Transaction { _ =>
            stream.addObserver(log.observer("obs2")).kill()
            stream.addObserver(log.observer("obs3"))
          }
          assert(log.flush() == "fetch-2, fetch-3")
        },
        () => assert(log.flush() == (if (isReset) "-" else "obs3: response-1")),
        () => assert(log.flush() == "-")
      )
    }

    // The old response must still come first, even though we need to read its body. The
    // error is also a response, so it's emitted too.
    for (isThrown <- List(false, true)) {
      it(s"response arrived while stopped, but `fetch` fails immediately on restart, isThrown = $isThrown, resetOnStop = $isReset") {
        val f = new Fixture
        import f._, f.fakeFetch._
        val stream = FetchStream.get(url, _.resetOnStop(isReset))
        var sub = stream.addObserver(log.observer("obs1"))

        steps {
          sub.kill()
          request(1).respond()
          request(1).loadBody()
          assert(log.flush() == "fetch-1")
        }(
          () => {
            assert(log.flush() == "-")
            shouldThrow = isThrown
            shouldFailImmediately = !isThrown
            sub = stream.addObserver(log.observer("obs2"))
            assert(log.flush() == "fetch-2")
          },
          () => {
            val oldResponse = if (isReset) "" else "text-1, obs2: body-1, "
            val error = if (isThrown) "fetch-2-error" else "TypeError: network-2"
            assert(log.flush() == s"${oldResponse}obs2: ERR $error")
            shouldThrow = false
            shouldFailImmediately = false
            sub.kill()
            stream.addObserver(log.observer("obs3"))
            assert(log.flush() == "fetch-3")
          },
          () => assert(log.flush() == "-")
        )
      }
    }

    // The old response must still come first
    it(s"response arrived while stopped, new response is available right away, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        sub1.kill()
        request(1).respond()
        request(1).loadBody()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          stream.addObserver(log.observer("obs2"))
          request(2).respond()
          request(2).loadBody()
          assert(log.flush() == "fetch-2")
        },
        () => {
          val oldResponse = if (isReset) "" else "text-1, obs2: body-1, "
          assert(log.flush() == s"${oldResponse}text-2, obs2: body-2")
        }
      )
    }
  }

  // Browsers can delay timers in background tabs by up to a second. v17.2.1 doesn't wait
  // for a timer here either.
  it("emits the response without waiting for another timer") {
    val f = new Fixture
    import f._, f.fakeFetch._
    FetchStream.get(url).addObserver(log.observer("obs"))

    steps {
      assert(log.flush() == "fetch-1")
    }(
      () => {
        js.timers.setTimeout(0)(log += "timer")
        request(1).respond()
        request(1).loadBody()
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == "text-1, obs: body-1, timer")
    )
  }

  it("restarted while waiting for the response, but `fetch` throws: only emits that error") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream.get(url)
    stream.addObserver(log.observer("obs1")).kill()
    shouldThrow = true
    stream.addObserver(log.observer("obs2"))

    steps {
      request(1).respond()
      request(1).loadBody()
      assert(log.flush() == "fetch-1, fetch-2")
    }(
      () => assert(log.flush() == "obs2: ERR fetch-2-error")
    )
  }

  // -- emitOnce: there's only one request, and we emit its response once, whenever we
  //    can. With `resetOnStop`, we don't emit it after we're stopped.

  // Here, `resetOnStop` makes no difference, because the response was already emitted.

  for (isReset <- List(false, true)) {

    it(s"emitOnce: restarted after the response: emits nothing, and doesn't start the abort source, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val abortSource = EventStream.fromCustomSource[Any](
        start = (_, _, _, _) => log += "abortSource-start",
        stop = _ => log += "abortSource-stop"
      )
      val stream = FetchStream.get(url, _.emitOnce(true), _.resetOnStop(isReset), _.abortStream(abortSource))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).respond()
        request(1).loadBody()
        assert(log.flush() == "abortSource-start, fetch-1")
      }(
        () => {
          assert(log.flush() == "text-1, obs1: body-1")
          sub1.kill()
          assert(log.flush() == "abortSource-stop")
          stream.addObserver(log.observer("obs2")).kill()
          stream.addObserver(log.observer("obs3"))
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "-")
      )
    }

    it(s"emitOnce: restarted after a failed request: emits nothing, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.emitOnce(true), _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).fail()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "obs1: ERR TypeError: network-1")
          sub1.kill()
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "-")
      )
    }
  }

  for (isReset <- List(false, true)) {

    it(s"emitOnce: response arrives while stopped, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.emitOnce(true), _.resetOnStop(isReset))
      var sub = stream.addObserver(log.observer("obs1"))

      steps {
        assert(log.flush() == "fetch-1")
      }(
        () => {
          sub.kill()
          request(1).respond()
          request(1).loadBody()
          assert(log.flush() == "-")
        },
        () => {
          assert(log.flush() == "-")
          sub = stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "-")
        },
        () => {
          assert(log.flush() == (if (isReset) "-" else "text-1, obs2: body-1"))
          sub.kill()
          stream.addObserver(log.observer("obs3"))
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "-")
      )
    }

    it(s"emitOnce: restarted several times in a row right away, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.emitOnce(true), _.resetOnStop(isReset))
      stream.addObserver(log.observer("obs1")).kill()
      stream.addObserver(log.observer("obs2")).kill()
      stream.addObserver(log.observer("obs3"))

      steps {
        request(1).respond()
        request(1).loadBody()
        assert(log.flush() == "fetch-1")
      }(
        () => assert(log.flush() == (if (isReset) "-" else "text-1, obs3: body-1"))
      )
    }

    it(s"emitOnce: restarted inside a transaction, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.emitOnce(true), _.resetOnStop(isReset))

      steps {
        Transaction { _ =>
          stream.addObserver(log.observer("obs1")).kill()
          stream.addObserver(log.observer("obs2"))
        }
        request(1).respond()
        request(1).loadBody()
        assert(log.flush() == "fetch-1")
      }(
        () => assert(log.flush() == (if (isReset) "-" else "text-1, obs2: body-1"))
      )
    }

    it(s"emitOnce: body arrives while stopped, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.emitOnce(true), _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).respond()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "text-1")
          sub1.kill()
          request(1).loadBody()
          assert(log.flush() == "-")
        },
        () => {
          assert(log.flush() == "-")
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "-")
        },
        // The body can only be read once, so there must be no other "text-1"
        () => assert(log.flush() == (if (isReset) "-" else "obs2: body-1"))
      )
    }

    it(s"emitOnce: abortStream aborts after a restart, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val abortBus = new EventBus[Unit]
      val stream = FetchStream.get(
        url, _.emitOnce(true), _.resetOnStop(isReset), _.abortStream(abortBus.events)
      )
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        sub1.kill()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          stream.addObserver(log.observer("obs2"))
          abortBus.emit(())
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == (if (isReset) "-" else s"obs2: $abortError"))
      )
    }

    // This is like any other failed request: its error is the only response
    it(s"emitOnce: `fetch` throws, and we're stopped before the error is emitted, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.emitOnce(true), _.resetOnStop(isReset))
      shouldThrow = true
      var sub = stream.addObserver(log.observer("obs1"))

      steps {
        sub.kill()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          shouldThrow = false
          sub = stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "-")
        },
        () => {
          assert(log.flush() == (if (isReset) "-" else "obs2: ERR fetch-1-error"))
          sub.kill()
          stream.addObserver(log.observer("obs3"))
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "-")
      )
    }

    it(s"emitOnce: abortStream aborts while loading the body after a restart, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val abortBus = new EventBus[Unit]
      val stream = FetchStream.get(
        url, _.emitOnce(true), _.resetOnStop(isReset), _.abortStream(abortBus.events)
      )
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).respond()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "text-1")
          sub1.kill()
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "-")
        },
        () => {
          assert(log.flush() == "-")
          abortBus.emit(())
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == (if (isReset) "-" else s"obs2: $abortError"))
      )
    }

    // Undecided if `abortStream` should also abort the request while we're stopped, because
    // with `emitOnce`, we still emit its response later. We don't observe `abortStream`
    // then, because observables should not observe anything while they're stopped.
    it(s"emitOnce: abortStream emits while stopped, so it doesn't abort, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val abortBus = new EventBus[Unit]
      val stream = FetchStream.get(
        url, _.emitOnce(true), _.resetOnStop(isReset), _.abortStream(abortBus.events)
      )
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        sub1.kill()
        abortBus.emit(())
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          stream.addObserver(log.observer("obs2"))
          request(1).respond()
          request(1).loadBody()
          assert(log.flush() == "-")
        },
        () => withClue(if (isReset) "" else "[characterization] ") {
          assert(log.flush() == (if (isReset) "-" else "text-1, obs2: body-1"))
        }
      )
    }

    it(s"emitOnce: if another parent throws in onWillStart, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      var shouldThrow = true
      val other = new OnWillStartStream[String](if (shouldThrow) throw new Exception("other-error"))
      val stream = EventStream.merge(FetchStream.get(url, _.emitOnce(true), _.resetOnStop(isReset)), other)

      steps {
        val error = intercept[Exception] {
          stream.addObserver(log.observer("obs1"))
        }
        assert(error.getMessage == "other-error")
        assert(log.flush() == "fetch-1")
      }(
        () => {
          shouldThrow = false
          stream.addObserver(log.observer("obs2"))
          request(1).respond()
          request(1).loadBody()
          assert(log.flush() == "-")
        },
        // The failed start is finished before we stop, so the only request was sent
        // then. With `resetOnStop`, that means that nobody gets the response.
        () => withClue(if (isReset) "[characterization] " else "") {
          assert(log.flush() == (if (isReset) "-" else "text-1, obs2: body-1"))
        }
      )
    }
  }

  // -- Aborting

  // An aborted response is always dropped, even if `resetOnStop` is false.

  // The first request fails after the restart, but `obs2` must not get its error. It
  // must also be handled, otherwise the test environment would report it.
  for {
    isEmitOnce <- List(false, true)
    isReset <- List(false, true)
  } {
    it(s"abortOnStop, emitOnce = $isEmitOnce, resetOnStop = $isReset: restarted inside a transaction: the old response is dropped") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.emitOnce(isEmitOnce), _.resetOnStop(isReset), _.abortOnStop())

      steps {
        Transaction { _ =>
          stream.addObserver(log.observer("obs1")).kill()
          stream.addObserver(log.observer("obs2"))
        }
        assert(log.flush() == (if (isEmitOnce) "fetch-1" else "fetch-1, fetch-2"))
      }(
        () => {
          assert(log.flush() == "-")
          lastRequest.respond()
          lastRequest.loadBody()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == (if (isEmitOnce) "-" else "text-2, obs2: body-2"))
      )
    }
  }

  for (isReset <- List(false, true)) {
    it(s"emitOnce and abortOnStop: stopped while waiting: the abort error is dropped, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.emitOnce(true), _.resetOnStop(isReset), _.abortOnStop())
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        sub1.kill()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "-")
      )
    }
  }

  // Observers get the event before `FetchStream` does, so we're already stopped when we abort
  for {
    isEmitOnce <- List(false, true)
    isLoadingBody <- List(false, true)
  } {
    it(s"the same event stops the stream and aborts the request, emitOnce = $isEmitOnce, isLoadingBody = $isLoadingBody: the abort error is dropped") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val cancelBus = new EventBus[Unit]
      val stream = FetchStream.get(
        url, _.emitOnce(isEmitOnce), _.abortStream(cancelBus.events)
      )
      val sub1 = stream.addObserver(log.observer("obs1"))
      val cancelSub = cancelBus.events.foreach(_ => sub1.kill())

      steps {
        if (isLoadingBody) {
          request(1).respond()
        }
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == (if (isLoadingBody) "text-1" else "-"))
          cancelBus.emit(())
          assert(abortedRequests == List(1))
          assert(log.flush() == "-")
        },
        () => {
          assert(log.flush() == "-")
          cancelSub.kill()
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == (if (isEmitOnce) "-" else "fetch-2"))
        },
        () => {
          assert(log.flush() == "-")
          if (!isEmitOnce) {
            request(2).respond()
            request(2).loadBody()
          }
          assert(log.flush() == "-")
        },
        () => {
          assert(log.flush() == (if (isEmitOnce) "-" else "text-2, obs2: body-2"))
          assert(abortedRequests == List(1))
        }
      )
    }
  }

  // The browser delivers the error asynchronously, and we're stopped by then
  for (isEmitOnce <- List(false, true)) {
    it(s"abortStream aborts, then stopped right away, emitOnce = $isEmitOnce: the abort error is dropped") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val abortBus = new EventBus[Unit]
      val stream = FetchStream.get(
        url, _.emitOnce(isEmitOnce), _.abortStream(abortBus.events)
      )
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        abortBus.emit(())
        sub1.kill()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "-")
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == (if (isEmitOnce) "-" else "fetch-2"))
        },
        () => assert(log.flush() == "-")
      )
    }
  }

  // `obs2` starts, and we're about to emit the old response, but it's emitted
  // asynchronously, so all of this happens first. The old response was aborted too, so its
  // body can't be read anymore.
  it("response arrived while stopped, but we abort and restart before it's emitted: it's dropped") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val abortBus = new EventBus[Unit]
    val stream = FetchStream.raw
      .get(url, _.abortStream(abortBus.events))
      .map(FakeFetch.show)
    var sub = stream.addObserver(log.observer("obs1"))

    steps {
      sub.kill()
      request(1).respond()
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "-")
        sub = stream.addObserver(log.observer("obs2"))
        abortBus.emit(())
        sub.kill()
        stream.addObserver(log.observer("obs3"))
        assert(log.flush() == "fetch-2, fetch-3")
      },
      () => {
        assert(log.flush() == "-")
        request(3).respond()
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == "obs3: response-3")
    )
  }

  for (isReset <- List(false, true)) {
    it(s"abortOnStop: restarted while loading the body: the abort error is dropped, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream.get(url, _.resetOnStop(isReset), _.abortOnStop())
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).respond()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "text-1")
          sub1.kill()
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == "fetch-2")
        },
        () => {
          assert(log.flush() == "-")
          request(2).respond()
          request(2).loadBody()
          assert(log.flush() == "-")
        },
        () => assert(log.flush() == "text-2, obs2: body-2")
      )
    }
  }

  // The old requests are still running, even though we don't need their responses anymore,
  // so we don't emit their errors either.
  for (isReset <- List(false, true)) {
    it(s"abortStream aborts all requests that are still running, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val abortBus = new EventBus[Unit]
      val stream = FetchStream.get(url, _.resetOnStop(isReset), _.abortStream(abortBus.events))
      stream.addObserver(log.observer("obs1")).kill()
      stream.addObserver(log.observer("obs2")).kill()
      var sub = stream.addObserver(log.observer("obs3"))

      steps {
        assert(log.flush() == "fetch-1, fetch-2, fetch-3")
        abortBus.emit(())
        assert(abortedRequests == List(1, 2, 3))
      }(
        () => {
          assert(log.flush() == s"obs3: $abortError")
          // The next request must not be aborted, even though the previous ones were
          sub.kill()
          sub = stream.addObserver(log.observer("obs4"))
          request(4).respond()
          request(4).loadBody()
          assert(log.flush() == "fetch-4")
        },
        () => {
          assert(log.flush() == "text-4, obs4: body-4")
          assert(abortedRequests == List(1, 2, 3))
        }
      )
    }
  }

  // Both requests fail, but the user has only aborted once, so we only emit one error
  it("abortStream aborts while loading an old body after a restart: emits one abort error") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val abortBus = new EventBus[Unit]
    val stream = FetchStream.get(url, _.abortStream(abortBus.events))
    val sub1 = stream.addObserver(log.observer("obs1"))

    steps {
      sub1.kill()
      request(1).respond()
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "-")
        stream.addObserver(log.observer("obs2"))
        assert(log.flush() == "fetch-2")
      },
      () => {
        assert(log.flush() == "text-1")
        abortBus.emit(())
        assert(abortedRequests == List(1, 2))
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == s"obs2: $abortError"),
      () => assert(log.flush() == "-")
    )
  }

  it("abortStream aborts while loading the body") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val abortBus = new EventBus[Unit]
    val stream = FetchStream.get(url, _.abortStream(abortBus.events))
    stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "text-1")
        abortBus.emit(())
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == s"obs1: $abortError")
    )
  }

  it("abortStream emits an error: it's reported as unhandled, and the response still arrives") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val abortBus = new EventBus[Unit]
    val stream = FetchStream.get(url, _.abortStream(abortBus.events))
    stream.addObserver(log.observer("obs1"))

    steps {
      abortBus.writer.onError(new Exception("abortBus-error"))
      assert(log.flush() == "fetch-1, unhandled: abortBus-error")
    }(
      () => {
        request(1).respond()
        assert(log.flush() == "-")
      },
      () => {
        // Same while loading the body
        abortBus.writer.onError(new Exception("abortBus-error-2"))
        request(1).loadBody()
        assert(log.flush() == "text-1, unhandled: abortBus-error-2")
      },
      () => assert(log.flush() == "obs1: body-1")
    )
  }

  it("abortStream emits an error on start: it's reported as unhandled, and the response still arrives") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val abortSource = EventStream.fromTry(Failure[Unit](new Exception("abortSource-error")))
    val stream = FetchStream.get(url, _.abortStream(abortSource))
    stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      request(1).loadBody()
      assert(log.flush() == "fetch-1, unhandled: abortSource-error")
    }(
      () => assert(log.flush() == "text-1, obs1: body-1")
    )
  }

  it("abortStream emits an error between the events of the decoded stream: we get the rest") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val abortBus = new EventBus[Unit]
    val decodedBus = new EventBus[String]
    val stream = FetchStream
      .withDecoder[String](_ => decodedBus.events)
      .get(url, _.abortStream(abortBus.events))
    stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      assert(log.flush() == "fetch-1")
    }(
      () => {
        decodedBus.emit("a")
        abortBus.writer.onError(new Exception("abortBus-error"))
        decodedBus.emit("b")
        assert(log.flush() == "obs1: a, unhandled: abortBus-error, obs1: b")
      }
    )
  }

  // -- Decoding

  it("emits the error if decodeResponse throws") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream
      .withDecoder[String](_ => throw new Exception("decode-error"))
      .get(url)
    stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      assert(log.flush() == "fetch-1")
    }(
      () => assert(log.flush() == "obs1: ERR decode-error")
    )
  }

  // The error counts as the response, so we don't decode it again on restart
  it("emits the error if creating the promise in `fromJsPromise` throws in the decoder") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream
      .withDecoder[String](_ => EventStream.fromJsPromise {
        log += "decode"
        throw new Exception("decode-error")
      })
      .get(url, _.emitOnce(true))
    val sub1 = stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "decode, obs1: ERR decode-error")
        sub1.kill()
        stream.addObserver(log.observer("obs2"))
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == "-")
    )
  }

  it("emits the error if the decoded stream throws in onWillStart") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream
      .withDecoder[String](_ => new OnWillStartStream[String](throw new Exception("onWillStart-error")))
      .get(url)
    stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      assert(log.flush() == "fetch-1")
    }(
      () => assert(log.flush() == "obs1: ERR onWillStart-error")
    )
  }

  it("emits all events of the decoded stream, and stops it when stopped") {
    val f = new Fixture
    import f._, f.fakeFetch._
    var emit: String => Unit = _ => ()
    val stream = FetchStream
      .withDecoder[String](_ => EventStream.fromCustomSource[String](
        start = (fireValue, _, _, _) => {
          log += "decoded-start"
          emit = fireValue
          fireValue("a")
          fireValue("b")
        },
        stop = _ => log += "decoded-stop"
      ))
      .get(url)
    val sub = stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "decoded-start, obs1: a, obs1: b")
        emit("c")
        assert(log.flush() == "obs1: c")
        sub.kill()
        assert(log.flush() == "decoded-stop")
        stream.addObserver(log.observer("obs2"))
        assert(log.flush() == "fetch-2")
      },
      // Ideally, we'd continue with the old response until the new one arrives, if the
      // decoder can do that. But most decoders would emit the same events again. See
      // `FetchStreamChunksSpec`.
      () => withClue("[known limitation] ") {
        assert(log.flush() == "-")
      }
    )
  }

  // Ideally, we'd continue here too, see the test above
  it("[known limitation] emitOnce: a decoded stream that has already emitted isn't started again") {
    val f = new Fixture
    import f._, f.fakeFetch._
    val stream = FetchStream
      .withDecoder[String](_ => EventStream.fromCustomSource[String](
        start = (fireValue, _, _, _) => {
          log += "decoded-start"
          fireValue("a")
        },
        stop = _ => log += "decoded-stop"
      ))
      .get(url, _.emitOnce(true))
    val sub = stream.addObserver(log.observer("obs1"))

    steps {
      request(1).respond()
      assert(log.flush() == "fetch-1")
    }(
      () => {
        assert(log.flush() == "decoded-start, obs1: a")
        sub.kill()
        assert(log.flush() == "decoded-stop")
        stream.addObserver(log.observer("obs2"))
        assert(log.flush() == "-")
      },
      () => assert(log.flush() == "-")
    )
  }

  // Ideally, we would not decode the same response again. But streams don't complete, so we
  // can't tell if the decoder is done, or if it will still emit something.
  for (isEmitOnce <- List(false, true)) {
    it(s"[known limitation] a decoder that doesn't emit anything runs again on restart, emitOnce = $isEmitOnce") {
      val f = new Fixture
      import f._, f.fakeFetch._
      val stream = FetchStream
        .withDecoder[String] { response =>
          EventStream.fromJsPromise(response.text()).filter { text =>
            log += s"decode: $text"
            false
          }
        }
        .get(url, _.emitOnce(isEmitOnce))
      val sub = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).respond()
        request(1).loadBody()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "text-1, decode: body-1")
          sub.kill()
          stream.addObserver(log.observer("obs2"))
          assert(log.flush() == (if (isEmitOnce) "-" else "fetch-2"))
        },
        () => assert(log.flush() == "decode: body-1")
      )
    }
  }

  // The decoder hasn't emitted yet, so unless `resetOnStop` is set, we resume it. Like in
  // `flatMapSwitch`, that happens right away, because it was already started before.
  for {
    isEmitOnce <- List(false, true)
    isReset <- List(false, true)
  } {
    it(s"decoder's stop callback starts the stream again, emitOnce = $isEmitOnce, resetOnStop = $isReset") {
      val f = new Fixture
      import f._, f.fakeFetch._
      var emit: String => Unit = _ => ()
      var shouldRestart = true
      var numDecoded = 0
      lazy val stream: EventStream[String] = FetchStream
        .withDecoder[String] { _ =>
          numDecoded += 1
          val index = numDecoded
          EventStream.fromCustomSource[String](
            start = (fireValue, _, _, _) => {
              log += s"decoded-$index-start"
              emit = fireValue
            },
            stop = _ => {
              log += s"decoded-$index-stop"
              if (shouldRestart) {
                shouldRestart = false
                stream.addObserver(log.observer("obs2"))
              }
            }
          )
        }
        .get(url, _.emitOnce(isEmitOnce), _.resetOnStop(isReset))
      val sub1 = stream.addObserver(log.observer("obs1"))

      steps {
        request(1).respond()
        assert(log.flush() == "fetch-1")
      }(
        () => {
          assert(log.flush() == "decoded-1-start")
          sub1.kill()
          val fetch = if (isEmitOnce) "" else ", fetch-2"
          val resume = if (isReset) "" else ", decoded-1-start"
          assert(log.flush() == s"decoded-1-stop$fetch$resume")
        },
        () => {
          assert(log.flush() == "-")
          emit("a")
          assert(log.flush() == (if (isReset) "-" else "obs2: a"))
          lastRequest.respond()
          assert(log.flush() == "-")
        },
        () => {
          val stopFirst = if (isReset) "" else "decoded-1-stop, "
          assert(log.flush() == (if (isEmitOnce) "-" else s"${stopFirst}decoded-2-start"))
        }
      )
    }
  }
}
