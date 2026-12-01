# IF-X11 — the lifecycle of the `PENDING` weak-keyed patch table

```bash
bash tests/adversarial/pending-lifecycle/run.sh --strict
bash tests/adversarial/pending-lifecycle/run.sh --list-modes
bash tests/adversarial/pending-lifecycle/run.sh --strict --only ttl-expired
REBUILD=1 bash tests/adversarial/pending-lifecycle/run.sh --strict
bash tests/adversarial/pending-lifecycle/mutation-check.sh
```

One child JVM per row. A row declares its expected verdict in the probe: `green` rows must hold, `red` rows are
documented product observations (see §5) - `--strict` fails when a row disagrees with its declaration **in either
direction**, so a declared-red row that silently goes green is reported too (that would mean its documentation is
stale).

Exit: `0` every row matched, `1` a disagreement, `3` inconclusive, `2` usage error.

## 1. The premise

`InitFix.PENDING` is `synchronizedMap(new WeakHashMap<Class<?>, PendingPatch>())`: the **key** is weak. That says
nothing about the **value**. If anything reachable from a `PendingPatch` refers back to the host `Class` - or to its
`ClassLoader` - the key is pinned through the value and the class can never unload. `PendingPatch` being a record
without a `Class` field is not evidence: the reference can be indirect through any object the plan holds.

So this carrier does two independent things per reclamation path: it **walks the whole value graph** looking for
those edges, and it **runs a real GC experiment** on a disposable loader. Neither alone would be enough - the walk
cannot see inside opaque containers (`MethodHandle`, `ConcurrentHashMap` internals), and a GC run alone cannot tell
you *which* reference kept the class alive.

## 2. Audit of the value graph (`docs/adversarial/07-if-x11-pending-lifecycle.md` has the path list)

`PendingPatch(PatchPlan plan, byte[] bytes, long createdNanos, boolean twoPhase, Map<String,String> replayOwners)`,
walked exhaustively:

| branch | what it holds | can it reach the host `Class`/`ClassLoader`? |
|:--|:--|:--|
| `FieldPatchTask` | `String methodName/fieldName/batchMethodName`, `Set<String> dependencies`, `Set<FieldKey>` (two `String`s), booleans | no - strings only |
| `ConstantInitSpec.value` (`Object`) | produced by `InitFixPatchEmitter.decodeConstantInitSpec` / `decodeConstantPush`: boxed primitive, `String`, or `null` only | no - the decoder rejects anything else (`UNSUPPORTED_CONST`) |
| `PatchPlan.applyFields` -> `ReplayField.expected/bootstrapArgument/newRaw` (`Object`s) | `natural()` returns boxed primitives only, and the raw values come from `LdcInsnNode.cst` (Integer/Float/Long/Double/String, or ASM `Type`/`Handle`, which hold descriptor **strings**) | no |
| `ValueReplayTask` | strings + fingerprints | no |
| `FusedBatchGroup` | `String` + `int[]` | no |
| `bytes` | `byte[]` | no |
| `replayOwners` | `Map<String,String>` | no |

The runtime walk agrees: `indirect-graph` reports `graph.classEdges=none`, `graph.loaderEdges=none`,
`graph.hostInstanceEdges=none` over ~100 nodes of the live object graph (it follows instance state only - a static
field like `Byte.TYPE` is not part of an object's graph).

**One thing this audit does not cover, stated up front:** `RemoldAgent`'s own caches keyed by host (`bytecodeCache`
etc.) are outside `PendingPatch`, and the JVM itself keeps a `Class` alive while any of its instances, subclasses or
live `java.lang.reflect` objects exist. The GC rows below only claim what they measure: with the probe's references
dropped, the class and its loader are collected.

## 3. The two reclamation paths, judged separately

| path | trigger | correct outcome | row |
|:--|:--|:--|:--|
| class unload | host `Class`/`ClassLoader` unreachable | weak key cleared, entry gone; **no** `FieldLedger` entry (that ledger is weak-keyed too, so asking for one is wrong) | `weakkey-map-cleanup` |
| TTL expiry | host **alive**, `age > pendingTtlNanos` | patch dropped **and** every unwritten field booked into `FieldLedger` with an expiry reason so a later round can still find it | `ttl-expired` |

Mixing these into one "GC test" would make both unreadable: one expects a ledger entry and the other must not
have one.

**When does the sweep happen?** It is **lazy**, not a background timer: `cleanupStalePatches()` runs at the top of
`InitFix.transformNow` (i.e. on the next hotswap) and from the diagnostic entry `InitFix.sweepStalePatches()`.
`ttl-expired` proves this rather than asserting it from prose - after the sweep the table stays empty while the row
sleeps, so nothing repopulates it behind our back.

## 4. Rows

| row | judges | declared |
|:--|:--|:--|
| `indirect-graph` | IF-X11-01: value-graph edges to `Class`/`ClassLoader`/host instance, then both must be collectable | green |
| `weakkey-map-cleanup` | IF-X11-02: no live entry after the key is collected; no ledger debt expected for an unloaded host | green |
| `ttl-expired` | IF-X11-03: live host + expired TTL -> patch dropped, fields booked, reason names the expiry | green |
| `ttl-live-control` | IF-X11-04: default TTL sweeps nothing; the same host crosses the boundary under a controlled TTL (no random wait) | green |
| `redefine-failed` | IF-X11-05: immediate removal, one booking, second notification idempotent, dropped patch not applied later | green |
| `re-registration` | IF-X11-06: a second registration replaces the first - **declared semantics: the old debt must survive** | **red** |
| `concurrent-terminal` | IF-X11-07: sweep / failure / discard racing -> one outcome, one reason, no resurrection, no deadlock | green |
| `dual-loader` | IF-X11-08: same class name in two loaders; dropping one leaves the other's patch and debt alone | green |
| `no-registration-control` | de-trigger: nothing registered -> no patch, no debt, sweeping changes nothing | green |
| `unrelated-loader-control` | unrelated input: another loader's class must not appear in this host's patch or debt | green |

### IF-X11-06: the semantics, declared before the assertion

1. a second patch for the same `Class` **replaces** the first (not merged);
2. the first patch was never applied, so every field it would have written is still unwritten - replacing the entry
   must not erase that debt;
3. the replaced patch must never be applied later.

Point 2 is measured, and it fails: `InitFix.transformNow` starts with `PENDING.remove(host)` and re-plans against
the current class, so the old patch's fields are neither in the new plan (they already exist in the class, so they
are not in the new diff) nor in `FieldLedger` (they were never booked while pending). See §5.

## 5. The one product observation (red row, no fix applied here; outstanding debt, risk 38)

**Replacing a pending patch silently drops the debt of the patch it replaces.**

This is a product defect observation, **not** accepted behaviour: the three sibling terminal paths all book the debt,
only this one does not. It is registered as outstanding debt in `docs/status.md` risk 38, and this batch does not
touch `core/`.

- Observed: `re-registration` -> `rereg.ledgerAfterSecondRegistration = []` while `label` was never written and is
  no longer part of any future diff. The three other terminal paths (`cleanupStalePatches`, `afterRedefineFailed`,
  `discardPending`) all book the debt; this fourth path does not.
- Minimal fix proposal (not applied - this batch only measures): in `InitFix.transformNow`, before
  `PENDING.remove(host)`, keep the removed patch and, for every `plan().allTasks()` task with `replay() == false`,
  `ledgerPutIfAbsent(host, task.fieldName(), "previous pending patch replaced before apply")`. That mirrors
  `afterRedefineFailed` one-for-one and needs no new field on `PendingPatch`.
- Why it is not a test bug: the same code path books nothing even when the replaced patch had a non-empty task list,
  and the row's expectation (semantics point 2) is independent of the fixtures.

## 6. Mutation (two single-point kills)

`battle_mutation` refuses paths under `tests/`, so the two defects are injected at the probe's only contact with the
product and the rows must go red:

| mutation | injected | must go red on |
|:--|:--|:--|
| M1 | the sweep books nothing (simulating "TTL expired but the debt is forgotten") | `ttl-expired` |
| M2 | the sweep ignores the TTL and drops a still-live patch (premature cleanup) | `ttl-live-control` |

Both are restored byte for byte with a sha256 check. See `mutation-check.sh`.

## 7. What this carrier cannot say

- It does not prove that *no* other mechanism pins the class: `RemoldAgent`'s caches, `InstanceTracker`, live
  instances and any JIT/lambda artifacts are outside `PendingPatch`. The GC rows drop only the probe's own
  references and report what happened.
- The GC rows can end `INCONCLUSIVE`: if the class is not collected inside the budget (default 30 s,
  `-Dpending.gcBudgetMs`), that is a harness limitation, **not** a leak and **not** a pass.
- `reinitApplied` / `valueReplayApplied` / `replayOwners` clearing is only observed indirectly (through what the
  ledger reports afterwards); the `@RemoldReinit` and L1 paths need the `init_drift` properties and are out of scope.
- No instance-level behaviour is judged here (no `InstanceTracker` registration, no `applyPatch` on real instances
  beyond one allocated-without-constructor probe): that is IF-X06/IF-X06-BATCH territory.
