package com.raquo.airstream.common

import com.raquo.airstream.core.{Protected, Signal, WritableSignal}
import com.raquo.ew.JsArray

import scala.util.Try

/** A simple signal that has multiple parents. */
trait MultiParentSignal[I, O] extends WritableSignal[O] {

  /** This array is read-only, never update it. */
  protected val parents: JsArray[Signal[I]]

  protected lazy val _parentLastUpdateIds: JsArray[Int] = parents.map(Protected.lastUpdateId(_))

  override protected def onWillStart(): Unit = {
    parents.forEach(Protected.maybeWillStart(_))
    val shouldPullFromParent = updateParentLastUpdateIds()
    if (shouldPullFromParent) {
      updateCurrentValueFromParent()
    }
  }

  /** @return Whether parent has emitted since last time we checked */
  protected def updateParentLastUpdateIds(): Boolean = {
    var parentHasUpdated = false
    parents.forEachWithIndex { (parent, ix) =>
      val newLastUpdateId = Protected.lastUpdateId(parent)
      val lastSeenParentUpdateId = _parentLastUpdateIds(ix)
      if (newLastUpdateId != lastSeenParentUpdateId) {
        _parentLastUpdateIds.update(ix, newLastUpdateId)
        parentHasUpdated = true
      }
    }
    parentHasUpdated
  }

  /** Calculate this signal's value from the current values of its parents.
    *
    * This is used for the initial value, but also to re-sync with the
    * parents when this signal is restarted after being stopped.
    */
  protected def currentValueFromParents(): Try[O]

  override protected def initialValueFromParent(): Try[O] = currentValueFromParents()

  protected def updateCurrentValueFromParent(): Unit = {
    val nextValue = currentValueFromParents()
    setCurrentValue(nextValue)
  }

}
