package com.raquo.airstream.fixtures

import com.raquo.airstream.core.AirstreamError
import org.scalatest.{Assertions, Failed, Outcome, Succeeded, TestSuite, TestSuiteMixin}

/** Fails any test that leaves an unexpected Airstream unhandled error behind.
  *
  * Errors thrown inside activate / cleanup callbacks are sent to unhandled errors. That
  * includes failed assertions and `onAccessAfterKilled` errors, so without this, tests
  * would not notice those.
  *
  * Tests that expect unhandled errors must consume them with [[assertUnhandledErrors]].
  */
trait FailOnUnhandledErrors extends TestSuiteMixin with Assertions { this: TestSuite =>

  private var unhandledErrors: List[Throwable] = Nil

  abstract override def withFixture(test: NoArgTest): Outcome = {
    val collectError: Throwable => Unit = err => unhandledErrors = unhandledErrors :+ err
    unhandledErrors = Nil
    AirstreamError.registerUnhandledErrorCallback(collectError)
    AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
    try {
      val outcome = super.withFixture(test)
      if (unhandledErrors.isEmpty) {
        outcome
      } else {
        val errorsStr = unhandledErrors.map(AirstreamError.getFullMessage).mkString("; ")
        outcome match {
          case Succeeded =>
            Failed(s"Unexpected unhandled errors: $errorsStr", unhandledErrors.head)
          case _ =>
            // Report these too, because they might be the reason why the test failed
            println(s"Unhandled errors in `${test.name}`: $errorsStr")
            outcome
        }
      }
    } finally {
      AirstreamError.registerUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
      AirstreamError.unregisterUnhandledErrorCallback(collectError)
    }
  }

  /** Check the errors reported since the last time this was called, in order. */
  protected def assertUnhandledErrors(expectedMessages: String*): Unit = {
    val actualMessages = unhandledErrors.map(_.getMessage)
    unhandledErrors = Nil
    assert(actualMessages == expectedMessages.toList)
  }
}
