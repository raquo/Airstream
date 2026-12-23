package com.raquo.airstream.ownership

import com.raquo.airstream.core.{AirstreamError, Named, Transaction}
import com.raquo.airstream.ownership.DynamicOwner.ActivationState
import com.raquo.airstream.util.{FeatureFlags, JsResilientIterator}
import com.raquo.ew.JsArray

import scala.annotation.nowarn

// #Warning[Fragile] See JsResilientIterator scaladoc, be careful with edits, test thoroughly.

/** DynamicOwner manages [[DynamicSubscription]]-s similarly to how Owner manages `Subscription`s,
  * except `DynamicSubscription` can be activated and deactivated repeatedly.
  *
  * If activating or deactivating a subscription throws an error, that error is sent to
  * [[AirstreamError.sendUnhandledError]], and does not affect the other subscriptions.
  *
  * Redundant [[activate]] and [[deactivate]] calls, e.g. activating an owner that is
  * already active, do nothing except report error to [[AirstreamError.sendUnhandledError]],
  * because the owner ends up in the desired state anyway. Conflicting calls throw:
  * subscriptions can't activate the owner while it's deactivating, or deactivate it while
  * it's activating.
  *
  * @param onAccessAfterKilled
  *          Called if you attempt to use any Owner created by this DynamicOwner
  *          after that Owner was killed.
  *          It's intended to log and/or throw for reporting / debugging purposes.
  */
class DynamicOwner(onAccessAfterKilled: () => Unit)
extends Named {

  /** Note: This is enforced to be a sorted set outside of the type system. #performance
    * Note: This should remain private, we don't want to expose the ability to kill individual
    *       subscriptions to code that didn't create those subscriptions.
    *       We rely on that in TransferableSubscription for example.
    */
  private val subscriptions: JsResilientIterator[DynamicSubscription] = new JsResilientIterator

  /** Legacy variable used for pre-V18 deferred removals logic (behind feature flag) */
  private var isSafeToRemoveSubscription = true

  /** Legacy variable used for pre-V18 deferred removals logic (behind feature flag) */
  private val pendingSubscriptionRemovals: JsArray[DynamicSubscription] = JsArray()

  private var _activationState: ActivationState = ActivationState.Inactive

  /** Whether this owner is active, inactive, or in the process of switching between
    * those two. See [[DynamicOwner.ActivationState]] for when exactly it changes.
    */
  def activationState: ActivationState = _activationState

  /** The non-dynamic owner that subscriptions are currently activated with.
    *
    * Note: this is also defined while this owner is activating or deactivating. Use
    * [[activationState]] if you need to tell those apart from being fully active.
    */
  @inline def maybeCurrentOwner: Option[Owner] = activationState.maybeOwner

  @inline def hasSubscriptions: Boolean = numSubscriptions != 0

  /** Exposing this for testing mostly. Outside world should not need to know anything about this owner's subscriptions. */
  @inline def numSubscriptions: Int = subscriptions.length

  /** Activate all subscriptions.
    *
    * If this owner is already active or activating, do nothing,
    * just report error to [[AirstreamError.sendUnhandledError]].
    *
    * Throws if this owner is currently deactivating, i.e. if called from inside one of
    * its subscriptions' cleanup.
    */
  def activate(): Unit = {
    activationState match {
      case ActivationState.Inactive =>
        activateNow()
      case ActivationState.Active(_) =>
        AirstreamError.sendUnhandledError(
          new Exception(s"Can not activate $this: it is already active")
        )
      case ActivationState.Activating(_) =>
        AirstreamError.sendUnhandledError(
          new Exception(s"Can not activate $this: it is already activating")
        )
      case ActivationState.Deactivating(_) =>
        throw new Exception(s"Can not activate $this: it is currently deactivating")
    }
  }

  /** Deactivate all subscriptions.
    *
    * If this owner is already inactive or deactivating, do nothing,
    * just report error to [[AirstreamError.sendUnhandledError]].
    *
    * Throws if this owner is currently activating, i.e. if called while [[activate]] is
    * running, from inside one of its subscriptions' `activate` callback. This includes
    * observers of signals' initial values, but not of events emitted on start.
    */
  def deactivate(): Unit = {
    activationState match {
      case ActivationState.Active(currentOwner) =>
        deactivateNow(currentOwner)
      case ActivationState.Inactive =>
        AirstreamError.sendUnhandledError(
          new Exception(s"Can not deactivate $this: it is not active")
        )
      case ActivationState.Deactivating(_) =>
        AirstreamError.sendUnhandledError(
          new Exception(s"Can not deactivate $this: it is already deactivating")
        )
      case ActivationState.Activating(_) =>
        throw new Exception(s"Can not deactivate $this: it is currently activating")
    }
  }

  private def activateNow(): Unit = {
    Transaction.onStart.shared {
      val newOwner = new OneTimeOwner(onAccessAfterKilled)
      _activationState = ActivationState.Activating(newOwner)
      try {
        if (FeatureFlags.V18_IMMEDIATE_DYNSUB_REMOVAL_FIX_145: @nowarn("msg=deprecated")) {
          // Note: this does NOT iterate over any subscriptions that are added during the iteration.
          // Such new subs are activated in `addSubscription` below (since `_activationState` is already set above).
          subscriptions.forEachExisting { sub =>
            sub.onActivate(newOwner)
          }
        } else {
          // Pre-V18 behaviour: Defer all removals until after the activation pass.
          // With deferral, removals don't shift the list during iteration (the iterator's cursor never adjusts).
          // See `removeSubscription`.
          isSafeToRemoveSubscription = false

          subscriptions.forEachExisting { sub =>
            sub.onActivate(newOwner)
          }

          removePendingSubscriptionsNow()
          isSafeToRemoveSubscription = true
        }
      } finally {
        // Must be done inside of the `shared` block, because events that are emitted on
        // start are sent at the end of that block, and their observers are allowed to
        // deactivate this owner.
        _activationState = ActivationState.Active(newOwner)
      }
    }
  }

  private def deactivateNow(currentOwner: Owner): Unit = {
    // println(s"    - deactivating $this (numSubs=${subscriptions.length})")
    Transaction.onStart.shared {
      _activationState = ActivationState.Deactivating(currentOwner)
      try {
        // println(s"> deactivate $this")

        // We need to first deactivate all dynamic subscriptions.
        // If we killed the current owner's subscriptions first instead,
        // dynamic subscriptions would not have been notified about this,
        // and would carry dead subscriptions inside of them.

        if (FeatureFlags.V18_IMMEDIATE_DYNSUB_REMOVAL_FIX_145: @nowarn("msg=deprecated")) {
          subscriptions.forEachExisting(_.onDeactivate())

          // After DynamicSubscription-s were removed from the DynamicOwner,
          // we can now kill any other subscriptions that the user might
          // have added to the current non-dynamic Owner.
          currentOwner._killSubscriptions()

        } else {
          isSafeToRemoveSubscription = false

          subscriptions.forEachExisting(_.onDeactivate())

          removePendingSubscriptionsNow()

          currentOwner._killSubscriptions()

          removePendingSubscriptionsNow()

          isSafeToRemoveSubscription = true
        }

        // This must run inside the `shared` block, because it needs to happen
        // before the events emitted while deactivating (e.g. by cleanup
        // functions), which are sent at the end of the `shared` block.
        _activationState = ActivationState.Inactive
      } catch {
        case err: Throwable =>
          // We're not done deactivating, so let the caller try again.
          _activationState = ActivationState.Active(currentOwner)
          throw err
      }
    }
  }

  /** The subscription is activated immediately if this owner is active or activating.
    * Otherwise, it's activated the next time this owner is activated.
    *
    * @param prepend  - If true, dynamic owner will prepend subscription to the list instead of appending.
    *                   This affects activation and deactivation order of subscriptions.
    */
  private[ownership] def addSubscription(subscription: DynamicSubscription, prepend: Boolean): Unit = {
    if (prepend) {
      subscriptions.prepend(subscription)
    } else {
      subscriptions.append(subscription)
    }
    // Ordered by how common these are in Laminar #performance
    activationState match {
      case ActivationState.Inactive =>
        ()
      case ActivationState.Activating(currentOwner) =>
        subscription.onActivate(currentOwner)
      case ActivationState.Active(currentOwner) =>
        subscription.onActivate(currentOwner)
      case ActivationState.Deactivating(_) =>
        // There is no point in activating this subscription only to deactivate it right away.
        ()
    }
  }

  private[ownership] def removeSubscription(subscription: DynamicSubscription): Unit = {
    if (isSafeToRemoveSubscription) {
      removeSubscriptionNow(subscription)
    } else {
      // This branch only happens under legacy pre-V18 behaviour
      pendingSubscriptionRemovals.push(subscription)
    }
  }

  /** If the subscription was already removed, it's reported via [[AirstreamError.sendUnhandledError]]. */
  private def removeSubscriptionNow(subscription: DynamicSubscription): Unit = {
    // Note: If we're mid-activation, `JsResilientIterator.remove` adjusts its cursor so that removing
    // this sub neither skips a not-yet-activated sub, nor re-visits a shifted one.
    val removed = subscriptions.remove(subscription)
    if (removed) {
      if (maybeCurrentOwner.isDefined) {
        subscription.onDeactivate()
      }
    } else {
      AirstreamError.sendUnhandledError(
        new Exception("Can not remove DynamicSubscription from DynamicOwner: subscription not found. Did you already kill it?")
      )
    }
  }

  /** Legacy method used for pre-V18 deferred removals logic (behind feature flag) */
  private def removePendingSubscriptionsNow(): Unit = {
    // println("> removePendingSubscriptionsNow")
    // #TODO[Performance] Can we do a for-loop and then clear the whole array at once? Would that be 100% equivalent?
    while (pendingSubscriptionRemovals.length > 0) {
      val subscriptionToRemove = pendingSubscriptionRemovals.shift()
      removeSubscriptionNow(subscriptionToRemove)
    }
  }
}

object DynamicOwner {

  /** State of the [[DynamicOwner]] itself, as opposed to that of its subscriptions, which
    * are activated and deactivated one by one.
    *
    * Includes the non-dynamic owner that subscriptions are currently activated with, so
    * that we don't need to keep it in sync with the state.
    *
    * @param isActiveOrActivating Whether subscriptions added to the owner in this state
    *                             are activated immediately. Unlike `maybeOwner.isDefined`,
    *                             this is false while the owner is deactivating.
    */
  sealed abstract class ActivationState(
    val maybeOwner: Option[Owner],
    val isActiveOrActivating: Boolean
  )

  object ActivationState {

    /** Not activated yet, or done deactivating all subscriptions */
    case object Inactive
    extends ActivationState(maybeOwner = None, isActiveOrActivating = false)

    /** While we're activating subscriptions, one by one */
    final case class Activating(owner: Owner)
    extends ActivationState(maybeOwner = Some(owner), isActiveOrActivating = true)

    /** Done activating all subscriptions, and not deactivating them yet */
    final case class Active(owner: Owner)
    extends ActivationState(maybeOwner = Some(owner), isActiveOrActivating = true)

    /** While we're deactivating subscriptions, one by one */
    final case class Deactivating(owner: Owner)
    extends ActivationState(maybeOwner = Some(owner), isActiveOrActivating = false)
  }
}
