package com.raquo.airstream.common

import com.raquo.airstream.core.{InternalObserver, Observable, Protected, WritableStream}

/** A simple stream that only has one parent. */
trait SingleParentStream[I, O] extends WritableStream[O] with InternalObserver[I] {

  protected val parent: Observable[I]

  override protected def onWillStart(): Unit = {
    // println(s"${this} > onWillStart")
    parent.addInternalObserver(this, shouldStart = false)
  }

  override protected def onStart(): Unit = {
    // println(s"${this} > onStart")
    Protected.maybeStart(parent)
    super.onStart()
  }

  override protected def onStop(): Unit = {
    parent.removeInternalObserver(observer = this)
    super.onStop()
  }
}
