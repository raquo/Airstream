package com.raquo.airstream.core

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.custom.{CustomSignalSource, CustomSource}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{FailOnUnhandledErrors, Log, LoggedSignal, LoggedStream, TestableOwner}
import com.raquo.airstream.ownership.Subscription
import com.raquo.airstream.state.Var

import scala.util.Success

/** While an observable is starting, its parents keep running, even if user code removes
  * all of their other observers. They already have the starting observable as their
  * observer.
  *
  * See also: [[StoppedWhileStartingSpec]], [[AddingObserverSpec]]
  */
class NeededWhileStartingSpec extends UnitSpec with FailOnUnhandledErrors {

  private class Context {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    val a = new LoggedStream("a", log)
    val b = new LoggedStream("b", log)
    val c = new LoggedStream("c", log)
  }

  it("parent that's briefly observed by its sibling's start callback keeps running") {
    val ctx = new Context
    import ctx._

    a.onStart = _ => {
      b.observable.addObserver(log.observer("brief")).kill()
      log += "a-start-end"
    }

    val sub = a.observable.mergeWith(b.observable).addObserver(log.observer("obs"))
    assert(log.flush() == "a-start-1, b-start-1, a-start-end")

    a.emit(1)
    assert(log.flush() == "obs: 1")

    b.emit(2)
    assert(log.flush() == "obs: 2")

    sub.kill()
    assert(log.flush() == "a-stop-1, b-stop-1")
  }

  it("parent that was already running keeps running when its only observer is replaced") {
    val ctx = new Context
    import ctx._

    val oldSub = b.observable.addObserver(log.observer("old"))
    assert(log.flush() == "b-start-1")

    a.onStart = _ => {
      oldSub.kill()
      log += "a-start-end"
    }

    val newSub = a.observable.mergeWith(b.observable).addObserver(log.observer("new"))
    assert(log.flush() == "a-start-1, a-start-end")

    b.emit(1)
    assert(log.flush() == "new: 1")

    newSub.kill()
    assert(log.flush() == "a-stop-1, b-stop-1")
  }

  /** The only observer of `parent` is removed after `makeChild(parent)` has observed it
    * in its `onWillStart`, but before its `onStart`.
    */
  private def testParentKeepsRunning[Parent <: Observable[Int]](
    name: String,
    makeParent: LoggedStream => Parent
  )(
    makeChild: Parent => Observable[Int]
  ): Unit = {
    it(s"$name: parent keeps running when its only observer is replaced") {
      val ctx = new Context
      import ctx._

      val parent = makeParent(b)
      val child = makeChild(parent).matchStreamOrSignal(identity, _.updates)

      // Some operators only get their inner observable when they're started
      child.addObserver(Observer.empty).kill()
      assert(log.flush() == "b-start-1, b-stop-1")

      val oldSub = parent.addObserver(Observer.empty)
      assert(log.flush() == "b-start-2")

      a.onStart = _ => {
        oldSub.kill()
        log += "a-start-end"
      }
      val newSub = a.observable.mergeWith(child).addObserver(log.observer("new"))
      assert(log.flush() == "a-start-1, a-start-end")

      b.emit(1)
      assert(log.flush() == "new: 1")

      newSub.kill()
      assert(log.flush() == "a-stop-1, b-stop-2")
    }
  }

  private def testStreamParent(name: String)(makeChild: EventStream[Int] => Observable[Int]): Unit = {
    testParentKeepsRunning(name, _.observable)(makeChild)
  }

  private def testSignalParent(name: String)(makeChild: Signal[Int] => Observable[Int]): Unit = {
    testParentKeepsRunning(name, _.observable.startWith(0, cacheInitialValue = true))(makeChild)
  }

  testStreamParent("stream.map")(_.map(identity))

  testStreamParent("startWith")(_.startWith(0, cacheInitialValue = true))

  testStreamParent("flatMapMerge")(parent => Signal.fromValue(0).flatMapMerge(_ => parent))

  testStreamParent("signal.flatMapSwitch(stream)")(parent => Signal.fromValue(0).flatMapSwitch(_ => parent))

  testStreamParent("EventBus") { parent =>
    val bus = new EventBus[Int]
    bus.writer.addSource(parent)(new TestableOwner)
    bus.events
  }

  testSignalParent("signal.map")(_.map(identity))

  testSignalParent("combined signal")(_.combineWithFn(Signal.fromValue(0))(_ + _))

  testSignalParent("signal.flatMapSwitch(signal)")(parent => Signal.fromValue(0).flatMapSwitch(_ => parent))

  testSignalParent("stream.flatMapSwitch(signal)")(parent =>
    EventStream.fromValue(0, emitOnce = true).flatMapSwitch(_ => parent)
  )

  it("unrelated observables stop right away") {
    val ctx = new Context
    import ctx._

    val unrelatedSub = c.observable.addObserver(log.observer("unrelated"))
    assert(log.flush() == "c-start-1")

    a.onStart = _ => {
      unrelatedSub.kill()
      log += "a-start-end"
    }

    a.observable.mergeWith(b.observable).addObserver(log.observer("obs"))
    assert(log.flush() == "a-start-1, c-stop-1, a-start-end, b-start-1")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1, b-stop-1")
  }

  it("observables that only a nested addObserver call needs stop right away") {
    val ctx = new Context
    import ctx._

    a.onStart = _ => {
      c.observable.map(identity).addObserver(log.observer("nested")).kill()
      log += "a-start-end"
    }

    a.observable.mergeWith(b.observable).addObserver(log.observer("obs"))
    assert(log.flush() == "a-start-1, c-start-1, c-stop-1, a-start-end, b-start-1")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1, b-stop-1")
  }

  it("source that keeps running doesn't emit its on-start event again") {
    val ctx = new Context
    import ctx._

    var numStarts = 0
    val source = EventStream.fromCustomSource[String](
      start = (fireEvent, _, _, _) => {
        numStarts += 1
        fireEvent(s"start-$numStarts")
      },
      stop = _ => log += "source-stop"
    )

    val oldSub = source.addObserver(log.observer("old"))
    assert(log.flush() == "old: start-1")

    // The new observer joins a running source, same as if the old one was still there
    a.onStart = _ => oldSub.kill()
    val newSub = a.observable.map(_.toString).mergeWith(source).addObserver(log.observer("new"))
    assert(log.flush() == "a-start-1")

    newSub.kill()
    assert(log.flush() == "a-stop-1, source-stop")
  }

  it("observers that are killed while starting don't get any more events") {
    val ctx = new Context
    import ctx._

    val source = a.observable.startWith(0)
    val oldSub = source.addObserver(log.observer("old"))
    assert(log.flush() == "old: 0, a-start-1")

    source.map(_ * 10).addObserver(Observer { v =>
      if (v == 0) {
        oldSub.kill()
      }
      log += s"new: $v"
    })
    assert(log.flush() == "new: 0")

    a.emit(1)
    assert(log.flush() == "new: 10")

    owner.killSubscriptions()
    assert(log.flush() == "a-stop-1")
  }

  it("signal processes the update that its source is emitting once, if its other observer is replaced") {
    val ctx = new Context
    import ctx._

    val bus = new EventBus[Int]
    val signal = bus.events.startWith(1).map(_ * 10)
    val sum = signal.scanLeft(0)(_ + _)

    var maybeOldSub: Option[Subscription] = None
    var isFirst = true

    // This observer comes before `signal` in the list of observers of `bus.events`
    bus.events.addObserver(Observer { _ =>
      if (isFirst) {
        isFirst = false
        sum.addObserver(Observer { v =>
          log += s"sum: $v"
          maybeOldSub.foreach(_.kill())
          maybeOldSub = None
        })
      }
    })
    maybeOldSub = Some(signal.addObserver(Observer.empty))

    bus.emit(2)
    assert(log.flush() == "sum: 10, sum: 30")

    bus.emit(3)
    assert(log.flush() == "sum: 60")
  }

  for (isStream <- List(false, true)) {
    val name = if (isStream) "stream.flatMapSwitch(signal)" else "signal.flatMapSwitch(signal)"

    def makeSwitched(page: Var[Int])(project: Int => Signal[Int]): Observable[Int] = {
      if (isStream) page.signal.toStream.flatMapSwitch(project) else page.signal.flatMapSwitch(project)
    }

    it(s"$name: next signal is briefly observed while switching to it, its source keeps running") {
      val ctx = new Context
      import ctx._

      val next = a.observable.startWith(0)
      val page = Var(1)
      makeSwitched(page)(p => if (p == 1) Signal.fromValue(-1) else next).foreach { v =>
        log += s"obs: $v"
        if (v == 0) {
          next.addObserver(log.observer("brief")).kill()
        }
      }
      assert(log.flush() == "obs: -1")

      page.set(2)
      assert(log.flush() == "obs: 0, brief: 0, a-start-1")

      a.emit(1)
      assert(log.flush() == "obs: 1")

      owner.killSubscriptions()
      assert(log.flush() == "a-stop-1")
    }

    for (isRestarted <- List(false, true)) {
      val action = if (isRestarted) "stopped and restarted" else "stopped"

      it(s"$name: $action by the next signal's map callback while switching to it") {
        val ctx = new Context
        import ctx._

        val source = new LoggedSignal("s", log)
        val page = Var(1)
        var isFirst = true
        lazy val switched: Observable[Int] = makeSwitched(page)(p => if (p == 1) Signal.fromValue(-1) else next)
        lazy val sub: Subscription = switched.addObserver(log.observer("obs1"))
        lazy val next: Signal[Int] = source.observable.map { v =>
          if (isFirst) {
            isFirst = false
            sub.kill()
            if (isRestarted) {
              switched.addObserver(log.observer("obs2"))
            }
          }
          v + 100
        }
        sub
        assert(log.flush() == "obs1: -1")

        page.set(2)
        // If the parent is a signal, `obs2` would ideally not get 100 twice. But it was
        // added while `next` was still calculating that value. If it's not restarted, `s`
        // would ideally not start, see `AddingObserverSpec` for why it does.
        withClue(if (isRestarted && isStream) "" else "[known limitation] ") {
          assert(log.flush() == (
            if (!isRestarted) "s-start-1, s-stop-1"
            else if (isStream) "obs2: 100, s-start-1"
            else "obs2: 100, obs2: 100, s-start-1"
          ))
        }

        source.emit(1)
        assert(log.flush() == (if (isRestarted) "obs2: 101" else "-"))

        owner.killSubscriptions()
        assert(log.flush() == (if (isRestarted) "s-stop-1" else "-"))

        // Each event is only emitted once
        switched.addObserver(log.observer("obs3"))
        assert(log.flush() == (if (isRestarted && isStream) "s-start-2" else "obs3: 101, s-start-2"))
        source.emit(5)
        assert(log.flush() == "obs3: 105")
        owner.killSubscriptions()
        assert(log.flush() == "s-stop-2")
      }
    }

    // Unlike in the test above, the next signal already has its value when we restart
    it(s"$name: stopped and restarted by the next signal's `onWillStart` while switching to it, emits its value once") {
      val ctx = new Context
      import ctx._

      val page = Var(1)
      var isFirst = true
      lazy val switched: Observable[Int] = makeSwitched(page)(p => if (p == 1) Signal.fromValue(-1) else next)
      lazy val sub: Subscription = switched.addObserver(log.observer("obs1"))
      lazy val next: Signal[Int] = new CustomSignalSource[Int](Success(0), (_, _, _, _) =>
        CustomSource.Config(
          onWillStart = () => {
            if (isFirst) {
              isFirst = false
              sub.kill()
              switched.addObserver(log.observer("obs2"))
            }
          },
          onStart = () => log += "start",
          onStop = () => log += "stop"
        )
      )
      sub
      assert(log.flush() == "obs1: -1")

      page.set(2)
      assert(log.flush() == "obs2: 0, start")

      owner.killSubscriptions()
      assert(log.flush() == "stop")
    }
  }
}
