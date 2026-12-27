package com.raquo.airstream.ownership

import com.raquo.airstream.core.{EventStream, Transaction}
import com.raquo.airstream.ownership.TransferableSubscription.ActivationState
import com.raquo.airstream.state.Var

import scala.collection.mutable

class TransferableSubscriptionSpec extends OwnershipSpec {

  it("none -> p1.inactive -> p1.activate -> p1.deactivate -> none") {

    var activationCounter = 0
    var deactivationCounter = 0

    val parentOwner1 = makeDynamicOwner()

    // --

    val sub = new TransferableSubscription(() => activationCounter += 1, () => deactivationCounter += 1)

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)

    // --

    sub.setOwner(parentOwner1) // inactive

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)

    // --

    parentOwner1.activate()

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)

    activationCounter = 0

    // --

    parentOwner1.deactivate()

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)

    deactivationCounter = 0

    // --

    sub.clearOwner()

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)
  }

  it("none -> p1.active -> p1.deactivate -> p1.activate -> none") {

    var activationCounter = 0
    var deactivationCounter = 0

    val parentOwner1 = makeDynamicOwner()

    parentOwner1.activate()

    // --

    val sub = new TransferableSubscription(() => activationCounter += 1, () => deactivationCounter += 1)

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)

    // --

    sub.setOwner(parentOwner1)

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)

    activationCounter = 0

    // --

    parentOwner1.deactivate()

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)

    deactivationCounter = 0

    // --

    parentOwner1.activate()

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)

    activationCounter = 0

    // --

    sub.clearOwner()

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)

    deactivationCounter = 0
  }

  it("none -> p1.active -> p2.inactive -> p3.active -> p3.deactivate -> none") {

    var activationCounter = 0
    var deactivationCounter = 0

    val parentOwner1 = makeDynamicOwner()
    val parentOwner2 = makeDynamicOwner()
    val parentOwner3 = makeDynamicOwner()

    parentOwner1.activate()
    parentOwner3.activate()

    // --

    val sub = new TransferableSubscription(() => activationCounter += 1, () => deactivationCounter += 1)

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)

    // --

    sub.setOwner(parentOwner1)

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)

    activationCounter = 0

    // --

    sub.setOwner(parentOwner2)

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)

    deactivationCounter = 0

    // --

    sub.setOwner(parentOwner3)

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)

    activationCounter = 0

    // --

    parentOwner3.deactivate()

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)

    deactivationCounter = 0

    // --

    sub.clearOwner()

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)
  }

  it("none -> p1.active -> p2.active -> p2.deactivate -> p3.inactive -> none") {

    var activationCounter = 0
    var deactivationCounter = 0

    val parentOwner1 = makeDynamicOwner()
    val parentOwner2 = makeDynamicOwner()
    val parentOwner3 = makeDynamicOwner()

    parentOwner1.activate()
    parentOwner2.activate()

    // --

    val sub = new TransferableSubscription(() => activationCounter += 1, () => deactivationCounter += 1)

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)

    // --

    sub.setOwner(parentOwner1)

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)

    activationCounter = 0

    // --

    sub.setOwner(parentOwner2)

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)

    // --

    parentOwner2.deactivate()

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)

    deactivationCounter = 0

    // --

    sub.setOwner(parentOwner3)

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)

    // --

    sub.clearOwner()

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)
  }

  // -- Transfers made while the current owner is activating or deactivating --
  //  The owner reaches its subscriptions one by one, so its state can differ from theirs.

  it("transfer out of an activating owner, before it reaches this subscription, activates it") {

    var activationCounter = 0
    var deactivationCounter = 0

    val parentOwner1 = makeDynamicOwner()
    val parentOwner2 = makeDynamicOwner()

    parentOwner2.activate()

    val sub = new TransferableSubscription(() => activationCounter += 1, () => deactivationCounter += 1)

    var stateAtTransfer: Option[ActivationState] = None
    var ownerStateAtTransfer: Option[DynamicOwner.ActivationState] = None

    // Registered before `sub`, so it runs first when parentOwner1 activates
    DynamicSubscription.subscribeCallback(parentOwner1, _ => {
      stateAtTransfer = Some(sub.activationState)
      ownerStateAtTransfer = sub.currentOwnerActivationState
      sub.setOwner(parentOwner2)
    })

    sub.setOwner(parentOwner1) // inactive

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Inactive)

    // --

    parentOwner1.activate()

    assert(stateAtTransfer.contains(ActivationState.Inactive)) // not reached yet...
    assert(ownerStateAtTransfer.exists(_.isInstanceOf[DynamicOwner.ActivationState.Activating])) // ...but its owner is already activating

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Active)

    activationCounter = 0

    // --

    parentOwner2.deactivate()

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)
    assert(sub.activationState == ActivationState.Inactive)

    deactivationCounter = 0

    // --

    sub.clearOwner()

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Inactive)
  }

  it("transfer out of an activating owner, after it reached this subscription, is live") {

    var activationCounter = 0
    var deactivationCounter = 0

    val parentOwner1 = makeDynamicOwner()
    val parentOwner2 = makeDynamicOwner()

    parentOwner2.activate()

    val sub = new TransferableSubscription(() => activationCounter += 1, () => deactivationCounter += 1)

    var stateAtTransfer: Option[ActivationState] = None
    var ownerStateAtTransfer: Option[DynamicOwner.ActivationState] = None

    sub.setOwner(parentOwner1) // inactive

    // Registered after `sub`, so it runs after `sub` is activated
    DynamicSubscription.subscribeCallback(parentOwner1, _ => {
      stateAtTransfer = Some(sub.activationState)
      ownerStateAtTransfer = sub.currentOwnerActivationState
      sub.setOwner(parentOwner2)
    })

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Inactive)

    // --

    parentOwner1.activate()

    assert(stateAtTransfer.contains(ActivationState.Active))
    assert(ownerStateAtTransfer.exists(_.isInstanceOf[DynamicOwner.ActivationState.Activating]))

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Active)

    activationCounter = 0

    // --

    parentOwner1.deactivate()

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Active)

    // --

    parentOwner2.deactivate()

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)
    assert(sub.activationState == ActivationState.Inactive)

    deactivationCounter = 0
  }

  it("transfer out of a deactivating owner, after it deactivated this subscription, activates it") {

    var activationCounter = 0
    var deactivationCounter = 0

    val parentOwner1 = makeDynamicOwner()
    val parentOwner2 = makeDynamicOwner()

    parentOwner2.activate()

    val sub = new TransferableSubscription(() => activationCounter += 1, () => deactivationCounter += 1)

    var stateAtTransfer: Option[ActivationState] = None
    var ownerStateAtTransfer: Option[DynamicOwner.ActivationState] = None

    sub.setOwner(parentOwner1) // inactive

    // Registered after `sub`, so its cleanup runs after `sub` is deactivated
    DynamicSubscription.unsafe(parentOwner1,
      owner =>
        new Subscription(owner, cleanup = () => {
            stateAtTransfer = Some(sub.activationState)
            ownerStateAtTransfer = sub.currentOwnerActivationState
            sub.setOwner(parentOwner2)
          }))

    parentOwner1.activate()

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Active)

    activationCounter = 0

    // --

    parentOwner1.deactivate()

    assert(stateAtTransfer.contains(ActivationState.Inactive)) // already deactivated...
    assert(ownerStateAtTransfer.exists(_.isInstanceOf[DynamicOwner.ActivationState.Deactivating])) // ...but its owner is not done yet

    assert(activationCounter == 1)
    assert(deactivationCounter == 1)
    assert(sub.activationState == ActivationState.Active)

    activationCounter = 0
    deactivationCounter = 0

    // --

    parentOwner2.deactivate()

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)
    assert(sub.activationState == ActivationState.Inactive)

    deactivationCounter = 0

    // --

    sub.clearOwner()

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Inactive)
  }

  it("activationState inside of the callbacks") {
    val owner = makeDynamicOwner()
    var states: List[ActivationState] = Nil
    lazy val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => states = states :+ sub.activationState,
      deactivate = () => states = states :+ sub.activationState
    )
    assert(sub.activationState == ActivationState.Inactive)

    sub.setOwner(owner)
    assert(sub.activationState == ActivationState.Inactive)

    owner.activate()
    assert(sub.activationState == ActivationState.Active)

    owner.deactivate()
    assert(sub.activationState == ActivationState.Inactive)
    assert(states == List(ActivationState.Activating, ActivationState.Deactivating))
  }

  it("transfer out of a deactivating owner, before it reaches this subscription, is live") {

    var activationCounter = 0
    var deactivationCounter = 0

    val parentOwner1 = makeDynamicOwner()
    val parentOwner2 = makeDynamicOwner()

    parentOwner2.activate()

    val sub = new TransferableSubscription(() => activationCounter += 1, () => deactivationCounter += 1)

    var stateAtTransfer: Option[ActivationState] = None
    var ownerStateAtTransfer: Option[DynamicOwner.ActivationState] = None

    // Registered before `sub`, so its cleanup runs before `sub` is deactivated
    DynamicSubscription.unsafe(parentOwner1,
      owner =>
        new Subscription(owner, cleanup = () => {
            stateAtTransfer = Some(sub.activationState)
            ownerStateAtTransfer = sub.currentOwnerActivationState
            sub.setOwner(parentOwner2)
          }))

    sub.setOwner(parentOwner1) // inactive

    parentOwner1.activate()

    assert(activationCounter == 1)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Active)

    activationCounter = 0

    // --

    parentOwner1.deactivate()

    assert(stateAtTransfer.contains(ActivationState.Active))
    assert(ownerStateAtTransfer.exists(_.isInstanceOf[DynamicOwner.ActivationState.Deactivating]))

    assert(activationCounter == 0)
    assert(deactivationCounter == 0)
    assert(sub.activationState == ActivationState.Active)

    // --

    parentOwner2.deactivate()

    assert(activationCounter == 0)
    assert(deactivationCounter == 1)
    assert(sub.activationState == ActivationState.Inactive)

    deactivationCounter = 0
  }

  // -- Changing the owner from inside this subscription's own deactivate() --
  //  E.g. in Laminar, an element's unmount hook removes or moves that same element.
  //
  // This is mostly refused, see the scaladoc of `setOwner` for what is allowed.

  private val deactivatingMessage = "Unable to activate TransferableSubscription, or transfer it to an active owner, from inside its own deactivate() callback."

  private val ownerChangeInProgressMessage = "Unable to change owner of TransferableSubscription while another setOwner or clearOwner call is in progress."

  /** Logs activations and deactivations, and runs `onDeactivate` inside of the first
    * deactivation.
    */
  private class SelfChangingSub(onDeactivate: TransferableSubscription => Unit) extends EventLog {

    private var isFirstDeactivation = true

    val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => {
        log("activate")
        assert(sub.activationState == ActivationState.Activating)
      },
      deactivate = () => {
        log("deactivate")
        if (isFirstDeactivation) {
          isFirstDeactivation = false
          assert(sub.activationState == ActivationState.Deactivating)
          onDeactivate(sub)
          assert(sub.activationState == ActivationState.Deactivating)
        }
      }
    )

    def assertSub(state: ActivationState, hasOwner: Boolean): Unit = {
      assert(sub.activationState == state)
      assert(sub.hasOwner == hasOwner)
    }
  }

  /** Other subscriptions of the same owner, which should not be affected by what the
    * tested subscription does.
    */
  private class Siblings(owner: DynamicOwner) extends EventLog {

    def add(id: String): Unit = {
      DynamicSubscription.unsafe(owner, subOwner => {
        log(s"activate:$id")
        new Subscription(subOwner, cleanup = () => log(s"cleanup:$id"))
      })
    }
  }

  itInBothRemovalModes("clearOwner inside deactivate(), while the owner is deactivating") {
    val owner1 = makeDynamicOwner()
    val t = new SelfChangingSub(_.clearOwner())
    t.sub.setOwner(owner1)
    var numNextCleanups = 0
    DynamicSubscription.unsafe(owner1, new Subscription(_, cleanup = () => numNextCleanups += 1))

    owner1.activate()
    t.assertEvents("activate")

    owner1.deactivate()
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = false)
    assertInactive(owner1)
    assert(owner1.numSubscriptions == 1)
    assert(numNextCleanups == 1) // the owner's next subscription is deactivated too

    withClue("no longer owned:") {
      owner1.activate()
      t.assertEvents()
      t.assertSub(ActivationState.Inactive, hasOwner = false)
    }

    withClue("still usable:") {
      t.sub.setOwner(owner1)
      t.assertEvents("activate")
      t.assertSub(ActivationState.Active, hasOwner = true)
      owner1.deactivate()
      t.assertEvents("deactivate")
      t.assertSub(ActivationState.Inactive, hasOwner = true)
    }
  }

  itInBothRemovalModes("transfer to an inactive owner inside deactivate(), while the owner is deactivating") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    val t = new SelfChangingSub(_.setOwner(owner2))
    t.sub.setOwner(owner1)
    owner1.activate()
    t.assertEvents("activate")

    owner1.deactivate()
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = true)
    assertInactive(owner1)
    assert(owner1.numSubscriptions == 0)
    assert(owner2.numSubscriptions == 1)

    withClue("follows the new owner only:") {
      owner1.activate()
      t.assertEvents()
      owner2.activate()
      t.assertEvents("activate")
      t.assertSub(ActivationState.Active, hasOwner = true)
      owner1.deactivate()
      t.assertEvents()
      owner2.deactivate()
      t.assertEvents("deactivate")
      t.assertSub(ActivationState.Inactive, hasOwner = true)
    }
  }

  itInBothRemovalModes("transfer to an active owner inside deactivate(), while the owner is deactivating, is refused") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner2.activate()
    val t = new SelfChangingSub(sub => assertThrowsWithMessage(deactivatingMessage)(sub.setOwner(owner2)))
    t.sub.setOwner(owner1)
    owner1.activate()
    t.assertEvents("activate")

    withClue("remains with the original owner:") {
      owner1.deactivate()
      t.assertEvents("deactivate")
      t.assertSub(ActivationState.Inactive, hasOwner = true)
      assertInactive(owner1)
      assert(owner1.numSubscriptions == 1)
      assert(owner2.numSubscriptions == 0)

      owner1.activate()
      t.assertEvents("activate")
      t.assertSub(ActivationState.Active, hasOwner = true)
    }

    withClue("can be transferred later:") {
      t.sub.setOwner(owner2)
      t.assertEvents() // live transfer
      t.assertSub(ActivationState.Active, hasOwner = true)
      assert(owner1.numSubscriptions == 0)
      assert(owner2.numSubscriptions == 1)

      owner2.deactivate()
      t.assertEvents("deactivate")
      t.assertSub(ActivationState.Inactive, hasOwner = true)
    }
  }

  itInBothRemovalModes("transfer to an active owner inside deactivate() is refused - without catching the error") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner2.activate()
    val siblings = new Siblings(owner1)
    siblings.add("before")
    val t = new SelfChangingSub(_.setOwner(owner2))
    t.sub.setOwner(owner1)
    siblings.add("after")
    owner1.activate()
    t.assertEvents("activate")
    siblings.assertEvents("activate:before", "activate:after")

    owner1.deactivate()
    assertUnhandledErrors(deactivatingMessage)
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = true)
    siblings.assertEvents("cleanup:before", "cleanup:after")
    assertInactive(owner1)
    assert(owner1.numSubscriptions == 3)
    assert(owner2.numSubscriptions == 0)

    withClue("the original owner still works:") {
      owner1.activate()
      t.assertEvents("activate")
      t.assertSub(ActivationState.Active, hasOwner = true)
      siblings.assertEvents("activate:before", "activate:after")
      owner1.deactivate()
      t.assertEvents("deactivate")
      siblings.assertEvents("cleanup:before", "cleanup:after")
    }

    withClue("the same transfer works now:") {
      t.sub.setOwner(owner2)
      t.assertEvents("activate") // not a live transfer, since it was deactivated
      t.assertSub(ActivationState.Active, hasOwner = true)
      assert(owner1.numSubscriptions == 2)
      assert(owner2.numSubscriptions == 1)

      owner2.deactivate()
      t.assertEvents("deactivate")
      t.assertSub(ActivationState.Inactive, hasOwner = true)
    }
  }

  it("transfer to an active owner inside deactivate() is refused - when triggered by clearOwner") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner1.activate()
    owner2.activate()
    val t = new SelfChangingSub(sub => assertThrowsWithMessage(deactivatingMessage)(sub.setOwner(owner2)))
    t.sub.setOwner(owner1)
    t.assertEvents("activate")

    t.sub.clearOwner()
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = false)
    assert(owner1.numSubscriptions == 0)
    assert(owner2.numSubscriptions == 0)
  }

  it("transfer to an active owner inside deactivate() is refused - when triggered by transfer to an inactive owner") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    val owner3 = makeDynamicOwner()
    owner1.activate()
    owner2.activate()
    val t = new SelfChangingSub(sub => assertThrowsWithMessage(deactivatingMessage)(sub.setOwner(owner2)))
    t.sub.setOwner(owner1)
    t.assertEvents("activate")

    t.sub.setOwner(owner3)
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = true)
    assert(List(owner1, owner2, owner3).map(_.numSubscriptions) == List(0, 0, 1))

    owner3.activate()
    t.assertEvents("activate")
  }

  it("transfer to an active owner inside deactivate() is refused - after clearOwner in the same callback") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner2.activate()
    val t = new SelfChangingSub(sub => {
      sub.clearOwner()
      assertThrowsWithMessage(deactivatingMessage)(sub.setOwner(owner2))
    })
    t.sub.setOwner(owner1)
    owner1.activate()
    t.assertEvents("activate")

    owner1.deactivate()
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = false)
    assertInactive(owner1)
    assert(owner1.numSubscriptions == 0)
    assert(owner2.numSubscriptions == 0)
  }

  itInBothRemovalModes("transfer back to the same, still deactivating owner inside deactivate() - after clearOwner in the same callback") {
    val owner1 = makeDynamicOwner()
    val t = new SelfChangingSub(sub => {
      sub.clearOwner()
      sub.setOwner(owner1)
    })
    t.sub.setOwner(owner1)
    owner1.activate()
    t.assertEvents("activate")

    owner1.deactivate()
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = true)
    assertInactive(owner1)
    assert(owner1.numSubscriptions == 1)

    owner1.activate()
    t.assertEvents("activate")
    t.assertSub(ActivationState.Active, hasOwner = true)

    owner1.deactivate()
    t.assertEvents("deactivate")
    assertUnhandledErrors()
  }

  for (isActiveBefore <- List(true, false)) {
    itInBothRemovalModes(s"transfer to an owner that is deactivating leaves the subscription inactive [active before = $isActiveBefore]") {
      val owner1 = makeDynamicOwner()
      val owner2 = makeDynamicOwner()
      val t = new SelfChangingSub(_ => ())
      t.sub.setOwner(owner1)
      if (isActiveBefore) {
        owner1.activate()
        t.assertEvents("activate")
      }

      var isTransferred = false
      DynamicSubscription.unsafe(owner2, new Subscription(_, cleanup = () => {
        if (!isTransferred) {
          isTransferred = true
          t.sub.setOwner(owner2)
          // Not a live transfer, because owner2 won't activate it now
          t.assertEvents((if (isActiveBefore) List("deactivate") else Nil): _*)
          t.assertSub(ActivationState.Inactive, hasOwner = true)
        }
      }))
      owner2.activate()

      owner2.deactivate()
      assert(isTransferred)
      t.assertEvents()
      t.assertSub(ActivationState.Inactive, hasOwner = true)
      assert(owner1.numSubscriptions == 0)
      assert(owner2.numSubscriptions == 2)

      owner2.activate()
      t.assertEvents("activate")
      t.assertSub(ActivationState.Active, hasOwner = true)

      owner2.deactivate()
      t.assertEvents("deactivate")
      t.assertSub(ActivationState.Inactive, hasOwner = true)
      assertUnhandledErrors()
    }
  }

  itInBothRemovalModes("transfer to an inactive owner inside deactivate(), then activating that owner in the same callback, is refused") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    val siblings1 = new Siblings(owner1)
    val siblings2 = new Siblings(owner2)
    siblings1.add("before")
    siblings2.add("before")
    val t = new SelfChangingSub(sub => {
      sub.setOwner(owner2)
      siblings2.add("after")
      // This does not throw, because the error happens inside a callback of `owner2`'s
      // own subscription.
      owner2.activate()
    })
    t.sub.setOwner(owner1)
    siblings1.add("after")
    owner1.activate()
    t.assertEvents("activate")
    siblings1.assertEvents("activate:before", "activate:after")

    owner1.deactivate()
    assertUnhandledErrors(deactivatingMessage)
    t.assertEvents("deactivate")
    siblings1.assertEvents("cleanup:before", "cleanup:after")
    siblings2.assertEvents("activate:before", "activate:after")
    assertInactive(owner1)
    assertActive(owner2)
    assert(owner1.numSubscriptions == 2)
    assert(owner2.numSubscriptions == 3)

    // Ideally, it would be active, like its owner. But we refuse to activate a
    // subscription inside its own `deactivate()`, and nothing activates it after that.
    withClue("[known limitation] stays inactive under an active owner:") {
      t.assertSub(ActivationState.Inactive, hasOwner = true)
      assert(t.sub.currentOwnerActivationState.contains(owner2.activationState))
      t.sub.setOwner(owner2)
      t.assertEvents()
      t.assertSub(ActivationState.Inactive, hasOwner = true)
    }

    withClue("works again after its owner is re-activated:") {
      owner2.deactivate()
      t.assertEvents()
      siblings2.assertEvents("cleanup:before", "cleanup:after")
      owner2.activate()
      t.assertEvents("activate")
      t.assertSub(ActivationState.Active, hasOwner = true)
      owner2.deactivate()
      t.assertEvents("deactivate")
    }
  }

  it("transfer to an inactive owner inside deactivate(), then activating that owner - can be transferred to another owner later") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    val owner3 = makeDynamicOwner()
    owner3.activate()
    val t = new SelfChangingSub(sub => {
      sub.setOwner(owner2)
      owner2.activate()
    })
    t.sub.setOwner(owner1)
    owner1.activate()
    owner1.deactivate()
    assertUnhandledErrors(deactivatingMessage)
    t.assertEvents("activate", "deactivate")

    t.sub.setOwner(owner3)
    t.assertEvents("activate") // not a live transfer, even though both owners are active
    t.assertSub(ActivationState.Active, hasOwner = true)
    assert(List(owner1, owner2, owner3).map(_.numSubscriptions) == List(0, 0, 1))

    t.sub.setOwner(owner1)
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = true)
  }

  // Changing the owner inside `deactivate()` is refused if `deactivate()` was triggered by
  // `clearOwner()` or `setOwner()`. The outer call is not affected, and the subscription
  // remains usable, but the inner call fails.

  for {
    (innerLabel, innerCall) <- List[(String, (TransferableSubscription, DynamicOwner) => Unit)](
      ("clearOwner", (sub, _) => sub.clearOwner()),
      ("transfer to an inactive owner", (sub, inactiveOwner) => sub.setOwner(inactiveOwner))
    )
    isOuterClear <- List(true, false)
  } {
    val outerLabel = if (isOuterClear) "clearOwner" else "transfer to an inactive owner"

    it(s"$innerLabel inside deactivate() is refused - when triggered by $outerLabel") {
      val owner1 = makeDynamicOwner()
      val owner2 = makeDynamicOwner()
      val owner3 = makeDynamicOwner()
      owner1.activate()
      val t = new SelfChangingSub(sub => innerCall(sub, owner3))
      t.sub.setOwner(owner1)
      t.assertEvents("activate")

      if (isOuterClear) {
        t.sub.clearOwner()
      } else {
        t.sub.setOwner(owner2)
      }
      assertUnhandledErrors(ownerChangeInProgressMessage)
      t.assertEvents("deactivate")
      t.assertSub(ActivationState.Inactive, hasOwner = !isOuterClear)
      assert(List(owner1, owner2, owner3).map(_.numSubscriptions) == List(0, if (isOuterClear) 0 else 1, 0))

      withClue("still usable:") {
        t.sub.setOwner(owner1)
        t.assertEvents("activate")
        t.assertSub(ActivationState.Active, hasOwner = true)
        t.sub.clearOwner()
        t.assertEvents("deactivate")
        t.assertSub(ActivationState.Inactive, hasOwner = false)
        assert(List(owner1, owner2, owner3).map(_.numSubscriptions) == List(0, 0, 0))
      }
    }
  }

  it("conflicting transfer inside deactivate() is refused - when triggered by transfer to an inactive owner") {
    // The outer transfer wins. We must not end up registered with both owners.
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    val owner3 = makeDynamicOwner()
    owner1.activate()
    val t = new SelfChangingSub(sub => {
      // Every attempt is refused, i.e. we don't forget that the outer transfer is still
      // in progress
      assertThrowsWithMessage(ownerChangeInProgressMessage)(sub.setOwner(owner3))
      assertThrowsWithMessage(ownerChangeInProgressMessage)(sub.clearOwner())
      assertThrowsWithMessage(ownerChangeInProgressMessage)(sub.setOwner(owner3))
    })
    t.sub.setOwner(owner1)
    t.assertEvents("activate")

    t.sub.setOwner(owner2)
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = true)
    assert(List(owner1, owner2, owner3).map(_.numSubscriptions) == List(0, 1, 0))

    withClue("follows owner2 only:") {
      owner3.activate()
      t.assertEvents()
      owner2.activate()
      t.assertEvents("activate")
      owner3.deactivate()
      t.assertEvents()
      t.assertSub(ActivationState.Active, hasOwner = true)
      owner2.deactivate()
      t.assertEvents("deactivate")
      t.assertSub(ActivationState.Inactive, hasOwner = true)
    }
  }

  it("owner can be changed again after a kill was interrupted by unsafeRethrowErrorCallback") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner1.activate()
    owner2.activate()
    val t = new SelfChangingSub(_ => throw new Exception("deactivate failed"))
    t.sub.setOwner(owner1)
    assertRethrowsUnhandled("deactivate failed")(t.sub.clearOwner())
    t.assertEvents("activate", "deactivate")

    // The interrupted clearOwner() did not get to forget the old subscription, so we try
    // to kill it again. That's reported, but it's not refused with
    // `ownerChangeInProgressMessage`, i.e. we're not stuck.
    t.sub.setOwner(owner2)
    assertUnhandledErrors(notFoundMessage)
    t.assertEvents("activate")
    t.assertSub(ActivationState.Active, hasOwner = true)
    assert(List(owner1, owner2).map(_.numSubscriptions) == List(0, 1))
  }

  for (isOuterClear <- List(true, false)) {
    val outerLabel = if (isOuterClear) "clearOwner" else "transfer to an inactive owner"

    it(s"setting the same active owner inside deactivate() is refused - when triggered by $outerLabel") {
      val owner1 = makeDynamicOwner()
      val owner2 = makeDynamicOwner()
      owner1.activate()
      val t = new SelfChangingSub(sub => {
        assertThrowsWithMessage(ownerChangeInProgressMessage)(sub.setOwner(owner1))
      })
      t.sub.setOwner(owner1)
      t.assertEvents("activate")

      if (isOuterClear) {
        t.sub.clearOwner()
      } else {
        t.sub.setOwner(owner2)
      }
      t.assertEvents("deactivate")
      t.assertSub(ActivationState.Inactive, hasOwner = !isOuterClear)
      assert(List(owner1, owner2).map(_.numSubscriptions) == List(0, if (isOuterClear) 0 else 1))
    }
  }

  it("setting the same owner inside deactivate() does nothing") {
    val owner1 = makeDynamicOwner()
    val t = new SelfChangingSub(_.setOwner(owner1))
    t.sub.setOwner(owner1)
    owner1.activate()
    t.assertEvents("activate")

    owner1.deactivate()
    t.assertEvents("deactivate")
    t.assertSub(ActivationState.Inactive, hasOwner = true)
    assert(owner1.numSubscriptions == 1)

    owner1.activate()
    t.assertEvents("activate")
    t.assertSub(ActivationState.Active, hasOwner = true)
  }

  // -- Changing the owner inside `activate()` --

  /** Logs activations and deactivations, and runs `onActivate` inside of the first
    * activation.
    */
  private class ChangingOnActivateSub(onActivate: TransferableSubscription => Unit) extends EventLog {

    private var isFirstActivation = true

    val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => {
        log("activate")
        if (isFirstActivation) {
          isFirstActivation = false
          onActivate(sub)
          log("changed") // i.e. it did not throw
        }
      },
      deactivate = () => log("deactivate")
    )

    def assertSub(state: ActivationState, hasOwner: Boolean): Unit = {
      assert(sub.activationState == state)
      assert(sub.hasOwner == hasOwner)
    }
  }

  /** Owners that a subscription can be moved to inside `activate()`. The subscription is
    * initially added to `original`.
    */
  private class Owners {
    val original: DynamicOwner = makeDynamicOwner()
    val active: DynamicOwner = makeDynamicOwner()
    val inactive: DynamicOwner = makeDynamicOwner()
    active.activate()

    val all: List[DynamicOwner] = List(original, active, inactive)
  }

  /** @param canRunWhileActivating Whether this can be done while the original owner is
    *                              activating. It can't be deactivated at that time.
    * @param getOwner              Expected owner after this change
    */
  private case class OwnerChange(
    label: String,
    change: (TransferableSubscription, Owners) => Unit,
    getOwner: Owners => Option[DynamicOwner],
    canRunWhileActivating: Boolean = true
  )

  private val ownerChanges: List[OwnerChange] = List(
    OwnerChange(
      "clearOwner",
      (sub, _) => sub.clearOwner(),
      _ => None
    ),
    OwnerChange(
      "transfer to an inactive owner",
      (sub, o) => sub.setOwner(o.inactive),
      o => Some(o.inactive)
    ),
    OwnerChange(
      "transfer to an active owner",
      (sub, o) => sub.setOwner(o.active),
      o => Some(o.active)
    ),
    OwnerChange(
      "clearOwner, then transfer to an active owner",
      (sub, o) => {
        sub.clearOwner()
        sub.setOwner(o.active)
      },
      o => Some(o.active)
    ),
    OwnerChange(
      "clearOwner, then transfer to the original owner",
      (sub, o) => {
        sub.clearOwner()
        sub.setOwner(o.original)
      },
      o => Some(o.original)
    ),
    OwnerChange(
      "transfer to an active owner and back",
      (sub, o) => {
        sub.setOwner(o.active)
        sub.setOwner(o.original)
      },
      o => Some(o.original)
    ),
    OwnerChange(
      "transfer to an active owner, then clearOwner",
      (sub, o) => {
        sub.setOwner(o.active)
        sub.clearOwner()
      },
      _ => None
    ),
    OwnerChange(
      "transfer to an active owner, then deactivate that owner",
      (sub, o) => {
        sub.setOwner(o.active)
        o.active.deactivate()
      },
      o => Some(o.active)
    ),
    OwnerChange(
      "transfer to an active owner, then restart that owner",
      (sub, o) => {
        sub.setOwner(o.active)
        o.active.deactivate()
        o.active.activate()
      },
      o => Some(o.active)
    ),
    OwnerChange(
      "transfer to an inactive owner, then activate that owner",
      (sub, o) => {
        sub.setOwner(o.inactive)
        o.inactive.activate()
      },
      o => Some(o.inactive)
    ),
    OwnerChange(
      "deactivate the original owner",
      (_, o) => o.original.deactivate(),
      o => Some(o.original),
      canRunWhileActivating = false
    ),
    OwnerChange(
      "restart the original owner",
      (_, o) => {
        o.original.deactivate()
        o.original.activate()
      },
      o => Some(o.original),
      canRunWhileActivating = false
    )
  )

  for {
    c <- ownerChanges
    isTriggeredByOwner <- List(true, false)
    if c.canRunWhileActivating || !isTriggeredByOwner
  } {
    val trigger = if (isTriggeredByOwner) "the owner's activation" else "setOwner"

    itInBothRemovalModes(s"${c.label}, inside activate() - when triggered by $trigger") {
      val owners = new Owners
      val t = new ChangingOnActivateSub(sub => {
        c.change(sub, owners)
        assert(sub.activationState == ActivationState.Activating)
      })

      if (isTriggeredByOwner) {
        t.sub.setOwner(owners.original)
        owners.original.activate()
      } else {
        owners.original.activate()
        t.sub.setOwner(owners.original)
      }

      val maybeOwner = c.getOwner(owners)
      val isActive = maybeOwner.exists(_.activationState.isActiveOrActivating)

      def assertOwner(maybeOwner: Option[DynamicOwner]): Unit = {
        assert(t.sub.currentOwnerActivationState == maybeOwner.map(_.activationState))
        assert(owners.all.map(_.numSubscriptions) == owners.all.map(o => if (maybeOwner.contains(o)) 1 else 0))
      }

      // It's activated only once, and is deactivated only if it has no active owner by the
      // time that `activate()` is done
      t.assertEvents((List("activate", "changed") ++ (if (isActive) Nil else List("deactivate"))): _*)
      t.assertSub(if (isActive) ActivationState.Active else ActivationState.Inactive, hasOwner = maybeOwner.nonEmpty)
      assertOwner(maybeOwner)

      withClue("other owners have no effect:") {
        owners.all.filterNot(maybeOwner.contains).foreach { o =>
          if (o.activationState.isActiveOrActivating) o.deactivate() else o.activate()
          if (o.activationState.isActiveOrActivating) o.deactivate() else o.activate()
        }
        t.assertEvents()
      }

      withClue("its owner is in charge:") {
        maybeOwner.foreach { o =>
          if (isActive) {
            o.deactivate()
            t.assertEvents("deactivate")
          }
          t.assertSub(ActivationState.Inactive, hasOwner = true)
          o.activate()
          t.assertEvents("activate")
          t.assertSub(ActivationState.Active, hasOwner = true)
          t.sub.clearOwner()
          t.assertEvents("deactivate")
        }
        t.assertSub(ActivationState.Inactive, hasOwner = false)
        assertOwner(None)
      }

      withClue("still usable:") {
        t.sub.setOwner(owners.inactive)
        if (!owners.inactive.activationState.isActiveOrActivating) {
          t.assertEvents()
          owners.inactive.activate()
        }
        t.assertEvents("activate")
        t.assertSub(ActivationState.Active, hasOwner = true)
        assertOwner(Some(owners.inactive))
      }
    }
  }

  for (isTriggeredByOwner <- List(true, false)) {
    val trigger = if (isTriggeredByOwner) "the owner's activation" else "setOwner"

    it(s"the owner is available inside activate() - when triggered by $trigger") {
      val owner = makeDynamicOwner()
      var ownerStates: List[Option[DynamicOwner.ActivationState]] = Nil
      lazy val sub: TransferableSubscription = new TransferableSubscription(
        activate = () => {
          assert(sub.hasOwner)
          ownerStates = ownerStates :+ sub.currentOwnerActivationState
        },
        deactivate = () => ()
      )
      if (isTriggeredByOwner) {
        sub.setOwner(owner)
        owner.activate()
        val currentOwner = owner.maybeCurrentOwner.get
        assert(ownerStates == List(Some(DynamicOwner.ActivationState.Activating(currentOwner))))
      } else {
        owner.activate()
        sub.setOwner(owner)
        assert(ownerStates == List(Some(owner.activationState)))
      }
    }
  }

  it("transfer to an active owner inside activate(), which then throws, leaves it inactive under that owner") {
    // Same as when `activate()` throws without changing the owner.
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner1.activate()
    owner2.activate()
    val t = new ChangingOnActivateSub(sub => {
      sub.setOwner(owner2)
      throw new Exception("activate failed")
    })

    t.sub.setOwner(owner1)
    assertUnhandledErrors("activate failed")
    t.assertEvents("activate")
    t.assertSub(ActivationState.Inactive, hasOwner = true)
    assert(List(owner1, owner2).map(_.numSubscriptions) == List(0, 1))

    withClue("not deactivated, because it's not active:") {
      owner2.deactivate()
      t.assertEvents()
    }

    withClue("activated next time:") {
      owner2.activate()
      t.assertEvents("activate")
      t.assertSub(ActivationState.Active, hasOwner = true)
      owner2.deactivate()
      t.assertEvents("deactivate")
    }
  }

  it("clearOwner inside activate(), and deactivate() that throws - when triggered by setOwner") {
    val owner1 = makeDynamicOwner()
    owner1.activate()
    var shouldThrow = true
    lazy val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => if (shouldThrow) sub.clearOwner(),
      deactivate = () => if (shouldThrow) throw new Exception("deactivate failed")
    )

    sub.setOwner(owner1)
    assertUnhandledErrors("deactivate failed")
    assert(sub.activationState == ActivationState.Inactive)
    assert(!sub.hasOwner)
    assert(owner1.numSubscriptions == 0)

    shouldThrow = false
    sub.setOwner(owner1)
    assert(sub.activationState == ActivationState.Active)
    assert(owner1.numSubscriptions == 1)
  }

  itInBothRemovalModes("clearOwner inside activate(), then deactivate the original owner inside the resulting deactivate()") {
    // The original owner still has our inner subscription at that time, so deactivating
    // that owner runs its cleanup while `deactivate()` is already running.
    val owner = makeDynamicOwner()
    owner.activate()
    var isFirst = true
    var events: List[String] = Nil
    lazy val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => {
        events = events :+ "activate"
        if (isFirst) sub.clearOwner()
      },
      deactivate = () => {
        events = events :+ "deactivate"
        if (isFirst) {
          isFirst = false
          owner.deactivate()
          assert(sub.activationState == ActivationState.Deactivating)
        }
      }
    )

    sub.setOwner(owner)
    assert(events == List("activate", "deactivate"))
    assert(sub.activationState == ActivationState.Inactive)
    assert(!sub.hasOwner)
    assertInactive(owner)
    assert(owner.numSubscriptions == 0)

    owner.activate()
    sub.setOwner(owner)
    assert(events == List("activate", "deactivate", "activate"))
    assert(sub.activationState == ActivationState.Active)
  }

  it("clearOwner inside activate(), then transfer to an inactive owner inside the resulting deactivate()") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner1.activate()
    var isFirst = true
    var events: List[String] = Nil
    lazy val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => {
        events = events :+ "activate"
        if (isFirst) sub.clearOwner()
      },
      deactivate = () => {
        events = events :+ "deactivate"
        if (isFirst) sub.setOwner(owner2)
        isFirst = false
      }
    )

    sub.setOwner(owner1)
    assert(events == List("activate", "deactivate"))
    assert(sub.activationState == ActivationState.Inactive)
    assert(List(owner1, owner2).map(_.numSubscriptions) == List(0, 1))

    owner2.activate()
    assert(events == List("activate", "deactivate", "activate"))
    assert(sub.activationState == ActivationState.Active)
  }

  for {
    isTriggeredByOwner <- List(true, false)
    isOldOwnerDeactivated <- List(true, false)
    if !(isTriggeredByOwner && isOldOwnerDeactivated) // can't deactivate it while it's activating
  } {
    val trigger = if (isTriggeredByOwner) "the owner's activation" else "setOwner"

    itInBothRemovalModes(s"transfer to an owner that is deactivating, inside activate() - when triggered by $trigger [old owner deactivated first = $isOldOwnerDeactivated]") {
      // owner2 counts as inactive, because it won't activate this subscription, and it
      // won't deactivate it either.
      val owner1 = makeDynamicOwner()
      val owner2 = makeDynamicOwner()
      val t = new ChangingOnActivateSub(sub => {
        if (isOldOwnerDeactivated) owner1.deactivate()
        sub.setOwner(owner2)
      })
      var isDone = false
      DynamicSubscription.unsafe(owner2, new Subscription(_, cleanup = () => {
        if (!isDone) {
          isDone = true
          if (isTriggeredByOwner) {
            t.sub.setOwner(owner1)
            owner1.activate()
          } else {
            owner1.activate()
            t.sub.setOwner(owner1)
          }
          assertDeactivating(owner2)
          t.assertEvents("activate", "changed", "deactivate")
          t.assertSub(ActivationState.Inactive, hasOwner = true)
        }
      }))
      owner2.activate()

      owner2.deactivate()
      assert(isDone)
      t.assertEvents()
      t.assertSub(ActivationState.Inactive, hasOwner = true)
      assert(List(owner1, owner2).map(_.numSubscriptions) == List(0, 2))

      withClue("follows owner2 only:") {
        if (isOldOwnerDeactivated) owner1.activate() else owner1.deactivate()
        t.assertEvents()
        owner2.activate()
        t.assertEvents("activate")
        t.assertSub(ActivationState.Active, hasOwner = true)
        owner2.deactivate()
        t.assertEvents("deactivate")
        t.assertSub(ActivationState.Inactive, hasOwner = true)
      }
    }
  }

  // We refuse to activate a subscription inside its own `deactivate()`. It's the same when
  // `deactivate()` is called right after `activate()`, because `activate()` has deactivated
  // the owner.
  // #Note: The subscription ends up inactive under an active owner. We accept this
  //  limitation, because we don't support re-activation inside `deactivate()`.
  itInBothRemovalModes("[known limitation] activate() deactivates the owner, and the resulting deactivate() activates it again") {
    val owner = makeDynamicOwner()
    owner.activate()
    var isFirst = true
    val log = new EventLog {}
    val sub = new TransferableSubscription(
      activate = () => {
        log.log("activate")
        if (isFirst) owner.deactivate()
      },
      deactivate = () => {
        log.log("deactivate")
        if (isFirst) {
          isFirst = false
          owner.activate()
        }
      }
    )

    sub.setOwner(owner)
    assertUnhandledErrors(deactivatingMessage)
    log.assertEvents("activate", "deactivate")
    assertActive(owner)
    assert(sub.activationState == ActivationState.Inactive)

    withClue("works again after its owner is re-activated:") {
      owner.deactivate()
      log.assertEvents()
      owner.activate()
      log.assertEvents("activate")
      assert(sub.activationState == ActivationState.Active)
    }
  }

  it("events emitted on start by activate(), and by the resulting deactivate(), are sent after both") {
    val owner = makeDynamicOwner()
    owner.activate()
    val streamOwner = new ManualOwner
    val log = new EventLog {}

    def emitOnStart(event: String): Unit = {
      EventStream.fromValue(event).foreach(log.log)(streamOwner)
    }

    lazy val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => {
        emitOnStart("event from activate")
        sub.clearOwner()
        log.log("activate done")
      },
      deactivate = () => {
        emitOnStart("event from deactivate")
        log.log("deactivate done")
      }
    )

    sub.setOwner(owner)
    log.assertEvents(
      "activate done",
      "deactivate done",
      "event from activate",
      "event from deactivate"
    )
    assert(sub.activationState == ActivationState.Inactive)
    assert(!sub.hasOwner)
  }

  // Another subscription moves this one to an inactive owner, and then activates that
  // owner, while the original owner is still activating or deactivating.
  for {
    isImmediate <- List(true, false)
    isActivating <- List(true, false)
  } {
    val when = if (isActivating) "activating" else "deactivating"

    it(s"active subscription moved to an inactive owner, which is then activated, while the old owner is $when [immediate removal = $isImmediate]") {
      withImmediateRemoval(isImmediate) {
        val owner1 = makeDynamicOwner()
        val owner2 = makeDynamicOwner()
        val t = new SelfChangingSub(_ => ())

        def move(): Unit = {
          t.assertEvents("activate")
          t.sub.setOwner(owner2)
          owner2.activate()
          if (isImmediate) {
            t.assertEvents("deactivate", "activate")
          } else {
            // Legacy flag: the previous subscription is only killed when owner1 is done,
            // or gets to it. By then we have an active owner again, so `deactivate()` is
            // never called, and `activate()` must not be called again either.
            t.assertEvents()
          }
          t.assertSub(ActivationState.Active, hasOwner = true)
        }

        if (isActivating) {
          t.sub.setOwner(owner1)
          DynamicSubscription.subscribeCallback(owner1, _ => move())
          owner1.activate()
        } else {
          DynamicSubscription.unsafe(owner1, new Subscription(_, cleanup = () => move()))
          t.sub.setOwner(owner1)
          owner1.activate()
          owner1.deactivate()
        }
        t.assertEvents()
        t.assertSub(ActivationState.Active, hasOwner = true)
        assert(List(owner1, owner2).map(_.numSubscriptions) == List(1, 1))

        owner2.deactivate()
        t.assertEvents("deactivate")
        t.assertSub(ActivationState.Inactive, hasOwner = true)
      }
    }
  }

  for (isTriggeredByOwner <- List(true, false)) {
    val trigger = if (isTriggeredByOwner) "the owner's activation" else "setOwner"

    itInBothRemovalModes(s"clearOwner in an observer of a signal's initial value - when triggered by $trigger") {
      // Unlike events emitted on start, initial values are sent while `activate()` is
      // still running
      val owner1 = makeDynamicOwner()
      val nodeOwner = makeDynamicOwner()
      val isAllowed = Var(false)
      val log = mutable.Buffer[String]()
      lazy val sub: TransferableSubscription = new TransferableSubscription(
        activate = () => nodeOwner.activate(),
        deactivate = () => nodeOwner.deactivate()
      )
      DynamicSubscription.subscribeFn[Boolean](
        nodeOwner,
        isAllowed.signal,
        isAllowed => {
          log += s"allowed:$isAllowed"
          if (!isAllowed) sub.clearOwner()
        }
      )
      DynamicSubscription.unsafe(
        nodeOwner,
        owner => {
          log += "mount"
          new Subscription(owner, () => log += "unmount")
        }
      )

      if (isTriggeredByOwner) {
        sub.setOwner(owner1)
        owner1.activate()
      } else {
        owner1.activate()
        sub.setOwner(owner1)
      }
      assert(log.toList == List("allowed:false", "mount", "unmount"))
      assertInactive(nodeOwner)
      assert(!sub.hasOwner)
      assert(owner1.numSubscriptions == 0)
      log.clear()

      isAllowed.set(true)
      assert(log.toList == Nil)
      sub.setOwner(owner1)
      assert(log.toList == List("allowed:true", "mount"))
      assertActive(nodeOwner)
    }
  }

  // -- Changing the owner in an observer of an event emitted on start --
  //
  // The observer is added in `activate()` or `deactivate()`, but it only runs after
  // `setOwner()` or `clearOwner()` is done, so it can change the owner again.

  /** Logs activations and deactivations. The first activation or deactivation (depending
    * on `changeOnActivate`) starts `stream`, then calls `emit`, and `change` is called by
    * the observer of that stream.
    */
  private class ChangingOnStartEventSub(
    changeOnActivate: Boolean,
    change: TransferableSubscription => Unit,
    stream: EventStream[Any] = EventStream.fromValue(()),
    emit: () => Unit = () => ()
  ) extends EventLog {

    private var isFirst = true

    private val streamOwner = new ManualOwner

    val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => {
        log("activate")
        if (changeOnActivate) startStream()
      },
      deactivate = () => {
        log("deactivate")
        if (!changeOnActivate) startStream()
      }
    )

    private def startStream(): Unit = {
      if (isFirst) {
        isFirst = false
        stream.foreach { _ =>
          log("change")
          change(sub)
          log("changed") // i.e. it did not throw
        }(streamOwner)
        emit()
      }
    }

    def assertSub(state: ActivationState, hasOwner: Boolean): Unit = {
      assert(sub.activationState == state)
      assert(sub.hasOwner == hasOwner)
    }
  }

  for (isInTransaction <- List(false, true)) {
    val suffix = if (isInTransaction) ", inside a transaction" else ""

    def run(code: => Unit): Unit = {
      if (isInTransaction) Transaction(_ => code) else code
    }

    it(s"clearOwner in an on-start observer - when triggered by setOwner$suffix") {
      val owner1 = makeDynamicOwner()
      owner1.activate()
      val t = new ChangingOnStartEventSub(changeOnActivate = true, _.clearOwner())

      run(t.sub.setOwner(owner1))
      t.assertEvents("activate", "change", "deactivate", "changed")
      t.assertSub(ActivationState.Inactive, hasOwner = false)
      assert(owner1.numSubscriptions == 0)

      withClue("still usable:") {
        t.sub.setOwner(owner1)
        t.assertEvents("activate")
        t.assertSub(ActivationState.Active, hasOwner = true)
      }
    }

    it(s"transfer to another active owner in an on-start observer - when triggered by setOwner$suffix") {
      val owner1 = makeDynamicOwner()
      val owner2 = makeDynamicOwner()
      owner1.activate()
      owner2.activate()
      val t = new ChangingOnStartEventSub(changeOnActivate = true, _.setOwner(owner2))

      run(t.sub.setOwner(owner1))
      t.assertEvents("activate", "change", "changed") // live transfer
      t.assertSub(ActivationState.Active, hasOwner = true)
      assert(List(owner1, owner2).map(_.numSubscriptions) == List(0, 1))

      withClue("follows owner2 only:") {
        owner1.deactivate()
        t.assertEvents()
        owner2.deactivate()
        t.assertEvents("deactivate")
        t.assertSub(ActivationState.Inactive, hasOwner = true)
      }
    }

    it(s"transfer to an inactive owner in an on-start observer - when triggered by setOwner$suffix") {
      val owner1 = makeDynamicOwner()
      val owner2 = makeDynamicOwner()
      owner1.activate()
      val t = new ChangingOnStartEventSub(changeOnActivate = true, _.setOwner(owner2))

      run(t.sub.setOwner(owner1))
      t.assertEvents("activate", "change", "deactivate", "changed")
      t.assertSub(ActivationState.Inactive, hasOwner = true)
      assert(List(owner1, owner2).map(_.numSubscriptions) == List(0, 1))

      withClue("follows owner2 only:") {
        owner1.deactivate()
        t.assertEvents()
        owner2.activate()
        t.assertEvents("activate")
        t.assertSub(ActivationState.Active, hasOwner = true)
      }
    }

    for (isOuterClear <- List(true, false)) {
      val outerLabel = if (isOuterClear) "clearOwner" else "transfer to an inactive owner"

      it(s"transfer to an active owner in an on-start observer - when triggered by $outerLabel$suffix") {
        val owner1 = makeDynamicOwner()
        val owner2 = makeDynamicOwner()
        val owner3 = makeDynamicOwner()
        owner1.activate()
        owner2.activate()
        val t = new ChangingOnStartEventSub(changeOnActivate = false, _.setOwner(owner2))
        t.sub.setOwner(owner1)
        t.assertEvents("activate")

        run(if (isOuterClear) t.sub.clearOwner() else t.sub.setOwner(owner3))
        t.assertEvents("deactivate", "change", "activate", "changed")
        t.assertSub(ActivationState.Active, hasOwner = true)
        assert(List(owner1, owner2, owner3).map(_.numSubscriptions) == List(0, 1, 0))

        withClue("follows owner2 only:") {
          owner1.deactivate()
          owner3.activate()
          t.assertEvents()
          owner2.deactivate()
          t.assertEvents("deactivate")
          t.assertSub(ActivationState.Inactive, hasOwner = true)
        }
      }
    }
  }

  private def testClearOwnerInObserverOf(label: String)(makeSub: => ChangingOnStartEventSub): Unit = {
    it(s"clearOwner in an observer of $label - when triggered by setOwner") {
      val owner = makeDynamicOwner()
      owner.activate()
      val t = makeSub

      t.sub.setOwner(owner)
      t.assertEvents("activate", "change", "deactivate", "changed")
      t.assertSub(ActivationState.Inactive, hasOwner = false)
      assert(owner.numSubscriptions == 0)
    }
  }

  testClearOwnerInObserverOf("signal.toStream") {
    new ChangingOnStartEventSub(changeOnActivate = true, _.clearOwner(), stream = Var(1).signal.toStream)
  }

  testClearOwnerInObserverOf("restarted signal.updates") {
    val number = Var(1)
    new ChangingOnStartEventSub(changeOnActivate = true, _.clearOwner(), stream = makeUpdatesThatMissed(number, 5))
  }

  testClearOwnerInObserverOf("a Var updated in activate()") {
    val number = Var(1)
    new ChangingOnStartEventSub(
      changeOnActivate = true,
      _.clearOwner(),
      stream = number.signal.updates,
      emit = () => number.set(2)
    )
  }

  /** Stream of updates that will emit `value` when it's restarted */
  private def makeUpdatesThatMissed(number: Var[Int], value: Int): EventStream[Int] = {
    val owner = new ManualOwner
    val updates = number.signal.updates
    number.signal.foreach(_ => ())(owner)
    updates.foreach(_ => ())(owner).kill()
    number.set(value)
    updates
  }

  it("several owner changes in on-start observers are made one by one") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    val owner3 = makeDynamicOwner()
    val owners = List(owner1, owner2, owner3)
    owners.foreach(_.activate())
    val streamOwner = new ManualOwner
    val t = new ChangingOnStartEventSub(
      changeOnActivate = true,
      sub => {
        sub.clearOwner()
        // Events emitted by an on-start observer are also sent in order.
        EventStream.fromSeq(List(owner2, owner3)).foreach { owner =>
          sub.setOwner(owner)
          assert(owners.filter(_.hasSubscriptions) == List(owner))
        }(streamOwner)
      }
    )

    t.sub.setOwner(owner1)
    t.assertEvents("activate", "change", "deactivate", "changed", "activate") // then, live transfer
    t.assertSub(ActivationState.Active, hasOwner = true)
    assert(owners.map(_.numSubscriptions) == List(0, 0, 1))
  }

  itInBothRemovalModes("transfer refused inside deactivate() works in an observer of an event emitted before that") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner1.activate()
    owner2.activate()
    val streamOwner = new ManualOwner

    val log = new EventLog {}
    lazy val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => log.log("activate"),
      deactivate = () => {
        log.log("deactivate")
        EventStream.fromValue(()).foreach { _ =>
          log.log("transfer")
          sub.setOwner(owner2)
        }(streamOwner)
        sub.setOwner(owner2)
        fail("Unreachable: setOwner did not throw")
      }
    )
    sub.setOwner(owner1)
    log.assertEvents("activate")

    sub.clearOwner()
    assertUnhandledErrors(deactivatingMessage)
    log.assertEvents("deactivate", "transfer", "activate")
    assert(sub.activationState == ActivationState.Active)
    assert(List(owner1, owner2).map(_.numSubscriptions) == List(0, 1))
  }

  it("setOwner that runs both deactivate() and activate() sends their events when it's done, catching up first") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner1.activate()
    val streamOwner = new ManualOwner
    val number = Var(1)
    val updates = makeUpdatesThatMissed(number, 5)

    val log = new EventLog {}
    val sub = new TransferableSubscription(
      activate = () => {
        log.log("activate")
        if (owner2.hasSubscriptions) { // i.e. not on the first activation
          updates.foreach(n => log.log(s"number:$n"))(streamOwner)
        }
      },
      deactivate = () => {
        log.log("deactivate")
        number.set(10)
        owner2.activate() // the owner that we're transferring to
      }
    )
    sub.setOwner(owner1)
    log.assertEvents("activate")

    sub.setOwner(owner2)
    // Same as in any other `shared` block. If the events of `deactivate()` were sent
    // before `activate()`, `updates` would have missed 5.
    log.assertEvents("deactivate", "activate", "number:5", "number:10")
    assert(sub.activationState == ActivationState.Active)
    assert(List(owner1, owner2).map(_.numSubscriptions) == List(0, 1))
  }

  // -- Nested owners --
  //  This is the main use case for TransferableSubscription: a node has its own
  //  DynamicOwner, which is activated and deactivated by the node's pilot subscription,
  //  which is in turn owned by the node's parent. In Laminar, `owner` holds the
  //  element's subscriptions, and `unmountHook` is an `onUnmountCallback`.

  /** @param unmountHook runs inside the first deactivation only */
  private class NestedNode(unmountHook: NestedNode => Unit) extends EventLog {

    private var isFirstUnmount = true

    val owner: DynamicOwner = makeDynamicOwner()

    val pilot: TransferableSubscription = new TransferableSubscription(
      activate = () => owner.activate(),
      deactivate = () => owner.deactivate()
    )

    private def addSub(id: String)(onCleanup: => Unit): DynamicSubscription = {
      DynamicSubscription.unsafe(owner, subOwner => {
        log(s"mount:$id")
        new Subscription(subOwner, cleanup = () => {
          log(s"unmount:$id")
          onCleanup
        })
      })
    }

    addSub("first")(())

    val hookSub: DynamicSubscription = addSub("hook") {
      if (isFirstUnmount) {
        isFirstUnmount = false
        unmountHook(this)
      }
    }

    addSub("last")(())

    def assertMounted(): Unit = {
      assertEvents("mount:first", "mount:hook", "mount:last")
      assertState(isMounted = true)
    }

    /** All subscriptions were deactivated, exactly once. */
    def assertUnmounted(): Unit = {
      assertEvents("unmount:first", "unmount:hook", "unmount:last")
      assertState(isMounted = false)
    }

    def assertState(isMounted: Boolean): Unit = {
      assert(pilot.activationState == (if (isMounted) ActivationState.Active else ActivationState.Inactive))
      assertActiveOrInactive(owner, isActive = isMounted)
    }
  }

  private def makeParent(isActive: Boolean): DynamicOwner = {
    val parent = makeDynamicOwner()
    if (isActive) {
      parent.activate()
    }
    parent
  }

  it("nested node: moving between active parents does not run its unmount hook") {
    val parent1 = makeParent(isActive = true)
    val parent2 = makeParent(isActive = true)
    val node = new NestedNode(_ => fail("Unexpected unmount"))
    node.pilot.setOwner(parent1)
    node.assertMounted()

    node.pilot.setOwner(parent2)
    node.assertEvents()
    node.assertState(isMounted = true)

    parent1.deactivate()
    node.assertEvents()
    node.assertState(isMounted = true)
  }

  itInBothRemovalModes("nested node: moving to another active parent in an on-start observer, while it's being mounted") {
    val parent1 = makeParent(isActive = true)
    val parent2 = makeParent(isActive = true)
    val node = new NestedNode(_ => ())
    DynamicSubscription.subscribeFn[Unit](
      node.owner,
      EventStream.fromValue(()),
      _ => node.pilot.setOwner(parent2)
    )

    node.pilot.setOwner(parent1)
    node.assertMounted()
    assert(List(parent1, parent2).map(_.numSubscriptions) == List(0, 1))

    parent1.deactivate()
    node.assertEvents()
    node.assertState(isMounted = true)

    parent2.deactivate()
    node.assertUnmounted()
  }

  for {
    (label, isMountedAfter, change) <- List[(String, Boolean, (NestedNode, DynamicOwner) => Unit)](
      ("moves its parent node to another active owner", true, (node, active) => node.pilot.setOwner(active)),
      ("moves its parent node to an inactive owner", false, (node, _) => node.pilot.setOwner(makeParent(isActive = false))),
      ("removes its parent node", false, (node, _) => node.pilot.clearOwner())
    )
    isTriggeredByOwner <- List(true, false)
  } {
    val trigger = if (isTriggeredByOwner) "the root's activation" else "setOwner"

    itInBothRemovalModes(s"nested node: child $label from its own mount hook - when triggered by $trigger") {
      val root1 = makeParent(isActive = !isTriggeredByOwner)
      val root2 = makeParent(isActive = true)
      val parentNode = new NestedNode(_ => ())
      val child = new NestedNode(_ => ())
      DynamicSubscription.subscribeCallback(child.owner, _ => {
        change(parentNode, root2)
        // Nothing is unmounted while we're still mounting
        assert(parentNode.pilot.activationState == ActivationState.Activating)
        assert(child.pilot.activationState == ActivationState.Activating)
      })
      child.pilot.setOwner(parentNode.owner)
      parentNode.pilot.setOwner(root1)
      if (isTriggeredByOwner) root1.activate()

      val nodes = List(parentNode, child)
      if (isMountedAfter) {
        nodes.foreach(_.assertMounted())
        root1.deactivate()
        nodes.foreach(_.assertEvents())
        root2.deactivate()
        nodes.foreach(_.assertUnmounted())
      } else {
        nodes.foreach { node =>
          node.assertEvents(
            "mount:first", "mount:hook", "mount:last",
            "unmount:first", "unmount:hook", "unmount:last"
          )
          node.assertState(isMounted = false)
        }
      }
      assert(root1.numSubscriptions == 0)
      assert(root2.numSubscriptions == (if (isMountedAfter) 1 else 0))
    }
  }

  // All the ways to unmount a node from its active parent
  for {
    (label, isParentDeactivated, unmount) <- List[(String, Boolean, (NestedNode, DynamicOwner) => Unit)](
      ("its parent is deactivated", true, (_, parent) => parent.deactivate()),
      ("it's removed from its parent", false, (node, _) => node.pilot.clearOwner()),
      ("it's moved to an inactive parent", false, (node, _) => node.pilot.setOwner(makeParent(isActive = false)))
    )
  } {
    for (isCaught <- List(true, false)) {
      itInBothRemovalModes(s"nested node: moving to an active parent from its own unmount hook is refused, when $label [caught = $isCaught]") {
        val parent1 = makeParent(isActive = true)
        val parent2 = makeParent(isActive = true)
        var numHookCalls = 0
        val node = new NestedNode(node => {
          numHookCalls += 1
          assert(node.pilot.activationState == ActivationState.Deactivating)
          if (isCaught) {
            assertThrowsWithMessage(deactivatingMessage)(node.pilot.setOwner(parent2))
            assert(node.pilot.activationState == ActivationState.Deactivating)
          } else {
            node.pilot.setOwner(parent2)
            fail("Unreachable: setOwner did not throw")
          }
        })
        val siblingBefore = new NestedNode(_ => ())
        val siblingAfter = new NestedNode(_ => ())
        val siblings = List(siblingBefore, siblingAfter)
        siblingBefore.pilot.setOwner(parent1)
        node.pilot.setOwner(parent1)
        siblingAfter.pilot.setOwner(parent1)
        node.assertMounted()
        siblings.foreach(_.assertMounted())

        unmount(node, parent1)
        if (!isCaught) {
          assertUnhandledErrors(deactivatingMessage)
        }
        node.assertUnmounted()
        assert(numHookCalls == 1)
        assertActiveOrInactive(parent1, isActive = !isParentDeactivated)
        assert(parent2.numSubscriptions == 0)

        if (isParentDeactivated) {
          withClue("the original parent and its other nodes still work:") {
            siblings.foreach(_.assertUnmounted())
            parent1.activate()
            node.assertMounted()
            siblings.foreach(_.assertMounted())
            parent1.deactivate()
            node.assertUnmounted()
            siblings.foreach(_.assertUnmounted())
          }
        } else {
          siblings.foreach { sibling =>
            sibling.assertEvents()
            sibling.assertState(isMounted = true)
          }
        }

        withClue("the same move works after unmounting:") {
          node.pilot.setOwner(parent2)
          node.assertMounted()
          assert(parent1.numSubscriptions == 2)
          assert(parent2.numSubscriptions == 1)

          parent2.deactivate()
          node.assertUnmounted()
        }
      }
    }
  }

  it("nested node: removing itself from its own unmount hook, when its parent is deactivated") {
    val parent = makeParent(isActive = true)
    val node = new NestedNode(_.pilot.clearOwner())
    val sibling = new NestedNode(_ => ())
    node.pilot.setOwner(parent)
    sibling.pilot.setOwner(parent)
    node.assertMounted()
    sibling.assertMounted()

    parent.deactivate()
    node.assertUnmounted()
    sibling.assertUnmounted()
    assert(!node.pilot.hasOwner)
    assertInactive(parent)
    assert(parent.numSubscriptions == 1)

    parent.activate()
    node.assertEvents()
    sibling.assertMounted()

    node.pilot.setOwner(parent)
    node.assertMounted()
  }

  it("nested node: moving to an inactive parent from its own unmount hook, when its parent is deactivated") {
    val parent1 = makeParent(isActive = true)
    val parent2 = makeParent(isActive = false)
    val node = new NestedNode(_.pilot.setOwner(parent2))
    node.pilot.setOwner(parent1)
    node.assertMounted()

    parent1.deactivate()
    node.assertUnmounted()
    assertInactive(parent1)
    assert(parent1.numSubscriptions == 0)
    assert(parent2.numSubscriptions == 1)

    parent1.activate()
    node.assertEvents()

    parent2.activate()
    node.assertMounted()
  }

  it("nested node: moving to an inactive parent, and activating that parent, from its own unmount hook, is refused") {
    val parent1 = makeParent(isActive = true)
    val parent2 = makeParent(isActive = false)
    val siblingBefore = new NestedNode(_ => ())
    val siblingAfter = new NestedNode(_ => ())
    val node = new NestedNode(node => {
      siblingBefore.pilot.setOwner(parent2)
      node.pilot.setOwner(parent2)
      siblingAfter.pilot.setOwner(parent2)
      parent2.activate()
    })
    node.pilot.setOwner(parent1)
    node.assertMounted()

    parent1.deactivate()
    assertUnhandledErrors(deactivatingMessage)
    // Ideally, `node` would be mounted, like its parent. But we refuse to activate a
    // subscription inside its own `deactivate()`, and nothing activates it after that.
    withClue("[known limitation] ") {
      node.assertUnmounted()
    }
    siblingBefore.assertMounted()
    siblingAfter.assertMounted()
    assertInactive(parent1)
    assertActive(parent2)
    assert(parent1.numSubscriptions == 0)
    assert(parent2.numSubscriptions == 3)

    parent2.deactivate()
    node.assertEvents()
    siblingBefore.assertUnmounted()
    siblingAfter.assertUnmounted()

    parent2.activate()
    node.assertMounted()
    siblingBefore.assertMounted()
    siblingAfter.assertMounted()
  }

  it("nested node: moving its parent node to an active owner from the child's unmount hook is refused") {
    val root1 = makeParent(isActive = true)
    val root2 = makeParent(isActive = true)
    val parentNode = new NestedNode(_ => ())
    val child = new NestedNode(_ => {
      assert(parentNode.pilot.activationState == ActivationState.Deactivating)
      assertThrowsWithMessage(deactivatingMessage)(parentNode.pilot.setOwner(root2))
    })
    child.pilot.setOwner(parentNode.owner)
    parentNode.pilot.setOwner(root1)
    parentNode.assertMounted()
    child.assertMounted()

    root1.deactivate()
    parentNode.assertUnmounted()
    child.assertUnmounted()
    assert(root1.numSubscriptions == 1)
    assert(root2.numSubscriptions == 0)

    withClue("the same move works after unmounting:") {
      parentNode.pilot.setOwner(root2)
      parentNode.assertMounted()
      child.assertMounted()
      root2.deactivate()
      parentNode.assertUnmounted()
      child.assertUnmounted()
    }
  }

  it("nested node: moving to another active node from its own unmount hook is refused, when its parent node is unmounted") {
    // Same as this Laminar element, inside of a static div:
    // `span(onUnmountCallback(el => otherMountedDiv.amend(el)))`
    val root = makeParent(isActive = true)
    val parentNode = new NestedNode(_ => ())
    val otherNode = new NestedNode(_ => ())
    val child = new NestedNode(_.pilot.setOwner(otherNode.owner))
    val childSibling = new NestedNode(_ => ())
    child.pilot.setOwner(parentNode.owner)
    childSibling.pilot.setOwner(parentNode.owner)
    parentNode.pilot.setOwner(root)
    otherNode.pilot.setOwner(root)
    List(parentNode, otherNode, child, childSibling).foreach(_.assertMounted())

    parentNode.pilot.clearOwner()
    // Reported once, and not once per level of nesting
    assertUnhandledErrors(deactivatingMessage)
    List(parentNode, child, childSibling).foreach(_.assertUnmounted())
    otherNode.assertEvents()
    otherNode.assertState(isMounted = true)
    assert(otherNode.owner.numSubscriptions == 3)

    withClue("can be mounted again:") {
      parentNode.pilot.setOwner(root)
      List(parentNode, child, childSibling).foreach(_.assertMounted())
    }
  }

  it("nested node: one-time unmount hook kills its own subscription") {
    val parent = makeParent(isActive = true)
    val node = new NestedNode(_.hookSub.kill())
    node.pilot.setOwner(parent)
    node.assertMounted()

    parent.deactivate()
    node.assertUnmounted()
    assert(node.owner.numSubscriptions == 2)

    parent.activate()
    node.assertEvents("mount:first", "mount:last")
    node.assertState(isMounted = true)

    parent.deactivate()
    node.assertEvents("unmount:first", "unmount:last")
    node.assertState(isMounted = false)
  }

  // -- Owner changes made from inside this subscription's own activate() / deactivate() --
  //  E.g. in Laminar, an element's mount / unmount hook moves or removes that same element.

  /** Logs activations and deactivations, and runs `onActivate` / `onDeactivate` inside them,
    * once each.
    */
  private class OneTimeSelfChangingSub(
    var onActivate: TransferableSubscription => Unit = _ => (),
    var onDeactivate: TransferableSubscription => Unit = _ => ()
  ) {

    var events: List[String] = Nil

    val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => {
        events = events :+ "activate"
        val cb = onActivate
        onActivate = _ => ()
        cb(sub)
      },
      deactivate = () => {
        events = events :+ "deactivate"
        val cb = onDeactivate
        onDeactivate = _ => ()
        cb(sub)
      }
    )

    def isActive: Boolean = sub.activationState == ActivationState.Active

    def assertEvents(expected: String*): Unit = {
      assert(events == expected.toList)
      events = Nil
    }
  }

  it("transfer to an active owner from inside activate(), while the old owner is activating, is live") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner2.activate()

    val t = new OneTimeSelfChangingSub(onActivate = _.setOwner(owner2))
    t.sub.setOwner(owner1) // inactive

    withClue("transfer:") {
      owner1.activate()
      t.assertEvents("activate")
      assert(t.isActive)
      assert(owner1.numSubscriptions == 0)
      assert(owner2.numSubscriptions == 1)
    }

    withClue("old owner has no effect:") {
      owner1.deactivate()
      t.assertEvents()
      assert(t.isActive)
    }

    withClue("new owner is in charge:") {
      owner2.deactivate()
      t.assertEvents("deactivate")
      assert(!t.isActive)
    }
  }

  it("transfer to an active owner from inside activate(), while being added to an active owner, is live") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner1.activate()
    owner2.activate()

    val t = new OneTimeSelfChangingSub(onActivate = _.setOwner(owner2))

    withClue("transfer:") {
      t.sub.setOwner(owner1)
      t.assertEvents("activate")
      assert(t.isActive)
      assert(owner1.numSubscriptions == 0)
      assert(owner2.numSubscriptions == 1)
    }

    withClue("old owner has no effect:") {
      owner1.deactivate()
      t.assertEvents()
      assert(t.isActive)
    }

    withClue("new owner is in charge:") {
      owner2.deactivate()
      t.assertEvents("deactivate")
      assert(!t.isActive)
    }
  }

  it("clearOwner from inside activate(), while the owner is activating, deactivates") {
    val owner1 = makeDynamicOwner()

    val t = new OneTimeSelfChangingSub(onActivate = _.clearOwner())
    t.sub.setOwner(owner1) // inactive

    owner1.activate()
    t.assertEvents("activate", "deactivate")
    assert(!t.isActive)
    assert(!t.sub.hasOwner)
    assert(owner1.numSubscriptions == 0)
  }

  it("clearOwner from inside activate(), while being added to an active owner, deactivates") {
    val owner1 = makeDynamicOwner()
    owner1.activate()

    val t = new OneTimeSelfChangingSub(onActivate = _.clearOwner())

    t.sub.setOwner(owner1)
    t.assertEvents("activate", "deactivate")
    assert(!t.isActive)
    assert(!t.sub.hasOwner)
    assert(owner1.numSubscriptions == 0)
  }

  it("clearOwner from inside deactivate(), while the owner is deactivating, does not fail") {
    val owner1 = makeDynamicOwner()
    owner1.activate()

    val t = new OneTimeSelfChangingSub(onDeactivate = _.clearOwner())
    t.sub.setOwner(owner1)
    t.assertEvents("activate")

    withClue("clear:") {
      owner1.deactivate()
      t.assertEvents("deactivate")
      assert(!t.isActive)
      assert(!t.sub.hasOwner)
      assert(owner1.activationState == DynamicOwner.ActivationState.Inactive)
      assert(owner1.numSubscriptions == 0)
    }

    withClue("still usable:") {
      owner1.activate()
      t.assertEvents()
      t.sub.setOwner(owner1)
      t.assertEvents("activate")
    }
  }

  it("clearOwner from inside deactivate(), while its owner is being cleared, is refused") {
    val owner1 = makeDynamicOwner()
    owner1.activate()

    val t = new OneTimeSelfChangingSub(onDeactivate = _.clearOwner())
    t.sub.setOwner(owner1)
    t.assertEvents("activate")

    withClue("clear:") {
      t.sub.clearOwner() // The outer call works as usual
      assertUnhandledErrors(ownerChangeInProgressMessage)
      t.assertEvents("deactivate")
      assert(!t.isActive)
      assert(!t.sub.hasOwner)
      assert(owner1.numSubscriptions == 0)
    }

    withClue("still usable:") {
      t.sub.setOwner(owner1)
      t.assertEvents("activate")
    }
  }

  it("clearOwner, then transfer to an active owner, from inside activate(), is live") {
    val owner1 = makeDynamicOwner()
    val owner2 = makeDynamicOwner()
    owner1.activate()
    owner2.activate()

    val t = new OneTimeSelfChangingSub(onActivate = sub => {
      sub.clearOwner()
      sub.setOwner(owner2)
    })

    withClue("transfer:") {
      t.sub.setOwner(owner1)
      t.assertEvents("activate")
      assert(t.isActive)
      assert(owner1.numSubscriptions == 0)
      assert(owner2.numSubscriptions == 1)
    }

    withClue("new owner is in charge:") {
      owner2.deactivate()
      t.assertEvents("deactivate")
      assert(!t.isActive)
    }
  }
}
