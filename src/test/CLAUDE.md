# Tests

## Always label tests that expect undesirable behaviour

If a test expects behaviour that we don't actually want, say so. Otherwise, it looks like that behaviour is intended.

- Start the test's name with a label:
  - `[known limitation]` if we accept this behaviour, e.g. because fixing it is too complex.
  - `[known bug]` if we want to fix it. Also add a `#TODO[Bug]` comment.
- Add a comment above the test: what should ideally happen, and why it doesn't.
- If only a part of the test is affected, don't label the whole test. Add a comment next to that assertion instead.
- When you fix the bug or limitation, update the test, and remove the label and the comments.

```scala
// Ideally, `obs2` would get `1`, because `obs1` didn't. But starting and stopping the
// stream is the simplest way to reset it, and that uses up its only event.
it("[known limitation] observer removes itself on its first value, one-time event is lost") {
```
