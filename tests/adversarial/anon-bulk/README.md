# LA-X02 — 100 similar anonymous classes, massively reordered

One child JVM per scenario and seed. The probe generates Java sources, compiles them with the **real javac in the
running JVM**, creates a live instance of every anonymous class, runs one round through the **real aligner plus a
real `redefineClasses` call**, and then asks every object that existed *before* the round to report its own
identity through its own business method.

```bash
bash tests/adversarial/anon-bulk/run.sh --strict          # every scenario, seeds 1, 7, 42
bash tests/adversarial/anon-bulk/run.sh --list-modes
bash tests/adversarial/anon-bulk/run.sh --only bulk-delete --seeds 3
REBUILD=1 bash tests/adversarial/anon-bulk/run.sh --strict
```

Exit codes: `0` every row held, `1` at least one row broke the oracle, `3` a row was inconclusive (missing
capability or a whole-host refusal), `2` usage error. Per-row logs land in `results/` (git ignored), one
`OBS <scenario>.<key> = <value>` line per reading.

## The one assertion

An instance that was created from anonymous class *k* must, after the round, either still run *k*'s old body (the
aligner refused to pair it — the fail-closed outcome) or run *k*'s own new body. It must **never** run another
class's body. The oracle reads `Probe.tag()` on the object and parses the identity the body itself returns; the
expected values come from the generated source, never from the aligner's own result (taking the aligner's map as
the expectation would make every mapping correct by construction — that mistake was made and measured here
before it was removed).

Physical names (`Host$17`), the aligner's `stats`, its `renameMap` and its log lines are diagnostics only. They
are printed to make the pipeline visible; they never decide a verdict.

## Scenarios

| scenario | shape | what it is for |
|:--|:--|:--|
| `bulk-reorder-t1` | 100 classes in one host method, identical structure, declar-ation order permuted, bodies untouched | a 100-way reorder must be resolved by identity, not by position |
| `bulk-reorder-modified` | the same, but ~30% of the bodies edited | a reorder must not be masked by identity matching; edited bodies lose their identity and are refused rather than guessed |
| `bulk-edit-distinct` | 100 classes whose topology signature is derived from their own identity, order permuted inside each host method, ~30% bodies edited | edited bodies *are* matchable when the structure carries evidence; old instances then run their own edited body |
| `bulk-delete` | the round drops 15 classes that have live instances | a dropped class must be left alone, never redefined with somebody else's bytes |
| `bulk-prepend` | the round inserts 10 new classes at the front, shifting every `Host$N` | new arrivals must not take a live class's slot |
| `bulk-multi-round` | three consecutive rounds, each permuted; objects from every generation stay reachable | expectations must survive repeated renumbering |
| `bulk-no-redefine` | de-trigger control: align, then stop before `redefineClasses` | without the round every instance must still report its old body |
| `bulk-irrelevant` | unrelated-input control: only an unrelated class is redefined | a redefine that has nothing to do with the host must not change any instance |

## Fixture coherence (why the generator looks like this)

Two properties have to hold at the same time, and each one is worthless without the other:

- **the body must differ per identity**, so a wrong pairing is observable (the body returns its own id);
- **the body must not differ per version** for the classes that are supposed to be matched, otherwise no class
  could ever be recognised by identity and every class would degrade to "ambiguous" (measured: with a
  `v=<version>` marker baked into every body, tier 1 matched 0 of 100 and the whole host was refused).

Comments in favour of a class also have to be *consistent* with what makes it identifiable: in `bulk-edit-distinct`
the topology signature is a function of the logical id, and the round only permutes inside a host method. A
position-derived signature was tried first; it told the aligner "structure says slot 3" while the business
identity said "class 40", the aligner followed the structure, and the probe reported 99 cross-pairings against a
correct alignment. That was the fixture's defect, not the product's.

## Controls and their teeth

- `bulk-no-redefine` and `bulk-irrelevant` both assert that every instance still reports its old body. If the
  oracle were satisfiable without a round, they would pass trivially — they exist to show that the
  `carryingNewBody` readings in the other scenarios come from the redefinition.
- The mutation check (see the battle report) rewrites the oracle to accept any body, and the scenarios must go
  red.
- The unrelated-class control also asserts that the *decoy* class really changed body (`decoy-v2`), so "nothing
  happened" cannot masquerade as "nothing broke".

## Measured limits of this probe

- **Flat, structurally identical anonymous classes cannot be re-identified after their body changes.** The
  product refuses them (whole-group refusal / orphan), which is the safe outcome and is why
  `bulk-reorder-modified` reports orphans instead of pairings. This probe therefore demonstrates identity
  preservation for edited bodies only in `bulk-edit-distinct`, where the structure actually carries evidence.
- **`MAX_ANON_PER_HOST = 128`** bounds the fixture: 100 classes plus their nested anonymous children would
  exceed it (measured: a 300-class host was refused outright). `bulk-edit-distinct` uses lambdas — which create
  invokedynamic sites, not classes — so it stays at exactly 100 classes.
- **Not covered:** anonymous classes in instance (non-static) methods with captured outer state, anonymous
  classes nested inside other anonymous classes as the *permuted* set, interfaces/enums as hosts, and Kotlin
  anonymous objects. Each of those changes the field table or the enclosing-method attribute and deserves its
  own scenario.
- The round is driven through `AnonClassAligner.align` plus `Instrumentation.redefineClasses`, i.e. the same two
  calls production makes, but not through the file watcher, the debounce window or `InitFix` patching. Nothing
  here adds fields, so no instance patch is involved.
