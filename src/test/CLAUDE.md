# Tests

## Always label tests that expect undesirable behaviour

If a test expects behaviour that we don't actually want, say so. Otherwise, it looks like that behaviour is intended. If the test fails, the label should be in the test output, so a comment alone is not enough.

- If the whole test is about that behaviour, start its name with a label:
  - `[known limitation]` if we accept this behaviour, e.g. because fixing it is too complex.
  - `[known bug]` if we want to fix it. Also add a `#TODO[Bug]` comment.
- If only some assertions are affected, don't label the whole test. Wrap just those assertions in `withClue`, with the same label. Don't split the test only for this.
- If only some variants of a parameterized test are affected, only label those, so that the label doesn't show up when intended behaviour fails.
- Add a comment above the test or assertion: what should ideally happen, and why it doesn't.
- When you fix the bug or limitation, update the test, and remove the label and the comments.

```scala
// Ideally, `obs2` would get `1`, because `obs1` didn't. But starting and stopping the
// stream is the simplest way to reset it, and that uses up its only event.
it("[known limitation] observer removes itself on its first value, one-time event is lost") {
```

```scala
// If the parent is a signal, `obs2` would ideally not get 2 twice. But it was added
// while `switched` was emitting 2.
parent.set(signalB)
withClue(if (isStream) "" else "[known limitation] ") {
  assert(log.flush() == (if (isStream) "obs2: 2" else "obs2: 2, obs2: 2"))
}
```
