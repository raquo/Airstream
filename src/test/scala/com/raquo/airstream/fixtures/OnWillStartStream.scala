package com.raquo.airstream.fixtures

import com.raquo.airstream.core.WritableStream

/** Stream that never emits anything, and runs `callback` in `onWillStart`. If that throws,
  * we don't catch it, unlike our own observables. See `notes/observables-principles.md`.
  */
class OnWillStartStream[A](callback: => Unit) extends WritableStream[A] {

  override protected val topoRank: Int = 1

  override protected def onWillStart(): Unit = callback
}
