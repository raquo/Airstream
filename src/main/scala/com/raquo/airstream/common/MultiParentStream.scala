package com.raquo.airstream.common

import com.raquo.airstream.core.{Observable, WritableStream}
import com.raquo.ew.JsArray

/** A simple stream that has multiple parents. */
trait MultiParentStream[I, O] extends WritableStream[O] {

  /** This array is read-only, never update it. */
  protected val parents: JsArray[Observable[I]]

  /** Our observers of [[parents]]. They're only added while we're running. */
  protected val parentObservers: JsArray[InternalParentObserver[?]]

  override protected def onWillStart(): Unit = {
    parentObservers.forEach(_.addToParent())
  }

  override protected def onStart(): Unit = {
    parentObservers.forEach(_.startParent())
    super.onStart()
  }

  override protected def onStop(): Unit = {
    parentObservers.forEach(_.removeFromParent())
    super.onStop()
  }

}
