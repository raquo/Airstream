package com.raquo.airstream.core

import com.raquo.airstream.combine.{CombineStreamN, MergeStream}
import com.raquo.airstream.combine.generated.{CombineStreamObjectOps, CombineStreamOps}
import com.raquo.airstream.core.Source.{EventSource, SignalSource}
import com.raquo.airstream.custom.{CustomSource, CustomStreamSource}
import com.raquo.airstream.custom.CustomSource._
import com.raquo.airstream.debug.{Debugger, DebuggerStream}
import com.raquo.airstream.distinct.{DistinctOps, DistinctStream}
import com.raquo.airstream.dynamicImport.{DynamicImportStreamObjectOps, DynamicImportStreamOps}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.extensions._
import com.raquo.airstream.javaflow.FlowPublisherStream
import com.raquo.airstream.map.{MapOps, MapStream}
import com.raquo.airstream.misc._
import com.raquo.airstream.scan.{ScanLeftSignalFromStream, ScanLeftStreamOps}
import com.raquo.airstream.split.SplittableOneStream
import com.raquo.airstream.status.{AsyncStatusObservable, Status}
import com.raquo.airstream.timing._
import com.raquo.ew.JsArray

import java.util.concurrent.Flow
import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.js
import scala.scalajs.js.JSConverters._
import scala.util.{Success, Try}

trait EventStream[+A]
extends Observable[A]
with BaseObservable[EventStream, A]
with EventSource[A]
with CombineStreamOps[A] // combineWith, combineWithFn, withCurrentValueOf, sample
with ScanLeftStreamOps[A] // scanLeft, scanLeftRecover, reduceLeft, etc.
with DynamicImportStreamOps[A] // dynamicImport (Scala 3 only)
{

  /** See more map-like operators in [[MapOps]]
    *
    * @param project Note: guarded against exceptions
    */
  override def map[B](project: A => B): EventStream[B] = {
    new MapStream(this, project, recover = None)
  }

  /** If `recover` is defined and needs to be called, it can do the following:
    *  - Return Some(value) to make this stream emit value
    *  - Return None to make this stream ignore (swallow) this error
    *  - Not handle the error (meaning .isDefinedAt(error) must be false) to emit the original error
    *
    * If `recover` throws an exception, it will be wrapped in `ErrorHandlingError` and propagated.
    */
  override protected def mapRecover[B](
    projectValue: A => B,
    recoverError: PartialFunction[Throwable, Option[B]]
  ): EventStream[B] = {
    new MapStream[A, B](
      parent = this,
      project = projectValue,
      recover = Some(recoverError)
    )
  }

  /** @param passes Note: guarded against exceptions */
  def filter(passes: A => Boolean): EventStream[A] = {
    new FilterStream(parent = this, passes)
  }

  def filterNot(skip: A => Boolean): EventStream[A] = filter(!skip(_))

  /** Filter stream events by a signal or var of boolean.
    *
    * `stream.filterWith(otherSignal, passes = _ == false)` is essentially like
    * `stream.filter(_ => otherSignal.now() == false)` (but it compiles)
    */
  def filterWith[B](source: SignalSource[B], passes: B => Boolean): EventStream[A] = {
    this
      .withCurrentValueOf(source)
      .collect { case (ev, sourceValue) if passes(sourceValue) => ev }
  }

  /** Filter stream events by a signal or var of boolean (passes when true). */
  def filterWith(source: SignalSource[Boolean]): EventStream[A] = {
    filterWith[Boolean](source, passes = _ == true)
  }

  /** Apply `pf` to each event and emit the resulting value,
    * or emit nothing if `pf` is not defined for that event.
    *
    * @param pf Note: guarded against exceptions
    */
  def collect[B](pf: PartialFunction[A, B]): EventStream[B] = collectOpt(pf.lift)

  /** Apply `fn` to parent stream event, and emit resulting x if it returns Some(x)
    *
    * @param fn Note: guarded against exceptions
    */
  def collectOpt[B](fn: A => Option[B]): EventStream[B] = {
    new CollectStream(parent = this, fn)
  }

  /** @param ms milliseconds of delay */
  def delay(ms: Int = 0): EventStream[A] = {
    new DelayStream(parent = this, ms)
  }

  /** Based on [[delay]], but tracks the status of input and output to that operator. See [[Status]]. */
  def delayWithStatus(ms: Int): EventStream[Status[A, A]] = {
    AsyncStatusObservable[A, A, EventStream](this, _.delay(ms))
  }

  /** Make a stream that emits this stream's values but waits for `after` stream to emit first in a given transaction.
    * You can use this for Signals too with `Signal.composeChanges` (see docs for more details)
    */
  def delaySync(after: EventStream[?]): EventStream[A] = {
    new SyncDelayStream[A](parent = this, after = after)
  }

  /** See docs for [[ThrottleStream]] */
  def throttle(ms: Int, leading: Boolean = true): EventStream[A] = {
    new ThrottleStream(parent = this, intervalMs = ms, leading = leading)
  }

  /** Based on [[throttle]], but tracks the status of input and output to that operator. See [[Status]]. */
  def throttleWithStatus(ms: Int, leading: Boolean = true): EventStream[Status[A, A]] = {
    AsyncStatusObservable[A, A, EventStream](this, _.throttle(ms, leading))
  }

  /** See docs for [[DebounceStream]] */
  def debounce(ms: Int): EventStream[A] = {
    new DebounceStream(parent = this, ms)
  }

  /** Based on [[debounce]], but tracks the status of input and output to that operator. See [[Status]]. */
  def debounceWithStatus(ms: Int): EventStream[Status[A, A]] = {
    AsyncStatusObservable[A, A, EventStream](this, _.debounce(ms))
  }

  /** Incoming events will be throttled using the browser's `requestAnimationFrame`.
    *
    * See docs for [[AnimationFrameStream]].
    *
    * See [[https://developer.mozilla.org/en-US/docs/Web/API/Window/requestAnimationFrame requestAnimationFrame @ MDN]]
    */
  def throttleWithAnimationFrame: EventStream[A] = {
    new AnimationFrameStream[A, A](parent = this, project = (ev, _) => ev)
  }

  /** Incoming events will be throttled using the browser's `requestAnimationFrame`.
    *
    * Emits tuples of `(event, timestampMs)`
    *
    * See docs for [[AnimationFrameStream]].
    *
    * See [[https://developer.mozilla.org/en-US/docs/Web/API/Window/requestAnimationFrame requestAnimationFrame @ MDN]]
    */
  def throttleWithAnimationFrameWithTs: EventStream[(A, Double)] = {
    new AnimationFrameStream[A, (A, Double)](parent = this, project = (ev, ts) => (ev, ts))
  }

  /** Drop (skip) the first `numEvents` events from this stream. Note: errors are NOT dropped.
    *
    * @param resetOnStop  Reset the count if the stream stops
    */
  def drop(numEvents: Int, resetOnStop: Boolean = false): EventStream[A] = {
    if (numEvents <= 0) {
      this
    } else {
      var numDropped = 0
      new DropStream[A](
        parent = this,
        dropWhile = _ => {
          val shouldDrop = numDropped < numEvents
          if (shouldDrop) {
            numDropped += 1
          }
          shouldDrop
        },
        reset = () => {
          numDropped = 0
        },
        resetOnStop
      )
    }
  }

  /** Drop (skip) events from this stream as long as they pass the test (as soon as they stop passing, stop dropping)
    * Note: errors are NOT dropped.
    *
    * @param passes       If it throws, the resulting stream emits the error
    *                     instead of the event, and keeps dropping.
    * @param resetOnStop  Forget everything and start dropping again if the stream stops
    */
  def dropWhile(passes: A => Boolean, resetOnStop: Boolean = false): EventStream[A] = {
    new DropStream[A](
      parent = this,
      dropWhile = ev => passes(ev),
      reset = () => (),
      resetOnStop
    )
  }

  /** Drop (skip) events from this stream as long as they do NOT pass the test (as soon as they start passing, stop dropping)
    * Note: errors are NOT dropped.
    *
    * @param passes       If it throws, the resulting stream emits the error
    *                     instead of the event, and keeps dropping.
    * @param resetOnStop  Forget everything and start dropping again if the stream stops
    */
  def dropUntil(passes: A => Boolean, resetOnStop: Boolean = false): EventStream[A] = {
    new DropStream[A](
      parent = this,
      dropWhile = ev => !passes(ev),
      () => (),
      resetOnStop
    )
  }

  /** Take the first `numEvents` events from this stream, ignore the rest.
    * Note: As long as events are being taken, ALL errors are also taken
    *
    * @param resetOnStop  Reset the count if the stream stops
    */
  def take(numEvents: Int, resetOnStop: Boolean = false): EventStream[A] = {
    var numTaken = 0
    new TakeStream[A](
      parent = this,
      takeWhile = _ => {
        val shouldTake = numTaken < numEvents
        if (shouldTake) {
          numTaken += 1
        }
        shouldTake
      },
      reset = () => {
        numTaken = 0
      },
      resetOnStop
    )
  }

  /** Imitate parent stream as long as events pass the test; stop emitting after that.
    *
    * @param passes       If it throws, the resulting stream emits the error
    *                     instead of the event, and keeps taking.
    * @param resetOnStop  Forget everything and start taking again if the stream stops
    */
  def takeWhile(passes: A => Boolean, resetOnStop: Boolean = false): EventStream[A] = {
    new TakeStream[A](
      parent = this,
      takeWhile = ev => passes(ev),
      reset = () => (),
      resetOnStop
    )
  }

  /** Imitate parent stream as long as events do NOT pass the test; stop emitting after that.
    *
    * @param passes       If it throws, the resulting stream emits the error
    *                     instead of the event, and keeps taking.
    * @param resetOnStop  Forget everything and start taking again if the stream stops
    */
  def takeUntil(passes: A => Boolean, resetOnStop: Boolean = false): EventStream[A] = {
    new TakeStream[A](
      parent = this,
      takeWhile = ev => !passes(ev),
      () => (),
      resetOnStop
    )
  }

  /** Returns a stream that emits events from this stream AND all off the `streams`, interleaved.
    * Note: For other types of combination, see `combineWith`, `withCurrentValueOf`, `sample` etc.
    */
  def mergeWith[B >: A](streams: EventStream[B]*): EventStream[B] = {
    val allStreams = this +: streams
    EventStream.merge(allStreams: _*)
  }

  override protected def scanLeftRecover[B](
    initial: Try[B],
    resumeOnError: Boolean,
  )(
    combine: (Try[B], Try[A]) => Try[B],
  ): Signal[B] = {
    new ScanLeftSignalFromStream(
      parent = this,
      makeInitialValue = () => initial,
      fn = combine,
      resumeOnError = resumeOnError,
    )
  }

  /** Convert stream to signal, given an initial value
    *
    * @param cacheInitialValue if false, signal's initial value will be re-evaluated on every
    *                          restart (so long as the parent stream does not emit any values)
    */
  @inline def startWith[B >: A](initial: => B, cacheInitialValue: Boolean = false): Signal[B] = {
    toSignal(initial, cacheInitialValue)
  }

  /** @param cacheInitialValue if false, signal's initial value will be re-evaluated on every
    *                          restart (so long as the parent stream does not emit any values)
    */
  @inline def startWithTry[B >: A](initial: => Try[B], cacheInitialValue: Boolean = false): Signal[B] = {
    toSignalWithTry(initial, cacheInitialValue)
  }

  @inline def startWithNone: Signal[Option[A]] = toWeakSignal

  /** @param cacheInitialValue if false, signal's initial value will be re-evaluated on every
    *                          restart (so long as the parent stream does not emit any values)
    */
  def toSignal[B >: A](initial: => B, cacheInitialValue: Boolean = false): Signal[B] = {
    toSignalWithTry(Success(initial), cacheInitialValue)
  }

  /** @param cacheInitialValue if false, signal's initial value will be re-evaluated on every
    *                          restart (so long as the parent stream does not emit any values)
    */
  def toSignalWithTry[B >: A](initial: => Try[B], cacheInitialValue: Boolean = false): Signal[B] = {
    new SignalFromStream(this, initial, cacheInitialValue)
  }

  /** @param cacheInitialValue if false, signal's initial value will be re-evaluated on every
    *                          restart (so long as the parent stream does not emit any values)
    */
  def toSignalWithEither[B >: A](initial: => Either[Throwable, B], cacheInitialValue: Boolean = false): Signal[B] = {
    new SignalFromStream(this, initial.toTry, cacheInitialValue)
  }

  /** Just a convenience helper. stream.compose(f) is equivalent to f(stream) */
  def compose[B](operator: EventStream[A] => EventStream[B]): EventStream[B] = {
    operator(this)
  }

  /** Distinct all values (both events and errors) using a comparison function
    *
    * See other distinct* operators in [[DistinctOps]].
    */
  override def distinctTry(isSame: (Try[A], Try[A]) => Boolean): EventStream[A] = {
    new DistinctStream[A](parent = this, isSame, resetOnStop = false)
  }

  /** See also various debug methods in [[com.raquo.airstream.debug.DebugOps]] */
  @deprecated("Use debugSpyAll instead of debugWith", since = "18.0.0-M3")
  override def debugWith(debugger: Debugger[A]): EventStream[A] = {
    new DebuggerStream[A](this, debugger)
  }

  /** This is used in Signal-s. It's a no-op for Streams. */
  override protected def onAddedExternalObserver(observer: Observer[A]): Unit = ()

  override def toObservable: EventStream[A] = this

}

object EventStream
extends CombineStreamObjectOps
with DynamicImportStreamObjectOps // Provides `dynamicImport` method (Scala 3 only)
{

  /** Event stream that never emits anything */
  val empty: EventStream[Nothing] = {
    fromCustomSource[Nothing](
      shouldStart = _ => false,
      start = (_, _, _, _) => (),
      stop = _ => ()
    )
  }

  def unit(emitOnce: Boolean = false): EventStream[Unit] = {
    EventStream.fromValue((), emitOnce)
  }

  /** @param emitOnce if true, the event will be emitted at most one time.
    *                 If false, the event will be emitted every time the stream is started.
    */
  def fromSeq[A](events: Seq[A], emitOnce: Boolean = false): EventStream[A] = {
    fromCustomSource[A](
      shouldStart = startIndex => if (emitOnce) startIndex == 1 else true,
      start = (fireEvent, _, _, _) => events.foreach(fireEvent),
      stop = _ => ()
    )
  }

  /** @param emitOnce if true, the event will be emitted at most one time.
    *                 If false, the event will be emitted every time the stream is started.
    */
  def fromValue[A](event: A, emitOnce: Boolean = false): EventStream[A] = {
    fromCustomSource[A](
      shouldStart = startIndex => if (emitOnce) startIndex == 1 else true,
      start = (fireEvent, _, _, _) => fireEvent(event),
      stop = _ => ()
    )
  }

  /** @param emitOnce if true, the event will be emitted at most one time.
    *                 If false, the event will be emitted every time the stream is started.
    */
  def fromTry[A](value: Try[A], emitOnce: Boolean = false): EventStream[A] = {
    fromCustomSource[A](
      shouldStart = startIndex => if (emitOnce) startIndex == 1 else true,
      start = (fireEvent, fireError, _, _) => value.fold(fireError, fireEvent),
      stop = _ => ()
    )
  }

  /** @param emitOnce if true, the event will be emitted at most one time.
    *                 If false, the event will be emitted every time the stream is started.
    */
  def fromEither[A](value: Either[Throwable, A], emitOnce: Boolean = false): EventStream[A] = {
    fromCustomSource[A](
      shouldStart = startIndex => if (emitOnce) startIndex == 1 else true,
      start = (fireEvent, fireError, _, _) => value.fold(fireError, fireEvent),
      stop = _ => ()
    )
  }

  def fromFuture[A](future: => Future[A], emitOnce: Boolean = false)(implicit ec: ExecutionContext): EventStream[A] = {
    fromJsPromise(future.toJSPromise(ec), emitOnce)
  }

  def fromJsPromise[A](promise: => js.Promise[A], emitOnce: Boolean = false): EventStream[A] = {
    new JsPromiseStream[A](promise, emitOnce)
  }

  /** Create a stream from a [[java.util.concurrent.Flow.Publisher]]
    *  - Use this to bring in events from other streaming libraries
    *    that can provide a `Flow.Publisher`, such as FS2 an Monix.
    */
  def fromPublisher[A](publisher: Flow.Publisher[A], emitOnce: Boolean = false): EventStream[A] = {
    FlowPublisherStream(publisher, emitOnce)
  }

  /** Easy helper for custom events. See [[CustomStreamSource]] for docs.
    *
    * Provide `start` and `stop` callbacks that will be called when the stream
    * is started and stopped. E.g. create some resource on start, clean it on stop.
    *
    * The arguments to `start` are functions. Call them to do things like emit an
    * event, emit an error, or get some info:
    *
    * `getStartIndex` returns `1` the first time the signal is started, and is
    * incremented every time it is started again after being stopped.
    *
    * `getIsStarted` is a function that you can call any time, including
    * after some delay, to check if the stream is still started. It's already
    * `true` when `start` is called, and it's `false` when `stop` is called.
    * If your custom code that runs on `start` causes the last observer to be
    * removed, this remains `true` until `start` is done. Then, the stream is
    * stopped right away.
    *
    * The stream could also have been stopped and started again since then. To
    * check that a delayed callback still belongs to the current start, save
    * the start index: `val startIndex = getStartIndex()`, and then check
    * `getIsStarted() && getStartIndex() == startIndex` in the callback.
    *
    * @param shouldStart Called with the start index every time the stream is started. If
    *             it returns `false`, `start` and `stop` aren't called this time. If it
    *             throws, they aren't called either, and the stream emits the error.
    *
    * @param stop Note: Should not throw. If it does, the error is reported to
    *             [[AirstreamError.sendUnhandledError]], and the stream is still
    *             considered stopped.
    */
  def fromCustomSource[A](
    shouldStart: StartIndex => Boolean = _ => true,
    start: (FireValue[A], FireError, GetStartIndex, GetIsStarted) => Unit,
    stop: StartIndex => Unit
  ): EventStream[A] = {
    new CustomStreamSource[A]({
      (fireValue, fireError, getStartIndex, getIsStarted) =>
        CustomSource.Config(
          onStart = () => start(fireValue, fireError, getStartIndex, getIsStarted),
          onStop = () => stop(getStartIndex())
        ).when {
          () => shouldStart(getStartIndex())
        }
    })
  }

  /** Create a stream and a callback that, when fired, makes that stream emit. */
  def withCallback[A]: (EventStream[A], A => Unit) = {
    val bus = new EventBus[A]
    (bus.events, bus.writer.onNext)
  }

  /** Create a stream of Unit, and a callback that, when fired, makes that stream emit. */
  def withUnitCallback: (EventStream[Unit], () => Unit) = {
    val bus = new EventBus[Unit]
    (bus.events, () => bus.writer.onNext(()))
  }

  /** Create a stream and a JS callback that, when fired, makes that stream emit. */
  def withJsCallback[A]: (EventStream[A], js.Function1[A, Unit]) = {
    val bus = new EventBus[A]
    (bus.events, bus.writer.onNext)
  }

  /** Create a stream and an observer that, when receiving an event or an error, makes that stream emit. */
  def withObserver[A]: (EventStream[A], Observer[A]) = {
    val bus = new EventBus[A]
    (bus.events, bus.writer)
  }

  /** Emit () with a delay (`ms` milliseconds after stream is started) */
  def delay(ms: Int): EventStream[Unit] =
    EventStream.fromValue(()).delay(ms)

  /** Emit `event` with a delay (`ms` milliseconds after stream is started)
    * Note: `event` is evaluated by-name, every time that the delayed stream fires.
    */
  def delay[A](ms: Int, event: => A, emitOnce: Boolean = false): EventStream[A] = {
    EventStream
      .fromValue((), emitOnce)
      .delay(ms)
      .mapTo(event) // #TODO[Perf] we could reduce the number of streams this is built from, if needed
  }

  def periodic(
    intervalMs: Int,
    resetOnStop: Boolean = false
  ): PeriodicStream[Int] = {
    new PeriodicStream[Int](
      initial = 0,
      next = eventNumber => Some((eventNumber + 1, intervalMs)),
      resetOnStop = resetOnStop
    )
  }

  /** `event` will be emitted in the browser's `requestAnimationFrame`.
    *
    * See docs for [[AnimationFrameStream]].
    *
    * See [[https://developer.mozilla.org/en-US/docs/Web/API/Window/requestAnimationFrame requestAnimationFrame @ MDN]]
    */
  def requestToAnimationFrame[A](event: => A, emitOnce: Boolean = false): EventStream[A] = {
    throttleToAnimationFrameWithTs(_ => event, emitOnce)
  }

  /** Result of `project(timestampMs)` will be emitted the browser's `requestAnimationFrame`.
    *
    * Emits tuples of `(event, timestampMs)`
    *
    * See docs for [[AnimationFrameStream]].
    *
    * See [[https://developer.mozilla.org/en-US/docs/Web/API/Window/requestAnimationFrame requestAnimationFrame @ MDN]]
    */
  def throttleToAnimationFrameWithTs[A](project: Double => A, emitOnce: Boolean = false): EventStream[A] = {
    new AnimationFrameStream[Unit, A](
      parent = EventStream.fromValue((), emitOnce),
      project = (_, ts) => project(ts)
    )
  }

  def sequence[A](streams: Seq[EventStream[A]]): EventStream[Seq[A]] = {
    new CombineStreamN[A, Seq[A]](JsArray(streams: _*), _.asScalaJs.toSeq)
  }

  @inline def combineSeq[A](streams: Seq[EventStream[A]]): EventStream[Seq[A]] = sequence(streams)

  /** Returns a stream that emits events from all off the `streams`, interleaved. */
  def merge[A](streams: EventStream[A]*): EventStream[A] = {
    new MergeStream[A](JsArray(streams: _*))
  }

  def mergeSeq[A](streams: Seq[EventStream[A]]): EventStream[A] = {
    new MergeStream[A](JsArray(streams: _*))
  }

  /** Provides methods on EventStream: splitOne */
  implicit def toSplittableOneStream[A](stream: EventStream[A]): SplittableOneStream[A] = new SplittableOneStream(stream)

  /** Provides methods on stream: splitBoolean */
  implicit def toBooleanStream(stream: EventStream[Boolean]): BooleanStream = new BooleanStream(stream)

  /** Provides methods on stream: filterSome, collectSome, splitOption */
  implicit def toOptionStream[A](stream: EventStream[Option[A]]): OptionStream[A] = new OptionStream(stream)

  /** Provides methods on stream: collectLeft, collectRight */
  implicit def toEitherStream[A, B](stream: EventStream[Either[A, B]]): EitherStream[A, B] = new EitherStream(stream)

  /** Provides methods on stream: collectFailure, collectSuccess */
  implicit def toTryStream[A](stream: EventStream[Try[A]]): TryStream[A] = new TryStream(stream)

  /** Provides methods on stream: collectOutput, collectResolved, collectPending, collectPendingInput, splitStatus */
  implicit def toStatusStream[In, Out](stream: EventStream[Status[In, Out]]): StatusStream[In, Out] = new StatusStream(stream)

  /** Provides debug* methods on EventStream: debugSpy, debugLogEvents, debugBreakErrors, etc. */
  // implicit def toDebuggableStream[A](stream: EventStream[A]): DebuggableStream[A] = new DebuggableStream[A](stream)

  // toTupleStreamN conversions provide mapN and filterN methods on Signals of tuples

  implicit def toTupleStream2[T1, T2](stream: EventStream[(T1, T2)]): TupleStream2[T1, T2] = new TupleStream2(stream)

  implicit def toTupleStream3[T1, T2, T3](stream: EventStream[(T1, T2, T3)]): TupleStream3[T1, T2, T3] = new TupleStream3(stream)

  implicit def toTupleStream4[T1, T2, T3, T4](stream: EventStream[(T1, T2, T3, T4)]): TupleStream4[T1, T2, T3, T4] = new TupleStream4(stream)

  implicit def toTupleStream5[T1, T2, T3, T4, T5](stream: EventStream[(T1, T2, T3, T4, T5)]): TupleStream5[T1, T2, T3, T4, T5] = new TupleStream5(stream)

  implicit def toTupleStream6[T1, T2, T3, T4, T5, T6](stream: EventStream[(T1, T2, T3, T4, T5, T6)]): TupleStream6[T1, T2, T3, T4, T5, T6] = new TupleStream6(stream)

  implicit def toTupleStream7[T1, T2, T3, T4, T5, T6, T7](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7)]): TupleStream7[T1, T2, T3, T4, T5, T6, T7] = new TupleStream7(stream)

  implicit def toTupleStream8[T1, T2, T3, T4, T5, T6, T7, T8](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8)]): TupleStream8[T1, T2, T3, T4, T5, T6, T7, T8] = new TupleStream8(stream)

  implicit def toTupleStream9[T1, T2, T3, T4, T5, T6, T7, T8, T9](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9)]): TupleStream9[T1, T2, T3, T4, T5, T6, T7, T8, T9] = new TupleStream9(stream)

  implicit def toTupleStream10[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10)]): TupleStream10[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10] = new TupleStream10(stream)

  implicit def toTupleStream11[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11)]): TupleStream11[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11] = new TupleStream11(stream)

  implicit def toTupleStream12[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12)]): TupleStream12[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12] = new TupleStream12(stream)

  implicit def toTupleStream13[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13)]): TupleStream13[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13] = new TupleStream13(stream)

  implicit def toTupleStream14[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14)]): TupleStream14[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14] = new TupleStream14(stream)

  implicit def toTupleStream15[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15)]): TupleStream15[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15] = new TupleStream15(stream)

  implicit def toTupleStream16[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16)]): TupleStream16[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16] = new TupleStream16(stream)

  implicit def toTupleStream17[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17)]): TupleStream17[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17] = new TupleStream17(stream)

  implicit def toTupleStream18[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18)]): TupleStream18[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18] = new TupleStream18(stream)

  implicit def toTupleStream19[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19)]): TupleStream19[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19] = new TupleStream19(stream)

  implicit def toTupleStream20[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20)]): TupleStream20[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20] = new TupleStream20(stream)

  implicit def toTupleStream21[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21)]): TupleStream21[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21] = new TupleStream21(stream)

  implicit def toTupleStream22[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21, T22](stream: EventStream[(T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21, T22)]): TupleStream22[T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19, T20, T21, T22] = new TupleStream22(stream)
}
