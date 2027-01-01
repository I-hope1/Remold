package remold;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static remold.RemoldAgent.DEBUG;
import static remold.RemoldAgent.activeWatchDirs;
import static remold.RemoldAgent.activeWatchJars;
import static remold.RemoldAgent.error;
import static remold.RemoldAgent.handleAssetChange;
import static remold.RemoldAgent.handleFileChange;
import static remold.RemoldAgent.handleJarChange;
import static remold.RemoldAgent.info;
import static remold.RemoldAgent.isAssetFile;
import static remold.RemoldAgent.log;
import static remold.RemoldAgent.warn;


/**
 * 文件系统侧：为每个监控目录 / jar 起一个 {@link WatchService} 线程，把事件转成"入队"调用。
 *
 * <p><b>本类不持有防抖队列</b>：监听到的事件一律交给
 * {@link RemoldAgent#handleFileChange} / {@link RemoldAgent#handleJarChange} /
 * {@link RemoldAgent#handleAssetChange} 入队，由防抖调度器决定何时真正热更。这样"发现变化"与
 * "决定何时处理"分离，监听线程不会被一轮长热更阻塞。</p>
 *
 * <p><b>jar 模式只盯目标文件</b>：直接传入的 jar（{@code activeWatchJars}）监听其父目录，
 * 但只响应该文件自身的事件——同目录里其它文件的变动不属于这个监控目标。</p>
 *
 * <p><b>为什么独立成类</b>：监控线程是长生命周期后台资源（注册关系、中断、关闭），
 * 与热更流水线的生命周期完全不同。混在 {@link RemoldAgent} 里时，"谁负责中断旧 watcher"
 * 只能靠读整段重启逻辑才能确定。</p>
 */
final class FileWatcherService {

	private FileWatcherService() { }

	private static final List<WatcherThread> activeWatchers = new CopyOnWriteArrayList<>();

	/** 中断并重建全部监听线程（路径集合变化时调用；JDK 的注册关系不可迁移）。 */
	static void restart() {
		activeWatchers.forEach(Thread::interrupt);
		activeWatchers.clear();

		for (Path dir : activeWatchDirs) {
			startWatcher(dir, null);
		}

		// 直接传入的 jar/zip：监控其父目录，但只响应该文件本身的事件
		for (Path jar : activeWatchJars) {
			Path parentDir = jar.getParent();
			if (parentDir == null) {
				error("Cannot determine parent directory for jar: " + jar);
				continue;
			}
			startWatcher(parentDir, jar);
			info("[Watch] Watching jar: " + jar);
		}
	}

	private static void startWatcher(Path root, Path specificJar) {
		WatcherThread watcher = new WatcherThread(root, specificJar);
		watcher.setDaemon(true);
		watcher.start();
		activeWatchers.add(watcher);
	}

	//region Build-trigger marker watcher

	private static final Object triggerLock = new Object();
	private static volatile TriggerWatcher triggerWatcher;
	private static volatile Path triggerFile;
	private static final WatchEvent.Modifier[] EMPTY_MODIFIERS = new WatchEvent.Modifier[0];

	/**
	 * 启动/替换"构建完成 marker"的专用 watcher。
	 *
	 * <p>它与普通 class watcher 完全分离：不参与 {@link #restart()} 的路径集合重建，watch 路径变化
	 * 不会杀掉它；marker 父目录被删除（如 {@code clean}）时自行重试注册。</p>
	 *
	 * @param file marker 文件绝对路径；{@code null} 等价于停止
	 */
	static void startBuildTriggerWatcher(Path file) {
		Path normalized = file == null ? null : file.toAbsolutePath().normalize();
		synchronized (triggerLock) {
			if (normalized == null) {
				stopBuildTriggerWatcherLocked();
				return;
			}
			if (triggerWatcher != null && triggerWatcher.isAlive() && normalized.equals(triggerFile)) {
				return;
			}
			stopBuildTriggerWatcherLocked();
			try {
				TriggerWatcher watcher = new TriggerWatcher(normalized);
				watcher.setDaemon(true);
				watcher.setName("HotSwap-BuildTrigger-" + normalized.getFileName());
				watcher.start();
				triggerWatcher = watcher;
				triggerFile = normalized;
				info("[BUILD-TRIGGER] Watching marker file: " + normalized);
			} catch (IOException e) {
				error("[BUILD-TRIGGER] Failed to start marker watcher for: " + normalized, e);
			}
		}
	}

	/** 停止 marker watcher（无配置 / agent 关闭时）。 */
	static void stopBuildTriggerWatcher() {
		synchronized (triggerLock) {
			stopBuildTriggerWatcherLocked();
		}
	}

	private static void stopBuildTriggerWatcherLocked() {
		TriggerWatcher watcher = triggerWatcher;
		triggerWatcher = null;
		triggerFile = null;
		if (watcher != null) watcher.interrupt();
	}

	/**
	 * macOS 上 {@link WatchService} 的默认轮询灵敏度可能把 marker 到达延迟放大到秒级；
	 * 尽力使用 {@code com.sun.nio.file.SensitivityWatchEventModifier.HIGH}（反射探测）。
	 * 取不到就退回默认注册——失败开放，不因为平台修饰符不可用而不启动快路径。
	 */
	private static WatchEvent.Modifier[] highSensitivityModifiers() {
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (!os.contains("mac")) return EMPTY_MODIFIERS;
		try {
			Class<?> cls = Class.forName("com.sun.nio.file.SensitivityWatchEventModifier");
			Object high = cls.getField("HIGH").get(null);
			return new WatchEvent.Modifier[]{(WatchEvent.Modifier) high};
		} catch (Throwable t) {
			if (DEBUG) log("[BUILD-TRIGGER] macOS high-sensitivity watch modifier unavailable: " + t);
			return EMPTY_MODIFIERS;
		}
	}

	/**
	 * marker 专用 watcher：只认目标文件本身，其余事件一概忽略。
	 *
	 * <p>父目录不存在（首次构建前、{@code clean} 之后）时按约 1s 重试创建与注册；注册失败只告警一次，
	 * 不影响普通 class watcher。</p>
	 */
	private static final class TriggerWatcher extends Thread {
		private final Path target;

		private void processMarker() {
			if (isInterrupted()) return;
			try {
				RemoldAgent.handleBuildTriggerFile(target);
			} catch (Throwable t) {
				error("[BUILD-TRIGGER] Failed to process marker: " + target, t);
			}
		}

		TriggerWatcher(Path target) throws IOException {
			super("HotSwap-BuildTrigger-" + target.getFileName());
			this.target = target;
		}

		@Override
		public void run() {
			boolean warned = false;
			boolean recovering = false;
			while (!Thread.currentThread().isInterrupted()) {
				WatchService watchService = null;
				boolean retry = false;
				try {
					Path dir = target.getParent();
					if (dir == null) {
						error("[BUILD-TRIGGER] Cannot determine parent directory of marker: " + target);
						return;
					}
					if (!Files.isDirectory(dir)) {
						Files.createDirectories(dir);
					}
					watchService = FileSystems.getDefault().newWatchService();
					WatchEvent.Kind<?>[] kinds = new WatchEvent.Kind<?>[]{
						StandardWatchEventKinds.ENTRY_CREATE,
						StandardWatchEventKinds.ENTRY_MODIFY
					};
					try {
						dir.register(watchService, kinds, highSensitivityModifiers());
					} catch (UnsupportedOperationException unsupported) {
						// 平台/文件系统不接受该修饰符：退回默认注册（失败开放，不放弃快路径）。
						dir.register(watchService, kinds);
					}
					warned = false;
					// clean 后构建可能在重试间隔内完成。先注册再补读，重叠事件由 build_id 去重。
					if (recovering && Files.isRegularFile(target)) processMarker();

					while (!Thread.currentThread().isInterrupted()) {
						WatchKey key;
						try {
							key = watchService.take();
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							return;
						} catch (ClosedWatchServiceException e) {
							retry = true;
							break;
						}
						Path watchedDir = (Path) key.watchable();
						for (WatchEvent<?> event : key.pollEvents()) {
							if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
								if (Files.isRegularFile(target)) processMarker();
								continue;
							}
							Path full = watchedDir.resolve((Path) event.context()).toAbsolutePath().normalize();
							if (full.equals(target)) processMarker();
						}
						if (!key.reset()) {
							retry = true;
							break;
						}
					}
					if (!retry) return;
				} catch (ClosedWatchServiceException e) {
					// 服务被关闭：按目录重建处理
				} catch (IOException | SecurityException e) {
					if (!warned) {
						warn("[BUILD-TRIGGER] Marker watcher unavailable at " + target
						     + " (" + e + "); retrying every 1s");
						warned = true;
					}
				} finally {
					if (watchService != null) {
						try {
							watchService.close();
						} catch (IOException ignored) {
						}
					}
				}
				recovering = true;
				try {
					Thread.sleep(1000L);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		}
	}
	//endregion

	/** 文件监控线程：根目录可能在构建的 clean/rebuild 期间消失。 */
	private static class WatcherThread extends Thread {
		private static final long ROOT_RETRY_MS = 250L;

		private final Path root;
		private final Path specificJar; // 非 null 时只响应该文件的事件（直接传入的 jar 模式）

		WatcherThread(Path root, Path specificJar) {
			super("HotSwap-FileWatcher-" + root.getFileName()
			      + (specificJar != null ? "[" + specificJar.getFileName() + "]" : ""));
			this.root = root;
			this.specificJar = specificJar != null ? specificJar.toAbsolutePath().normalize() : null;
		}

		@Override
		public void run() {
			if (DEBUG) log("[Watch] File watcher started for: " + root);
			boolean recovering = false;
			boolean warned = false;
			try {
				while (!isInterrupted()) {
					if (!Files.isDirectory(root)) {
						recovering = true;
						Thread.sleep(ROOT_RETRY_MS);
						continue;
					}
					// 每次根目录的注册生命周期独享 WatchService；根失效后关闭旧服务，
					// 避免旧子目录的失效 key / 残留事件混入新目录。
					try (WatchService watchService = FileSystems.getDefault().newWatchService()) {
						WatchKey rootKey = registerDirectory(root, watchService);
						if (specificJar == null) registerAll(root, watchService);

						// 先注册再扫描，补回 clean/rebuild 中注册之前已经写好的文件。
						// 首次监听已有目录仍维持原语义，不把全部文件当作变更。
						if (recovering) scanExisting(root);
						warned = false;
						watchEvents(watchService, rootKey);
					} catch (IOException | UncheckedIOException | SecurityException e) {
						if (!warned) {
							warn("[Watch] Watcher unavailable at " + root + " (" + e + "); retrying");
							warned = true;
						}
					}
					recovering = true;
					if (!isInterrupted()) Thread.sleep(ROOT_RETRY_MS);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} finally {
				if (DEBUG) log("[Watch] File watcher stopped for: " + root);
			}
		}

		private void watchEvents(WatchService watchService, WatchKey rootKey) throws InterruptedException {
			while (!isInterrupted() && rootKey.isValid()) {
				WatchKey key = watchService.take();
				Path triggeredDir = (Path) key.watchable();

				for (WatchEvent<?> event : key.pollEvents()) {
					if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
						// Events, including directory creations, may have been lost.
						// Re-register the tree and sweep it through the recovery path.
						warn("[Watch] Event overflow at " + triggeredDir + "; re-registering and scanning");
						return;
					}

					Path context = (Path) event.context();
					Path fullPath = triggeredDir.resolve(context);

					if (RemoldAgent.isWatchPathIgnored(fullPath)) continue;

					// specificJar 模式：只响应目标 jar 文件本身，忽略其他一切
					if (specificJar != null) {
						if (fullPath.toAbsolutePath().normalize().equals(specificJar)) {
							handleJarChange(fullPath);
						}
						continue;
					}

					queueFile(fullPath);

					if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(fullPath)) {
						if (DEBUG) log("[WATCH] New directory detected: " + fullPath);
						try {
							registerAll(fullPath, watchService);
							scanExisting(fullPath);
						} catch (IOException | UncheckedIOException e) {
							error("Failed to scan new directory: " + fullPath, e);
						}
					}
				}
				if (!key.reset()) {
					if (DEBUG) log("WatchKey no longer valid: " + triggeredDir);
					if (key == rootKey) return;
				}
			}
		}

		private static WatchKey registerDirectory(Path dir, WatchService watchService) throws IOException {
			return dir.register(watchService, StandardWatchEventKinds.ENTRY_CREATE,
			                    StandardWatchEventKinds.ENTRY_MODIFY);
		}

		private void registerAll(Path startDir, WatchService watchService) throws IOException {
			if (!Files.exists(startDir)) {
				if (DEBUG) log("Skipping registration for non-existent directory: " + startDir);
				return;
			}
			try (Stream<Path> stream = Files.walk(startDir)) {
				// 根目录必定已经单独注册；子目录消失不应阻断其余注册。
				stream.filter(Files::isDirectory).filter(dir -> !dir.equals(root)).forEach(dir -> {
					try {
						registerDirectory(dir, watchService);
					} catch (IOException e) {
						if (DEBUG) log("Failed to register directory: " + dir);
					}
				});
			}
		}

		private void scanExisting(Path startDir) throws IOException {
			if (specificJar != null) {
				// 直接 jar 模式不能在恢复扫描时把同目录其它 jar 或资源混入队列。
				if (Files.isRegularFile(specificJar) && !RemoldAgent.isWatchPathIgnored(specificJar)) {
					handleJarChange(specificJar);
				}
				return;
			}
			try (Stream<Path> files = Files.walk(startDir)) {
				files.filter(Files::isRegularFile).forEach(p -> {
					if (!RemoldAgent.isWatchPathIgnored(p)) queueFile(p);
				});
			}
		}

		private void queueFile(Path path) {
			String name = path.toString();
			String lowerName = name.toLowerCase(Locale.ROOT);
			if (name.endsWith(".class")) {
				handleFileChange(path);
			} else if (isAssetFile(path)) {
				handleAssetChange(path);
			} else if ((lowerName.endsWith(".jar") || lowerName.endsWith(".zip"))
			           && root.equals(path.getParent())) {
				// jar/zip 仅监控 root 一级，与常规事件路径一致。
				handleJarChange(path);
			}
		}
	}
}
