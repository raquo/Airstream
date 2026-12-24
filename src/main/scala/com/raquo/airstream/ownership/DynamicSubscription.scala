package com.raquo.airstream.ownership

import com.raquo.airstream.core.{AirstreamError, EventStream, Named, Observable, Observer, Sink, Transaction}
import com.raquo.airstream.eventbus.WriteBus

// @TODO[API] I could make the constructor public but it's less confusing if you use the companion object methods

/** Represents a subscription that can be turned on and off repeatedly.
  * For example, in Laminar the elements can be mounted and unmounted repeatedly,
  * and so their subscriptions are activated and deactivated respectively when
  * those events happen.
  *
  * In contrast, the only thing you can do to a non-dynamic [[Subscription]] is `kill` it,
  * and once that is done, it will remain dead forever.
  *
  * Note that the dynamic subscription is only activated upon creation if its owner is
  * already active (or activating). Otherwise, it's activated the next time that the
  * owner is activated. This includes subscriptions created while the owner is
  * deactivating, e.g. inside another subscription's cleanup.
  *
  * The subscription created by `activate` must not be killed externally,
  * otherwise an error will be reported to [[AirstreamError.sendUnhandledError]]
  * when we try to kill it, because it's already killed.
  *
  * @param activate - Note: Must not throw. If it does, the error is reported to
  *                   [[AirstreamError.sendUnhandledError]]. We don't get a Subscription
  *                   from `activate` then, so we can't clean up anything that it did
  *                   before throwing. (Any subscriptions that it managed to create using
  *                   the provided owner will be killed when `dynamicOwner` is deactivated,
  *                   but not when this DynamicSubscription is killed.)
  *                   This DynamicSubscription remains registered with `dynamicOwner`,
  *                   so `activate` will be called again the next time that the owner is
  *                   activated.
  * @param prepend  - If true, dynamic owner will prepend subscription to the list instead of appending.
  *                   This affects activation and deactivation order of subscriptions.
  */
class DynamicSubscription private (
  dynamicOwner: DynamicOwner,
  activate: Owner => Option[Subscription],
  prepend: Boolean
) extends Named {

  // @Note this can be None even if this dynamic subscription is active (if activate() returned None)
  private var maybeCurrentSubscription: Option[Subscription] = None

  /** Whether `activate` is running. If `activate` deactivates or restarts this same
    * subscription, e.g. by killing it, or by restarting its owner, this becomes false
    * even before `activate` returns.
    */
  private var isActivating: Boolean = false

  /** Adds this subscription to its owner. If the owner is active, this calls `activate`.
    * Must be called exactly once, right after creating this subscription.
    */
  private[ownership] def register(): this.type = {
    dynamicOwner.addSubscription(this, prepend)
    this
  }

  /** State of the owner, not of this subscription: while the owner is activating or
    * deactivating, this subscription might or might not have been reached yet.
    */
  @inline def ownerActivationState: DynamicOwner.ActivationState = dynamicOwner.activationState

  @inline def isOwnedBy(owner: DynamicOwner): Boolean = owner == dynamicOwner

  /** Permanently kill this subscription, deactivating if it's currently active, and
    * removing it from the dynamic owner.
    *
    * If this subscription was already killed, reports error to [[AirstreamError.sendUnhandledError]].
    */
  def kill(): Unit = dynamicOwner.removeSubscription(this)

  /** Does not throw: reports any errors to [[AirstreamError.sendUnhandledError]]
    * so that `owner` can go on to activate its other subscriptions.
    */
  private[ownership] def onActivate(owner: Owner): Unit = {
    // println(s"      - activating $this")
    Transaction.onStart.shared {
      isActivating = true
      try {
        val maybeSubscription = activate(owner)
        if (isActivating) {
          isActivating = false
          maybeCurrentSubscription = maybeSubscription
        } else {
          // In this branch:
          // - `activate` callback has deactivated this DynamicSubscription
          //   while it was running, so `onDeactivate` (see below) couldn't
          //   kill this `subscription` (it wasn't returned yet), and so we
          //   need to do it here.
          // - Note: that subscription could already be killed if the whole
          //   `dynamicOwner` was deactivated, not just this subscription.
          // - Don't touch `maybeCurrentSubscription`: if `activate` also
          //   reactivated `dynamicOwner`, it contains the subscription from
          //   that newer activation.
          maybeSubscription.foreach { subscription =>
            if (!subscription.isKilled) {
              subscription.kill()
            }
          }
        }
      } catch {
        case err: Throwable =>
          isActivating = false
          AirstreamError.sendUnhandledError(err)
      }
    }
  }

  /** Does not throw: reports any errors to [[AirstreamError.sendUnhandledError]]
    * so that `owner` can go on to deactivate its other subscriptions.
    */
  private[ownership] def onDeactivate(): Unit = {
    // println(s"      - deactivating $this")
    Transaction.onStart.shared {
      // If we're being called from inside `activate`, it hasn't returned
      // its subscription yet, so we can't kill it here. Setting this to
      // `false` tells `onActivate` to kill it as soon as `activate`
      // returns (see above).
      isActivating = false
      maybeCurrentSubscription.foreach { currentSubscription =>
        // println("      -> kill current sub")
        // Must clear this before running user code (`cleanup`), because that code might
        // `kill()` this same DynamicSubscription. That's legitimate, e.g. for one-time
        // subscriptions, so we shouldn't try to kill `currentSubscription` again then.
        maybeCurrentSubscription = None
        currentSubscription.kill()
      }
    }
  }
}

object DynamicSubscription {

  /** Use this when your activate() code requires cleanup on deactivation.
    * Specify that cleanup code inside the resulting Subscription.
    *
    * Marked as "unsafe" because you must not kill() the subscription
    * created by `activate`, it must be managed by this DynamicSubscription
    * only.
    *
    * @param activate Note: Must not kill resulting subscription! Must not throw either
    *                 – see [[DynamicSubscription]] for what happens if it does.
    */
  def unsafe(
    dynamicOwner: DynamicOwner,
    activate: Owner => Subscription,
    prepend: Boolean = false
  ): DynamicSubscription = {
    unsafeUnregistered(dynamicOwner, activate, prepend).register()
  }

  /** Same as [[unsafe]], but doesn't add the subscription to its owner –
    * you'll need to call `register()` on the result. Do not call any methods
    * on the subscription until you call `register()`. Use this if you need a
    * reference to the subscription before `activate` is called.
    */
  private[ownership] def unsafeUnregistered(
    dynamicOwner: DynamicOwner,
    activate: Owner => Subscription,
    prepend: Boolean = false
  ): DynamicSubscription = {
    new DynamicSubscription(dynamicOwner, (owner: Owner) => Some(activate(owner)), prepend)
  }

  /** Use this when your activate() code does not require a cleanup on deactivation.
    *
    * @param activate Note: Must not throw – see [[DynamicSubscription]] for what
    *                 happens if it does.
    */
  def subscribeCallback(
    dynamicOwner: DynamicOwner,
    activate: Owner => Unit,
    prepend: Boolean = false
  ): DynamicSubscription = {
    new DynamicSubscription(
      dynamicOwner = dynamicOwner,
      activate = (owner: Owner) => {
        activate(owner)
        None
      },
      prepend = prepend
    ).register()
  }

  @inline def subscribeObserver[A](
    dynamicOwner: DynamicOwner,
    observable: Observable[A],
    observer: Observer[A]
  ): DynamicSubscription = {
    subscribeSink(dynamicOwner, observable, observer)
  }

  def subscribeSink[A](
    dynamicOwner: DynamicOwner,
    observable: Observable[A],
    sink: Sink[A]
  ): DynamicSubscription = {
    DynamicSubscription.unsafe(dynamicOwner, owner => observable.addObserver(sink.toObserver)(owner))
  }

  def subscribeFn[A](
    dynamicOwner: DynamicOwner,
    observable: Observable[A],
    onNext: A => Unit
  ): DynamicSubscription = {
    DynamicSubscription.unsafe(dynamicOwner, owner => observable.foreach(onNext)(owner))
  }

  def subscribeBus[A](
    dynamicOwner: DynamicOwner,
    eventStream: EventStream[A],
    writeBus: WriteBus[A]
  ): DynamicSubscription = {
    DynamicSubscription.unsafe(
      dynamicOwner = dynamicOwner,
      activate = owner => writeBus.addSource(eventStream)(owner)
    )
  }
}
