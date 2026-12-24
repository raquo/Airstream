package com.raquo.airstream.custom

import com.raquo.airstream.core.{AirstreamError, Transaction, WritableObservable}
import com.raquo.airstream.custom.CustomSource._

import scala.util.Try

// @TODO[Docs] Write docs and link to that.

/** Base functionality for a custom observable based on start and stop callbacks.
  *
  * Every event that you fire is sent in its own transaction, including those that you
  * fire on start. So, if you need several related values from the same external source,
  * don't create a custom source for each of them, as combining those causes glitches.
  * Instead, create one custom source, and derive the values from it with `map`.
  *
  * See:
  *  - [[com.raquo.airstream.custom.CustomStreamSource]]
  *  - [[com.raquo.airstream.custom.CustomSignalSource]]
  */
trait CustomSource[A] extends WritableObservable[A] {

  protected val config: Config

  // --

  /** CustomSource is intended for observables that don't synchronously depend on other observables. */
  override protected val topoRank: Int = 1

  protected var startIndex: StartIndex = 0

  override protected def onWillStart(): Unit = {
    startIndex += 1
    config.onWillStart()
  }

  override protected def onStart(): Unit = {
    Try(config.onStart()).recover[Unit] {
      case err: Throwable => Transaction(fireError(err, _))
    }
    super.onStart()
  }

  override protected def onStop(): Unit = {
    // Must catch errors here, because the caller likely has more to do after this,
    // e.g. stop other sources, or send the current event to other observers.
    try {
      config.onStop()
    } catch {
      case err: Throwable => AirstreamError.sendUnhandledError(err)
    }
    super.onStop()
  }
}

object CustomSource {

  /** See docs for custom sources */
  final class Config private (
    val onWillStart: () => Unit,
    val onStart: () => Unit,
    val onStop: () => Unit
  ) { self =>

    /** Create a version of a config that only runs start / stop if the predicate passes.
      *  - `start` will be run when the CustomSource is about to start
      *    if `passes` returns true at that time
      *  - `stop` will be run when the CustomSource is about to stop
      *    if your `start` code ran the last time CustomSource started
      */
    def when(passes: () => Boolean): Config = {
      var passed = false
      new Config(
        onWillStart = () => {
          passed = passes()
          if (passed) {
            self.onWillStart()
          }
        },
        onStart = () => {
          if (passed) {
            self.onStart()
          }
        },
        onStop = () => {
          if (passed) {
            // Reset this first, because `onStop` can start the source again.
            passed = false
            self.onStop()
          }
        }
      )
    }
  }

  object Config {

    def apply(
      onWillStart: () => Unit,
      onStart: () => Unit,
      onStop: () => Unit
    ): Config = {
      new Config(onWillStart, onStart, onStop)
    }

    def apply(
      onStart: () => Unit,
      onStop: () => Unit
    ): Config = {
      new Config(onWillStart = () => (), onStart, onStop)
    }
  }

  type StartIndex = Int

  type FireValue[A] = A => Unit

  type FireError = Throwable => Unit

  type SetCurrentValue[A] = Try[A] => Unit

  type GetCurrentValue[A] = () => Try[A]

  type GetStartIndex = () => StartIndex

  type GetIsStarted = () => Boolean
}
