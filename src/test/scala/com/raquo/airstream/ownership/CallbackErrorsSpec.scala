package com.raquo.airstream.ownership

import com.raquo.airstream.core.EventStream
import com.raquo.airstream.fixtures.{TestableOneTimeOwner, TestableOwner}
import com.raquo.airstream.ownership.TransferableSubscription.ActivationState

/** What happens when user-provided `activate` / `cleanup` / `deactivate` callbacks throw.
  *
  * In short: the error is reported as unhandled exactly once, nothing else is affected,
  * and everything remains usable.
  */
class CallbackErrorsSpec extends OwnershipSpec {

  private val ids = List("1", "2", "3")

  /** Activations and cleanups log themselves, and then throw if configured to do so. */
  private class Fixture extends EventLog {

    val dynOwner = makeDynamicOwner()

    var throwingActivations: Set[String] = Set()

    var throwingCleanups: Set[String] = Set()

    def onActivate(id: String): Unit = {
      log(s"activate:$id")
      if (throwingActivations.contains(id)) {
        throw new Exception(s"activate:$id failed")
      }
    }

    def onCleanup(id: String): Unit = {
      log(s"cleanup:$id")
      if (throwingCleanups.contains(id)) {
        throw new Exception(s"cleanup:$id failed")
      }
    }

    def addSub(id: String, toOwner: DynamicOwner = dynOwner): DynamicSubscription = {
      DynamicSubscription.unsafe(toOwner, owner => {
        onActivate(id)
        new Subscription(owner, cleanup = () => onCleanup(id))
      })
    }

    def makeTransferable(id: String): TransferableSubscription = {
      new TransferableSubscription(activate = () => onActivate(id), deactivate = () => onCleanup(id))
    }

    def assertOwner(isActive: Boolean, numSubscriptions: Int): Unit = {
      assertActiveOrInactive(dynOwner, isActive = isActive)
      assert(dynOwner.numSubscriptions == numSubscriptions)
    }
  }

  private def activations(ids: List[String]): List[String] = ids.map(id => s"activate:$id")

  private def cleanups(ids: List[String]): List[String] = ids.map(id => s"cleanup:$id")

  private def failures(events: List[String]): List[String] = events.map(event => s"$event failed")

  // -- DynamicOwner & DynamicSubscription --

  for (throwingIds <- List(List("1"), List("2"), List("3"), ids)) {
    val suffix = s"[throwing = ${throwingIds.mkString(",")} of 3]"

    itInBothRemovalModes(s"DynamicOwner.activate() activates all subscriptions if some of them throw $suffix") {
      val f = new Fixture
      ids.foreach(f.addSub(_))
      val okIds = ids.filterNot(throwingIds.contains)

      f.throwingActivations = throwingIds.toSet
      f.dynOwner.activate()
      assertUnhandledErrors(failures(activations(throwingIds)): _*)
      f.assertEvents(activations(ids): _*)
      f.assertOwner(isActive = true, numSubscriptions = 3)

      withClue("only the activated ones need a cleanup:") {
        f.dynOwner.deactivate()
        f.assertEvents(cleanups(okIds): _*)
        f.assertOwner(isActive = false, numSubscriptions = 3)
      }

      withClue("the failed ones are activated again next time:") {
        f.throwingActivations = Set()
        f.dynOwner.activate()
        f.assertEvents(activations(ids): _*)
        f.dynOwner.deactivate()
        f.assertEvents(cleanups(ids): _*)
        f.assertOwner(isActive = false, numSubscriptions = 3)
      }
    }

    itInBothRemovalModes(s"DynamicOwner.deactivate() deactivates all subscriptions if some of them throw $suffix") {
      val f = new Fixture
      ids.foreach(f.addSub(_))
      f.dynOwner.activate()
      f.assertEvents(activations(ids): _*)

      f.throwingCleanups = throwingIds.toSet
      f.dynOwner.deactivate()
      assertUnhandledErrors(failures(cleanups(throwingIds)): _*)
      f.assertEvents(cleanups(ids): _*)
      f.assertOwner(isActive = false, numSubscriptions = 3)

      withClue("everything still works:") {
        f.throwingCleanups = Set()
        f.dynOwner.activate()
        f.assertEvents(activations(ids): _*)
        f.dynOwner.deactivate()
        f.assertEvents(cleanups(ids): _*)
        f.assertOwner(isActive = false, numSubscriptions = 3)
      }
    }

    itInBothRemovalModes(s"Owner.killSubscriptions() kills all subscriptions if some of them throw $suffix") {
      val f = new Fixture
      val owner = new TestableOwner
      val subs = ids.map(id => new Subscription(owner, cleanup = () => f.onCleanup(id)))

      f.throwingCleanups = throwingIds.toSet
      owner.killSubscriptions()
      assertUnhandledErrors(failures(cleanups(throwingIds)): _*)
      f.assertEvents(cleanups(ids): _*)
      assert(subs.forall(_.isKilled))
      assert(owner._testSubscriptions == Nil)

      withClue("still usable, and does not run the same cleanups again:") {
        new Subscription(owner, cleanup = () => f.onCleanup("4"))
        owner.killSubscriptions()
        f.assertEvents("cleanup:4")
        assert(owner._testSubscriptions == Nil)
      }
    }
  }

  itInBothRemovalModes("OneTimeOwner is killed forever if a cleanup throws") {
    val f = new Fixture
    var numAccessesAfterKilled = 0
    val owner = new TestableOneTimeOwner(() => numAccessesAfterKilled += 1)
    ids.foreach(id => new Subscription(owner, cleanup = () => f.onCleanup(id)))

    f.throwingCleanups = Set("1")
    owner.killSubscriptions()
    assertUnhandledErrors("cleanup:1 failed")
    f.assertEvents(cleanups(ids): _*)
    assert(owner.isKilledForever)
    assert(numAccessesAfterKilled == 0)

    val sub = new Subscription(owner, cleanup = () => f.onCleanup("4"))
    assert(sub.isKilled)
    assert(numAccessesAfterKilled == 1)
    f.assertEvents("cleanup:4")
  }

  itInBothRemovalModes("DynamicOwner.deactivate() also kills plain subscriptions of the current owner if their cleanups throw") {
    val f = new Fixture
    f.addSub("1")
    f.dynOwner.activate()
    val currentOwner = f.dynOwner.maybeCurrentOwner.get
    List("plain1", "plain2").foreach(id => new Subscription(currentOwner, cleanup = () => f.onCleanup(id)))
    f.assertEvents("activate:1")

    f.throwingCleanups = Set("1", "plain1")
    f.dynOwner.deactivate()
    assertUnhandledErrors("cleanup:1 failed", "cleanup:plain1 failed")
    f.assertEvents("cleanup:1", "cleanup:plain1", "cleanup:plain2")
    f.assertOwner(isActive = false, numSubscriptions = 1)
  }

  itInBothRemovalModes("DynamicOwner.deactivate() completes if a cleanup kills another subscription twice") {
    val f = new Fixture
    lazy val sub1: DynamicSubscription = f.addSub("1")
    sub1.kill()
    DynamicSubscription.unsafe(f.dynOwner, new Subscription(_, cleanup = () => {
      f.onCleanup("2")
      sub1.kill()
    }))
    f.addSub("3")
    f.dynOwner.activate()
    f.assertEvents("activate:3")

    // Without immediate removal, this error happens later, but it's still reported once.
    f.dynOwner.deactivate()
    assertUnhandledErrors(notFoundMessage)
    f.assertEvents("cleanup:2", "cleanup:3")
    f.assertOwner(isActive = false, numSubscriptions = 2)

    withClue("killing subscriptions still works, i.e. removals are not stuck in deferred mode:") {
      f.dynOwner.activate()
      f.assertEvents("activate:3")
      val sub4 = f.addSub("4")
      sub4.kill()
      f.assertEvents("activate:4", "cleanup:4")
      f.assertOwner(isActive = true, numSubscriptions = 2)
    }
  }

  itInBothRemovalModes("activate() that kills its own subscription, and then throws") {
    val f = new Fixture
    lazy val sub1: DynamicSubscription = DynamicSubscription.unsafe(f.dynOwner, _ => {
      f.log("activate:1")
      sub1.kill()
      throw new Exception("activate:1 failed")
    })
    val _ = sub1
    f.addSub("2")

    f.dynOwner.activate()
    assertUnhandledErrors("activate:1 failed")
    f.assertEvents("activate:1", "activate:2")
    f.assertOwner(isActive = true, numSubscriptions = 1)

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:2")
    f.dynOwner.activate()
    f.assertEvents("activate:2")
  }

  it("OneTimeOwner.onAccessAfterKilled that throws inside activate() does not affect other subscriptions") {
    val f = new Fixture
    val deadOwner = new TestableOneTimeOwner(() => throw new Exception("Accessed after killed"))
    deadOwner.killSubscriptions()
    DynamicSubscription.unsafe(f.dynOwner, _ => new Subscription(deadOwner, cleanup = () => f.onCleanup("1")))
    f.addSub("2")

    f.dynOwner.activate()
    assertUnhandledErrors("Accessed after killed")
    f.assertEvents("cleanup:1", "activate:2")
    f.dynOwner.deactivate()
    f.assertEvents("cleanup:2")
  }

  it("creating a subscription on an active owner does not throw if activate() throws") {
    val f = new Fixture
    f.dynOwner.activate()
    f.throwingActivations = Set("1")

    val sub = f.addSub("1") // we get a reference to it, so that we can kill it
    assertUnhandledErrors("activate:1 failed")
    f.assertEvents("activate:1")
    f.assertOwner(isActive = true, numSubscriptions = 1)

    withClue("activated again with the owner:") {
      f.throwingActivations = Set()
      f.dynOwner.deactivate()
      f.assertEvents()
      f.dynOwner.activate()
      f.assertEvents("activate:1")
      f.dynOwner.deactivate()
      f.assertEvents("cleanup:1")
    }

    withClue("can be killed after failing:") {
      f.throwingActivations = Set("1")
      f.dynOwner.activate()
      assertUnhandledErrors("activate:1 failed")
      f.assertEvents("activate:1")
      sub.kill()
      f.assertEvents()
      f.assertOwner(isActive = true, numSubscriptions = 0)
    }
  }

  it("subscribeCallback whose callback throws") {
    val f = new Fixture
    f.throwingActivations = Set("1")
    val sub = DynamicSubscription.subscribeCallback(f.dynOwner, _ => f.onActivate("1"))
    f.addSub("2")

    f.dynOwner.activate()
    assertUnhandledErrors("activate:1 failed")
    f.assertEvents("activate:1", "activate:2")

    sub.kill()
    f.dynOwner.deactivate()
    f.assertEvents("cleanup:2")
    f.assertOwner(isActive = false, numSubscriptions = 1)
  }

  for (isKilled <- List(true, false)) {
    itInBothRemovalModes(s"subscriptions created by activate() before it throws are killed when the owner is deactivated [DynamicSubscription killed before that = $isKilled]") {
      val f = new Fixture
      var resources: List[Subscription] = Nil
      val sub = DynamicSubscription.unsafe(f.dynOwner, owner => {
        val id = s"resource${resources.size + 1}"
        resources = resources :+ new Subscription(owner, cleanup = () => f.onCleanup(id))
        throw new Exception(s"activate:$id failed")
      })
      f.addSub("2")
      f.dynOwner.activate()
      assertUnhandledErrors("activate:resource1 failed")
      f.assertEvents("activate:2")
      assert(!resources.head.isKilled)

      if (isKilled) {
        // We don't know about the resource, because activate() did not return it.
        // It belongs to the owner, so it's not leaked, but it has to wait for that
        // owner to be deactivated.
        sub.kill()
        f.assertEvents()
        assert(!resources.head.isKilled)
        f.assertOwner(isActive = true, numSubscriptions = 1)
      }

      f.dynOwner.deactivate()
      f.assertEvents("cleanup:2", "cleanup:resource1")
      assert(resources.map(_.isKilled) == List(true))

      withClue("next activation:") {
        f.dynOwner.activate()
        f.assertEvents("activate:2")
        if (isKilled) {
          assert(resources.size == 1)
          f.dynOwner.deactivate()
          f.assertEvents("cleanup:2")
        } else {
          assertUnhandledErrors("activate:resource2 failed")
          assert(resources.map(_.isKilled) == List(true, false))
          f.dynOwner.deactivate()
          // The first one is not cleaned up again
          f.assertEvents("cleanup:2", "cleanup:resource2")
          assert(resources.map(_.isKilled) == List(true, true))
        }
      }
    }
  }

  it("kill() does not throw if the cleanup throws") {
    val f = new Fixture
    val sub = f.addSub("1")
    f.addSub("2")
    f.dynOwner.activate()
    f.assertEvents("activate:1", "activate:2")

    f.throwingCleanups = Set("1")
    sub.kill()
    assertUnhandledErrors("cleanup:1 failed")
    f.assertEvents("cleanup:1")
    f.assertOwner(isActive = true, numSubscriptions = 1)

    withClue("it was killed, so killing it again is a real double kill:") {
      sub.kill()
      assertUnhandledErrors(notFoundMessage)
      f.assertEvents()
    }

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:2")
  }

  it("activate() that restarts its owner, and then throws, does not lose the new activation") {
    val f = new Fixture
    var numActivations = 0
    f.dynOwner.activate()
    val sub = DynamicSubscription.unsafe(f.dynOwner, owner => {
      numActivations += 1
      val id = numActivations.toString
      f.log(s"activate:$id")
      if (id == "1") {
        f.dynOwner.deactivate()
        f.dynOwner.activate()
        throw new Exception("activate:1 failed")
      }
      new Subscription(owner, cleanup = () => f.onCleanup(id))
    })
    assertUnhandledErrors("activate:1 failed")
    f.assertEvents("activate:1", "activate:2")

    // Killing `sub` rather than deactivating the owner, because the owner would do this
    // cleanup even if `sub` lost it.
    sub.kill()
    f.assertEvents("cleanup:2")
    f.assertOwner(isActive = true, numSubscriptions = 0)
  }

  itInBothRemovalModes("killing an owner from a cleanup of a subscription that's being killed also kills the other subscriptions") {
    val f = new Fixture
    val owner = new TestableOwner
    val sub1 = new Subscription(owner, cleanup = () => {
      f.onCleanup("1")
      owner.killSubscriptions()
    })
    new Subscription(owner, cleanup = () => f.onCleanup("2"))

    sub1.kill()
    assertUnhandledErrors() // not a double kill
    f.assertEvents("cleanup:1", "cleanup:2")
    assert(sub1.isKilled)
    assert(owner._testSubscriptions == Nil)

    withClue("the owner is still usable:") {
      new Subscription(owner, cleanup = () => f.onCleanup("3"))
      owner.killSubscriptions()
      f.assertEvents("cleanup:3")
    }

    withClue("but this is a double kill:") {
      sub1.kill()
      assertUnhandledErrors(alreadyKilledMessage)
      f.assertEvents()
    }
  }

  it("kill() inside activate(), when activate() returns an already killed subscription") {
    val f = new Fixture
    lazy val sub1: DynamicSubscription = DynamicSubscription.unsafe(f.dynOwner, owner => {
      sub1.kill()
      val innerSub = new Subscription(owner, cleanup = () => f.onCleanup("1"))
      // This is not allowed, but it's not reported in this case: we don't need to kill
      // `innerSub`, because `sub1` is already killed.
      innerSub.kill()
      innerSub
    })
    val _ = sub1
    f.addSub("2")

    f.dynOwner.activate()
    f.assertEvents("cleanup:1", "activate:2")
    f.assertOwner(isActive = true, numSubscriptions = 1)
  }

  it("events emitted on start still reach the other subscriptions") {
    val f = new Fixture
    var received: List[Int] = Nil
    DynamicSubscription.subscribeFn[Int](f.dynOwner, EventStream.fromValue(1), ev => received = received :+ ev)
    f.addSub("2")
    DynamicSubscription.subscribeFn[Int](f.dynOwner, EventStream.fromValue(3), ev => received = received :+ ev)

    f.throwingActivations = Set("2")
    f.dynOwner.activate()
    assertUnhandledErrors("activate:2 failed")
    assert(received == List(1, 3))
  }

  it("subscriptions are deactivated if a custom source's stop callback throws") {
    val f = new Fixture
    DynamicSubscription.subscribeFn[Int](
      f.dynOwner,
      EventStream.fromCustomSource[Int](start = (_, _, _, _) => f.log("start"), stop = _ => {
        f.log("stop")
        throw new Exception("stop failed")
      }),
      onNext = _ => ()
    )
    f.addSub("2")

    f.dynOwner.activate()
    f.assertEvents("start", "activate:2")
    f.dynOwner.deactivate()
    assertUnhandledErrors("stop failed")
    f.assertEvents("stop", "cleanup:2")
    f.assertOwner(isActive = false, numSubscriptions = 2)
  }

  it("unsafeRethrowErrorCallback still makes errors propagate to the caller") {
    // This is what that callback is for: failing tests. As its docs warn, it's not safe:
    // it interrupts whatever we're doing.
    val f = new Fixture
    f.addSub("1")
    f.throwingActivations = Set("1")
    assertRethrowsUnhandled("activate:1 failed")(f.dynOwner.activate())
  }

  // -- TransferableSubscription --

  for (isOwnerActivatedLater <- List(true, false)) {
    val label = if (isOwnerActivatedLater) "activating its owner" else "transferring to an active owner"

    itInBothRemovalModes(s"TransferableSubscription: activate() throws when $label") {
      val f = new Fixture
      val f2 = new Fixture // only used for its owner
      f2.dynOwner.activate()
      val sub = f.makeTransferable("t")
      f.throwingActivations = Set("t")

      val expectedActivations = if (isOwnerActivatedLater) {
        f.addSub("1")
        sub.setOwner(f.dynOwner)
        f.addSub("2")
        f.dynOwner.activate()
        List("activate:1", "activate:t", "activate:2")
      } else {
        f.addSub("1")
        f.addSub("2")
        f.dynOwner.activate()
        sub.setOwner(f.dynOwner)
        List("activate:1", "activate:2", "activate:t")
      }
      f.assertEvents(expectedActivations: _*)
      assertUnhandledErrors("activate:t failed")
      assert(sub.activationState == ActivationState.Inactive)
      assert(sub.hasOwner)
      f.assertOwner(isActive = true, numSubscriptions = 3)

      withClue("deactivate() is not called, because it was not activated:") {
        f.dynOwner.deactivate()
        f.assertEvents("cleanup:1", "cleanup:2")
        assert(sub.activationState == ActivationState.Inactive)
      }

      withClue("fails again:") {
        f.dynOwner.activate()
        f.assertEvents(expectedActivations: _*)
        assertUnhandledErrors("activate:t failed")
        assert(sub.activationState == ActivationState.Inactive)
      }

      withClue("transfer to another active owner is not live, so it tries to activate again:") {
        f.throwingActivations = Set()
        sub.setOwner(f2.dynOwner)
        f.assertEvents("activate:t")
        assert(sub.activationState == ActivationState.Active)
        f.assertOwner(isActive = true, numSubscriptions = 2)
        f2.assertOwner(isActive = true, numSubscriptions = 1)

        f2.dynOwner.deactivate()
        f.assertEvents("cleanup:t")
        assert(sub.activationState == ActivationState.Inactive)
      }
    }
  }

  it("TransferableSubscription: activate() throws, then clearOwner") {
    val f = new Fixture
    f.dynOwner.activate()
    f.throwingActivations = Set("t")
    val sub = f.makeTransferable("t")
    sub.setOwner(f.dynOwner)
    assertUnhandledErrors("activate:t failed")
    f.assertEvents("activate:t")

    sub.clearOwner()
    f.assertEvents()
    assert(!sub.hasOwner)
    assert(sub.activationState == ActivationState.Inactive)
    f.assertOwner(isActive = true, numSubscriptions = 0)

    f.throwingActivations = Set()
    sub.setOwner(f.dynOwner)
    f.assertEvents("activate:t")
    assert(sub.activationState == ActivationState.Active)
  }

  // `activate()` changes the owner, and then throws. The owner change takes effect, but
  // the subscription is inactive, even if its new owner is active.

  /** Runs `onActivate` inside of the first activation, and then throws. */
  private def makeFailingOnce(f: Fixture)(onActivate: TransferableSubscription => Unit): TransferableSubscription = {
    var isFirst = true
    lazy val sub: TransferableSubscription = new TransferableSubscription(
      activate = () => {
        f.log("activate")
        if (isFirst) {
          isFirst = false
          onActivate(sub)
          throw new Exception("activate failed")
        }
      },
      deactivate = () => f.log("deactivate")
    )
    sub
  }

  for (isOwnerRestartedLater <- List(true, false)) {
    it(s"TransferableSubscription: activate() transfers to an active owner, then throws [then deactivate that owner = $isOwnerRestartedLater]") {
      val f, f2, f3 = new Fixture
      f2.dynOwner.activate()
      f3.dynOwner.activate()
      val sub = makeFailingOnce(f)(_.setOwner(f2.dynOwner))
      sub.setOwner(f.dynOwner)

      f.dynOwner.activate()
      assertUnhandledErrors("activate failed")
      f.assertEvents("activate")
      assert(sub.activationState == ActivationState.Inactive)
      f.assertOwner(isActive = true, numSubscriptions = 0)
      f2.assertOwner(isActive = true, numSubscriptions = 1)

      if (isOwnerRestartedLater) {
        f2.dynOwner.deactivate()
        f.assertEvents()
        f2.dynOwner.activate()
      } else {
        sub.setOwner(f3.dynOwner)
      }
      f.assertEvents("activate")
      assert(sub.activationState == ActivationState.Active)

      sub.clearOwner()
      f.assertEvents("deactivate")
      assert(sub.activationState == ActivationState.Inactive)
    }
  }

  for {
    (label, hasOwnerAfter, changeOwner) <- List[(String, Boolean, (TransferableSubscription, DynamicOwner) => Unit)](
      ("transfers to an inactive owner", true, (sub, inactiveOwner) => sub.setOwner(inactiveOwner)),
      ("clears its owner", false, (sub, _) => sub.clearOwner())
    )
  } {
    it(s"TransferableSubscription: activate() $label, then throws") {
      val f, f2, f3 = new Fixture
      f3.dynOwner.activate()
      val sub = makeFailingOnce(f)(changeOwner(_, f2.dynOwner))
      sub.setOwner(f.dynOwner)

      f.dynOwner.activate()
      assertUnhandledErrors("activate failed")
      f.assertEvents("activate")
      assert(sub.activationState == ActivationState.Inactive)
      assert(sub.hasOwner == hasOwnerAfter)
      f.assertOwner(isActive = true, numSubscriptions = 0)

      sub.setOwner(f3.dynOwner)
      f.assertEvents("activate") // not a live transfer
      assert(sub.activationState == ActivationState.Active)
      sub.clearOwner()
      f.assertEvents("deactivate")
      assert(sub.activationState == ActivationState.Inactive)
    }
  }

  for (isActivateThrowing <- List(true, false)) {
    val label = if (isActivateThrowing) "activate()" else "deactivate() called right after activate()"

    itInBothRemovalModes(s"TransferableSubscription: $label throws, and nothing remains in the owner") {
      val f = new Fixture
      f.dynOwner.activate()
      val currentOwner = f.dynOwner.maybeCurrentOwner.get
      lazy val sub: TransferableSubscription = new TransferableSubscription(
        activate = () => if (isActivateThrowing) throw new Exception("failed") else sub.clearOwner(),
        deactivate = () => throw new Exception("failed")
      )

      (1 to 3).foreach { _ =>
        sub.setOwner(f.dynOwner)
        assertUnhandledErrors("failed")
        assert(sub.activationState == ActivationState.Inactive)
        sub.clearOwner()
        f.assertOwner(isActive = true, numSubscriptions = 0)
        assert(currentOwner.numSubscriptions == 0)
      }
    }
  }

  it("TransferableSubscription: activate() restarts its owner, then throws") {
    val f = new Fixture
    f.dynOwner.activate()
    val sub = makeFailingOnce(f) { _ =>
      f.dynOwner.deactivate()
      f.dynOwner.activate()
    }

    sub.setOwner(f.dynOwner)
    assertUnhandledErrors("activate failed")
    f.assertEvents("activate") // it's not called again while it's running
    assert(sub.activationState == ActivationState.Inactive)

    f.dynOwner.deactivate()
    f.assertEvents()
    f.dynOwner.activate()
    f.assertEvents("activate")
    assert(sub.activationState == ActivationState.Active)

    sub.clearOwner()
    f.assertEvents("deactivate")
    assert(sub.activationState == ActivationState.Inactive)
    f.assertOwner(isActive = true, numSubscriptions = 0)
  }

  for {
    (label, isParentDeactivated, hasOwnerAfter, trigger) <- List[(String, Boolean, Boolean, (TransferableSubscription, DynamicOwner) => Unit)](
      ("deactivating its owner", true, true, (_, owner) => owner.deactivate()),
      ("clearing its owner", false, false, (sub, _) => sub.clearOwner()),
      ("transferring to an inactive owner", false, true, (sub, _) => sub.setOwner(new Fixture().dynOwner))
    )
  } {
    itInBothRemovalModes(s"TransferableSubscription: deactivate() throws when $label") {
      val f = new Fixture
      val sub = f.makeTransferable("t")
      f.addSub("1")
      sub.setOwner(f.dynOwner)
      f.addSub("2")
      f.dynOwner.activate()
      f.assertEvents("activate:1", "activate:t", "activate:2")

      f.throwingCleanups = Set("t")
      trigger(sub, f.dynOwner)
      assertUnhandledErrors("cleanup:t failed")
      assert(sub.activationState == ActivationState.Inactive)
      assert(sub.hasOwner == hasOwnerAfter)
      if (isParentDeactivated) {
        f.assertEvents("cleanup:1", "cleanup:t", "cleanup:2")
        f.assertOwner(isActive = false, numSubscriptions = 3)
        f.dynOwner.activate()
        f.assertEvents("activate:1", "activate:t", "activate:2")
      } else {
        f.assertEvents("cleanup:t")
        f.assertOwner(isActive = true, numSubscriptions = 2)
        sub.setOwner(f.dynOwner)
        f.assertEvents("activate:t")
      }
      assert(sub.activationState == ActivationState.Active)
      f.assertOwner(isActive = true, numSubscriptions = 3)

      f.throwingCleanups = Set()
      sub.clearOwner()
      f.assertEvents("cleanup:t")
      assert(!sub.hasOwner)
      assert(sub.activationState == ActivationState.Inactive)
    }
  }

  // -- Nested owners --
  //  parent -> node -> child, like Laminar elements

  itInBothRemovalModes("nested owners: errors at any level don't affect any other subscriptions") {
    val f = new Fixture

    /** Subscriptions of each node: first, <nested node if any>, last */
    def makeNode(name: String)(addNested: DynamicOwner => Unit): TransferableSubscription = {
      val nodeOwner = makeDynamicOwner()
      f.addSub(s"$name-first", nodeOwner)
      addNested(nodeOwner)
      f.addSub(s"$name-last", nodeOwner)
      new TransferableSubscription(() => nodeOwner.activate(), () => nodeOwner.deactivate())
    }

    val child = makeNode("child")(_ => ())
    val node = makeNode("node")(child.setOwner)
    node.setOwner(f.dynOwner)
    f.addSub("sibling")

    val allIds = List("node-first", "child-first", "child-last", "node-last", "sibling")
    val throwing = List("node-first", "child-first", "sibling")
    val notThrowing = allIds.filterNot(throwing.contains)

    withClue("mount:") {
      f.throwingActivations = throwing.toSet
      f.dynOwner.activate()
      assertUnhandledErrors(failures(activations(throwing)): _*)
      f.assertEvents(activations(allIds): _*)
      // Only individual subscriptions failed, the nodes themselves are mounted
      assert(List(node, child).forall(_.activationState == ActivationState.Active))
    }

    withClue("unmount:") {
      f.dynOwner.deactivate()
      f.assertEvents(cleanups(notThrowing): _*)
      assert(List(node, child).forall(_.activationState == ActivationState.Inactive))
    }

    withClue("remount without errors:") {
      f.throwingActivations = Set()
      f.dynOwner.activate()
      f.assertEvents(activations(allIds): _*)
    }

    withClue("unmount with errors:") {
      f.throwingCleanups = throwing.toSet
      f.dynOwner.deactivate()
      assertUnhandledErrors(failures(cleanups(throwing)): _*)
      f.assertEvents(cleanups(allIds): _*)
      assert(List(node, child).forall(_.activationState == ActivationState.Inactive))
      f.assertOwner(isActive = false, numSubscriptions = 2)
    }

    withClue("still works:") {
      f.throwingCleanups = Set()
      f.dynOwner.activate()
      f.assertEvents(activations(allIds): _*)
      f.dynOwner.deactivate()
      f.assertEvents(cleanups(allIds): _*)
    }
  }
}
