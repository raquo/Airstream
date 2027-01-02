package com.raquo.airstream.web

import com.raquo.airstream.AsyncUnitSpec
import com.raquo.airstream.core.AirstreamError
import com.raquo.airstream.fixtures.{FakeFetch, Log, TestableOwner}
import org.scalajs.dom
import org.scalatest.{Assertion, FutureOutcome}

import scala.concurrent.Future
import scala.scalajs.js

/** Replaces `fetch` with a [[FakeFetch]], see there how it differs from the real one. */
abstract class FetchStreamTestBase extends AsyncUnitSpec {

  /** The log of the current test. Unhandled errors are added to it too. */
  private var currentLog: Log = new Log

  private val unhandledErrorCallback: Throwable => Unit = err => {
    currentLog += s"unhandled: ${err.getMessage}"
  }

  protected val url = "https://example.invalid"

  /** Create this first in every test. It stays installed until the test is done. */
  protected class Fixture(logAborts: Boolean = false) {

    implicit val owner: TestableOwner = new TestableOwner

    val log: Log = new Log

    val fakeFetch: FakeFetch = new FakeFetch(log, logAborts)

    currentLog = log

    js.Dynamic.global.globalThis.fetch = fakeFetch.fetch
  }

  /** What an observer logs when the request is aborted */
  protected val abortError: String = {
    val controller = new dom.AbortController
    controller.abort()
    s"ERR ${controller.signal.asInstanceOf[js.Dynamic].reason}"
  }

  override def withFixture(test: NoArgAsyncTest): FutureOutcome = {
    val globalThis = js.Dynamic.global.globalThis
    val previousFetch = globalThis.fetch
    AirstreamError.registerUnhandledErrorCallback(unhandledErrorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
    def cleanUp(): Unit = {
      AirstreamError.registerUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
      AirstreamError.unregisterUnhandledErrorCallback(unhandledErrorCallback)
      globalThis.fetch = previousFetch
    }
    // If the test fails synchronously, this throws. Without cleaning up, the tests after it
    // would fail too.
    val outcome = try super.withFixture(test) catch {
      case err: Throwable =>
        cleanUp()
        throw err
    }
    outcome.onCompletedThen(_ => cleanUp())
  }

  /** Run every step after everything that the previous one has caused is done. */
  protected def steps(first: => Assertion)(others: (() => Assertion)*): Future[Assertion] = {
    others.foldLeft(Future.successful(first)) { (previous, next) =>
      previous.flatMap(_ => delay(0)(next()))
    }
  }
}
