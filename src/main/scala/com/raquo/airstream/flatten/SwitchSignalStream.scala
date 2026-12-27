package com.raquo.airstream.flatten

import com.raquo.airstream.common.InternalTryObserver
import com.raquo.airstream.core.{EventStream, InternalObserver, Protected, Signal, Transaction, WritableStream}

import scala.scalajs.js
import scala.util.{Success, Try}

/** This flattens an EventStream [ Signal[A] ] into an EventStream[A]
  *
  * When this stream is started, it re-emits the current value of the last signal emitted by `parent`
  * (including any updates to it, until it switches to the next signal).
  */
class SwitchSignalStream[A](
  parent: EventStream[Signal[A]]
) extends WritableStream[A] with InternalTryObserver[Signal[A]] {

  override protected val topoRank: Int = 1

  /** The latest signal (or error) that we got from the parent, if any.
    *
    * While [[isSwitchPending]], this is the signal that we're going to switch to. We only
    * start observing it when we switch.
    */
  private var maybeCurrentSignalTry: js.UndefOr[Try[Signal[A]]] = js.undefined

  /** `lastUpdateId` of the current signal when we last emitted its value (`0` if there's
    * no signal), or `-1` if we haven't emitted it yet, see [[isSwitchPending]].
    *
    * We need this to emit the update that we've missed while we were stopped, if any, and
    * to avoid emitting the same update twice, e.g. when we start, and then as an event.
    */
  private var lastSeenSignalUpdateId: Int = 0

  /** The parent has emitted a new signal, but we haven't switched to it yet. We will do
    * that in a new transaction, or if we're stopped before that, when we're restarted.
    */
  private def isSwitchPending: Boolean = lastSeenSignalUpdateId == -1

  /** The inner signal that we observe while we're started. Empty if a switch is pending,
    * or if there's no signal: the parent hasn't emitted yet, or it emitted an error.
    */
  private def maybeObservedCurrentSignal: js.UndefOr[Signal[A]] = {
    if (isSwitchPending) js.undefined else maybeCurrentSignalTry.flatMap(_.fold(_ => js.undefined, s => s))
  }

  /** `0` if there's no signal: the parent hasn't emitted yet, or it emitted an error. */
  private def currentSignalUpdateId: Int = {
    maybeCurrentSignalTry.fold(0)(_.fold(_ => 0, Protected.lastUpdateId(_)))
  }

  /** Whether the current signal has a value (or an update to it) that we haven't emitted. */
  private def currentSignalHasUnseenValue: Boolean = {
    isSwitchPending || currentSignalUpdateId != lastSeenSignalUpdateId
  }

  private val internalEventObserver: InternalObserver[A] = InternalObserver.fromTry[A](
    onTry = (_, _) => {
      // println(s"> init trx from SwitchSignalStream.onTry (inner signal event)")
      Transaction { trx =>
        // If a switch is pending, this event is outdated. Don't switch here, it's too
        // early: the transaction that was scheduled for that will do it.
        if (!isSwitchPending) fireLatestValue(trx)
      }
    }
  )

  /** Emit the current signal's latest value, unless we've already emitted it. If a switch
    * is pending, this also starts observing the signal.
    *
    * This only looks at the current state, not at the event that scheduled the
    * transaction, because things could have changed since then.
    */
  private def fireLatestValue(trx: Transaction): Unit = {
    if (isStarted && currentSignalHasUnseenValue) {
      maybeCurrentSignalTry.foreach { signalTry =>
        // #Note: Timing is important here.
        // 1. `trx` is a new transaction, since we need that boundary when flattening
        // 2. Ensure next signal is started by adding an internal observer to it
        // 3. Starting the signal might cause it to emit event(s) in a new transaction.
        //    For example, EventStream.fromSeq(1, 2, 3).startWith(0) will schedule three events in three transactions
        // 4. Now that the next signal's current value is initialized, we can have SwitchSignalStream emit the value
        //    IMPORTANT: This will be done IMMEDIATELY, without any delay because we're already inside `trx`.
        //    Conversely, any events scheduled in point (3) above will run AFTER `trx` is done.
        //    This is as desired. It lets SwitchSignalStream emit the next signal's initial value before
        //    emitting subsequent updates to it that might have been triggered by starting it.
        val wasSwitchPending = isSwitchPending
        signalTry.foreach(Protected.maybeWillStart)
        val innerValue = signalTry.flatMap(_.tryNow())
        // Read this after the value: if it's a strict signal, `tryNow()` can update it
        lastSeenSignalUpdateId = currentSignalUpdateId
        fireTry(innerValue, trx) // #Note[onStart,trx,loop]
        // We could have been stopped while emitting. Then, don't start the signal,
        // because nothing would stop it.
        if (wasSwitchPending && isStarted) {
          signalTry.foreach(_.addInternalObserver(internalEventObserver, shouldCallMaybeWillStart = false))
        }
      }
    }
  }

  override protected def onWillStart(): Unit = {
    Protected.maybeWillStart(parent)
    maybeObservedCurrentSignal.foreach(Protected.maybeWillStart(_))
  }

  override protected def onTry(nextSignalTry: Try[Signal[A]], transaction: Transaction): Unit = {
    // `parent` can still emit to us after we've stopped, e.g. if we were stopped by
    // another observer of the same event, or while stopping the inner signal. If we
    // switched then, we would briefly start the current signal again.
    if (isStarted) {
      switchToSignal(nextSignalTry)
    }
  }

  private def switchToSignal(
    nextSignalTry: Try[Signal[A]]
  ): Unit = {
    val isSameSignal = maybeCurrentSignalTry.fold(false) { currentSignalTry =>
      (nextSignalTry, currentSignalTry) match {
        case (Success(nextSignal), Success(currentSignal)) => nextSignal eq currentSignal
        case _ => false
      }
    }

    if (isSameSignal) {
      // If we just emit the same signal, there is no need to re-emit its value, because this stream
      // has already emitted its current value, either while listening to it, or, if this stream was
      // stopped while this signal remained started, when this stream has restarted (it would have
      // checked if the signal emitted anything since the stream stopped).
      // If a switch to it is still pending, its transaction will do that.

    } else {
      // Empty if a switch is already pending, e.g. if the parent has just emitted twice
      val maybePrevSignal = maybeObservedCurrentSignal

      // Make-before-break semantics: keep shared common ancestor of previous and next
      // inner streams active during transition.
      // See https://github.com/raquo/Airstream/issues/140 for analogous SwitchSignal bug.
      maybePrevSignal.foreach(_.addInternalObserver(InternalObserver.empty, shouldCallMaybeWillStart = false))
      maybePrevSignal.foreach(_.removeInternalObserver(internalEventObserver))
      maybeCurrentSignalTry = nextSignalTry
      lastSeenSignalUpdateId = -1

      // Needed even if a switch is already pending, because its transaction could have
      // failed. The first transaction that runs does the switch.
      // println(s"> init trx from SwitchSignalStream.onTry (new signal)")
      Transaction { trx =>
        fireLatestValue(trx)

        // Remove temporary observer now that the transition happened (or was aborted – if !isStarted).
        maybePrevSignal.foreach(_.removeInternalObserver(InternalObserver.empty))
      }
    }
  }

  override protected def onStart(): Unit = {
    super.onStart()
    parent.addInternalObserver(this, shouldCallMaybeWillStart = false)
    // Do this before starting the signal, so that we emit the missed value before any
    // events that it emits on start. Check this here too, not just in `fireLatestValue`:
    // a transaction that we don't need could do a later switch too early.
    if (currentSignalHasUnseenValue) {
      // println(s"> init trx from SwitchSignalStream.onStart")
      Transaction(fireLatestValue(_))
    }
    maybeObservedCurrentSignal.foreach(_.addInternalObserver(internalEventObserver, shouldCallMaybeWillStart = false))
  }

  override protected def onStop(): Unit = {
    maybeObservedCurrentSignal.foreach(_.removeInternalObserver(internalEventObserver))
    parent.removeInternalObserver(observer = this)
    super.onStop()
  }
}
