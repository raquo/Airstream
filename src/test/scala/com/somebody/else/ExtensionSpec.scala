package com.somebody.`else`

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.combine.CombineObservable
import com.raquo.airstream.common.{InternalParentObserver, MultiParentSignal, SignalWithSignalParent, SignalWithStreamParent}
import com.raquo.airstream.core.{EventStream, Protected, Signal, Transaction, WritableStream}
import com.raquo.airstream.fixtures.{Log, TestableOwner}
import com.raquo.airstream.state.Var
import com.raquo.ew.JsArray
import com.somebody.`else`.ExtensionSpec.{ExtCombinedSignal, ExtMultiParentSignal, ExtDelayedStream, ExtSignal, ExtSignalFromStream}

import scala.scalajs.js
import scala.util.{Success, Try}

class ExtensionSpec extends UnitSpec {

  it("Allow extension of observables including overriding and accessing all required methods") {
    new ExtSignal[Int, String](Signal.fromValue(0), _.toString)
    new ExtSignalFromStream[Int, String](EventStream.fromValue(0), initial = "", _.toString)
  }

  it("Allow custom observables to check if they're still in the same run") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val stream = new ExtDelayedStream(log)

    val sub1 = stream.addObserver(log.observer("obs1"))
    assert(log.flush() == "will-start-1, start-1")

    val emit1 = stream.emitLater
    emit1("a")
    assert(log.flush() == "obs1: a")

    sub1.kill()
    assert(log.flush() == "stop-1")

    emit1("b")
    assert(log.flush() == "ignored: b")

    stream.addObserver(log.observer("obs2"))
    assert(log.flush() == "will-start-2, start-2")

    // It's running, but it was restarted since then
    emit1("c")
    assert(log.flush() == "ignored: c")

    stream.emitLater("d")
    assert(log.flush() == "obs2: d")

    owner.killSubscriptions()
    assert(log.flush() == "stop-2")
  }

  for ((name, makeSignal, bothUpdated) <- List[(String, JsArray[Signal[Int]] => Signal[Int], String)](
    ("with CombineObservable", new ExtCombinedSignal[Int, Int](_, values => values(0) + values(1)), "obs2: 35"),
    // Emits after each parent, because it doesn't wait for the other one
    ("without CombineObservable", new ExtMultiParentSignal[Int, Int](_, values => values(0) + values(1)), "obs2: 25, obs2: 35")
  )) {
    it(s"Allow extension of MultiParentSignal $name") {
      implicit val owner: TestableOwner = new TestableOwner
      val log = new Log
      val a = Var(1)
      val b = Var(10)
      val signal = makeSignal(JsArray(a.signal, b.signal))

      val sub = signal.addObserver(log.observer("obs1"))
      assert(log.flush() == "obs1: 11")

      a.set(2)
      assert(log.flush() == "obs1: 12")

      sub.kill()
      b.set(20)
      signal.addObserver(log.observer("obs2"))
      assert(log.flush() == "obs2: 22")

      Var.set(a -> 5, b -> 30)
      assert(log.flush() == bothUpdated)
    }
  }
}

object ExtensionSpec {

  class ExtDelayedStream(events: Log) extends WritableStream[String] {

    /** Emits an event, unless the stream was stopped or restarted since it was created */
    var emitLater: String => Unit = _ => ()

    override protected val topoRank: Int = 1

    override protected def onWillStart(): Unit = events += s"will-start-$startIndex"

    override protected def onStart(): Unit = {
      events += s"start-$startIndex"
      val savedStartIndex = startIndex
      emitLater = event => {
        if (!isStopped && startIndex == savedStartIndex) {
          Transaction(fireValue(event, _))
        } else {
          events += s"ignored: $event"
        }
      }
    }

    override protected def onStop(): Unit = events += s"stop-$startIndex"
  }

  class ExtSignal[I, O](
    override protected val parent: Signal[I],
    project: I => O
  ) extends SignalWithSignalParent[I, O] {

    override protected val topoRank: Int = Protected.topoRank(parent) + 1

    override protected def valueFromParent(parentValue: Try[I]): Try[O] = {
      parentValue.map(project)
    }
  }

  class ExtSignalFromStream[I, O](
    override protected val parent: EventStream[I],
    initial: => O,
    project: I => O
  ) extends SignalWithStreamParent[I, O] {

    override protected val topoRank: Int = Protected.topoRank(parent) + 1

    override protected def initialValueFromParent(): Try[O] = Success(initial)

    override protected def nextValueFromParent(parentValue: Try[I]): js.UndefOr[Try[O]] = {
      parentValue.map(project)
    }
  }

  class ExtCombinedSignal[I, O](
    override protected val parents: JsArray[Signal[I]],
    combinator: JsArray[I] => O
  ) extends MultiParentSignal[I, O] with CombineObservable[O] {

    override protected val topoRank: Int = Protected.maxTopoRank(0, parents) + 1

    override protected val parentObservers: JsArray[InternalParentObserver[?]] = {
      parents.map { parent =>
        InternalParentObserver.fromTry[I](parent, (_, trx) => onInputsReady(trx))
      }
    }

    override protected def inputsReady: Boolean = true

    override protected def combinedValue: Try[O] = {
      CombineObservable.jsArrayCombinator(currentParentValues(), combinator)
    }

    override protected def currentValueFromParents(): Try[O] = combinedValue
  }

  /** Emits every time that a parent emits */
  class ExtMultiParentSignal[I, O](
    override protected val parents: JsArray[Signal[I]],
    combinator: JsArray[I] => O
  ) extends MultiParentSignal[I, O] {

    override protected val topoRank: Int = Protected.maxTopoRank(0, parents) + 1

    override protected val parentObservers: JsArray[InternalParentObserver[?]] = {
      parents.map { parent =>
        InternalParentObserver.fromTry[I](parent, (_, trx) => fireTry(currentValueFromParents(), trx))
      }
    }

    override protected def currentValueFromParents(): Try[O] = {
      CombineObservable.jsArrayCombinator(currentParentValues(), combinator)
    }
  }
}
