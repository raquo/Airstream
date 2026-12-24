package com.raquo.airstream.ownership

import com.raquo.airstream.core.Transaction
import com.raquo.airstream.ownership.TransferableSubscription.ActivationState

/** This subscription is hyper dynamic, allowing you to change DynamicOwner on the fly.
  *
  * It works by creating DynamicSubscription-s under the hood with your provided owner and activate()
  * and deactivate() methods, but it has a special semantic: when transferring this subscription
  * from one active DynamicOwner to another active DynamicOwner, neither activate() nor deactivate()
  * are called because continuity of active ownership is maintained.
  *
  * So in effect, this subscription only cares whether it's owned or not, so it does not expose the
  * owner to you: notice the `activate` callback is not provided with an Owner.
  *
  * An example of where this is useful is tracking mounting and unmounting of elements in Laminar.
  * If an element is mounted, we want to call activate(), if unmounted, we want to call deactivate(),
  * but if the element is MOVED from one mounted parent to another mounted parent, it just remains
  * mounted, this transition is of no interest to us. If not for this subscription's special design,
  * we would need to call deactivate() to "detach" the subscription from its old parent's owner and
  * then immediately afterwards call activate() to "attach" the subscription to the new parent's owner,
  * but that would deactivate and then immediately re-activate all subscriptions on the Laminar element
  * being moved (and all of its descendants), which would be very wasteful. Well, you do need to know
  * Laminar to understand this example.
  *
  * If `activate` or `deactivate` throws, the error is sent to Airstream's unhandled
  * errors (see [[com.raquo.airstream.core.AirstreamError.sendUnhandledError]]).
  *
  * @param activate   Must not throw. If it does, this subscription is considered
  *                   inactive, so `deactivate` will not be called. We will call
  *                   `activate` again the next time that the owner is activated, or when
  *                   transferring to another active owner.
  *                   #TODO[Bug] Changing or restarting the owner inside of `activate`
  *                    does not work properly yet, see [[setOwner]].
  * @param deactivate Must not throw. If it does, this subscription is still
  *                   considered deactivated.
  */
class TransferableSubscription(
  activate: () => Unit,
  deactivate: () => Unit
) {

  /** This is None initially, and when the last subscription was .kill()-ed.
    * Simply deactivating a subscription does not remove it from there.
    */
  private var maybeSubscription: Option[DynamicSubscription] = None

  /** Whether we are currently transferring this subscription from one active owner to another active owner. */
  private var isLiveTransferInProgress: Boolean = false

  /** Whether [[setOwner]] or [[clearOwner]] is currently killing the previous
    * subscription, which can call `deactivate()`.
    */
  private var isKillingSubscription: Boolean = false

  private var _activationState: ActivationState = ActivationState.Inactive

  /** State of this subscription itself, as opposed to [[currentOwnerActivationState]].
    *
    * See [[TransferableSubscription.ActivationState]] for when exactly it changes.
    */
  def activationState: ActivationState = _activationState

  def hasOwner: Boolean = maybeSubscription.nonEmpty

  /** State of this subscription's current owner, or None if it has no owner.
    *
    * This is different from [[activationState]] – an owner activates and deactivates its
    * subscriptions one by one, so while it's activating, this subscription might be
    * inactive (not reached yet) or already active, and while it's deactivating, this
    * subscription might be still active, or already inactive.
    */
  def currentOwnerActivationState: Option[DynamicOwner.ActivationState] = {
    maybeSubscription.map(_.ownerActivationState)
  }

  /** Update the owner of this subscription.
    *
    * Note: Throws if called with a different active owner from inside this
    *       subscription's own `deactivate()` callback. Transferring to an inactive
    *       owner, or calling [[clearOwner]], is allowed there.
    *
    * Note: An owner that is currently deactivating counts as inactive: if this
    *       subscription is active, it's deactivated, and won't be activated until that
    *       owner is activated again.
    *
    * Note: If you transfer to an inactive owner inside `deactivate()`, don't activate
    *       that owner until `deactivate()` is done. Otherwise, we send an error to
    *       unhandled, and this subscription remains inactive, even though its owner is
    *       active. Calling `setOwner` with the same owner does not help, you need to
    *       either re-activate that owner, or transfer this subscription to another
    *       active owner.
    *
    * #TODO[Bug] Those allowed calls currently only work if `deactivate()` is running
    *  because the current owner is being deactivated. If it's running because of a
    *  [[clearOwner]] or [[setOwner]] call, they throw "another setOwner or clearOwner
    *  call is in progress" (or, if called with the same owner that is being cleared,
    *  they're silently ignored). This is a known bug, not intended behaviour.
    *
    * #TODO[Bug] Don't change the owner of this subscription, or restart its owner, inside
    *  its own `activate()` callback. Depending on what called `activate()`, this
    *  subscription can end up inactive under an active owner, or registered with both
    *  owners. This is a known bug, not intended behaviour. It includes observers of
    *  signals' initial values, but not of events emitted on start.
    */
  def setOwner(nextOwner: DynamicOwner): Unit = {
    Transaction.onStart.shared {
      // `activate()` and `deactivate()` can cause streams to emit events, and observers of
      // those events are allowed to change the owner of this subscription again. `shared`
      // delays those events until we're done updating our own state.

      // println(s"    - setOwner of ${this} to ${nextOwner}")
      if (isLiveTransferInProgress) {
        throw new Exception("Unable to set owner on DynamicTransferableSubscription while a transfer on this subscription is already in progress.")
      }

      // @Note this short-circuit is important. As explained in Laminar comments,
      //  when activating / deactivating owners, we have to iterate through their
      //  subscriptions and run user code for each of them. That user code
      //  might trigger other activations / deactivations, and those would be
      //  processed without delay, in this half-activated state where some
      //  subscription could be active but its owner not active, or the other way.
      //  So to be safer, we just short circuit here instead of relying on complex
      //  logic doing what we need in a potentially inconsistent state.
      if (maybeSubscription.exists(_.isOwnedBy(nextOwner))) {
        // Owner is the same – do nothing
      } else {
        val isNextOwnerActiveOrActivating =
          nextOwner.activationState.isActiveOrActivating
        if (isNextOwnerActiveOrActivating) {
          ensureNotDeactivating()
        }
        ensureNotKilling()

        // We check our own activation state rather than the current owner's – see
        // [[currentOwnerActivationState]].
        isLiveTransferInProgress = isNextOwnerActiveOrActivating && (
          activationState == ActivationState.Active || activationState == ActivationState.Activating
        )

        // It's hard to wrap your head around this isLiveTransferInProgress logic.
        //  - essentially when transferring this subscription from one owner to another
        //    we don't want activate() or deactivate() calls to happen because the
        //    subscription still has an owner, we're just changing who it is.
        //  - to achieve this we use this internal isLiveTransferInProgress flag that
        //    we look up to see when we shouldn't make those activate() and deactivate()
        //    calls.

        // Remember that killing a subscription will only call deactivate() if we're not transferring
        // #TODO[Docs] Somehow this snippet below seems to only call subscription.deactivate() when
        //  moving it from active to inactive owner. I get the "active" part – the `maybeCurrentOwner`
        //  check is in DynamicOwner.removeSubscriptionNow, but I don't understand (anymore) why we aren't
        //  getting undesirable deactivation here if we're doing a live transfer.
        //  Figure it out and write a more detailed comment eventually.
        maybeSubscription.foreach { subscription =>
          killSubscription(subscription)
          maybeSubscription = None
        }

        val newPilotSubscription = DynamicSubscription.unsafe(
          nextOwner,
          activate = parentOwner => {
            // If transfer is in progress, this activate method will be called immediately
            // in this NEW subscription that we're creating, so we need to skip activation
            // because there is no gap in ownership, just a transfer.
            // (proof – the previous subscription is active)
            if (!isLiveTransferInProgress) {
              // `deactivate()` can transfer this subscription to an inactive owner, and
              // then activate that owner. The other ensureNotDeactivating() call in
              // `setOwner` (above) can't catch this case.
              ensureNotDeactivating()
              // println(s"    - activating pilot dynSub which is:")
              _activationState = ActivationState.Activating
              // If `activate()` causes another activation, e.g. by transferring this
              // subscription to another active owner, that other activation is done before
              // `activate()` returns or throws. The state is not `Activating` then, and we
              // must not overwrite it, because it belongs to that other activation.
              try {
                activate()
                if (_activationState == ActivationState.Activating) {
                  _activationState = ActivationState.Active
                }
              } catch {
                case err: Throwable =>
                  if (_activationState == ActivationState.Activating) {
                    _activationState = ActivationState.Inactive
                  }
                  throw err // DynamicSubscription will report it
              }
            } else {
              // This matters if `activate()` is what's making this transfer – see above.
              _activationState = ActivationState.Active
            }
            new Subscription(
              parentOwner,
              cleanup = () => {
                // If transfer is in progress when this cleanup happens, this means this cleanup
                // method was be called when killing the PREVIOUS subscription that we're replacing,
                // so we need to skip deactivation here because now the NEW subscription will do it instead.
                if (!isLiveTransferInProgress) {
                  _activationState = ActivationState.Deactivating
                  try {
                    deactivate()
                  } finally {
                    _activationState = ActivationState.Inactive
                  }
                }
              }
            )
          }
        )

        // println(s"    - created pilot $newPilotSubscription")

        maybeSubscription = Some(newPilotSubscription)

        isLiveTransferInProgress = false
      }
    }
  }

  /**  - We can't activate this subscription until it's done deactivating.
    *  - We also can't treat this as a live transfer, because the subscription
    *    is already (partially) deactivated.
    *  - Without this check, the subscription would end up inactive under an
    *    active owner, and would be deactivated twice.
    */
  private def ensureNotDeactivating(): Unit = {
    if (activationState == ActivationState.Deactivating) {
      throw new Exception("Unable to activate TransferableSubscription, or transfer it to an active owner, from inside its own deactivate() callback.")
    }
  }

  /** While we're killing the previous subscription, `maybeSubscription` still refers to
    * it, and the [[setOwner]] or [[clearOwner]] call that's doing that will overwrite
    * `maybeSubscription` when it's done. So, if we let `deactivate()` change the owner
    * at this time, we could end up registered with an owner that we don't know about.
    *
    * This must throw rather than report to unhandled, because we're not doing what the
    * caller asked for.
    *
    * #TODO[Bug] This refuses more than it should – see [[setOwner]].
    */
  private def ensureNotKilling(): Unit = {
    if (isKillingSubscription) {
      throw new Exception("Unable to change owner of TransferableSubscription while another setOwner or clearOwner call is in progress.")
    }
  }

  private def killSubscription(subscription: DynamicSubscription): Unit = {
    isKillingSubscription = true
    try {
      subscription.kill()
    } finally {
      isKillingSubscription = false
    }
  }

  def clearOwner(): Unit = {
    Transaction.onStart.shared { // see comment in `setOwner`
      if (isLiveTransferInProgress) {
        throw new Exception("Unable to clear owner on DynamicTransferableSubscription while a transfer on this subscription is already in progress.")
      }
      ensureNotKilling()

      maybeSubscription.foreach { subscription =>
        // @Warning[Fragile] Don't rush to add this check, figure out the real issue if we run into problems.
        //  - if (subscription.ownerActivationState != DynamicOwner.ActivationState.Inactive)
        killSubscription(subscription)
      }

      maybeSubscription = None
    }
  }
}

object TransferableSubscription {

  /** State of the subscription itself, as opposed to that of its owner, which is
    * [[DynamicOwner.ActivationState]].
    */
  sealed trait ActivationState

  object ActivationState {

    /** Not activated yet, or done running the `deactivate()` callback, or the
      * `activate()` callback threw an error
      */
    case object Inactive extends ActivationState

    /** While the `activate()` callback is running */
    case object Activating extends ActivationState

    /** From the end of the `activate()` callback, until the start of the `deactivate()`
      * callback.
      *
      * If `activate()` transfers this subscription to another active owner, the state is
      * [[Active]] right after that transfer, even though `activate()` is still running.
      * #TODO[Bug] Such transfers don't work properly yet, see [[setOwner]].
      */
    case object Active extends ActivationState

    /** While the `deactivate()` callback is running */
    case object Deactivating extends ActivationState
  }
}
