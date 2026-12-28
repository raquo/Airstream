package com.raquo.airstream.fixtures

import com.raquo.airstream.core.{EventStream, Observable, Observer, Signal}

import scala.collection.mutable
import scala.util.{Success, Try}

/** For checking the exact order of events, starts and stops. */
class Log {

  private val entries: mutable.Buffer[String] = mutable.Buffer()

  def +=(entry: String): Unit = entries += entry

  /** Returns what was logged since the last call, in order. "-" means nothing. */
  def flush(): String = {
    val result = if (entries.isEmpty) "-" else entries.mkString(", ")
    entries.clear()
    result
  }

  /** Logs every value as "name: value", and every error as "name: ERR message" */
  def observer[A](name: String): Observer[A] = {
    Observer.fromTry { case value => this += s"$name: ${Log.show(value)}" }
  }
}

object Log {

  def show(value: Try[Any]): String = value.fold(err => s"ERR ${err.getMessage}", _.toString)
}

/** Custom source that logs its starts and stops, with their startIndex. */
abstract class LoggedSource(name: String, log: Log) {

  /** Called from inside the source's `start` callback */
  var onStart: Int => Unit = _ => ()

  /** Called from inside the source's `stop` callback */
  var onStop: Int => Unit = _ => ()

  private var _isRunning: Boolean = false

  /** Whether this source has any observers */
  def isRunning: Boolean = _isRunning

  protected var fire: Int => Unit = _ => ()

  protected def logStart(startIndex: Int): Unit = {
    _isRunning = true
    log += s"$name-start-$startIndex"
    onStart(startIndex)
  }

  protected def logStop(startIndex: Int): Unit = {
    _isRunning = false
    log += s"$name-stop-$startIndex"
    onStop(startIndex)
  }

  def observable: Observable[Int]

  def emit(value: Int): Unit = fire(value)
}

class LoggedStream(name: String, log: Log) extends LoggedSource(name, log) {

  override val observable: EventStream[Int] = EventStream.fromCustomSource[Int](
    start = (fireEvent, _, getStartIndex, _) => {
      fire = fireEvent
      logStart(getStartIndex())
    },
    stop = logStop(_)
  )
}

class LoggedSignal(name: String, log: Log) extends LoggedSource(name, log) {

  override val observable: Signal[Int] = Signal.fromCustomSource[Int](
    initial = Success(0),
    start = (setValue, _, getStartIndex, _) => {
      fire = v => setValue(Success(v))
      logStart(getStartIndex())
    },
    stop = logStop(_)
  )
}
