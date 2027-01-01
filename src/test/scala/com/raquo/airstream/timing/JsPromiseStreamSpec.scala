package com.raquo.airstream.timing

import com.raquo.airstream.AsyncUnitSpec
import com.raquo.airstream.core.EventStream
import com.raquo.airstream.fixtures.{Log, TestableOwner}

import scala.scalajs.js

/** What `EventStream.fromJsPromise` does when it's stopped and restarted. */
class JsPromiseStreamSpec extends AsyncUnitSpec {

  for {
    isEmitOnce <- List(false, true)
    isFailed <- List(false, true)
  } {

    val expected = if (isFailed) "ERR promise-error" else "1"

    class Fixture {

      implicit val owner: TestableOwner = new TestableOwner

      val log: Log = new Log

      var settle: () => Unit = () => ()

      val stream: EventStream[Int] = EventStream.fromJsPromise(
        new js.Promise[Int]((resolve, reject) => {
          settle = () => if (isFailed) reject(new Exception("promise-error")) else resolve(1)
        }),
        emitOnce = isEmitOnce
      )
    }

    it(s"promise settles while started: only emits again without emitOnce, emitOnce = $isEmitOnce, isFailed = $isFailed") {
      val f = new Fixture
      import f._
      val sub1 = stream.addObserver(log.observer("obs1"))
      settle()
      assert(log.flush() == "-")

      delay(5) {
        assert(log.flush() == s"obs1: $expected")
        sub1.kill()
        stream.addObserver(log.observer("obs2"))
        assert(log.flush() == "-")
      }.flatMap(_ => delay(5) {
        assert(log.flush() == (if (isEmitOnce) "-" else s"obs2: $expected"))
      })
    }

    it(s"promise settles while stopped: emits on restart, emitOnce = $isEmitOnce, isFailed = $isFailed") {
      val f = new Fixture
      import f._
      stream.addObserver(log.observer("obs1")).kill()
      settle()

      delay(5) {
        assert(log.flush() == "-")
        // Stopped again before it could emit
        stream.addObserver(log.observer("obs2")).kill()
      }.flatMap(_ => delay(5) {
        assert(log.flush() == "-")
        val sub3 = stream.addObserver(log.observer("obs3"))
        assert(log.flush() == "-")
        sub3
      }).flatMap(sub3 => delay(5) {
        assert(log.flush() == s"obs3: $expected")
        sub3.kill()
        stream.addObserver(log.observer("obs4"))
      }).flatMap(_ => delay(5) {
        assert(log.flush() == (if (isEmitOnce) "-" else s"obs4: $expected"))
      })
    }

    it(s"promise settles after a restart: emits it once, emitOnce = $isEmitOnce, isFailed = $isFailed") {
      val f = new Fixture
      import f._
      stream.addObserver(log.observer("obs1")).kill()

      delay(5) {
        stream.addObserver(log.observer("obs2")).kill()
        stream.addObserver(log.observer("obs3"))
        settle()
        assert(log.flush() == "-")
      }.flatMap(_ => delay(5) {
        assert(log.flush() == s"obs3: $expected")
      }).flatMap(_ => delay(5) {
        assert(log.flush() == "-")
      })
    }
  }

  for (isEmitOnce <- List(false, true)) {

    it(s"creating the promise throws: emits the error like a rejected promise, emitOnce = $isEmitOnce") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val stream = EventStream.fromJsPromise[Int](
        {
          log += "create"
          throw new Exception("create-error")
        },
        emitOnce = isEmitOnce
      )
      val sub1 = stream.addObserver(log.observer("obs1"))
      assert(log.flush() == "create")

      delay(5) {
        assert(log.flush() == "obs1: ERR create-error")
        sub1.kill()
        stream.addObserver(log.observer("obs2"))
        assert(log.flush() == "-")
      }.flatMap(_ => delay(5) {
        assert(log.flush() == (if (isEmitOnce) "-" else "obs2: ERR create-error"))
      })
    }

    it(s"creating the promise throws, stopped before the error is emitted: emits it on restart, emitOnce = $isEmitOnce") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val stream = EventStream.fromJsPromise[Int](
        {
          log += "create"
          throw new Exception("create-error")
        },
        emitOnce = isEmitOnce
      )
      stream.addObserver(log.observer("obs1")).kill()
      assert(log.flush() == "create")

      delay(5) {
        assert(log.flush() == "-")
        stream.addObserver(log.observer("obs2"))
        assert(log.flush() == "-")
      }.flatMap(_ => delay(5) {
        assert(log.flush() == "obs2: ERR create-error")
      })
    }
  }

  it("creates the promise in onStart, when other observables are ready") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val stream = EventStream.fromJsPromise {
      log += "create"
      js.Promise.resolve[Int](1)
    }
    val other = EventStream.fromCustomSource[Int](
      shouldStart = _ => {
        log += "other-shouldStart"
        true
      },
      start = (_, _, _, _) => log += "other-start",
      stop = _ => ()
    )
    EventStream.merge(stream, other).addObserver(log.observer("obs"))
    assert(log.flush() == "other-shouldStart, create, other-start")

    delay(5) {
      assert(log.flush() == "obs: 1")
    }
  }
}
