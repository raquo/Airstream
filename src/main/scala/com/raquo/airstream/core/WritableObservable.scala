package com.raquo.airstream.core

import com.raquo.airstream.core.WritableObservable.Stage
import com.raquo.airstream.ownership.{Owner, Subscription}
import com.raquo.ew.JsArray

import scala.util.Try

trait WritableObservable[A] extends Observable[A] {

  // === A note on performance with error handling ===
  //
  // Signals remember their current value as Try[A], whereas
  // EventStream-s normally fire plain A values and do not need them
  // wrapped in Try. To make things more complicated, user-provided
  // callbacks like `project` in `.map(project)` need to be wrapped in
  // Try() for safety.
  //
  // A worst case performance scenario would see Airstream constantly
  // wrapping and unwrapping the values being propagated, initializing
  // many Success() objects as we walk along the observables dependency
  // graph.
  //
  // We avoid this by keeping the values unwrapped as much as possible
  // in event streams, but wrapping them in signals and state. When
  // switching between streams and memory observables and vice versa
  // we have to pay a small price to wrap or unwrap the value. It's a
  // miniscule penalty that doesn't matter, but if you're wondering
  // how we decide whether to implement onTry or onNext+onError in a
  // particular InternalObserver, this is one of the main factors.
  //
  // With this in mind, you can see fireValue / fireError / fireTry
  // implementations in EventStream and Signal are somewhat
  // redundant (non-DRY), but performance friendly.
  //
  // You must be careful when overriding these methods however, as you
  // don't know which one of them will be called, but they need to be
  // implemented to produce similar results

  protected def fireValue(nextValue: A, transaction: Transaction): Unit

  protected def fireError(nextError: Throwable, transaction: Transaction): Unit

  protected def fireTry(nextValue: Try[A], transaction: Transaction): Unit

  /** Note: Observer can be added more than once to an Observable.
    * If so, it will observe each event as many times as it was added.
    */
  protected val externalObservers: ObserverList[Observer[A]] = new ObserverList(JsArray())

  /** Note: This is enforced to be a Set outside of the type system #performance */
  protected val internalObservers: ObserverList[InternalObserver[A]] = new ObserverList(JsArray())

  /** We need [[Stage.Ready]] to prevent onWillStart from running twice in weird cases
    * (we have a test for that).
    *
    * We can't rely on the number of observers to know if we've started, because user code
    * can add and remove observers before we start, see [[maybeStart]].
    */
  private var stage: Stage = Stage.Stopped

  override def addObserver(observer: Observer[A])(implicit owner: Owner): Subscription = {
    // dom.console.log(s"// ${this} addObserver ${observer}")
    Transaction.onStart.shared({
      maybeWillStart()
      val subscription = addExternalObserver(observer, owner)
      onAddedExternalObserver(observer)
      maybeStart()
      subscription
    }, when = !isStarted)
  }

  /** Subscribe an external observer to this observable */
  override protected def addExternalObserver(observer: Observer[A], owner: Owner): Subscription = {
    val subscription = new Subscription(owner, () => removeExternalObserver(observer))
    externalObservers.push(observer)
    // dom.console.log(s"Adding subscription: $subscription")
    subscription
  }

  /** Child observable should call this method on its parents when it is started.
    * This observable calls [[onStart]] if this action has given it its first observer (internal or external).
    */
  override protected[airstream] def addInternalObserver(observer: InternalObserver[A], shouldCallMaybeWillStart: Boolean): Unit = {
    // println(s"$this > aio   shouldCallMaybeWillStart=$shouldCallMaybeWillStart")
    Transaction.onStart.shared({
      if (!isStarted && shouldCallMaybeWillStart) {
        maybeWillStart()
      }
      // println(s"$this < aio")
      internalObservers.push(observer)
      maybeStart()
    }, when = !isStarted)
  }

  /** Child observable should call parent.removeInternalObserver(childInternalObserver) when it is stopped.
    * This observable calls [[onStop]] if this action has removed its last observer (internal or external).
    */
  override protected[airstream] def removeInternalObserverNow(observer: InternalObserver[A]): Unit = {
    val removed = internalObservers.removeObserverNow(observer)
    if (removed) {
      maybeStop()
    }
  }

  override protected[airstream] def removeExternalObserverNow(observer: Observer[A]): Unit = {
    val removed = externalObservers.removeObserverNow(observer)
    if (removed) {
      maybeStop()
    }
  }

  override protected def maybeWillStart(): Unit = {
    // println(s"$this > maybeWillStart")
    if (stage == Stage.Stopped) {
      onWillStart()
      stage = Stage.Ready
    }
  }

  private def maybeStart(): Unit = {
    // User code can run while an observer is being added, e.g. when this is a signal, and
    // the observer gets its initial value. User code can add and remove observers, so
    // the check here is fairly involved:
    // - `Ready`: start even if the new observer is already gone, (we'll stop right away below).
    //   Otherwise, we and our parents would skip `onWillStart` next time.
    // - `Stopped`: we were stopped while adding this observer. Start again if it's still
    //   here, but note: it's too late for `onWillStart`, e.g. a signal could miss an event.
    // - `Started`: we're already running, no need to call onStart().
    if (stage == Stage.Ready || (stage == Stage.Stopped && numAllObservers > 0)) {
      stage = Stage.Started
      onStart()
    }
    // If starting ran user code that removed all observers, we should stop.
    maybeStop()
  }

  private def maybeStop(): Unit = {
    if (stage == Stage.Started && numAllObservers == 0) {
      // We've just removed last observer
      // Reset this before calling `onStop`, because that can run user code that starts this
      // observable again.
      stage = Stage.Stopped
      onStop()
    }
  }

  override protected def numAllObservers: Int = externalObservers.length + internalObservers.length
}

object WritableObservable {

  private sealed trait Stage

  private object Stage {

    case object Stopped extends Stage

    /** `onWillStart` is done, but `onStart` hasn't been called yet. */
    case object Ready extends Stage

    /** From `onStart` until `onStop`. */
    case object Started extends Stage
  }
}
