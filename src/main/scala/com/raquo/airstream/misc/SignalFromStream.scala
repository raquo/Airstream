package com.raquo.airstream.misc

import com.raquo.airstream.common.SignalWithStreamParent
import com.raquo.airstream.core.{EventStream, Protected}
import com.raquo.airstream.util.tryOrFailure

import scala.scalajs.js
import scala.util.Try

class SignalFromStream[A](
  override protected val parent: EventStream[A],
  pullInitialValue: => Try[A],
  cacheInitialValue: Boolean
) extends SignalWithStreamParent[A, A] {

  private var hasEmittedEvents = false

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  override protected def onWillStart(): Unit = {
    super.onWillStart()
    maybeInitialValue.foreach(setCurrentValue)
  }

  override protected def initialValueFromParent(): Try[A] = {
    maybeInitialValue.getOrElse(tryNow())
  }

  private def maybeInitialValue: js.UndefOr[Try[A]] = {
    // #Note See also SplitChildSignal and CustomSignalSource for similar logic
    // #Note This can be called from inside tryNow(), so make sure to avoid an infinite loop
    if (maybeLastSeenCurrentValue.isEmpty) {
      // Signal has no current value – first time this is called
      tryOrFailure(pullInitialValue)
    } else if (!hasEmittedEvents && !cacheInitialValue) {
      // Signal has current value, has not emitted yet, and we're pulling a fresh one
      // Essentially, we keep its value in sync with the `pullInitialValue` expression
      // on every restart. #TODO[API] Not sure if this is a good default, to be honest.
      tryOrFailure(pullInitialValue)
    } else {
      js.undefined
    }
  }

  override protected def nextValueFromParent(parentValue: Try[A]): js.UndefOr[Try[A]] = {
    hasEmittedEvents = true
    parentValue
  }
}
