package com.raquo.airstream.combine

import com.raquo.airstream.common.{InternalParentObserver, MultiParentStream}
import com.raquo.airstream.core.{EventStream, Observable, Protected}
import com.raquo.ew.JsArray

import scala.scalajs.js
import scala.util.Try

/**
  * @param parentStreams Never update this array - this stream owns it.
  * @param combinator Must be pure. Note: guarded against exceptions
  */
class CombineStreamN[A, Out](
  parentStreams: JsArray[EventStream[A]],
  combinator: JsArray[A] => Out
) extends MultiParentStream[A, Out] with CombineObservable[Out] {

  // @TODO[API] Maybe this should throw if parents.isEmpty

  override protected val parents: JsArray[Observable[A]] = {
    // #Note this is safe as long as we don't put non-streams into this JsArray.
    parentStreams.asInstanceOf[JsArray[Observable[A]]]
  }

  override protected val topoRank: Int = Protected.maxTopoRank(parents) + 1

  private val maybeLastParentValues: JsArray[js.UndefOr[Try[A]]] = parents.map(_ => js.undefined)

  // Like the stored values, readiness is retained across stop / start cycles.
  private var numMissingParentValues: Int = parents.length

  override protected val parentObservers: JsArray[InternalParentObserver[?]] = {
    parents.mapWithIndex { (parent, ix) =>
      InternalParentObserver.fromTry[A](
        parent,
        (nextParentValue, trx) => {
          if (maybeLastParentValues(ix).isEmpty) {
            numMissingParentValues -= 1
          }
          maybeLastParentValues.update(ix, nextParentValue)
          if (inputsReady) {
            onInputsReady(trx)
          }
        }
      )
    }
  }

  override protected def inputsReady: Boolean = numMissingParentValues == 0

  override protected def combinedValue: Try[Out] = {
    // #Note don't call this unless you have first verified that
    //  inputs are ready, otherwise this asInstanceOf will not be safe.
    CombineObservable.jsArrayCombinator(maybeLastParentValues.asInstanceOf[JsArray[Try[A]]], combinator)
  }
}
