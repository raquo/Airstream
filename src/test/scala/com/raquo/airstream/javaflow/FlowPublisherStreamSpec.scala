package com.raquo.airstream.javaflow

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.{EventStream, Observer}
import com.raquo.airstream.eventbus.EventBus
import com.raquo.airstream.fixtures.{Effect, ExpectedError, FailOnUnhandledErrors, Log, TestableOwner}
import com.raquo.airstream.ownership.{Owner, Subscription}

import java.util.concurrent.Flow
import scala.collection.mutable
import scala.util.{Failure, Success}

class FlowPublisherStreamSpec extends UnitSpec with FailOnUnhandledErrors {

  class RangePublisher(range: Range) extends Flow.Publisher[Int] {
    def subscribe(subscriber: Flow.Subscriber[? >: Int]): Unit = {
      val subscription = new Flow.Subscription {
        def request(n: Long): Unit = range.foreach(subscriber.onNext(_))
        def cancel(): Unit = ()
      }
      subscriber.onSubscribe(subscription)
    }
  }

  /** Publisher that needs to connect to a server before it can emit events, so it calls
    * `onSubscribe` some time after `subscribe`. Call [[onConnected]] to simulate that.
    */
  class ServerPublisher(
    log: Log,
    onRequest: Flow.Subscriber[? >: Int] => Unit = _ => ()
  ) extends Flow.Publisher[Int] {

    val subscribers: mutable.Buffer[Flow.Subscriber[? >: Int]] = mutable.Buffer()

    def subscribe(subscriber: Flow.Subscriber[? >: Int]): Unit = {
      subscribers += subscriber
      log += s"connecting-${subscribers.size}"
    }

    /** @param index Starts with 1, same as in the log. */
    def onConnected(index: Int): Unit = {
      val subscriber = subscribers(index - 1)
      subscriber.onSubscribe(new Flow.Subscription {
        def request(n: Long): Unit = {
          log += s"request-$index"
          onRequest(subscriber)
        }
        def cancel(): Unit = log += s"cancel-$index"
      })
    }
  }

  it("EventStream.fromPublisher") {

    implicit val owner: Owner = new TestableOwner

    val range = 1 to 3
    val stream = EventStream.fromPublisher(new RangePublisher(range))

    val effects = mutable.Buffer[Effect[?]]()
    val sub1 = stream.foreach(newValue => effects += Effect("obs1", newValue))

    effects.toList shouldBe range.map(i => Effect("obs1", i))
    effects.clear()

    sub1.kill()

    val sub2 = stream.foreach(newValue => effects += Effect("obs2", newValue))

    effects.toList shouldBe range.map(i => Effect("obs2", i))
    effects.clear()
  }

  it("stream restarted from inside cancel() is cancelled again later") {
    implicit val owner: Owner = new TestableOwner
    val log = new Log
    val subscribers = mutable.Buffer[Flow.Subscriber[? >: Int]]()
    var maybeSub2: Option[Subscription] = None
    lazy val stream: EventStream[Int] = EventStream.fromPublisher(new Flow.Publisher[Int] {
      def subscribe(subscriber: Flow.Subscriber[? >: Int]): Unit = {
        subscribers += subscriber
        val index = subscribers.size
        log += s"subscribe-$index"
        subscriber.onSubscribe(new Flow.Subscription {
          def request(n: Long): Unit = log += s"request-$index"
          def cancel(): Unit = {
            log += s"cancel-$index"
            if (index == 1) {
              maybeSub2 = Some(stream.foreach(v => log += s"obs2: $v"))
            }
          }
        })
      }
    })

    val sub1 = stream.foreach(v => log += s"obs1: $v")
    assert(log.flush() == "subscribe-1, request-1")

    subscribers(0).onNext(1)
    assert(log.flush() == "obs1: 1")

    sub1.kill()
    assert(log.flush() == "cancel-1, subscribe-2, request-2")

    subscribers(1).onNext(2)
    assert(log.flush() == "obs2: 2")

    maybeSub2.get.kill()
    assert(log.flush() == "cancel-2")

    val sub3 = stream.foreach(v => log += s"obs3: $v")
    assert(log.flush() == "subscribe-3, request-3")

    subscribers(2).onNext(3)
    assert(log.flush() == "obs3: 3")

    sub3.kill()
    assert(log.flush() == "cancel-3")
  }

  it("error thrown by cancel() is sent to unhandled, and the stream can start again") {
    implicit val owner: Owner = new TestableOwner
    val log = new Log
    val subscribers = mutable.Buffer[Flow.Subscriber[? >: Int]]()
    val stream: EventStream[Int] = EventStream.fromPublisher(new Flow.Publisher[Int] {
      def subscribe(subscriber: Flow.Subscriber[? >: Int]): Unit = {
        subscribers += subscriber
        val index = subscribers.size
        log += s"subscribe-$index"
        subscriber.onSubscribe(new Flow.Subscription {
          def request(n: Long): Unit = log += s"request-$index"
          def cancel(): Unit = {
            log += s"cancel-$index"
            throw ExpectedError(s"cancel-$index-error")
          }
        })
      }
    })

    for (index <- 1 to 2) {
      val sub = stream.foreach(v => log += s"obs$index: $v")
      assert(log.flush() == s"subscribe-$index, request-$index")

      subscribers(index - 1).onNext(index)
      assert(log.flush() == s"obs$index: $index")

      sub.kill()
      assert(log.flush() == s"cancel-$index")
      assertUnhandledErrors(s"cancel-$index-error")
    }
  }

  it("stream stopped before the publisher is ready: subscription is cancelled when it's ready") {
    implicit val owner: Owner = new TestableOwner
    val log = new Log
    val publisher = new ServerPublisher(log)

    val sub = EventStream.fromPublisher(publisher).foreach(v => log += s"obs: $v")
    assert(log.flush() == "connecting-1")

    // There is no subscription to cancel yet
    sub.kill()
    assert(log.flush() == "-")

    publisher.onConnected(1)
    assert(log.flush() == "cancel-1")
  }

  it("stream restarted before the publisher is ready: only the old subscription is cancelled") {
    implicit val owner: Owner = new TestableOwner
    val log = new Log
    val publisher = new ServerPublisher(log)
    val stream = EventStream.fromPublisher(publisher)

    stream.foreach(v => log += s"obs1: $v").kill()
    assert(log.flush() == "connecting-1")

    val sub2 = stream.foreach(v => log += s"obs2: $v")
    assert(log.flush() == "connecting-2")

    publisher.onConnected(1)
    assert(log.flush() == "cancel-1")

    publisher.onConnected(2)
    assert(log.flush() == "request-2")

    publisher.subscribers(1).onNext(2)
    assert(log.flush() == "obs2: 2")

    sub2.kill()
    assert(log.flush() == "cancel-2")

    // Stopped before the publisher is ready again: must not cancel subscription 2 again
    stream.foreach(v => log += s"obs3: $v").kill()
    assert(log.flush() == "connecting-3")

    publisher.onConnected(3)
    assert(log.flush() == "cancel-3")
  }

  it("emitOnce: stream stopped before the publisher is ready does not emit after a restart") {
    implicit val owner: Owner = new TestableOwner
    val log = new Log
    val publisher = new ServerPublisher(log, onRequest = _.onNext(1))
    val stream = EventStream.fromPublisher(publisher, emitOnce = true)

    stream.foreach(v => log += s"obs1: $v").kill()
    assert(log.flush() == "connecting-1")

    // With `emitOnce`, we only subscribe to the publisher on the first start
    val sub2 = stream.foreach(v => log += s"obs2: $v")
    assert(log.flush() == "-")

    publisher.onConnected(1)
    assert(log.flush() == "cancel-1")

    sub2.kill()
    assert(log.flush() == "-")
  }

  it("publisher slow to stop: its late events are ignored by the restarted stream") {
    implicit val owner: Owner = new TestableOwner
    val log = new Log
    val publisher = new ServerPublisher(log)
    val stream = EventStream.fromPublisher(publisher)

    def addObserver(index: Int): Subscription = {
      stream.addObserver(Observer.fromTry {
        case Success(v) => log += s"obs$index: $v"
        case Failure(err) => log += s"obs$index: ${err.getMessage}"
      })
    }

    val sub1 = addObserver(1)
    publisher.onConnected(1)
    assert(log.flush() == "connecting-1, request-1")

    publisher.subscribers(0).onNext(1)
    assert(log.flush() == "obs1: 1")

    sub1.kill()
    assert(log.flush() == "cancel-1")

    val sub2 = addObserver(2)
    publisher.onConnected(2)
    assert(log.flush() == "connecting-2, request-2")

    publisher.subscribers(0).onNext(-1)
    publisher.subscribers(0).onError(ExpectedError("late-error"))
    assert(log.flush() == "-")

    publisher.subscribers(1).onNext(2)
    publisher.subscribers(1).onError(ExpectedError("error-2"))
    assert(log.flush() == "obs2: 2, obs2: error-2")

    sub2.kill()
    assert(log.flush() == "cancel-2")
  }

  it("stream stopped by the event that the publisher emits as soon as it's ready") {
    val owner = new TestableOwner
    val log = new Log
    val publisher = new ServerPublisher(log, onRequest = _.onNext(1))

    // We only need one event from this publisher
    EventStream.fromPublisher(publisher).foreach { v =>
      log += s"obs: $v"
      owner.killSubscriptions()
    }(owner)
    assert(log.flush() == "connecting-1")

    publisher.onConnected(1)
    assert(log.flush() == "request-1, obs: 1, cancel-1")
  }

  it("observer is replaced inside subscribe(), new observer gets the events") {
    implicit val owner: TestableOwner = new TestableOwner
    val log = new Log
    var maybeSub1: Option[Subscription] = None
    var maybeSubscriber: Option[Flow.Subscriber[? >: Int]] = None
    lazy val stream: EventStream[Int] = EventStream.fromPublisher(new Flow.Publisher[Int] {
      def subscribe(subscriber: Flow.Subscriber[? >: Int]): Unit = {
        log += "subscribe"
        maybeSubscriber = Some(subscriber)
        maybeSub1.foreach(_.kill())
        // The stream has no observers now, but it's still starting
        subscriber.onSubscribe(new Flow.Subscription {
          def request(n: Long): Unit = log += "request"
          def cancel(): Unit = log += "cancel"
        })
        stream.addObserver(log.observer("obs2"))
      }
    })

    // Switch to `stream` later, so that we have `sub1` when it starts
    val bus = new EventBus[EventStream[Int]]
    maybeSub1 = Some(bus.events.flattenSwitch.addObserver(log.observer("obs1")))
    bus.emit(stream)
    assert(log.flush() == "subscribe, request")

    maybeSubscriber.get.onNext(1)
    assert(log.flush() == "obs2: 1")

    owner.killSubscriptions()
    assert(log.flush() == "cancel")
  }
}
