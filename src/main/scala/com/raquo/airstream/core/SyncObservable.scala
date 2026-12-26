package com.raquo.airstream.core

/** Observable that can become pending for the purpose of synchronization - see Transaction for pending logic */
trait SyncObservable[+A] extends Observable[A] {

  /** Whether the current transaction will call [[syncFire]] on this observable. */
  private[airstream] def isPending: Boolean = {
    Transaction.currentTransaction().exists(_.containsPendingObservable(this))
  }

  /** Once the observable is pending, the transaction will call
    * [[syncFire]] on it when it's time.
    */
  private[airstream] def markAsPendingIn(transaction: Transaction): Unit = {
    if (!transaction.containsPendingObservable(this)) {
      // println(s"Marking $this as pending in $transaction")
      transaction.enqueuePendingObservable(this)
    }
  }

  /** This method is called after this pending observable has been resolved.
    *
    * Note: this can also be called if this observable was stopped since it became pending.
    */
  private[airstream] def syncFire(transaction: Transaction): Unit
}
