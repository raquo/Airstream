package com.raquo.airstream.debug

import scala.util.Try

/** Debugger for observables
  *
  * @param onEvalFromParent Only for signals. Fired when a stopped signal gets its value from the parent:
  *                         1) when its initial value is evaluated, e.g. when the signal is first started, AND
  *                         2) also when the signal is re-started after being stopped, to re-sync its value
  *                            with the parent, if the parent has updated, AND
  *                         3) when reading a stopped LazyStrictSignal, e.g. with .now(), if the parent has updated.
  *                         When the signal is running, its updates are reported to `onFire` instead.
  *                         #TODO[Integrity]: I'm not 100% sure if this hook reports correctly.
  *                          - It actually reports the debugger signal's own evaluations
  *                            and I'm not 100% sure that they match with the parent's calls. I think they
  *                            should match, at least if parent signal is always used via its debug signal,
  *                            but to be honest I'm not really sure.
  */
case class Debugger[-A](
  onStart: () => Unit = () => (),
  onStop: () => Unit = () => (),
  onFire: Try[A] => Unit = (_: Try[A]) => (),
  onEvalFromParent: Try[A] => Unit = (_: Try[A]) => ()
)
