package com.raquo.airstream.core

import scala.util.{Failure, Success, Try}

/** Operators related to bringing values from the error channel into the main channel */
trait RecoverOps[+Self[+_], +A] {

  /** Run a callback for every error, without affecting error propagation.
    *
    * @note The resulting observable is lazy, so the callback will only be run if it has observers.
    */
  def tapEachError[U](f: Throwable => U): Self[A] = {
    mapRecover(identity, tapError(f))
  }

  /** Execute a side-effecting callback on every event or update, including errors.
    * This does not affect error propagation.
    *
    * @param callback Exceptions here are emitted as errors. If the callback throws when it
    *                 processes an error, both errors are emitted as one `ErrorHandlingError`.
    *
    * @note The resulting observable is lazy, so the callback will only be run if it has observers.
    *
    * @see [[com.raquo.airstream.map.MapOps.tapEach]], [[tapEachError]]
    */
  def tapEachTry[U](callback: Try[A] => U): Self[A] = {
    mapRecover(
      projectValue = value => {
        callback(Success(value)) // same as tapEach, but inlined as RecoverOps does not depend on MapOps
        value
      },
      recoverError = tapError { err =>
        callback(Failure(err))
      }
    )
  }

  /** Make a `recoverError` argument for [[mapRecover]] that runs `f`, but does not recover. */
  private def tapError[U](f: Throwable => U): PartialFunction[Throwable, Option[A]] = {
    // #TODO[API] To get rid of the hacks, we need mapRecover to handle
    //  `Try[A] => Try[B]` but this is a significant change in the MapStream / MapSignal capability.
    // This is a hacky partial function that calls f(err)
    // without affecting the error propagation. It is crucial
    // that this function is NOT defined for `err`, so that
    // mapRecover does not swallow the error.
    // #Warning: mapRecover impl. must only call .isDefinedAt once per event
    //  to avoid `f` being called multiple times. We achieve this with pf.lift.
    new PartialFunction[Throwable, Option[A]] {
      override def isDefinedAt(err: Throwable): Boolean = {
        f(err)
        false
      }

      override def apply(err: Throwable): Option[A] = {
        throw new Exception(s"tapError: executing pf.apply for ${err}. This is a bug in Airstream.")
      }
    }
  }

  // @TODO[API] I don't like the Option[O] output type here very much. We should consider a sentinel error object instead (need to check performance). Or maybe add a recoverOrSkip method or something?
  /** @param pf Note: guarded against exceptions */
  def recover[B >: A](pf: PartialFunction[Throwable, Option[B]]): Self[B] = {
    mapRecover(identity, pf)
  }

  def recoverIgnoreErrors: Self[A] = {
    recover[A](_ => None)
  }

  /** Convert this to an observable that emits Failure(err) instead of erroring */
  def recoverToTry: Self[Try[A]] = {
    mapRecover(Success(_), err => Some(Failure(err)))
  }

  /** Convert this to an observable that emits Left(err) instead of erroring */
  def recoverToEither: Self[Either[Throwable, A]] = {
    mapRecover(Right(_), err => Some(Left(err)))
  }

  // #TODO[Integrity,API] this offers filtering on the error channel, but Signals can't safely do filtering.
  //  - We had to introduce `InitialValueError` to handle that edge case for now as of 18.0.0-M3.
  //  - Corollary: Signals can't do `recoverIgnoreErrors` without becoming a PartialSignal or providing a fallbackInitialValue
  /** If `recover` is defined and needs to be called, it can do the following:
    *  - Return Some(value) to make this observable emit `value`
    *  - Return None to make this observable ignore (swallow) this error
    *    - #Warning: we're unable to swallow a Signal's initial value
    *  - Not handle the error (meaning .isDefinedAt(error) must be false) to emit the original error
    *
    * If `recover` throws an exception, it will be wrapped in `ErrorHandlingError` and propagated.
    */
  protected def mapRecover[B](
    projectValue: A => B,
    recoverError: PartialFunction[Throwable, Option[B]]
  ): Self[B]

}
