package com.raquo.airstream.flatten

import com.raquo.airstream.core.{EventStream, Protected, Signal, Transaction, WritableStream}

/** This flattens an EventStream [ Signal[A] ] into an EventStream[A]
  *
  * When this stream is started, it re-emits the current value of the last signal emitted by `parent`
  * (including any updates to it, until it switches to the next signal).
  */
class SwitchSignalStream[A](
  parent: EventStream[Signal[A]]
) extends WritableStream[A] with SwitchSignalObservable[A] {

  override protected val topoRank: Int = 1

  // Streams don't remember their events, so we can't have missed an update to the error.
  override protected def updateIdOfParentError: Int = 0

  override protected def onWillStart(): Unit = {
    Protected.maybeWillStart(parent)
    maybeObservedCurrentSignal.foreach(Protected.maybeWillStart(_))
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
    addObserverToCurrentSignal()
  }

  override protected def onStop(): Unit = {
    removeObserverFromCurrentSignal()
    parent.removeInternalObserver(observer = this)
    super.onStop()
  }
}
