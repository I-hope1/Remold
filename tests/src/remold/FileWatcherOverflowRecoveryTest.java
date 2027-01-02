package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.Watchable;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class FileWatcherOverflowRecoveryTest {

    @Test
    void overflowRescansLostClassesAndRegistersNewDirectories(@TempDir Path temp) throws Exception {
        Path root = Files.createDirectory(temp.resolve("classes")).toAbsolutePath().normalize();
        Path lost = root.resolve("new/pkg/Lost.class");
        Path later = root.resolve("new/pkg/Later.class");
        CountDownLatch recovered = new CountDownLatch(1);
        int previousDelay = RemoldAgent.getFileShakeMs();
        RemoldAgent.setFileShakeMs(120_000);
        FileWatcherService.WatcherThread watcher = new FileWatcherService.WatcherThread(root, null) {
            private boolean injected;

            @Override
            void watchEvents(WatchService service, WatchKey key) throws InterruptedException {
                if (!injected) {
                    injected = true;
                    try {
                        // These writes are deliberately absent from the synthetic event stream.
                        Files.createDirectories(lost.getParent());
                        Files.writeString(lost, "lost event");
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                    super.watchEvents(overflowService(root), overflowKey(root));
                    return;
                }
                recovered.countDown(); // The real watcher has registered and scanned the tree.
                super.watchEvents(service, key);
            }
        };
        watcher.setDaemon(true);
        try {
            assertFalse(queued(lost), "lost class must not be queued before the watcher starts");
            watcher.start();
            assertTrue(recovered.await(10, TimeUnit.SECONDS), "watcher did not recover after overflow");
            assertTrue(queued(lost), "class created during overflow must be recovered by the scan");
            Files.writeString(later, "live event");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!queued(later) && watcher.isAlive() && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(queued(later), "new directory must receive subsequent live events");
        } finally {
            watcher.interrupt();
            watcher.join(5_000);
            synchronized (RemoldAgent.pendingChanges) {
                RemoldAgent.pendingChanges.remove(lost);
                RemoldAgent.pendingChanges.remove(later);
            }
            RemoldAgent.setFileShakeMs(previousDelay);
        }
        assertFalse(watcher.isAlive(), "watcher must stop");
    }

    private static boolean queued(Path path) {
        synchronized (RemoldAgent.pendingChanges) {
            return RemoldAgent.pendingChanges.contains(path);
        }
    }

    private static WatchKey overflowKey(Path root) {
        WatchEvent<Object> event = new WatchEvent<Object>() {
            public Kind<Object> kind() { return StandardWatchEventKinds.OVERFLOW; }
            public int count() { return 1; }
            public Object context() { return null; }
        };
        return new WatchKey() {
            public boolean isValid() { return true; }
            public List<WatchEvent<?>> pollEvents() { return List.of(event); }
            public boolean reset() { return true; }
            public void cancel() { }
            public Watchable watchable() { return root; }
        };
    }

    private static WatchService overflowService(Path root) {
        return new WatchService() {
            private boolean taken;
            public WatchKey take() {
                if (taken) throw new AssertionError("overflow must leave the event loop");
                taken = true;
                return overflowKey(root);
            }
            public WatchKey poll() { throw new UnsupportedOperationException(); }
            public WatchKey poll(long timeout, TimeUnit unit) { throw new UnsupportedOperationException(); }
            public void close() { }
        };
    }
}
