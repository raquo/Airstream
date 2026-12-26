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

  private var maybeCurrentSignalTry: js.UndefOr[Try[Signal[A]]] = js.undefined

  /** `lastUpdateId` of the current signal when we last emitted its value, or `-1` if we
    * haven't emitted it yet.
    *
    * We need this to emit the update that we've missed while we were stopped, if any, and
    * to avoid emitting the same update twice, e.g. when we start, and then as an event.
    */
  private var lastSeenSignalUpdateId: Int = -1

  /** Emit the inner signal's value (or the parent's error), and save its update ID. */
  private def fireInnerValue(signalTry: Try[Signal[A]], trx: Transaction): Unit = {
    val innerValue = signalTry.flatMap(_.tryNow())
    // Read this after the value: if it's a strict signal, `tryNow()` can update it
    signalTry.foreach { signal =>
      lastSeenSignalUpdateId = Protected.lastUpdateId(signal)
    }
    fireTry(innerValue, trx)
  }

  private val internalEventObserver: InternalObserver[A] = InternalObserver.fromTry[A](
    onTry = (nextTry, _) => {
      // println(s"> init trx from SwitchSignalStream.onValue($nextTry)")
      // Read the ID now, the signal can update again before the transaction runs
      val updateId = maybeCurrentSignalTry.fold(-1)(_.fold(_ => -1, Protected.lastUpdateId(_)))
      Transaction { trx =>
        // If we were started while the signal was emitting this update, we could have
        // already emitted it in `onStart`, so we check that we didn't.
        if (isStarted && updateId != lastSeenSignalUpdateId) {
          lastSeenSignalUpdateId = updateId
          fireTry(nextTry, trx)
        }
      }
    }
  )

  override protected def onWillStart(): Unit = {
    Protected.maybeWillStart(parent)
    maybeCurrentSignalTry.foreach(_.foreach { currentSignal =>
      Protected.maybeWillStart(currentSignal)
    })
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

    } else {
      val prevSignalTry = maybeCurrentSignalTry

      // Make-before-break semantics: keep shared common ancestor of previous and next
      // inner streams active during transition.
      // See https://github.com/raquo/Airstream/issues/140 for analogous SwitchSignal bug.
      prevSignalTry.foreach(_.foreach(_.addInternalObserver(InternalObserver.empty, shouldCallMaybeWillStart = false)))

      removeInternalObserverFromCurrentSignal()
      maybeCurrentSignalTry = nextSignalTry
      // We haven't emitted the next signal's value yet. If we're stopped before the
      // transaction below runs, this makes us catch up when we're restarted.
      lastSeenSignalUpdateId = -1

      // println(s"> init trx from SwitchSignalStream.onTry (new signal)")
      Transaction { trx =>
        if (isStarted) {
          // #Note: Timing is important here.
          // 1. Create the `trx` transaction, since we need that boundary when flattening
          // 2. Ensure next signal is started by adding an internal observer to it
          // 3. Starting the signal might cause it to emit event(s) in a new transaction.
          //    For example, EventStream.fromSeq(1, 2, 3).startWith(0) will schedule three events in three transactions
          // 4. Now that the next signal's current value is initialized, we can have SwitchSignalStream emit the value
          //    IMPORTANT: This will be done IMMEDIATELY, without any delay because we're already inside `trx`.
          //    Conversely, any events scheduled in point (3) above will run AFTER `trx` is done.
          //    This is as desired. It lets SwitchSignalStream emit the next signal's initial value before
          //    emitting subsequent updates to it that might have been triggered by starting it.

          nextSignalTry.foreach(Protected.maybeWillStart)

          fireInnerValue(nextSignalTry, trx) // #Note[onStart,trx,loop]

          nextSignalTry.foreach { nextSignal =>
            nextSignal.addInternalObserver(internalEventObserver, shouldCallMaybeWillStart = false)
          }
        }

        // Remove temporary observer now that the transition happened (or was aborted – if !isStart).
        prevSignalTry.foreach(_.foreach(_.removeInternalObserver(InternalObserver.empty)))
      }
    }
  }

  override protected def onStart(): Unit = {
    super.onStart()
    parent.addInternalObserver(this, shouldCallMaybeWillStart = false)
    maybeCurrentSignalTry.foreach(_.foreach { currentSignal =>
      def hasMissedUpdate: Boolean = {
        Protected.lastUpdateId(currentSignal) != lastSeenSignalUpdateId
      }

      // Check this both now and inside the transaction. Before that runs, `parent` could
      // switch to another signal, which resets `lastSeenSignalUpdateId`. The inner check
      // would then pass even if we haven't missed anything.
      if (hasMissedUpdate) {
        // println(s"> init trx from SwitchSignalStream.onTry (same signal)")
        Transaction { trx =>
          // We could have already emitted this update, e.g. if we were restarted
          if (isStarted && hasMissedUpdate) {
            fireInnerValue(Success(currentSignal), trx) // #Note[onStart,trx,loop]
          }
        }
      }
      currentSignal.addInternalObserver(internalEventObserver, shouldCallMaybeWillStart = false)
    })
  }

  override protected def onStop(): Unit = {
    removeInternalObserverFromCurrentSignal()
    parent.removeInternalObserver(observer = this)
    super.onStop()
  }

  private def removeInternalObserverFromCurrentSignal(): Unit = {
    maybeCurrentSignalTry.foreach(_.foreach { currentSignal =>
      currentSignal.removeInternalObserver(internalEventObserver)
    })
  }
}
