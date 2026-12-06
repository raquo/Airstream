# Browser benchmarking: Splittable findUpdate (WIP)

Compares the default, `map`-based `Splittable.findUpdate` / `findUpdateByIndex` (what every collection used before) with the specialized implementations, in real browsers, using the production (`fullLinkJS`) build. Adapted from Laminar's `wip/benchmarking` setup. See the "Lessons" section of its README.

## Usage

```bash
wip/benchmarking/build.sh
```

```bash
python3 -I wip/benchmarking/serve.py
```

Then open `http://127.0.0.1:8766/bench.html`, click the button, and keep the tab in front until the status line says "Done" (about 40 seconds). Check the user agent, `crossOriginIsolated: true` and the timer step (5 µs in Chrome, 20 µs in Firefox) at the top. "Copy results as JSON" copies the results with that environment info.

## Files

- `BenchEntry.scala`: the entry point (`object TmpBench`). `build.sh` copies it into `src/main/scala` for one build, then deletes it. `benchStart(coll, size, op, pos, variantA, variantB)` sets up one scenario and returns `{ run(variantIndex, units): ms }`.
  - Variant "old" wraps a built-in Splittable but keeps the trait's default `findUpdate` / `findUpdateByIndex`. Variant "new" is the built-in Splittable itself. Variant "updated" is plain `indexWhere` + `updated` for `mutable.Buffer`, kept as a control row: it's why BufferSplittable uses `clone` + `update` instead.
  - Each variant has its own copy of the data. Each call's output is the next call's input, like consecutive updates of a Var, and the new item alternates between two values so that every match changes the collection.
- `web/bench.html`: the page. The scenarios are in the config block at the top of its script.
- `serve.py`: serves `web/` with cross-origin isolation headers, for a fine `performance.now()`.

## How it measures

- **No DOM:** this is pure computation, so there is no refresh-tick or accessibility interference, unlike Laminar's DOM benchmarks.
- **Calibration:** per scenario, the units per segment double until the slower variant's segment takes at least 2× the target (4 ms), then scale down to the target. With a 5–20 µs timer step, rounding is at most 0.5% per segment.
- **Warm-up:** two calibration rounds over all scenarios before any measurement, so that every scenario is measured with the JIT in the same, mixed state. Shared call sites, like the default `findUpdate`'s `map` call, see every collection type, as they would in an app that uses several.
- **Paired, interleaved segments:** each pair times A and B back to back, alternating the order (AB, BA, ...), and records the ratio B / A. Drift over time cancels out within a pair. There are 12 pairs per scenario per pass, and 2 passes, the second in reverse scenario order.
- **Statistics:** the median time per call for each variant, and the median of the per-pair ratios with the 25th–75th percentile range. A row is green or red only if that whole range is below or above 1.
- **Controls:** A/A rows (old vs old) show the noise floor: within about ±1–3% in Chrome and Firefox.
- **Sink:** results go to `TmpBench.sink`, so that the optimizer can't remove the work.

## Caveats learned

- **Compare within a run, not across runs.** The B/A ratios within one run were precise (25–75% range of a few %), but absolute times shifted by up to 20% between builds, and one implementation was bimodal in Chrome: 2× slower on some page loads than on others, while the other variants stayed put. Repeat each browser at least twice before trusting a close call.
- **Shared code changes speed with the bundle.** The default `findUpdate` is shared by all collections, so its speed depends on which collection types it sees.
- **The built-in Claude browser pane is not a substitute for real browsers:** its Chromium version and results differed from desktop Chrome.

## Results (Dec 2026, Chrome 158 (2 runs) and Firefox 162 (3 runs))

Measured after limiting the Buffer specialization to exact `ArrayBuffer` and switching `jsArrayUpdated` to `JsArray`. Almost every scenario was faster with the specialized implementations. The smallest gains are when the match is near the end:

- ArrayBuffer (as Buffer or as collection.Seq): about 1.2–7.5× faster. The exact-class check and the `SeqSplittable` routing cost nothing measurable.
- JsArray: about 1.8–40× faster.
- Vector: 1.2–150× faster (`findUpdateByIndex` and early matches gain the most). Exception: in one of three Firefox runs, the last-item and no-match rows were within noise at sizes 10–100 and 5–6% slower at size 1000, while the other two Firefox runs had them 15–35% faster. Likely the same page-load bimodality as noted in the caveats.
- List: big gains for early matches and no match. With the match at the last item, Chrome ranged from 12% faster to neutral (size 1000), and Firefox was 11–29% slower (sizes 10–1000).

Alternatives that were measured and rejected:

- `indexWhere` on indexed sequences (via an iterator): up to 50% slower than `map` → index loop with `apply` instead. Vector's own iterator in our loop was also slower than `apply` at small sizes.
- Generic `updated` for Buffer / collection.Seq of ArrayBuffer: 2.4–3.9× slower than `clone` + `update`.
- For List, one-pass versions that build the prefix in a `js.Array`, a self-grown Scala array, or a reversed list: the `js.Array` one was 1.4–1.9× faster than `indexWhere` + `List.updated` in Firefox, but bimodal in Chrome (sometimes 1.8× slower). The others lost in at least one browser. We kept `indexWhere` + `List.updated` for its consistency.
- For immutable.ArraySeq of objects, working on the raw array with `clone` was 2–50× faster, but it needed `AnyRef` casts and a runtime class check to stay safe (a covariant `ArraySeq[Animal]` can be backed by a `Dog[]`, which rejects a `Cat`). We dropped it: ArraySeq uses the default implementation.
