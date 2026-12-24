package com.raquo.airstream.distinct

import com.raquo.airstream.core.{EventStream, Signal}
import com.raquo.airstream.split.KeyedStrictSignal
import com.raquo.airstream.state.{StrictSignal, Var}

import scala.util.{Failure, Success, Try}

/** Operators that implement skipping of consecutive non-distinct events.
  *
  * Conceptually, `distinct*` operators are filters, like `filter` on streams. If a value
  * does not pass the filter, the resulting stream, signal or Var never uses it. For example,
  * `now()` on a distinct signal or Var returns the last value that passed the filter, even if
  * the parent has a newer value. `update` on a distinct Var starts from that value too, so it
  * can overwrite the parent's changes that the distinct Var has skipped.
  *
  * Without observers, strict signals and Vars only check the parent's current value when you
  * read them, so they don't know about any values that the parent had between the reads.
  *
  * All callbacks are guarded against exceptions: if a callback throws, the resulting
  * observable emits that error instead of the event that was being checked. The parent's
  * next event is always considered distinct from that error, so it's emitted without calling
  * the callback. After that, events are compared as usual.
  */
trait DistinctOps[+Self, +A] {

  /** Distinct events (but keep all errors) by == (equals) comparison */
  def distinct: Self = distinctByFn(_ == _)

  /** Distinct events (but keep all errors) by matching key
    * Note: `key(event)` might be evaluated more than once for each event
    */
  def distinctBy(key: A => Any): Self = distinctByFn(key(_) == key(_))

  /** Distinct events (but keep all errors) by reference equality (eq) */
  def distinctByRef(implicit ev: A <:< AnyRef): Self = distinctByFn(ev(_) eq ev(_))

  /** Distinct events (but keep all errors) using a comparison function */
  def distinctByFn(isSame: (A, A) => Boolean): Self = distinctTry {
    case (Success(prev), Success(next)) => isSame(prev, next)
    case _ => false
  }

  /** Collapse consecutive `None` events into one, keep Some(_) events as-is. */
  def distinctNoneOnly[AA](implicit ev: A <:< Option[AA]): Self =
    distinctByFn(isSame = ev(_).isEmpty && ev(_).isEmpty)

  /** Distinct errors only (but keep all events) using a comparison function */
  def distinctErrors(isSame: (Throwable, Throwable) => Boolean): Self = distinctTry {
    case (Failure(prevErr), Failure(nextErr)) => isSame(prevErr, nextErr)
    case _ => false
  }

  /** Distinct all values (both events and errors) using a comparison function
    *
    * Implementations typically instantiate subtypes of [[DistinctStream]] or [[DistinctSignal]] matching the [[Self]] type:
    *  - [[EventStream.distinctTry]]
    *  - [[Signal.distinctTry]]
    *  - [[StrictSignal.distinctTry]]
    *  - [[KeyedStrictSignal.distinctTry]]
    *  - [[Var.distinctTry]]
    *  - [[DistinctOps.Ops.distinctTry]]
    */
  def distinctTry(isSame: (Try[A], Try[A]) => Boolean): Self
}

object DistinctOps {

  type Distinctor[A] = (Try[A], Try[A]) => Boolean

  type DistinctOp[A] = Ops[A] => (Try[A], Try[A]) => Boolean

  def DistinctOp[A](f: Ops[A] => (Try[A], Try[A]) => Boolean): DistinctOp[A] =
    f

  /** Distinct operators packaged as plain distinctor functions */
  class Ops[A]
  extends DistinctOps[Distinctor[A], A]
  with Distinctor[A] {

    override def distinctTry(isSame: Distinctor[A]): Distinctor[A] = isSame

    // This allows us to use instance of `Ops` itself as a distinctor
    // This lets us pass `identity` to `distinctCompose` to support pre-v18 split operator syntax.
    override def apply(v1: Try[A], v2: Try[A]): Boolean = false
  }
}
