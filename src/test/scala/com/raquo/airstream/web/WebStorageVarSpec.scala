package com.raquo.airstream.web

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.core.AirstreamError
import com.raquo.airstream.fixtures.{Effect, Log}
import com.raquo.airstream.ownership.ManualOwner
import org.scalajs.dom
import org.scalatest.BeforeAndAfter

import scala.collection.mutable
import scala.util.{Failure, Success, Try}

class WebStorageVarSpec extends UnitSpec with BeforeAndAfter {

  // #TODO[Test] can we test with disabled local storage, or across several frames?
  // #TODO[Test] verify effects too, to make sure there are no duplicates
  private val effects = mutable.Buffer[Effect[?]]()

  private val errorEffects = mutable.Buffer[Effect[Throwable]]()

  private val err1 = new Exception("err1")
  private val err2 = new Exception("err2")

  private val errorCallback = (err: Throwable) => {
    errorEffects += Effect("unhandled", err)
    ()
  }

  before {
    AirstreamError.registerUnhandledErrorCallback(errorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
  }

  after {
    AirstreamError.registerUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(errorCallback)
    errorEffects.clear()
    dom.window.localStorage.clear()
    dom.window.sessionStorage.clear()
  }

  case class Foo(id: Int)

  it("localStorage basics") {

    assertEquals(WebStorageVar.isLocalStorageAvailable(), true)

    val fooVar = WebStorageVar
      .localStorage(key = "foo", syncOwner = None)
      .withCodec[Foo](
        encode = _.id.toString,
        decode = str => Try(Foo(str.toInt)),
        default = Success(Foo(-1))
      )

    assertEquals(dom.window.localStorage.getItem("foo"), "-1")
    assertEquals(fooVar.tryNow(), Success(Foo(-1)))

    // --

    fooVar.update(_.copy(id = 2))

    assertEquals(dom.window.localStorage.getItem("foo"), "2")
    assertEquals(fooVar.tryNow(), Success(Foo(2)))

    // --

    fooVar.set(Foo(id = 3))

    assertEquals(dom.window.localStorage.getItem("foo"), "3")
    assertEquals(fooVar.tryNow(), Success(Foo(3)))

    assertEquals(errorEffects.toList, Nil)

    // --

    fooVar.setTry(Failure(err1))

    assertEquals(dom.window.localStorage.getItem("foo"), "3")
    assertEquals(fooVar.tryNow(), Failure(err1))

    assertEquals(errorEffects.toList,
      List(
        Effect("unhandled", err1)
      ))
    errorEffects.clear()

    // --

    fooVar.pullOnce()

    assertEquals(dom.window.localStorage.getItem("foo"), "3")
    assertEquals(fooVar.tryNow(), Success(Foo(3)))

  }

  it("sessionStorage basics") {

    assertEquals(WebStorageVar.isSessionStorageAvailable(), true)

    val fooVar = WebStorageVar
      .sessionStorage(key = "foo", syncOwner = None)
      .withCodec[Foo](
        encode = _.id.toString,
        decode = str => Try(Foo(str.toInt)),
        default = Success(Foo(-1))
      )

    assertEquals(dom.window.sessionStorage.getItem("foo"), "-1")
    assertEquals(fooVar.tryNow(), Success(Foo(-1)))

    // --

    fooVar.update(_.copy(id = 2))

    assertEquals(dom.window.sessionStorage.getItem("foo"), "2")
    assertEquals(fooVar.tryNow(), Success(Foo(2)))

    // --

    fooVar.set(Foo(id = 3))

    assertEquals(dom.window.sessionStorage.getItem("foo"), "3")
    assertEquals(fooVar.tryNow(), Success(Foo(3)))

    assertEquals(errorEffects.toList, Nil)

    // --

    fooVar.setTry(Failure(err1))

    assertEquals(dom.window.sessionStorage.getItem("foo"), "3")
    assertEquals(fooVar.tryNow(), Failure(err1))

    assertEquals(errorEffects.toList,
      List(
        Effect("unhandled", err1)
      ))
    errorEffects.clear()

    // --

    fooVar.pullOnce()

    assertEquals(dom.window.sessionStorage.getItem("foo"), "3")
    assertEquals(fooVar.tryNow(), Success(Foo(3)))

  }

  it("localStorage sync ignores stale storage events") {

    val owner = new ManualOwner
    val testOwner = new ManualOwner

    val fooVar = WebStorageVar
      .localStorage(key = "foo", syncOwner = Some(owner))
      .withCodec[Foo](
        encode = _.id.toString,
        decode = str => Try(Foo(str.toInt)),
        default = Success(Foo(-1))
      )

    // Simulates a storage event from another tab that wrote `rawValue` to storage.
    def externalEvent(rawValue: String): Unit = {
      dom.window.dispatchEvent(new dom.StorageEvent("storage", new dom.StorageEventInit {
        key = "foo"
        newValue = rawValue
        storageArea = dom.window.localStorage
      }))
    }

    fooVar.signal.foreach(effects += Effect("signal", _))(testOwner)

    assertEquals(fooVar.tryNow(), Success(Foo(-1)))
    assertEquals(effects.toList, List(Effect("signal", Foo(-1))))
    effects.clear()

    // --

    // Another tab wrote 1 and then 2, but this tab hasn't processed those events yet
    // (setItem does not fire storage events in the same tab).
    dom.window.localStorage.setItem("foo", "1")
    dom.window.localStorage.setItem("foo", "2")

    // Stale event: storage has already moved on to 2, so the var must not apply 1
    // (if it did, it would write 1 back to storage, reverting the other tab's edit).
    externalEvent("1")

    assertEquals(dom.window.localStorage.getItem("foo"), "2")
    assertEquals(fooVar.tryNow(), Success(Foo(2)))
    assertEquals(effects.toList, List(Effect("signal", Foo(2))))
    effects.clear()

    // --

    // Already up to date, so the var does not emit again
    externalEvent("2")

    assertEquals(dom.window.localStorage.getItem("foo"), "2")
    assertEquals(fooVar.tryNow(), Success(Foo(2)))
    assertEquals(effects.toList, Nil)

    // --

    owner.killSubscriptions()

    dom.window.localStorage.setItem("foo", "3")
    externalEvent("3")

    assertEquals(fooVar.tryNow(), Success(Foo(2)))
    assertEquals(effects.toList, Nil)

    assertEquals(errorEffects.toList, Nil)

    testOwner.killSubscriptions()
    effects.clear()
  }

  it("syncDistinctByFn is called with (prev, next), only if distinctOnly = true") {

    val log = new Log

    // Only accept increases
    val numVar = WebStorageVar
      .localStorage(key = "num", syncOwner = None)
      .withCodec[Int](
        encode = _.toString,
        decode = str => Try(str.toInt),
        default = Success(5),
        syncDistinctByFn = (prev, next) => {
          log += s"isSame($prev, $next)"
          next <= prev
        }
      )

    assertEquals(numVar.now(), 5)
    assertEquals(log.flush(), "-")

    numVar.setFromStoredValue(Some("3"), distinctOnly = true)
    assertEquals(log.flush(), "isSame(5, 3)")
    assertEquals(numVar.now(), 5)

    numVar.setFromStoredValue(Some("6"), distinctOnly = true)
    assertEquals(log.flush(), "isSame(5, 6)")
    assertEquals(numVar.now(), 6)

    // No stored value, so the default value is used
    numVar.setFromStoredValue(None, distinctOnly = true)
    assertEquals(log.flush(), "isSame(6, 5)")
    assertEquals(numVar.now(), 6)

    numVar.setFromStoredValue(Some("3"), distinctOnly = false)
    assertEquals(log.flush(), "-")
    assertEquals(numVar.now(), 3)

    assertEquals(errorEffects.toList, Nil)
  }
}
