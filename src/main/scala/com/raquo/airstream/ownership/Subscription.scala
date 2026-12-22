package com.raquo.airstream.ownership

import com.raquo.airstream.core.{AirstreamError, Named}

// @TODO[API] Change cleanup from () => Unit to : => Unit? Would it be possible to override such a field?
/** Represents a leaky resource that needs to be cleaned up.
  *
  * Subscription is linked for its life to a given owner.
  * It can be killed by that owner, or externally using .kill().
  *
  * See also: Ownership documentation, as well as [[Owner]] scaladoc
  *
  * @param cleanup Note: Should not throw. If it does, the error is reported to
  *                [[AirstreamError.sendUnhandledError]], and the subscription
  *                is still considered killed.
  */
class Subscription(
  private[ownership] val owner: Owner,
  private var cleanup: () => Unit
) extends Named {

  /** Make sure we only clean up any given Subscription once, even if the user
    * calls .kill() manually when `owner` has already killed this subscription.
    */
  final private var _isKilled = false

  owner.own(this)

  def isKilled: Boolean = _isKilled

  /** If this subscription was already killed, report to [[AirstreamError.sendUnhandledError]].
    * You can check [[isKilled]] first.
    */
  def kill(): Unit = {
    if (_isKilled) {
      AirstreamError.sendUnhandledError(
        new Exception("Can not kill Subscription: it was already killed.")
      )
    } else {
      cleanupNow()
      owner.onKilledExternally(this)
    }
  }

  private[ownership] def onKilledByOwner(): Unit = {
    if (!_isKilled) {
      cleanupNow()
    }
  }

  /** Must only be called if this subscription is not killed yet. */
  private def cleanupNow(): Unit = {
    // Set _isKilled first before running user code (`cleanup()`) to avoid
    // a potential infinite loop if user code ends up calling .kill() on
    // this same subscription.
    _isKilled = true
    val userCleanup = cleanup
    // A retained dead subscription should not retain the resources captured by cleanup.
    cleanup = Subscription.emptyCleanup
    // Must catch errors here to make sure that whoever is killing this subscription gets
    // to finish the job. For example, `owner` still needs to kill its other
    // subscriptions.
    try {
      userCleanup()
    } catch {
      case err: Throwable => AirstreamError.sendUnhandledError(err)
    }
  }
}

object Subscription {

  private val emptyCleanup: () => Unit = () => ()
}
