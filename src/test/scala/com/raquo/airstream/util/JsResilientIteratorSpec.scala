package com.raquo.airstream.util

import com.raquo.airstream.UnitSpec

import scala.collection.mutable
import scala.util.{Random, Try}

/** Direct tests for the fragile cursor bookkeeping in [[JsResilientIterator]].
  *
  * The owner specs exercise this class end-to-end; these tests pin the mechanical
  * contract (visit order, cursor adjustment on prepend/remove, appended-item
  * handling in both iteration modes) in isolation.
  */
class JsResilientIteratorSpec extends UnitSpec {

  private def newIter(initial: Int*): JsResilientIterator[Int] = {
    val iter = new JsResilientIterator[Int]
    initial.foreach(iter.append)
    iter
  }

  /** Run one pass, and return the visited items, in order.
    * Fails if the pass visits too many items, e.g. if it's reading out of bounds.
    */
  private def visitedBy(
    iter: JsResilientIterator[Int],
    visitAppended: Boolean
  )(
    cb: Int => Unit
  ): List[Int] = {
    val visited = mutable.Buffer[Int]()
    val loggingCb = (x: Int) => {
      visited.append(x)
      assert(visited.size <= 20, s"visited too many items: ${visited.toList}")
      cb(x)
    }
    if (visitAppended) {
      iter.forEachExistingAndAppended(loggingCb)
    } else {
      iter.forEachExisting(loggingCb)
    }
    visited.toList
  }

  private def assertThrowsWithMessage(messagePart: String)(code: => Unit): Unit = {
    val result = Try(code)
    assert(result.isFailure, s"expected an exception containing `${messagePart}`, but nothing was thrown")
    val message = result.failed.get.getMessage
    assert(message.contains(messagePart), s"expected an exception containing `${messagePart}`, got `${message}`")
  }

  // -- forEachExisting: does NOT visit appended items --

  it("forEachExisting - baseline visits all present items once, in order") {
    val iter = newIter(1, 2, 3)
    visitedBy(iter, visitAppended = false)(_ => ()) shouldBe List(1, 2, 3)
    iter.toList shouldBe List(1, 2, 3)
  }

  it("empty list - nothing is visited") {
    val iter = newIter()
    visitedBy(iter, visitAppended = false)(_ => ()) shouldBe Nil
    visitedBy(iter, visitAppended = true)(_ => ()) shouldBe Nil
    iter.toList shouldBe Nil
  }

  it("forEachExisting - item appended mid-pass is NOT visited") {
    val iter = newIter(1, 2, 3)
    val visited = visitedBy(iter, visitAppended = false) { x =>
      if (x == 1) iter.append(99)
    }
    visited shouldBe List(1, 2, 3)
    iter.toList shouldBe List(1, 2, 3, 99) // 99 is present, just not visited
  }

  // -- forEachExistingAndAppended: DOES visit appended items --

  it("forEachExistingAndAppended - item appended mid-pass IS visited, after existing items") {
    val iter = newIter(1, 2, 3)
    val visited = visitedBy(iter, visitAppended = true) { x =>
      if (x == 1) iter.append(99)
    }
    visited shouldBe List(1, 2, 3, 99)
    iter.toList shouldBe List(1, 2, 3, 99)
  }

  it("forEachExistingAndAppended - transitively appended items are all visited (unbounded growth handled)") {
    val iter = newIter(1)
    val visited = visitedBy(iter, visitAppended = true) { x =>
      if (x < 3) iter.append(x + 1) // each visit appends the next, until 3
    }
    visited shouldBe List(1, 2, 3)
    iter.toList shouldBe List(1, 2, 3)
  }

  it("forEachExistingAndAppended - append interleaved with remove keeps every live item exactly once") {
    val iter = newIter(1, 2, 3)
    val visited = visitedBy(iter, visitAppended = true) { x =>
      if (x == 1) iter.append(4)
      if (x == 2) iter.remove(1) shouldBe true // remove an already-visited item
      if (x == 3) iter.append(5)
    }
    visited shouldBe List(1, 2, 3, 4, 5)
    iter.toList shouldBe List(2, 3, 4, 5)
  }

  it("forEachExistingAndAppended - prepended item is still NOT visited") {
    val iter = newIter(1, 2, 3)
    val visited = visitedBy(iter, visitAppended = true) { x =>
      if (x == 1) iter.prepend(0)
    }
    visited shouldBe List(1, 2, 3)
    iter.toList shouldBe List(0, 1, 2, 3)
  }

  // -- remove during iteration: cursor safety --

  it("remove - removing a not-yet-reached item skips it and never reads out of bounds") {
    val iter = newIter(1, 2, 3, 4)
    val visited = visitedBy(iter, visitAppended = false) { x =>
      if (x == 1) iter.remove(3) shouldBe true // remove an item ahead of the cursor
    }
    visited shouldBe List(1, 2, 4)
    iter.toList shouldBe List(1, 2, 4)
  }

  it("remove - removing an already-visited item does not skip the following item") {
    val iter = newIter(1, 2, 3, 4)
    val visited = visitedBy(iter, visitAppended = false) { x =>
      if (x == 3) iter.remove(1) shouldBe true // remove an item behind the cursor
    }
    visited shouldBe List(1, 2, 3, 4)
    iter.toList shouldBe List(2, 3, 4)
  }

  it("remove - removing the current item does not skip the next item") {
    val iter = newIter(1, 2, 3, 4)
    val visited = visitedBy(iter, visitAppended = false) { x =>
      if (x == 2) iter.remove(2) shouldBe true // remove self mid-visit
    }
    visited shouldBe List(1, 2, 3, 4)
    iter.toList shouldBe List(1, 3, 4)
  }

  it("remove - returns false for an absent item and leaves the list unchanged") {
    val iter = newIter(1, 2, 3)
    iter.remove(99) shouldBe false
    iter.toList shouldBe List(1, 2, 3)
  }

  it("remove - removing an item appended during the same pass does not affect other items") {
    List(false, true).foreach { visitAppended =>
      withClue(s"visitAppended=${visitAppended}: ") {
        val iter = newIter(1, 2)
        val visited = visitedBy(iter, visitAppended) { x =>
          if (x == 1) {
            iter.append(3)
            iter.append(4)
            iter.remove(3) shouldBe true
            iter.toList shouldBe List(1, 2, 4)
          }
        }
        visited shouldBe (if (visitAppended) List(1, 2, 4) else List(1, 2))
        iter.toList shouldBe List(1, 2, 4)
      }
    }
  }

  // -- prepend during iteration --

  it("prepend - prepended item is not visited and the pass keeps visiting the same logical items") {
    val iter = newIter(1, 2, 3)
    val visited = visitedBy(iter, visitAppended = false) { x =>
      if (x == 1) iter.prepend(0)
    }
    visited shouldBe List(1, 2, 3)
    iter.toList shouldBe List(0, 1, 2, 3)
  }

  // -- the first item removes itself, and then the callback mutates the list again --
  //  No visited items are left in the list at that point, but the pass is still running.

  it("remove - after the first item removes itself, removing another item keeps the bound correct") {
    val iter = newIter(1, 2, 3)
    val visited = visitedBy(iter, visitAppended = false) { x =>
      if (x == 1) {
        iter.remove(1) shouldBe true
        iter.remove(2) shouldBe true
      }
    }
    visited shouldBe List(1, 3)
    iter.toList shouldBe List(3)
  }

  it("prepend - after the first item removes itself, the prepended item is not visited") {
    val iter = newIter(1, 2, 3)
    val visited = visitedBy(iter, visitAppended = false) { x =>
      if (x == 1) {
        iter.remove(1) shouldBe true
        iter.prepend(0)
      }
    }
    visited shouldBe List(1, 2, 3)
    iter.toList shouldBe List(0, 2, 3)
  }

  it("forEachExistingAndAppended - after the first item removes itself, an appended item IS visited") {
    val iter = newIter(1, 2)
    val visited = visitedBy(iter, visitAppended = true) { x =>
      if (x == 1) {
        iter.remove(1) shouldBe true
        iter.append(3)
      }
    }
    visited shouldBe List(1, 2, 3)
    iter.toList shouldBe List(2, 3)
  }

  it("guards still apply after the first item removes itself") {
    val iter = newIter(1, 2)
    val visited = visitedBy(iter, visitAppended = false) { x =>
      if (x == 1) {
        iter.remove(1) shouldBe true
        assertThrowsWithMessage("already iterating") {
          iter.forEachExisting(_ => fail("nested forEachExisting pass should not run"))
        }
        assertThrowsWithMessage("already iterating") {
          iter.forEachExistingAndAppended(_ => fail("nested forEachExistingAndAppended pass should not run"))
        }
        assertThrowsWithMessage("during iteration") {
          iter.clear()
        }
        iter.toList shouldBe List(2)
      }
    }
    // The failed attempts must not affect the ongoing pass
    visited shouldBe List(1, 2)
    iter.toList shouldBe List(2)
  }

  // -- same as above, but it's a later item that removes itself and everything before it --
  //  This puts the iterator in the same state. There is nothing special about the first item.

  for {
    visitAppended <- List(false, true)
    removalOrder <- List(1, 2, 3).permutations.toList
  } {
    val method = if (visitAppended) "forEachExistingAndAppended" else "forEachExisting"

    it(s"${method} - third item removes items ${removalOrder.mkString(", ")}, then mutates the list again") {

      /** @param mutate runs when no visited items are left in the list, and the list is (4, 5) */
      def check(
        clue: String,
        expectedVisited: List[Int],
        expectedList: List[Int]
      )(
        mutate: JsResilientIterator[Int] => Unit
      ): Unit = {
        withClue(s"${clue}: ") {
          val iter = newIter(1, 2, 3, 4, 5)
          val visited = visitedBy(iter, visitAppended) { x =>
            if (x == 3) {
              removalOrder.foreach(iter.remove(_) shouldBe true)
              iter.toList shouldBe List(4, 5)
              mutate(iter)
            }
          }
          visited shouldBe expectedVisited
          iter.toList shouldBe expectedList
          // The iterator is left in a clean state
          visitedBy(iter, visitAppended)(_ => ()) shouldBe expectedList
        }
      }

      check("no-op", List(1, 2, 3, 4, 5), List(4, 5)) { _ => () }

      check("remove next", List(1, 2, 3, 5), List(5)) { iter =>
        iter.remove(4) shouldBe true
      }

      check("remove last", List(1, 2, 3, 4), List(4)) { iter =>
        iter.remove(5) shouldBe true
      }

      check("remove all remaining", List(1, 2, 3), Nil) { iter =>
        iter.remove(4) shouldBe true
        iter.remove(5) shouldBe true
      }

      check("remove absent", List(1, 2, 3, 4, 5), List(4, 5)) { iter =>
        iter.remove(3) shouldBe false
      }

      check("prepend", List(1, 2, 3, 4, 5), List(0, 4, 5)) { iter =>
        iter.prepend(0)
      }

      check("prepend twice", List(1, 2, 3, 4, 5), List(-1, 0, 4, 5)) { iter =>
        iter.prepend(0)
        iter.prepend(-1)
      }

      check("prepend, remove the prepended item, then remove next", List(1, 2, 3, 5), List(5)) { iter =>
        iter.prepend(0)
        iter.remove(0) shouldBe true // again, there are no items before the next one
        iter.remove(4) shouldBe true
      }

      check(
        "append",
        expectedVisited = if (visitAppended) List(1, 2, 3, 4, 5, 6) else List(1, 2, 3, 4, 5),
        expectedList = List(4, 5, 6)
      ) { iter =>
        iter.append(6)
      }

      check(
        "append, prepend, then remove next",
        expectedVisited = if (visitAppended) List(1, 2, 3, 5, 6) else List(1, 2, 3, 5),
        expectedList = List(0, 5, 6)
      ) { iter =>
        iter.append(6)
        iter.prepend(0)
        iter.remove(4) shouldBe true
      }

      check("guards", List(1, 2, 3, 4, 5), List(4, 5)) { iter =>
        assertThrowsWithMessage("already iterating") {
          iter.forEachExisting(_ => fail("nested forEachExisting pass should not run"))
        }
        assertThrowsWithMessage("already iterating") {
          iter.forEachExistingAndAppended(_ => fail("nested forEachExistingAndAppended pass should not run"))
        }
        assertThrowsWithMessage("during iteration") {
          iter.clear()
        }
      }
    }
  }

  it("the only item removes itself, and then adds items") {
    List(false, true).foreach { visitAppended =>
      withClue(s"visitAppended=${visitAppended}: ") {
        val iter = newIter(1)
        val visited = visitedBy(iter, visitAppended) { x =>
          if (x == 1) {
            iter.remove(1) shouldBe true
            iter.toList shouldBe Nil
            iter.prepend(0)
            iter.append(2)
          }
        }
        visited shouldBe (if (visitAppended) List(1, 2) else List(1))
        iter.toList shouldBe List(0, 2)
      }
    }
  }

  it("the cursor is reset if the callback throws after the first item removes itself") {
    List(false, true).foreach { visitAppended =>
      withClue(s"visitAppended=${visitAppended}: ") {
        val iter = newIter(1, 2, 3)
        assertThrowsWithMessage("boom") {
          val _ = visitedBy(iter, visitAppended) { _ =>
            iter.remove(1) shouldBe true
            throw new Exception("boom")
          }
        }
        iter.toList shouldBe List(2, 3)
        visitedBy(iter, visitAppended)(_ => ()) shouldBe List(2, 3)
        iter.clear() // does not throw, because we're not iterating anymore
        iter.toList shouldBe Nil
      }
    }
  }

  // -- guards --

  it("iteration is not re-entrant, and clear() is not allowed during it") {
    List(false, true).foreach { visitAppended =>
      withClue(s"visitAppended=${visitAppended}: ") {
        val iter = newIter(1, 2, 3)
        val visited = visitedBy(iter, visitAppended) { _ =>
          assertThrowsWithMessage("already iterating") {
            iter.forEachExisting(_ => fail("nested forEachExisting pass should not run"))
          }
          assertThrowsWithMessage("already iterating") {
            iter.forEachExistingAndAppended(_ => fail("nested forEachExistingAndAppended pass should not run"))
          }
          assertThrowsWithMessage("during iteration") {
            iter.clear()
          }
        }
        // The failed attempts must not affect the ongoing pass
        visited shouldBe List(1, 2, 3)
        iter.toList shouldBe List(1, 2, 3)
      }
    }
  }

  it("the cursor is reset after the callback throws, so a later pass works normally") {
    List(false, true).foreach { visitAppended =>
      withClue(s"visitAppended=${visitAppended}: ") {
        val iter = newIter(1, 2, 3)
        assertThrowsWithMessage("boom") {
          val _ = visitedBy(iter, visitAppended) { x => if (x == 2) throw new Exception("boom") }
        }
        // If the cursor were left dangling, `append` would adjust it, and the next pass
        // would throw
        iter.append(4)
        visitedBy(iter, visitAppended)(_ => ()) shouldBe List(1, 2, 3, 4)
        iter.clear()
        iter.toList shouldBe Nil
      }
    }
  }

  // -- Randomized mutations, compared to a simple model --
  //
  // Reproducibility: each scenario is fully determined by its seed and `visitAppended`.
  // If any scenarios fail, the test reports the shortest one of them, as a step by step
  // trace that you can follow (or translate into a regular test) without running the fuzzer.
  // To run only one scenario, call `new FuzzScenario(seed, visitAppended).run().foreach(fail(_))`.

  private val FuzzSeeds: Seq[Long] = 0L until 5000L

  /** Thrown from the callback on purpose, to test that the iterator recovers from that. */
  private class DeliberateException extends Exception("deliberate exception")

  private class FuzzScenario(seed: Long, visitAppended: Boolean) {

    private val rng = new Random(seed)

    private val method = if (visitAppended) "forEachExistingAndAppended" else "forEachExisting"

    private val iter = new JsResilientIterator[Int]

    // The model: the list is always equal to `passed ++ pending ++ ignored`

    /** Items that the pass is already done with: visited (including the current item), or prepended. */
    private var passed: List[Int] = Nil

    /** Items that the current pass must still visit, in this order. */
    private var pending: List[Int] = Nil

    /** Items that were appended during the pass, and must not be visited. */
    private var ignored: List[Int] = Nil

    private def expectedList: List[Int] = passed ++ pending ++ ignored

    private var nextId = 1

    private var mutationsLeft = 12 // makes sure that the scenario terminates

    private val trace = mutable.Buffer[String]()

    /** Types of steps that were performed while `passed` was empty, i.e. the next item was first in the list */
    val stepsWithNothingPassed: mutable.Set[String] = mutable.Set()

    def traceSize: Int = trace.size

    /** @return description of the failure, if any */
    def run(): Option[String] = {
      try {
        runOrThrow()
        None
      } catch {
        // Note: Must catch everything: reading out of bounds throws a fatal UndefinedBehaviorError in Scala.js.
        case err: Throwable =>
          Some(
            s"""seed = ${seed}L, visitAppended = ${visitAppended}
               |Steps:
               |${trace.map("  " + _).mkString("\n")}
               |Failed after the last step above:
               |  ${err}
               |Expected list: ${expectedList}
               |Actual list:   ${iter.toList}
               |Items that were still to be visited: ${pending}""".stripMargin
          )
      }
    }

    private def newId(): Int = {
      val id = nextId
      nextId += 1
      id
    }

    private def checkList(): Unit = {
      assert(iter.toList == expectedList, "- wrong list contents")
      assert(iter.length == expectedList.size, "- wrong list length")
    }

    private def runOrThrow(): Unit = {
      pending = List.fill(1 + rng.nextInt(5))(newId())
      pending.foreach(iter.append)
      trace.append(s"val iter = newIter(${pending.mkString(", ")})")
      checkList()

      trace.append(s"iter.${method} {")
      try {
        if (visitAppended) {
          iter.forEachExistingAndAppended(onVisit)
        } else {
          iter.forEachExisting(onVisit)
        }
        trace.append("} // pass completed")
        assert(pending == Nil, "- pass ended without visiting all items")
      } catch {
        case _: DeliberateException =>
          trace.append("} // pass aborted by deliberate exception")
      }
      checkList()

      // Whether the pass completed or not, the iterator must be reusable.
      List(false, true).foreach { nextVisitAppended =>
        trace.append(s"next pass, without mutations, visitAppended = ${nextVisitAppended}")
        val visited = visitedBy(iter, nextVisitAppended)(_ => ())
        assert(visited == expectedList, "- wrong items visited in the next pass")
        checkList()
      }

      trace.append("iter.clear()")
      iter.clear()
      passed = Nil
      pending = Nil
      ignored = Nil
      checkList()
    }

    private def onVisit(item: Int): Unit = {
      trace.append(s"  visit ${item}")
      assert(pending.headOption.contains(item), s"- wrong item visited, expected ${pending.headOption}")
      passed = passed :+ item
      pending = pending.tail
      checkList()
      var stepsLeft = rng.nextInt(6)
      while (stepsLeft > 0 && mutationsLeft > 0) {
        stepsLeft -= 1
        mutationsLeft -= 1
        randomStep()
        checkList()
      }
    }

    private def step(name: String, description: String): Unit = {
      trace.append(s"    ${description}")
      if (passed.isEmpty) {
        stepsWithNothingPassed += name
      }
    }

    private def randomStep(): Unit = {
      rng.nextInt(100) match {

        case n if n < 55 && expectedList.nonEmpty =>
          // Prefer items that we're done with, to end up with empty `passed` more often
          val candidates = if (passed.nonEmpty && rng.nextBoolean()) passed else expectedList
          val item = candidates(rng.nextInt(candidates.size))
          step("remove", s"iter.remove(${item})")
          val removed = iter.remove(item)
          passed = passed.filter(_ != item)
          pending = pending.filter(_ != item)
          ignored = ignored.filter(_ != item)
          assert(removed, "- `remove` should have returned true")

        case n if n < 70 =>
          val item = newId()
          step("prepend", s"iter.prepend(${item})")
          iter.prepend(item)
          passed = item :: passed

        case n if n < 85 =>
          val item = newId()
          step("append", s"iter.append(${item})")
          iter.append(item)
          if (visitAppended) {
            pending = pending :+ item
          } else {
            ignored = ignored :+ item
          }

        case n if n < 88 =>
          val item = newId()
          step("remove absent", s"iter.remove(${item}) // not in the list")
          assert(!iter.remove(item), "- `remove` should have returned false")

        case n if n < 91 =>
          step("clear", "iter.clear() // should throw")
          assertThrowsWithMessage("during iteration")(iter.clear())

        case n if n < 94 =>
          step("nested forEachExisting", "iter.forEachExisting(...) // should throw")
          assertThrowsWithMessage("already iterating") {
            iter.forEachExisting(_ => fail("nested pass should not run"))
          }

        case n if n < 97 =>
          step("nested forEachExistingAndAppended", "iter.forEachExistingAndAppended(...) // should throw")
          assertThrowsWithMessage("already iterating") {
            iter.forEachExistingAndAppended(_ => fail("nested pass should not run"))
          }

        case _ =>
          step("throw", "throw new DeliberateException")
          throw new DeliberateException
      }
    }
  }

  List(false, true).foreach { visitAppended =>

    it(s"random mutations during iteration match the model - visitAppended=${visitAppended}") {
      val stepsWithNothingPassed = mutable.Set[String]()
      val failures = mutable.Buffer[(Int, String)]() // (traceSize, description)

      FuzzSeeds.foreach { seed =>
        val scenario = new FuzzScenario(seed, visitAppended)
        scenario.run().foreach { description =>
          failures.append((scenario.traceSize, description))
        }
        stepsWithNothingPassed ++= scenario.stepsWithNothingPassed
      }

      if (failures.nonEmpty) {
        fail(s"${failures.size} of ${FuzzSeeds.size} random scenarios failed. The shortest one:\n${failures.minBy(_._1)._2}")
      }

      // Make sure that the scenarios actually cover the fragile state
      withClue("Types of steps performed while the next item was first in the list: ") {
        stepsWithNothingPassed.toSet shouldBe Set(
          "remove",
          "remove absent",
          "prepend",
          "append",
          "clear",
          "nested forEachExisting",
          "nested forEachExistingAndAppended",
          "throw"
        )
      }
    }
  }
}
