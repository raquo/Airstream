package com.raquo.airstream.map

import com.raquo.airstream.common.{InternalNextErrorObserver, SingleParentStream}
import com.raquo.airstream.core.{Observable, Protected, Transaction}
import com.raquo.airstream.core.AirstreamError.ErrorHandlingError

import scala.util.Try

/** This stream applies a `project` function to events fired by its parent and fires the resulting value
  *
  * This stream emits an error if the parent observable emits an error or if `project` throws
  *
  * If `recover` is defined and needs to be called, it can do the following:
  *  - Return Some(value) to make this stream emit value
  *  - Return None to make this stream ignore (swallow) this error
  *  - Not handle the error (meaning .isDefinedAt(error) must be false) to emit the original error
  *
  * If `recover` throws an exception, it will be wrapped in `ErrorHandlingError` and propagated.
  *
  * @param project Note: guarded against exceptions
  * @param recover Note: guarded against exceptions
  */
class MapStream[I, O](
  override protected val parent: Observable[I],
  project: I => O,
  recover: Option[PartialFunction[Throwable, Option[O]]]
) extends SingleParentStream[I, O] with InternalNextErrorObserver[I] {

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  override protected def onNext(nextParentValue: I, transaction: Transaction): Unit = {
    Try(project(nextParentValue)).fold(
      // We call `fireError` instead of `onError` here, as we don't want to call `recover`
      // if there's an error in `projectValue`. Currently this is only relevant to
      // `tapEachTry` as it's the only MapStream that specifies both `recoverError`
      // and a `projectValue` that can actually throw.
      fireError(_, transaction),
      fireValue(_, transaction)
    )
  }

  override protected def onError(nextError: Throwable, transaction: Transaction): Unit = {
    recover.fold(
      // if no `recover` specified, fire original error
      ifEmpty = fireError(nextError, transaction)
    ) { pf =>
      Try(pf.lift(nextError)).fold(
        pfError => {
          // if recover throws error, fire a wrapped error
          fireError(ErrorHandlingError(error = pfError, cause = nextError), transaction)
        },
        _.fold(
          // If recover was not applicable, fire original error
          fireError(nextError, transaction)
        ) { nextValueOpt =>
          // If recover was applicable and resulted in a new value, fire that value
          nextValueOpt.foreach(fireValue(_, transaction))
        }
      )
    }
  }
}
