package com.raquo.airstream.ownership

import com.raquo.airstream.fixtures.TestableOwner

class SubscriptionSpec extends OwnershipSpec {

  it("a throwing cleanup stays killed and is not run again") {
    val owner = new TestableOwner
    var cleanCount = 0
    val sub = new Subscription(owner, cleanup = () => {
      cleanCount += 1
      throw new Exception("cleanup failed")
    })

    sub.kill() // does not throw
    assertUnhandledErrors("cleanup failed")
    sub.isKilled shouldBe true
    owner._testSubscriptions shouldBe Nil
    sub.kill()
    assertUnhandledErrors(alreadyKilledMessage)
    cleanCount shouldBe 1
    owner.killSubscriptions()
    owner._testSubscriptions shouldBe Nil
    cleanCount shouldBe 1
  }

  it("re-entrant kill() inside cleanup does not re-run cleanup (_isKilled guard)") {

    // Subscription whose cleanup calls its own kill().
    // The re-entrant kill must be reported as "already killed" instead of causing
    // infinite recursion.

    val owner = new TestableOwner

    var cleanCount = 0
    var isRestOfCleanupDone = false

    lazy val sub: Subscription = new Subscription(owner, cleanup = () => {
      cleanCount += 1
      sub.kill() // re-entrant self-kill during cleanup
      assertUnhandledErrors(alreadyKilledMessage)
      isRestOfCleanupDone = true // i.e. kill() did not throw
    })
    val _ = sub // force initialization

    sub.kill()

    cleanCount shouldBe 1 // cleanup ran exactly once, no recursion

    isRestOfCleanupDone shouldBe true

    sub.isKilled shouldBe true
    owner._testSubscriptions shouldBe Nil
  }

  for (isKilledByOwner <- List(true, false)) {
    it(s"double kill is reported every time, and does nothing else [first killed by owner = $isKilledByOwner]") {
      val owner = new TestableOwner
      var cleanCount = 0
      val sub = new Subscription(owner, cleanup = () => cleanCount += 1)
      if (isKilledByOwner) {
        owner.killSubscriptions()
      } else {
        sub.kill()
      }
      assertUnhandledErrors()
      cleanCount shouldBe 1

      val otherSub = new Subscription(owner, cleanup = () => ())
      sub.kill()
      assertUnhandledErrors(alreadyKilledMessage)
      sub.kill()
      assertUnhandledErrors(alreadyKilledMessage)

      cleanCount shouldBe 1
      sub.isKilled shouldBe true
      otherSub.isKilled shouldBe false
      owner._testSubscriptions shouldBe List(otherSub)
    }
  }
}
