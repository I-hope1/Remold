# risk41 — a minimal real LaunchWrapper platform for the synthetic-inner-class gate

R41A traced why the production gate (`MixinInnerClassHotSwap.redefineSyntheticSafely`) never runs on a bare JVM:
`findLoadedClass` returns `null` at `:248`, so the `live != null` half of the gate is unreachable. This carrier
tries to make it reachable with a **real** platform instead of a shim.

## What is real here

| Component | Version / source | How it is used |
|:--|:--|:--|
| `LaunchClassLoader` | `launchwrapper-1.12.jar` (33 KB, sha256 `57f402b626d16cc2705bf2a37add7adbb074f0ca3b3102fa6e23aa303dae682f`, `libraries.minecraft.net`, downloaded to `/tmp`) | it is the loader that defines the fixture classes |
| `MixinServiceLaunchWrapper` | `mixin-0.8.5.jar` (Gradle cache, same artifact `plugin-mixin` compiles against) | the real Mixin host service, selected by Mixin itself |
| `MixinTweaker` | `mixin-0.8.5.jar` | the real tweaker a LaunchWrapper launch would run |
| `IMixinTransformer` / config | `mixin-0.8.5.jar` + `src/mxat/r41/r41.mixins.json` | real weaving, real `InnerClassGenerator` |

Nothing in this carrier calls `defineClass`, fakes a transformer, stubs `Instrumentation`, or hand-writes synthetic
class bytes. The fixture classes are reachable **only** through the platform loader (`src/…/app`, `src/…/mixin` are
compiled to a jar that is not on the application class path).

## Rows

| Row | What it reads |
|:--|:--|
| `platform` | loader/service/tweaker identity, registered transformers, Mixin's own config discovery |
| `main` | R7 business result, R8 generated class names, R1 two independent chains, R2 loader rank, R3 source, R4 registry, R5 gate result |
| `counter-a` | a same-named copy on the system loader must never win `ClassCopySelector.pickNamed` |
| `counter-b` | a name the platform never resolved is reported as `notLoaded`, with no `live{…}` line |
| `counter-c` | registered in the Mixin registry but never defined by the JVM (the shape every earlier carrier had) |

## Running

```bash
./tests/adversarial/risk41/run.sh                    # all rows
./tests/adversarial/risk41/run.sh --only counter-c   # one row
```

Exit codes: `0` the premise held and every reading matched · `4` the premise did **not** hold (`INCONCLUSIVE…`) ·
`1` a reading contradicted the premise. The jar is downloaded into `${R41B_DIR:-/tmp/r41b}` and never committed.

Readings for this round, including the exact point where the premise currently stops holding, are in
[`docs/adversarial/32-risk41-platform-reachable.md`](../../../docs/adversarial/32-risk41-platform-reachable.md).
