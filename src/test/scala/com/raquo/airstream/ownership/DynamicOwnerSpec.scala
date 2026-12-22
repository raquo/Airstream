package com.raquo.airstream.ownership

import com.raquo.airstream.core.Observer
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.Effect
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
    dynOwner.isActive shouldBe false
    dynOwner.maybeCurrentOwner shouldBe None

    // --

    dynOwner.activate()

    effects shouldBe mutable.Buffer()
    dynOwner.isActive shouldBe true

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

      assertEquals(dynOwner.isActive, false)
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

      assertEquals(dynOwner.isActive, false)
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

      assertEquals(dynOwner.isActive, false)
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

      assertEquals(dynOwner.isActive, false)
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

      assertEquals(dynOwner.isActive, false)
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

      assertEquals(dynOwner.isActive, false)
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

      assertEquals(dynOwner.isActive, false)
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
      val error = intercept[Exception](dynOwner.deactivate())
      assert(error.getMessage.contains("already iterating"))
      assert(dynOwner.isActive)
    }
    val _ = sub1
    addSub("2")(())
    addSub("3")(())

    withClue("activate:") {
      dynOwner.activate()
      assert(events == List("activate:1", "deactivate:1", "activate:2", "activate:3"))
      assert(dynOwner.isActive)
      assert(dynOwner.numSubscriptions == 2)
      events = Nil
    }

    withClue("deactivate:") {
      dynOwner.deactivate()
      assert(events == List("deactivate:2", "deactivate:3"))
      assert(!dynOwner.isActive)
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
          List("activate:new"), // the owner is still active at this point
          survivors.map(id => s"deactivate:$id"),
          List("deactivate:new") // together with the current owner
        ))
        assert(!dynOwner.isActive)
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
}
