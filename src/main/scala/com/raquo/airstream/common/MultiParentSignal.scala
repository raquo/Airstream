package com.raquo.airstream.common

import com.raquo.airstream.core.{Protected, Signal, SyncObservable, WritableSignal}
import com.raquo.ew.JsArray

import scala.util.Try

/** A simple signal that has multiple parents. */
trait MultiParentSignal[I, O] extends WritableSignal[O] {

  /** This array is read-only, never update it. */
  protected val parents: JsArray[Signal[I]]

  /** Our observers of [[parents]]. They're only added while we're running. */
  protected val parentObservers: JsArray[InternalParentObserver[?]]

  /** `lastUpdateId` of each parent when we last used its value.
    *
    * Unlike other signals, we don't use `-1` for "no value yet": we don't need to detect
    * that, because calculating our initial value always updates these IDs.
    */
  protected lazy val _parentLastUpdateIds: JsArray[Int] = parents.map(Protected.lastUpdateId(_))

  override protected def onWillStart(): Unit = {
    parentObservers.forEach(_.addToParent())
    // If we're pending, we were stopped and started again in the current transaction.
    // Our parents might not be up to date yet, so don't use their values now. `syncFire`
    // will calculate our new value when they are.
    val isPending = this match {
      case self: SyncObservable[?] => self.isPending
      case _ => false
    }
    if (!isPending) {
      val shouldPullFromParent = updateParentLastUpdateIds()
      if (shouldPullFromParent) {
        updateCurrentValueFromParent()
      }
    }
  }

  override protected def onStart(): Unit = {
    parentObservers.forEach(_.startParent())
    super.onStart()
  }

  override protected def onStop(): Unit = {
    parentObservers.forEach(_.removeFromParent())
    super.onStop()
  }

  /** Mark the current updates of all parents as used.
    *
    * @return Whether any parent has updated since we last used its value
    */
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

  /** Use this to calculate this signal's value.
    *
    * This also marks the parents' updates as used. Don't do that any earlier, e.g. when
    * a parent emits: if we're stopped before we use its new value, we need to know that
    * we have to catch up when we're started again.
    */
  protected def currentParentValues(): JsArray[Try[I]] = {
    parents.mapWithIndex { (parent, ix) =>
      // Get the value first. If the parent is a strict signal, that can update its ID.
      val parentValue = Protected.tryNow(parent)
      _parentLastUpdateIds.update(ix, Protected.lastUpdateId(parent))
      parentValue
    }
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
