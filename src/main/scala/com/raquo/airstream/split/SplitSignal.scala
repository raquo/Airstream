package com.raquo.airstream.split

import com.raquo.airstream.common.{InternalTryObserver, SignalWithSignalParent}
import com.raquo.airstream.core.{AirstreamError, Protected, Signal, Transaction}
import com.raquo.airstream.distinct.DistinctOps
import com.raquo.airstream.distinct.DistinctOps.DistinctOp
import com.raquo.airstream.timing.SyncDelayStream
import com.raquo.ew.JsArray

import scala.collection.mutable
import scala.scalajs.js
import scala.util.Try

/** Broadly similar to `parent.map(_.map(project))`, but the `project` part
  * gets access to more data and is memoized by key.
  *
  * See docs.
  *
  * @param key          A sort of grouping / memoization key for inputs in `parent`
  *
  * @param distinctOp   Transformation to apply to each key's input signal before providing it to `project`
  *                      - Usually you want `_.distinct` here, so that each of the signals is only triggered
  *                        when the input for its key actually changes (otherwise they would get an update
  *                        every time that the parent observable emitted)
  *
  * @param project      (key, initialInput, inputChangesForThisKey) => output
  *                      - Will only be called ONCE for a given key as long as parent contains an Input for this Key
  *                      - Updates to Input with this Key will be published in `inputChangesForThisKey`
  *                      - After parent stops containing an Input for this Key, we forget we ever called project for this key
  */
class SplitSignal[M[_], Input, Output, Key](
  override protected val parent: Signal[M[Input]],
  key: Input => Key,
  distinctOp: DistinctOp[Input],
  project: KeyedStrictSignal[Key, Input] => Output,
  splittable: Splittable[M],
  duplicateKeysConfig: DuplicateKeysConfig = DuplicateKeysConfig.default,
) extends SignalWithSignalParent[M[Input], M[Output]] {

  private val distinctF = distinctOp(new DistinctOps.Ops[Input])

  override protected val topoRank: Int = Protected.topoRank(parent) + 1

  /** Are we running the `project` callbacks right now? */
  private var isProjecting: Boolean = false

  /** If true, new child signals need our `strictnessObserver`. Others already have it. */
  private var isObservingInputSignals: Boolean = false

  override protected def valueFromParent(parentValue: Try[M[Input]]): Try[M[Output]] = {
    // This can be nested, if a `project` callback starts or reads this signal
    val wasProjecting = isProjecting
    isProjecting = true
    try {
      parentValue.map(memoizedProject)
    } finally {
      isProjecting = wasProjecting
    }
  }

  // #TODO[Performance]
  //  - If we don't need Scala semantics for keys, then we can use JS map,
  //    which would likely be both smaller and faster than Scala Map
  //  - Keys are often primitives – strings or numbers – so this would
  //    likely help in most popular use cases.
  //  - However, don't bother until we can benchmark how much time we spend
  //    in memoization, and how much we'll gain from switching to JS Maps.
  /** key -> (inputValue, inputSignal, outputValue, lastParentUpdateId)
    *
    * This must be a LinkedHashMap, to keep the order in which the items were added. We
    * start the child signals in that order, and then they also update in that order.
    */
  private val memoized: mutable.Map[Key, (Input, Signal[Input], Output, Int)] = mutable.LinkedHashMap.empty

  /** All child signals. This is a copy, because starting and stopping them can run user
    * code that updates `memoized`.
    */
  private def inputSignalsCopy: JsArray[Signal[Input]] = {
    val result = JsArray[Signal[Input]]()
    memoized.values.foreach { memoizedValue =>
      result.push(memoizedValue._2)
    }
    result
  }

  private val sharedDelayedParent = new SyncDelayStream(parent, after = this)

  // We add this empty observer to every child signal to make sure that they run even
  // if the user has not subscribed to them. This is important because we expose .now()
  // on those signals, either directly, or via Var.splitSeq.
  // Q: Why do we need this, now that we use LazyStrictSignal-s explicitly?
  // A: Because SplitChildSignal-s depend on a stream (sharedDelayedParent) rather than
  //    on a signal, so their normal pulling mechanism does not work – they can't
  //    pull fresh value from SplitSignal because there's this stream in between them.
  // (Previously, I removed this mechanism some time between 18.0.0-M1 and 18.0.0-M2
  //  because there was no test for this behaviour in Airstream, only in Laminar,
  //  I've fixed that now.)
  private val strictnessObserver = new InternalTryObserver[Input] {
    override protected def onTry(nextValue: Try[Input], transaction: Transaction): Unit = ()
  }

  private def memoizedProject(nextInputs: M[Input]): M[Output] = {
    // `nextInputs` belong to this update. Read the ID before running
    // any of the user's callbacks, because they can update the parent.
    val nextParentLastUpdateId = Protected.lastUpdateId(parent)

    // Any keys not in this set by the end of this function will be removed from `memoized` map
    // This ensures that previously memoized values are forgotten once the source observables stops emitting their inputs
    val nextKeys = mutable.HashSet.empty[Key] // HashSet has desirable performance tradeoffs

    val duplicateKeys = if (duplicateKeysConfig.shouldWarn) js.Array[Key]() else null

    val nextOutputs = splittable.map(
      nextInputs,
      (nextInput: Input) => {
        val memoizedKey = key(nextInput)

        if (duplicateKeysConfig.shouldWarn && nextKeys.contains(memoizedKey)) {
          if (!duplicateKeys.contains(memoizedKey)) { // #Note: this uses scala == key comparison here, as desired
            duplicateKeys.push(memoizedKey)
          }
        }

        nextKeys += memoizedKey

        val nextMemoized = memoized.get(memoizedKey) match {
          case Some((_, cachedSignal, cachedOutput, _)) =>
            (nextInput, cachedSignal, cachedOutput, nextParentLastUpdateId)
          case None =>
            val initialInput = nextInput

            // @warning !!! DANGER ZONE !!!
            // - We must avoid mapping over this signal itself here to avoid infinite loop (this function calling `initialValue`)
            // - We must avoid looking at `memoized.get(key)` before `memoized` is populated with that key a few lines below
            // = Therefore, we derive the child signal from the parent stream and a known initial value
            //   - Using this signal's own changes instead won't work, because if the user calls `addObserver` or `foreach`
            //     in the `project` callback, this will evaluate `initialValue`, causing an infinite loop.
            //   - @TODO[Integrity] Moreover, it seems that such an infinite loop won't be detected.
            //      Not sure why. I'm guessing must be one of our guards being excessive, but I can't find it.

            // Potential problem:
            // - calling `project` calls `inputSignal.foreach` in user code (e.g.)
            // - the result of `project` is needed to build output, to memoize it
            // - `inputSignal.foreach` in user code triggers `inputSignal.onAddedExternalObserver`
            // - that calls for `inputSignal.tryNow` to send the value to the new observer
            // - that calls `parent.tryNow.map(memoizedProject)`
            // - at this point, we still haven't obtained the output of `project` because we're still
            //   running inside of it
            // - so the code of memoizedProject goes into the same branch and into the `else` branch of `cachedOutput.getOrElse`
            // - which is where the flow started, so that's a loop
            // = I've been in this mess for so long, I forgot how exactly I fixed this. Tests will catch that if this happens again.

            // - `inputSignal` fetches the latest input from `memoized` and emits that, subject to `compose`,
            //   which by default applies the `distinct` operator to filter out changes to OTHER keys.
            // - Without this default, each inputSignal would receive updates whenever any other unrelated key
            //   was updated in the parent list of inputs. We do have a test to check that behaviour too.

            val inputSignal =
              new SplitChildSignal[Key, M, Input](
                sharedDelayedParent,
                key = memoizedKey,
                initialValue = Some((initialInput, nextParentLastUpdateId)),
                getMemoizedValue = () => {
                  val maybeMemoizedValue = memoized.get(memoizedKey)
                  (maybeMemoizedValue match {
                    case Some(memoizedValue) =>
                      val memoizedParentLastUpdateId = memoizedValue._4
                      // Don't pull if a `project` callback is reading this: that would run
                      // the callbacks again, for items that aren't in `memoized` yet. The
                      // child signal gets the older value and its ID, so it catches up on
                      // the parent's next update, or when it's restarted.
                      if (!isProjecting && Protected.lastUpdateId(parent) > memoizedParentLastUpdateId) {
                        // memoized storage does not have the latest data
                        //  - this can happen when individual ChildSplitSignal is active
                        //    while the SplitSignal is stopped (has no listeners)
                        //  - ChildSplitSignal depends on `memoized`, which is the internal
                        //    state of SplitSignal, but it does not actually depend on
                        //    SplitSignal itself (using an internal observer).
                        //  - So, in that case, SplitSignal's internal state is not updated,
                        //    and memoized contains stale data. To mitigate this, we detect
                        //    this situation using lastUpdateId check above, and if a discrepancy
                        //    is detected, we have SplitSignal pull fresh data before reading it again.
                        //  – I am not sure if setting up an actual dependency (w/ observer)
                        //    is a good idea. I tried making sharedDelayedParent depend
                        //    on SplitSignal in addition to `parent`, but that produces weird results.
                        valueFromParent(parent.tryNow()) // pull fresh data into `memoized`
                        memoized.get(memoizedKey) // read the latest data
                      } else {
                        maybeMemoizedValue
                      }
                    case _ =>
                      None
                  }).map(t => (t._1, t._4))
                }
              ).distinctTry(isSame = distinctF)

            if (isObservingInputSignals) {
              inputSignal.addInternalObserver(strictnessObserver, shouldStart = true)
            }

            val newOutput = project(inputSignal)

            (nextInput, inputSignal, newOutput, nextParentLastUpdateId)
        }

        // Cache this key for the first time, or update the input so that inputSignal can fetch it
        // dom.console.log(s"${this} memoized.update ${memoizedKey} -> ${nextInput}")
        memoized.update(memoizedKey, nextMemoized)

        nextMemoized._3
      }
    )

    // This is lazy until `toList`, so the list only has the keys that we need to remove.
    // We need it because we can't remove items from the map while iterating over it.
    // #TODO[Performance] Is there a more efficient way? This checks every key on every
    //  update, even if nothing was removed.
    memoized
      .keysIterator
      .filterNot(nextKeys.contains)
      .toList
      .foreach { memoizedKey =>
        // dom.console.log(s"${this} memoized.remove ${memoizedKey}")
        memoized
          .remove(memoizedKey)
          .foreach { case (_, inputSignal, _, _) =>
            // This weird call to `maybeStart` after `removeInternalObserver` is because
            // of an edge case: if this SplitSignal is between its own `onWillStart` and
            // `onStart`, then `inputSignal` is half-started: it's already observing its
            // parent, but it's waiting for SplitSignal's `onStart` to fully start it.
            // Half-started observables can't just stop, they need to first finish
            // starting, only then can they be stopped. SplitSignal won't start this
            // `inputSignal` after we remove it from `memoized`, so we need to
            // `maybeStart` it here ourselves (only for `maybeStart` to then check if it
            // still has observers, and stop it if not).
            inputSignal.removeInternalObserver(strictnessObserver)
            Protected.maybeStart(inputSignal)
          }
      }

    if (duplicateKeysConfig.shouldWarn && duplicateKeys.nonEmpty) {
      AirstreamError.sendUnhandledError(
        new Exception(s"Duplicate keys detected in {$parent}.split(): `${duplicateKeys.mkString("`, `")}`. This is a bug in your code. See comment in Airstream's DuplicateKeysConfig.scala.")
      )
    }

    nextOutputs
  }

  override protected def onWillStart(): Unit = {
    super.onWillStart()
    isObservingInputSignals = true
    // Observe all child signals in `memoized`, not just those of the items in the
    // parent's current list. If the parent has an error, there is no such list, but
    // `memoized` still has the child signals from before the error. This SplitSignal will
    // use them again when the parent recovers, so they need `strictnessObserver` too.
    inputSignalsCopy.forEach(
      _.addInternalObserver(strictnessObserver, shouldStart = false)
    )
  }

  override protected def onStart(): Unit = {
    inputSignalsCopy.forEach(Protected.maybeStart(_))
    super.onStart()
  }

  override protected def onStop(): Unit = {
    isObservingInputSignals = false
    inputSignalsCopy.forEach(_.removeInternalObserver(strictnessObserver))
    super.onStop()
  }
}
