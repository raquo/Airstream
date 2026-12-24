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
    * Note: You can't make this subscription active again from inside its own `deactivate()`
    *       callback, do it afterwards instead. Inside `deactivate()`:
    *        - Transferring to another active owner throws.
    *        - [[clearOwner]] and transferring to an inactive owner are allowed, unless
    *          another [[clearOwner]] or [[setOwner]] call is still removing our owner.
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
    * Note: You can change the owner of this subscription, or deactivate or restart its
    *       owner, inside its own `activate()` callback. This doesn't call any callbacks
    *       while `activate()` is running. When it returns, we call `deactivate()` if this
    *       subscription doesn't have an active owner at that point.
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
        // Owner is the same – do nothing, unless it's being cleared or replaced, in which
        // case this call asks for the opposite, so we throw.
        ensureNotKilling()
      } else {
        val isNextOwnerActiveOrActivating =
          nextOwner.activationState.isActiveOrActivating
        if (isNextOwnerActiveOrActivating) {
          ensureNotDeactivating()
        }
        ensureNotKilling()

        // We check our own activation state rather than the current owner's – see
        // [[currentOwnerActivationState]].
        isLiveTransferInProgress =
          isNextOwnerActiveOrActivating && activationState == ActivationState.Active

        // It's hard to wrap your head around this isLiveTransferInProgress logic.
        //  - essentially when transferring this subscription from one owner to another
        //    we don't want activate() or deactivate() calls to happen because the
        //    subscription still has an owner, we're just changing who it is.
        //  - to achieve this we use this internal isLiveTransferInProgress flag that
        //    we look up to see when we shouldn't make those activate() and deactivate()
        //    calls.

        // In a live transfer, this doesn't call `deactivate()`, see `cleanup` below.
        maybeSubscription.foreach { subscription =>
          killSubscription(subscription)
          maybeSubscription = None
        }

        val newPilotSubscription = DynamicSubscription.unsafeUnregistered(
          dynamicOwner = nextOwner,
          activate = parentOwner => {
            // Our owner was just activated, but we can't call `activate()` if our
            // `deactivate()` is still running. Throw an error, so that the user knows that
            // this subscription was not activated.
            // This happens if `deactivate()` transfers us to an inactive owner, and then
            // activates that owner. The check at the top of `setOwner` can't catch that.
            ensureNotDeactivating()

            // We create this subscription before calling `activate()`, so that if
            // `activate()` deactivates our DynamicOwner, that kills `parentOwner`,
            // and this subscription with it, properly cleaning it up.
            val subscription = new Subscription(
              owner = parentOwner,
              cleanup = () => {
                // If subscription is Activating, we don't call `deactivateNow()` here, because
                // we do it after `activate()` call returns if it's needed (see below).
                if (activationState == ActivationState.Active && !isLiveTransferInProgress) {
                  // If `activate()` transfers us to another active owner, the previous
                  // owner's `subscription` is only killed after `activate()` returns. We
                  // already belong to the new owner then, so we need to remain active.
                  // Note: while we're killing the previous subscription,
                  // `currentOwnerActivationState` is still that of the previous owner, so it
                  // doesn't tell us whether we were replaced.
                  val wasReplaced = !isKillingSubscription && currentOwnerActivationState.exists(_.isActiveOrActivating)
                  if (!wasReplaced) {
                    deactivateNow()
                  }
                }
              }
            )

            // Whether we need to call `activate()` depends on our state:
            // - Inactive: yes.
            // - Active: no, this is a live transfer (`isLiveTransferInProgress`).
            //   Or, only with the legacy `V18_IMMEDIATE_DYNSUB_REMOVAL_FIX_145 = false`:
            //   the previous owner is still activating or deactivating, which delays
            //   killing our previous subscription, so we haven't called `deactivate()`.
            // - Activating: no, `activate()` is already running. It has changed or
            //   restarted our owner, and that's what triggered this callback.
            // - Deactivating: not possible here, see `ensureNotDeactivating()` above.
            if (activationState == ActivationState.Inactive) {
              // println(s"    - activating pilot dynSub which is:")
              _activationState = ActivationState.Activating
              try {
                activate()
                _activationState = ActivationState.Active
                // `activate()` can clear, change, or deactivate our owner. We didn't call
                // `deactivate()` when that happened (see `cleanup`), so do it now.
                if (!currentOwnerActivationState.exists(_.isActiveOrActivating)) {
                  deactivateNow()
                }
              } catch {
                case err: Throwable =>
                  _activationState = ActivationState.Inactive
                  // DynamicSubscription only manages the subscription that we return, and
                  // we're not returning it, so we need to clean it up ourselves.
                  if (!subscription.isKilled) {
                    subscription.kill()
                  }
                  throw err // DynamicSubscription will report it
              }
            }
            subscription
          }
        )

        // println(s"    - created pilot $newPilotSubscription")

        // Set this before `register()`, because `register()` can call `activate()`, which
        // can change our owner again. That needs to find and kill this new subscription.
        maybeSubscription = Some(newPilotSubscription)
        newPilotSubscription.register()

        isLiveTransferInProgress = false
      }
    }
  }

  /** @Throws Exception if `deactivate()` throws. */
  private def deactivateNow(): Unit = {
    _activationState = ActivationState.Deactivating
    try {
      deactivate()
    } finally {
      _activationState = ActivationState.Inactive
    }
  }

  /**  - We can't activate this subscription until it's done deactivating.
    *  - We also can't treat this as a live transfer, because the subscription
    *    is already (partially) deactivated.
    *  - Without this error, the user wouldn't know that the subscription was not
    *    activated, even though its owner is active.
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
    * caller asked for. This includes [[clearOwner]] inside [[clearOwner]]: in Laminar, the
    * exception prevents the inner call from removing an element from the DOM, which the
    * outer call is about to do.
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

  /** Remove the owner of this subscription. See [[setOwner]] for when this can throw. */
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

    /** While the `activate()` callback is running, even if it changes the owner */
    case object Activating extends ActivationState

    /** From the end of the `activate()` callback, until the start of the `deactivate()`
      * callback.
      */
    case object Active extends ActivationState

    /** While the `deactivate()` callback is running */
    case object Deactivating extends ActivationState
  }
}
