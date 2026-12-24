package com.raquo.airstream.javaflow

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.EventStream
import com.raquo.airstream.fixtures.{Effect, ExpectedError, FailOnUnhandledErrors, Log, TestableOwner}
import com.raquo.airstream.ownership.{Owner, Subscription}

import java.util.concurrent.Flow
import scala.collection.mutable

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
}
