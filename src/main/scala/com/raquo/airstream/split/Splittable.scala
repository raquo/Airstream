package com.raquo.airstream.split

import com.raquo.airstream.util.Id
import com.raquo.ew.{ewArray, JsArray, JsVector}

import scala.collection.{immutable, mutable}
import scala.scalajs.js

/** The `split` operator needs an implicit instance of Splittable[M] in order to work on observables of M[_] */
trait Splittable[M[_]] { self =>

  def create[A](values: Seq[A]): M[A]

  /** Equivalent of list.map(project) */
  def map[A, B](inputs: M[A], project: A => B): M[B]

  /** Equivalent of list.foreach(f) */
  def foreach[A](inputs: M[A], f: A => Unit): Unit

  /** Find the FIRST item matching predicate, and return a collection with it updated.
    *
    * This default implementation rebuilds the whole collection with `map`.
    * The built-in Splittable-s for sequences override it with more efficient
    * implementations, see below and in [[SplittableHelpers]].
    */
  def findUpdate[A](inputs: M[A], predicate: A => Boolean, newItem: A): M[A] = {
    var found = false // keys must be unique, so we can stop evaluating `predicate` after the first match
    map[A, A](inputs, item => {
      if (!found && predicate(item)) {
        found = true
        newItem
      } else {
        item
      }
    })
  }

  /** Return a collection with the item at `index` replaced with `newItem`.
    * If `index` is out of bounds, the contents stay the same.
    *
    * This default implementation rebuilds the whole collection with `map`.
    * The built-in Splittable-s for sequences override it, see [[findUpdate]].
    */
  def findUpdateByIndex[A](inputs: M[A], index: Int, newItem: A): M[A] = {
    var ix = -1
    map(inputs, (input: A) => {
      ix += 1
      if (ix == index) {
        newItem
      } else {
        input
      }
    })
  }

  def zipWithIndex[A](inputs: M[A]): M[(A, Int)] = {
    var ix = -1
    map(inputs, (input: A) => {
      ix += 1
      (input, ix)
    })
  }

  def isEmpty[A](inputs: M[A]): Boolean

  def empty[A]: M[A] = create(Nil)

  lazy val toOptionSplittable: Splittable[({ type OptionM[V] = Option[M[V]] })#OptionM] =
    new Splittable[({ type OptionM[V] = Option[M[V]] })#OptionM] {
      override def create[A](values: Seq[A]): Option[M[A]] =
        Some(self.create(values))
      override def map[A, B](inputs: Option[M[A]], project: A => B): Option[M[B]] =
        inputs.map(self.map(_, project))
      override def foreach[A](inputs: Option[M[A]], f: A => Unit): Unit =
        inputs.foreach(self.foreach(_, f))
      override def isEmpty[A](inputs: Option[M[A]]): Boolean =
        inputs.forall(self.isEmpty)
    }
}

object Splittable
extends LowPrioritySplittableImplicits {

  implicit object ListSplittable extends Splittable[List] {
    override def create[A](values: Seq[A]): List[A] =
      values.toList
    override def map[A, B](inputs: List[A], project: A => B): List[B] =
      inputs.map(project)
    override def findUpdate[A](inputs: List[A], predicate: A => Boolean, newItem: A): List[A] =
      SplittableHelpers.seqFindUpdate(inputs, predicate, newItem)
    override def findUpdateByIndex[A](inputs: List[A], index: Int, newItem: A): List[A] =
      SplittableHelpers.seqFindUpdateByIndex(inputs, index, newItem)
    override def foreach[A](inputs: List[A], f: A => Unit): Unit =
      inputs.foreach(f)
    override def isEmpty[A](inputs: List[A]): Boolean =
      inputs.isEmpty
  }

  implicit object VectorSplittable extends Splittable[Vector] {
    override def create[A](values: Seq[A]): Vector[A] =
      values.toVector
    override def map[A, B](inputs: Vector[A], project: A => B): Vector[B] =
      inputs.map(project)
    override def findUpdate[A](inputs: Vector[A], predicate: A => Boolean, newItem: A): Vector[A] =
      SplittableHelpers.seqFindUpdate(inputs, predicate, newItem)
    override def findUpdateByIndex[A](inputs: Vector[A], index: Int, newItem: A): Vector[A] =
      SplittableHelpers.seqFindUpdateByIndex(inputs, index, newItem)
    override def foreach[A](inputs: Vector[A], f: A => Unit): Unit =
      inputs.foreach(f)
    override def isEmpty[A](inputs: Vector[A]): Boolean =
      inputs.isEmpty
  }

  implicit object SetSplittable extends Splittable[Set] {
    override def create[A](values: Seq[A]): Set[A] =
      values.toSet
    override def map[A, B](inputs: Set[A], project: A => B): Set[B] =
      inputs.map(project)
    override def foreach[A](inputs: Set[A], f: A => Unit): Unit =
      inputs.foreach(f)
    override def isEmpty[A](inputs: Set[A]): Boolean =
      inputs.isEmpty
  }

  implicit object BufferSplittable extends Splittable[mutable.Buffer] {
    override def create[A](values: Seq[A]): mutable.Buffer[A] =
      mutable.Buffer(values: _*)
    override def map[A, B](inputs: mutable.Buffer[A], project: A => B): mutable.Buffer[B] =
      inputs.map(project)
    // We only specialize ArrayBuffer itself, not its subclasses, see SplittableHelpers.arrayBufferUpdated.
    override def findUpdate[A](inputs: mutable.Buffer[A], predicate: A => Boolean, newItem: A): mutable.Buffer[A] =
      inputs match {
        case arrayBuffer: mutable.ArrayBuffer[A] if arrayBuffer.getClass eq classOf[mutable.ArrayBuffer[?]] =>
          SplittableHelpers.arrayBufferUpdated(
            inputs = arrayBuffer,
            index = SplittableHelpers.seqIndexWhere(arrayBuffer, predicate),
            newItem = newItem
          )
        case _ =>
          // No specialized implementation. Use default implementation
          super.findUpdate(inputs, predicate, newItem)
      }
    override def findUpdateByIndex[A](inputs: mutable.Buffer[A], index: Int, newItem: A): mutable.Buffer[A] =
      inputs match {
        case arrayBuffer: mutable.ArrayBuffer[A] if arrayBuffer.getClass eq classOf[mutable.ArrayBuffer[?]] =>
          SplittableHelpers.arrayBufferUpdated(arrayBuffer, index, newItem)
        case _ =>
          // No specialized implementation. Use default implementation
          super.findUpdateByIndex(inputs, index, newItem)
      }
    override def foreach[A](inputs: mutable.Buffer[A], f: A => Unit): Unit =
      inputs.foreach(f)
    override def isEmpty[A](inputs: mutable.Buffer[A]): Boolean =
      inputs.isEmpty
  }

  implicit object JsArraySplittable extends Splittable[JsArray] {
    override def create[A](values: Seq[A]): JsArray[A] =
      js.Array(values: _*).ew
    override def map[A, B](inputs: JsArray[A], project: A => B): JsArray[B] =
      inputs.map(project)
    override def findUpdate[A](inputs: JsArray[A], predicate: A => Boolean, newItem: A): JsArray[A] =
      SplittableHelpers.jsArrayUpdated(
        inputs = inputs,
        index = inputs.asScalaJs.indexWhere(predicate),
        newItem = newItem
      )
    override def findUpdateByIndex[A](inputs: JsArray[A], index: Int, newItem: A): JsArray[A] =
      SplittableHelpers.jsArrayUpdated(inputs, index, newItem)
    override def foreach[A](inputs: JsArray[A], f: A => Unit): Unit =
      inputs.forEach(f)
    override def isEmpty[A](inputs: JsArray[A]): Boolean =
      inputs.length == 0
  }

  implicit object JsVectorSplittable extends Splittable[JsVector] {
    override def create[A](values: Seq[A]): JsVector[A] =
      js.Array(values: _*).ew.unsafeAsJsVector // #Safe because we don't mutate the vector here
    override def map[A, B](inputs: JsVector[A], project: A => B): JsVector[B] =
      inputs.map(project)
    // #Safe: indexWhere and SplittableHelpers.jsArrayUpdated don't mutate the vector, see their docs.
    override def findUpdate[A](inputs: JsVector[A], predicate: A => Boolean, newItem: A): JsVector[A] =
      SplittableHelpers.jsArrayUpdated(
        inputs = inputs.unsafeAsJsArray,
        index = inputs.unsafeAsScalaJs.indexWhere(predicate),
        newItem = newItem
      ).unsafeAsJsVector
    override def findUpdateByIndex[A](inputs: JsVector[A], index: Int, newItem: A): JsVector[A] =
      SplittableHelpers.jsArrayUpdated(inputs.unsafeAsJsArray, index, newItem).unsafeAsJsVector
    override def foreach[A](inputs: JsVector[A], f: A => Unit): Unit =
      inputs.forEach(f)
    override def isEmpty[A](inputs: JsVector[A]): Boolean =
      inputs.length == 0
  }

  implicit object ScalaJsArraySplittable extends Splittable[js.Array] {
    override def create[A](values: Seq[A]): js.Array[A] =
      js.Array(values: _*)
    override def map[A, B](inputs: js.Array[A], project: A => B): js.Array[B] =
      inputs.map(project)
    override def findUpdate[A](inputs: js.Array[A], predicate: A => Boolean, newItem: A): js.Array[A] =
      SplittableHelpers.jsArrayUpdated(
        inputs = inputs.ew,
        index = inputs.indexWhere(predicate),
        newItem = newItem
      ).asScalaJs
    override def findUpdateByIndex[A](inputs: js.Array[A], index: Int, newItem: A): js.Array[A] =
      SplittableHelpers.jsArrayUpdated(inputs.ew, index, newItem).asScalaJs
    override def foreach[A](inputs: js.Array[A], f: A => Unit): Unit =
      inputs.foreach(f)
    override def isEmpty[A](inputs: js.Array[A]): Boolean =
      inputs.isEmpty
  }

  /** Used for splitOption. Not `implicit`, to avoid accidental use with splitSeq.
    * It's unsafe because `create` is impossible to implement fully.
    * We can still use it carefully in cases when we know that this method
    * will not be called, for example, splitting observables of Option[A] with splitOption.
    */
  object UnsafeOptionSplittable extends Splittable[Option] {
    override def create[A](values: Seq[A]): Option[A] =
      throw new Exception("Accessing UnsafeOptionSplittable.create is not allowed!")
    override def map[A, B](inputs: Option[A], project: A => B): Option[B] =
      inputs.map(project)
    override def foreach[A](inputs: Option[A], f: A => Unit): Unit =
      inputs.foreach(f)
    override def isEmpty[A](inputs: Option[A]): Boolean =
      inputs.isEmpty
  }

  /** Used for splitOne. Not `implicit`, to avoid accidental use with splitSeq.
    * It's unsafe because `create` and `empty` are impossible to implement.
    * We can still use it carefully in cases when we know that these methods
    * will not be called, for example, splitting signals of A with splitOne.
    * But not in streams.
    */
  object UnsafeIdSplittable extends Splittable[Id] {
    override def create[A](values: Seq[A]): Id[A] =
      throw new Exception("Accessing UnsafeIdSplittable.create is not allowed!")
    override def map[A, B](inputs: Id[A], project: A => B): Id[B] =
      project(inputs)
    override def foreach[A](inputs: Id[A], f: A => Unit): Unit =
      f(inputs)
    override def isEmpty[A](inputs: Id[A]): Boolean =
      false
    override def empty[A]: Id[A] =
      throw new Exception("Accessing UnsafeIdSplittable.empty is not allowed!")
  }
}

/** If changing the order, check it first on all Scala versions (and be disappointed).
  * Some of the errors caused by implicit ambiguity are not very deterministic in Scala 3. Be conservative.
  */
trait LowPrioritySplittableImplicits extends LowestPrioritySplittableImplicits {

  implicit object ImmutableSeqSplittable extends Splittable[immutable.Seq] {
    override def create[A](values: Seq[A]): Seq[A] =
      values
    override def map[A, B](inputs: immutable.Seq[A], project: A => B): immutable.Seq[B] =
      inputs match {
        case lazyList: LazyList[A @unchecked] =>
          lazyList.toList.map(project)
        case _ =>
          inputs.map(project)
      }
    override def findUpdate[A](inputs: immutable.Seq[A], predicate: A => Boolean, newItem: A): immutable.Seq[A] =
      inputs match {
        case list: List[A] =>
          Splittable.ListSplittable.findUpdate(list, predicate, newItem)
        case vector: Vector[A] =>
          Splittable.VectorSplittable.findUpdate(vector, predicate, newItem)
        case _ =>
          // No specialized splittable. Use default implementation
          super.findUpdate(inputs, predicate, newItem)
      }
    override def findUpdateByIndex[A](inputs: immutable.Seq[A], index: Int, newItem: A): immutable.Seq[A] =
      inputs match {
        case list: List[A] =>
          Splittable.ListSplittable.findUpdateByIndex(list, index, newItem)
        case vector: Vector[A] =>
          Splittable.VectorSplittable.findUpdateByIndex(vector, index, newItem)
        case _ =>
          // No specialized splittable. Use default implementation
          super.findUpdateByIndex(inputs, index, newItem)
      }
    override def foreach[A](inputs: Seq[A], f: A => Unit): Unit =
      inputs.foreach(f)
    override def isEmpty[A](inputs: Seq[A]): Boolean =
      inputs.isEmpty
    override def empty[A]: immutable.Seq[A] =
      Nil
  }
}

trait LowestPrioritySplittableImplicits {

  implicit object SeqSplittable extends Splittable[collection.Seq] {
    override def create[A](values: Seq[A]): collection.Seq[A] =
      values
    override def map[A, B](inputs: collection.Seq[A], project: A => B): collection.Seq[B] =
      inputs match {
        case lazyList: LazyList[A @unchecked] =>
          lazyList.toList.map(project)
        case _ =>
          inputs.map(project)
      }
    override def findUpdate[A](inputs: collection.Seq[A], predicate: A => Boolean, newItem: A): collection.Seq[A] =
      inputs match {
        case list: List[A] =>
          Splittable.ListSplittable.findUpdate(list, predicate, newItem)
        case vector: Vector[A] =>
          Splittable.VectorSplittable.findUpdate(vector, predicate, newItem)
        case buffer: mutable.Buffer[A @unchecked] =>
          Splittable.BufferSplittable.findUpdate(buffer, predicate, newItem)
        case _ =>
          // No specialized splittable. Use default implementation
          super.findUpdate(inputs, predicate, newItem)
      }
    override def findUpdateByIndex[A](inputs: collection.Seq[A], index: Int, newItem: A): collection.Seq[A] =
      inputs match {
        case list: List[A] =>
          Splittable.ListSplittable.findUpdateByIndex(list, index, newItem)
        case vector: Vector[A] =>
          Splittable.VectorSplittable.findUpdateByIndex(vector, index, newItem)
        case buffer: mutable.Buffer[A @unchecked] =>
          Splittable.BufferSplittable.findUpdateByIndex(buffer, index, newItem)
        case _ =>
          // No specialized splittable. Use default implementation
          super.findUpdateByIndex(inputs, index, newItem)
      }
    override def foreach[A](inputs: collection.Seq[A], f: A => Unit): Unit =
      inputs.foreach(f)
    override def isEmpty[A](inputs: collection.Seq[A]): Boolean =
      inputs.isEmpty
    override def empty[A]: collection.Seq[A] =
      Nil
  }
}
