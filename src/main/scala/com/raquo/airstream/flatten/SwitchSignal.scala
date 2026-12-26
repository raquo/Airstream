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

  private var maybeCurrentSignalTry: js.UndefOr[Try[Signal[A]]] = js.undefined

  /** `lastUpdateId` of the current inner signal that our current value is based on, or
    * `-1` if we haven't used its value yet.
    *
    * If the parent's value is an error, there's no inner signal, so this is the parent's
    * `lastUpdateId` instead.
    */
  private var innerSignalLastSeenUpdateId: Int = -1

  private def lastUpdateIdOf(signalTry: Try[Signal[A]]): Int = {
    signalTry.fold(_ => Protected.lastUpdateId(parent), Protected.lastUpdateId(_))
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
    onTry = (nextTry, _) => {
      // println(s"> init trx from $this SwitchSignal.onValue($nextTry)")
      val updateId = Protected.lastUpdateId(currentSignalTry.get)
      // If we were started while the signal was emitting this update, we could have
      // already used its value in `onWillStart`.
      if (updateId != innerSignalLastSeenUpdateId) {
        innerSignalLastSeenUpdateId = updateId
        Transaction(fireTry(nextTry, _))
      }
    }
  )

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
      currentSignalTry.foreach(_.removeInternalObserver(internalEventObserver))
      maybeCurrentSignalTry = nextSignalTry
      innerSignalLastSeenUpdateId = -1
      // `onStart` will add our observer to the next signal. Don't do it here, because we
      // might not start after all, and then `onStop` would not remove it.
    }

    nextSignalTry.foreach(Protected.maybeWillStart)
    if (lastUpdateIdOf(nextSignalTry) != innerSignalLastSeenUpdateId) {
      setCurrentValue(pullInnerValue(nextSignalTry))
    }
  }

  def switchToSignalOnline(nextSignalTry: Try[Signal[A]]): Unit = {

    if (isSameSignal(nextSignalTry, currentSignalTry)) {
      // If we're switching to the same signal, it means that this same signal already has our internal observer,
      // has already been started, and we have already emitted its last known value. So there is nothing for us to do.
      // println("- same signal - do nothing")

    } else {

      val prevSignalTry = currentSignalTry

      // Make-before-break semantics:
      // Before removing current observer from previous signal, we add an empty observer
      // to keep the previous signal running until we have started the next signal.
      // This is needed because if next and previous signals share a common ancestor signal,
      // we don't want that common ancestor signal to be briefly stopped during the switching.
      // Example bug (partially) caused by the previous behaviour: https://github.com/raquo/Airstream/issues/140
      prevSignalTry.foreach(_.addInternalObserver(InternalObserver.empty, shouldCallMaybeWillStart = false))
      prevSignalTry.foreach(_.removeInternalObserver(internalEventObserver))
      maybeCurrentSignalTry = nextSignalTry

      // We haven't used the next signal's value yet. If we're stopped before the
      // transaction below runs, this makes us catch up when we're restarted.
      // #TODO[Bug] Not if the previous signal's event is still on its way to us: then
      //  `internalEventObserver` replaces this ID, and we keep the previous signal's
      //  value.
      innerSignalLastSeenUpdateId = -1

      // Update this signal's value with nextSignal's current value (or an error if we don't have nextSignal)

      // println(s"> init trx from SwitchSignal.onTry (new signal)")
      Transaction { trx =>
        // #Note: Timing is important here.
        // 1. Create the `trx` transaction, since we need that boundary when flattening
        // 2. Ensure next signal is started by adding an internal observer to it
        // 3. Starting the signal might cause it to emit event(s) in a new transaction.
        //    For example, EventStream.fromSeq(1, 2, 3).startWith(0) will schedule three events in three transactions
        // 4. Now that the next signal's current value is initialized, we can update SwitchSignal's current value to match
        //    IMPORTANT: This will be done IMMEDIATELY, without any delay because we're already inside `trx`.
        //    Conversely, any events scheduled in point (3) above will run AFTER `trx` is done.
        //    This is as desired. It lets SwitchSignal emit the next signal's initial value before
        //    emitting subsequent updates to it that might have been triggered by starting it.
        //    Prior to Airstream 15.0.0 the next signal's initial value would have been missed in such cases.

        if (isStarted) {
          nextSignalTry.foreach(Protected.maybeWillStart)

          fireTry(pullInnerValue(nextSignalTry), trx) // #Note[onStart,trx,loop]

          nextSignalTry.foreach(_.addInternalObserver(internalEventObserver, shouldCallMaybeWillStart = false))
        }

        // Remove temporary observer now that the transition happened (or was aborted – if !isStart).
        prevSignalTry.foreach(_.removeInternalObserver(InternalObserver.empty))
      }
    }
  }

  override protected def onStart(): Unit = {
    parent.addInternalObserver(this, shouldCallMaybeWillStart = false)
    currentSignalTry.foreach(_.addInternalObserver(internalEventObserver, shouldCallMaybeWillStart = false))
    super.onStart()
  }

  override protected def onStop(): Unit = {
    currentSignalTry.foreach(_.removeInternalObserver(internalEventObserver))
    super.onStop()
    // Remove ourselves from `parent` last, because that can run user code that starts
    // this signal again, so everything else needs to be cleaned up by then.
    parent.removeInternalObserver(observer = this)
  }

}
