package com.raquo.airstream.state

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{AirstreamError, Observer}
import com.raquo.airstream.core.AirstreamError.VarError
import com.raquo.airstream.fixtures.{Effect, TestableOwner}
import org.scalatest.BeforeAndAfter

import scala.collection.mutable
import scala.util.{Failure, Success}

class LazyDerivedVarSpec extends UnitSpec with BeforeAndAfter {

  case class Form(int: Int)

  case class MetaForm(form: Form)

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

  it("lazy eval") {

    val effects: mutable.Buffer[String] = mutable.Buffer()

    val s = Var(Form(10))
    val d = s.zoom[Int](
      in = form => {
        effects += s"zoomIn-${form.int}"
        form.int
      }
    )(
      out = (form, int) => {
        val newForm = form.copy(int = int)
        effects += s"zoomOut-${newForm}"
        newForm
      }
    )

    assert(effects.toList == Nil)

    // --

    assert(s.tryNow() == Success(Form(10)))
    assert(s.now() == Form(10))
    assert(s.signal.now() == Form(10))

    assert(effects.toList == Nil)

    assert(d.tryNow() == Success(10))
    assert(d.now() == 10)
    assert(d.signal.now() == 10)

    assert(effects.toList == List(
      "zoomIn-10"
    ))
    effects.clear()

    // --

    d.writer.onNext(20)

    assert(effects.toList == List(
      "zoomOut-Form(20)"
    ))
    effects.clear()

    assert(s.tryNow() == Success(Form(20)))
    assert(s.now() == Form(20))
    assert(s.signal.now() == Form(20))

    assert(effects.toList == Nil)

    assert(d.tryNow() == Success(20))
    assert(d.now() == 20)
    assert(d.signal.now() == 20)

    // #TODO We evaluate zoomIn when accessing d.tryNow(),
    //  even though we set the value of `d` directly, because
    //  setting the value on `d` actually sets the value on its
    //  parent `s`, and we need to derive `d`'s value from the
    //  value of `s`... even when the value of `s` is coming from
    //  `d` in the first place.
    //  This "zoomIn-20" calculation is redundant and thus undesirable,
    //  but I don't see an elegant way to fix it. zoomPure is
    //  supposed to be pure, so it's not a big deal I think.
    withClue("[known limitation] ") {
      assert(effects.toList == List(
        "zoomIn-20"
      ))
    }
    effects.clear()

    // --

    d.update(_ + 1)

    assert(effects.toList == List(
      "zoomOut-Form(21)"
    ))
    effects.clear()

    assert(s.now() == Form(21))
    assert(s.signal.now() == Form(21))

    assert(effects.toList == Nil)

    assert(d.now() == 21)
    assert(d.signal.now() == 21)

    withClue("[known limitation] ") {
      assert(effects.toList == List(
        "zoomIn-21" // #TODO this one is also undesirable, see TODO comment above.
      ))
    }
    effects.clear()

    // --

    d.tryUpdate(currTry => currTry.map(_ + 1))

    assert(effects.toList == List(
      "zoomOut-Form(22)"
    ))
    effects.clear()

    assert(s.now() == Form(22))
    assert(s.signal.now() == Form(22))

    assert(effects.toList == Nil)

    assert(d.now() == 22)
    assert(d.signal.now() == 22)

    withClue("[known limitation] ") {
      assert(effects.toList == List(
        "zoomIn-22" // #TODO this one is also undesirable, see TODO comment above.
      ))
    }
    effects.clear()

    // --

    s.writer.onNext(Form(30))

    assert(s.tryNow() == Success(Form(30)))
    assert(s.now() == Form(30))
    assert(s.signal.now() == Form(30))

    assert(effects.toList == Nil)

    assert(d.tryNow() == Success(30))
    assert(d.now() == 30)
    assert(d.signal.now() == 30)

    assert(effects.toList == List(
      "zoomIn-30"
    ))
    effects.clear()

    // --

    s.update(f => f.copy(int = f.int + 1))

    assert(s.tryNow() == Success(Form(31)))
    assert(s.now() == Form(31))
    assert(s.signal.now() == Form(31))

    assert(effects.toList == Nil)

    assert(d.tryNow() == Success(31))
    assert(d.now() == 31)
    assert(d.signal.now() == 31)

    assert(effects.toList == List(
      "zoomIn-31"
    ))
    effects.clear()

    // --

    s.tryUpdate(currTry => currTry.map(f => f.copy(int = f.int + 1)))

    assert(s.now() == Form(32))
    assert(s.signal.now() == Form(32))

    assert(effects.toList == Nil)

    assert(d.now() == 32)
    assert(d.signal.now() == 32)

    assert(effects.toList == List(
      "zoomIn-32"
    ))
    effects.clear()
  }

  it("laziness, updates and errors") {

    // val varOwner = new TestableOwner
    val obsOwner = new TestableOwner

    // val s = Var(Form(10))
    // val d = s.zoomPure(_.int)((f, int) => f.copy(int = int))

    val effects: mutable.Buffer[String] = mutable.Buffer()

    val s = Var(Form(10))
    val d = s.zoom[Int](
      in = form => {
        effects += s"zoomIn-${form.int}"
        form.int
      }
    )(
      out = (form, int) => {
        val newForm = form.copy(int = int)
        effects += s"zoomOut-${newForm}"
        newForm
      }
    )

    val err1 = new Exception("Error: err1")

    assert(s.tryNow() == Success(Form(10)))
    assert(s.now() == Form(10))
    assert(s.signal.now() == Form(10))

    assert(effects.toList == Nil)

    assert(d.tryNow() == Success(10))
    assert(d.now() == 10)
    assert(d.signal.now() == 10)

    assert(effects.toList == List(
      "zoomIn-10"
    ))
    effects.clear()

    // -- Errors propagate

    s.setTry(Failure(err1))

    assert(s.tryNow() == Failure(err1))
    assert(d.tryNow() == Failure(err1))

    assert(effects.toList == Nil)

    assert(errorEffects.toList == Nil)

    // assert(errorEffects.toList == List(
    //   Effect("unhandled", err1)
    // ))
    //
    // errorEffects.clear()

    // -- Can't update a failed var

    d.update(_ + 1)

    assert(s.tryNow() == Failure(err1))
    assert(d.tryNow() == Failure(err1))

    assert(effects.toList == Nil)

    // Remember, a Var without a listener does emit its errors into "unhandled"
    errorEffects shouldBe mutable.Buffer(
      Effect("unhandled", VarError("Unable to update a failed Var. Consider Var#tryUpdate instead.", cause = Some(err1)))
    )
    errorEffects.clear()

    // -- Restore normality

    s.set(Form(0))

    assert(s.tryNow() == Success(Form(0)))

    assert(effects.toList == Nil)

    assert(d.tryNow() == Success(0))

    assert(effects.toList == List(
      "zoomIn-0"
    ))
    effects.clear()

    // -- Can't update the same underlying var twice

    Var.set(
      s -> Form(1),
      d -> 2
    )
    assert(effects.toList == Nil)
    errorEffects shouldBe mutable.Buffer(
      Effect("unhandled", VarError("Unable to Var.{set,setTry}: the provided list of vars has duplicates. You can't make an observable emit more than one event per transaction.", cause = None))
    )
    errorEffects.clear()

    // -- Update again

    d.set(1)

    assert(s.tryNow() == Success(Form(1)))
    assert(s.now() == Form(1))
    assert(s.signal.now() == Form(1))

    assert(effects.toList == List(
      "zoomOut-Form(1)"
    ))
    effects.clear()

    assert(d.tryNow() == Success(1))
    assert(d.now() == 1)
    assert(d.signal.now() == 1)

    assert(effects.toList == List(
      "zoomIn-1"
    ))
    effects.clear()

    // --

    val obs = Observer[Int](v => effects += s"obs-$v")

    d.signal.addObserver(obs)(obsOwner)

    assert(effects.toList == List("obs-1"))
    effects.clear()

    // --

    // Derived var is still active because of obsOwner.
    // This is consistent with StrictSignal behaviour.
    // DerivedVar behaves similarly if its owner is killed.

    d.set(2)

    assert(effects.toList == List(
      "zoomOut-Form(2)",
      "zoomIn-2",
      "obs-2"
    ))
    effects.clear()

    assert(s.tryNow() == Success(Form(2)))
    assert(s.now() == Form(2))
    assert(s.signal.now() == Form(2))

    assert(d.tryNow() == Success(2))
    assert(d.now() == 2)
    assert(d.signal.now() == 2)

    assert(effects.toList == Nil)

    // --

    obsOwner.killSubscriptions()

    assert(effects.isEmpty)

    // Now the derived var is killed

    // --

    d.set(34)

    // This is intentional: unlike DerivedVar, we can update LazyDerivedVar even if it
    // has no observers. DerivedVar reports an error in this case.
    assert(effects.toList == List(
      "zoomOut-Form(34)"
    ))
    effects.clear()

    assert(s.now() == Form(34))
    assert(s.signal.now() == Form(34))

    assert(effects.isEmpty)

    assert(d.now() == 34)
    assert(d.signal.now() == 34)

    assert(effects.toList == List(
      "zoomIn-34"
    ))
    effects.clear()

    assert(effects.isEmpty)
    assert(errorEffects.isEmpty)
  }

  it("nested lazy + lazy") {

    val effects: mutable.Buffer[String] = mutable.Buffer()

    val s = Var(MetaForm(Form(10)))

    val d1 = s.zoom(
      in = metaForm => {
        effects += s"d1.zoomIn-${metaForm.form}"
        metaForm.form
      }
    )(
      out = (metaForm, form) => {
        val newForm = metaForm.copy(form = form)
        effects += s"d1.zoomOut-${newForm}"
        newForm
      }
    )

    val d2 = d1.zoom(
      in = form => {
        effects += s"d2.zoomIn-${form.int}"
        form.int
      }
    )(
      out = (form, int) => {
        val newForm = form.copy(int = int)
        effects += s"d2.zoomOut-${newForm}"
        newForm
      }
    )

    assert(effects.toList == Nil)

    // --

    assert(s.tryNow() == Success(MetaForm(Form(10))))
    assert(s.now() == MetaForm(Form(10)))
    assert(s.signal.now() == MetaForm(Form(10)))

    assert(effects.toList == Nil)

    assert(d1.tryNow() == Success(Form(10)))
    assert(d1.now() == Form(10))
    assert(d1.signal.now() == Form(10))

    assert(effects.toList == List(
      "d1.zoomIn-Form(10)"
    ))
    effects.clear()

    assert(d2.tryNow() == Success(10))
    assert(d2.now() == 10)
    assert(d2.signal.now() == 10)

    assert(effects.toList == List(
      "d2.zoomIn-10"
    ))
    effects.clear()

    // --

    d2.set(20)

    assert(effects.toList == List(
      "d2.zoomOut-Form(20)",
      "d1.zoomOut-MetaForm(Form(20))"
    ))
    effects.clear()

    assert(s.tryNow() == Success(MetaForm(Form(20))))
    assert(s.now() == MetaForm(Form(20)))
    assert(s.signal.now() == MetaForm(Form(20)))

    assert(effects.toList == Nil)

    assert(d1.tryNow() == Success(Form(20)))
    assert(d1.now() == Form(20))
    assert(d1.signal.now() == Form(20))

    assert(effects.toList == List(
      "d1.zoomIn-Form(20)"
    ))
    effects.clear()

    assert(d2.tryNow() == Success(20))
    assert(d2.now() == 20)
    assert(d2.signal.now() == 20)

    assert(effects.toList == List(
      "d2.zoomIn-20"
    ))
    effects.clear()

    // --

    d1.set(Form(30))

    assert(effects.toList == List(
      "d1.zoomOut-MetaForm(Form(30))"
    ))
    effects.clear()

    assert(s.tryNow() == Success(MetaForm(Form(30))))
    assert(s.now() == MetaForm(Form(30)))
    assert(s.signal.now() == MetaForm(Form(30)))

    assert(effects.toList == Nil)

    assert(d1.tryNow() == Success(Form(30)))
    assert(d1.now() == Form(30))
    assert(d1.signal.now() == Form(30))

    assert(effects.toList == List(
      "d1.zoomIn-Form(30)"
    ))
    effects.clear()

    assert(d2.tryNow() == Success(30))
    assert(d2.now() == 30)
    assert(d2.signal.now() == 30)

    assert(effects.toList == List(
      "d2.zoomIn-30"
    ))
    effects.clear()
  }

  it("nested lazy + strict") {

    val d2Owner = new TestableOwner

    val effects: mutable.Buffer[String] = mutable.Buffer()

    val s = Var(MetaForm(Form(10)))

    val d1 = s.zoom(
      in = metaForm => {
        effects += s"d1.zoomIn-${metaForm.form}"
        metaForm.form
      }
    )(
      out = (metaForm, form) => {
        val newForm = metaForm.copy(form = form)
        effects += s"d1.zoomOut-${newForm}"
        newForm
      }
    )

    val d2 = d1.zoomStrict(
      in = form => {
        effects += s"d2.zoomIn-${form.int}"
        form.int
      }
    )(
      out = (form, int) => {
        val newForm = form.copy(int = int)
        effects += s"d2.zoomOut-${newForm}"
        newForm
      }
    )(d2Owner)

    assert(effects.toList == List(
      "d1.zoomIn-Form(10)",
      "d2.zoomIn-10"
    ))
    effects.clear()

    // --

    assert(s.tryNow() == Success(MetaForm(Form(10))))
    assert(s.now() == MetaForm(Form(10)))
    assert(s.signal.now() == MetaForm(Form(10)))

    assert(d1.tryNow() == Success(Form(10)))
    assert(d1.now() == Form(10))
    assert(d1.signal.now() == Form(10))

    assert(d2.tryNow() == Success(10))
    assert(d2.now() == 10)
    assert(d2.signal.now() == 10)

    assert(effects.toList == Nil)

    // --

    d2.set(20)

    assert(effects.toList == List(
      "d2.zoomOut-Form(20)",
      "d1.zoomOut-MetaForm(Form(20))",
      "d1.zoomIn-Form(20)",
      "d2.zoomIn-20"
    ))
    effects.clear()

    assert(s.tryNow() == Success(MetaForm(Form(20))))
    assert(s.now() == MetaForm(Form(20)))
    assert(s.signal.now() == MetaForm(Form(20)))

    assert(d1.tryNow() == Success(Form(20)))
    assert(d1.now() == Form(20))
    assert(d1.signal.now() == Form(20))

    assert(d2.tryNow() == Success(20))
    assert(d2.now() == 20)
    assert(d2.signal.now() == 20)

    assert(effects.toList == Nil)

    // --

    d1.set(Form(30))

    assert(effects.toList == List(
      "d1.zoomOut-MetaForm(Form(30))",
      "d1.zoomIn-Form(30)",
      "d2.zoomIn-30"
    ))
    effects.clear()

    assert(s.tryNow() == Success(MetaForm(Form(30))))
    assert(s.now() == MetaForm(Form(30)))
    assert(s.signal.now() == MetaForm(Form(30)))

    assert(d1.tryNow() == Success(Form(30)))
    assert(d1.now() == Form(30))
    assert(d1.signal.now() == Form(30))

    assert(d2.tryNow() == Success(30))
    assert(d2.now() == 30)
    assert(d2.signal.now() == 30)

    assert(effects.toList == Nil)
  }

  it("nested strict + lazy") {

    val d1Owner = new TestableOwner

    val effects: mutable.Buffer[String] = mutable.Buffer()

    val s = Var(MetaForm(Form(10)))

    val d1 = s.zoomStrict(
      in = metaForm => {
        effects += s"d1.zoomIn-${metaForm.form}"
        metaForm.form
      }
    )(
      out = (metaForm, form) => {
        val newForm = metaForm.copy(form = form)
        effects += s"d1.zoomOut-${newForm}"
        newForm
      }
    )(d1Owner)

    val d2 = d1.zoom(
      in = form => {
        effects += s"d2.zoomIn-${form.int}"
        form.int
      }
    )(
      out = (form, int) => {
        val newForm = form.copy(int = int)
        effects += s"d2.zoomOut-${newForm}"
        newForm
      }
    )

    assert(effects.toList == List(
      "d1.zoomIn-Form(10)"
    ))
    effects.clear()

    // --

    assert(s.tryNow() == Success(MetaForm(Form(10))))
    assert(s.now() == MetaForm(Form(10)))
    assert(s.signal.now() == MetaForm(Form(10)))

    assert(d1.tryNow() == Success(Form(10)))
    assert(d1.now() == Form(10))
    assert(d1.signal.now() == Form(10))

    assert(effects.toList == Nil)

    assert(d2.tryNow() == Success(10))
    assert(d2.now() == 10)
    assert(d2.signal.now() == 10)

    assert(effects.toList == List(
      "d2.zoomIn-10"
    ))
    effects.clear()

    // --

    d2.set(20)

    assert(effects.toList == List(
      "d2.zoomOut-Form(20)",
      "d1.zoomOut-MetaForm(Form(20))",
      "d1.zoomIn-Form(20)"
    ))
    effects.clear()

    assert(s.tryNow() == Success(MetaForm(Form(20))))
    assert(s.now() == MetaForm(Form(20)))
    assert(s.signal.now() == MetaForm(Form(20)))

    assert(d1.tryNow() == Success(Form(20)))
    assert(d1.now() == Form(20))
    assert(d1.signal.now() == Form(20))

    assert(effects.toList == Nil)

    assert(d2.tryNow() == Success(20))
    assert(d2.now() == 20)
    assert(d2.signal.now() == 20)

    assert(effects.toList == List(
      "d2.zoomIn-20"
    ))
    effects.clear()

    // --

    d1.set(Form(30))

    assert(effects.toList == List(
      "d1.zoomOut-MetaForm(Form(30))",
      "d1.zoomIn-Form(30)"
    ))
    effects.clear()

    assert(s.tryNow() == Success(MetaForm(Form(30))))
    assert(s.now() == MetaForm(Form(30)))
    assert(s.signal.now() == MetaForm(Form(30)))

    assert(d1.tryNow() == Success(Form(30)))
    assert(d1.now() == Form(30))
    assert(d1.signal.now() == Form(30))

    assert(effects.toList == Nil)

    assert(d2.tryNow() == Success(30))
    assert(d2.now() == 30)
    assert(d2.signal.now() == 30)

    assert(effects.toList == List(
      "d2.zoomIn-30"
    ))
    effects.clear()
  }

  it("signal does not glitch") {

    val owner = new TestableOwner

    val effects = mutable.Buffer[Effect[Int]]()

    val s = Var(Form(1))
    val d = s.zoom(_.int)((f, v) => f.copy(int = v))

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

    // --

    s.set(Form(2))

    assert(s.tryNow() == Success(Form(2)))
    assert(s.now() == Form(2))
    assert(s.signal.now() == Form(2))

    assert(d.tryNow() == Success(2))
    assert(d.now() == 2)
    assert(d.signal.now() == 2)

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

    effects.clear()

    // --

    d.set(4)

    assert(effects.toList == List(
      Effect("source-obs", 4),
      Effect("derived-obs", 4),
      Effect("combined-obs", 4004)
    ))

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

    val obsOwner = new TestableOwner

    val s = Var(Form(10))
    val d = s.zoom(_.int)((f, int) => f.copy(int = int))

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
    ))

    errorEffects.clear()

    // -- Update the error in the parent

    s.tryUpdate(_ => Failure(err2))

    assert(s.tryNow() == Failure(err2))
    assert(d.tryNow() == Failure(err2))

    assert(errorEffects.toList == List(
      Effect("unhandled", err2)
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
        Effect("unhandled", VarError("Unable to zoom out of lazy derived var when the parent var is failed.", Some(err2)))
      ))
    }

    errorEffects.clear()
  }

  it("asymmetric derived vars") {

    val s = Var(Form(10))
    val d1 = s.zoom(_.int)((f, int) => f.copy(int = 100 + int))
    val d2 = s.zoom(_.int + 100)((f, int) => f.copy(int = int))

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

  it("zoom is distinct by default, for both reads and writes") {

    case class Person(name: String, age: Int)

    val owner = new TestableOwner

    val parentEffects = mutable.Buffer[Person]()
    val nameEffects = mutable.Buffer[String]()

    val parentVar = Var(Person("Alice", 20))
    val nameVar = parentVar.zoom(_.name)((p, name) => p.copy(name = name))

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

    // -- Setting the same value into the parent does not trigger the zoomed var

    parentVar.set(Person("Alice", 21))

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

    assert(parentVar.now() == Person("Carol", 21))
    assert(nameVar.now() == "Carol")

    // -- Errors are not distinct-ed by default

    val err = new Exception("err")

    nameVar.setError(err)
    assert(parentVar.tryNow() == Failure(err))
    assert(nameVar.tryNow() == Failure(err))

    // The error goes through to both signals' (foreach) observers, which report it as unhandled
    assert(errorEffects.toList == List.fill(2)(Effect("unhandled", err)))
    errorEffects.clear()

    // Same error again – not filtered out by distinct
    parentVar.setError(err)
    assert(errorEffects.toList == List.fill(2)(Effect("unhandled", err)))
    errorEffects.clear()

    assert(parentEffects.toList == Nil)
    assert(nameEffects.toList == Nil)

    owner.killSubscriptions()
  }

  it("zoom with custom distinctOp") {

    case class Person(name: String, age: Int)

    val owner = new TestableOwner

    val parentEffects = mutable.Buffer[Person]()
    val nameEffects = mutable.Buffer[String]()

    val parentVar = Var(Person("Alice", 20))
    // #Note: Scala 2 needs the explicit type param to infer distinctOp lambda's type
    val nameVar = parentVar.zoom[String](
      _.name,
      distinctOp = _.distinctBy(_.toLowerCase)
    ) {
      (p, name) => p.copy(name = name)
    }

    parentVar.signal.foreach(parentEffects += _)(owner)
    nameVar.signal.foreach(nameEffects += _)(owner)

    parentEffects.clear()
    nameEffects.clear()

    // -- Reads

    parentVar.update(_.copy(name = "ALICE"))

    assert(parentEffects.toList == List(Person("ALICE", 20)))
    assert(nameEffects.toList == Nil)
    parentEffects.clear()

    // -- Writes

    nameVar.set("alice")

    assert(parentEffects.toList == Nil)
    assert(nameEffects.toList == Nil)

    nameVar.set("Bob")

    assert(parentEffects.toList == List(Person("Bob", 20)))
    assert(nameEffects.toList == List("Bob"))

    owner.killSubscriptions()
  }

  it("zoom with distinctOp = identity emits and writes everything") {

    // This is how you'd zoom into mutable values that are updated in-place.

    case class State(items: mutable.Buffer[Int], counter: Int)

    val owner = new TestableOwner

    val parentEffects = mutable.Buffer[Int]()
    val itemsEffects = mutable.Buffer[List[Int]]()
    val distinctItemsEffects = mutable.Buffer[List[Int]]()

    val parentVar = Var(State(mutable.Buffer(1, 2), counter = 0))

    val distinctItemsVar = parentVar.zoom(_.items)((s, items) => s.copy(items = items))
    val itemsVar = parentVar.zoom[mutable.Buffer[Int]](_.items, distinctOp = identity)((s, items) => s.copy(items = items))

    parentVar.signal.foreach(s => parentEffects += s.counter)(owner)
    itemsVar.signal.foreach(itemsEffects += _.toList)(owner)
    distinctItemsVar.signal.foreach(distinctItemsEffects += _.toList)(owner)

    parentEffects.clear()
    itemsEffects.clear()
    distinctItemsEffects.clear()

    // -- Reads

    parentVar.update(_.copy(counter = 1))

    assert(parentEffects.toList == List(1))
    assert(itemsEffects.toList == List(List(1, 2)))
    assert(distinctItemsEffects.toList == Nil) // same instance, filtered out
    parentEffects.clear()
    itemsEffects.clear()

    // -- Writes: in-place mutation, written back into the var

    itemsVar.update { items => items += 3; items }

    assert(parentEffects.toList == List(1))
    assert(itemsEffects.toList == List(List(1, 2, 3)))

    // The default distinct filters out in-place updates, because the value
    // is always the same instance, so it's always equal to itself.
    assert(distinctItemsEffects.toList == Nil)
    distinctItemsVar.update { items => items += 4; items }
    assert(distinctItemsEffects.toList == Nil)
    assert(parentVar.now().items.toList == List(1, 2, 3, 4)) // mutated, but parent was not notified
    assert(parentEffects.toList == List(1))

    owner.killSubscriptions()
  }

  it("zoom into elements of a Var of mutable Buffer") {

    // The default distinct works fine here: it compares the zoomed-in
    // (immutable) elements, not the mutable buffer itself.

    val owner = new TestableOwner

    val parentEffects = mutable.Buffer[List[Int]]()
    val firstEffects = mutable.Buffer[Int]()

    val itemsVar = Var(mutable.Buffer(1, 2, 3))
    val firstVar = itemsVar.zoom(_.head) { (items, v) =>
      items(0) = v
      items
    }

    itemsVar.signal.foreach(parentEffects += _.toList)(owner)
    firstVar.signal.foreach(firstEffects += _)(owner)

    assert(parentEffects.toList == List(List(1, 2, 3)))
    assert(firstEffects.toList == List(1))
    parentEffects.clear()
    firstEffects.clear()

    // -- In-place update of the zoomed-in element

    itemsVar.update { items => items(0) = 10; items }

    assert(parentEffects.toList == List(List(10, 2, 3)))
    assert(firstEffects.toList == List(10))
    parentEffects.clear()
    firstEffects.clear()

    // -- In-place update of another element

    itemsVar.update { items => items(1) = 20; items }

    assert(parentEffects.toList == List(List(10, 20, 3)))
    assert(firstEffects.toList == Nil)
    parentEffects.clear()

    // -- Write into the zoomed var

    firstVar.set(30)

    assert(parentEffects.toList == List(List(30, 20, 3)))
    assert(firstEffects.toList == List(30))
    parentEffects.clear()
    firstEffects.clear()

    // -- Write the same value into the zoomed var

    firstVar.set(30)

    assert(parentEffects.toList == Nil)
    assert(firstEffects.toList == Nil)

    owner.killSubscriptions()
  }

  it("zoom into keys of a Var of mutable Map") {

    // The default distinct works fine here: it compares the zoomed-in
    // (immutable) values, not the mutable map itself.

    val owner = new TestableOwner

    val parentEffects = mutable.Buffer[Map[String, Int]]()
    val aEffects = mutable.Buffer[Option[Int]]()

    val mapVar = Var(mutable.Map("a" -> 1, "b" -> 2))
    val aVar = mapVar.zoom(_.get("a")) { (m, maybeV) =>
      maybeV match {
        case Some(v) => m.update("a", v)
        case None => m.remove("a")
      }
      m
    }

    mapVar.signal.foreach(parentEffects += _.toMap)(owner)
    aVar.signal.foreach(aEffects += _)(owner)

    assert(parentEffects.toList == List(Map("a" -> 1, "b" -> 2)))
    assert(aEffects.toList == List(Some(1)))
    parentEffects.clear()
    aEffects.clear()

    // -- In-place update of the zoomed-in key

    mapVar.update { m => m.update("a", 10); m }

    assert(parentEffects.toList == List(Map("a" -> 10, "b" -> 2)))
    assert(aEffects.toList == List(Some(10)))
    parentEffects.clear()
    aEffects.clear()

    // -- In-place update of another key

    mapVar.update { m => m.update("b", 20); m }

    assert(parentEffects.toList == List(Map("a" -> 10, "b" -> 20)))
    assert(aEffects.toList == Nil)
    parentEffects.clear()

    // -- Write into the zoomed var

    aVar.set(None)

    assert(parentEffects.toList == List(Map("b" -> 20)))
    assert(aEffects.toList == List(None))
    parentEffects.clear()
    aEffects.clear()

    // -- Write the same value into the zoomed var

    aVar.set(None)

    assert(parentEffects.toList == Nil)
    assert(aEffects.toList == Nil)

    // --

    aVar.set(Some(30))

    assert(parentEffects.toList == List(Map("a" -> 30, "b" -> 20)))
    assert(aEffects.toList == List(Some(30)))

    owner.killSubscriptions()
  }

  it("zoomNoDistinct into a bundle of mutable Maps") {

    case class Bundle(
      names: mutable.Map[Int, String],
      scores: mutable.Map[Int, Int]
    )

    val owner = new TestableOwner

    val bundleEffects = mutable.Buffer[(Map[Int, String], Map[Int, Int])]()
    val namesEffects = mutable.Buffer[Map[Int, String]]()
    val name1Effects = mutable.Buffer[Option[String]]()
    val scoresEffects = mutable.Buffer[Map[Int, Int]]()
    val distinctNamesEffects = mutable.Buffer[Map[Int, String]]()
    val distinctName1Effects = mutable.Buffer[Option[String]]()

    def clearEffects(): Unit = {
      bundleEffects.clear()
      namesEffects.clear()
      name1Effects.clear()
      scoresEffects.clear()
      distinctNamesEffects.clear()
      distinctName1Effects.clear()
    }

    def updateName1(names: mutable.Map[Int, String], maybeName: Option[String]): mutable.Map[Int, String] = {
      maybeName match {
        case Some(name) => names.update(1, name)
        case None => names.remove(1)
      }
      names
    }

    val bundleVar = Var(Bundle(
      names = mutable.Map(1 -> "Alice", 2 -> "Bob"),
      scores = mutable.Map(1 -> 10, 2 -> 20)
    ))

    val namesVar = bundleVar.zoomNoDistinct(_.names)((b, names) => b.copy(names = names))
    val scoresVar = bundleVar.zoomNoDistinct(_.scores)((b, scores) => b.copy(scores = scores))

    // Zooming deeper into an immutable value is fine with the default distinct
    val name1Var = namesVar.zoom(_.get(1))(updateName1)

    // For comparison: regular zoom into a mutable Map – does not see in-place updates
    val distinctNamesVar = bundleVar.zoom(_.names)((b, names) => b.copy(names = names))
    val distinctName1Var = distinctNamesVar.zoom(_.get(1))(updateName1)

    bundleVar.signal.foreach(b => bundleEffects += ((b.names.toMap, b.scores.toMap)))(owner)
    namesVar.signal.foreach(namesEffects += _.toMap)(owner)
    name1Var.signal.foreach(name1Effects += _)(owner)
    scoresVar.signal.foreach(scoresEffects += _.toMap)(owner)
    distinctNamesVar.signal.foreach(distinctNamesEffects += _.toMap)(owner)
    distinctName1Var.signal.foreach(distinctName1Effects += _)(owner)

    assert(name1Effects.toList == List(Some("Alice")))
    assert(distinctName1Effects.toList == List(Some("Alice")))
    clearEffects()

    // -- In-place update of names via namesVar

    namesVar.update { names => names.update(1, "Alex"); names }

    assert(bundleEffects.toList == List((Map(1 -> "Alex", 2 -> "Bob"), Map(1 -> 10, 2 -> 20))))
    assert(namesEffects.toList == List(Map(1 -> "Alex", 2 -> "Bob")))
    assert(name1Effects.toList == List(Some("Alex")))
    // No distinct: scoresVar emits on any bundle update, even if scores did not change
    assert(scoresEffects.toList == List(Map(1 -> 10, 2 -> 20)))
    // Regular zoom: in-place update is filtered out, so the nested var is stale too
    assert(distinctNamesEffects.toList == Nil)
    assert(distinctName1Effects.toList == Nil)
    assert(distinctName1Var.now() == Some("Alice")) // stale!
    clearEffects()

    // -- Write via the nested zoomed var

    name1Var.set(Some("Carol"))

    assert(bundleEffects.toList == List((Map(1 -> "Carol", 2 -> "Bob"), Map(1 -> 10, 2 -> 20))))
    assert(namesEffects.toList == List(Map(1 -> "Carol", 2 -> "Bob")))
    assert(name1Effects.toList == List(Some("Carol")))
    assert(scoresEffects.toList == List(Map(1 -> 10, 2 -> 20)))
    assert(distinctNamesEffects.toList == Nil)
    assert(distinctName1Effects.toList == Nil)
    clearEffects()

    // -- Write the same value via the nested zoomed var – filtered by its default distinct

    name1Var.set(Some("Carol"))

    assert(bundleEffects.toList == Nil)
    assert(namesEffects.toList == Nil)
    assert(name1Effects.toList == Nil)

    // -- In-place update of another key in names

    namesVar.update { names => names.update(2, "Bert"); names }

    assert(bundleEffects.toList == List((Map(1 -> "Carol", 2 -> "Bert"), Map(1 -> 10, 2 -> 20))))
    assert(namesEffects.toList == List(Map(1 -> "Carol", 2 -> "Bert")))
    assert(name1Effects.toList == Nil) // name 1 did not change
    clearEffects()

    // -- In-place update of scores via scoresVar

    scoresVar.update { scores => scores.update(1, 100); scores }

    assert(bundleEffects.toList == List((Map(1 -> "Carol", 2 -> "Bert"), Map(1 -> 100, 2 -> 20))))
    assert(scoresEffects.toList == List(Map(1 -> 100, 2 -> 20)))
    assert(namesEffects.toList == List(Map(1 -> "Carol", 2 -> "Bert"))) // No distinct
    assert(name1Effects.toList == Nil)
    clearEffects()

    // -- Remove key via the nested zoomed var

    name1Var.set(None)

    assert(bundleEffects.toList == List((Map(2 -> "Bert"), Map(1 -> 100, 2 -> 20))))
    assert(name1Effects.toList == List(None))
    assert(bundleVar.now().names.toMap == Map(2 -> "Bert"))

    owner.killSubscriptions()
  }
}
