# MX-X02 — `@At` injection point change (RETURN → HEAD)

```bash
bash tests/adversarial/mixin-at/run.sh --strict
bash tests/adversarial/mixin-at/run.sh --list-modes
bash tests/adversarial/mixin-at/run.sh --only host-service
bash tests/adversarial/mixin-at/mutation-check.sh
```

## What this carrier found, before anything else

**Real Mixin 0.8.5 cannot bootstrap in this offline environment.** Measured, not assumed:

```
MixinBootstrap.init()
  -> ServiceNotAvailableError: No mixin host service is available. Services:  and 2 other invalid services.
ServiceLoader<IMixinService>
  -> ServiceConfigurationError: MixinServiceLaunchWrapper Unable to get public no-arg constructor
```

The two services shipped in `mixin-0.8.5.jar` are `MixinServiceLaunchWrapper` and `MixinServiceModLauncher`. Both require
a launch platform (LaunchWrapper / ModLauncher) to construct, so in a plain JVM there is **no** `IMixinService`, no
`MixinTransformer`, and therefore **no `@At` parser at all**.

This matters because `@At` is read inside that transformer. A carrier that "injects" with hand-written ASM (like
`MixinCompatibilityTest.weaveMixinInjectHook`) never looks at the annotation value, so it would report success for
`@At("HEAD")`, `@At("RETURN")` and `@At("NOPE")` alike — it cannot measure this batch's subject. That approach is
therefore explicitly **not used here**.

## What the carrier does instead

Tier A (`host-service`) measures the precondition and asserts the *named* blocker, so the day someone supplies a host
service this row flips and demands the real judgement:

| row | declared today | meaning |
|:--|:--|:--|
| `host-service` | **green** | the absence of a Mixin host service is the measured, named blocker (or, if one appears, that a transformer is live) |
| `at-changed-body-same` | **inconclusive** | `--strict` requires the declaration, so this row can never quietly pass |
| `body-changed-at-same` | **inconclusive** | same |
| `no-hotswap` | **inconclusive** | same |
| `no-mixin-control` | **inconclusive** | same |

`--strict` fails when a row disagrees with its declaration **in either direction**: if a host service appears and the
Tier B rows still return INCONCLUSIVE, the gate goes red and forces the real implementation instead of letting a stale
declaration rot.

**Exit codes**: `0` every row matched its declaration, `1` a disagreement, `3` harness problem (no JBR / compile).

## What is needed to unblock Tier B

The requirement is one class and one registration, and the surface is small — `MixinServiceAbstract` leaves only these
abstract members (found by letting the compiler list them):

- `getName()`, `isValid()`
- `getResourceAsStream(String)`
- `getPrimaryContainer()`
- `getClassProvider()` — must be able to **define** the transformer's own classes into a loader Mixin can see

plus `META-INF/services/org.spongepowered.asm.service.IMixinService` naming it. `MixinServiceAbstract` supplies the
rest (transformer provider, mixin config handling, `MixinEnvironment` wiring), which is why the neoforge probe can
drive `MixinEnvironment.addConfiguration` there: that environment ships such a service.

Once that exists, Tier B is:

1. weave target v1 with a `@Mixin` using `@Inject(at = @At("RETURN"))` through the **production** re-weave entry
   (`MixinReWeaver.activeTransformer()` / `reweave(...)`, `MixinHotSwap`, `MixinBytecodeBridge`) — never a hand-rolled
   injection;
2. hot swap the mixin to `@At("HEAD")`;
3. compare business-observable traces from the target itself (`enter`, `body`, `handler@<position>`, `exit`), never the
   re-weaver's counters or logs;
4. assert exactly one handler per call and that `handler@RETURN` no longer appears.

## Controls the Tier B implementation must keep

| control | why |
|:--|:--|
| `no-hotswap` (v1 stays v1) | the baseline is not empty: position must still be RETURN |
| `no-mixin` | handler count 0, so a zero would be distinguishable from "never woven" |
| `body-changed-at-same` | separates "the body changed" from "the injection point changed" |
| `at-changed-body-same` | the subject of this batch |

## What this carrier cannot say

- It does **not** measure injection points. Today the honest statement is "not measurable in this environment", not
  "correct" and not "broken".
- It does not exercise `MixinReWeaver` / `MixinHotSwap` at all: with no active transformer, those paths have nothing to
  talk to.
- No product defect is claimed. Nothing under `core/` or `plugin-mixin/` was modified by this batch.
