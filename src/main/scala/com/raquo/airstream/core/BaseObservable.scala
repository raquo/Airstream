package com.raquo.airstream.core

import com.raquo.airstream.debug.DebugOps
import com.raquo.airstream.distinct.DistinctOps
import com.raquo.airstream.flatten.{AllowFlatMap, FlattenStrategy, MergingStrategy, SwitchingStrategy}
import com.raquo.airstream.map.MapOps
import com.raquo.airstream.ownership.{Owner, Subscription}
import com.raquo.airstream.status.{FlatMapStatusObservable, Status}
import com.raquo.ew.JsArray

import scala.annotation.unused
import scala.scalajs.js
import scala.util.Try

/** This trait represents a reactive value that can be subscribed to.
  *
  * It has only one direct subtype, [[Observable]], which in turn has two direct subtypes, [[EventStream]] and [[Signal]].
  *
  * [[BaseObservable]] is the same as [[Observable]], it just lives in a separate trait for technical reasons (the Self type param).
  *
  * All Observables are lazy. An Observable starts when it gets its first observer (internal or external),
  * and stops when it loses its last observer (again, internal or external).
  *
  * Basic idea: Lazy Observable only holds references to those children that have any observers
  * (either directly on themselves, or on any of their descendants). What this achieves:
  *  - Stream only propagates its value to children that (directly or not) have observers
  *  - Stream calculates its value only once regardless of how many observers / children it has)
  *    (so, all streams are "hot" observables)
  *  - Stream doesn't hold references to Streams that no one observes, allowing those Streams
  *    to be garbage collected if they are otherwise unreachable (which they should become
  *    when their subscriptions are killed by their owners)
  *
  * #Warning: The [[Self]] kind must be either of: [[Observable]], [[EventStream]], or [[Signal]].
  *  - It must NOT be a more specific type, otherwise [[matchStreamOrSignalAsSelf]] will break.
  */
trait BaseObservable[+Self[+_] <: Observable[?], +A]
extends Source[A]
with Named
with MapOps[Self, A]
with RecoverOps[Self, A]
with DistinctOps[Self[A], A]
with DebugOps[Self, A] {

  @inline implicit protected def protectedAccessEvidence: Protected = Protected.protectedAccessEvidence

  /** Note: Use Protected.topoRank(observable) to read another observable's topoRank if needed */
  protected val topoRank: Int

  override def debugTopoRank: Int = topoRank

  /** #WARNING: DO NOT USE THIS METHOD. Use flatMapSwitch... but actually learn about flatmapping first.
    * See https://github.com/raquo/Airstream/#flattening-observables
    */
  @inline def flatMap[B, Inner[_], Output[+_] <: Observable[?]](
    project: A => Inner[B]
  )(implicit
    strategy: SwitchingStrategy[Self, Inner, Output],
    @unused allowFlatMap: AllowFlatMap
  ): Output[B] = {
    strategy.flatten(map(project))
  }

  /** Alias to flatMapSwitch(_ => s) */
  @inline def flatMapTo[B, Inner[_], Output[+_] <: Observable[?]](
    s: => Inner[B]
  )(implicit strategy: SwitchingStrategy[Self, Inner, Output]
  ): Output[B] = {
    strategy.flatten(map(_ => s))
  }

  /** @param project Note: guarded against exceptions */
  @inline def flatMapSwitch[B, Inner[_], Output[+_] <: Observable[?]](
    project: A => Inner[B]
  )(implicit strategy: SwitchingStrategy[Self, Inner, Output]
  ): Output[B] = {
    strategy.flatten(map(project))
  }

  /** @param project Note: guarded against exceptions */
  @inline def flatMapMerge[B, Inner[_], Output[+_] <: Observable[?]](
    project: A => Inner[B]
  )(implicit strategy: MergingStrategy[Self, Inner, Output]
  ): Output[B] = {
    strategy.flatten(map(project))
  }

  /** @param project Note: guarded against exceptions */
  @inline def flatMapCustom[B, Inner[_], Output[+_] <: Observable[?]](
    project: A => Inner[B]
  )(
    strategy: FlattenStrategy[Self, Inner, Output]
  ): Output[B] = {
    strategy.flatten(map(project))
  }

  /** Based on [[flatMapSwitch]], but tracks the status of input and output to flatMap. See [[Status]]. */
  def flatMapWithStatus[B](project: A => EventStream[B]): Self[Status[A, B]] = {
    FlatMapStatusObservable[A, B, Self](this, project)
  }

  // Removed because IntelliJ can't handle this overload if you specify a `project` that is case-based like `{ case (Some(...), bar) => ... }`
  // If needed, we can add it back under a different name, e.g. flatMapToWithStatus
  /** Shorthand for `flatMapWithStatus(_ => innerStream)`. */
  // def flatMapWithStatus[B](innerStream: => EventStream[B]): Self[Status[A, B]] = {
  //   flatMapWithStatus(_ => innerStream)
  // }

  def toStreamIfSignal[B >: A](ifSignal: Signal[A] => EventStream[B]): EventStream[B] = {
    matchStreamOrSignal(identity, ifSignal)
  }

  def toSignalIfStream[B >: A](ifStream: EventStream[A] => Signal[B]): Signal[B] = {
    matchStreamOrSignal(ifStream, identity)
  }

  /** Convert this observable to a signal of Option[A]. If it is a stream, set initial value to None. */
  def toWeakSignal: Signal[Option[A]] = {
    matchStreamOrSignal(
      ifStream = _.map(Some(_)).toSignal(initial = None, cacheInitialValue = true),
      ifSignal = _.map(Some(_))
    )
  }

  def matchStreamOrSignal[B](
    ifStream: EventStream[A] => B,
    ifSignal: Signal[A] => B
  ): B = {
    this match {
      case stream: EventStream[A @unchecked] => ifStream(stream)
      case signal: Signal[A @unchecked] => ifSignal(signal)
      case _ => throw new Exception("All Observables must extend EventStream or Signal")
    }
  }

  /** Similar to matchStreamOrSignal, but has to return Self[B] – required for some generic coding patterns. */
  def matchStreamOrSignalAsSelf[B](
    ifStream: EventStream[A] => EventStream[B],
    ifSignal: Signal[A] => Signal[B]
  ): Self[B] = {
    matchStreamOrSignal(ifStream, ifSignal)
      .asInstanceOf[Self[B]] // #Safe as long as we respect the contract on Self type – see scaladoc at the top of this file.
  }

  /** Create an external observer from a function and subscribe it to this observable.
    *
    * Note: since you won't have a reference to the observer, you will need to call Subscription.kill() to unsubscribe
    */
  def foreach(onNext: A => Unit)(implicit owner: Owner): Subscription = {
    val observer = Observer(onNext)
    addObserver(observer)(owner)
  }

  /** Subscribe an external observer to this observable */
  def addObserver(observer: Observer[A])(implicit owner: Owner): Subscription

  protected def onAddedExternalObserver(observer: Observer[A]): Unit

  /** Add an observer. This always calls [[maybeWillStart]], so if we aren't started yet,
    * we're at least ready to start after this.
    *
    * If the child is starting too, that takes two steps:
    *  - In its [[onWillStart]], it calls this with `shouldStart = false` on its parents.
    *  - In its [[onStart]], it calls [[maybeStart]] on them.
    *
    * User code can run between these two steps, and it can remove other observers of the
    * parent. The parent must not stop then, because the child needs it. It doesn't,
    * because it already has the child's observer.
    *
    * @param shouldStart
    *   - `true` if the child is already running, e.g. when it switches to a new parent.
    *     This also starts us, if we aren't running yet.
    *   - `false` if the child is only starting, see above. This must be followed by
    *     [[maybeStart]], even if the observer was removed since then. That also cleans
    *     up: without observers, we stop right after.
    */
  protected[airstream] def addInternalObserver(
    observer: InternalObserver[A],
    shouldStart: Boolean
  ): Unit

  /** Note: do not expose this to end users. See https://github.com/raquo/Airstream/issues/10
    *
    * Removal still happens synchronously, just after we're done iterating over this observable's observers,
    * to avoid interference with that logic.
    *
    * Note: The delay is necessary not just because of interference with actual while(index < observers.length)
    * iteration, but also because on a high level it is too risky to remove observers from arbitrary observables
    * while the propagation is running. This would mean that some graphs would not propagate fully, which would
    * break very basic expectations of end users.
    *
    * UPDATE: In 15.0.0 we made the observable removal delay more fine grained – previously we would wait until
    * the whole transaction completed before removing observers, now we only wait until this observable's
    * iteration is done. This helped us fix https://github.com/raquo/Airstream/issues/95
    *
    * Note: To completely unsubscribe an Observer from this Observable, you need to remove it as many times
    * as you added it to this Observable.
    */
  protected[airstream] def removeExternalObserver(
    observer: Observer[A]
  ): Unit = {
    if (isSafeToRemoveObserver) {
      // remove right now – useful for efficient recursive removals
      removeExternalObserverNow(observer)
    } else {
      // schedule removal to happen when it's safe
      getOrCreatePendingObserverRemovals.push(() => removeExternalObserverNow(observer))
    }
  }

  /** Safely remove internal observer (such that it doesn't interfere with iteration over the list of observers).
    * Removal still happens synchronously, just after we're done iterating over this observable's observers.
    *
    * Child observable should call this method on its parents when it is stopped.
    */
  protected[airstream] def removeInternalObserver(observer: InternalObserver[A]): Unit = {
    if (isSafeToRemoveObserver) {
      // remove right now – useful for efficient recursive removals
      removeInternalObserverNow(observer)
    } else {
      // schedule removal to happen when it's safe
      getOrCreatePendingObserverRemovals.push(() => removeInternalObserverNow(observer))
    }
  }

  /** Child observable should call removeInternalObserver(parent, childInternalObserver) when it is stopped.
    * This observable calls [[onStop]] if this action has removed its last observer (internal or external).
    */
  protected[airstream] def removeInternalObserverNow(observer: InternalObserver[A]): Unit

  protected[airstream] def removeExternalObserverNow(observer: Observer[A]): Unit

  /** Total number of internal and external observers */
  protected def numObservers: Int

  @deprecated("numAllObservers renamed to numObservers", since = "18.0.0-M6")
  protected def numAllObservers: Int = numObservers

  /** Does anyone need us right now?
    *
    * Strictly speaking, this is not exactly the same as observable being started.
    * While we're starting, we can already have observers before [[onStart]] fires,
    * and we can lose them all before it's done starting, if user code removes them
    * while starting.
    */
  protected def hasObservers: Boolean = numObservers > 0

  @deprecated(
    "isStarted is now called hasObservers, because that's what it checks. It's not the same as being started. If you need to know where the observable is in its lifecycle, use WritableObservable's isStopped instead. See notes/observables-principles.md",
    since = "18.0.0-M6"
  )
  protected def isStarted: Boolean = hasObservers

  protected var isSafeToRemoveObserver: Boolean = true

  /** Observer removals scheduled to run as soon as this observable's event propagation finishes.
    * Only put calls to `removeInternalObserverNow` and `removeExternalObserverNow` here, no custom logic.
    */
  protected var maybePendingObserverRemovals: js.UndefOr[JsArray[() => Unit]] = js.undefined

  protected def getOrCreatePendingObserverRemovals: JsArray[() => Unit] = {
    maybePendingObserverRemovals.getOrElse {
      val newArray = JsArray[() => Unit]()
      maybePendingObserverRemovals = newArray
      newArray
    }
  }

  /** The first of the two steps of starting, called right before [[onStart]]. It should:
    *  - Add our observer to every parent, using [[addInternalObserver]] with
    *    `shouldStart = false`. This calls `onWillStart` on the parents that aren't
    *    started yet, and keeps them from stopping before our [[onStart]].
    *  - If needed, prepare our own state, e.g. update the signal's value to match its
    *    parent's. Generally, do this AFTER adding our observer to the parents, because
    *    that is what brings their values up to date.
    *
    * [[onStart]] always follows, and should call [[maybeStart]] on every parent.
    *
    * This MUST NOT throw. Run code that can throw in [[onStart]], or catch the error, and
    * use it as the signal's value. If this throws anyway, the error is not emitted. We
    * finish starting, to clean up what we can, and then throw it at whoever is starting us:
    *  - If that's `addObserver`, it doesn't add its observer, so if we have no other
    *    observers, we stop right away.
    *  - If that's another observable, this interrupts its code too, so it can end up in a
    *    broken state. For example, if `flattenSwitch` switches to an observable that throws
    *    here, it can get stuck on it, and fail to stop its own parent.
    *
    * #Note: NEVER CALL onWillStart() DIRECTLY
    *        Call maybeWillStart() instead, it keeps track of important internal state.
    *
    * #Note: THIS METHOD MUST NOT CREATE TRANSACTIONS OR FIRE ANY EVENTS! DO IT IN ONSTART IF NEEDED.
    */
  protected def onWillStart(): Unit

  protected def maybeWillStart(): Unit

  /** Call [[onStart]], unless we're already started. This is the second step of starting,
    * after [[maybeWillStart]]. See [[addInternalObserver]].
    */
  protected def maybeStart(): Unit

  /** The second of the two steps of starting, called after [[onWillStart]]. This is where
    * the observable starts working, e.g. sends a network request, or emits its initial
    * events. It should also call [[maybeStart]] on every parent.
    *
    * Usually we already have our first observer (internal or external) at this point. But
    * we can also lose it before or during this call, or never get it if something throws.
    * Then, [[onStop]] is called right after this.
    *
    * If this throws, this observable emits the error. So, [[maybeStart]] doesn't throw,
    * and our children can go on to start their other parents.
    *
    * [[onStart]] can potentially be called multiple times, the second time being after it
    * has stopped (see [[onStop]]).
    *
    * #Note: NEVER CALL onStart() DIRECTLY, call [[maybeStart]] instead.
    */
  protected def onStart(): Unit = ()

  /** This method is fired when this observable stops working (listening for parent events and/or firing its own events),
    * that is, when it loses its last Observer (internal or external).
    *
    * [[onStop]] can potentially be called multiple times, the second time being after it has started again (see [[onStart]]).
    */
  protected def onStop(): Unit = ()

  /** Airstream may internally use Scala library functions which use `==` or `hashCode` for equality, for example List.contains.
    * Comparing observables by structural equality pretty much never makes sense, yet it's not that hard to run into that, all
    * you need is to create a `case class` subclass, and the Scala compiler will generate a structural-equality `equals` and
    * `hashCode` methods for you behind the scenes.
    *
    * To prevent that, we make equals and hashCode methods final, using the default implementation (which is reference equality).
    */
  final override def equals(obj: Any): Boolean = super.equals(obj)

  /** Force reference equality checks. See comment for `equals`. */
  final override def hashCode(): Int = super.hashCode()
}

object BaseObservable {

  @inline private[airstream] def topoRank[O[+_] <: Observable[?]](observable: BaseObservable[O, ?]): Int = {
    observable.topoRank
  }

  @inline private[airstream] def maybeWillStart[O[+_] <: Observable[?]](observable: BaseObservable[O, ?]): Unit = {
    observable.maybeWillStart()
  }

  @inline private[airstream] def maybeStart[O[+_] <: Observable[?]](observable: BaseObservable[O, ?]): Unit = {
    observable.maybeStart()
  }

  @inline def numObservers[O[+_] <: Observable[?]](observable: BaseObservable[O, ?]): Int = {
    observable.numObservers
  }

  @deprecated("numAllObservers renamed to numObservers", since = "18.0.0-M6")
  @inline def numAllObservers[O[+_] <: Observable[?]](observable: BaseObservable[O, ?]): Int = {
    observable.numObservers
  }

  @inline def hasObservers[O[+_] <: Observable[?]](observable: BaseObservable[O, ?]): Boolean = {
    observable.hasObservers
  }

  @deprecated(
    "isStarted is now called hasObservers, because that's what it checks. It's not the same as being started: an observable that is still starting can already have observers, or not have any yet. See notes/observables-principles.md",
    since = "18.0.0-M6"
  )
  @inline def isStarted[O[+_] <: Observable[?]](observable: BaseObservable[O, ?]): Boolean = {
    observable.hasObservers
  }
}
