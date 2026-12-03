package com.raquo.airstream.util

import com.raquo.airstream.UnitSpec

import scala.collection.mutable

class CallbackRegistrySpec extends UnitSpec {

  it("calls registered callbacks in registration order, until unregistered") {
    val log = mutable.Buffer[String]()
    val registry = new CallbackRegistry[Int](name = "test")
    val first: Int => Unit = n => log += s"first-$n"
    val second: Int => Unit = n => log += s"second-$n"

    assert(registry.isEmpty)
    registry.send(0)
    assert(log.isEmpty)

    // --

    registry.register(first)
    registry.register(second)
    assert(registry.nonEmpty)
    registry.send(1)
    assert(log.toList == List("first-1", "second-1"))
    log.clear()

    // --

    registry.unregister(first)
    registry.send(2)
    assert(log.toList == List("second-2"))
    log.clear()

    // --

    registry.unregister(second)
    assert(registry.isEmpty)
    registry.send(3)
    assert(log.isEmpty)
  }

  it("unregistering a function that isn't registered throws, naming the registry") {
    val registry = new CallbackRegistry[Int](name = "test")
    val fn: Int => Unit = _ => ()
    registry.register(fn)

    val err = intercept[Exception] {
      registry.unregister((_: Int) => ()) // a different function value
    }
    assert(err.getMessage.contains("not currently registered as `test` callback"))

    // The registered function is still there
    registry.unregister(fn)
    assert(registry.isEmpty)
  }

  it("errors from unsafeRethrowErrorCallback are rethrown synchronously") {
    val log = mutable.Buffer[String]()
    val registry = new CallbackRegistry[Throwable](name = "test")
    val err = new Exception("boom")
    registry.register(_ => log += "before")
    registry.register(CallbackRegistry.unsafeRethrowErrorCallback)
    registry.register(_ => log += "after")

    val thrown = intercept[Exception] {
      registry.send(err)
    }
    assert(thrown eq err)
    assert(log.toList == List("before")) // the callbacks after it didn't run
  }

  it("a callback that unregisters itself during send doesn't skip the next callback") {
    val log = mutable.Buffer[String]()
    val registry = new CallbackRegistry[Int](name = "test")
    lazy val once: Int => Unit = { n =>
      log += s"once-$n"
      registry.unregister(once)
    }
    val second: Int => Unit = n => log += s"second-$n"
    registry.register(once)
    registry.register(second)

    registry.send(1)
    assert(log.toList == List("once-1", "second-1"))
    log.clear()

    // --

    registry.send(2)
    assert(log.toList == List("second-2"))
  }

  it("a callback registered during send runs from the next send") {
    val log = mutable.Buffer[String]()
    val registry = new CallbackRegistry[Int](name = "test")
    val added: Int => Unit = n => log += s"added-$n"
    val adder: Int => Unit = { n =>
      log += s"adder-$n"
      if (n == 1) {
        registry.register(added)
      }
    }
    registry.register(adder)

    registry.send(1)
    assert(log.toList == List("adder-1"))
    log.clear()

    // --

    registry.send(2)
    assert(log.toList == List("adder-2", "added-2"))
  }
}
