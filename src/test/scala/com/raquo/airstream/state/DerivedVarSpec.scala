package com.raquo.airstream.state

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{AirstreamError, Observer}
import com.raquo.airstream.core.AirstreamError.VarError
import com.raquo.airstream.fixtures.{Calculation, Effect, TestableOwner}
import org.scalatest.BeforeAndAfter

import scala.collection.mutable
import scala.util.{Failure, Success, Try}

class DerivedVarSpec extends UnitSpec with BeforeAndAfter {

  case class Form(int: Int)

  private val errorEffects = mutable.Buffer[Effect[Throwable]]()

  private val errorCallback = (err: Throwable) => {
    errorEffects += Effect("unhandled", err)
    ()
  }

  before {
    errorEffects.clear()
    AirstreamError.registerUnhandledErrorCallback(errorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
  }

  after {
    AirstreamError.registerUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(errorCallback)
    assert(errorEffects.isEmpty) // #Note this fails the test rather inelegantly
  }

  it("strict updates") {

    val owner = new TestableOwner

    val s = Var(Form(10))
    val d = s.zoomStrict(_.int)((form, int) => form.copy(int = int))(owner)

    assert(s.tryNow() == Success(Form(10)))
    assert(s.now() == Form(10))
    assert(s.signal.now() == Form(10))

    assert(d.tryNow() == Success(10))
    assert(d.now() == 10)
    assert(d.signal.now() == 10)

    // --

    d.writer.onNext(20)

    assert(s.tryNow() == Success(Form(20)))
    assert(s.now() == Form(20))
    assert(s.signal.now() == Form(20))

    assert(d.tryNow() == Success(20))
    assert(d.now() == 20)
    assert(d.signal.now() == 20)

    // --

    d.update(_ + 1)

    assert(s.now() == Form(21))
    assert(s.signal.now() == Form(21))

    assert(d.now() == 21)
    assert(d.signal.now() == 21)

    // --

    d.tryUpdate(currTry => currTry.map(_ + 1))

    assert(s.now() == Form(22))
    assert(s.signal.now() == Form(22))

    assert(d.now() == 22)
    assert(d.signal.now() == 22)

    // --

    s.writer.onNext(Form(30))

    assert(s.tryNow() == Success(Form(30)))
    assert(s.now() == Form(30))
    assert(s.signal.now() == Form(30))

    assert(d.tryNow() == Success(30))
    assert(d.now() == 30)
    assert(d.signal.now() == 30)

    // --

    s.update(f => f.copy(int = f.int + 1))

    assert(s.tryNow() == Success(Form(31)))
    assert(s.now() == Form(31))
    assert(s.signal.now() == Form(31))

    assert(d.tryNow() == Success(31))
    assert(d.now() == 31)
    assert(d.signal.now() == 31)

    // --

    s.tryUpdate(currTry => currTry.map(f => f.copy(int = f.int + 1)))

    assert(s.now() == Form(32))
    assert(s.signal.now() == Form(32))

    assert(d.now() == 32)
    assert(d.signal.now() == 32)
  }

  it("laziness, updates and errors") {

    val varOwner = new TestableOwner
    val obsOwner = new TestableOwner

    val s = Var(Form(10))
    val d = s.zoomStrict(_.int)((f, int) => f.copy(int = int))(varOwner)

    val err1 = new Exception("Error: err1")

    assert(s.tryNow() == Success(Form(10)))
    assert(s.now() == Form(10))
    assert(s.signal.now() == Form(10))

    assert(d.tryNow() == Success(10))
    assert(d.now() == 10)
    assert(d.signal.now() == 10)

    // -- Errors propagate

    s.setTry(Failure(err1))

    assert(s.tryNow() == Failure(err1))
    assert(d.tryNow() == Failure(err1))

    assert(errorEffects.toList == List(
      Effect("unhandled", err1)
    ))

    errorEffects.clear()

    // -- Can't update a failed var

    d.update(_ + 1)

    assert(s.tryNow() == Failure(err1))
    assert(d.tryNow() == Failure(err1))

    // Remember, a Var without a listener does emit its errors into "unhandled"
    errorEffects shouldBe mutable.Buffer(
      Effect("unhandled", VarError("Unable to update a failed Var. Consider Var#tryUpdate instead.", cause = Some(err1)))
    )
    errorEffects.clear()

    // -- Restore normality

    s.set(Form(0))

    assert(s.tryNow() == Success(Form(0)))
    assert(d.tryNow() == Success(0))

    // -- Can't update the same underlying var twice

    Var.set(
      s -> Form(1),
      d -> 2
    )
    errorEffects shouldBe mutable.Buffer(
      Effect("unhandled", VarError("Unable to Var.{set,setTry}: the provided list of vars has duplicates. You can't make an observable emit more than one event per transaction.", cause = None))
    )
    errorEffects.clear()

    // -- Update again

    d.set(1)

    assert(s.tryNow() == Success(Form(1)))
    assert(s.now() == Form(1))
    assert(s.signal.now() == Form(1))

    assert(d.tryNow() == Success(1))
    assert(d.now() == 1)
    assert(d.signal.now() == 1)

    // --

    val effects = mutable.Buffer[Effect[Int]]()
    val obs = Observer[Int](effects += Effect("obs", _))

    d.signal.addObserver(obs)(obsOwner)

    varOwner.killSubscriptions() // we're specifically killing the owner that updates the derived var

    assert(effects.toList == List(Effect("obs", 1)))

    effects.clear()

    // --

    // Derived var is still active because of obsOwner, even though varOwner is dead already.
    // This is consistent with StrictSignal behaviour.

    d.set(2)

    assert(s.tryNow() == Success(Form(2)))
    assert(s.now() == Form(2))
    assert(s.signal.now() == Form(2))

    assert(d.tryNow() == Success(2))
    assert(d.now() == 2)
    assert(d.signal.now() == 2)

    assert(effects.toList == List(Effect("obs", 2)))

    effects.clear()

    // --

    obsOwner.killSubscriptions()

    assert(effects.isEmpty)

    // Now the derived var is killed

    // --

    d.set(34)

    // Ideally, this would update both vars, like it does in LazyDerivedVar. But
    // DerivedVar can't be updated without observers. See comments in DerivedVar
    // regarding error behaviour.
    withClue("[known limitation] ") {
      assert(s.now() == Form(2))
      assert(s.signal.now() == Form(2))

      assert(d.now() == 2)
      assert(d.signal.now() == 2)

      assert(errorEffects.toList == List(
        Effect("unhandled", VarError("Unable to set current value Success(34) on inactive derived var", None))
      ))
    }

    errorEffects.clear()
  }

  it("signal does not glitch") {

    val owner = new TestableOwner

    val calculations = mutable.Buffer[Calculation[Int]]()
    val effects = mutable.Buffer[Effect[Int]]()

    val s = Var(Form(1))
    val d = s.zoomStrict(_.int)((f, v) => f.copy(int = v))(owner)

    val combinedSignal = d.signal.combineWithFn(s.signal)(_ * 1000 + _.int) // e.g. if s.now() is Form(2), this is 2002

    val sourceObs = Observer[Form](f => effects += Effect("source-obs", f.int))
    val derivedObs = Observer[Int](effects += Effect("derived-obs", _))
    val combinedObs = Observer[Int](effects += Effect("combined-obs", _))

    assert(s.tryNow() == Success(Form(1)))
    assert(s.now() == Form(1))
    assert(s.signal.now() == Form(1))

    assert(d.tryNow() == Success(1))
    assert(d.now() == 1)
    assert(d.signal.now() == 1)

    assert(calculations == mutable.Buffer())

    // --

    s.set(Form(2))

    assert(s.tryNow() == Success(Form(2)))
    assert(s.now() == Form(2))
    assert(s.signal.now() == Form(2))

    assert(d.tryNow() == Success(2))
    assert(d.now() == 2)
    assert(d.signal.now() == 2)

    assert(calculations == mutable.Buffer())
    assert(effects == mutable.Buffer())

    // --

    // #Note observers are added to Var signals directly
    s.signal.addObserver(sourceObs)(owner)
    d.signal.addObserver(derivedObs)(owner)
    combinedSignal.addObserver(combinedObs)(owner)

    assert(effects.toList == List(
      Effect("source-obs", 2),
      Effect("derived-obs", 2),
      Effect("combined-obs", 2002),
    ))

    calculations.clear()
    effects.clear()

    // --

    // @TODO Why does the order of calculations (source vs derived) switch here?
    //  - Probably something to do with previous calculation being the first one after observers were added?
    //  - Our contract doesn't really mandate any order since these are derived MapSignal-s, not

    s.set(Form(3))

    assert(effects.toList == List(
      Effect("source-obs", 3),
      Effect("derived-obs", 3),
      Effect("combined-obs", 3003)
    ))

    calculations.clear()
    effects.clear()

    // --

    d.set(4)

    assert(effects.toList == List(
      Effect("source-obs", 4),
      Effect("derived-obs", 4),
      Effect("combined-obs", 4004)
    ))

    calculations.clear()
    effects.clear()

    // --

    val derivedAdder = d.updater[Int](_ + _)

    derivedAdder.onNext(10)

    assert(effects.toList == List(
      Effect("source-obs", 14),
      Effect("derived-obs", 14),
      Effect("combined-obs", 14014)
    ))
  }

  it("error handling") {

    val varOwner = new TestableOwner
    val obsOwner = new TestableOwner

    val s = Var(Form(10))
    val d = s.zoomStrict(_.int)((f, int) => f.copy(int = int))(varOwner)

    val sub = d.signal.addObserver(Observer.empty)(obsOwner)

    val err1 = new Exception("Error: err1")
    val err2 = new Exception("Error: err2")

    assert(s.tryNow() == Success(Form(10)))
    assert(s.now() == Form(10))
    assert(s.signal.now() == Form(10))

    assert(d.tryNow() == Success(10))
    assert(d.now() == 10)
    assert(d.signal.now() == 10)

    // -- Errors propagate

    s.setTry(Failure(err1))

    assert(s.tryNow() == Failure(err1))
    assert(d.tryNow() == Failure(err1))

    assert(errorEffects.toList == List(
      Effect("unhandled", err1),
      Effect("unhandled", err1) // two observers (one built into the derived var) – two errors
    ))

    errorEffects.clear()

    // -- Can't update a failed var

    d.update(_ + 1)

    assert(s.tryNow() == Failure(err1))
    assert(d.tryNow() == Failure(err1))

    // Remember, a Var without a listener does emit its errors into "unhandled"
    errorEffects shouldBe mutable.Buffer(
      Effect("unhandled", VarError("Unable to update a failed Var. Consider Var#tryUpdate instead.", cause = Some(err1)))
    )
    errorEffects.clear()

    // -- Reset

    s.set(Form(20))

    assert(s.tryNow() == Success(Form(20)))
    assert(d.tryNow() == Success(20))

    // -- Set error on the derived var

    d.setError(err1)

    assert(s.tryNow() == Failure(err1))
    assert(d.tryNow() == Failure(err1))

    assert(errorEffects.toList == List(
      Effect("unhandled", err1),
      Effect("unhandled", err1) // two observers (one built into the derived var) – two errors
    ))

    errorEffects.clear()

    // -- Update the error in the parent

    s.tryUpdate(_ => Failure(err2))

    assert(s.tryNow() == Failure(err2))
    assert(d.tryNow() == Failure(err2))

    assert(errorEffects.toList == List(
      Effect("unhandled", err2),
      Effect("unhandled", err2) // two observers (one built into the derived var) – two errors
    ))

    errorEffects.clear()

    // -- Update the error in the derived var

    // Ideally, this would probably replace err2 with err1 in both vars. But zooming out
    // requires the parent's value, and it doesn't have one. Perhaps we could have a
    // separate channel for zooming out errors, but it's not clear what the API would be.

    d.tryUpdate(_ => Failure(err1))

    withClue("[known limitation] ") {
      assert(s.tryNow() == Failure(err2))
      assert(d.tryNow() == Failure(err2))

      assert(errorEffects.toList == List(
        Effect("unhandled", VarError("Unable to zoom out of derived var when the parent var is failed.", Some(err2)))
      ))
    }

    errorEffects.clear()
  }

  it("asymmetric derived vars") {

    val varOwner = new TestableOwner

    val s = Var(Form(10))
    val d1 = s.zoomStrict(_.int)((f, int) => f.copy(int = 100 + int))(varOwner)
    val d2 = s.zoomStrict(_.int + 100)((f, int) => f.copy(int = int))(varOwner)

    val err1 = new Exception("Error: err1")

    assert(s.tryNow() == Success(Form(10)))
    assert(s.now() == Form(10))
    assert(s.signal.now() == Form(10))

    assert(d1.tryNow() == Success(10))
    assert(d1.now() == 10)
    assert(d1.signal.now() == 10)

    assert(d2.tryNow() == Success(110))
    assert(d2.now() == 110)
    assert(d2.signal.now() == 110)

    // -- Update parent var

    s.set(Form(20))

    assert(s.tryNow() == Success(Form(20)))
    assert(s.now() == Form(20))
    assert(s.signal.now() == Form(20))

    assert(d1.tryNow() == Success(20))
    assert(d1.now() == 20)
    assert(d1.signal.now() == 20)

    assert(d2.tryNow() == Success(120))
    assert(d2.now() == 120)
    assert(d2.signal.now() == 120)

    // -- Update derived var with misaligned zoomOut

    d1.set(30)

    assert(s.tryNow() == Success(Form(130)))
    assert(s.now() == Form(130))
    assert(s.signal.now() == Form(130))

    assert(d1.tryNow() == Success(130))
    assert(d1.now() == 130)
    assert(d1.signal.now() == 130)

    assert(d2.tryNow() == Success(230))
    assert(d2.now() == 230)
    assert(d2.signal.now() == 230)

    // -- Reset

    s.set(Form(20))

    assert(s.tryNow() == Success(Form(20)))
    assert(s.now() == Form(20))
    assert(s.signal.now() == Form(20))

    assert(d1.tryNow() == Success(20))
    assert(d1.now() == 20)
    assert(d1.signal.now() == 20)

    assert(d2.tryNow() == Success(120))
    assert(d2.now() == 120)
    assert(d2.signal.now() == 120)

    // -- Update derived var with misaligned zoomIn

    d2.set(40)

    assert(s.tryNow() == Success(Form(40)))
    assert(s.now() == Form(40))
    assert(s.signal.now() == Form(40))

    assert(d1.tryNow() == Success(40))
    assert(d1.now() == 40)
    assert(d1.signal.now() == 40)

    assert(d2.tryNow() == Success(140))
    assert(d2.now() == 140)
    assert(d2.signal.now() == 140)

  }

  it("zoomStrict is distinct by default, for both reads and writes") {

    case class Person(name: String, age: Int)

    val owner = new TestableOwner

    val parentEffects = mutable.Buffer[Person]()
    val nameEffects = mutable.Buffer[String]()

    val parentVar = Var(Person("Alice", 20))
    val nameVar = parentVar.zoomStrict(_.name)((p, name) => p.copy(name = name))(owner)

    parentVar.signal.foreach(parentEffects += _)(owner)
    nameVar.signal.foreach(nameEffects += _)(owner)

    assert(parentEffects.toList == List(Person("Alice", 20)))
    assert(nameEffects.toList == List("Alice"))
    parentEffects.clear()
    nameEffects.clear()

    // -- Updating other fields does not trigger the zoomed var

    parentVar.update(_.copy(age = 21))

    assert(parentEffects.toList == List(Person("Alice", 21)))
    assert(nameEffects.toList == Nil)
    parentEffects.clear()

    // -- Updating the zoomed-in field triggers both

    parentVar.update(_.copy(name = "Bob"))

    assert(parentEffects.toList == List(Person("Bob", 21)))
    assert(nameEffects.toList == List("Bob"))
    parentEffects.clear()
    nameEffects.clear()

    // -- Writing the same value into the zoomed var does not update the parent var

    nameVar.set("Bob")

    assert(parentEffects.toList == Nil)
    assert(nameEffects.toList == Nil)

    // -- Writing a new value into the zoomed var updates both

    nameVar.set("Carol")

    assert(parentEffects.toList == List(Person("Carol", 21)))
    assert(nameEffects.toList == List("Carol"))
    parentEffects.clear()
    nameEffects.clear()

    // -- Errors are not distinct-ed by default

    val err = new Exception("err")

    parentVar.setError(err)
    parentVar.setError(err)

    // Each error goes to both foreach observers, plus the zoomed var's own owner-held Observer.empty
    assert(errorEffects.toList == List.fill(6)(Effect("unhandled", err)))
    errorEffects.clear()

    assert(nameVar.tryNow() == Failure(err))
    assert(parentEffects.toList == Nil)
    assert(nameEffects.toList == Nil)

    owner.killSubscriptions()
  }

  it("zoomStrict with distinctOp = identity emits and writes everything") {

    case class State(items: mutable.Buffer[Int], counter: Int)

    val owner = new TestableOwner

    val itemsEffects = mutable.Buffer[List[Int]]()
    val distinctItemsEffects = mutable.Buffer[List[Int]]()

    val parentVar = Var(State(mutable.Buffer(1, 2), counter = 0))

    // #Note: Scala 2 needs the explicit type param to infer distinctOp's type
    val itemsVar = parentVar.zoomStrict[mutable.Buffer[Int]](_.items, distinctOp = identity)((s, items) => s.copy(items = items))(owner)
    val distinctItemsVar = parentVar.zoomStrict(_.items)((s, items) => s.copy(items = items))(owner)

    itemsVar.signal.foreach(itemsEffects += _.toList)(owner)
    distinctItemsVar.signal.foreach(distinctItemsEffects += _.toList)(owner)

    itemsEffects.clear()
    distinctItemsEffects.clear()

    // -- Reads

    parentVar.update(_.copy(counter = 1))

    assert(itemsEffects.toList == List(List(1, 2)))
    assert(distinctItemsEffects.toList == Nil) // same instance, filtered out
    itemsEffects.clear()

    // -- Writes: in-place mutation, written back into the var

    itemsVar.update { items => items += 3; items }

    assert(itemsEffects.toList == List(List(1, 2, 3)))
    assert(distinctItemsEffects.toList == Nil) // same instance, filtered out
    itemsEffects.clear()

    distinctItemsVar.update { items => items += 4; items }

    assert(parentVar.now().items.toList == List(1, 2, 3, 4)) // mutated in place
    assert(itemsEffects.toList == Nil) // but the write was filtered out, so parent did not emit
    assert(distinctItemsEffects.toList == Nil)

    owner.killSubscriptions()
  }

  it("zoomStrict with throwing distinctOp writes the error into the parent var") {

    case class Person(name: String)

    val owner = new TestableOwner

    val parentVar = Var(Person("Alice"))
    val err = new Exception("bad key")

    val nameVar = parentVar.zoomStrict[String](
      _.name,
      distinctOp = _.distinctBy(name => if (name.isEmpty) throw err else name)
    ) {
      (p, name) => p.copy(name = name)
    }(owner)

    nameVar.set("")

    assert(parentVar.tryNow() == Failure(err))
    assert(nameVar.tryNow() == Failure(err))

    // The error reaches the owner-held Observer.empty of nameVar, which reports it as unhandled
    assert(errorEffects.toList == List(Effect("unhandled", err)))
    errorEffects.clear()

    owner.killSubscriptions()
  }
}
