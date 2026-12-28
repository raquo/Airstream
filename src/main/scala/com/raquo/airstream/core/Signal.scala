package com.raquo.airstream.core

import com.raquo.airstream.combine.CombineSignalN
import com.raquo.airstream.combine.generated.{CombineSignalObjectOps, CombineSignalOps}
import com.raquo.airstream.core.Source.SignalSource
import com.raquo.airstream.custom.{CustomSignalSource, CustomSource}
import com.raquo.airstream.custom.CustomSource._
import com.raquo.airstream.debug.{Debugger, DebuggerSignal, DebugOps, DebugSignalOps}
import com.raquo.airstream.distinct.{DistinctOps, DistinctSignal}
import com.raquo.airstream.distinct.DistinctOps.DistinctOp
import com.raquo.airstream.dynamicImport.{DynamicImportSignalObjectOps, DynamicImportSignalOps}
import com.raquo.airstream.extensions._
import com.raquo.airstream.map.{MapOps, MapSignal}
import com.raquo.airstream.misc.StreamFromSignal
import com.raquo.airstream.ownership.Owner
import com.raquo.airstream.scan.{ScanLeftSignalFromSignal, ScanLeftSignalOps}
import com.raquo.airstream.state.{ObservedSignal, OwnedSignal, Val}
import com.raquo.airstream.timing.JsPromiseSignal
import com.raquo.ew.JsArray

import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js
import scala.scalajs.js.JSConverters._
import scala.util.Try

/** Signal is an Observable with a current value. */
trait Signal[+A]
extends Observable[A]
with BaseObservable[Signal, A]
with SignalSource[A]
with CombineSignalOps[A] // combineWith, combineWithFn, withCurrentValueOf, sample
with ScanLeftSignalOps[Signal, A] // scanLeft, scanLeftRecover, reduceLeft, etc.
with DebugSignalOps[Signal, A] // debug* (debugLogEvents, debugSpyAll, etc.)
with DynamicImportSignalOps[A] // dynamicImport (Scala 3 only)
{

  /** Changes on every update of this signal's value.
    *
    * It's `0` until the first update, whether or not the initial value was evaluated yet.
    * Evaluating it must not change this ID, otherwise it would look like an update.
    *
    * This is never `-1`. Other observables that save this ID use `-1` to indicate that
    * they haven't used this signal's value yet.
    *
    * If the initial value is evaluated again on restart, that counts as an update too,
    * see `cacheInitialValue` in [[EventStream.startWith]].
    */
  protected var _lastUpdateId: Int = 0

  protected[airstream] def lastUpdateId: Int = _lastUpdateId

  /** Get the signal's current value */
  protected[airstream] def tryNow(): Try[A]

  /** Get the signal's current value
    *
    * @throws Throwable the error from the current value's Failure
    */
  protected[airstream] def now(): A = tryNow().get

  /** See also various map-like operators methods in [[MapOps]].
    *
    * @param project Note: guarded against exceptions
    */
  override def map[B](project: A => B): Signal[B] = {
    new MapSignal(parent = this, project, recover = None)
  }

  /** Zoom into a part of this signal's value: `map(in)` + `distinct`.
    *
    * Use this to express intent – e.g. `formSignal.zoom(_.name)` – when you
    * want a signal that only emits when the zoomed-in value changes,
    * similar to what `Var.zoom` does for Vars.
    *
    * @param distinctOp Distinct operator to apply after `map(in)`. `_.distinct` by default.
    *                   Use `identity` to emit all values, e.g. if the zoomed-in value is mutable.
    *                   Note: in Scala 2, when passing `distinctOp`, you need to specify the
    *                   type param explicitly, e.g. `zoom[String](_.name, distinctOp = _.distinctByRef)`
    */
  def zoom[B](
    in: A => B,
    distinctOp: DistinctOp[B] = (_: DistinctOps.Ops[B]).distinct
  ): Signal[B] = {
    map(in).distinctTry(distinctOp(new DistinctOps.Ops[B]))
  }

  /** If `recover` is defined and needs to be called, it can do the following:
    *  - Return Some(value) to make this stream emit value
    *  - Return None to make this stream ignore (swallow) this error
    *    - #Warning: Except if this error is the Signal's initial value, then we'll use it anyway.
    *  - Not handle the error (meaning .isDefinedAt(error) must be false) to emit the original error
    *
    * If `recover` throws an exception, it will be wrapped in `ErrorHandlingError` and propagated.
    */
  override protected def mapRecover[B](
    projectValue: A => B,
    recoverError: PartialFunction[Throwable, Option[B]]
  ): Signal[B] = {
    new MapSignal[A, B](parent = this, projectValue, recover = Some(recoverError))
  }

  /** @param operator Note: Must not throw! */
  def compose[B](operator: Signal[A] => Signal[B]): Signal[B] = {
    operator(this)
  }

  /** Modify the Signal's changes stream, e.g. signal.composeChanges(_.delay(ms = 100))
    *
    * Alias to changes(operator). See also: [[composeAll]]
    *
    * @param operator Note: Must not throw!
    */
  def composeUpdates[AA >: A](
    operator: EventStream[A] => EventStream[AA]
  ): Signal[AA] = {
    composeAll(updatesOperator = operator, initialOperator = identity)
  }

  /** Modify both the Signal's changes stream, and its initial.
    * Similar to composeChanges, but lets you output a type unrelated to A.
    *
    * @param updatesOperator Note: Must not throw!
    * @param initialOperator Note: Must not throw!
    */
  def composeAll[B](
    updatesOperator: EventStream[A] => EventStream[B],
    initialOperator: Try[A] => Try[B],
    cacheInitialValue: Boolean = false
  ): Signal[B] = {
    updatesOperator(updates).toSignalWithTry(initialOperator(tryNow()), cacheInitialValue)
  }

  /** A stream of all values in this signal, including the initial value.
    *
    * This works just like [[updates]], EXCEPT that it also emits the signal's
    * current value when the stream is first started. Once this stream has
    * emitted its first event, it behaves exactly like [[updates]]:
    *
    * When re-starting this stream, it emits the signal's new current value
    * iff the signal's value has been updated.
    *
    * If several `toStream` or restarted `updates` streams are started at the same time,
    * they emit their signals' current values in one transaction, to avoid glitches when
    * combining them. This happens before any new events, e.g. those of
    * [[EventStream.fromValue]]. See [[Transaction.onStart]].
    */
  def toStream: EventStream[A] = new StreamFromSignal[A](parent = this, updatesOnly = false)

  // #TODO[API] Why is .updates a def, and not a lazy val?
  //  See `signal.updates shouldNotBe signal.updates` in SignalSpec
  /** A stream of all values in this signal, excluding the initial value.
    *
    * When re-starting this stream, it emits the signal's new current value
    * if and only if something has caused the signal's value to be updated
    * or re-evaluated while the updates stream was stopped. This way the
    * updates stream stays in sync with the signal even after restarting.
    */
  def updates: EventStream[A] = new StreamFromSignal[A](parent = this, updatesOnly = true)

  /** Modify the Signal's updates, e.g. signal.updates(_.delay(ms = 100))
    *
    * Alias to [[composeUpdates]]. See also: [[composeAll]]
    *
    * @param compose Note: Must not throw!
    */
  @inline def updates[AA >: A](compose: EventStream[A] => EventStream[AA]): Signal[AA] = {
    composeUpdates(compose)
  }

  @deprecated("signal.composeChanges renamed to signal.composeUpdates", since = "18.0.0-M3")
  def composeChanges[AA >: A](
    operator: EventStream[A] => EventStream[AA]
  ): Signal[AA] = {
    composeUpdates(operator)
  }

  @deprecated("signal.changes renamed to signal.updates", since = "18.0.0-M3")
  def changes: EventStream[A] = updates

  @deprecated("signal.changes renamed to signal.updates", since = "18.0.0-M3")
  def changes[AA >: A](compose: EventStream[A] => EventStream[AA]): Signal[AA] = updates(compose)

  override protected def scanLeftGeneratedRecover[B](
    makeInitial: Try[A] => Try[B],
    resumeOnError: Boolean,
  )(
    combine: (Try[B], Try[A]) => Try[B],
  ): Signal[B] = {
    new ScanLeftSignalFromSignal(
      parent = this,
      makeInitial = makeInitial,
      fn = combine,
      resumeOnError = resumeOnError,
    )
  }

  /** Distinct all values (both events and errors) using a comparison function
    *
    * See other distinct* operators in [[DistinctOps]].
    */
  override def distinctTry(isSame: (Try[A], Try[A]) => Boolean): Signal[A] = {
    new DistinctSignal[A](parent = this, isSame, resetOnStop = false)
  }

  /** See also debug methods in [[DebugOps]] and [[DebugSignalOps]] */
  @deprecated("Use debugSpyAll instead of debugWith", since = "18.0.0-M3")
  override def debugWith(debugger: Debugger[A]): Signal[A] = {
    new DebuggerSignal[A](this, debugger)
  }

  /** Add a noop observer to this signal to ensure that it's started.
    * This lets you access .now and .tryNow on the resulting StrictSignal.
    *
    * You can use `myStream.toWeakSignal.observe.tryNow()` to read the last emitted
    * value from event streams just as well.
    */
  def observe(implicit owner: Owner): OwnedSignal[A] = new ObservedSignal(this, Observer.emptyIgnoreErrors, owner)

  override def toObservable: Signal[A] = this

  /** Here we need to ensure that Signal's default value has been evaluated at
    * least once. It is important because if a Signal gets started by means of
    * its .changes stream acquiring an observer, nothing else would trigger
    * this evaluation because initialValue is not directly used by the .changes
    * stream. However, when the events start coming in, we will need this
    * initialValue because Signal needs to know when its current value has
    * changed.
    */
  override protected def onStart(): Unit = {
    // println(s"$this onStart")
    tryNow() // trigger setCurrentValue if we didn't initialize this before
    super.onStart()
  }

  /** Calculate the signal's initial value. Typically this asks the parent signal
    * for its current value, and does the math from there, according to the particular
    * signal's logic (e.g. MapSignal would apply the `project` function).
    *
    * This is only called while the signal has no value yet. When the signal is restarted
    * after being stopped, it re-syncs its value with the parent in `onWillStart`.
    * See https://github.com/raquo/Airstream/issues/43
    */
  protected def initialValueFromParent(): Try[A]

  // @TODO[API] Use pattern match instead when isInstanceOf performance is fixed: https://github.com/scala-js/scala-js/issues/3815
  override protected def onAddedExternalObserver(observer: Observer[A]): Unit = {
    observer.onTry(tryNow()) // send current value immediately
  }

}

object Signal
extends CombineSignalObjectOps
with DynamicImportSignalObjectOps // Provides `dynamicImport` method (Scala 3 only)
{

  def fromValue[A](value: A): Val[A] = Val(value)

  def fromTry[A](value: Try[A]): Val[A] = Val.fromTry(value)

  def fromEither[A](value: Either[Throwable, A]): Val[A] = Val.fromEither(value)

  /** The signal will start with `None`, even if the future is already resolved.
    * Once the future resolves (or after a minimal async delay if it's already resolved),
    * the signal's value will be updated to the future's resolved value.
    */
  def fromFuture[A](future: => Future[A])(implicit ec: ExecutionContext): Signal[Option[A]] = {
    fromJsPromise(future.toJSPromise(ec))
  }

  /** The signal will start with the provided `initial` value, even if the future is already resolved.
    * Once the future resolves (or after a minimal async delay if it's already resolved),
    * the signal's value will be updated to the future's resolved value.
    */
  def fromFuture[A](future: => Future[A], initial: => A)(implicit ec: ExecutionContext): Signal[A] = {
    fromJsPromise(future.toJSPromise(ec), initial)
  }

  /** The signal will start with `None`, even if the promise is already resolved.
    * Once the promise resolves (or after a minimal async delay if it's already resolved),
    * the signal's value will be updated to the promise's resolved value.
    */
  def fromJsPromise[A](promise: => js.Promise[A]): Signal[Option[A]] = {
    new JsPromiseSignal(promise)
  }

  /** The signal will start with the provided `initial` value, even if the promise is already resolved.
    * Once the promise resolves (or after a minimal async delay if it's already resolved),
    * the signal's value will be updated to the promise's resolved value.
    */
  def fromJsPromise[A](promise: => js.Promise[A], initial: => A): Signal[A] = {
    new JsPromiseSignal(promise).map {
      case None => initial
      case Some(value) => value
    }
  }

  // TODO[API] do we need this?
  /** A stream from js.Promise that kind-of sort-of behaves like a signal:
    *  - It only every emits once, when the promise resolves.
    *  - If you miss that event because this stream got stopped before the
    *    promise resolved, you will receive that event when you start this
    *    stream again
    *  - However, if this stream was not stopped, new subscribers will not
    *    receive the event. If you need such behaviour, use a proper signal
    *    instead.
    */
  // def fromJsPromiseToStream[A](promise: js.Promise[A]): EventStream[A] = {
  //   new JsPromiseSignal(promise).changes.map(_.get)
  // }

  /** Easy helper for custom signals. See [[CustomSignalSource]] for docs.
    *
    * Provide `start` and `stop` callbacks that will be called when the signal
    * is started and stopped. E.g. create some resource on start, clean it on stop.
    *
    * The arguments to `start` are functions. Call them to do things like update the
    * signal's value, read its current value, or get some info:
    *
    * `getStartIndex` returns `1` the first time the signal is started, and is
    * incremented every time it is started again after being stopped.
    *
    * `getIsStarted` is a function that you can call any time, including
    * after some delay, to check if the signal is still started. It's already
    * `true` when `start` is called, and it's `false` when `stop` is called.
    * If your custom code that runs on `start` causes the last observer to be
    * removed, this remains `true` until `start` is done. Then, the signal is
    * stopped right away.
    *
    * The signal could also have been stopped and started again since then. To
    * check that a delayed callback still belongs to the current start, save
    * the start index: `val startIndex = getStartIndex()`, and then check
    * `getIsStarted() && getStartIndex() == startIndex` in the callback.
    *
    * @param stop Note: Should not throw. If it does, the error is reported to
    *             [[AirstreamError.sendUnhandledError]], and the signal is still
    *             considered stopped.
    */
  def fromCustomSource[A](
    initial: => Try[A],
    start: (SetCurrentValue[A], GetCurrentValue[A], GetStartIndex, GetIsStarted) => Unit,
    stop: StartIndex => Unit
  ): Signal[A] = {
    new CustomSignalSource[A](
      getInitialValue = initial,
      makeConfig = (setValue, getValue, getStartIndex, getIsStarted) =>
        CustomSource.Config(
          onStart = () => start(setValue, getValue, getStartIndex, getIsStarted),
          onStop = () => stop(getStartIndex())
        )
    )
  }

  def sequence[A](
    signals: Seq[Signal[A]]
  ): Signal[Seq[A]] = {
    new CombineSignalN[A, Seq[A]](JsArray(signals: _*), _.asScalaJs.toSeq)
  }

  @inline def combineSeq[A](signals: Seq[Signal[A]]): Signal[Seq[A]] = sequence(signals)

  // toTupleSignalN conversions provide mapN method on Signals of tuples

  implicit def toTupleSignal2[T1, T2](stream: Signal[(T1, T2)]): TupleSignal2[T1, T2] = new TupleSignal2(stream)

  implicit def toTupleSignal3[T1, T2, T3](stream: Signal[(T1, T2, T3)]): TupleSignal3[T1, T2, T3] = new TupleSignal3(stream)

  implicit def toTupleSignal4[T1, T2, T3, T4](stream: Signal[(T1, T2, T3, T4)]): TupleSignal4[T1, T2, T3, T4] = new TupleSignal4(stream)

  implicit def toTupleSignal5[T1, T2, T3, T4, T5](stream: Signal[(T1, T2, T3, T4, T5)]): TupleSignal5[T1, T2, T3, T4, T5] = new TupleSignal5(stream)

  implicit def toTupleSignal6[T1, T2, T3, T4, T5, T6](stream: Signal[(T1, T2, T3, T4, T5, T6)]): TupleSignal6[T1, T2, T3, T4, T5, T6] = new TupleSignal6(stream)

  implicit def toTupleSignal7[T1, T2, T3, T4, T5, T6, T7](stream: Signal[(T1, T2, T3, T4, T5, T6, T7)]): TupleSignal7[T1, T2, T3, T4, T5, T6, T7] = new TupleSignal7(stream)

  implicit def toTupleSignal8[T1, T2, T3, T4, T5, T6, T7, T8](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8)]): TupleSignal8[T1, T2, T3, T4, T5, T6, T7, T8] = new TupleSignal8(stream)

  implicit def toTupleSignal9[T1, T2, T3, T4, T5, T6, T7, T8, T9](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9)]): TupleSignal9[T1, T2, T3, T4, T5, T6, T7, T8, T9] = new TupleSignal9(stream)

  implicit def toTupleSignal10[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10)]): TupleSignal10[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10] = new TupleSignal10(stream)

  implicit def toTupleSignal11[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11)]): TupleSignal11[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11] = new TupleSignal11(stream)

  implicit def toTupleSignal12[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12)]): TupleSignal12[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12] = new TupleSignal12(stream)

  implicit def toTupleSignal13[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13)]): TupleSignal13[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13] = new TupleSignal13(stream)

  implicit def toTupleSignal14[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14)]): TupleSignal14[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14] = new TupleSignal14(stream)

  implicit def toTupleSignal15[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15)]): TupleSignal15[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15] = new TupleSignal15(stream)

  implicit def toTupleSignal16[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16)]): TupleSignal16[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16] = new TupleSignal16(stream)

  implicit def toTupleSignal17[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17)]): TupleSignal17[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17] = new TupleSignal17(stream)

  implicit def toTupleSignal18[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18)]): TupleSignal18[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18] = new TupleSignal18(stream)

  implicit def toTupleSignal19[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19)]): TupleSignal19[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19] = new TupleSignal19(stream)

  implicit def toTupleSignal20[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20)]): TupleSignal20[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20] = new TupleSignal20(stream)

  implicit def toTupleSignal21[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21)]): TupleSignal21[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21] = new TupleSignal21(stream)

  implicit def toTupleSignal22[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21, T22](stream: Signal[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21, T22)]): TupleSignal22[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21, T22] = new TupleSignal22(stream)

  private var lastUpdateId: Int = 0

  /** Known limitation: after `Int.MaxValue` updates (of all signals combined), the IDs
    * start from 1 again. We don't handle that everywhere, e.g. `SplitSignal` expects
    * newer IDs to be larger.
    */
  def nextUpdateId(): Int = {
    // Note: Int.MaxValue is lower than JS native Number.MAX_SAFE_INTEGER
    if (lastUpdateId == Int.MaxValue) {
      // start with 1 because 0 is a special value indicating "initial value".
      lastUpdateId = 1
    } else {
      lastUpdateId += 1
    }
    lastUpdateId
  }
}
