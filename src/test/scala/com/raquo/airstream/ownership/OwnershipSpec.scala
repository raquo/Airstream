package com.raquo.airstream.ownership

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.AirstreamError
import com.raquo.airstream.fixtures.FailOnUnhandledErrors
import com.raquo.airstream.ownership.DynamicOwner.ActivationState
import com.raquo.airstream.util.FeatureFlags
import org.scalactic.source.Position
import org.scalatest.Assertion

import scala.annotation.nowarn

/** Base class for ownership tests */
abstract class OwnershipSpec extends UnitSpec with FailOnUnhandledErrors {

  protected val alreadyKilledMessage = "Can not kill Subscription: it was already killed."

  protected val notFoundMessage = "Can not remove DynamicSubscription from DynamicOwner: subscription not found. Did you already kill it?"

  /** Logs events, so that we can check that all of them happened, in the right order. */
  protected trait EventLog {

    private var events: List[String] = Nil

    def log(event: String): Unit = events = events :+ event

    /** Check the events logged since the last time this was called, in order. */
    def assertEvents(expected: String*): Unit = {
      assert(events == expected.toList)
      events = Nil
    }
  }

  protected def makeDynamicOwner(): DynamicOwner = {
    new DynamicOwner(() => fail("Attempted to use permakilled owner!"))
  }

  protected def assertInactive(dynOwner: DynamicOwner)(implicit pos: Position): Assertion = {
    assert(dynOwner.activationState == ActivationState.Inactive)
  }

  protected def assertActivating(dynOwner: DynamicOwner)(implicit pos: Position): Assertion = {
    assert(dynOwner.activationState.isInstanceOf[ActivationState.Activating])
  }

  /** Fully active, i.e. not activating or deactivating */
  protected def assertActive(dynOwner: DynamicOwner)(implicit pos: Position): Assertion = {
    assert(dynOwner.activationState.isInstanceOf[ActivationState.Active])
  }

  protected def assertDeactivating(dynOwner: DynamicOwner)(implicit pos: Position): Assertion = {
    assert(dynOwner.activationState.isInstanceOf[ActivationState.Deactivating])
  }

  /** Fully active or fully inactive, i.e. not activating or deactivating */
  protected def assertActiveOrInactive(dynOwner: DynamicOwner, isActive: Boolean)(implicit pos: Position): Assertion = {
    if (isActive) assertActive(dynOwner) else assertInactive(dynOwner)
  }

  protected def assertThrowsWithMessage(message: String)(f: => Unit): Unit = {
    assert(intercept[Throwable](f).getMessage == message)
  }

  /** Like [[assertThrowsWithMessage]], but for an error that would normally be sent to
    * unhandled: `f` throws it because of `unsafeRethrowErrorCallback`.
    */
  protected def assertRethrowsUnhandled(message: String)(f: => Unit): Unit = {
    AirstreamError.registerUnhandledErrorCallback(AirstreamError.unsafeRethrowErrorCallback)
    try {
      assertThrowsWithMessage(message)(f)
    } finally {
      AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.unsafeRethrowErrorCallback)
    }
    assertUnhandledErrors(message)
  }

  /** Creates two tests: one with the default immediate removal of subscriptions, and one
    * with the legacy deferred removal.
    */
  protected def itInBothRemovalModes(name: String)(f: => Unit)(implicit pos: Position): Unit = {
    for (isImmediate <- List(true, false)) {
      it(s"$name [immediate removal = $isImmediate]") {
        withImmediateRemoval(isImmediate)(f)
      }
    }
  }

  @nowarn("msg=deprecated")
  protected def withImmediateRemoval(isEnabled: Boolean)(f: => Unit): Unit = {
    val original = FeatureFlags.V18_IMMEDIATE_DYNSUB_REMOVAL_FIX_145
    FeatureFlags.V18_IMMEDIATE_DYNSUB_REMOVAL_FIX_145 = isEnabled
    try f
    finally FeatureFlags.V18_IMMEDIATE_DYNSUB_REMOVAL_FIX_145 = original
  }
}
