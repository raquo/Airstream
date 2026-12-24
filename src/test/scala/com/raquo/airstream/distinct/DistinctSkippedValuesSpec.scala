package com.raquo.airstream.distinct

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, TestableOwner}
import com.raquo.airstream.state.Var

/** `distinct*` is a filter: values that it skips must never be used by the resulting
  * signal or Var, whether it has observers or not.
  */
class DistinctSkippedValuesSpec extends UnitSpec with FailOnUnhandledErrors {

  private case class User(id: Int, name: String, age: Int = 0)

  /** Runs `test` twice: with and without observers on the distinct Var */
  private def forDistinctVar(name: String)(test: (Var[User], Var[User]) => Unit): Unit = {
    List(true, false).foreach { observed =>
      it(s"$name (${if (observed) "with" else "without"} observers)") {
        implicit val owner: TestableOwner = new TestableOwner
        val sourceVar = Var(User(1, "a"))
        val distinctVar = sourceVar.distinctBy(_.id)
        val log = new Log
        if (observed) {
          distinctVar.signal.foreach(v => log += v.toString)
          assert(log.flush() == "User(1,a,0)")
        }
        assert(distinctVar.now() == User(1, "a"))

        // Same id, so distinctVar skips this
        sourceVar.set(User(1, "b"))
        assert(log.flush() == "-")
        assert(sourceVar.now() == User(1, "b"))

        test(sourceVar, distinctVar)
        assert(log.flush() == (if (observed) distinctVar.now().toString else "-"))
      }
    }
  }

  forDistinctVar("now() and tryNow()") { (sourceVar, distinctVar) =>
    assert(distinctVar.now() == User(1, "a"))
    assert(distinctVar.now() == User(1, "a"))
    assert(distinctVar.tryNow().get == User(1, "a"))
    assert(distinctVar.signal.now() == User(1, "a"))
    assert(distinctVar.signal.map(_.name).now() == "a")

    sourceVar.set(User(2, "c"))
    assert(distinctVar.now() == User(2, "c"))
  }

  forDistinctVar("update") { (sourceVar, distinctVar) =>
    distinctVar.update(_.copy(id = 2))
    assert(sourceVar.now() == User(2, "a"))
    assert(distinctVar.now() == User(2, "a"))
  }

  forDistinctVar("tryUpdate") { (sourceVar, distinctVar) =>
    distinctVar.tryUpdate(_.map(_.copy(id = 2)))
    assert(sourceVar.now() == User(2, "a"))
    assert(distinctVar.now() == User(2, "a"))
  }

  forDistinctVar("updater") { (sourceVar, distinctVar) =>
    distinctVar.updater[Int]((user, age) => user.copy(id = 2, age = age)).onNext(30)
    assert(sourceVar.now() == User(2, "a", 30))
    assert(distinctVar.now() == User(2, "a", 30))
  }

  it("a distinct Var that was never used before starts with the latest value") {
    val sourceVar = Var(User(1, "a"))
    val distinctVar = sourceVar.distinctBy(_.id)

    // distinctVar doesn't have a value yet, so there is nothing to compare this to
    sourceVar.set(User(1, "b"))
    assert(distinctVar.now() == User(1, "b"))

    sourceVar.set(User(1, "c"))
    assert(distinctVar.now() == User(1, "b"))
  }

  it("without observers, values that the parent had between the reads are not checked") {
    implicit val owner: TestableOwner = new TestableOwner
    val sourceVar = Var(User(1, "a"))
    val unobservedVar = sourceVar.distinctBy(_.id)
    val observedVar = sourceVar.distinctBy(_.id)
    val log = new Log
    observedVar.signal.foreach(v => log += v.toString)
    assert(log.flush() == "User(1,a,0)")
    assert(unobservedVar.now() == User(1, "a"))

    // Nobody reads unobservedVar at this point, so it doesn't see id = 2
    sourceVar.set(User(2, "b"))
    assert(log.flush() == "User(2,b,0)")

    sourceVar.set(User(1, "c"))
    assert(log.flush() == "User(1,c,0)")
    assert(observedVar.now() == User(1, "c"))
    assert(unobservedVar.now() == User(1, "a")) // Same id as in the last read
  }

  it("strict signals: observers and now() agree about the current value") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val sourceVar = Var(User(1, "a"))
    val distinctSignal = sourceVar.signal.distinctBy(_.id)
    assert(distinctSignal.now() == User(1, "a"))

    sourceVar.set(User(1, "b"))
    assert(distinctSignal.now() == User(1, "a"))

    val sub = distinctSignal.foreach(v => log += s"obs1: $v")
    assert(log.flush() == "obs1: User(1,a,0)")
    sourceVar.set(User(1, "c"))
    assert(log.flush() == "-")
    assert(distinctSignal.now() == User(1, "a"))

    sourceVar.set(User(2, "d"))
    assert(log.flush() == "obs1: User(2,d,0)")
    assert(distinctSignal.now() == User(2, "d"))

    sub.kill()
    sourceVar.set(User(2, "e"))
    assert(distinctSignal.now() == User(2, "d"))
    distinctSignal.foreach(v => log += s"obs2: $v")
    assert(log.flush() == "obs2: User(2,d,0)")
  }
}
