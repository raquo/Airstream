package com.raquo.airstream.split

import com.raquo.airstream.common.SignalWithStreamParent
import com.raquo.airstream.core.Protected
import com.raquo.airstream.state.WritableStrictSignal
import com.raquo.airstream.timing.SyncDelayStream

import scala.scalajs.js
import scala.util.{Success, Try}

// #TODO[Integrity] Should this extend LazyStrictSignal?
//  - I don't think so.
//  - LazyStrictSignal has logic in it that pulls from parent when we call tryNow()
//  - But this SplitChildSignal already has similar logic (getMemoizedValue)
//  - And SplitChildSignal does not technically depend on SplitSignal
//  - So with this setup, this is fine, as long as we understand that we can't
//    drive the parent split signal by trying to pull .now() from a child split signal
//  - This is probably fine, at least for Laminar use cases, because normally
//    the child split signals are unused / inaccessible if / when the parent
//    split signal is not running.

/** This signal MUST be sync delayed after the split signal to prevent it
  * from emitting unwanted events. The reason is... complicated.
  *
  * Also, this signal can be created and started while the real parent is emitting, e.g.
  * in the `project` callback, or when mounting its element in Laminar. It then starts
  * with the parent's new value, and also gets the parent's event for the same update. We
  * ignore that event, because we've already used that update, see
  * [[pullNewValueFromParent]].
  *
  * @param key This key that you're splitting by (e.g. `input.id` in case of `.split(_.id)`).
  *            It identifies the input value in the splittable collection that this signal belongs to.
  *
  * @param initialValue Note: this can get stale - always try to read memoized value first.
  *                     Note: after this Signal has used this value, we unset it (to None).
  *
  * @param getMemoizedValue get the latest memoized value and its corresponding parentLastUpdateId.
  */
private[airstream] class SplitChildSignal[K, M[_], A](
  override protected val parent: SyncDelayStream[M[A]],
  override val key: K,
  private var initialValue: Option[(A, Int)],
  getMemoizedValue: () => Option[(A, Int)]
)
extends KeyedStrictSignal[K, A]
with WritableStrictSignal[A]
with SignalWithStreamParent[M[A], A] {

  // This is about the real parent signal, not our `parent` stream. `-1` means that we
  // have no value yet, see the same variable in SignalWithSignalParent.
  private var _parentLastUpdateId: Int = -1

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  override protected def onWillStart(): Unit = {
    // dom.console.log(s"${this} onWillStart")

    Protected.maybeWillStart(parent)
    // Note that there is no deduplication at this stage. The typical distinctCompose
    // filtering is applied LATER, on top of this child signal's output.
    pullNewValueFromParent().foreach(setCurrentValue)
  }

  override protected def initialValueFromParent(): Try[A] = {
    pullNewValueFromParent().getOrElse(tryNow()) // #Note: Be careful to avoid infinite loop here
  }

  /** Sync to the parent signal. Returns `undefined` if we've already used its
    * latest update.
    *
    * This is similar to standard SignalWithSignalParent logic, except `val parent` is a
    * special timing stream, not the real parent signal, so we need to get the parent's
    * value and lastUpdateId in a special manner.
    */
  private def pullNewValueFromParent(): js.UndefOr[Try[A]] = {
    // - We try to look at the memoized value first, because
    //   it's possible that initialValue is outdated (e.g. if
    //   parent emitted after we created this child signal,
    //   but before we started this child signal
    // - But the memoized value is not always available, for
    //   example, it's not available if the child signal is
    //   started inside SplitSignal's render (`project`)
    //   callback, which is typical for Laminar use case.
    // - To be more precise, the child signal is usually started
    //   a bit later, when split signal emits the resulting
    //   collection, and it makes its way into the DOM.
    // - But, users could use .observe(parentCtx) in the
    //   callback, in which case, the memoized value would not
    //   yet be available.
    // - The `initialValue` actually exists for those cases.
    getMemoizedValue().orElse(initialValue) match {
      case Some((value, parentLastUpdateId)) if parentLastUpdateId != _parentLastUpdateId =>
        _parentLastUpdateId = parentLastUpdateId
        initialValue = None // No longer needed, and would be outdated after a restart
        Success(value)
      case _ =>
        js.undefined
    }
  }

  override protected def nextValueFromParent(parentValue: Try[M[A]]): js.UndefOr[Try[A]] = {
    // This ignores the event if we've already used this update, e.g. when we were started
    pullNewValueFromParent()
  }

}
