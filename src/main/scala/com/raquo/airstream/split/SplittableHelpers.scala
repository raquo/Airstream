package com.raquo.airstream.split

import com.raquo.ew.JsArray

import scala.collection.mutable

private[split] object SplittableHelpers {

  /** Like `inputs.indexWhere(predicate)`, but faster for indexed sequences.
    *
    * The generic `indexWhere` of indexed sequences like Vector and ArrayBuffer goes through an iterator,
    * which in Scala.js was up to 50% slower than the default `map` implementation (benchmarked).
    * Linear sequences like List have an efficient `indexWhere` already.
    */
  def seqIndexWhere[A](
    inputs: collection.Seq[A],
    predicate: A => Boolean
  ): Int = {
    inputs match {
      case indexed: collection.IndexedSeq[A @unchecked] =>
        val len = indexed.length
        var index = -1
        var i = 0
        while (index == -1 && i < len) {
          if (predicate(indexed(i))) {
            index = i
          }
          i += 1
        }
        index
      case _ =>
        inputs.indexWhere(predicate)
    }
  }

  /** findUpdate for Scala sequences whose `updated` copies only what it needs to:
    * List (the items before the match) and Vector (one path in its tree).
    *
    * For List, this walks the items before the match twice (`indexWhere`, then `updated`).
    * We benchmarked one-pass alternatives: they were faster in Firefox, but not in Chrome,
    * where the fastest one was also unstable (2x slower on some page loads). This one was
    * consistent, and faster than the default `map` implementation except in Firefox when
    * the match is at the end of the list (up to 29% slower, for 10 to 1000 items).
    *
    * Do not use with collections that don't override `updated`: the generic implementation
    * copies via an iterator, which for ArrayBuffer was 2.4-3.9x slower than `clone` (benchmarked).
    * Do not use with LazyList either (its `updated` is lazy).
    */
  def seqFindUpdate[A, M[X] <: collection.Seq[X] with collection.SeqOps[X, M, M[X]]](
    inputs: M[A],
    predicate: A => Boolean,
    newItem: A
  ): M[A] = {
    val index = seqIndexWhere(inputs, predicate)
    if (index == -1) {
      inputs
    } else {
      inputs.updated(index, newItem)
    }
  }

  /** findUpdateByIndex for Scala sequences, see [[seqFindUpdate]] for which ones. */
  def seqFindUpdateByIndex[A, M[X] <: collection.Seq[X] with collection.SeqOps[X, M, M[X]]](
    inputs: M[A],
    index: Int,
    newItem: A
  ): M[A] = {
    // lengthCompare is O(index) for List, instead of O(length) for `length`
    if (index >= 0 && inputs.lengthCompare(index) > 0) {
      inputs.updated(index, newItem)
    } else {
      inputs
    }
  }

  /** Returns a copy of `inputs` with the item at `index` replaced, or `inputs` itself
    * if `index` is out of bounds. Works for JsVector and js.Array too (it never mutates `inputs`).
    */
  def jsArrayUpdated[A](
    inputs: JsArray[A],
    index: Int,
    newItem: A
  ): JsArray[A] = {
    if (index >= 0 && index < inputs.length) {
      val copy = inputs.slice()
      copy(index) = newItem
      copy
    } else {
      inputs
    }
  }

  /** Only for ArrayBuffer itself, not its subclasses: they may override `clone`
    * (e.g. to return `this`), and then we would mutate `inputs`.
    *
    * ArrayBuffer's `clone` gives an ArrayBuffer that can hold any value. Other Buffer-s
    * may not: e.g. UnrolledBuffer stores items in arrays typed by its ClassTag, and its
    * `clone` keeps them, so storing a different subtype of A into a clone of
    * `UnrolledBuffer[Dog]` viewed as `Buffer[Animal]` fails.
    *
    * Not using `updated`: Buffer-s don't override it, so it would copy via an iterator,
    * which was 2.4-3.9x slower than `clone` (benchmarked).
    */
  def arrayBufferUpdated[A](
    inputs: mutable.ArrayBuffer[A],
    index: Int,
    newItem: A
  ): mutable.ArrayBuffer[A] = {
    if (index >= 0 && index < inputs.length) {
      val copy = inputs.clone()
      copy.update(index, newItem)
      copy
    } else {
      inputs
    }
  }
}
