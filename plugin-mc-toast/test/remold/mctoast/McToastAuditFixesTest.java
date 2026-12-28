package remold.mctoast;

import org.junit.jupiter.api.Test;
import remold.HotswapBatchReport;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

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

        public void execute(Runnable task) {
            task.run();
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
}
