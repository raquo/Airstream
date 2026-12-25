package com.raquo.airstream.state

import com.raquo.airstream.common.SignalWithSignalParent
import com.raquo.airstream.core.Signal
import com.raquo.airstream.debug.{Debugger, DebuggerSignal}
import com.raquo.airstream.distinct.DistinctSignal
import com.raquo.airstream.map.MapSignal
import com.raquo.airstream.scan.ScanLeftSignalFromSignal

import scala.util.Try

/** #TODO[Naming,Org] Messy
  *
  * This signal offers the API of a [[StrictSignal]] but is actually
  * lazy. All it does is let you PULL the signal's current value.
  * This mostly works fine if your signal does not depend on any streams.
  *
  * We use this signal internally for derived Var use cases where we know
  * that it should work fine. we may change the naming and structure of
  * this class when we implement settle on a long term strategy for
  * peekNow / pullNow https://github.com/raquo/Laminar/issues/130
  *
  * If the parent has updated, reading this signal's value also updates it. If this signal
  * has observers, they get the new value a bit later, when the parent's event gets here.
  * See `pullFromParent` in [[SignalWithSignalParent]].
  */
trait LazyStrictSignal[I, O]
extends WritableStrictSignal[O]
with SignalWithSignalParent[I, O] {

  protected val displayNameSuffix: String

  protected def parentDisplayName: String = parent.displayName

  override protected def defaultDisplayName: String = parentDisplayName + displayNameSuffix + s"@${hashCode()}"

  // This is `final` because observers get `maybeLastSeenCurrentValue`, not `tryNow()`,
  // so if you override this, they could get a different value.
  final override def tryNow(): Try[O] = {
    // dom.console.log(s"> ${this} > tryNow")
    // LazyStrictSignal-s are lazy, so if we want to actively pull a fresh value
    // from a LazyStrictSignal that depends on another LazyStrictSignal, we need
    // to force-evaluate the current value of that parent signal.
    // Calling `tryNow()` on the parent does this recursively until we reach a
    // (typically) StrictSignal parent, then we can check if that strict parent has
    // updated since we last checked, and if that's the case, we can pull its value
    // down this chain.
    pullFromParent(parent.tryNow())
    super.tryNow()
  }
}

object LazyStrictSignal {

  // #nc[lazy] expose LazyStrictSignal as .observeLazy()?

  /** Convert any signal into a LazyStrictSignal */
  def apply[A](
    parentSignal: Signal[A],
    parentDisplayName: => String, // parentSignal.displayName
    displayNameSuffix: String, // ".lazyStrictSignal"
  ): StrictSignal[A] = {
    mapSignal[A, A](
      parentSignal, project = identity, parentDisplayName, displayNameSuffix
    )
  }

  /** .map + make lazy-strict */
  def mapSignal[I, O](
    parentSignal: Signal[I],
    project: I => O,
    parentDisplayName: => String,
    displayNameSuffix: String,
  ): StrictSignal[O] = {
    def _pdn: String = parentDisplayName // def, not val: the parent may be renamed later
    val _dns = displayNameSuffix

    new MapSignal[I, O](parentSignal, project, recover = None)
      with LazyStrictSignal[I, O] {

      override protected def parentDisplayName: String = _pdn

      override protected val displayNameSuffix: String = _dns

      override protected def displayClassName: String = s"LazyStrictSignal{}"
    }
  }

  def mapRecoverSignal[I, O](
    parentSignal: Signal[I],
    projectValue: I => O,
    recoverError: PartialFunction[Throwable, Option[O]],
    parentDisplayName: => String,
    displayNameSuffix: String,
  ): StrictSignal[O] = {
    def _pdn: String = parentDisplayName // def, not val: the parent may be renamed later
    val _dns = displayNameSuffix
    new MapSignal[I, O](parentSignal, projectValue, Some(recoverError))
      with LazyStrictSignal[I, O] {

      override protected def parentDisplayName: String = _pdn

      override protected val displayNameSuffix: String = _dns

      override protected def displayClassName: String = s"MapSignal+LazyStrictSignal"
    }
  }

  def distinctSignal[A](
    parentSignal: Signal[A],
    isSame: (Try[A], Try[A]) => Boolean,
    resetOnStop: Boolean,
    parentDisplayName: => String,
    displayNameSuffix: String,
  ): StrictSignal[A] = {
    def _pdn: String = parentDisplayName // def, not val: the parent may be renamed later
    val _dns = displayNameSuffix

    new DistinctSignal[A](parentSignal, isSame, resetOnStop)
      with LazyStrictSignal[A, A] {

      override protected def parentDisplayName: String = _pdn

      override protected val displayNameSuffix: String = _dns

      override protected def displayClassName: String = s"DistinctSignal+LazyStrictSignal"
    }
  }

  def scanLeftRecoverSignal[A, B](
    parentSignal: Signal[A],
    makeInitial: Try[A] => Try[B],
    combine: (Try[B], Try[A]) => Try[B],
    resumeOnError: Boolean,
    parentDisplayName: => String,
    displayNameSuffix: String,
  ): StrictSignal[B] = {
    def _pdn: String = parentDisplayName // def, not val: the parent may be renamed later
    val _dns = displayNameSuffix

    new ScanLeftSignalFromSignal(
      parent = parentSignal,
      makeInitial = makeInitial,
      fn = combine,
      resumeOnError = resumeOnError,
    ) with LazyStrictSignal[A, B] {

      override protected def parentDisplayName: String = _pdn

      override protected val displayNameSuffix: String = _dns

      override protected def displayClassName: String = "ScanLeftSignal+LazyStrictSignal"
    }
  }

  def debuggerSignal[A](
    parentSignal: Signal[A],
    debugger: Debugger[A],
    parentDisplayName: => String,
    displayNameSuffix: String,
  ): StrictSignal[A] = {
    def _pdn: String = parentDisplayName // def, not val: the parent may be renamed later
    val _dns = displayNameSuffix

    new DebuggerSignal[A](parentSignal, debugger)
      with LazyStrictSignal[A, A] {

      override protected def parentDisplayName: String = _pdn

      override protected val displayNameSuffix: String = _dns

      override protected def displayClassName: String = "DebuggerSignal+LazyStrictSignal"
    }
  }
}
