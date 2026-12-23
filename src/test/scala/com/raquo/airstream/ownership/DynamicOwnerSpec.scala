package com.raquo.airstream.ownership

import com.raquo.airstream.core.{EventStream, Observer}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.Effect
import com.raquo.airstream.ownership.DynamicOwner.ActivationState
import com.raquo.airstream.state.Var

import scala.collection.mutable

class DynamicOwnerSpec extends OwnershipSpec {

  private def makeDynamicOwner(
    effects: mutable.Buffer[Effect[String]],
    injectPrepend: Boolean
  ): DynamicOwner = {
    val dynOwner = new DynamicOwner(() => fail("Attempted to use permakilled owner!"))
    if (injectPrepend) {
      createSub("dynSubPrepend1", dynOwner, effects, prepend = true)
      createSub("dynSubPrepend2", dynOwner, effects, prepend = true)
    }
    dynOwner
  }

  private def createSub(
    label: String,
    dynOwner: DynamicOwner,
    effects: mutable.Buffer[Effect[String]],
    onActivate: () => Unit = () => (),
    onDeactivate: () => Unit = () => (),
    prepend: Boolean = false
  ): DynamicSubscription = {
    DynamicSubscription
      .unsafe(
        dynOwner,
        owner => {
          effects.append(Effect(label, "activate"))
          onActivate()
          new Subscription(owner, cleanup = () => {
            effects.append(Effect(label, "deactivate"))
            onDeactivate()
          })
        },
        prepend = prepend
      )
      .setDisplayName(label)
  }

  it("Dynamic owner activation and deactivation") {

    val bus1 = new EventBus[Int]
    val var2 = Var(0)

    val effects = mutable.Buffer[Effect[Int]]()

    val obs1 = Observer[Int](effects += Effect("obs1", _))
    val obs2 = Observer[Int](effects += Effect("obs2", _))

    val dynOwner = new DynamicOwner(() => fail("Attempted to use permakilled owner!"))

    DynamicSubscription.unsafe(dynOwner, owner => bus1.events.addObserver(obs1)(owner))

    bus1.writer.onNext(100)

    effects shouldBe mutable.Buffer()
    assertInactive(dynOwner)
    dynOwner.maybeCurrentOwner shouldBe None

    // --

    dynOwner.activate()

    effects shouldBe mutable.Buffer()
    assertActive(dynOwner)

    // --

    bus1.writer.onNext(200)
    effects shouldBe mutable.Buffer(Effect("obs1", 200))
    effects.clear()

    // --

    val dynSub2 = DynamicSubscription.subscribeObserver(dynOwner, var2.signal, obs2)
    effects shouldBe mutable.Buffer(Effect("obs2", 0))
    effects.clear()

    // --

    dynOwner.deactivate()
    bus1.writer.onNext(300)
    var2.writer.onNext(3)

    effects shouldBe mutable.Buffer()

    // --

    dynOwner.activate() // this subscribes to the signal. It remembers 3 despite deactivation because Var is a StrictSignal. Not the best test I guess.
    bus1.writer.onNext(400)
    var2.writer.onNext(4)

    effects shouldBe mutable.Buffer(Effect("obs2", 3), Effect("obs1", 400), Effect("obs2", 4))
    effects.clear()

    // --

    bus1.writer.onNext(500)
    var2.writer.onNext(5)

    effects shouldBe mutable.Buffer(Effect("obs1", 500), Effect("obs2", 5))
    effects.clear()

    // --

    dynSub2.kill() // permanently deactivated and removed from owner
    bus1.writer.onNext(600)
    var2.writer.onNext(6)

    effects shouldBe mutable.Buffer(Effect("obs1", 600))
    effects.clear()

    // --

    dynOwner.deactivate()
    bus1.writer.onNext(700)
    var2.writer.onNext(7)

    effects shouldBe mutable.Buffer()

    // --

    dynOwner.activate()

    effects shouldBe mutable.Buffer()

    // --

    bus1.writer.onNext(800)
    var2.writer.onNext(8)

    effects shouldBe mutable.Buffer(Effect("obs1", 800))
    effects.clear()
  }

  Seq(false, true).foreach { injectPrepend =>
    // https://github.com/raquo/Airstream/issues/145

    val clue = if (injectPrepend) "[with-prepend] " else "[no-prepend] "

    def prependEffects(effect: String) =
      if (injectPrepend) {
        List(
          // Inverted order because prepending
          Effect("dynSubPrepend2", effect),
          Effect("dynSubPrepend1", effect)
        )
      } else {
        Nil
      }

    it(clue + "remove dyn sub during activation - baseline") {

      // #Note: No dyn sub removal in this test

      val effects = mutable.Buffer[Effect[String]]()

      val dynOwner = makeDynamicOwner(effects, injectPrepend).setDisplayName("dynOwner")

      lazy val dynSub1 = createSub("dynSub1", dynOwner, effects)
      lazy val dynSub2 = createSub("dynSub2", dynOwner, effects)
      lazy val dynSub3 = createSub("dynSub3", dynOwner, effects)

      // Add the subs to dyn owner in strict order
      val _ = (dynSub1, dynSub2, dynSub3)

      assertInactive(dynOwner)
      assertEquals(effects.toList, Nil)

      // --

      dynOwner.activate()

      assertEquals(
        effects.toList,
        prependEffects("activate") ++ List(
          Effect("dynSub1", "activate"),
          Effect("dynSub2", "activate"),
          Effect("dynSub3", "activate")
        )
      )
      effects.clear()

      // --

      dynOwner.deactivate()

      assertEquals(
        effects.toList,
        prependEffects("deactivate") ++ List(
          Effect("dynSub1", "deactivate"),
          Effect("dynSub2", "deactivate"),
          Effect("dynSub3", "deactivate")
        )
      )
      effects.clear()
    }

    it(clue + "remove dyn sub during activation - removing sub that was not yet iterated over") {

      val effects = mutable.Buffer[Effect[String]]()

      val dynOwner = makeDynamicOwner(effects, injectPrepend).setDisplayName("dynOwner")

      lazy val dynSub1 = createSub("dynSub1", dynOwner, effects, onActivate = () => dynSub2.kill())
      lazy val dynSub2 = createSub("dynSub2", dynOwner, effects)
      lazy val dynSub3 = createSub("dynSub3", dynOwner, effects)

      // Add the subs to dyn owner in strict order
      val _ = (dynSub1, dynSub2, dynSub3)

      assertInactive(dynOwner)
      assertEquals(effects.toList, Nil)

      // --

      dynOwner.activate()

      assertEquals(
        effects.toList,
        prependEffects("activate") ++ List(
          Effect("dynSub1", "activate"),
          Effect("dynSub3", "activate")
        )
      )
      effects.clear()

      // --

      dynOwner.deactivate()

      assertEquals(
        effects.toList,
        prependEffects("deactivate") ++ List(
          Effect("dynSub1", "deactivate"),
          Effect("dynSub3", "deactivate")
        )
      )
      effects.clear()
    }

    it(clue + "remove dyn sub during activation - removing sub that was already iterated over") {

      val effects = mutable.Buffer[Effect[String]]()

      val dynOwner = makeDynamicOwner(effects, injectPrepend).setDisplayName("dynOwner")

      lazy val dynSub1 = createSub("dynSub1", dynOwner, effects)
      lazy val dynSub2 = createSub("dynSub2", dynOwner, effects, onActivate = () => dynSub1.kill())
      lazy val dynSub3 = createSub("dynSub3", dynOwner, effects)

      // Add the subs to dyn owner in strict order
      val _ = (dynSub1, dynSub2, dynSub3)

      assertInactive(dynOwner)
      assertEquals(effects.toList, Nil)

      // --

      dynOwner.activate()

      assertEquals(
        effects.toList,
        prependEffects("activate") ++ List(
          Effect("dynSub1", "activate"),
          Effect("dynSub2", "activate"),
          Effect("dynSub1", "deactivate"),
          Effect("dynSub3", "activate")
        )
      )
      effects.clear()

      // --

      dynOwner.deactivate()

      assertEquals(
        effects.toList,
        prependEffects("deactivate") ++ List(
          Effect("dynSub2", "deactivate"),
          Effect("dynSub3", "deactivate")
        )
      )
      effects.clear()
    }

    it(clue + "remove dyn sub during activation - removing sub that is being activated") {

      val effects = mutable.Buffer[Effect[String]]()

      val dynOwner = makeDynamicOwner(effects, injectPrepend).setDisplayName("dynOwner")

      lazy val dynSub1 = createSub("dynSub1", dynOwner, effects)
      lazy val dynSub2: DynamicSubscription = createSub("dynSub2", dynOwner, effects, onActivate = () => dynSub2.kill())
      lazy val dynSub3 = createSub("dynSub3", dynOwner, effects)

      // Add the subs to dyn owner in strict order
      val _ = (dynSub1, dynSub2, dynSub3)

      assertInactive(dynOwner)
      assertEquals(effects.toList, Nil)

      // --

      dynOwner.activate()

      assertEquals(
        effects.toList,
        prependEffects("activate") ++ List(
          Effect("dynSub1", "activate"),
          Effect("dynSub2", "activate"),
          Effect("dynSub2", "deactivate"),
          Effect("dynSub3", "activate")
        )
      )
      effects.clear()

      // --

      dynOwner.deactivate()

      assertEquals(
        effects.toList,
        prependEffects("deactivate") ++ List(
          Effect("dynSub1", "deactivate"),
          Effect("dynSub3", "deactivate")
        )
      )
      effects.clear()
    }

    it(clue + "remove dyn sub during activation - remove sub before adding another sub") {

      val effects = mutable.Buffer[Effect[String]]()

      val dynOwner = makeDynamicOwner(effects, injectPrepend).setDisplayName("dynOwner")

      lazy val dynSub1 = createSub("dynSub1", dynOwner, effects, onActivate = () => dynSub2.kill())
      lazy val dynSub2: DynamicSubscription = createSub("dynSub2", dynOwner, effects)
      lazy val dynSub3 = createSub("dynSub3", dynOwner, effects, onActivate = () => createSub("dynSub4", dynOwner, effects))

      // Add the subs to dyn owner in strict order
      val _ = (dynSub1, dynSub2, dynSub3)

      assertInactive(dynOwner)
      assertEquals(effects.toList, Nil)

      // --

      dynOwner.activate()

      assertEquals(
        effects.toList,
        prependEffects("activate") ++ List(
          Effect("dynSub1", "activate"),
          Effect("dynSub3", "activate"),
          Effect("dynSub4", "activate")
        )
      )
      effects.clear()

      // --

      dynOwner.deactivate()

      assertEquals(
        effects.toList,
        prependEffects("deactivate") ++ List(
          Effect("dynSub1", "deactivate"),
          Effect("dynSub3", "deactivate"),
          Effect("dynSub4", "deactivate")
        )
      )
      effects.clear()
    }

    it(clue + "remove dyn sub during activation - remove already-iterated sub after it adds another sub") {

      val effects = mutable.Buffer[Effect[String]]()

      val dynOwner = makeDynamicOwner(effects, injectPrepend).setDisplayName("dynOwner")

      var dynSub4Opt: Option[DynamicSubscription] = None

      lazy val dynSub1 = createSub(
        "dynSub1",
        dynOwner,
        effects,
        onActivate = () => dynSub4Opt = Some(createSub("dynSub4", dynOwner, effects)),
        onDeactivate = () => dynSub4Opt.foreach(_.kill())
      )
      lazy val dynSub2: DynamicSubscription = createSub("dynSub2", dynOwner, effects, onActivate = () => dynSub1.kill())
      lazy val dynSub3 = createSub("dynSub3", dynOwner, effects)

      // Add the subs to dyn owner in strict order
      val _ = (dynSub1, dynSub2, dynSub3)

      assertInactive(dynOwner)
      assertEquals(effects.toList, Nil)

      // --

      dynOwner.activate()

      assertEquals(
        effects.toList,
        prependEffects("activate") ++ List(
          Effect("dynSub1", "activate"),
          Effect("dynSub4", "activate"),
          Effect("dynSub2", "activate"),
          Effect("dynSub1", "deactivate"),
          Effect("dynSub4", "deactivate"),
          Effect("dynSub3", "activate"),
        )
      )
      effects.clear()

      // --

      dynOwner.deactivate()

      assertEquals(
        effects.toList,
        prependEffects("deactivate") ++ List(
          Effect("dynSub2", "deactivate"),
          Effect("dynSub3", "deactivate"),
        )
      )
      effects.clear()
    }

    it(clue + "remove dyn sub during activation - remove yet-to-be-iterated sub after it adds another sub") {

      val effects = mutable.Buffer[Effect[String]]()

      val dynOwner = makeDynamicOwner(effects, injectPrepend).setDisplayName("dynOwner")

      var dynSub4Opt: Option[DynamicSubscription] = None

      lazy val dynSub1 = createSub("dynSub1", dynOwner, effects)
      lazy val dynSub2: DynamicSubscription = createSub("dynSub2", dynOwner, effects, onActivate = () => dynSub3.kill())
      lazy val dynSub3 = createSub(
        "dynSub3",
        dynOwner,
        effects,
        onActivate = () => dynSub4Opt = Some(createSub("dynSub4", dynOwner, effects)),
        onDeactivate = () => dynSub4Opt.foreach(_.kill())
      )

      // Add the subs to dyn owner in strict order
      val _ = (dynSub1, dynSub2, dynSub3)

      assertInactive(dynOwner)
      assertEquals(effects.toList, Nil)

      // --

      dynOwner.activate()

      assertEquals(
        effects.toList,
        prependEffects("activate") ++ List(
          Effect("dynSub1", "activate"),
          Effect("dynSub2", "activate"),
        )
      )
      effects.clear()

      // --

      dynOwner.deactivate()

      assertEquals(
        effects.toList,
        prependEffects("deactivate") ++ List(
          Effect("dynSub1", "deactivate"),
          Effect("dynSub2", "deactivate"),
        )
      )
      effects.clear()
    }
  }

  it("first subscription kills itself and the next one while activating") {
    val dynOwner = makeDynamicOwner()
    var events: List[String] = Nil

    def makeSub(id: String, onActivate: () => Unit): DynamicSubscription = {
      DynamicSubscription.unsafe(dynOwner, owner => {
        events = events :+ s"activate:$id"
        onActivate()
        new Subscription(owner, cleanup = () => events = events :+ s"deactivate:$id")
      })
    }

    lazy val sub1: DynamicSubscription = makeSub("1", () => {
      sub1.kill()
      sub2.kill()
    })
    lazy val sub2: DynamicSubscription = makeSub("2", () => ())
    lazy val sub3: DynamicSubscription = makeSub("3", () => ())
    val _ = List(sub1, sub2, sub3) // create in this order

    withClue("activate:") {
      dynOwner.activate()
      assert(events == List(
        "activate:1",
        "deactivate:1",
        "activate:3"
      ))
      assert(dynOwner.numSubscriptions == 1)
      events = Nil
    }

    withClue("deactivate:") {
      dynOwner.deactivate()
      assert(events == List("deactivate:3"))
      assert(dynOwner.numSubscriptions == 1)
      events = Nil
    }

    withClue("re-activate:") {
      dynOwner.activate()
      assert(events == List("activate:3"))
      assert(dynOwner.numSubscriptions == 1)
    }
  }

  // Similar to the test above, but the subscription that's being activated kills itself
  // (and all subscriptions before it), and then adds another subscription.
  for {
    killerIx <- List(1, 3)
    prepend <- List(true, false)
  } {
    val addVerb = if (prepend) "prepends" else "appends"

    it(s"subscription #${killerIx} kills all subscriptions up to and including itself while activating, then ${addVerb} another one") {
      val dynOwner = makeDynamicOwner()
      val subs = mutable.Map[String, DynamicSubscription]()
      var events: List[String] = Nil

      def addSub(id: String, prepend: Boolean = false)(onActivate: => Unit): Unit = {
        subs(id) = DynamicSubscription.unsafe(
          dynOwner,
          activate = owner => {
            events = events :+ s"activate:$id"
            onActivate
            new Subscription(owner, cleanup = () => events = events :+ s"deactivate:$id")
          },
          prepend = prepend
        )
      }

      val lastIx = killerIx + 2

      (1 to lastIx).foreach { ix =>
        addSub(ix.toString) {
          if (ix == killerIx) {
            (1 to killerIx).foreach(i => subs(i.toString).kill())
            addSub("new", prepend)(())
          }
        }
      }

      val survivors = List(killerIx + 1, lastIx).map(_.toString)
      val finalOrder = if (prepend) "new" :: survivors else survivors :+ "new"

      withClue("activate:") {
        dynOwner.activate()
        assert(events == List.concat(
          (1 to killerIx).map(i => s"activate:$i"),
          (1 until killerIx).map(i => s"deactivate:$i"), // these were already active, so they're deactivated immediately
          List(
            "activate:new", // activated only once, immediately when added
            s"deactivate:$killerIx" // deactivated as soon as it's done activating
          ),
          survivors.map(id => s"activate:$id")
        ))
        assert(dynOwner.numSubscriptions == 3)
        events = Nil
      }

      withClue("deactivate:") {
        dynOwner.deactivate()
        assert(events == finalOrder.map(id => s"deactivate:$id"))
        assert(dynOwner.numSubscriptions == 3)
        events = Nil
      }

      withClue("re-activate:") {
        dynOwner.activate()
        assert(events == finalOrder.map(id => s"activate:$id"))
        assert(dynOwner.numSubscriptions == 3)
      }
    }
  }

  it("owner can not be deactivated while it's activating, even after the first subscription kills itself") {
    // At that point, no activated subscriptions are left in the list, but the owner is
    // still iterating over it.
    val dynOwner = makeDynamicOwner()
    var events: List[String] = Nil

    def addSub(id: String)(onActivate: => Unit): DynamicSubscription = {
      DynamicSubscription.unsafe(dynOwner, owner => {
        events = events :+ s"activate:$id"
        onActivate
        new Subscription(owner, cleanup = () => events = events :+ s"deactivate:$id")
      })
    }

    lazy val sub1: DynamicSubscription = addSub("1") {
      sub1.kill()
      assertThrowsWithMessage(s"Can not deactivate $dynOwner: it is currently activating")(dynOwner.deactivate())
      assertActivating(dynOwner)
    }
    val _ = sub1
    addSub("2")(())
    addSub("3")(())

    withClue("activate:") {
      dynOwner.activate()
      assert(events == List("activate:1", "deactivate:1", "activate:2", "activate:3"))
      assertActive(dynOwner)
      assert(dynOwner.numSubscriptions == 2)
      events = Nil
    }

    withClue("deactivate:") {
      dynOwner.deactivate()
      assert(events == List("deactivate:2", "deactivate:3"))
      assertInactive(dynOwner)
      assert(dynOwner.numSubscriptions == 2)
    }
  }

  // The mirror image of the above tests for activation
  for {
    killerIx <- List(1, 3)
    prepend <- List(true, false)
  } {
    val addVerb = if (prepend) "prepends" else "appends"

    it(s"subscription #${killerIx} kills all subscriptions up to and including itself while deactivating, then ${addVerb} another one") {
      val dynOwner = makeDynamicOwner()
      val subs = mutable.Map[String, DynamicSubscription]()
      var events: List[String] = Nil

      def addSub(id: String, prepend: Boolean = false)(onDeactivate: => Unit): Unit = {
        subs(id) = DynamicSubscription.unsafe(
          dynOwner,
          activate = owner => {
            events = events :+ s"activate:$id"
            new Subscription(owner, cleanup = () => {
              events = events :+ s"deactivate:$id"
              onDeactivate
            })
          },
          prepend = prepend
        )
      }

      val lastIx = killerIx + 2

      (1 to lastIx).foreach { ix =>
        addSub(ix.toString) {
          if (ix == killerIx) {
            (1 to killerIx).foreach(i => subs(i.toString).kill())
            addSub("new", prepend)(())
          }
        }
      }

      val survivors = List(killerIx + 1, lastIx).map(_.toString)
      val finalOrder = if (prepend) "new" :: survivors else survivors :+ "new"

      withClue("activate:") {
        dynOwner.activate()
        assert(events == (1 to lastIx).toList.map(i => s"activate:$i"))
        events = Nil
      }

      withClue("deactivate:") {
        dynOwner.deactivate()
        assert(events == List.concat(
          (1 to killerIx).map(i => s"deactivate:$i"), // each one only once
          // "new" is not activated until next time
          survivors.map(id => s"deactivate:$id")
        ))
        assertInactive(dynOwner)
        assert(dynOwner.numSubscriptions == 3)
        events = Nil
      }

      withClue("re-activate:") {
        dynOwner.activate()
        assert(events == finalOrder.map(id => s"activate:$id"))
        assert(dynOwner.numSubscriptions == 3)
        events = Nil
      }

      withClue("deactivate again:") {
        dynOwner.deactivate()
        assert(events == finalOrder.map(id => s"deactivate:$id"))
        assert(dynOwner.numSubscriptions == 3)
      }
    }
  }

  // -- Activation state --

  itInBothRemovalModes("activation state, as reported by the owner and its subscriptions") {
    val dynOwner = makeDynamicOwner()
    val log = new EventLog {}
    var innerOwners: List[Owner] = Nil

    def assertState(state: ActivationState): Unit = {
      assert(dynOwner.activationState == state)
      assert(dynOwner.maybeCurrentOwner == state.maybeOwner)
      val isActiveOrActivating = state match {
        case ActivationState.Activating(_) | ActivationState.Active(_) => true
        case ActivationState.Inactive | ActivationState.Deactivating(_) => false
      }
      assert(state.isActiveOrActivating == isActiveOrActivating)
      assert(dynSub.ownerActivationState == state)
      assert(transferableSub.currentOwnerActivationState.contains(state))
    }

    lazy val transferableSub: TransferableSubscription = new TransferableSubscription(
      activate = () => log.log("activate:transferable"),
      deactivate = () => log.log("cleanup:transferable")
    )

    lazy val dynSub: DynamicSubscription = DynamicSubscription.unsafe(dynOwner, owner => {
      log.log("activate")
      innerOwners = innerOwners :+ owner
      assertState(ActivationState.Activating(owner))
      new Subscription(owner, cleanup = () => {
        log.log("cleanup")
        assertState(ActivationState.Deactivating(owner))
      })
    })

    assert(transferableSub.currentOwnerActivationState.isEmpty)
    transferableSub.setOwner(dynOwner)
    assertState(ActivationState.Inactive)

    for (ix <- 0 to 1) {
      withClue(s"activation #$ix:") {
        dynOwner.activate()
        log.assertEvents("activate:transferable", "activate")
        assert(innerOwners.size == ix + 1)
        assert(innerOwners.distinct.size == ix + 1) // each activation gets a new owner
        assertState(ActivationState.Active(innerOwners(ix)))
      }
      withClue(s"deactivation #$ix:") {
        dynOwner.deactivate()
        log.assertEvents("cleanup:transferable", "cleanup")
        assertState(ActivationState.Inactive)
      }
    }

    withClue("no owner:") {
      transferableSub.clearOwner()
      assert(transferableSub.currentOwnerActivationState.isEmpty)
    }
  }

  // -- Redundant and conflicting activate() / deactivate() calls --

  /** An owner with three dynamic subscriptions. #2 runs custom code, and also creates a
    * plain subscription that belongs to the owner's current non-dynamic owner. That one is
    * killed after all the dynamic subscriptions are deactivated.
    */
  private class RepeatedCallsFixture(
    onActivate: DynamicOwner => Unit = _ => (),
    onCleanup: DynamicOwner => Unit = _ => (),
    onPlainCleanup: DynamicOwner => Unit = _ => ()
  ) extends EventLog {

    val dynOwner: DynamicOwner = makeDynamicOwner()

    val alreadyActive: String = s"Can not activate $dynOwner: it is already active"

    val alreadyActivating: String = s"Can not activate $dynOwner: it is already activating"

    val currentlyDeactivating: String = s"Can not activate $dynOwner: it is currently deactivating"

    val notActive: String = s"Can not deactivate $dynOwner: it is not active"

    val alreadyDeactivating: String = s"Can not deactivate $dynOwner: it is already deactivating"

    val currentlyActivating: String = s"Can not deactivate $dynOwner: it is currently activating"

    List("1", "2", "3").foreach { id =>
      DynamicSubscription.unsafe(dynOwner, owner => {
        log(s"activate:$id")
        if (id == "2") {
          val _ = new Subscription(owner, cleanup = () => {
            log("cleanup:plain")
            onPlainCleanup(dynOwner)
            log("cleanup:plain done")
          })
          onActivate(dynOwner)
          log("activate:2 done")
        }
        new Subscription(owner, cleanup = () => {
          log(s"cleanup:$id")
          if (id == "2") {
            onCleanup(dynOwner)
            log("cleanup:2 done")
          }
        })
      })
    }

    def assertActivated(): Unit = {
      assertEvents("activate:1", "activate:2", "activate:2 done", "activate:3")
      assertActive(dynOwner)
      assert(dynOwner.numSubscriptions == 3)
    }

    def assertDeactivated(): Unit = {
      assertEvents(
        "cleanup:1", "cleanup:2", "cleanup:2 done", "cleanup:3",
        "cleanup:plain", "cleanup:plain done"
      )
      assertInactive(dynOwner)
      assert(dynOwner.numSubscriptions == 3)
    }

    /** Activate and deactivate once more. If the callbacks cause errors, they do it each
      * time.
      */
    def assertStillWorks(activationErrors: List[String] = Nil, deactivationErrors: List[String] = Nil): Unit = {
      withClue("activate again:") {
        dynOwner.activate()
        assertUnhandledErrors(activationErrors: _*)
        assertActivated()
      }
      withClue("deactivate again:") {
        dynOwner.deactivate()
        assertUnhandledErrors(deactivationErrors: _*)
        assertDeactivated()
      }
    }
  }

  itInBothRemovalModes("activate() of an active owner is reported, and does nothing else") {
    val f = new RepeatedCallsFixture
    f.dynOwner.activate()
    f.assertActivated()
    val innerOwner = f.dynOwner.maybeCurrentOwner

    f.dynOwner.activate()
    assertUnhandledErrors(f.alreadyActive)
    f.assertEvents()
    assertActive(f.dynOwner)
    assert(innerOwner.nonEmpty)
    assert(f.dynOwner.maybeCurrentOwner == innerOwner)

    f.dynOwner.deactivate()
    f.assertDeactivated()
    f.assertStillWorks()
  }

  itInBothRemovalModes("deactivate() of an inactive owner is reported, and does nothing else") {
    val f = new RepeatedCallsFixture

    withClue("never activated:") {
      f.dynOwner.deactivate()
      assertUnhandledErrors(f.notActive)
      f.assertEvents()
      assertInactive(f.dynOwner)
    }

    f.assertStillWorks()

    withClue("already deactivated:") {
      f.dynOwner.deactivate()
      assertUnhandledErrors(f.notActive)
      f.assertEvents()
      assertInactive(f.dynOwner)
    }

    f.assertStillWorks()
  }

  itInBothRemovalModes("activate() while the owner is activating is reported, and does nothing else") {
    val f = new RepeatedCallsFixture(onActivate = dynOwner => {
      dynOwner.activate()
      assertActivating(dynOwner)
    })
    f.assertStillWorks(activationErrors = List(f.alreadyActivating))
    f.assertStillWorks(activationErrors = List(f.alreadyActivating))
  }

  itInBothRemovalModes("deactivate() while the owner is activating is refused") {
    // The error is thrown inside subscription #2's `activate`
    val f = new RepeatedCallsFixture(onActivate = dynOwner => {
      try dynOwner.deactivate()
      finally assertActivating(dynOwner)
    })
    f.dynOwner.activate()
    assertUnhandledErrors(f.currentlyActivating)
    f.assertEvents("activate:1", "activate:2", "activate:3")
    assertActive(f.dynOwner)

    f.dynOwner.deactivate()
    f.assertEvents("cleanup:1", "cleanup:3", "cleanup:plain", "cleanup:plain done")
    assertInactive(f.dynOwner)
  }

  itInBothRemovalModes("deactivate() while the owner is deactivating is reported, and does nothing else") {
    def deactivateAgain(dynOwner: DynamicOwner): Unit = {
      dynOwner.deactivate()
      assertDeactivating(dynOwner)
    }

    val f = new RepeatedCallsFixture(onCleanup = deactivateAgain, onPlainCleanup = deactivateAgain)
    val errors = List(f.alreadyDeactivating, f.alreadyDeactivating)
    f.assertStillWorks(deactivationErrors = errors)
    f.assertStillWorks(deactivationErrors = errors)
  }

  itInBothRemovalModes("activate() while the owner is deactivating is refused") {
    lazy val f: RepeatedCallsFixture = new RepeatedCallsFixture(onCleanup = tryActivate, onPlainCleanup = tryActivate)

    def tryActivate(dynOwner: DynamicOwner): Unit = {
      assertDeactivating(dynOwner)
      assertThrowsWithMessage(f.currentlyDeactivating)(dynOwner.activate())
      assertDeactivating(dynOwner)
    }

    f.assertStillWorks()
    f.assertStillWorks()
  }

  itInBothRemovalModes("subscription that's added to an active owner can deactivate it") {
    // The owner is done activating at this point, so there is no conflict.
    val f = new RepeatedCallsFixture
    f.dynOwner.activate()
    f.assertActivated()

    DynamicSubscription.subscribeCallback(f.dynOwner, _ => {
      f.log("activate:4")
      f.dynOwner.deactivate()
      assertInactive(f.dynOwner)
      f.log("activate:4 done")
    })
    f.assertEvents(
      "activate:4",
      "cleanup:1", "cleanup:2", "cleanup:2 done", "cleanup:3",
      "cleanup:plain", "cleanup:plain done",
      "activate:4 done"
    )
    assertInactive(f.dynOwner)
  }

  itInBothRemovalModes("events emitted on start can deactivate and re-activate the owner") {
    // Those events are sent when all the subscriptions are done activating or deactivating,
    // so there is no conflict.
    val dynOwner = makeDynamicOwner()
    val otherOwner = makeDynamicOwner()
    otherOwner.activate()
    val log = new EventLog {}
    var numActivations = 0

    DynamicSubscription.subscribeFn[String](dynOwner, EventStream.fromValue("event"),
      { _ =>
        log.log("on start")
        if (numActivations == 1) {
          dynOwner.deactivate()
          log.log("deactivated")
          assertInactive(dynOwner)
        }
      })
    DynamicSubscription.unsafe(dynOwner, owner => {
      numActivations += 1
      log.log("activate")
      new Subscription(owner, cleanup = () => {
        log.log("cleanup")
        if (numActivations == 1) {
          val _ = DynamicSubscription.subscribeFn[String](otherOwner, EventStream.fromValue("event"),
            { _ =>
              log.log("on start, from cleanup")
              assertInactive(dynOwner)
              dynOwner.activate()
              assertActive(dynOwner)
            })
        }
      })
    })

    dynOwner.activate()
    log.assertEvents(
      "activate",
      "on start",
      "cleanup",
      "deactivated",
      "on start, from cleanup",
      "activate",
      "on start"
    )
    assertActive(dynOwner)

    dynOwner.deactivate()
    log.assertEvents("cleanup")
    assertInactive(dynOwner)
  }

  itInBothRemovalModes("events emitted on start during a top level deactivate() can re-activate the owner") {
    // No transaction is running here, so those events are sent before `deactivate()` returns.
    val dynOwner = makeDynamicOwner()
    val otherOwner = makeDynamicOwner()
    otherOwner.activate()
    val log = new EventLog {}
    var isNested = true

    DynamicSubscription.unsafe(dynOwner, owner => {
      log.log("activate")
      new Subscription(owner, cleanup = () => {
        log.log("cleanup")
        if (isNested) {
          isNested = false
          val _ = DynamicSubscription.subscribeFn[String](otherOwner, EventStream.fromValue("event"),
            { _ =>
              log.log("on start, from cleanup")
              assertInactive(dynOwner)
              dynOwner.activate()
            })
        }
      })
    })

    dynOwner.activate()
    log.assertEvents("activate")

    dynOwner.deactivate()
    log.assertEvents("cleanup", "on start, from cleanup", "activate")
    assertUnhandledErrors()
    assertActive(dynOwner)

    dynOwner.deactivate()
    log.assertEvents("cleanup")
    assertInactive(dynOwner)
  }

  it("owner is not stuck if activating or deactivating it is interrupted by an error") {
    // Normally, subscriptions' errors don't interrupt this, only an unsafe callback can.
    var isThrowing = false

    def throwIfNeeded(): Unit = if (isThrowing) throw new Exception("failed")

    def interrupted(f: => Unit): Unit = {
      isThrowing = true
      try assertRethrowsUnhandled("failed")(f)
      finally isThrowing = false
    }

    val f = new RepeatedCallsFixture(
      onActivate = _ => throwIfNeeded(),
      onPlainCleanup = _ => throwIfNeeded()
    )

    withClue("activate:") {
      interrupted(f.dynOwner.activate())
      f.assertEvents("activate:1", "activate:2")
      assertActive(f.dynOwner)
      f.dynOwner.deactivate()
      f.assertEvents("cleanup:1", "cleanup:plain", "cleanup:plain done")
      assertInactive(f.dynOwner)
    }

    withClue("deactivate:") {
      f.dynOwner.activate()
      f.assertActivated()
      interrupted(f.dynOwner.deactivate())
      f.assertEvents("cleanup:1", "cleanup:2", "cleanup:2 done", "cleanup:3", "cleanup:plain")
      assertActive(f.dynOwner)
      f.dynOwner.deactivate()
      f.assertEvents()
      assertInactive(f.dynOwner)
    }

    f.assertStillWorks()
  }
}
