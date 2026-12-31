package remold.mctoast;

import org.junit.jupiter.api.Test;
import remold.HotswapBatchReport;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McToastAuditFixesTest {

    public enum FakeVisibility {
        SHOW, HIDE
    }

    public interface ExtendedFakeToast {
        FakeVisibility draw(Object ctx, FakeToastManager manager, long startTime);
        int extraPrimitiveSlotMethod();
        boolean extraPrimitiveFlagMethod();
    }

    public static class FakeToastManager {
        final AtomicReference<ExtendedFakeToast> added = new AtomicReference<>();

        public void add(ExtendedFakeToast toast) {
            added.set(toast);
        }

        public double getNotificationDisplayTimeMultiplier() {
            return Double.POSITIVE_INFINITY;
        }
    }

    public static class FakeClient {
        static FakeClient INSTANCE;
        final FakeToastManager manager = new FakeToastManager();

        public static FakeClient getInstance() {
            return INSTANCE;
        }

        public FakeToastManager getToastManager() {
            return manager;
        }

        Object font;

        public Object getFont() {
            return font;
        }

        public void execute(Runnable task) {
            task.run();
        }
    }

    public static class ThrowingErrorDrawContext {
        public void fill(int x1, int y1, int x2, int y2, int color) {
            throw new NoSuchMethodError("simulated host render ABI mismatch");
        }
    }

    public static class FontA {
        public int getWidth(String s) { return s.length() * 6; }
        public String trimToWidth(String s, int w) { return s; }
    }

    public static class FontB {
        public int width(String s) { return s.length() * 6; }
        public String plainSubstrByWidth(String s, int w) { return s; }
    }

    public static class DrawContextA {
        final AtomicInteger drawCalls = new AtomicInteger();
        public void fill(int x1, int y1, int x2, int y2, int color) { }
        public void drawText(FontA font, String text, int x, int y, int color, boolean shadow) {
            drawCalls.incrementAndGet();
        }
    }

    public static class DrawContextB {
        final AtomicInteger drawCalls = new AtomicInteger();
        public void fill(int x1, int y1, int x2, int y2, int color) { }
        public void drawString(FontB font, String text, int x, int y, int color) {
            drawCalls.incrementAndGet();
        }
    }

    @Test
    void infiniteDisplayMultiplierFallsBackToDefaultAndUnknownPrimitiveMethodsDoNotThrowNpe() {
        FakeClient client = new FakeClient();
        FakeClient.INSTANCE = client;
        AtomicLong clock = new AtomicLong(1_000L);

        McToastPresenter presenter = new McToastPresenter(
                name -> "net.minecraft.client.MinecraftClient".equals(name) ? FakeClient.class : null,
                clock::get,
                s -> {},
                s -> {}
        );

        ToastModel model = ToastModel.from(12L, List.of("com.example.Demo"), List.of(), HotswapBatchReport.InitFixStats.EMPTY);
        presenter.show(model);

        ExtendedFakeToast proxy = client.manager.added.get();
        assertNotNull(proxy);

        // Unknown primitive methods on newer MC Toast interfaces must return safe defaults instead of NPE
        assertEquals(0, proxy.extraPrimitiveSlotMethod());
        assertFalse(proxy.extraPrimitiveFlagMethod());

        // Infinite multiplier must fall back to 1.0x (DEFAULT_DISPLAY_MS = 4000ms) so toast still hides
        assertEquals(FakeVisibility.SHOW, proxy.draw(null, client.manager, 0L));
        clock.addAndGet(McToastPresenter.DEFAULT_DISPLAY_MS + 1L);
        assertEquals(FakeVisibility.HIDE, proxy.draw(null, client.manager, McToastPresenter.DEFAULT_DISPLAY_MS + 1L));
    }

    @Test
    void renderCardSafelyCatchesLinkageErrorAndHidesToastInsteadOfCrashingRenderThread() {
        FakeClient client = new FakeClient();
        client.font = new FontA();
        FakeClient.INSTANCE = client;
        AtomicLong clock = new AtomicLong(1_000L);
        List<String> warnings = new ArrayList<>();

        McToastPresenter presenter = new McToastPresenter(
                name -> "net.minecraft.client.MinecraftClient".equals(name) ? FakeClient.class : null,
                clock::get,
                s -> {},
                warnings::add
        );

        ToastModel model = ToastModel.from(5L, List.of("com.example.Demo"), List.of(), HotswapBatchReport.InitFixStats.EMPTY);
        presenter.show(model);

        ExtendedFakeToast proxy = client.manager.added.get();
        assertNotNull(proxy);

        // LinkageError/NoSuchMethodError on render thread must fail open and hide the toast
        assertEquals(FakeVisibility.HIDE, proxy.draw(new ThrowingErrorDrawContext(), client.manager, 0L));
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("NoSuchMethodError"));
    }

    @Test
    void drawApiAndFontApiRebindWhenContextOrFontRuntimeClassChanges() {
        FakeClient client = new FakeClient();
        client.font = new FontA();
        FakeClient.INSTANCE = client;
        AtomicLong clock = new AtomicLong(1_000L);
        List<String> warnings = new ArrayList<>();

        McToastPresenter presenter = new McToastPresenter(
                name -> "net.minecraft.client.MinecraftClient".equals(name) ? FakeClient.class : null,
                clock::get,
                s -> {},
                warnings::add
        );

        ToastModel model = ToastModel.from(7L, List.of("com.example.Demo"), List.of(), HotswapBatchReport.InitFixStats.EMPTY);
        presenter.show(model);

        ExtendedFakeToast proxy = client.manager.added.get();
        assertNotNull(proxy);

        DrawContextA ctxA = new DrawContextA();
        assertEquals(FakeVisibility.SHOW, proxy.draw(ctxA, client.manager, 0L));
        assertTrue(ctxA.drawCalls.get() > 0);

        // Switch both DrawContext and Font to unrelated classes on a later frame
        client.font = new FontB();
        DrawContextB ctxB = new DrawContextB();
        assertEquals(FakeVisibility.SHOW, proxy.draw(ctxB, client.manager, 100L));
        assertTrue(ctxB.drawCalls.get() > 0);
        assertTrue(warnings.isEmpty(), "Expected no warnings on context/font switch, got: " + warnings);
    }

    @Test
    void toastModelHandlesNullMixinEntriesAndSlashClassNames() {
        assertNull(ToastModel.formatMixins(Arrays.asList((HotswapBatchReport.MixinChange) null)));
        HotswapBatchReport.MixinChange valid = new HotswapBatchReport.MixinChange(
                "com/example/PlayerMixin", true, 1, 0, 0, 0, 1, 0, List.of("hp"), List.of());
        assertEquals("Mixin PlayerMixin: +1 @Unique",
                ToastModel.formatMixins(Arrays.asList(null, valid, null)));

        assertEquals("Foo", ToastModel.simpleName("com/example/Foo"));
        assertEquals("Foo", ToastModel.simpleName("com.example.Foo"));
        assertEquals("?", ToastModel.simpleName("com.example."));
        assertEquals("?", ToastModel.simpleName("com/example/"));
    }
}
