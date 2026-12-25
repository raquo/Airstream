package com.somebody.`else`

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.common.{SignalWithSignalParent, SignalWithStreamParent}
import com.raquo.airstream.core.{EventStream, Protected, Signal}
import com.somebody.`else`.ExtensionSpec.{ExtSignal, ExtSignalFromStream}

import scala.scalajs.js
import scala.util.{Success, Try}

class ExtensionSpec extends UnitSpec {

  it("Allow extension of observables including overriding and accessing all required methods") {
    new ExtSignal[Int, String](Signal.fromValue(0), _.toString)
    new ExtSignalFromStream[Int, String](EventStream.fromValue(0), initial = "", _.toString)
  }
}

object ExtensionSpec {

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
}
