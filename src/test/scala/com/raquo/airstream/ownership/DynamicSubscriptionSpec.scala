package com.raquo.airstream.ownership

import com.raquo.airstream.core.EventStream
import com.raquo.airstream.fixtures.TestableOwner

import scala.collection.mutable

class DynamicSubscriptionSpec extends OwnershipSpec {

  /** Logs activations and cleanups of subscriptions, and runs custom code inside of
    * them.
    */
  private class Fixture extends EventLog {

    val dynOwner = makeDynamicOwner()

    val subs: mutable.Map[String, DynamicSubscription] = mutable.Map()

    /** Latest non-dynamic subscription created by each dynamic subscription */
    val innerSubs: mutable.Map[String, Subscription] = mutable.Map()

    def addSub(id: String, onActivate: => Unit = ())(onCleanup: => Unit): Unit = {
      subs(id) = DynamicSubscription.unsafe(dynOwner, owner => {
        log(s"activate:$id")
        onActivate
        innerSubs(id) = new Subscription(owner, cleanup = () => {
          log(s"cleanup:$id")
          onCleanup
        })
        innerSubs(id)
      })
    }

    def kill(id: String): Unit = subs(id).kill()

    def assertOwner(isActive: Boolean, numSubscriptions: Int): Unit = {
      assertActiveOrInactive(dynOwner, isActive = isActive)
      assert(dynOwner.numSubscriptions == numSubscriptions)
    }
  }

  // -- Killing a DynamicSubscription from its own cleanup --

  for (killerIx <- 1 to 3) {
    itInBothRemovalModes(s"one-time subscription #$killerIx of 3 kills itself in its own cleanup") {
      val f = new Fixture
      val ids = List("1", "2", "3")
      val killerId = killerIx.toString
      val survivors = ids.filter(_ != killerId)

      ids.foreach { id =>
        f.addSub(id) {
          if (id == killerId) {
            f.kill(id)
          }
        }
      }

      f.dynOwner.activate()
      f.assertEvents(ids.map(id => s"activate:$id"): _*)
      f.assertOwner(isActive = true, numSubscriptions = 3)

      withClue("deactivate:") {
        f.dynOwner.deactivate()
        f.assertEvents(ids.map(id => s"cleanup:$id"): _*)
        f.assertOwner(isActive = false, numSubscriptions = 2)
        assert(ids.forall(f.innerSubs(_).isKilled))
      }

      withClue("the killed subscription does not come back:") {
        f.dynOwner.activate()
        f.assertEvents(survivors.map(id => s"activate:$id"): _*)
        f.assertOwner(isActive = true, numSubscriptions = 2)

        f.dynOwner.deactivate()
        f.assertEvents(survivors.map(id => s"cleanup:$id"): _*)
        f.assertOwner(isActive = false, numSubscriptions = 2)
      }

      withClue("killing it again is a real double kill:") {
        f.kill(killerId)
        assertUnhandledErrors(notFoundMessage)
        f.assertEvents()
        f.assertOwner(isActive = false, numSubscriptions = 2)
      }
    }
  }

  itInBothRemovalModes("every subscription kills itself in its own cleanup") {
    val f = new Fixture
    List("1", "2", "3").foreach(id => f.addSub(id)(f.kill(id)))

    f.dynOwner.activate()
    f.assertEvents("activate:1", "activate:2", "activate:3")

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:1", "cleanup:2", "cleanup:3")
    f.assertOwner(isActive = false, numSubscriptions = 0)

    f.dynOwner.activate()
    f.assertEvents()
    f.assertOwner(isActive = true, numSubscriptions = 0)
  }

  itInBothRemovalModes("subscription kills itself, the previous one, and the next one in its own cleanup") {
    val f = new Fixture
    f.addSub("1")(())
    f.addSub("2")(List("2", "1", "3").foreach(f.kill))
    f.addSub("3")(())
    f.addSub("4")(())

    f.dynOwner.activate()
    f.assertEvents("activate:1", "activate:2", "activate:3", "activate:4")

    // Each cleanup runs exactly once
    f.dynOwner.deactivate()
    f.assertEvents("cleanup:1", "cleanup:2", "cleanup:3", "cleanup:4")
    f.assertOwner(isActive = false, numSubscriptions = 1)

    f.dynOwner.activate()
    f.assertEvents("activate:4")
  }

  itInBothRemovalModes("subscription kills itself from the stop callback of the stream that it's observing") {
    val f = new Fixture
    var received: List[Int] = Nil
    var numStops = 0
    var emit: Int => Unit = _ => ()

    lazy val dynSub: DynamicSubscription = DynamicSubscription.subscribeFn[Int](
      f.dynOwner,
      EventStream.fromCustomSource[Int](
        start = (fireValue, _, _, _) => emit = fireValue,
        stop = _ => {
          numStops += 1
          dynSub.kill()
        }
      ),
      onNext = ev => received = received :+ ev
    )
    val _ = dynSub // create it before the next one
    f.addSub("next")(())

    f.dynOwner.activate()
    f.assertEvents("activate:next")
    emit(1)
    assert(received == List(1))

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:next")
    f.assertOwner(isActive = false, numSubscriptions = 1)
    assert(numStops == 1)

    f.dynOwner.activate()
    f.assertEvents("activate:next")
    emit(2)
    assert(received == List(1))
    assert(numStops == 1)
  }

  it("subscription kills itself in its cleanup, but only on the second deactivation") {
    val f = new Fixture
    var numCleanups = 0
    f.addSub("1") {
      numCleanups += 1
      if (numCleanups == 2) {
        f.kill("1")
      }
    }

    f.dynOwner.activate()
    f.dynOwner.deactivate()
    f.assertEvents("activate:1", "cleanup:1")
    f.assertOwner(isActive = false, numSubscriptions = 1)

    f.dynOwner.activate()
    f.dynOwner.deactivate()
    f.assertEvents("activate:1", "cleanup:1")
    f.assertOwner(isActive = false, numSubscriptions = 0)
  }

  // -- Adding a subscription while the owner is deactivating --

  for (isKilledOnActivate <- List(true, false)) {
    itInBothRemovalModes(s"subscription added while the owner is deactivating is not activated until next time [then kills itself = $isKilledOnActivate]") {
      val f = new Fixture
      var isAdded = false
      f.addSub("1") {
        if (!isAdded) {
          isAdded = true
          f.addSub("2", onActivate = {
            if (isKilledOnActivate) {
              f.kill("2")
            }
          })(())
        }
      }
      f.dynOwner.activate()
      f.assertEvents("activate:1")

      // "2" is only added, not activated
      f.dynOwner.deactivate()
      f.assertEvents("cleanup:1")
      f.assertOwner(isActive = false, numSubscriptions = 2)

      f.dynOwner.activate()
      if (isKilledOnActivate) {
        // Its inner subscription must not outlive it
        f.assertEvents("activate:1", "activate:2", "cleanup:2")
        assert(f.innerSubs("2").isKilled)
        f.assertOwner(isActive = true, numSubscriptions = 1)
        f.dynOwner.deactivate()
        f.assertEvents("cleanup:1")
      } else {
        f.assertEvents("activate:1", "activate:2")
        f.assertOwner(isActive = true, numSubscriptions = 2)
        f.dynOwner.deactivate()
        f.assertEvents("cleanup:1", "cleanup:2")
      }
    }
  }

  itInBothRemovalModes("subscription added while the owner is deactivating can kill itself in its own cleanup") {
    val f = new Fixture
    var isAdded = false
    f.addSub("1") {
      if (!isAdded) {
        isAdded = true
        f.addSub("2")(f.kill("2"))
      }
    }
    f.dynOwner.activate()
    f.assertEvents("activate:1")

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:1")
    f.assertOwner(isActive = false, numSubscriptions = 2)

    f.dynOwner.activate()
    f.assertEvents("activate:1", "activate:2")

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:1", "cleanup:2")
    f.assertOwner(isActive = false, numSubscriptions = 1)
    assertUnhandledErrors()
  }

  itInBothRemovalModes("subscription added while the owner is deactivating can be killed right away") {
    val f = new Fixture
    f.addSub("1") {
      f.addSub("2")(())
      f.kill("2")
    }
    f.dynOwner.activate()
    f.assertEvents("activate:1")

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:1")
    f.assertOwner(isActive = false, numSubscriptions = 1)
    assertUnhandledErrors()
  }

  itInBothRemovalModes("subscription added while the owner is killing plain subscriptions is not activated until next time") {
    // These are killed after all the dynamic subscriptions are deactivated, but the
    // owner is still deactivating then.
    val f = new Fixture
    f.dynOwner.activate()
    new Subscription(f.dynOwner.maybeCurrentOwner.get, cleanup = () => {
      f.log("cleanup:plain")
      f.addSub("1")(())
    })

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:plain")
    f.assertOwner(isActive = false, numSubscriptions = 1)

    f.dynOwner.activate()
    f.assertEvents("activate:1")
    f.dynOwner.deactivate()
    f.assertEvents("cleanup:1")
    assertUnhandledErrors()
  }

  // -- Deactivating the owner from a subscription's cleanup --

  itInBothRemovalModes("kill() whose cleanup deactivates the owner is not a double kill") {
    val f = new Fixture
    f.addSub("1")(())
    f.addSub("2")(f.dynOwner.deactivate())
    f.addSub("3")(())
    f.dynOwner.activate()
    f.assertEvents("activate:1", "activate:2", "activate:3")

    f.kill("2")
    assertUnhandledErrors()
    f.assertEvents("cleanup:2", "cleanup:1", "cleanup:3")
    f.assertOwner(isActive = false, numSubscriptions = 2)
    assert(f.innerSubs.values.forall(_.isKilled))

    f.dynOwner.activate()
    f.assertEvents("activate:1", "activate:3")
    f.dynOwner.deactivate()
    f.assertEvents("cleanup:1", "cleanup:3")
  }

  // -- Re-activating the owner from a subscription's cleanup --

  it("subscription that was re-activated inside its own cleanup is not lost") {
    // Contrived: this is only possible if `activate` returns a Subscription that belongs
    // to some other owner. `onDeactivate` must not overwrite the new subscription after
    // the old one's cleanup is done.
    val dynOwner = makeDynamicOwner()
    val otherOwner = new TestableOwner
    var events: List[String] = Nil
    var numActivations = 0

    dynOwner.activate()
    DynamicSubscription.unsafe(dynOwner, _ => {
      numActivations += 1
      val id = numActivations
      events = events :+ s"activate:$id"
      if (id == 1) {
        dynOwner.deactivate()
      }
      new Subscription(otherOwner, cleanup = () => {
        events = events :+ s"cleanup:$id"
        if (id == 1) {
          dynOwner.activate()
        }
      })
    })
    assert(events == List("activate:1", "cleanup:1", "activate:2"))
    assertActive(dynOwner)
    assert(otherOwner._testSubscriptions.size == 1)

    dynOwner.deactivate()
    assert(events == List("activate:1", "cleanup:1", "activate:2", "cleanup:2"))
    assertInactive(dynOwner)
    assert(otherOwner._testSubscriptions.isEmpty)
  }

  // -- Real double kills --
  //  These are logic errors, so we want to surface them to the users, but the
  //  subscription is already dead, so there is no need to interrupt the caller: `kill()`
  //  reports the error, and does nothing else.

  it("double kill is reported - while the owner is inactive") {
    val f = new Fixture
    f.addSub("1")(())
    f.addSub("2")(())

    f.kill("1")
    f.assertOwner(isActive = false, numSubscriptions = 1)

    f.kill("1")
    assertUnhandledErrors(notFoundMessage)
    f.assertOwner(isActive = false, numSubscriptions = 1)
    f.assertEvents()
  }

  it("double kill is reported - while the owner is active") {
    val f = new Fixture
    f.addSub("1")(())
    f.addSub("2")(())
    f.dynOwner.activate()
    f.assertEvents("activate:1", "activate:2")

    f.kill("1")
    f.assertEvents("cleanup:1")

    f.kill("1")
    assertUnhandledErrors(notFoundMessage)
    f.assertEvents()
    f.assertOwner(isActive = true, numSubscriptions = 1)

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:2")
  }

  it("double kill is reported - subscription without a cleanup") {
    val f = new Fixture
    var numActivations = 0
    val dynSub = DynamicSubscription.subscribeCallback(f.dynOwner, _ => numActivations += 1)
    f.dynOwner.activate()
    assert(numActivations == 1)

    dynSub.kill()
    f.assertOwner(isActive = true, numSubscriptions = 0)

    dynSub.kill()
    assertUnhandledErrors(notFoundMessage)
    f.assertOwner(isActive = true, numSubscriptions = 0)
  }

  it("double kill is reported - inside the cleanup that was triggered by the first kill()") {
    val f = new Fixture
    f.addSub("1") {
      f.kill("1")
      f.log("cleanup-end:1") // i.e. kill() did not throw
    }
    f.addSub("2")(())
    f.dynOwner.activate()
    f.assertEvents("activate:1", "activate:2")

    f.kill("1")
    assertUnhandledErrors(notFoundMessage) // from the kill() inside the cleanup
    f.assertEvents("cleanup:1", "cleanup-end:1") // only once
    f.assertOwner(isActive = true, numSubscriptions = 1)

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:2")
    f.assertOwner(isActive = false, numSubscriptions = 1)
  }

  it("double kill is reported - twice inside the same cleanup") {
    val f = new Fixture
    f.addSub("1") {
      f.kill("1")
      f.kill("1")
      assertUnhandledErrors(notFoundMessage)
      f.log("cleanup-end:1") // i.e. kill() did not throw
    }
    f.dynOwner.activate()
    f.dynOwner.deactivate()
    f.assertEvents("activate:1", "cleanup:1", "cleanup-end:1")
    f.assertOwner(isActive = false, numSubscriptions = 0)
  }

  it("double kill is reported - inside activate(), and then inside the resulting cleanup") {
    val f = new Fixture
    f.addSub("1", onActivate = f.kill("1")) {
      f.kill("1")
      assertUnhandledErrors(notFoundMessage)
      f.log("cleanup-end:1") // i.e. kill() did not throw
    }
    f.dynOwner.activate()
    f.assertEvents("activate:1", "cleanup:1", "cleanup-end:1")
    f.assertOwner(isActive = true, numSubscriptions = 0)
  }

  it("double kill is reported - the subscription returned by activate() was killed externally") {
    // DynamicSubscription is the only one who's allowed to kill that subscription.
    val f = new Fixture

    f.addSub("1")(())
    f.dynOwner.activate()
    f.innerSubs("1").kill()
    f.assertEvents("activate:1", "cleanup:1")
    f.kill("1")
    assertUnhandledErrors(alreadyKilledMessage)
    f.assertEvents()

    f.addSub("2")(())
    f.addSub("3")(())
    f.innerSubs("2").kill()
    f.assertEvents("activate:2", "activate:3", "cleanup:2")
    f.dynOwner.deactivate()
    assertUnhandledErrors(alreadyKilledMessage)
    f.assertEvents("cleanup:3") // not affected
    f.assertOwner(isActive = false, numSubscriptions = 2)

    f.dynOwner.activate()
    f.assertEvents("activate:2", "activate:3")
    f.dynOwner.deactivate()
    f.assertEvents("cleanup:2", "cleanup:3")
  }
}
