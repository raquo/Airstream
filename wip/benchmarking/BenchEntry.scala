package com.raquo.airstream

import com.raquo.airstream.split.Splittable
import com.raquo.ew.{JsArray, JsVector}
import org.scalajs.dom

import scala.collection.mutable
import scala.scalajs.js
import scala.scalajs.js.annotation.JSExportTopLevel

/** Benchmark entry point. Not part of Airstream: `build.sh` copies this file into
  * `src/main/scala/com/raquo/airstream/TmpBench.scala` for one `fullLinkJS` build, then
  * deletes it. The exports below are what `web/bench.html` calls.
  */
object TmpBench {

  def main(args: Array[String]): Unit = ()

  /** Results go here, so that the optimizer can't remove the work. Read by the page at the end. */
  var sink: Any = null

  case class Foo(id: Int, version: Int)

  private def now(): Double = dom.window.performance.now()

  /** Same as `s`, but with the default (map-based) findUpdate / findUpdateByIndex from the
    * Splittable trait. That's the implementation that all collections used before this change.
    */
  private def withDefaultImpls[M[_]](s: Splittable[M]): Splittable[M] = new Splittable[M] {

    override def create[A](values: Seq[A]): M[A] = s.create(values)

    override def map[A, B](inputs: M[A], project: A => B): M[B] = s.map(inputs, project)

    override def foreach[A](inputs: M[A], f: A => Unit): Unit = s.foreach(inputs, f)

    override def isEmpty[A](inputs: M[A]): Boolean = s.isEmpty(inputs)
  }

  /** An alternative for comparison: plain `indexWhere` + generic `updated` for mutable.Buffer,
    * instead of the `clone` + `update` that BufferSplittable uses.
    */
  private object BufferViaUpdated extends Splittable[mutable.Buffer] {

    private val s = Splittable.BufferSplittable

    override def create[A](values: Seq[A]): mutable.Buffer[A] = s.create(values)

    override def map[A, B](inputs: mutable.Buffer[A], project: A => B): mutable.Buffer[B] = s.map(inputs, project)

    override def foreach[A](inputs: mutable.Buffer[A], f: A => Unit): Unit = s.foreach(inputs, f)

    override def isEmpty[A](inputs: mutable.Buffer[A]): Boolean = s.isEmpty(inputs)

    override def findUpdate[A](inputs: mutable.Buffer[A], predicate: A => Boolean, newItem: A): mutable.Buffer[A] = {
      val index = inputs.indexWhere(predicate)
      if (index == -1) {
        inputs
      } else {
        inputs.updated(index, newItem)
      }
    }

    override def findUpdateByIndex[A](inputs: mutable.Buffer[A], index: Int, newItem: A): mutable.Buffer[A] = {
      if (index >= 0 && index < inputs.length) {
        inputs.updated(index, newItem)
      } else {
        inputs
      }
    }
  }

  private def variant[M[_]](s: Splittable[M], name: String): Splittable[M] = name match {
    case "old" => withDefaultImpls(s)
    case "new" => s
    case other => throw new Exception(s"Unknown variant: $other")
  }

  /** Makes a function that runs `units` updates on its own copy of the data and returns ms.
    * Each update's input is the previous update's output, like consecutive updates of a Var.
    */
  private def runner[M[_]](
    s: Splittable[M],
    init: M[Foo],
    op: String,
    index: Int
  ): js.Function1[Int, Double] = {
    val targetId = index // ids are 0 until size, so this is out of range for pos "none"
    val predicate: Foo => Boolean = _.id == targetId
    // Alternate between two new items, so that each update actually changes the collection.
    val itemA = Foo(targetId, 1)
    val itemB = Foo(targetId, 2)
    var current = init
    var j = 0
    if (op == "find") {
      (units: Int) => {
        val start = now()
        var k = 0
        while (k < units) {
          current = s.findUpdate[Foo](current, predicate, if (j % 2 == 0) itemA else itemB)
          j += 1
          k += 1
        }
        val ms = now() - start
        sink = current
        ms
      }
    } else {
      (units: Int) => {
        val start = now()
        var k = 0
        while (k < units) {
          current = s.findUpdateByIndex[Foo](current, index, if (j % 2 == 0) itemA else itemB)
          j += 1
          k += 1
        }
        val ms = now() - start
        sink = current
        ms
      }
    }
  }

  /** Sets up one scenario: two variants, each with its own copy of the data.
    *
    * @param coll     "Vector" | "List" | "ArrayBuffer" (as mutable.Buffer)
    *                 | "SeqArrayBuffer" (ArrayBuffer as collection.Seq) | "JsArray"
    * @param size     number of items
    * @param op       "find" (findUpdate) | "index" (findUpdateByIndex)
    * @param pos      "first" | "mid" | "last" | "none" (no match / out of bounds)
    * @param variantA "old" | "new" | "updated" (ArrayBuffer only)
    * @param variantB same as variantA
    * @return `{ run(variantIndex, units): ms }` where variantIndex is 0 for A, 1 for B
    */
  @JSExportTopLevel("benchStart")
  def benchStart(coll: String, size: Int, op: String, pos: String, variantA: String, variantB: String): js.Dynamic = {
    val index = pos match {
      case "first" => 0
      case "mid" => size / 2
      case "last" => size - 1
      case "none" => size
      case other => throw new Exception(s"Unknown pos: $other")
    }
    val foos = (0 until size).map(i => Foo(i, 0))

    def make(variantName: String): js.Function1[Int, Double] = coll match {
      case "Vector" =>
        runner(variant(Splittable.VectorSplittable, variantName), foos.toVector, op, index)
      case "List" =>
        runner(variant(Splittable.ListSplittable, variantName), foos.toList, op, index)
      case "ArrayBuffer" =>
        val s = if (variantName == "updated") BufferViaUpdated else variant(Splittable.BufferSplittable, variantName)
        runner[mutable.Buffer](s, mutable.ArrayBuffer(foos: _*), op, index)
      case "SeqArrayBuffer" =>
        runner[collection.Seq](variant(Splittable.SeqSplittable, variantName), mutable.ArrayBuffer(foos: _*), op, index)
      case "JsArray" =>
        runner(variant(Splittable.JsArraySplittable, variantName), JsArray(foos: _*), op, index)
      case "JsVector" =>
        runner(variant(Splittable.JsVectorSplittable, variantName), JsVector(foos: _*), op, index)
      case other => throw new Exception(s"Unknown coll: $other")
    }

    val runA = make(variantA)
    val runB = make(variantB)
    val run: js.Function2[Int, Int, Double] = (variantIndex: Int, units: Int) => {
      if (variantIndex == 0) {
        runA(units)
      } else {
        runB(units)
      }
    }
    js.Dynamic.literal(run = run)
  }

  @JSExportTopLevel("benchSinkType")
  def benchSinkType(): String = if (sink == null) "null" else sink.getClass.getName
}
