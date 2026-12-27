# Principles for observables

How we want observables to behave, for anyone working on Airstream, or writing custom observables.

- [Observables should not get stuck in a failed state](#observables-should-not-get-stuck-in-a-failed-state)
- [Lazy observables only look at their parent when someone looks at them](#lazy-observables-only-look-at-their-parent-when-someone-looks-at-them)
- [Switching starts the next observable before stopping the previous one](#switching-starts-the-next-observable-before-stopping-the-previous-one)

## Observables should not get stuck in a failed state

**One bad event should result in one error, not break the observable forever.** After an error, the observable should be able to process the next event normally.

Errors are a normal part of Airstream: an observable can emit an error, and then keep emitting events. This is only useful if the observable actually recovers. If it doesn't, the user has to restart it, or even reload the page, and `recover` doesn't help, because the good events never reach it.

### Example: `distinctBy`

```scala
users.distinctBy(_.address.city)
```

Suppose that `address` can be `null`, and so getting the `city` throws an exception. `distinctBy` gets the key of both the previous and the next event to compare them, so it needs to remember the previous event.

Before v18.0.0, `distinctBy` only updated the remembered event if the comparison succeeded:

| Parent emits | `distinctBy` did | Remembered event |
|---|---|---|
| Alice, no address | Emitted Alice, there was nothing to compare to | Alice |
| Bob, Paris | Failed: can't get **Alice's** city | Alice |
| Carol, London | Failed: can't get **Alice's** city | Alice |
| … | Failed, and so on, forever | Alice |

There was nothing wrong with Bob and Carol, but because of Alice, they were never emitted. This was a bug, and it's fixed in v18.0.0. Now, the error is emitted, and it replaces the remembered event:

| Parent emits | `distinctBy` emits | Remembered event |
|---|---|---|
| Alice, no address | Alice, there's nothing to compare to | Alice |
| Bob, Paris | Error: can't get Alice's city | Error |
| Carol, London | Carol, because an event is always distinct from an error | Carol |
| Dave, London | Nothing, same city as Carol | Carol |

This is also how `distinctBy` treats errors that come from its parent, so it doesn't matter where the error happened.

### What this means for operators

If an operator remembers anything between events, think about what it should remember after an error. It must not keep the state that caused the error if it would cause the same error again.

- **`distinct*`** treats any event after the error as distinct from it, see above. This includes `distinctTry` and `distinctErrors`. Their callbacks can compare errors, but after a callback throws, it isn't called for the next event. Otherwise, a callback like `_.get == _.get` would throw again on the previous error, and never recover.
- **`scanLeft`** remembers the last good value, and uses it to process the next event. But see below.
- **`takeWhile`** and **`dropWhile`** don't change their state: they keep taking or dropping, and check the next event as usual.

### Where we don't follow this yet

This is what we aim for, but some operators may not satisfy it, because it's impossible, or because we haven't improved them yet.

- **`scanLeft` on signals:** if its callback throws while computing the initial value, there is no good value to continue from, so all later updates result in an error too. (BUGS.md#33)

## Lazy observables only look at their parent when someone looks at them

**While nobody is looking at a lazy observable, it ignores its parent's updates.** There are two ways to look:

- **Subscribe to it:** while it has observers, it sees every update.
- **Read it with `now()` or `tryNow()`:** without observers, each read checks the parent's current value, once. Whatever other values the parent had since the last read are gone.

This applies to strict signals derived from other strict signals (`LazyStrictSignal`), and to lazy derived Vars (`LazyDerivedVar`), for example the results of `zoomLazy`, `bimap` and `distinct*` on a Var.

### Why

To see every update without having observers of its own, such an observable would need to subscribe to its parent. Then the parent would keep a reference to it, and someone would have to end that subscription, or it would leak memory. That's why this would require an `Owner`.

Lazy observables don't subscribe to anything until they get observers, so you can create them anywhere without an `Owner`, and they're garbage collected as usual. Missing the updates that happen while nobody is looking is the price of that. This is intended, not a bug.

### What this means for operators

For operators like `map`, the current value only depends on the parent's current value, so missing the values in between makes no difference to what `now()` returns. For operators that remember something, it can:

```scala
val source = Var(User(id = 1, name = "a"))
val user = source.distinctBy(_.id)
user.now() // User(1, "a")

source.set(User(id = 2, name = "b")) // nobody is looking at `user`
source.set(User(id = 1, name = "c"))
user.now() // still User(1, "a")
```

`user` never saw the id `2`, so as far as it knows, the id did not change. If it had observers, it would have seen both updates, and its value would now be `User(1, "c")`.

Similarly, `scanLeft` on a strict signal without observers only processes the values that the parent had when you read it.

If you need an observable to see every update, make sure that it has observers.

## Switching starts the next observable before stopping the previous one

**When `flatMapSwitch` or `flattenSwitch` switches from A to B, it starts B before it stops A.** This is called make-before-break. If A and B both depend on C, C keeps running during the switch, even if nobody else observes it.

### Why

Stopping and restarting C is not just wasteful, the user can notice it: C could send its network request again, reconnect its websocket, or lose its state. But from the user's point of view, C was needed the whole time, so nothing should happen to it.

```scala
val prices: Signal[Prices] = ??? // opens a websocket when it's started
val shown = isDetailed.signal.flatMapSwitch {
  if (_) prices.map(renderDetails) else prices.map(renderSummary)
}
```

When `isDetailed` changes, `prices` should stay connected.

### What this means for operators

- **A should keep running until B has started, but no longer than that.** It should also stop if the switch is aborted, e.g. because the operator itself is stopped in the meantime.
- **Once the parent has switched from A to B, the operator should not emit A's events anymore,** even though A is still running.
- **If the parent switches several times before the operator has switched,** A should keep running until the switch to the latest observable. The ones in between should never start.
- **This is only about switching while running.** While the operator is stopped, there's nothing to keep running, and when it's restarted, it should only start one observable. If the parent is a signal, that's its latest one. If the parent is a stream, the operator missed its events, so it continues with A.
- **Errors are different:** if the parent emits an error, there is no B to switch to, so A stops, and C too, if nobody else needs it.

### What it costs

If A and B are signals, B is derived from A, and A is itself switching at the same time, then B starts while A still has its old value. So the operator can emit a value based on that first, and then the right one. We accept this, because restarting common ancestors would be worse. (BUGS.md#61)

### Where we don't follow this yet

- **`signal.flatMapSwitch(stream)`:** if the parent switches while the operator is stopped, then A is also briefly started when the operator is restarted. (BUGS.md#23)
- **`flatMapSwitch` into streams:** if A is the parent itself, its event that caused the switch to B is still emitted. (BUGS.md#43)
- **`flatMapSwitch` into signals:** if a switch fails halfway, e.g. because of `Transaction.maxDepth`, A never stops. (BUGS.md#61)
