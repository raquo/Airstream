package com.raquo.airstream.common

import com.raquo.airstream.core.{EventStream, Protected, Transaction, WritableSignal}
import com.raquo.airstream.misc.SignalFromStream
import com.raquo.airstream.split.SplitChildSignal

import scala.scalajs.js
import scala.util.Try

/** A signal that only has one parent, which is a stream.
  *
  * Streams have no current value, so there is nothing to pull from the parent when starting:
  * this signal only updates when it gets an event. Subclasses only calculate the values, see
  * [[initialValueFromParent]] and [[nextValueFromParent]].
  */
trait SignalWithStreamParent[I, O]
extends WritableSignal[O]
with InternalTryObserver[I] {

  protected val parent: EventStream[I]

  /** Note: this is overridden in:
    *  - [[SplitChildSignal]] because its parent is a special timing stream, not the real parent
    *  - [[SignalFromStream]] because it has cacheInitialValue logic
    */
  override protected def onWillStart(): Unit = {
    Protected.maybeWillStart(parent)
  }

  /** Our next value when the parent emits an event, or `undefined` to ignore the event. */
  protected def nextValueFromParent(parentValue: Try[I]): js.UndefOr[Try[O]]

  /** To choose what to emit, implement [[nextValueFromParent]]. */
  final override protected def onTry(nextParentValue: Try[I], transaction: Transaction): Unit = {
    nextValueFromParent(nextParentValue).foreach(fireTry(_, transaction))
  }

  override protected def onStart(): Unit = {
    // println(s"${this} > onStart")
    parent.addInternalObserver(this, shouldCallMaybeWillStart = false)
    super.onStart()
  }

  override protected def onStop(): Unit = {
    parent.removeInternalObserver(observer = this)
    super.onStop()
  }
}
