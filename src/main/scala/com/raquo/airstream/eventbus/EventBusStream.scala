package com.raquo.airstream.eventbus

import com.raquo.airstream.common.InternalNextErrorObserver
import com.raquo.airstream.core.{Protected, Transaction, WritableStream}
import com.raquo.airstream.util.FeatureFlags
import com.raquo.ew.JsSet

import scala.annotation.nowarn

class EventBusStream[A] private[eventbus] (
  parentDisplayName: => String
) extends WritableStream[A] with InternalNextErrorObserver[A] {

  /** Starting or stopping a source can run user code that adds or removes sources, or
    * starts this bus again. So this list can change while we're looping over it, and the
    * loops can be nested.
    *
    * That's why this is a JS `Set`, not an array. Its `forEach` handles this well: it
    * never skips an item because another one was removed, it doesn't visit items that
    * were removed before their turn, and it does visit the ones that were added.
    */
  private val sources: JsSet[EventBusSource[A]] = JsSet.empty

  /** False from the beginning of our `onWillStart` until the beginning of our `onStart`.
    * At that time, we must only observe the sources, not start them, because other
    * observables that are starting together with us may not be ready yet.
    */
  // #TODO[Simplify] We could replace this flag by reading `stage`: when we're not
  //  stopped, it's the same as `stage` being `OnStart` or `Started`. But `stage` is
  //  private to `WritableObservable`, so we'd need to add a method there, only for this.
  private var isSafeToStartSources: Boolean = false

  /** Made more public to allow usage from WriteBus */
  override protected[eventbus] def hasObservers: Boolean = super.hasObservers

  override protected val topoRank: Int = 1

  private[eventbus] def addSource(source: EventBusSource[A]): Unit = {
    sources.add(source)
    if (!isStopped) {
      // `shared` for the same reason as in `addInternalObserver`
      Transaction.onStart.shared {
        startObservingSource(source)
        if (isSafeToStartSources) {
          Protected.maybeStart(source.stream)
        } else {
          // our own `onStart` will do this
        }
      }
    }
  }

  private[eventbus] def removeSource(source: EventBusSource[A]): Unit = {
    sources.delete(source)
    stopObservingSource(source)
  }

  /** Add our observer to the source, but don't start it yet. */
  private def startObservingSource(source: EventBusSource[A]): Unit = {
    if (!source.isObserved) {
      // This can run user code, so check if we still need to observe this source. We
      // don't if that code has:
      //  - restarted this bus: then we're already observing this source, or
      //  - stopped this bus, or removed this source.
      Protected.maybeWillStart(source.stream)
      if (!source.isObserved && !isStopped && sources.has(source)) {
        source.stream.addInternalObserver(this, shouldStart = false)
        source.isObserved = true
      } else {
        // Finish what `maybeWillStart` began. If the source has no observers, it will
        // then stop right away.
        Protected.maybeStart(source.stream)
      }
    }
  }

  private def stopObservingSource(source: EventBusSource[A]): Unit = {
    if (source.isObserved) {
      source.isObserved = false
      source.stream.removeInternalObserver(observer = this)
      // If we remove a source between our own `onWillStart` and `onStart`, it's only
      // half-started: it's already observing its parents, but it's waiting for us to
      // start it. It can't stop until it's fully started, so we need to start it here.
      // If it has no other observers, it will then stop right away. If the source is
      // already started or stopped, this does nothing.
      // #Note This limitation is known: we start it before other observables are ready,
      //  so its `start` callback can make them restart needlessly. To avoid that, we'd
      //  need to delay removing sources until our `onStart`.
      Protected.maybeStart(source.stream)
    }
  }

  /** @param ignoredTransaction normally EventBus emits all events in a new transaction, so it ignores whatever is provided. */
  override protected def onNext(nextValue: A, ignoredTransaction: Transaction): Unit = {
    // dom.console.log(s">>>>WBS.onNext($nextValue): hasObservers=$hasObservers")
    // dom.console.log(sources)

    // println(s"> init trx from EventBusStream(${nextValue})")

    Transaction { trx =>
      // #Note: see https://github.com/raquo/Airstream/issues/155 about hasObservers check
      if (hasObservers || (!FeatureFlags.V18_EVENTBUS_ISSTARTED_FIX_155: @nowarn("msg=deprecated"))) {
        fireValue(nextValue, trx)
      }
    }
  }

  /** Helper method to support batch emit using `WriteBus.emit` / `WriteBus.emitTry` */
  private[eventbus] def onNextWithSharedTransaction(nextValue: A, sharedTransaction: Transaction): Unit = {
    fireValue(nextValue, sharedTransaction)
  }

  /** Helper method to support batch emit using `WriteBus.emit` / `WriteBus.emitTry` */
  private[eventbus] def onErrorWithSharedTransaction(nextError: Throwable, sharedTransaction: Transaction): Unit = {
    fireError(nextError, sharedTransaction)
  }

  override protected def onError(nextError: Throwable, transaction: Transaction): Unit = {
    Transaction { trx =>
      // #Note: see https://github.com/raquo/Airstream/issues/155 about hasObservers check
      if (hasObservers || (!FeatureFlags.V18_EVENTBUS_ISSTARTED_FIX_155: @nowarn("msg=deprecated"))) {
        fireError(nextError, trx)
      }
    }
  }

  override protected def onWillStart(): Unit = {
    isSafeToStartSources = false
    sources.forEach(startObservingSource(_))
  }

  override protected def onStart(): Unit = {
    isSafeToStartSources = true
    sources.forEach { source =>
      Protected.maybeStart(source.stream)
    }
    super.onStart()
  }

  override protected def onStop(): Unit = {
    // dom.console.log("EventBusStream STOPPED!", this.toString)
    sources.forEach { source =>
      // A source's `stop` callback can start this bus again. Then we need the rest of the
      // sources, so they just keep running.
      if (isStopped) {
        stopObservingSource(source)
      }
    }
    super.onStop()
  }

  override protected def defaultDisplayName: String = parentDisplayName + ".events"
}
