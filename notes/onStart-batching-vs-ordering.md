# Events emitted on start: batching vs ordering

Some streams emit events as soon as they're started: `EventStream.fromValue`, `EventStream.fromSeq`, `signal.toStream`, `signal.updates` when it's restarted, custom sources, etc. When several of them are started together, e.g. when a Laminar element is mounted, should their events be sent **at once**, in one shared transaction, or **in order**, each in its own transaction?

Both options have undesirable results in some cases, and we don't know of a solution that doesn't. This note explains why, and where we decided to draw the line.

**The decision, in short:**

- **When streams of signals are started, they catch up with the current state,** all in one transaction, before any new events. This applies to `signal.updates` when it's restarted, and to `signal.toStream`.
- **Everything else that's emitted on start is a new event.** Those are sent in order, each in its own transaction.

## How it works

`Transaction.onStart.shared` delays the events that are emitted while its block is running, until the block ends. This way, all observers added in the block get those events, not just the first one. Laminar uses it when mounting elements, and `addObserver` uses it too, when it starts an observable.

When the outermost `shared` block ends:

1. Events registered with `Transaction.onStart.add` are sent first, all in one transaction. Only `updates` and `toStream` use this.
2. Then, all other transactions that were created in the block are run one by one, in the order in which they were created.

For a while during v18 development (`275e27d7`), custom streams, including `fromValue` and `fromSeq`, also used `onStart.add`, but only if they emitted exactly one event on start (by necessity). We called this **batching**. It was an attempt to fix [issue #144](https://github.com/raquo/Airstream/issues/144). We removed it before any release, so these streams schedule their events the same way as in v17 and in v18.0.0-M5.

## About the examples

- Unless noted otherwise, all code in an example runs in one `Transaction.onStart.shared` block, as if it was in the same Laminar element.
- There is an implicit `owner` in scope.
- "Batching" is the behaviour that we had with the logic described above.

## Two models of what "start" means

- **At once:** everything that starts together happens at the same moment. So, streams should see each other's values, and there should be no intermediate states.
- **In order:** things happen one after another, in the order in which the code is written. So, later code should see the effects of earlier code.

Both make sense, and users can reasonably expect either one, depending on what they're doing. But they contradict each other.

### Where "in order" is better

#### Later code should see the effects of earlier code

This is the strongest argument for sending events in order.

```scala
val status = Var("initial")

status.set("loading")
EventStream.fromValue("loaded").foreach(status.set)
status.signal.updates.foreach(println)

// In order: loading, loaded – good
// Batching: loaded, loading – wrong final status
```

In Laminar, the same thing looks like this. With batching, the element was stuck in the "loading" state:

```scala
div(
  onMountCallback(_ => status.set("loading")),
  EventStream.fromValue("loaded") --> status,
  text <-- status
)
```

#### Updates should not get lost

With batching, both observers below ran in the same transaction. A Var is only updated in a new transaction, so both of them saw the old value, `0`:

```scala
val total = Var(0)

EventStream.fromValue(1).foreach(n => total.set(total.now() + n))
EventStream.fromValue(10).foreach(n => total.set(total.now() + n))
total.signal.foreach(println)

// In order: 0, 1, 11 – good
// Batching: 0, 1, 10 – lost the first update
```

Sampling a Var had the same problem:

```scala
val state = Var(0)

EventStream.fromValue(1).foreach(state.set)
EventStream.fromValue("x").withCurrentValueOf(state.signal).foreach(println)

// In order: (x,1) – good
// Batching: (x,0) – stale value of `state`
```

#### The order should not depend on irrelevant details

For example, on the number of events that a stream emits on start, or on whether it has a `.map`:

```scala
EventStream.merge(
  EventStream.fromSeq(List(1)),
  EventStream.fromValue(3)
).foreach(println)

// In order: 1, 3 – good
// Batching: 1, 3 – good, but see below
```

```scala
EventStream.merge(
  EventStream.fromSeq(List(1, 2)),
  EventStream.fromValue(3)
).foreach(println)

// In order: 1, 2, 3 – good
// Batching: 3, 1, 2 – wrong order, because of the second event
```

```scala
EventStream.merge(
  EventStream.fromValue(1).map(identity),
  EventStream.fromValue(2)
).foreach(println)

// In order: 1, 2 – good
// Batching: 2, 1 – wrong order, because of `.map`
```

#### Restarted streams should not lose the values that they missed

Say the current inner signal of a `flattenSwitch` stream was updated to 10 while that stream was stopped, and the inner signal also emits 11 every time it's started. When the `flattenSwitch` stream is restarted, it should emit 10, and then 11. With batching, 11 was sent first, so when the stream was catching up with the signal, its value was 11 already, and we got 11 twice, and no 10.

### Where "at once" is better

#### Streams of related signals should not cause glitches

Streams made from the same signal, or from related signals, normally emit in the same transaction. When they're restarted, they emit their signals' current values, if those were updated in the meantime. If they did that in separate transactions, combining them would cause an FRP glitch:

```scala
val number = Var(1)

val combined = number.signal.updates.combineWith(number.signal.map(_ * 10).updates)

// 1. `combined` is started
// 2. number.set(2), so `combined` emits (2,20)
// 3. `combined` is stopped
// 4. number.set(3)
// 5. `combined` is started again, and emits:

// In order: (3,20), (3,30) – glitch: (3,20)
// At once:  (3,30) – good
```

`(3,20)` is wrong: there was never a moment when `number` was 3, and `number * 10` was 20.

`signal.toStream` is the same, except it also emits when it's first started:

```scala
val number = Var(1)

number.signal.toStream.startWith(0)
  .combineWith(number.signal.map(_ * 10).toStream.startWith(0))
  .foreach(println)

// In order: (0,0), (1,0), (1,10) – glitch: (1,0)
// At once:  (0,0), (1,10) – good
```

This is the strongest argument for sending events at once, and it's the only case where we actually do that. It has nothing to do with the batching that we removed: `updates` worked like this before it, and still does. The examples below are about other streams.

#### An unrelated observer changes the order of a merged stream (#144)

The merged stream emits its events in the order in which its parents were started. Normally, that's the order in which they're passed to `merge`, but here, `stream2` is started before that:

```scala
val stream1 = EventStream.fromValue(1)
val stream2 = EventStream.fromValue(2)

stream2.foreach(_ => ())
EventStream.merge(stream1, stream2).foreach(println)

// In order: 2, 1 – unexpected order
// Batching: 1, 2 – good
```

Batching only partly fixed this. With `stream1.map(identity)`, or if the streams emitted two events each, the order was wrong again.

#### Streams don't see each other's values

If you think of starting as a single moment, `(1,100)` is the better result here:

```scala
EventStream.fromValue(1)
  .withCurrentValueOf(EventStream.fromValue(100).startWith(0))
  .foreach(println)

// In order: (1,0) – stale value of the sampled signal
// Batching: (1,100) – good
```

The sampled signal does get updated to 100, but only after `fromValue(1)` has already sampled it. And `withCurrentValueOf` doesn't emit when the sampled signal updates. This was also only partly fixed by batching: if the sampled signal was made from a stream that emits two events, or from one that uses `flatMapSwitch`, we still got the initial value.

#### Extra intermediate states

The two signals are updated one after another, so the combined signal emits in between:

```scala
EventStream.fromValue(1).startWith(0)
  .combineWith(EventStream.fromValue(2).startWith(0))
  .foreach(println)

// In order: (0,0), (1,0), (1,2) – unwanted (1,0)
// Batching: (0,0), (1,2) – good
```

#### `delaySync` has no effect on start

It only affects the order of events in the same transaction, and these are in separate ones:

```scala
val streamA = EventStream.fromValue("a")
val streamB = EventStream.fromValue("b")

EventStream.merge(streamA.delaySync(after = streamB), streamB).foreach(println)

// In order: a, b – `delaySync` is ignored
// Batching: b, a – good
```

## Why not batch everything?

The problems with batching that are listed above have two different causes.

**Some of them happened because we didn't batch enough.** The events that weren't batched were overtaken by those that were:

- In the "loading" example, `status.set("loading")` was not batched, but `fromValue("loaded")` was.
- In the `flattenSwitch` example, catching up with the signal was not batched, but `fromValue(11)` was.

We could probably fix these by batching more things.

**But most of them are caused by sharing a transaction,** so batching more things would only make them more common:

- **Observers in the same transaction don't see each other's effects.** If an observer updates a Var, that needs a new transaction, because the current one is already running, and something may have already used the Var's old value. That's why `total` lost the first update, and why sampling `state` returned the old value.
- **In a shared transaction, the order of events doesn't follow the code.** Airstream orders them by `topoRank` instead, to avoid glitches. That's why adding `.map(identity)` changed the order in `merge`.
- **An observable can only emit once per transaction.** So, we couldn't batch both events of `fromSeq(List(1, 2))`. That's why we didn't batch such streams at all, and `fromValue(3)` went ahead of them.

The first one is the most important, because it's exactly what "at once" means: if two things happen at the same moment, neither can see the effects of the other. So, batching more consistently can't solve it. It's a choice between the two models.

## Why not send everything in order?

Because of streams that are made from signals – `updates` and `toStream`. They emit in the same transaction as their signals, so when several of them come from related signals, they normally emit together. When they're started, Airstream doesn't know which of them are related, so it has to treat all of them the same way. We can get this wrong in two ways:

- **Related streams emit separately.** Combining them causes a glitch: an intermediate state that is not just unexpected, but wrong, like `(3,20)` in the example above.
- **Unrelated streams emit together.** They have the same downsides as any other events in a shared transaction: their observers don't see each other's effects, and their order in `merge` depends on `topoRank`. But there are no wrong intermediate states.

The second one is less likely to cause problems, so we send all of them at once.

This argument doesn't apply to `fromValue`, `fromSeq` etc., because every one of their events normally gets its own transaction. So, sending them separately on start can't cause any glitches that don't happen in normal operation.

## The ideal, and why we can't have it

Ideally, starting would work the same as normal operation: events would share a transaction on start only if they would normally share one, and they would be sent in the same order as events from the same sources normally are. Then, there would be no special rules for starting.

But this doesn't seem achievable for both signals and streams:

- **Signals only know their current value,** and whether it was updated. They don't remember which transactions the updates happened in, or in what order. So, when several `updates` streams are restarted, we can't tell which of their values should be sent together. So, we send all of them together, including the unrelated ones.
- **Streams don't remember anything.** `bus.events` and the `updates` of a signal made from it normally emit in the same transaction. But if both are stopped while the signal itself keeps running, then on restart, `updates` catches up with the signal, and `bus.events` has nothing to emit.
- **Events emitted on start have no equivalent in normal operation.** `fromValue(1)` and `fromValue(2)` only ever emit because they were started, so their order can only come from the order in which they were started. That's what causes issue #144.

So, we settle for an approximation: signals are treated as one state that everything catches up with at once, and stream events are treated as unrelated.

## Where we draw the line

**Only use `Transaction.onStart.add` to catch up with the current state of a signal, not to emit new events.** And only if the stream normally emits in the same transaction as that signal.

- **`updates` and `toStream` use it.** They share one transaction because their signals can be related, and combining them would cause glitches otherwise. This includes streams of unrelated signals, because Airstream can't tell the difference.
- **`toStream` uses it on first start too.** It didn't miss any updates, but the value that it emits is still the signal's current state, not something new.
- **`flattenSwitch` on a stream of signals doesn't,** even though it also catches up with the current value of the inner signal when it's restarted. The difference is that `updates` normally emits in the same transaction as its signal, but `flattenSwitch` normally emits in a new one. So here, we can match normal operation on start too, by using a regular transaction.
- **`fromValue`, `fromSeq` and others don't.** Their events are new, there's nothing to catch up with. `fromValue(1)` and `fromValue(2)` are independent, so there's no reason for their events to share a transaction.

Sending new events in order has its costs, but we prefer them:

- With batching, updates were lost or overwritten in ordinary code. Without it, we get an extra or stale intermediate value, or events in an unexpected order. That's usually less harmful, and easier to work around.
- There are only two simple rules: first catch up with the state, then send new events in order.
- It's what we had in v17, so nothing breaks when upgrading.

### Catching up goes first

Streams that are catching up with signals emit before any new events, even if the other streams were started earlier:

```scala
EventStream.merge(
  EventStream.fromValue(1),
  Var(5).signal.toStream
).foreach(println)

// Now:      5, 1 – good: state first, then new events
// Batching: 1, 5 – also ok, follows the order of arguments
```

This makes sense: 5 is the state that we're starting with, and 1 is a new event. For the same reason, they don't see the effects of new events:

```scala
Var(5).signal.toStream
  .withCurrentValueOf(EventStream.fromValue(1).startWith(0))
  .foreach(println)

// Now:      (5,0) – ok: the state from before the new event
// Batching: (5,1) – also ok, sees the new event
```

### Catching up also goes ahead of earlier `Var` updates

This includes updates that were made in the same `shared` block **before** the stream was started. So, `toStream` and `updates` don't follow the order of the code in the "loading" example. This was the same with batching:

```scala
val cached = Var("loaded")
val status = Var("initial")

div(
  onMountCallback(_ => status.set("loading")),
  cached.signal.toStream --> status,
  text <-- status
)

// The status ends up as "loading" – surprising, but consistent
```

The same happens with `cached.signal.updates --> status`, if the element is mounted again after `cached` was updated while the element was unmounted. And the same goes for `EventBus` events.

There are two reasonable expectations here, and we can't meet both:

- **Following the order of the code:** `status.set("loading")` comes first, so it should be processed first, and the status should end up as "loaded".
- **Catching up first:** `cached` was already "loaded" before the element was mounted, and `status.set("loading")` is a new update. Streams should catch up with the current state first, and only then process new updates.

We chose the second one, because it's consistent with the rest of our rules, and because it matters when the update is for the same signal that the stream is catching up with:

```scala
// `updates` was started, and then stopped, and number.set(5) was called

number.set(10)
updates.foreach(println)

// Now:                    5, 10 – good
// If `set` was run first: 10, 10 – missed 5, and emitted 10 twice
```

If you need the order of the code in a case like the "loading" example, use `cached.signal --> status`. A signal sends its current value to a new observer immediately, so the updates remain in order.

### Custom sources

We don't know what the events of a custom source mean. Some of them might be catching up with some external state, but Airstream can't tell. So, they get the default: everything that they emit is a new event, sent in its own transaction, whether it's emitted on start or later.

- **They're independent by definition.** `CustomSource` is for observables that don't synchronously depend on other (Airstream) observables.
- **With batching, we had to guess,** and the result could depend on the data, as in the example below.
- **Other sources were never batched:** custom signals and `EventStream.periodic` can emit on start too.

```scala
def savedItems: List[Int] = List(1, 2) // e.g. loaded from LocalStorage

val savedItemsStream = EventStream.fromCustomSource[Int](
  start = (fireValue, _, _, _) => savedItems.foreach(fireValue),
  stop = _ => ()
)

EventStream.merge(savedItemsStream, EventStream.fromValue(3)).foreach(println)

// In order: 1, 2, 3 – good
// Batching: 3, 1, 2 – wrong order, but only if there is more than one saved item
```

If several custom sources provide related values, combining them causes glitches. Batching start events would only prevent those on restart, but they happen on every update. For example, if `nameStream` and `ageStream` are two custom sources that both listen to the same external store:

```scala
val nameStream: EventStream[String] = ??? // Custom source: emits store.name on start, and on every update
val ageStream: EventStream[Int] = ???     // Custom source: emits store.age on start, and on every update

nameStream.combineWith(ageStream).foreach(println)

// Started when the store has Ann, 30: (Ann,30) – good
// The store is updated to Bob, 40:    (Bob,30), (Bob,40) – glitch: (Bob,30)
```

Instead, make one custom source, and derive the values from it. This way, they always update in the same transaction:

```scala
val personStream: EventStream[(String, Int)] = ??? // Custom source: emits (store.name, store.age)

personStream.map(_._1).combineWith(personStream.map(_._2)).foreach(println)

// Started when the store has Ann, 30: (Ann,30) – good
// The store is updated to Bob, 40:    (Bob,40) – good
```

If a custom observable does need to catch up with the state of a signal, it can extend `WritableStream` instead of using `fromCustomSource`, and call `Transaction.onStart.add` in its `onStart`, like `StreamFromSignal` does.

## Related: the order of events in `merge`

We kept the other half of the #144 fix. If several parents of a merged stream emit in the same transaction, and have the same `topoRank`, their events are now ordered by the parents' order in `merge`. Before v18, they were ordered by which parent emitted first.

So, starting `stream2` first doesn't affect the order of later events, even if both streams have the same source:

```scala
val bus = new EventBus[Int]
val stream1 = bus.events.map(n => s"a$n")
val stream2 = bus.events.map(n => s"b$n")

stream2.foreach(_ => ())
EventStream.merge(stream1, stream2).foreach(println)

bus.emit(1)

// Now:        a1, b1 – good, same order as in `merge`
// Before v18: b1, a1 – unexpected order
```

This also overrides the order of arguments in `EventBus.emit` and `Var.set`:

```scala
val bus1 = new EventBus[Int]
val bus2 = new EventBus[Int]

EventStream.merge(bus1.events, bus2.events).foreach(println)

EventBus.emit(bus2 -> 2, bus1 -> 1)

// Now:        1, 2 – same order as in `merge`
// Before v18: 2, 1 – same order as in `emit`
```

But it doesn't help if each parent emits in its own new transaction. Then, starting `stream2` first affects every event, not just those emitted on start:

```scala
val bus = new EventBus[Int]
val stream1 = bus.events.flatMapSwitch(n => EventStream.fromValue(s"a$n"))
val stream2 = bus.events.flatMapSwitch(n => EventStream.fromValue(s"b$n"))

stream2.foreach(_ => ())
EventStream.merge(stream1, stream2).foreach(println)

bus.emit(1)

// Now: b1, a1 – unexpected order
```

## Workarounds for users

### Avoid streams that emit on start

This is my main advice, especially if something else depends on the value that the stream emits on start. Usually this is a sign that this value is actually **state**, and should be in a **signal**. Signals already have their value when they're started, so there's no event that could be sent too early or too late:

```scala
EventStream.fromValue(1)
  .withCurrentValueOf(EventStream.fromValue(100).startWith(0))
  .foreach(println)

// (1,0) – stale value of the sampled signal

Signal.fromValue(1)
  .withCurrentValueOf(Signal.fromValue(100))
  .foreach(println)

// (1,100) – good
```

Similarly, prefer `signal` to `signal.toStream`, unless you really need a stream for stream things.

This applies to developing Airstream too. Streams that emit on start are a constant source of implementation headaches, and this whole note is an example of that. So, we should think twice before adding more of them.

### If you do need such streams

- **A merged stream emits in the wrong order on start:** add an observer to the merged stream before adding observers to its parents. The order depends on which of the original streams is started first, so merging `stream2.map(identity)` instead of `stream2` doesn't help: `stream2` itself is still started by the other observer.
- **A signal is sampled before it's updated:** start the signal first, by adding an observer to it earlier. Or, if it's ok to get the intermediate states too, make both of them signals, and use `combineWith` instead of `withCurrentValueOf`. This is only a problem if the sampling stream emits on start. If it emits later, e.g. on click, it gets the updated value.

## Tests

All examples above are covered by tests, exactly or by a close equivalent. "#Batching:" comments in the tests say what we got with batching.

| Spec | What it covers |
|---|---|
| `StartEventOrderSpec` | Seeing the effects of earlier code, number of events, custom sources, `updates` and `toStream` going first |
| `MergeStreamStartTransactionOrderSpec` | `merge` on start, #144, `delaySync`, order of events in the same transaction |
| `SampleCombineStartOrderSpec` | Sampling, and combining signals that update on start |
| `StreamFromSignalSpec` | No glitches when several `updates` or `toStream` streams are started together |
| `SwitchSignalStreamSpec` | Restarted `flattenSwitch` stream doesn't lose the value that it missed |
| `MountEventOrderSpec` (in Laminar) | The "loading" examples, and lost updates |
