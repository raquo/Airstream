package com.raquo.airstream.extensions

import com.raquo.airstream.core.Signal
import com.raquo.airstream.split.{DuplicateKeysConfig, Splittable}
import com.raquo.airstream.state.{LazyDerivedVar, Var}

import scala.annotation.nowarn

class OptionVar[A](
  private val v: Var[Option[A]]
) extends AnyVal {

  /** This `.split`-s a Var of an Option by the Option's `isDefined` property.
    *
    * @param project - varOfInput => output
    *
    *                  `project` is called whenever the parent var switches from `None` to `Some(value)`.
    *                  `varOfInput` starts with an initial `Some(value)`, and updates when
    *                  the parent var updates from `Some(a)` to `Some(b)`.
    *
    * @param ifEmpty - returned if Option is empty. Evaluated whenever the parent var
    *                  switches from `Some(a)` to `None`, or when the parent var
    *                  starts with a `None`. `ifEmpty` is NOT re-evaluated when the
    *                  parent var emits `None` if its value is already `None`.
    */
  @deprecated("Use splitOption(project).someOrElse(ifEmpty) instead of splitOption(project, ifEmpty)", since = "18.0.0-M2")
  def splitOption[B](
    project: Var[A] => B,
    ifEmpty: => B
  ): Signal[B] = {
    // Note: We never have duplicate keys here, so we can use
    // DuplicateKeysConfig.noWarnings to improve performance
    v.signal
      .distinctByFn((prev, next) => prev.isEmpty && next.isEmpty) // Ignore consecutive `None` events
      .splitSeq(
        key = _ => (),
        duplicateKeys = DuplicateKeysConfig.noWarnings
      ) { signal =>
        val displayNameSuffix = s".splitOption(Some)"
        val childVar = new LazyDerivedVar[Option[A], A](
          parent = v,
          makeSignal = _ => signal, // The split signal is already named
          updateParent = LazyDerivedVar.standardErrorsF { (_, newInput) =>
            Some(Some(newInput))
          },
          displayNameSuffix = displayNameSuffix
        )
        project(childVar)
      }(
        Splittable.UnsafeOptionSplittable
      )
      .map(_.getOrElse(ifEmpty))
  }

  def splitOption[B](
    project: Var[A] => B
  ): Signal[Option[B]] = {
    (splitOption(
      _var => Some(project(_var)),
      ifEmpty = None
    ): @nowarn("msg=deprecated"))
  }
}
