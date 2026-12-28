package com.raquo.airstream.debug

import com.raquo.airstream.common.SignalWithSignalParent
import com.raquo.airstream.core.{AirstreamError, Protected, Signal, Transaction}
import com.raquo.airstream.core.AirstreamError.DebugError

import scala.util.Try

/** See [[DebugOps]] and [[DebugSignalOps]] for user-facing debug methods */
class DebuggerSignal[A](
  override protected val parent: Signal[A],
  override protected val debugger: Debugger[A]
)
extends SignalWithSignalParent[A, A]
with DebuggerObservable[A] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  override protected def defaultDisplayName: String = DebuggerObservable.defaultDisplayName(parent)

  override protected def valueFromParent(parentValue: Try[A]): Try[A] = {
    // If this signal is running, we report this update with `onFire` instead
    if (!hasObservers) {
      try {
        debugger.onEvalFromParent(parentValue)
      } catch {
        case err: Throwable =>
          val maybeCause = parentValue.toEither.left.toOption
          AirstreamError.sendUnhandledError(DebugError(err, cause = maybeCause))
      }
    }
    parentValue
  }

  override protected def notifyObservers(nextValue: Try[A], transaction: Transaction): Unit = {
    debugFireTry(nextValue)
    super.notifyObservers(nextValue, transaction)
  }

  override protected def onStart(): Unit = {
    super.onStart()
    debugOnStart()
    debugFireTry(tryNow())
  }

  override protected def onStop(): Unit = {
    super.onStop()
    debugOnStop()
  }
}
