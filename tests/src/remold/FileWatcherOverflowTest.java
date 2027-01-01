package remold;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.Watchable;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FileWatcherOverflowTest {
    @TempDir Path root;

    @Test
    void overflowLeavesEventLoopSoWatcherCanReregisterAndSweep() throws Exception {
        WatchEvent<Object> overflow = new WatchEvent<Object>() {
            public Kind<Object> kind() { return StandardWatchEventKinds.OVERFLOW; }
            public int count() { return 1; }
            public Object context() { return null; }
        };
        WatchKey key = new WatchKey() {
            public boolean isValid() { return true; }
            public List<WatchEvent<?>> pollEvents() { return List.of(overflow); }
            public boolean reset() { return true; }
            public void cancel() { }
            public Watchable watchable() { return root; }
        };
        int[] takes = {0};
        WatchService service = new WatchService() {
            public WatchKey poll() { throw new UnsupportedOperationException(); }
            public WatchKey poll(long timeout, TimeUnit unit) {
                throw new UnsupportedOperationException();
            }
            public WatchKey take() {
                if (++takes[0] > 1) throw new AssertionError("overflow must leave the event loop");
                return key;
            }
            public void close() { }
        };
        Class<?> type = Class.forName(FileWatcherService.class.getName() + "$WatcherThread");
        Constructor<?> constructor = type.getDeclaredConstructor(Path.class, Path.class);
        constructor.setAccessible(true);
        Object watcher = constructor.newInstance(root, null);
        Method watch = type.getDeclaredMethod("watchEvents", WatchService.class, WatchKey.class);
        watch.setAccessible(true);
        watch.invoke(watcher, service, key);
        assertEquals(1, takes[0]);
    }
}
