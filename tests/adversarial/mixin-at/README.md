# MX-X02 — `@At` injection point change (RETURN → HEAD) under a real Mixin weave

```bash
bash tests/adversarial/mixin-at/run.sh --strict
bash tests/adversarial/mixin-at/run.sh --list-modes
bash tests/adversarial/mixin-at/run.sh --only at-changed-body-same
bash tests/adversarial/mixin-at/mutation-check.sh
```

## Why a host service was the blocker

`@At` is parsed inside Mixin's own `MixinTransformer`. A carrier that hand-rolls the injection (as
`MixinCompatibilityTest.weaveMixinInjectHook` does) never reads the annotation, so it reports the same result for
`HEAD`, `RETURN` and nonsense alike — it cannot judge this batch's subject.

`mixin-0.8.5.jar` ships only two `IMixinService` implementations, `MixinServiceLaunchWrapper` and
`MixinServiceModLauncher`, and both need their launch platform to construct. In a plain JVM `MixinBootstrap.init()`
therefore throws `ServiceNotAvailableError`, no transformer exists, and there is no `@At` parser at all. That is what
`src/mxat/` fixes, in this carrier, without touching `core/`, `plugin-mixin/` or `tests/build.gradle`.

## The shim: what had to be implemented (each item measured, in order)

`src/mxat/TestMixinService.java` extends `MixinServiceAbstract` and is registered through
`b/probe/META-INF/services/org.spongepowered.asm.service.IMixinService` (the probe output directory is on the child
JVM's classpath; nothing else in the repo sees it).

| member | what it does here | note measured the hard way |
|:--|:--|:--|
| `getName()` | `mxat-test` | shown in Mixin's banner, so the shim is visibly the live service |
| `isValid()` | true only if `-Dmxat.resources` points at a readable directory | a shim that claims validity with nothing to serve turns every later failure into a fake Mixin bug |
| `getClassProvider()` | `Class.forName(name, init, this service's loader)` | `findAgentClass` delegates; the loader is the carrier's own classpath, which is where the fixtures live |
| `getBytecodeProvider()` | reads `<resources>/<internal name>.class`, else the classpath | this is the file Mixin re-reads after a hot swap, so the hot-swap row rewrites exactly this file |
| `getTransformerProvider()` | empty legacy-transformer list, `addTransformerExclusion` no-op | the engine's own `MixinTransformer` is installed by the carrier, not by this provider |
| `getClassTracker()` | `isClassLoaded` answered from what this service actually loaded | no guessing: an unknown class is "not loaded" |
| `getAuditTrail()` | `null` | Mixin 0.8.5 null-checks it; no failure observed |
| `getPlatformAgents()` | empty list | — |
| `getPrimaryContainer()` | non-null stub `TestContainerHandle` | **`null` kills bootstrap**: `MixinPlatformManager.addNestedContainers` dereferences it without a null check (`Cannot invoke IContainerHandle.getNestedContainers() because "handle" is null`) |
| `getResourceAsStream(String)` | resources dir first, then classpath | serves `mxat.mixins.json`; Mixin reads configs only through the service |

Two things that are **not** on that list but were still required, each found by a named failure:

| missing piece | symptom | fix |
|:--|:--|:--|
| `org.spongepowered.asm.service.IGlobalPropertyService` | `ServiceNotAvailableError: No mixin global property service is available` | `src/mxat/TestGlobalPropertyService.java` + its own services file. `IPropertyKey` is a **bare marker interface** (no `getName()`), so keys are recognised by `instanceof` on our own key type |
| `asm-commons` on the classpath | `NoClassDefFoundError: org/objectweb/asm/commons/ClassRemapper` inside `DefaultExtensions.create` (i.e. inside `MixinTransformer.<init>`) | `run.sh` resolves `asm-commons-9*.jar` next to the other ASM jars |

### Installing the transformer

`MixinTransformer` is package-private with a package-private no-arg constructor, so the carrier cannot `new` it; it
is created reflectively and installed with the **public** `MixinEnvironment.setActiveTransformer(...)` — the same call a
launch platform makes. `-Dmxat.mixinConsoleLog=true` swaps Mixin's silent default logger for
`LoggerAdapterConsole`; without it a refused config is completely silent (see the next list).

## Config and fixture traps (all measured, all silent by default)

| trap | symptom | what this carrier does |
|:--|:--|:--|
| config has no `minVersion` | Mixin writes one ERROR line and **rejects the whole config**: every weave then returns the input bytes unchanged | `"minVersion": "0.8"` in `mxat.mixins.json` |
| config added to the **default** environment | the pending list Mixin actually selects for stays empty: `Preparing mixins for MixinEnvironment[PREINIT]`, no config selected, no mixin applied | add the config to `MixinEnvironment.getCurrentEnvironment()` (PREINIT right after bootstrap) |
| target class inside the declared mixin package | `IllegalClassLoadError: mxat.Target is in a defined mixin package mxat.* owned by mxat.mixins.json and cannot be referenced directly` | target lives in `mxat.app`, mixin + `"package"` in `mxat.mixin` |
| class file version above Mixin's maximum | `Class version 65 required is higher than the class version supported by the current version of Mixin (JAVA_13 supports class version 57)` | fixtures compile with `--release 13`; config declares `JAVA_13` |
| no side detected | `Mixin environment was unable to detect the current side, sided mixins will not be applied` (warning only) | harmless here (the fixtures are not sided); a sided mixin would need `getSideName()`/a platform agent |

## What the carrier judges

One child JVM per row, JBR with `-XX:+AllowEnhancedClassRedefinition`, the carrier's own `mxat.AgentMain` premain agent
(for `Instrumentation` only), a 180 s bound, and the row's own class directory first on the classpath.

Weaving goes through the **production** entry — `remold.mixin.MixinReWeaver.reweave("mxat.app.Target", sourceBytes)` —
and the result is applied with `Instrumentation.redefineClasses`, which is exactly what `MixinHotSwap` does. A hot swap
is: rewrite the mixin class file in the service's resource root, refresh Mixin's parsed copy with
`IMixinTransformer.reload("mxat.mixin.TargetMixin", node)`, then re-weave and redefine the target.

The oracle is the target's own trace. The target appends `enter`/`body`/`exit`; the handler appends
`handler@<position>`. Nothing from the re-weaver (no counter, no log line) is used.

| row | declared | what it asserts |
|:--|:--|:--|
| `host-service` | green | the live service is the shim, it reports itself valid, and Mixin's own transformer is installed |
| `at-changed-body-same` | green | v1 trace `enter;body;exit;handler@RETURN;` → after the swap to `@At("HEAD")` `handler@HEAD;enter;body;exit;`; the handler runs **exactly once** per call; `handler@RETURN` is gone; the body value is unchanged (`v1`/`v1`), so only the position moved |
| `body-changed-at-same` | green | body edited (`v1`→`v2`) with the `@At` untouched: the value changes, the position stays `RETURN` — separates "body changed" from "injection point changed" |
| `no-hotswap` | green | without the swap the trace cannot change and is still `RETURN`, so the row above has something real to move |
| `no-mixin-control` | green | no config at all: handler count `0` and the target still runs its own body — a zero is distinguishable from "never woven" |

**Exit codes**: `0` every row matched its declaration, `1` a disagreement, `3` harness problem (missing JBR,
dependency, or a probe/fixture that does not compile). `--strict` makes the exit code the gate.

### Mutation check

`mutation-check.sh` kills two single-point mutations, both of which keep the *test* honest rather than the product:

| mutation | expected | measured |
|:--|:--|:--|
| M1 skip `IMixinTransformer.reload` (Mixin keeps the cached v1 mixin) | the second weave still injects at `RETURN` | row RED, exit 1 |
| M2 skip the second `redefineClasses` (woven bytes thrown away) | the loaded class keeps the v1 injection | row RED, exit 1 |
| control | untouched tree | green |

Nothing under `core/` or `plugin-mixin/` is mutated: the production path is the system under test, so weakening it
would prove nothing about whether this carrier can see an `@At` change.

## What this carrier still cannot say

- It judges **one** injection point change (`RETURN` → `HEAD`) on a **non-sided**, non-refmapped mixin with
  `defaultRequire: 1`. Other selectors (`@At(value="INVOKE", target=...)`, `@At("TAIL")`), multi-handler cases and
  obfuscation mappings are not covered.
- The hot swap is driven by `reweave` + `reload` + `redefineClasses` directly; it does not run the debounce/trigger
  layer (`MixinHotSwap.flushPendingTargets`) or the agent's patch pipeline around it.
- The side-detection warning above means a `@Side`-restricted mixin would be skipped silently here.
- No product defect is claimed and no product file was modified.
