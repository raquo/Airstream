package com.raquo.airstream.flatten

import com.raquo.airstream.common.InternalTryObserver
import com.raquo.airstream.core.{InternalObserver, Protected, Signal, Transaction, WritableSignal}

import scala.scalajs.js
import scala.util.{Success, Try}

/** This flattens a Signal[ Signal[A] ] into a Signal[A]
  *
  * When this signal is started, its current value tracks the current value of the last signal emitted by `parent`.
  */
class SwitchSignal[A](
  parent: Signal[Signal[A]]
) extends WritableSignal[A] with InternalTryObserver[Signal[A]] {

  override protected val topoRank: Int = 1

  /** The latest signal (or error) that we got from the parent.
    *
    * While `isSwitchPending`, this is the signal that we're going to switch to. We only
    * start observing it when we switch.
    */
  private var maybeCurrentSignalTry: js.UndefOr[Try[Signal[A]]] = js.undefined

  /** `lastUpdateId` of the current inner signal that our current value is based on, or
    * `-1` if we haven't used its value yet, see `isSwitchPending`.
    *
    * If the parent's value is an error, there's no inner signal, so this is the parent's
    * `lastUpdateId` instead.
    */
  private var innerSignalLastSeenUpdateId: Int = -1

  /** The parent has emitted a new signal, but we haven't switched to it yet. We will do
    * that in a new transaction, or in `onWillStart`, if we're restarted before that.
    *
    * This is also `true` until our value is calculated for the first time.
    */
  private def isSwitchPending: Boolean = innerSignalLastSeenUpdateId == -1

  /** The inner signal that we observe while we're started.
    * Empty if a switch is pending, or if the parent's value is an error.
    */
  private def maybeObservedCurrentSignal: js.UndefOr[Signal[A]] = {
    if (isSwitchPending) {
      js.undefined
    } else {
      currentSignalTry.fold(_ => js.undefined, identity)
    }
  }

  private def lastUpdateIdOf(signalTry: Try[Signal[A]]): Int = {
    signalTry.fold(_ => Protected.lastUpdateId(parent), Protected.lastUpdateId(_))
  }

  /** Whether the current signal has a value (or an update to it) that we haven't used. */
  private def currentSignalHasUnseenValue: Boolean = {
    isSwitchPending || lastUpdateIdOf(currentSignalTry) != innerSignalLastSeenUpdateId
  }

  /** Get the inner signal's value (or the parent's error), and save its update ID. */
  private def pullInnerValue(signalTry: Try[Signal[A]]): Try[A] = {
    // `flatMap` catches the errors that `tryNow()` throws, e.g. in custom signals
    val innerValue = signalTry.flatMap(_.tryNow())
    // Read this after the value: if it's a strict signal, `tryNow()` can update it
    innerSignalLastSeenUpdateId = lastUpdateIdOf(signalTry)
    innerValue
  }

  private def currentSignalTry: Try[Signal[A]] = maybeCurrentSignalTry.getOrElse {
    val initialSignal = parent.tryNow()
    maybeCurrentSignalTry = initialSignal
    initialSignal
  }

  private val internalEventObserver: InternalObserver[A] = InternalObserver.fromTry[A](
    onTry = (_, _) => {
      // println(s"> init trx from $this SwitchSignal.onTry (inner signal event)")
      Transaction { trx =>
        // If a switch is pending, this event is outdated. Don't switch here, it's too
        // early: the transaction that was scheduled for that will do it.
        if (!isSwitchPending) {
          fireLatestValue(trx)
        }
      }
    }
  )

  /** Emit the current signal's latest value, unless we've already used it. If a switch is
    * pending, this also starts observing the signal.
    *
    * This only looks at the current state, not at the event that scheduled the
    * transaction, because things could have changed since then.
    */
  private def fireLatestValue(trx: Transaction): Unit = {
    if (isStarted && currentSignalHasUnseenValue) {
      // #Note: Timing is important here.
      // 1. `trx` is a new transaction, since we need that boundary when flattening
      // 2. Ensure next signal is started by adding an internal observer to it
      // 3. Starting the signal might cause it to emit event(s) in a new transaction.
      //    For example, EventStream.fromSeq(1, 2, 3).startWith(0) will schedule three events in three transactions
      // 4. Now that the next signal's current value is initialized, we can update SwitchSignal's current value to match
      //    IMPORTANT: This will be done IMMEDIATELY, without any delay because we're already inside `trx`.
      //    Conversely, any events scheduled in point (3) above will run AFTER `trx` is done.
      //    This is as desired. It lets SwitchSignal emit the next signal's initial value before
      //    emitting subsequent updates to it that might have been triggered by starting it.
      //    Prior to Airstream 15.0.0 the next signal's initial value would have been missed in such cases.
      val signalTry = currentSignalTry
      val wasSwitchPending = isSwitchPending
      signalTry.foreach(Protected.maybeWillStart)
      fireTry(pullInnerValue(signalTry), trx) // #Note[onStart,trx,loop]
      // Start observing the signal we switched to.
      // Note: Except if we were stopped while emitting.
      //       Then, don't start it, because nothing would stop it.
      if (isStarted && wasSwitchPending) {
        signalTry.foreach(_.addInternalObserver(internalEventObserver, shouldCallMaybeWillStart = false))
      }
    }
  }

  // This is only called if our value is read before we're started for the first time.
  // Remember where the value came from, `onWillStart` needs to know if that has changed.
  override protected def initialValueFromParent(): Try[A] = {
    val signalTry = parent.tryNow()
    maybeCurrentSignalTry = signalTry
    pullInnerValue(signalTry)
  }

  override protected def onTry(nextParentValue: Try[Signal[A]], transaction: Transaction): Unit = {
    // We can get the parent's event after we were stopped, e.g. by another observer of the
    // same event. Ignore it then, `onWillStart` will get the parent's latest value.
    if (isStarted) {
      switchToSignalOnline(nextParentValue)
    }
  }

  private def isSameSignal(signalTry1: Try[Signal[A]], signalTry2: Try[Signal[A]]): Boolean = {
    (signalTry1, signalTry2) match {
      case (Success(signal1), Success(signal2)) => signal1 eq signal2
      case _ => false
    }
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

    // Comparing with `!=`, not `isSameSignal` – that would treat every error as new,
    // which is only right for events. Here, the same error is only an update if the
    // parent's ID has changed, see below.
    if (nextSignalTry != currentSignalTry) {
      // println(" - new signal")
      maybeCurrentSignalTry = nextSignalTry
      innerSignalLastSeenUpdateId = -1
      // `onStart` will add our observer to the next signal. Don't do it here, because we
      // might not start after all, and then `onStop` would not remove it.
    }

    nextSignalTry.foreach(Protected.maybeWillStart)
    if (currentSignalHasUnseenValue) {
      setCurrentValue(pullInnerValue(nextSignalTry))
    }
  }

  def switchToSignalOnline(nextSignalTry: Try[Signal[A]]): Unit = {

    if (isSameSignal(nextSignalTry, currentSignalTry)) {
      // If we're switching to the same signal, it means that this same signal already has our internal observer,
      // has already been started, and we have already emitted its last known value. So there is nothing for us to do.
      // If a switch to it is still pending, its transaction will do all of that.
      // println("- same signal - do nothing")

    } else {

      // Empty if a switch is already pending, e.g. if the parent has just emitted twice
      val maybePrevSignal = maybeObservedCurrentSignal

      // Make-before-break semantics:
      // Before removing current observer from previous signal, we add an empty observer
      // to keep the previous signal running until we have started the next signal.
      // This is needed because if next and previous signals share a common ancestor signal,
      // we don't want that common ancestor signal to be briefly stopped during the switching.
      // Example bug (partially) caused by the previous behaviour: https://github.com/raquo/Airstream/issues/140
      maybePrevSignal.foreach(_.addInternalObserver(InternalObserver.empty, shouldCallMaybeWillStart = false))
      maybePrevSignal.foreach(_.removeInternalObserver(internalEventObserver))
      maybeCurrentSignalTry = nextSignalTry
      innerSignalLastSeenUpdateId = -1

      // Update this signal's value with nextSignal's current value (or an error if we don't have nextSignal)

      // Needed even if a switch is already pending, because its transaction could have
      // failed. The first transaction that runs does the switch.
      // println(s"> init trx from SwitchSignal.onTry (new signal)")
      Transaction { trx =>
        fireLatestValue(trx)

        // Remove temporary observer now that the transition happened
        // (or if it was aborted – if !isStarted).
        maybePrevSignal.foreach(_.removeInternalObserver(InternalObserver.empty))
      }
    }
  }

  override protected def onStart(): Unit = {
    parent.addInternalObserver(this, shouldCallMaybeWillStart = false)
    maybeObservedCurrentSignal.foreach(_.addInternalObserver(internalEventObserver, shouldCallMaybeWillStart = false))
    super.onStart()
  }

  override protected def onStop(): Unit = {
    maybeObservedCurrentSignal.foreach(_.removeInternalObserver(internalEventObserver))
    super.onStop()
    // Remove ourselves from `parent` last, because that can run user code that starts
    // this signal again, so everything else needs to be cleaned up by then.
    parent.removeInternalObserver(observer = this)
  }

}
