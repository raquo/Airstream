package com.raquo.airstream.timing

import com.raquo.airstream.AsyncUnitSpec
import com.raquo.airstream.core.{EventStream, Signal}
import com.raquo.airstream.fixtures.{Log, TestableOwner}

import scala.scalajs.js

/** What `Signal.fromJsPromise` does when it's stopped and restarted.
  *
  * See also: [[JsPromiseStreamSpec]], [[SignalFromFutureSpec]]
  */
class JsPromiseSignalSpec extends AsyncUnitSpec {

  for {
    isFailed <- List(false, true)
    isMapped <- List(false, true)
  } {

    val expected = if (isFailed) "ERR promise-error" else "Some(1)"

    class Fixture {

      implicit val owner: TestableOwner = new TestableOwner

      val log: Log = new Log

      var settle: () => Unit = () => ()

      val signal: Signal[Option[Int]] = {
        val promiseSignal = Signal.fromJsPromise(
          new js.Promise[Int]((resolve, reject) => {
            settle = () => if (isFailed) reject(new Exception("promise-error")) else resolve(1)
          })
        )
        if (isMapped) promiseSignal.map(identity) else promiseSignal
      }
    }

    it(s"promise settles while started: remembers the value, isFailed = $isFailed, isMapped = $isMapped") {
      val f = new Fixture
      import f._
      val sub1 = signal.addObserver(log.observer("obs1"))
      settle()
      assert(log.flush() == "obs1: None")

      delay(5) {
        assert(log.flush() == s"obs1: $expected")
        sub1.kill()
        signal.addObserver(log.observer("obs2"))
        assert(log.flush() == s"obs2: $expected")
      }.flatMap(_ => delay(5) {
        assert(log.flush() == "-")
      })
    }

    it(s"promise settles while stopped: has the value right away on restart, isFailed = $isFailed, isMapped = $isMapped") {
      val f = new Fixture
      import f._
      signal.addObserver(log.observer("obs1")).kill()
      settle()
      assert(log.flush() == "obs1: None")

      delay(5) {
        assert(log.flush() == "-")
        signal.addObserver(log.observer("obs2"))
        assert(log.flush() == s"obs2: $expected")
      }.flatMap(_ => delay(5) {
        assert(log.flush() == "-")
      })
    }

    it(s"promise settles after a restart: emits it once, isFailed = $isFailed, isMapped = $isMapped") {
      val f = new Fixture
      import f._
      signal.addObserver(log.observer("obs1")).kill()

      delay(5) {
        assert(log.flush() == "obs1: None")
        signal.addObserver(log.observer("obs2"))
        settle()
        assert(log.flush() == "obs2: None")
      }.flatMap(_ => delay(5) {
        assert(log.flush() == s"obs2: $expected")
      }).flatMap(_ => delay(5) {
        assert(log.flush() == "-")
      })
    }
  }

  for (isStopped <- List(false, true)) {
    it(s"creating the promise throws: the error becomes its value, like for a rejected promise, isStopped = $isStopped") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val signal = Signal.fromJsPromise[Int] {
        log += "create"
        throw new Exception("create-error")
      }
      val sub1 = signal.addObserver(log.observer("obs1"))
      assert(log.flush() == "obs1: None, create")
      if (isStopped) {
        sub1.kill()
      }

      delay(5) {
        assert(log.flush() == (if (isStopped) "-" else "obs1: ERR create-error"))
        sub1.kill()
        signal.addObserver(log.observer("obs2"))
        assert(log.flush() == "obs2: ERR create-error")
      }.flatMap(_ => delay(5) {
        assert(log.flush() == "-")
      })
    }
  }

  it("creates the promise in onStart, when other observables are ready") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val signal = Signal.fromJsPromise {
      log += "create"
      js.Promise.resolve[Int](1)
    }
    val other = EventStream.fromCustomSource[Option[Int]](
      shouldStart = _ => {
        log += "other-shouldStart"
        true
      },
      start = (_, _, _, _) => log += "other-start",
      stop = _ => ()
    )
    EventStream.merge(signal.updates, other).addObserver(log.observer("obs"))
    assert(log.flush() == "other-shouldStart, create, other-start")

    delay(5) {
      assert(log.flush() == "obs: Some(1)")
    }
  }
}
