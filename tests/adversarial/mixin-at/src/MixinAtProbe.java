import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MX-X02: can a real Mixin host be driven here at all, and if not, exactly which step fails?
 *
 * <p>This carrier exists because the answer is a precondition, not a detail: {@code @At} is parsed by Mixin's own
 * transformer, so anything that does not run the real transformer cannot judge an injection point at all. Hand-rolled
 * ASM "injection" (see {@code MixinCompatibilityTest.weaveMixinInjectHook}) never looks at {@code @At}, so it would
 * report success for any annotation value.</p>
 *
 * <p>Rows therefore come in two tiers. Tier A asks whether a Mixin host service exists at all; Tier B is the real
 * judgement (weave v1, hot swap to v2, compare business-observable traces) and is only attempted when Tier A gets a
 * live transformer. When Tier A fails the Tier B rows report INCONCLUSIVE with the exact blocker - never PASS.</p>
 */
public final class MixinAtProbe {

    static final Map<String, String> MODES = new LinkedHashMap<>();
    static String MODE = "mx2";
    static int checks;
    static int failures;
    static String blocker;

    static {
        MODES.put("host-service", "green");
        MODES.put("at-changed-body-same", "inconclusive");
        MODES.put("body-changed-at-same", "inconclusive");
        MODES.put("no-hotswap", "inconclusive");
        MODES.put("no-mixin-control", "inconclusive");
    }

    public static void main(String[] args) throws Throwable {
        if (args.length >= 1 && "--list-modes".equals(args[0])) {
            MODES.forEach((k, v) -> System.out.println("MODE " + k + " " + v));
            return;
        }
        MODE = args[0];
        if (!MODES.containsKey(MODE)) {
            out("VERDICT", "INCONCLUSIVE");
            System.exit(2);
        }
        String outcome;
        if ("host-service".equals(MODE)) {
            hostService();
            outcome = failures == 0 ? "GREEN" : "RED";
        } else {
            String why = realWeavingRow();
            outcome = why == null ? (failures == 0 ? "GREEN" : "RED") : "INCONCLUSIVE";
            if (why != null) out("INCONCLUSIVE.reason", why);
        }
        out("checks", checks);
        out("failures", failures);
        out("VERDICT", outcome);
        boolean agrees = outcome.equalsIgnoreCase(MODES.get(MODE));
        out("verdictMatchesDeclaration", agrees);
        System.exit("INCONCLUSIVE".equals(outcome) ? 2 : (agrees ? 0 : 1));
    }

    /**
     * Tier A. Two facts are measured, not assumed: whether the shipped services can even be constructed, and whether
     * a host service ends up available. Today the shipped ones cannot - they are launch-platform specific - so the
     * row asserts the *named* blocker rather than pretending the environment is ready.
     */
    static void hostService() {
        boolean bootstrapped = false;
        String detail = "";
        try {
            org.spongepowered.asm.launch.MixinBootstrap.init();
            Object transformer = org.spongepowered.asm.mixin.MixinEnvironment.getDefaultEnvironment()
                .getActiveTransformer();
            bootstrapped = transformer != null;
            detail = "transformer=" + (transformer == null ? "null" : transformer.getClass().getName());
        } catch (Throwable t) {
            detail = t.getClass().getName() + ": " + t.getMessage();
            for (Throwable c = t.getCause(); c != null; c = c.getCause()) {
                detail += " <- " + c.getClass().getSimpleName();
            }
        }
        blocker = bootstrapped ? null : detail;
        out("bootstrap.detail", detail);
        out("bootstrap.realTransformerAvailable", bootstrapped);
        if (bootstrapped) {
            check(true, "a real Mixin host service is available, so the Tier B rows can judge injection points");
            return;
        }
        // The failure must be the documented shape, not an unrelated breakage: "no host service" with the two
        // shipped services being launch-platform specific.
        check(detail.contains("ServiceNotAvailableError") || detail.contains("No mixin host service")
                || detail.contains("Unable to get public no-arg constructor"),
            "the blocker is the absence of a Mixin host service, not something else (" + detail + ")");
        out("blocker", detail);
        note("Tier B rows will report INCONCLUSIVE: without a host service Mixin's own transformer never exists,");
        note("and @At parsing lives in that transformer. Requirements to unblock are in README.md.");
    }

    /** Tier B. Real judgement - only reachable once Tier A finds a live transformer. */
    static String realWeavingRow() {
        String why = probeBlocker();
        if (why != null) {
            note("this row cannot judge the injection point: " + why);
            note("an unrun judgement is never a pass; the declared outcome here is INCONCLUSIVE");
            return why;
        }
        // Reached only when a Mixin host service exists: this is where the real weave / hot-swap / trace
        // comparison goes. It is deliberately unimplemented rather than faked - a fabricated trace would be the
        // exact proxy signal this batch forbids.
        return "Tier B (weave v1, hot swap to v2, compare traces) is not implemented yet";
    }

    static String probeBlocker() {
        try {
            org.spongepowered.asm.launch.MixinBootstrap.init();
            Object transformer = org.spongepowered.asm.mixin.MixinEnvironment.getDefaultEnvironment()
                .getActiveTransformer();
            return transformer == null ? "MixinEnvironment has no active transformer" : null;
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    static void check(boolean ok, String message) {
        checks++;
        if (!ok) failures++;
        out("check." + checks, (ok ? "PASS: " : "FAIL: ") + message);
    }

    static void note(String message) {
        out("note." + (++notes), message);
    }

    static int notes;

    static void out(String key, Object value) {
        System.out.println("OBS " + MODE + "." + key + " = " + value);
    }
}
