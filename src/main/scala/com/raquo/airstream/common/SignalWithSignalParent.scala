package com.raquo.airstream.common

import com.raquo.airstream.core.{Protected, Signal, Transaction, WritableSignal}
import com.raquo.airstream.state.LazyStrictSignal

import scala.scalajs.js
import scala.util.Try

/** A signal that only has one parent, which is also a signal.
  *
  * This trait keeps track of which parent updates we have processed and emitted. Subclasses
  * only calculate the values, see [[valueFromParent]] and [[nextValueFromParent]].
  */
trait SignalWithSignalParent[I, O]
extends WritableSignal[O]
with InternalTryObserver[I] {

  protected val parent: Signal[I]

  // #TODO Check / get confidence in the comment below (it's ported from my old class)
  // Note: `-1` here means that we've never synced up with the parent.
  //       I am not sure if -1 vs 0 has a practical difference, but looking
  //       at our onWillStart code, it seems that using -1 here would be more
  //       prudent. If using 0, the initial onWillStart may not detect the
  //       "change" (from no value to parent signal's initial value), and the
  //       signal's value would only be updated in tryNow().
  private var _parentLastUpdateId: Int = -1

  /** True if we've [[pullFromParent]] – pulled and saved a new value – but haven't sent it
    * to our observers yet. For example – because we called .now() on a LazyStrictSignal,
    * but haven't notified the observers yet.
    */
  private var hasUnsentUpdate: Boolean = false

  override protected def onWillStart(): Unit = {
    // dom.console.log(s"${this} > onWillStart (SWSP)")
    Protected.maybeWillStart(parent)
    pullFromParent(parent.tryNow())
    // We're only starting, so we don't have observers that need this update.
    // Our first observer will get our current value when it's added, not from an event,
    // so we can (and should) leave this as `false`.
    hasUnsentUpdate = false
  }

  /** If the parent has updated, update our current value, without emitting it.
    *
    * Each update of the parent is processed once, by whichever comes first:
    *  - this signal starting,
    *  - someone reading its value, if it's a [[LazyStrictSignal]],
    *  - the parent's event, see [[onTry]].
    *
    * @param parentValue The parent's current value. Get it with `parent.tryNow()`,
    *                    or from the parent's event.
    */
  protected def pullFromParent(parentValue: Try[I]): Unit = {
    // Read this after `parentValue`, because `parent.tryNow()` can update it (if it's a
    // LazyStrictSignal). Method arguments are evaluated first, so that's ok.
    val nextParentLastUpdateId = Protected.lastUpdateId(parent)
    if (nextParentLastUpdateId != _parentLastUpdateId) {
      // Save the ID before running the user's callback, in case it reads this signal
      _parentLastUpdateId = nextParentLastUpdateId
      val maybeNextValue = maybeLastSeenCurrentValue.fold(
        js.defined(valueFromParent(parentValue))
      )(
        lastSeenCurrentValue => nextValueFromParent(lastSeenCurrentValue, parentValue)
      )
      maybeNextValue.foreach { nextValue =>
        // dom.console.log(s"${this} > pullFromParent(nextValue = ${nextValue}, nextParentLastUpdateId = ${nextParentLastUpdateId})")
        setCurrentValue(nextValue)
        hasUnsentUpdate = true
      }
    }
  }

  /** Our value, calculated from the parent's value.
    *  - This is used for our initial value, and, by default, for all updates too.
    *  - This can also be called while this signal is stopped, e.g. when reading its value.
    */
  protected def valueFromParent(parentValue: Try[I]): Try[O]

  /** Our next value when the parent has updated, or `undefined` to ignore the update.
    *
    * Override this if you need to ignore some updates, or to use our previous value. Our
    * initial value is calculated with [[valueFromParent]] instead.
    */
  protected def nextValueFromParent(
    lastSeenCurrentValue: Try[O], // evidence that we're not using this before we have initial value
    parentValue: Try[I]
  ): js.UndefOr[Try[O]] = {
    valueFromParent(parentValue)
  }

  /** To choose the initial value, implement [[valueFromParent]]. */
  final override protected def initialValueFromParent(): Try[O] = {
    valueFromParent(parent.tryNow())
  }

  /** This is `final` to make sure that each update of the parent is emitted at most once.
    * To choose what to emit, implement [[valueFromParent]] or [[nextValueFromParent]].
    */
  final override protected def onTry(nextParentValue: Try[I], transaction: Transaction): Unit = {
    pullFromParent(nextParentValue)
    // The update could have been processed earlier, or ignored
    if (hasUnsentUpdate) {
      hasUnsentUpdate = false
      maybeLastSeenCurrentValue.foreach(notifyObservers(_, transaction))
    }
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
