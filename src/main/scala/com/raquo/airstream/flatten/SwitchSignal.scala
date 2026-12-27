package com.raquo.airstream.flatten

import com.raquo.airstream.core.{Protected, Signal, WritableSignal}

import scala.util.Try

/** This flattens a Signal[ Signal[A] ] into a Signal[A]
  *
  * When this signal is started, its current value tracks the current value of the last signal emitted by `parent`.
  */
class SwitchSignal[A](
  parent: Signal[Signal[A]]
) extends WritableSignal[A] with SwitchSignalObservable[A] {

  override protected val topoRank: Int = 1

  // The parent can switch to another error while we're stopped, or emit the same one
  // again. Its ID tells us if we've missed that.
  override protected def updateIdOfParentError: Int = Protected.lastUpdateId(parent)

  // This is only called if our value is read before we're started for the first time.
  // Remember where the value came from, `onWillStart` needs to know if that has changed.
  override protected def initialValueFromParent(): Try[A] = {
    val signalTry = parent.tryNow()
    setPendingSignal(signalTry)
    pullInnerValue(signalTry)
  }

  override protected def onWillStart(): Unit = {
    Protected.maybeWillStart(parent)

    // If this SwitchSignal is starting, we just want to update its new current value,
    // we don't want to emit anything in a new transaction (if we did that instead, any
    // signals downstream of this signal would restart with a stale current value, and
    // then emit the updated value in that new transaction – that would be annoying,
    // I think). So, we simply call setCurrentValue(), and the new observers will pick
    // it up once this signal finishes starting.

    val nextSignalTry = parent.tryNow()

    // Comparing with `==`, not `isCurrentSignal` – that would treat every error as new,
    // which is only right for events. Here, the same error is only an update if the
    // parent's ID has changed, see `updateIdOfParentError`.
    if (!maybeCurrentSignalTry.contains(nextSignalTry)) {
      // println(" - new signal")
      setPendingSignal(nextSignalTry)
      // `onStart` will add our observer to the next signal. Don't do it here, because we
      // might not start after all, and then `onStop` would not remove it.
    }

    nextSignalTry.foreach(Protected.maybeWillStart)
    if (currentSignalHasUnseenValue) {
      setCurrentValue(pullInnerValue(nextSignalTry))
    }
  }

  override protected def onStart(): Unit = {
    parent.addInternalObserver(this, shouldCallMaybeWillStart = false)
    addObserverToCurrentSignal()
    super.onStart()
  }

  override protected def onStop(): Unit = {
    removeObserverFromCurrentSignal()
    super.onStop()
    // Remove ourselves from `parent` last, because that can run user code that starts
    // this signal again, so everything else needs to be cleaned up by then.
    parent.removeInternalObserver(observer = this)
  }

}
