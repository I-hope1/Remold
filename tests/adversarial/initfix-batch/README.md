# IF-X06-BATCH — the batch instance scan under many hosts

```bash
bash tests/adversarial/initfix-batch/run.sh --strict      # 10 scenarios, 3 fixed seeds (2 for the concurrent pair)
bash tests/adversarial/initfix-batch/run.sh --list-modes
bash tests/adversarial/initfix-batch/run.sh --strict --only static-32
SEED=7 bash tests/adversarial/initfix-batch/run.sh --strict
REBUILD=1 bash tests/adversarial/initfix-batch/run.sh --strict     # rebuild :core:shadowJar first
```

One real JBR child JVM per scenario and seed. Exit `0` all rows held, `1` a row failed, `3` a row was
inconclusive, `2` usage error. Per-row logs, `hs_err` files and `summary.tsv` land in `results/` (git ignored).

## Which entry point this probe calls, and why that is the batch branch

`remold.util.LibTool#getInstancesBatch(Class[], long[])` — the diagnostic overload that also returns native
segment timings. Its body (read at `core/src/remold/util/LibTool.java`) is:

- `K == 1` → the single-class path (no batch);
- `K > 1` and `batchScanSupported` → `nGetInstancesBatch(chunk, timings)` in a loop of
  `BATCH_TARGET_LIMIT = 16` targets per chunk: **one `IterateThroughHeap` per chunk**, with a class-bitmask tag
  per target;
- if the native symbol is missing → it silently falls back to one `getInstances` per class.

That fallback is exactly the thing a probe could mistake for coverage, so the probe **measures which branch ran**
instead of trusting the call:

- `LibTool.batchScanIsNative()` must be true, otherwise the run is `INCONCLUSIVE` (a per-class fallback would prove
  nothing about the batch path);
- `LibTool.heapWalkCount()` is a native counter of real heap walks, so the probe asserts **1 walk for 8 targets, 1
  for 16, and 2 for 32** (`ceil(K/16)`), and `timings[1]` (the `iterate` segment) must be non-zero;
- the `unbatched-control` scenario performs the per-class loop the batch entry replaces and asserts **8 walks for 8
  targets**. That row is what makes "we are on the batch branch" a measurement: a silent degradation to the
  per-class path would show 8/8/8 walks and fail the first two rows.

## The oracle

Nothing the scan returns is used to build the expectation. The probe records every object it constructs in a
ledger — strong reference, owning host, business id (`kind` + `id` on the object itself) — and at the end compares
the scan output against that ledger with **reference identity (`==`) only**; `equals`, `hashCode`, `getClass()`
and `toString` are never used to decide a PASS.

Per host the probe prints `expected / actual / missing / duplicate / foreign` and asserts:

| rule | meaning |
|:--|:--|
| missing = 0 | every ledgered object for this host is in this host's slot |
| duplicate = 0 | no object appears twice in a slot (identity `IdentityHashMap` per slot) |
| foreign = 0 | every returned object is ledgered **and** belongs to this host |
| shared = 0 | no object is reported by two different host slots |

Instance counts differ per host on purpose (`1 + (h*7 + seed) % 5`, plus 10 extra on host 0): equal counts would
let a cross-host swap of two same-sized slots look correct.

## Scenarios

| scenario | what it is for |
|:--|:--|
| `static-8` / `static-16` / `static-32` | the same experiment at 8, 16 (exactly the chunk limit) and 32 (two chunks) hosts |
| `zero-host` | every third host has **no** instances; its slot must be empty and the others unaffected |
| `unrelated` | hosts 8..11 are instantiated but never passed as targets; nothing outside the ledger may appear |
| `dual-loader` | the same class name defined by **two loaders** in one batch; neither may collect the other's objects |
| `concurrent-8` / `concurrent-32` | instances are published by one thread per host while the batch scan runs |
| `unbatched-control` | per-class loop: 8 walks, and it must still classify correctly (the batch result is compared to the same ledger) |
| `no-scan-control` | de-trigger: build the heap, never scan; 0 walks, so a later green cannot come from an earlier traversal |

Static collection and concurrent publication are **separate rows with separate verdicts**: "classifies a stable
heap" and "sees objects published mid-scan" have different failure modes and one green must not hide the other.

### What the concurrent rows can and cannot claim

Two claims are decidable and asserted:

1. objects published **before** the scan started are all collected, exactly once, in their own host's slot (the
   migration promise — the probe waits for all creator threads to be running, then publishes nothing itself, so
   the pre-scan cohort is stable);
2. for everything the scan *does* return: no phantom (it is ledgered), no duplicate, no cross-host placement,
   even though the heap was changing underneath.

Not claimed: that an object created **during** the traversal must appear in that same traversal's result. Whether
a one-pass heap walk sees an object allocated after it passed that region is a property of the traversal, not of
the classification, so the probe counts those objects (`collectedFromDuringScanCohort`) instead of asserting them.

## Controls and their teeth

- `unbatched-control` proves the walk counter can distinguish the two paths (8 vs 1), so "0 errors" cannot come
  from "the scan never ran the batch path".
- `no-scan-control` proves the walk counter starts at 0 and that the fixtures are readable without any scan.
- `mutation-check.sh` injects the two defects that matter at the probe's single contact point with the product:
  dropping one collected object (must go red on `missing`) and reporting one twice (must go red on `duplicate`).
  Both are killed; the script restores the source with a sha256 check.

## Not covered

- `hasLiveInstancesBatch` (the existence probe with `BATCH_LIVENESS_TARGET_LIMIT = 1024`) — a different entry with
  different semantics (no materialised snapshot); it deserves its own rows.
- Subclass/multi-target polymorphism (`Sub extends Base` both in one batch: one object in two slots) — the batch
  contract explicitly allows that, and this probe only uses unrelated leaf classes, so the union-tag path is not
  exercised.
- Arrays, hidden classes and lambdas as targets; `MAX_ANON_PER_HOST`-scale class counts; multiple chunks *with*
  concurrency at each boundary.
- The InitFix pipeline on top of the snapshot (Stage A/B/C, `InitFix` patching): this probe judges the collection
  step, not what a patch then does with the collected instances.
