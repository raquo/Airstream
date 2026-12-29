# Principles for observables

How we want observables to behave, for anyone working on Airstream, or writing custom observables.

There are two kinds of principles here:

- **Goals** are what users of Airstream should be able to rely on.
- **Rules** are what observables need to do in order to achieve these goals. Each rule is listed under its goal.

This is what we aim for, but some observables may not follow it, either because it's impossible, or because we haven't improved them yet. The exceptions that we know of are listed under "Where we don't follow this yet".

We use these terms:

- **Observable:** any stream or signal, including the ones that have no parents, such as `FetchStream` or [custom sources](../README.md#custom-event-sources).
- **Operator:** a method that makes a new observable out of existing ones, such as `distinctBy`. For short, we also use this word for the observable that it returns, e.g. "`distinctBy` emits an error".

In the examples, ✅ means good / expected behaviour, and ❌ means bad / unexpected behaviour. An error can be ✅ too, if it's what should happen.



## Contents

- [Observables don't swallow events](#observables-dont-swallow-events)
- [Observables should keep events in order when emitting in new transactions](#observables-should-keep-events-in-order-when-emitting-in-new-transactions)
- [Starting and stopping always happen in order](#starting-and-stopping-always-happen-in-order)
  - [Observables start in two steps](#observables-start-in-two-steps)
  - [Observables can't stop until they're fully started](#observables-cant-stop-until-theyre-fully-started)
  - [Having observers isn't the same as being started](#having-observers-isnt-the-same-as-being-started)
- [Observables don't restart needlessly](#observables-dont-restart-needlessly)
  - [Switching starts the next inner observable before stopping the previous one](#switching-starts-the-next-inner-observable-before-stopping-the-previous-one)
  - [Operators observe all of their parents before starting any of them](#operators-observe-all-of-their-parents-before-starting-any-of-them)
- [Observables pull parent signal values on restart](#observables-pull-parent-signal-values-on-restart)
- [Observables recover from errors](#observables-recover-from-errors)
  - [Operators should let new events clear previous error state](#operators-should-let-new-events-clear-previous-error-state)
  - [Observables emit the errors that happen while they're starting](#observables-emit-the-errors-that-happen-while-theyre-starting)



## Observables don't swallow events

**Every event should reach all of its intended observers.**

This is true for signals too, even if their value is about to be replaced. For example:

```scala
// Redirect
page.signal.foreach { p =>
  if (p == "admin") page.set("login")
}

val title: Signal[String] = page.signal.map(p => s"Page: $p")

page.set("admin")

// ✅ `title` emits "Page: admin", "Page: login" (not just "Page: login")
```

#### Why

- **Swallowed events can't be recovered.** If the user doesn't need some of the events, they can drop them with operators like `distinct` or `throttle`. But if an event is swallowed upstream, the user has no way to get it back, or even to know that it happened.
- **Some operators depend on every event.** For example, `scanLeft` builds its value from all the previous events, so if it misses one, all of its later values are wrong too.
- **Users need predictability.** Observers often have side effects, such as saving data or sending network requests. Users should be able to trust that if an event is emitted, those will run.

#### What this means for observables

- **If a user's callback throws, the operator should emit the error, not throw it.** Otherwise, the error interrupts the parent while it's sending the event, so some of its other observers may never get it. See also: [Observables recover from errors](#observables-recover-from-errors).
- **`EventStream.merge` should emit the events of all of its parents, even if they emit in the same transaction.** An observable can only emit once per transaction, so `merge` emits the first event right away, and the others in new transactions. This is specific to `merge` – in contrast, `combineWith` works differently, see below.
- **If an observable emits its parents' events in new transactions, it should still emit all of them,** even if there are already newer events by then. It should also [keep them in order](#observables-should-keep-events-in-order-when-emitting-in-new-transactions).

#### Intended behaviour that doesn't count as "swallowing"

- **Some operators are made for dropping events,** such as `filter`, `distinct` or `throttle`.
- **`splitSeq` only updates the signals of the items that have changed.** For example, in `users.splitSeq(_.id)(...)`, if only Bob's name has changed, Alice's signal doesn't emit. By default, the old and new versions of each item are compared with `==`, but the user can change it.
- **`zoom` only updates if the zoomed-in value has changed.** For example, `userVar.zoom(_.name)(...)` doesn't emit if only the user's age has changed. This also uses `==` by default.
- **When a signal is restarted, it only [pulls](#observables-pull-parent-signal-values-on-restart) its parent's one latest value,** no matter how many times the parent has updated in the meantime, because observables are supposed to ignore events while stopped, but we also want the now active again signal to be in sync with its sources.
- **`combineWith` only emits once per transaction, even if several of its parents update.** This is because Airstream also promises [no FRP glitches](../README.md#frp-glitches): nobody should ever see inconsistent state. For example, when `number` changes from `-1` to `1`, `number.combineWith(isPositive)` only emits `(1, true)`, and never `(1, false)`. No updates are lost, because the combined event contains all of them. (TODO: no glitches / no-excessive-events may need a section of its own)

#### Where we don't follow this yet

- **`combineWithFn`:** if its callback throws, other observables that depend on the same parents can miss that event. (BUGS.md#31)
- **`flatMapSwitch` into signals:** if the inner signal updates again before `flatMapSwitch` has emitted the previous update, the previous update is swallowed. This avoids emitting them in the wrong order, see [Observables should keep events in order when emitting in new transactions](#observables-should-keep-events-in-order-when-emitting-in-new-transactions). (BUGS.md#70)



## Observables should keep events in order when emitting in new transactions

TODO: Clean up this section after fixing issues, provide examples of where we actually do follow this.

Most observables emit in the same transaction as their parent, so they don't need to do anything special to keep events in order. But [loopy operators](../README.md#loopy-operators) like `flatMapSwitch` always emit in a new transaction, and transactions don't always run in the order in which they were created.

#### How the order can go wrong

If a transaction creates other transactions, they run right after it, before the ones that were created earlier but outside of the current transaction. So, while an older event is waiting for its new transaction to run, a newer event can get ahead of it.

For example:

```scala
val quantity = Var(1)
val isCartOpen = Var(true)

// Limit the quantity to 10
quantity.signal.foreach { q =>
  if (q > 10) quantity.set(10)
}

val updatesInCart: EventStream[Int] =
  isCartOpen.signal.flatMapSwitch { isOpen =>
    if (isOpen) quantity.signal.updates else EventStream.empty
  }

updatesInCart.foreach(println)

quantity.set(50)

// ✅ Should print 50, then 10
// ❌ Prints 10, then 50
```

When `quantity` emits 50, the limit reacts to it first, and sets `quantity` to 10. `flatMapSwitch` emits each event in a new transaction, and 10 gets ahead of 50. So, the observers of `updatesInCart` think that the quantity is 50, when it's actually 10.

**Note: This example is contrived**. In practice, you should use `combineWith` or `withCurrentValueOf` here instead of `flatMapSwitch`. This would avoid the issue entirely. See [Avoid unnecessary flatMap](../README.md#avoid-unnecessary-flatmap).

Dropping 50 because it's outdated would avoid the wrong order, but that would be [swallowing](#observables-dont-swallow-events) it. `flatMapSwitch` into **signals** currently does this: with `quantity.signal` as the inner signal, it only emits 10. That's better than ending up with the wrong value, but it's still not what we want: observers should get both events, 50 first. (BUGS.md#70)

#### Where we don't follow this yet

- **`flatMapSwitch` into streams, `flatMapMerge`, and `EventBus` sources** can emit events in the wrong order, like in this example. (BUGS.md#53)
- **`EventStream.merge`** has the same problem, but only if several of its parents emit in the same transaction, because it emits the first event right away, but the others in new transactions. (BUGS.md#53)



## Starting and stopping always happen in order

**An observable never starts twice without stopping in between, and never stops in the middle of starting.** This is true no matter what the user's onStart / onStop code does, e.g. if it adds or removes observers, or throws.

For example, if you make a [custom source](../README.md#custom-event-sources) that adds an event listener in the `start` callback, and removes it in `stop`, you don't need to worry about the resulting observable adding the listener twice, or about removing it before it's added – it won't happen.


### Observables start in two steps

When an observable starts, Airstream calls two of its methods, in this order:

1. **`onWillStart`: the observable starts observing its parents.** If a parent is stopped, this calls the parent's `onWillStart` too, so it starts observing its own parents, and so on. Then (still in `onWillStart`), the observable can update its own state, e.g. a signal [updates its current value](#observables-pull-parent-signal-values-on-restart).
2. **`onStart`: the observable starts its parents, and then does its own work,** e.g. sends a network request.

So, the observables that are starting together can all get ready before any of them starts working. Among other things, this lets:

- **Signals [pull their parents' current values](#observables-pull-parent-signal-values-on-restart)** before any of these observables emit events.
- **Observables [start observing all of their parents](#operators-observe-all-of-their-parents-before-starting-any-of-them)** before starting any of them, so that the parents don't restart needlessly.

Between these two steps, the observable is **half-started**: it hasn't started working yet, but it [can't stop](#observables-cant-stop-until-theyre-fully-started) either.

#### What this means for observables

- **The observable shouldn't do any actual work or emit any events in `onWillStart`,** even if it has no parents. Other observables that are starting at the same time may not be observing their parents yet, so they could miss those events.
- **The observable shouldn't throw in `onWillStart`,** because its observers wouldn't get the error, see [Observables emit the errors that happen while they're starting](#observables-emit-the-errors-that-happen-while-theyre-starting).
- **If the observable starts observing a parent in `onWillStart`, it must always start that parent in `onStart`.** This is true even if the observable has no observers left, or doesn't need that parent anymore, e.g. if a source is removed from an `EventBus` while its stream is starting. Otherwise, the parent would stay half-started, and couldn't stop even after losing all of its observers. So, it would keep observing its own parents, and they would have to keep running for no reason.

For how to implement this, see the scaladocs of `onWillStart` and `onStart`, and base traits like `SingleParentStream` and `MultiParentSignal`.

#### Where we don't follow this yet

- **`FetchStream`** sends its request and starts its abort stream in `onWillStart`. (BUGS.md#68)
- **`EventBusStream`:** if one of its sources is removed while `EventBusStream` is starting, e.g. in another source's `start` callback, it can skip the next source, and never start it. (BUGS.md#6)


### Observables can't stop until they're fully started

**Once an observable begins to start, it always goes through [both steps](#observables-start-in-two-steps), even if it loses all of its observers in the meantime, or if one of the steps throws.** If it has no observers left after that, it stops right away.

#### Why

User code can run while an observable is starting, e.g. in a [custom source](../README.md#custom-event-sources)'s `start` callback, and it can remove the observable's last observer. Before v18.0.0, the observable would then stop right away, in the middle of starting, which caused various bugs:

- **A custom source's `stop` could be called in the middle of its `start`.** Anything that `start` created after that was never cleaned up.
- **Some parents could keep running forever.** For example, `EventStream.merge(a, b)` could stop while it was starting `a`, but then continue, and start `b` too. Nothing would stop `b` after that.

Starting with v18.0.0, `onStop` and `stop` are only called when starting is done, so these cases can't happen.

#### What this means for sources

A source can start and then stop right away, even though nobody really needed it to start. For example, suppose that the only observer of `AjaxStream.post(url).startWithNone` is removed as soon as it gets the initial `None`. The `AjaxStream` still starts after that, so it sends the request, but then its response is ignored, as nobody's listening.


### Having observers isn't the same as being started

- **`hasObservers`** tells you whether anyone needs the observable.
- **`isStopped`** tells you whether it's stopped (as opposed to starting or running).

Usually they agree: a running observable has observers, and a stopped one doesn't. But while an observable is starting, it can have no observers, even though it's not stopped:

- **At the beginning,** because its first observer is only added after its `onWillStart` is done.
- **Later on,** if its last observer is removed before it's [fully started](#observables-cant-stop-until-theyre-fully-started).

#### What this means for observables

Which method to use depends on what the observable needs to know:

- **Is there anyone to emit to?** Check `hasObservers`.
- **Should the observable be observing its parents right now?** Check `!isStopped`. For example, if you add a source to an `EventBus` while its stream is starting, the stream may not have any observers yet, but it still needs to start observing that source. If it checked `hasObservers` instead, it would miss that source.
- **Is a delayed callback still relevant,** e.g. in a timer? Check both `!isStopped` and `startIndex`, because the observable could have been stopped, or even started again, since then. See the scaladoc of `startIndex`.

Note: in [custom sources](../README.md#custom-event-sources), use `getIsStarted()` instead of `!isStopped`, and `getStartIndex()` instead of `startIndex`. `getIsStarted()` is already `true` inside of the `start` callback.



## Observables don't restart needlessly

**When one observer replaces another, the new one should be added before the old one is removed.** This is called **make-before-break**. Otherwise, if the old observer was the only one, the observable would stop, and then start again right away.

Restarting an observable is not just wasteful, it can be visible to users: the observable could lose its state, or repeat its side effects, such as sending a network request. For example:

```scala
// Connects to the server when started, disconnects when stopped
val notifications: EventStream[Notification] = ???

val selectedTopic: Var[Topic] = ???

val shownNotifications =
  selectedTopic.signal.flatMapSwitch { topic =>
    notifications.filter(_.topic == topic)
  }
```

When the user selects another topic, one filtered stream is replaced with another one. But both of them depend on `notifications`, so it should stay connected through the transition: we only want to filter it differently. If it reconnected, we could miss some notifications.


### Switching starts the next inner observable before stopping the previous one

**When `flatMapSwitch` or `flattenSwitch` switches from observable A to B, it starts B before it stops A.** If A and B both depend on C, C keeps running during the switch, even if nobody else observes it. In the [example above](#observables-dont-restart-needlessly), C is `notifications`.

#### What this means for operators

- **A should keep running until B has started, but no longer than that.** It should also stop if the switch to B fails because B throws, or if the parent emits an error instead of B, or if the operator itself is stopped in the meantime.
- **Keeping A running doesn't mean listening to it.** The "started" status of A and B overlaps briefly only to keep C running. Once the parent emits B, any new events from A are outdated, so the operator should ignore them.

#### Where we don't follow this yet

- **`flatMapSwitch` into streams:** if A is the parent itself, its event that caused the switch to B is still emitted. (BUGS.md#43)
- **`flatMapSwitch` into signals:** if a switch is dropped because of `Transaction.maxDepth`, A never stops. (BUGS.md#61)


### Operators observe all of their parents before starting any of them

Otherwise, starting one parent could potentially run user code that makes another parent stop and start again, even though it's needed the whole time. For example:

```scala
val merged = EventStream.merge(clicks, messages)
```

Suppose that `messages` is already running, because it has one other observer. When we start `merged`, it starts `clicks`, and that can run user code, e.g. the `start` callback of a [custom source](../README.md#custom-event-sources). In rare cases, that code could remove the other observer from `messages`. What happens to `messages` then?

- ❌ **Before v18.0.0, `messages` would restart.** `merged` only started observing `messages` after it had started `clicks`. So, `messages` would lose its only observer and stop, and then start again as soon as `merged` got to it.
- ✅ **Starting with v18.0.0, `messages` keeps running.** `merged` starts observing both `clicks` and `messages` before it starts `clicks`. So, when `messages` loses its other observer, it still has `merged`.

To do this, operators observe their parents in `onWillStart`, and only start them in `onStart`, see [Observables start in two steps](#observables-start-in-two-steps).



## Observables pull parent signal values on restart

**When an observable restarts, it should use the latest values of its parent signals, not the ones from before it was stopped.** Otherwise, its observers would get outdated values.

There are two ways to get a value from an observable:

- **Push:** the observable emits an event to all of its observers. The observable decides when this happens. Both streams and signals do this, it's how updates normally propagate.
- **Pull:** someone gets the observable's current value when they need it, e.g. when they start observing it. This only works with signals, because streams typically don't remember the last event that they emitted.

A stopped observable doesn't get any events that its parents push. So, when a new observer starts it again, the observable first **pulls** the current value from its parent signal(s), if they have updated in the meantime. Then, the new observer gets the up-to-date value:

- **From a signal – directly.** The signal re-computes its own current value from the pulled parent value(s), and the new observer pulls it from the signal, as usual.
- **From a stream made from a signal – as an event.** For example, `signal.updates` is a stream, so the new observer can't pull from it. The stream emits the pulled value instead.

This doesn't work if the **parent** is a stream, because there is nothing to pull from it. So, any events that the parent stream emitted while the observable was stopped are lost. See [Restarting Observables](../README.md#restarting-observables).

Signals derived from a `Var`, such as `myVar.signal.map(format)`, can also be **pulled** from without starting them, by calling `now()`. If such a signal is stopped, it still pulls from its parent and re-computes its value in the same way, but it stays stopped. (TODO: Write a separate section about this mechanism)



## Observables recover from errors

**One bad event should only result in one error, and shouldn't affect the events that come after it.**

Think of an observable as a function, and of each event as a call to that function. If a function throws, we generally don't expect it to become unusable afterwards: we can call it again with other arguments, and it should work. We expect the same from observables. 

But, just as functions can potentially have their internal state broken by exceptions in that machinery, so can observables. Thus, we must protect the integrity of observables' internal state from exceptions in user code, such as `.map` callbacks, but that goes beyond mere `try`-`catch`.


### Operators should let new events clear previous error state

Some operators have internal state: they need to remember something from one event to the next. For example:

- **`stream.distinctBy(event => key(event))`** remembers the previous event, `prev`, so that it can compare `key(prev)` to `key(next)` when it gets the next event.
- **`stream.scanLeft(initial)((acc, next) => combine(acc, next))`** remembers `acc`, the last result of `combine`, so that it can call `combine(acc, next)` when it gets the next event.

This makes it possible for one bad event to break all the events after it:

- **`distinctBy`:** if `key(prev)` throws, and `distinctBy` keeps remembering the same `prev`, then `key(prev)` throws again for every next event.
- **`scanLeft`:** if `combine(acc, next)` throws, and `scanLeft` remembers that error instead of the last good `acc`, then it has no `acc` to provide to `combine` anymore. So, it can't process any of the next events, and can only emit errors.

**So, when a user's callback like `key` or `combine` throws, the operator must make sure that this won't perma-poison its internal state to keep throwing the same error again. The next good event should clear the error.**

#### Example: `distinctBy`

```scala
users.distinctBy(_.address.city)
```

For every new user, this `distinctBy` gets the city of both the new user and the previous one, and only emits the new user if the cities are different. Suppose that Alice's `address` is `null`, so getting her `city` throws an exception.

Before v18.0.0, `distinctBy` only replaced the previous user that it remembered if the comparison succeeded. So, it was stuck with Alice forever:

| Parent emits | `distinctBy` compares it to | `distinctBy` emits (+reason) |
|---|---|---|
| Alice, `null` address | – | ✅ Alice (first event always passes) |
| Bob, Paris | Alice | ✅ _Error_ (can't get Alice's city) |
| Carol, London | Alice | ❌ _Error_ (can't get Alice's city) |
| Dave, London | Alice | ❌ _Error_ (can't get Alice's city) |

The first error is expected: we can't tell if Bob's city is different from Alice's. But there's no reason for Carol and Dave to fail because of Alice too. This was a bug, and it's fixed in v18.0.0. Now, after such an error, `distinctBy` forgets the previous user, and starts over with the next one:

| Parent emits | `distinctBy` compares it to | `distinctBy` emits (+reason) |
|---|---|---|
| Alice, `null` address | – | ✅ Alice (nothing to compare to) |
| Bob, Paris | Alice | ✅ _Error_ (can't get Alice's city) |
| Carol, London | – | ✅ Carol (nothing to compare to) |
| Dave, London | Carol | ✅ _Nothing_ (same city as Carol) |

#### What this means for operators

Think about what the operator should remember after an error. This depends on the operator:

- **`scanLeft` continues as if the bad event never happened.** It emits the error, but still remembers the last good `acc`, and passes it to `combine` with the next event. For example, if `scanLeft` calculates a running total, the bad event isn't counted, but all the events before it still are.
- **`takeWhile(passes)` and `dropWhile(passes)` also continue as if the bad event never happened,** but for a different reason. They don't remember any events, only whether `passes` has returned `false` yet. If `passes` throws, we can't know what it would have returned, so we assume that it would have been `true`. That's generally the safer choice, because `false` is final: `takeWhile` would stop taking, or `dropWhile` would stop dropping, just because of one bad event. Instead, they emit the error, and call `passes` for the next event as usual.
- **`distinct*` operators continue as if the bad event – and everything before it – never happened.** So, they always emit the next event after an error, without comparing it to anything.
  - **Why not compare the next event to the last good event?** Because there was a bad event in between. We can't compare it to anything, but the error itself is a sign that it was distinct from the good events around it – if it was functionally the same, it wouldn't have thrown.

#### Where we don't follow this yet

- **`scanLeft` on signals:** if `combine` throws while computing the initial value, there is no good `acc` to continue from, so all later updates result in an error too. (BUGS.md#33)


### Observables emit the errors that happen while they're starting

If an observable's `onStart` throws, the error should be emitted to its observers, not thrown from the `addObserver` that triggered the start.

#### Why

**Observables already have a standard way to report errors: emitting them.** An emitted error propagates to all the observables that depend on this one, just like events do, and the user can handle it with `recover` at whatever point downstream makes the most sense. Errors on start should work the same way. For example, if an `AjaxStream` request fails because of a network error, the stream emits that error. If the URL is invalid, the request fails earlier, while the stream is starting, but it's the same kind of problem for the user, so they should be able to handle it in the same way.

**If we threw the error instead, the user couldn't choose where to handle it.** Unlike with `recover`, they could only catch the error around the `addObserver` call that caused the observable to start, and that call could be in entirely unrelated code:

- It's whichever `addObserver` call happens to come first, either on this observable, or on any other that depends on it. So, it's hard to predict where the error would need to be caught.
- The code that makes that call often knows nothing about the observable that failed. For example, it could be Laminar mounting an element.

#### What this means for observables

- **Do anything that can throw in `onStart`, not in `onWillStart`.** Airstream only emits the errors from `onStart`, in a new transaction. Errors from `onWillStart` are thrown at whoever is starting the observable, so its observers don't find out about them.
- **If a signal needs to run user code in `onWillStart`** to [update its value](#observables-pull-parent-signal-values-on-restart), it should catch the error, and use it as its new value. But make sure that [the next update can clear the error](#operators-should-let-new-events-clear-previous-error-state).
- **Start the parents before doing anything that can throw.** If `onStart` throws before it calls `Protected.maybeStart` on a parent, that parent stays half-started: it doesn't work, but it [can't stop](#observables-cant-stop-until-theyre-fully-started) either, so it leaks.
- **In `onStop`, don't assume that `onStart` has succeeded.** `onStop` is [called even if `onStart` has thrown](#observables-cant-stop-until-theyre-fully-started), so it should clean up whatever `onStart` did before that, and not fail if the rest is missing. For example, if `onStart` creates a timer and then sends a request, `onStop` should still clear the timer if sending the request has failed.

The `onStart` errors are emitted in a new transaction. However, in rare cases, things can change before that transaction gets a chance to run:

- **The observable could lose all of its observers.** Then, there's nobody to emit the error to.
- **The observable could be stopped and started again.** Then, the error is from the previous run. The new run may well have succeeded, so emitting the old error now would be misleading.

So, in these cases, the error is reported as unhandled instead.

#### Where we don't follow this yet

- **Some errors are still thrown in `onWillStart`,** so they are thrown instead of emitted: from `shouldStart` of a [custom source](../README.md#custom-event-sources), from evaluating the promise in `EventStream.fromJsPromise`, or from the callback of `combineWithFn` on signals, when it's restarted. Usually, `addObserver` throws them, and the observer isn't added. (BUGS.md#69)
