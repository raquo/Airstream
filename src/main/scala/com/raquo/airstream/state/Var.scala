package com.raquo.airstream.state

import com.raquo.airstream.core.{AirstreamError, Named, Observer, Signal, Sink, Transaction}
import com.raquo.airstream.core.AirstreamError.VarError
import com.raquo.airstream.core.Source.SignalSource
import com.raquo.airstream.distinct.DistinctOps
import com.raquo.airstream.distinct.DistinctOps.DistinctOp
import com.raquo.airstream.extensions.OptionVar
import com.raquo.airstream.ownership.Owner
import com.raquo.airstream.split.SplittableSeqVar
import com.raquo.airstream.util.hasDuplicateKeys

import scala.util.{Failure, Success, Try}

/** Var is essentially a Signal that you can write to, so it's a source of state, like EventBus is a source of events.
  *
  * There are two main types of Vars: [[SourceVar]] and [[LazyDerivedVar]]. The latter you can obtain by calling [[zoom]] on
  * any Var, however, unlike SourceVar, DerivedVar's current value is evaluated lazily, on-demand. There's also the strict version [[DerivedVar]], available via [[zoomStrict]], but it requires an [[Owner]] to run.
  */
trait Var[A]
extends SignalSource[A]
with Sink[A]
with DistinctOps[Var[A], A]
with Named {

  /** Used to make sure we don't update the same var twice in the same transaction */
  private[state] def underlyingVar: SourceVar[?]

  private[state] def getCurrentValue: Try[A]

  private[state] def setCurrentValue(value: Try[A], transaction: Transaction): Unit

  val signal: StrictSignal[A]

  // --

  val writer: Observer[A] = Observer.fromTry { nextTry =>
    // println(s"> init trx from Var.writer(${nextTry})")
    Transaction(setCurrentValue(nextTry, _))
  }

  /** Write values into a Var of Option[V] without manually wrapping in Some() */
  def someWriter[V](implicit evidence: Option[V] <:< A): Observer[V] = {
    writer.contramapSome
  }

  /** An observer much like writer, but can compose input events with the current value of the var, for example:
    *
    * val v = Var(List(1, 2, 3))
    * val appender = v.updater((acc, nextItem) => acc :+ nextItem)
    * appender.onNext(4) // v now contains List(1, 2, 3, 4)
    *
    * Do not use on failed Vars. Use [[tryUpdater]] on those.
    *
    * @param mod (currValue, nextInput) => nextValue
    */
  def updater[B](mod: (A, B) => A): Observer[B] = Observer.fromTry { nextInputTry =>
    Transaction { trx =>
      nextInputTry match {
        case Success(nextInput) =>
          tryNow() match {
            case Success(currentValue) =>
              val nextValue = Try(mod(currentValue, nextInput)) // this does catch exceptions in mod
              setCurrentValue(nextValue, trx)
            case Failure(err) =>
              AirstreamError.sendUnhandledError(
                VarError("Unable to update a failed Var. Consider Var#tryUpdater instead.", cause = Some(err))
              )
          }
        case Failure(err) =>
          setCurrentValue(Failure[A](err), trx)
      }
    }
  }

  /** @param mod (currValue, nextInput) => nextValue
    *            Note: Must not throw!
    */
  def tryUpdater[B](mod: (Try[A], B) => Try[A]): Observer[B] = Observer.fromTry { nextInputTry =>
    Transaction { trx =>
      nextInputTry match {
        case Success(nextInput) =>
          val nextValue = mod(getCurrentValue, nextInput)
          setCurrentValue(nextValue, trx)
        case Failure(err) =>
          setCurrentValue(Failure[A](err), trx)
      }
    }
  }

  /** Use this to create a Var that zooms into a field of a class stored
    * in the parent Var, for example:
    *
    * {{{
    * val fieldVar = formStateVar.zoom(_.field1) {
    *   (formState, newFieldValue) => formState.copy(field1 = newFieldValue)
    * }
    * fieldVar.set(newFieldValue) // updates both fieldVar and formStateVar
    * }}}
    *
    * The vars become bidirectionally linked, with the underlying state stored
    * in the parent var, and the derived var providing a read-write lens view
    * into it.
    *
    * The new Var's value will be evaluated only if it has subscribers,
    * or when you get its value with methods like .now(). Its value
    * will not be re-evaluated unnecessarily.
    *
    * Note: if you update a lazy derived Var's value, it is
    * not set directly. Instead, you're updating the parent Var,
    * and it propagates from there (lazily).
    *
    * Note: `in` and `out` functions should be free of side effects,
    * as they may not get called if the Var's value is not observed.
    *
    * By default, the zoomed Var is distinct-ed with `_.distinct`, both for
    * reads and writes:
    *  - the zoomed Var's signal only emits when the zoomed-in value changes,
    *    not every time any part of the parent Var changes.
    *  - writing a value that is the same as the zoomed Var's current value
    *    does not update the parent Var.
    *  - Note: having a loose `distinctOp` like `_.distinctBy(_.toLowerCase)`
    *    can cause the parent Var and zoomed Var values to drift when compared
    *    by `==`, but they remain matching in terms of the custom `distinctOp`.
    *  - Note: in Scala 2, when passing `distinctOp`, you need to specify
    *    the type param, e.g. `zoom[String](_.name, _.distinctByRef)(...)`
    *
    * You can disable `distinctOp` by passing `identity` or just calling [[zoomNoDistinct]].
    */
  def zoom[B](
    in: A => B,
    distinctOp: DistinctOp[B] = (_: DistinctOps.Ops[B]).distinct
  )(
    out: (A, B) => A
  ): Var[B] = {
    // The distinct layer is an implementation detail, so we name the result
    // `parent.zoom` rather than `parent.zoom.distinct*`
    zoomWithSuffix(in, out, displayNameSuffix = ".zoom")
      .distinctTryWithSuffix(distinctOp(new DistinctOps.Ops[B]), displayNameSuffix = "")
  }

  /** Like [[zoom]], but without the default `_.distinct` filter: the zoomed Var
    * emits every time the parent Var emits, and every write into the zoomed Var
    * updates the parent Var. Use this when the zoomed-in value is mutable.
    *
    * Same as `zoom(in, distinctOp = identity)(out)`.
    */
  def zoomNoDistinct[B](in: A => B)(out: (A, B) => A): Var[B] = {
    zoomWithSuffix(in, out, displayNameSuffix = ".zoomNoDistinct")
  }

  /** Create a strictly evaluated [[DerivedVar]]. See also: [[zoom]].
    *
    * Like [[zoom]], this applies `distinctOp` to the derived Var's reads and writes.
    * Defaults to `_.distinct`.
    */
  def zoomStrict[B](
    in: A => B,
    distinctOp: DistinctOp[B] = (_: DistinctOps.Ops[B]).distinct
  )(
    out: (A, B) => A
  )(implicit owner: Owner
  ): Var[B] = {
    // The distinct layer is an implementation detail, see `zoom`
    new DerivedVar[A, B](this, in, out, owner, displayNameSuffix = ".zoomStrict")
      .distinctTryWithSuffix(distinctOp(new DistinctOps.Ops[B]), displayNameSuffix = "")
  }

  @deprecated("Use Var.zoom – it works like Var.zoomLazy used to. Note: the previous version of Var.zoom which required an Owner was renamed to `zoomStrict`", since = "18.0.0-M3")
  def zoomLazy[B](in: A => B)(out: (A, B) => A): Var[B] = {
    zoom(in)(out)
  }

  private def zoomWithSuffix[B](
    in: A => B,
    out: (A, B) => A,
    displayNameSuffix: String
  ): Var[B] = {
    new LazyDerivedVar[A, B](
      parent = this,
      makeSignal = varDisplayName =>
        LazyStrictSignal.mapSignal(
          parentSignal = signal,
          project = in,
          parentDisplayName = varDisplayName,
          displayNameSuffix = ".signal"
        ),
      updateParent = LazyDerivedVar.standardErrorsF { (currValue, nextZoomedValue) =>
        Some(out(currValue, nextZoomedValue))
      },
      displayNameSuffix = displayNameSuffix
    )
  }

  /** Create a derived Var with an isomorphic transformation, for example
    * by transforming the value in the parent var with a codec.
    *
    * {{{
    * scala
    * val personVar = jsonVar.bimap(decodeJsonIntoPerson)(encodePersonToJson)
    * }}}
    *
    * The two vars become bidirectionally linked, with the underlying state
    * stored in the parent var, and the derived var providing a transformed
    * read-write view into it.
    *
    * Make sure that round-tripping the values through your `getThis` and
    * `getParent` functions results in an equivalent value, otherwise the
    * derived Var will give you different values than what you may expect.
    *
    * Ideally, `getThis` and `getParent` should not throw, but if they do,
    * both the parent and the derived var will be set into error state with
    * the thrown error.
    */
  def bimap[B](getThis: A => B)(getParent: B => A): Var[B] = {
    new LazyDerivedVar[A, B](
      parent = this,
      makeSignal = varDisplayName =>
        LazyStrictSignal.mapSignal(
          parentSignal = signal,
          project = getThis,
          parentDisplayName = varDisplayName,
          displayNameSuffix = ".signal"
        ),
      updateParent = (_, nextZoomedValueTry) => {
        Some(nextZoomedValueTry.map(getParent))
      },
      displayNameSuffix = ".bimap"
    )
  }

  /** Distinct all values (both events and errors) using a comparison function
    *
    * See other distinct* operators in [[DistinctOps]].
    */
  override def distinctTry(isSame: (Try[A], Try[A]) => Boolean): Var[A] = {
    distinctTryWithSuffix(isSame, displayNameSuffix = ".distinct*")
  }

  protected def distinctTryWithSuffix(
    isSame: (Try[A], Try[A]) => Boolean,
    displayNameSuffix: String
  ): Var[A] = {
    new LazyDerivedVar[A, A](
      parent = this,
      makeSignal = varDisplayName =>
        LazyStrictSignal.distinctSignal(
          parentSignal = signal,
          isSame = isSame,
          resetOnStop = false,
          parentDisplayName = varDisplayName,
          displayNameSuffix = ".signal"
        ),
      updateParent = (currValue, nextValue) =>
        if (isSame(currValue, nextValue)) {
          None
        } else {
          Some(nextValue)
        },
      displayNameSuffix = displayNameSuffix
    )
  }

  def setTry(tryValue: Try[A]): Unit = writer.onTry(tryValue)

  final def set(value: A): Unit = setTry(Success(value))

  final def setError(error: Throwable): Unit = setTry(Failure(error))

  /** Do not use on failed Vars. Use [[tryUpdate]] on those.
    *
    * @param mod Note: guarded against exceptions
    */
  def update(mod: A => A): Unit = {
    Transaction { trx =>
      tryNow() match {
        case Success(currentValue) =>
          val nextValue = Try(mod(currentValue)) // this does catch exceptions in mod(currentValue)
          setCurrentValue(nextValue, trx)
        case Failure(err) =>
          AirstreamError.sendUnhandledError(
            VarError("Unable to update a failed Var. Consider Var#tryUpdate instead.", cause = Some(err))
          )
      }
    }
  }

  /** @param mod Note: must not throw */
  def tryUpdate(mod: Try[A] => Try[A]): Unit = {
    // println(s"> init trx from Var.tryUpdate")
    Transaction { trx =>
      val nextValue = mod(getCurrentValue)
      setCurrentValue(nextValue, trx)
    }
  }

  /** Update a boolean Var by flipping its value (true -> false, or false -> true) */
  def invert()(implicit ev: A =:= Boolean): Unit = update(v => ev.flip(!ev(v)))

  /** Observer that writes !var.now(), for vars of booleans. */
  def invertWriter(implicit ev: A =:= Boolean): Observer[Unit] = updater((curr, _) => ev.flip(!ev(curr)))

  @inline def tryNow(): Try[A] = signal.tryNow()

  /** @throws Throwable if currentValue is a Failure */
  @inline def now(): A = signal.now()

  override def toObservable: Signal[A] = signal

  override def toObserver: Observer[A] = writer
}

object Var {

  def apply[A](initial: A): Var[A] = fromTry(Success(initial))

  @inline def fromTry[A](initial: Try[A]): Var[A] = new SourceVar[A](initial)

  @inline def fromEither[A](initial: Either[Throwable, A]): Var[A] = new SourceVar[A](initial.toTry)

  // Unfortunately we need the following tuple types to be concrete classes to satisfy Scala 3

  implicit class VarTuple[A](val tuple: (Var[A], A)) extends AnyVal

  implicit class VarTryTuple[A](val tuple: (Var[A], Try[A])) extends AnyVal

  implicit class VarModTuple[A](val tuple: (Var[A], A => A)) extends AnyVal

  implicit class VarTryModTuple[A](val tuple: (Var[A], Try[A] => Try[A])) extends AnyVal

  /** Set multiple Var values in the same Transaction
    * Example usage: Var.set(var1 -> value1, var2 -> value2)
    *
    * If input contains duplicate vars, reports an Airstream unhandled error.
    * Airstream allows a maximum of one event per observable per transaction.
    */
  def set(values: VarTuple[?]*): Unit = {
    val tryValues: Seq[VarTryTuple[?]] = values.map(t => toTryTuple(t))
    setTry(tryValues: _*)
  }

  /** Set multiple Var values in the same Transaction
    * Example usage: Var.setTry(var1 -> Success(value1), var2 -> Failure(error2))
    *
    * If input contains duplicate vars, reports an Airstream unhandled error.
    * Airstream allows a maximum of one event per observable per transaction.
    */
  def setTry(values: VarTryTuple[?]*): Unit = {
    // println(s"> init trx from Var.set/setTry")
    Transaction { trx =>
      if (hasDuplicateUnderlyingVars(values)(_.tuple._1)) {
        throw VarError("Unable to Var.{set,setTry}: the provided list of vars has duplicates. You can't make an observable emit more than one event per transaction.", cause = None)
      }
      values.foreach(setTryValue(_, trx))
    }
  }

  /** Modify multiple Vars in the same Transaction
    * Example usage: Var.update(var1 -> value1 => value1 + 1, var2 -> value2 => value2 * 2)
    *
    * Mod functions should be PURE.
    *  - If a mod throws, the var will be set to a failed state.
    *  - If you try to update a failed Var, `Var.update` will post an error to unhandled errors,
    *    and none of the Vars will update.
    *
    * Reports an Airstream unhandled error:
    * 1) if currentValue of any of the vars is a Failure.
    * This is atomic: an exception in any of the vars will prevent any of
    * the batched updates in this call from going through.
    * 2) if input contains duplicate vars.
    * Airstream allows a maximum of one event per observable per transaction.
    */
  def update(mods: VarModTuple[?]*): Unit = {
    // println(s"> init trx from Var.update")
    Transaction { trx =>
      if (hasDuplicateUnderlyingVars(mods)(_.tuple._1)) {
        throw VarError("Unable to Var.update: the provided list of vars has duplicates. You can't make an observable emit more than one event per transaction.", cause = None)
      }
      try {
        mods.foreach(_.tuple._1.now())
      } catch {
        case err: Throwable =>
          throw VarError("Unable to Var.update a failed Var. Consider Var.tryUpdate instead.", cause = Some(err))
      }
      // #Note: we compute all the new values before setting any of them.
      val tryValues: Seq[VarTryTuple[?]] = mods.map(t => modToTryTuple(t))
      tryValues.foreach(setTryValue(_, trx))
    }
  }

  /** Modify multiple Vars in the same Transaction
    * Example usage: Var.tryUpdate(var1 -> _.map(_ + 1), var2 -> _.map(_ * 2))
    *
    * Note: provided mods MUST NOT THROW.
    *
    * If input contains duplicate vars, reports an Airstream unhandled error.
    * Airstream allows a maximum of one event per observable per transaction.
    */
  def tryUpdate(mods: VarTryModTuple[?]*): Unit = {
    // println(s"> init trx from Var.tryUpdate")
    Transaction { trx =>
      if (hasDuplicateUnderlyingVars(mods)(_.tuple._1)) {
        throw VarError("Unable to Var.tryUpdate: the provided list of vars has duplicates. You can't make an observable emit more than one event per transaction.", cause = None)
      }
      // #Note: we compute all the new values before setting any of them.
      val tryValues: Seq[VarTryTuple[?]] = mods.map(t => tryModToTryTuple(t))
      tryValues.foreach(setTryValue(_, trx))
    }
  }

  @inline private def toTryTuple[A](varTuple: VarTuple[A]): VarTryTuple[A] = {
    VarTryTuple((varTuple.tuple._1, Success(varTuple.tuple._2)))
  }

  @inline private def modToTryTuple[A](modTuple: VarModTuple[A]): VarTryTuple[A] = {
    VarTryTuple((modTuple.tuple._1, modTuple.tuple._1.tryNow().map(modTuple.tuple._2)))
  }

  @inline private def tryModToTryTuple[A](modTuple: VarTryModTuple[A]): VarTryTuple[A] = {
    VarTryTuple((modTuple.tuple._1, modTuple.tuple._2(modTuple.tuple._1.tryNow())))
  }

  @inline private def setTryValue[A](tuple: VarTryTuple[A], transaction: Transaction): Unit = {
    tuple.tuple._1.setCurrentValue(tuple.tuple._2, transaction)
  }

  @inline private def hasDuplicateUnderlyingVars[A](items: Seq[A])(v: A => Var[?]): Boolean = {
    hasDuplicateKeys(items)(item => v(item).underlyingVar)
  }

  /** Provides methods on Var: split, splitMutate */
  implicit def toSplittableSeqVar[M[_], Input](signal: Var[M[Input]]): SplittableSeqVar[M, Input] = new SplittableSeqVar(signal)

  /** Provides methods on Var: splitOption */
  implicit def toOptionVar[A](v: Var[Option[A]]): OptionVar[A] = new OptionVar(v)

}
