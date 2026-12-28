package com.raquo.airstream.flatten

import com.raquo.airstream.common.InternalTryObserver
import com.raquo.airstream.core.{InternalObserver, Protected, Signal, Transaction, WritableObservable}

import scala.scalajs.js
import scala.util.Try

/** Switching logic shared by [[SwitchSignal]] and [[SwitchSignalStream]]: what happens
  * when the parent emits another inner signal, or when the inner signal emits.
  *
  * Starting and stopping is up to the subclasses, because signals and streams catch up on
  * the updates that they've missed in different ways.
  */
private[flatten] trait SwitchSignalObservable[A]
extends WritableObservable[A]
with InternalTryObserver[Signal[A]] {

  /** The latest signal (or error) that we got from the parent, if any.
    *
    * While [[isSwitchPending]], this is the signal that we're going to switch to. We only
    * start observing it when we switch.
    */
  protected var maybeCurrentSignalTry: js.UndefOr[Try[Signal[A]]] = js.undefined

  /** `lastUpdateId` of the current signal when we last used its value, or `-1` if we
    * haven't used it yet, see [[isSwitchPending]].
    *
    * If we got an error from the parent, there's no signal, so this is
    * [[updateIdOfParentError]] instead. `0` if we haven't got anything from the parent.
    *
    * We need this to get the update that we've missed while we were stopped, if any, and
    * to avoid using the same update twice, e.g. when we start, and then as an event.
    */
  private var lastSeenSignalUpdateId: Int = 0

  /** The update ID to use when the latest thing that we got from the parent is an error. */
  protected def updateIdOfParentError: Int

  /** We got a new signal from the parent, but we haven't switched to it yet. We will do
    * that in a new transaction, or if we're stopped before that, when we're restarted.
    */
  private def isSwitchPending: Boolean = lastSeenSignalUpdateId == -1

  /** The inner signal that we observe while we're started. Empty if a switch is pending,
    * or if there's no signal: the parent hasn't emitted yet, or it emitted an error.
    */
  protected def maybeObservedCurrentSignal: js.UndefOr[Signal[A]] = {
    if (isSwitchPending) {
      js.undefined
    } else {
      maybeCurrentSignalTry.flatMap(_.fold(_ => js.undefined, s => s))
    }
  }

  private def lastUpdateIdOf(signalTry: Try[Signal[A]]): Int = {
    signalTry.fold(_ => updateIdOfParentError, Protected.lastUpdateId(_))
  }

  /** Whether the current signal has a value (or an update to it) that we haven't used. */
  protected def currentSignalHasUnseenValue: Boolean = {
    maybeCurrentSignalTry.exists { signalTry =>
      isSwitchPending || lastUpdateIdOf(signalTry) != lastSeenSignalUpdateId
    }
  }

  /** Set the signal that we should switch to. This doesn't start the switch. */
  protected def setPendingSignal(nextSignalTry: Try[Signal[A]]): Unit = {
    maybeCurrentSignalTry = nextSignalTry
    lastSeenSignalUpdateId = -1
  }

  /** Get the current signal's value (or the parent's error), and save its update ID. */
  protected def pullInnerValue(signalTry: Try[Signal[A]]): Try[A] = {
    val innerValue = signalTry.flatMap(Protected.tryNow(_))
    // Read this after the value: if it's a strict signal, `tryNow()` can update it
    lastSeenSignalUpdateId = lastUpdateIdOf(signalTry)
    innerValue
  }

  private val internalEventObserver: InternalObserver[A] = InternalObserver.fromTry[A](
    onTry = (_, _) => {
      // println(s"> init trx from $this SwitchSignalObservable.onTry (inner signal event)")
      Transaction { trx =>
        // If a switch is pending, this event is outdated. Don't switch here, it's too
        // early: the transaction that was scheduled for that will do it.
        if (!isSwitchPending) {
          fireLatestValue(trx)
        }
      }
    }
  )

  protected def addObserverBeforeStart(signal: Signal[A]): Unit = {
    signal.addInternalObserver(internalEventObserver, shouldStart = false)
  }

  protected def startCurrentSignal(): Unit = {
    maybeObservedCurrentSignal.foreach(Protected.maybeStart)
  }

  protected def removeObserverFromCurrentSignal(): Unit = {
    maybeObservedCurrentSignal.foreach(
      _.removeInternalObserver(internalEventObserver)
    )
  }

  /** Emit the current signal's latest value, unless we've already used it. If a switch is
    * pending, this also starts observing the signal.
    *
    * This only looks at the current state, not at the event that scheduled the
    * transaction, because things could have changed since then.
    */
  protected def fireLatestValue(trx: Transaction): Unit = {
    if (hasObservers && currentSignalHasUnseenValue) {
      maybeCurrentSignalTry.foreach { signalTry =>
        // #Note: Timing is important here.
        // 1. `trx` is a new transaction, since we need that boundary when flattening
        // 2. Ensure next signal is started by adding an internal observer to it
        // 3. Starting the signal might cause it to emit event(s) in a new transaction.
        //    For example, EventStream.fromSeq(1, 2, 3).startWith(0) will schedule three events in three transactions
        // 4. Now that the next signal's current value is initialized, we can emit it (SwitchSignal also
        //    updates its own current value to match).
        //    IMPORTANT: This will be done IMMEDIATELY, without any delay because we're already inside `trx`.
        //    Conversely, any events scheduled in point (3) above will run AFTER `trx` is done.
        //    This is as desired. It lets us emit the next signal's initial value before
        //    emitting subsequent updates to it that might have been triggered by starting it.
        //    Prior to Airstream 15.0.0 the next signal's initial value would have been missed in such cases.
        signalTry.foreach(Protected.maybeWillStart(_))
        try {
          // Check again, because `maybeWillStart` can run user code that stops or restarts us
          if (hasObservers && currentSignalHasUnseenValue) {
            if (isSwitchPending) {
              signalTry.foreach(addObserverBeforeStart)
            }
            fireTry(pullInnerValue(signalTry), trx) // #Note[onStart,trx,loop]
          }
        } finally {
          // Do this even if we were stopped, to finish what `maybeWillStart` began.
          // Without our observer, the signal stops right after this.
          signalTry.foreach(Protected.maybeStart)
        }
      }
    }
  }

  override protected def onTry(nextSignalTry: Try[Signal[A]], transaction: Transaction): Unit = {
    // `parent` can still emit to us after we've stopped, e.g. if we were stopped by
    // another observer of the same event, or while stopping the inner signal. If we
    // switched then, we would briefly start the current signal again.
    if (hasObservers) {
      switchToSignal(nextSignalTry)
    }
  }

  private def isCurrentSignal(nextSignalTry: Try[Signal[A]]): Boolean = {
    // Signals are compared by reference. Errors are never the same: each one is an event.
    nextSignalTry.isSuccess && maybeCurrentSignalTry.contains(nextSignalTry)
  }

  private def switchToSignal(nextSignalTry: Try[Signal[A]]): Unit = {
    if (isCurrentSignal(nextSignalTry)) {
      // We're already observing this signal, and we've already emitted its latest value,
      // or we have a transaction scheduled for that. So, there is nothing to do.
      // This includes updates that we've missed while we were stopped: we get those when
      // we're restarted. And if a switch to this signal is still pending, its transaction
      // will do all of that.

    } else {
      // Empty if a switch is already pending, e.g. if the parent has just emitted twice
      val maybePrevSignal = maybeObservedCurrentSignal

      // Make-before-break semantics:
      // Before removing current observer from previous signal, we add an empty observer
      // to keep the previous signal running until we have started the next signal.
      // This is needed because if next and previous signals share a common ancestor,
      // we don't want that common ancestor to be briefly stopped during the switching.
      // Example bug (partially) caused by the previous behaviour: https://github.com/raquo/Airstream/issues/140
      maybePrevSignal.foreach { prevSignal =>
        prevSignal.addInternalObserver(InternalObserver.empty, shouldStart = true)
        prevSignal.removeInternalObserver(internalEventObserver)
      }
      setPendingSignal(nextSignalTry)

      // Needed even if a switch is already pending, because its transaction could have
      // failed. The first transaction that runs does the switch.
      // println(s"> init trx from $this SwitchSignalObservable.onTry (new signal)")
      Transaction { trx =>
        try {
          fireLatestValue(trx)
        } finally {
          // Remove temporary observer now that the transition happened (or if it was
          // aborted – if !hasObservers, or if something threw).
          maybePrevSignal.foreach(
            _.removeInternalObserver(InternalObserver.empty)
          )
        }
      }
    }
  }
}
