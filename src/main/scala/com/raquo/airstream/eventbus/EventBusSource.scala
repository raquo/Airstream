package com.raquo.airstream.eventbus

import com.raquo.airstream.core.EventStream

/** One source of an [[EventBusStream]]. The same `stream` can be added more than once,
  * each time as a new [[EventBusSource]].
  */
private[eventbus] class EventBusSource[A](val stream: EventStream[A]) {

  /** Whether the bus has added its observer to [[stream]], for this source. */
  var isObserved: Boolean = false
}
