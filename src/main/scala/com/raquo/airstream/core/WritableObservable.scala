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

  override protected def numObservers: Int = externalObservers.length + internalObservers.length

  /** Starting takes two steps, `onWillStart` and `onStart`, and both can run user code
    * that adds or removes our observers. So, the number of observers doesn't tell us
    * which step we're at.
    *
    * Whoever began a step also finishes it. Nested calls don't run it again, and don't
    * stop us in the middle of it.
    */
  private var stage: Stage = Stage.Stopped

  /** False from the beginning of `onWillStart` until the beginning of `onStop`.
    *
    * This is about our lifecycle. [[hasObservers]] is about who needs us, and while we're
    * starting, they can say different things.
    */
  protected def isStopped: Boolean = stage == Stage.Stopped

  private var _startIndex: Int = 0

  /** How many times we were started, including failed starts. `0` if never started. This
    * increases right before every `onWillStart`, and doesn't change when we stop.
    *
    * Use this if your observable does something with a delay, e.g. in a timer or in a new
    * transaction. By then, it could have been stopped, and maybe even started again. To
    * check that it's still the same run, save `startIndex` in `onStart`, and then check
    * `!isStopped && startIndex == savedStartIndex`.
    */
  protected def startIndex: Int = _startIndex

  override def addObserver(observer: Observer[A])(implicit owner: Owner): Subscription = {
    // dom.console.log(s"// ${this} addObserver ${observer}")
    // We need `shared` even if we're already running. When the new observer gets the
    // signal's initial value, it can update a Var. That update must wait until the
    // observer is done.
    Transaction.onStart.shared {
      // Whether we need to remove the observer when the subscription is killed. If
      // `owner` refuses the subscription, we never add the observer. We must not remove
      // it then: the same observer could have been added earlier, with another owner.
      var isAdded = false
      // Do this before starting anything, because `owner` can refuse the subscription, by
      // throwing or killing it, e.g. if the owner is already dead.
      val subscription = new Subscription(
        owner,
        cleanup = () => if (isAdded) removeExternalObserver(observer)
      )
      if (!subscription.isKilled) {
        try {
          maybeWillStart()
          // Check again, because `onWillStart` can run user code that kills the owner
          if (!subscription.isKilled) {
            isAdded = true
            externalObservers.push(observer)
            onAddedExternalObserver(observer)
          }
        } finally {
          if (!isAdded && !subscription.isKilled) {
            // `onWillStart` has thrown. Don't leave an unused subscription in the owner.
            subscription.kill()
          }
          // Even if we haven't added the observer. If we don't have any observers then,
          // we'll stop right away, and remove our observers from our parents.
          maybeStart()
        }
      }
      subscription
    }
  }

  override protected[airstream] def addInternalObserver(
    observer: InternalObserver[A],
    shouldStart: Boolean
  ): Unit = {
    Transaction.onStart.shared {
      maybeWillStart()
      internalObservers.push(observer)
      if (shouldStart) {
        maybeStart()
      }
    }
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
    if (stage == Stage.Stopped) {
      stage = Stage.OnWillStart
      _startIndex += 1
      try {
        onWillStart()
        stage = Stage.OnWillStartDone
      } catch {
        case err: Throwable =>
          // We may have already added our observers to some of our parents. Finish
          // starting, and then stop, to remove them. Then we can try again the next time.
          stage = Stage.OnWillStartDone
          maybeStart()
          throw err
      }
    }
  }

  override protected def maybeStart(): Unit = {
    // Start even if the observers are already gone. This also starts and then stops our
    // parents, otherwise they would keep the observers that we added in `onWillStart`.
    if (stage == Stage.OnWillStartDone) {
      stage = Stage.OnStart
      // Some streams need this in `onStart`, e.g. `signal.toStream`. We're usually in a
      // `shared` block already, but not if `flatMapSwitch` is switching to a new signal.
      Transaction.onStart.shared {
        try {
          onStart()
        } catch {
          case err: Throwable => fireStartError(err)
        }
      }
      stage = Stage.Started
      maybeStop() // In case our observers were removed before we got here
    }
  }

  /** Emit the error that [[onStart]] has thrown. If we threw it, whoever is starting us
    * would have to handle it, but our observers are the ones that need to know about it.
    */
  private def fireStartError(err: Throwable): Unit = {
    val failedStartIndex = startIndex
    Transaction { trx =>
      if (hasObservers && startIndex == failedStartIndex) {
        fireError(err, trx)
      } else {
        // Since the error happened, we have been stopped, or maybe even started again
        // successfully – in those cases firing the error is not useful, so we report
        // it to unhandled instead.
        AirstreamError.sendUnhandledError(err)
      }
    }
  }

  private def maybeStop(): Unit = {
    if (stage == Stage.Started && numObservers == 0) {
      // We've just removed last observer
      // Reset this before calling `onStop`, because that can run user code that starts this
      // observable again.
      stage = Stage.Stopped
      onStop()
    }
  }
}

object WritableObservable {

  sealed private trait Stage

  private object Stage {

    case object Stopped extends Stage

    /** `onWillStart` is running. */
    case object OnWillStart extends Stage

    /** `onWillStart` is done, but `onStart` hasn't been called yet. */
    case object OnWillStartDone extends Stage

    /** `onStart` is running. */
    case object OnStart extends Stage

    /** From the end of `onStart` until `onStop`. */
    case object Started extends Stage
  }
}
