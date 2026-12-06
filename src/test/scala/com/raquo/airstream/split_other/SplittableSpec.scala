package com.raquo.airstream.split_other

import com.raquo.airstream.UnitSpec
import com.raquo.airstream.fixtures.TestableOwner
import com.raquo.airstream.split.Splittable
import com.raquo.airstream.state.Var
import com.raquo.ew.{JsArray, JsVector}

import scala.collection.{immutable, mutable}
import scala.scalajs.js

/** Checks the specialized findUpdate / findUpdateByIndex implementations
  * against the default (map-based) implementation in the Splittable trait.
  */
class SplittableSpec extends UnitSpec {

  case class Foo(id: String, version: Int)

  class Animal(val id: String)

  class Dog(id: String) extends Animal(id)

  class Cat(id: String) extends Animal(id)

  /** A contrived ArrayBuffer subclass whose `clone` does not copy. */
  class SelfCloningArrayBuffer[A] extends mutable.ArrayBuffer[A] {
    override def clone(): mutable.ArrayBuffer[A] = this
  }

  private def selfCloningArrayBuffer[A](items: Seq[A]): SelfCloningArrayBuffer[A] = {
    val buffer = new SelfCloningArrayBuffer[A]
    buffer ++= items
    buffer
  }

  private val items = List(Foo("a", 1), Foo("b", 1), Foo("b", 2), Foo("c", 1))

  private val newItem = Foo("new", 99)

  /** Same as `s`, but uses the default findUpdate / findUpdateByIndex implementations. */
  private def withDefaultImpls[M[_]](s: Splittable[M]): Splittable[M] = new Splittable[M] {

    override def create[A](values: Seq[A]): M[A] = s.create(values)

    override def map[A, B](inputs: M[A], project: A => B): M[B] = s.map(inputs, project)

    override def foreach[A](inputs: M[A], f: A => Unit): Unit = s.foreach(inputs, f)

    override def isEmpty[A](inputs: M[A]): Boolean = s.isEmpty(inputs)
  }

  trait Case {

    type M[X] <: AnyRef

    val name: String

    /** false if this collection type uses the default (map-based) implementation */
    val specialized: Boolean

    val splittable: Splittable[M]

    def make(items: Seq[Foo]): M[Foo]

    def toList(inputs: M[Foo]): List[Foo] = {
      val buf = mutable.Buffer[Foo]()
      splittable.foreach(inputs, (foo: Foo) => buf += foo)
      buf.toList
    }
  }

  private def mkCase[M0[X] <: AnyRef](
    caseName: String,
    s: Splittable[M0],
    mk: Seq[Foo] => M0[Foo],
    isSpecialized: Boolean = true
  ): Case = new Case {
    type M[X] = M0[X]
    val name: String = caseName
    val specialized: Boolean = isSpecialized
    val splittable: Splittable[M] = s
    def make(items: Seq[Foo]): M[Foo] = mk(items)
  }

  private val cases: List[Case] = List(
    mkCase[List]("List", Splittable.ListSplittable, _.toList),
    mkCase[Vector]("Vector", Splittable.VectorSplittable, _.toVector),
    mkCase[mutable.Buffer]("Buffer (ArrayBuffer)", Splittable.BufferSplittable, xs => mutable.ArrayBuffer(xs: _*)),
    mkCase[mutable.Buffer]("Buffer (ArrayBuffer subclass)", Splittable.BufferSplittable, xs => selfCloningArrayBuffer(xs), isSpecialized = false),
    mkCase[mutable.Buffer]("Buffer (ListBuffer)", Splittable.BufferSplittable, xs => mutable.ListBuffer(xs: _*), isSpecialized = false),
    mkCase[mutable.Buffer]("Buffer (UnrolledBuffer)", Splittable.BufferSplittable, xs => mutable.UnrolledBuffer(xs: _*), isSpecialized = false),
    mkCase[mutable.Buffer]("Buffer (ArrayDeque)", Splittable.BufferSplittable, xs => mutable.ArrayDeque(xs: _*), isSpecialized = false),
    mkCase[JsArray]("JsArray", Splittable.JsArraySplittable, xs => JsArray(xs: _*)),
    mkCase[JsVector]("JsVector", Splittable.JsVectorSplittable, xs => JsVector(xs: _*)),
    mkCase[js.Array]("js.Array", Splittable.ScalaJsArraySplittable, xs => js.Array(xs: _*)),
    mkCase[immutable.Seq]("immutable.Seq (List)", Splittable.ImmutableSeqSplittable, _.toList),
    mkCase[immutable.Seq]("immutable.Seq (Vector)", Splittable.ImmutableSeqSplittable, _.toVector),
    mkCase[immutable.Seq]("immutable.Seq (ArraySeq)", Splittable.ImmutableSeqSplittable, xs => immutable.ArraySeq(xs: _*), isSpecialized = false),
    mkCase[immutable.Seq]("immutable.Seq (LazyList)", Splittable.ImmutableSeqSplittable, xs => LazyList.from(xs), isSpecialized = false),
    mkCase[immutable.Seq]("immutable.Seq (Queue)", Splittable.ImmutableSeqSplittable, xs => immutable.Queue(xs: _*), isSpecialized = false),
    mkCase[collection.Seq]("collection.Seq (List)", Splittable.SeqSplittable, _.toList),
    mkCase[collection.Seq]("collection.Seq (ArrayBuffer)", Splittable.SeqSplittable, xs => mutable.ArrayBuffer(xs: _*)),
    mkCase[collection.Seq]("collection.Seq (ArrayBuffer subclass)", Splittable.SeqSplittable, xs => selfCloningArrayBuffer(xs), isSpecialized = false),
    mkCase[collection.Seq]("collection.Seq (ListBuffer)", Splittable.SeqSplittable, xs => mutable.ListBuffer(xs: _*), isSpecialized = false),
    mkCase[collection.Seq]("collection.Seq (UnrolledBuffer)", Splittable.SeqSplittable, xs => mutable.UnrolledBuffer(xs: _*), isSpecialized = false),
    mkCase[collection.Seq]("collection.Seq (Vector)", Splittable.SeqSplittable, _.toVector),
    mkCase[collection.Seq]("collection.Seq (ArraySeq)", Splittable.SeqSplittable, xs => immutable.ArraySeq(xs: _*), isSpecialized = false),
    mkCase[collection.Seq]("collection.Seq (LazyList)", Splittable.SeqSplittable, xs => LazyList.from(xs), isSpecialized = false),
    mkCase[collection.Seq]("collection.Seq (mutable.ArraySeq)", Splittable.SeqSplittable, xs => mutable.ArraySeq(xs: _*), isSpecialized = false)
  )

  cases.foreach { c =>

    val default = withDefaultImpls(c.splittable)

    it(s"${c.name} findUpdate: same results as default impl, input not mutated") {
      List("a", "b", "c", "x").foreach { id =>
        val inputs = c.make(items)
        val result = c.splittable.findUpdate[Foo](inputs, _.id == id, newItem)
        c.toList(inputs) shouldBe items
        c.toList(result) shouldBe c.toList(default.findUpdate[Foo](c.make(items), _.id == id, newItem))
      }
      // Sanity check that we tested the first match only
      c.toList(c.splittable.findUpdate[Foo](c.make(items), _.id == "b", newItem)) shouldBe
        List(Foo("a", 1), newItem, Foo("b", 2), Foo("c", 1))
      c.toList(c.splittable.findUpdate[Foo](c.make(Nil), _ => true, newItem)) shouldBe Nil
    }

    it(s"${c.name}: null items in the input") {
      val withNull = List(Foo("a", 1), null, Foo("c", 1))
      val predicate = (foo: Foo) => foo != null && foo.id == "c"
      c.toList(c.splittable.findUpdate[Foo](c.make(withNull), predicate, newItem)) shouldBe
        c.toList(default.findUpdate[Foo](c.make(withNull), predicate, newItem))
      c.toList(c.splittable.findUpdate[Foo](c.make(withNull), _ == null, newItem)) shouldBe
        List(Foo("a", 1), newItem, Foo("c", 1))
      c.toList(c.splittable.findUpdateByIndex(c.make(withNull), 1, newItem)) shouldBe
        List(Foo("a", 1), newItem, Foo("c", 1))
    }

    it(s"${c.name} findUpdateByIndex: same results as default impl, input not mutated") {
      (-1 to items.length).foreach { index =>
        val inputs = c.make(items)
        val result = c.splittable.findUpdateByIndex(inputs, index, newItem)
        c.toList(inputs) shouldBe items
        c.toList(result) shouldBe c.toList(default.findUpdateByIndex(c.make(items), index, newItem))
      }
      c.toList(c.splittable.findUpdateByIndex(c.make(Nil), 0, newItem)) shouldBe Nil
    }

    if (c.specialized) {
      it(s"${c.name}: no match / out of bounds index returns the same instance") {
        val inputs = c.make(items)
        assert(c.splittable.findUpdate[Foo](inputs, _.id == "x", newItem) eq inputs)
        assert(c.splittable.findUpdateByIndex(inputs, -1, newItem) eq inputs)
        assert(c.splittable.findUpdateByIndex(inputs, items.length, newItem) eq inputs)
      }
    }

    it(s"${c.name} findUpdate: stops evaluating predicate after first match") {
      var calls = 0
      c.splittable.findUpdate[Foo](c.make(items), foo => { calls += 1; foo.id == "b" }, newItem)
      calls shouldBe 2
    }
  }

  // Collections viewed as a supertype of their items (Seq is covariant), updated with a different
  // subtype. Some collections store items in typed arrays, which would reject such items.
  it("collections of a subtype, updated with another subtype") {
    val dogs = List(new Dog("a"), new Dog("b"))
    val cat = new Cat("b")
    val expectedFind = List(dogs(0), cat)
    val expectedIndex = List(cat, dogs(1))

    val immutableSeqs: List[immutable.Seq[Animal]] = List(
      dogs,
      dogs.toVector,
      immutable.ArraySeq(dogs: _*) // backed by Dog[]
    )
    immutableSeqs.foreach { animals =>
      withClue(animals.getClass.getName) {
        val s = Splittable.ImmutableSeqSplittable
        s.findUpdate[Animal](animals, _.id == "b", cat).toList shouldBe expectedFind
        s.findUpdateByIndex[Animal](animals, 0, cat).toList shouldBe expectedIndex
        animals.toList shouldBe dogs
      }
    }

    val seqs: List[collection.Seq[Animal]] = immutableSeqs ++ List(
      mutable.ArrayBuffer(dogs: _*),
      selfCloningArrayBuffer(dogs),
      mutable.ListBuffer(dogs: _*),
      mutable.UnrolledBuffer(dogs: _*), // backed by Dog[] arrays
      mutable.ArrayDeque(dogs: _*)
    )
    seqs.foreach { animals =>
      withClue(animals.getClass.getName) {
        val s = Splittable.SeqSplittable
        s.findUpdate[Animal](animals, _.id == "b", cat).toList shouldBe expectedFind
        s.findUpdateByIndex[Animal](animals, 0, cat).toList shouldBe expectedIndex
        animals.toList shouldBe dogs
      }
    }

    // Typed arrays of built-in types: String[] holding an Int
    val strings: collection.Seq[Any] = immutable.ArraySeq("a", "b")
    Splittable.SeqSplittable.findUpdate[Any](strings, _ == "b", 5).toList shouldBe List("a", 5)
    Splittable.SeqSplittable.findUpdateByIndex[Any](strings, 0, 5).toList shouldBe List(5, "b")
  }

  it("List findUpdate shares the tail after the match") {
    val list = items
    val result = Splittable.ListSplittable.findUpdate[Foo](list, _.id == "b", newItem)
    assert(result.drop(2) eq list.drop(2))
    val result2 = Splittable.ListSplittable.findUpdateByIndex[Foo](list, 1, newItem)
    assert(result2.drop(2) eq list.drop(2))
  }

  it("LazyList findUpdate result is strict, like with the default impl") {
    val result = Splittable.ImmutableSeqSplittable.findUpdate[Foo](LazyList.from(items), _.id == "b", newItem)
    assert(!result.isInstanceOf[LazyList[Any]])
  }

  it("Vector: preserves the concrete type through immutable.Seq") {
    val result = Splittable.ImmutableSeqSplittable.findUpdate[Foo](items.toVector, _.id == "b", newItem)
    assert(result.isInstanceOf[Vector[Any]])
  }

  it("splitSeq Var: stale write (key no longer in the list) does not change the list, but the Var still emits") {
    val owner = new TestableOwner
    val foosVar = Var(List(Foo("a", 1), Foo("b", 1), Foo("c", 1)))
    var bVar: Var[Foo] = null
    foosVar.splitSeq(_.id) { fooVar =>
      if (fooVar.key == "b") {
        bVar = fooVar
      }
      fooVar.key
    }.foreach(_ => ())(owner)
    var emitted = List.empty[List[Foo]]
    foosVar.signal.foreach(foos => emitted = emitted :+ foos)(owner)

    val withoutB = List(Foo("a", 1), Foo("c", 1))
    foosVar.set(withoutB)
    emitted = Nil

    bVar.set(Foo("b", 2))

    assert(foosVar.now() eq withoutB)
    emitted shouldBe List(withoutB)
    owner.killSubscriptions()
  }

  it("splitSeq Var of js.Array: stale write keeps the same array, so `distinct` does not emit") {
    val owner = new TestableOwner
    val foosVar = Var(js.Array(Foo("a", 1), Foo("b", 1), Foo("c", 1)))
    var bVar: Var[Foo] = null
    foosVar.splitSeq(_.id) { fooVar =>
      if (fooVar.key == "b") {
        bVar = fooVar
      }
      fooVar.key
    }.foreach(_ => ())(owner)
    var emitted = 0
    var distinctEmitted = 0
    foosVar.signal.foreach(_ => emitted += 1)(owner)
    // js.Array has reference equality, so `distinct` only filters out the same instance
    foosVar.signal.distinct.foreach(_ => distinctEmitted += 1)(owner)

    val withoutB = js.Array(Foo("a", 1), Foo("c", 1))
    foosVar.set(withoutB)
    emitted = 0
    distinctEmitted = 0

    bVar.set(Foo("b", 2))

    assert(foosVar.now() eq withoutB)
    emitted shouldBe 1
    distinctEmitted shouldBe 0
    owner.killSubscriptions()
  }

  it("splitSeqByIndex Var: stale write (index out of bounds) does not change the list, but the Var still emits") {
    val owner = new TestableOwner
    val foosVar = Var(List(Foo("a", 1), Foo("b", 1), Foo("c", 1)))
    var lastVar: Var[Foo] = null
    foosVar.splitSeqByIndex { fooVar =>
      if (fooVar.key == 2) {
        lastVar = fooVar
      }
      fooVar.key
    }.foreach(_ => ())(owner)
    var emitted = List.empty[List[Foo]]
    foosVar.signal.foreach(foos => emitted = emitted :+ foos)(owner)

    val shorter = List(Foo("a", 1), Foo("b", 1))
    foosVar.set(shorter)
    emitted = Nil

    lastVar.set(Foo("c", 2))

    assert(foosVar.now() eq shorter)
    emitted shouldBe List(shorter)
    owner.killSubscriptions()
  }
}
