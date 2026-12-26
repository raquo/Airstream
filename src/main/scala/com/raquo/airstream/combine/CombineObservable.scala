package com.raquo.airstream.combine

import com.raquo.airstream.common.InternalParentObserver
import com.raquo.airstream.core.{SyncObservable, Transaction, WritableObservable}
import com.raquo.airstream.core.AirstreamError.CombinedError
import com.raquo.ew.JsArray
import org.scalajs.dom

import scala.util.{Failure, Success, Try}

trait CombineObservable[A] extends SyncObservable[A] { this: WritableObservable[A] =>

  /** This should only be called when all inputs are ready.
    * It will throw if the required parent values are missing.
    */
  protected def combinedValue: Try[A]

  /** Parent observers are not immediately active. onStart/onStop regulates that. */
  protected val parentObservers: JsArray[InternalParentObserver[?]]

  // @TODO[Elegance] Not a fan of how inputsReady couples this to its subclasses
  /** Check whether inputs (parent observables' values) are all available to be combined. */
  protected def inputsReady: Boolean

  /** Implementations should call this instead of .fireValue() / .fireTry()
    * Transaction will call `syncFire` when it's time, and that in turn will
    * evaluate combinedValue and call .fireTry()
    */
  protected def onInputsReady(transaction: Transaction): Unit = {
    markAsPendingIn(transaction)
  }

  /** This method is called after this pending observable has been resolved */
  override private[airstream] def syncFire(transaction: Transaction): Unit = {
    // If we were stopped since we became pending, some of our parents may have stopped
    // too, before they got to update. Don't combine their values then, they might not
    // belong together. Signals will catch up with their parents when they're restarted.
    if (isStarted) {
      // Keep this defensive readiness check; readiness is inexpensive to test.
      if (inputsReady) {
        fireTry(combinedValue, transaction)
      } else {
        // Users, please report this warning to me if you see it.
        dom.console.warn("CombineObservable: inputs not ready when syncFire")
      }
    }
  }

  override protected def onStart(): Unit = {
    parentObservers.forEach(_.addToParent(shouldCallMaybeWillStart = false))
    super.onStart()
  }

  override protected def onStop(): Unit = {
    parentObservers.forEach(_.removeFromParent())
    super.onStop()
  }

}

object CombineObservable {

  def tupleCombinator[A, B, O](combinator: (A, B) => O)(try1: Try[A], try2: Try[B]): Try[O] = {
    if (try1.isSuccess && try2.isSuccess) {
      Success(combinator(try1.get, try2.get))
    } else {
      Failure(CombinedError(List(try1.toEither.left.toOption, try2.toEither.left.toOption)))
    }
  }

  def jsArrayCombinator[A, B](trys: JsArray[Try[A]], combinator: JsArray[A] => B): Try[B] = {
    var allSuccess: Boolean = true
    trys.forEach { t =>
      if (t.isFailure) {
        allSuccess = false
      }
    }
    if (allSuccess) {
      val values = trys.map(_.get)
      Success(combinator(values))
    } else {
      val errors = trys.map {
        case Failure(err) => Some(err)
        case _ => None
      }.asScalaJs.toSeq
      Failure(CombinedError(errors))
    }
  }

}
