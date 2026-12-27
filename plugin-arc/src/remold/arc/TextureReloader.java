package remold.arc;

import arc.Core;
import arc.files.Fi;
import arc.graphics.Pixmap;
import arc.graphics.Pixmaps;
import arc.graphics.Texture;
import arc.graphics.Texture.TextureFilter;
import arc.graphics.g2d.TextureAtlas;
import arc.graphics.g2d.TextureAtlas.AtlasRegion;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Strings;
import arc.util.Time;
import arc.util.serialization.Jval;
import mindustry.Vars;
import mindustry.ctype.UnlockableContent;
import mindustry.gen.Tex;
import mindustry.mod.Mods.LoadedMod;
import mindustry.ui.Styles;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Arc / Mindustry 贴图动态重载器。
 *
 * <p>严格遵守「先证明模组归属，再定位目标区域」原则，对齐 Mindustry v160.5 {@code Mods.packSprites} 命名规则：
 * <ul>
 *   <li>先从路径溯源归属的已启用 {@link LoadedMod}（显式注册资产根 → 精确目录模组根 → 监控 JAR 来源映射 →
 *       开发目录或归档内 {@code [mod|plugin].[h]json} 元数据），绝不按目录名猜测，无法证明归属时 fail-closed 拒绝；</li>
 *   <li>按 Mindustry 规则推导唯一目标区域名：{@code sprites-override/} 不加前缀；{@code sprites/} 下若基名第一个连字符后
 *       已以 {@code <modName>-} 开头（如 {@code block-beta-category-full}）则不重复加前缀，否则加 {@code <modName>-}；</li>
 *   <li><b>Tier 1 (In-Place 原位直刷)</b>：尺寸一致时直调 {@link Texture#draw(Pixmap, int, int)} 原位写入；</li>
 *   <li><b>Tier 2 (尺寸变化独立纹理提升 + 级联刷新)</b>：尺寸变动时不往共享打包图集页写入，而是分配独立纹理
 *       原地替换该 region，并刷新 Drawable、UI 样式、Content、地表与单位裁剪半径；</li>
 *   <li><b>新增贴图 (Standalone 注册)</b>：归属已证明且图集尚无该区域时，以同一规则推导出的唯一区域名建独立纹理注册。</li>
 * </ul>
 * </p>
 */
public final class TextureReloader {
	private static final String[] META_FILES = { "mod.json", "mod.hjson", "plugin.json", "plugin.hjson" };

	private static Field drawablesField;
	private static volatile Method sourceJarOfMethod;
	private static volatile boolean sourceJarLookupResolved;

	/** 由本类创建的独立纹理：区域名 -> Texture。同名重建时据此释放旧纹理，避免泄漏。 */
	private static final ObjectMap<String, Texture> addedTextures = new ObjectMap<>();

	/** 显式注册的开发资产根目录 -> 模组内部名（供无就近 mod.hjson 的开发布局显式声明归属）。 */
	private static final Map<Path, String> registeredAssetRoots = new ConcurrentHashMap<>();

	static {
		try {
			drawablesField = TextureAtlas.class.getDeclaredField("drawables");
			drawablesField.setAccessible(true);
		} catch (Throwable ignored) {
		}
		loadAssetRootsFromSystemProperty();
	}

	private TextureReloader() {}

	/**
	 * 显式声明一个开发资产根目录（项目根或 {@code assets} 目录）归属于指定模组。
	 *
	 * @param assetRoot 资产根目录（含 {@code sprites/} / {@code sprites-override/} 或 {@code assets/sprites/}）
	 * @param modName   模组名（按 Mindustry 规则归一化）
	 */
	public static void registerAssetRoot(Path assetRoot, String modName) {
		if (assetRoot == null) return;
		String normalized = normalizeModName(modName);
		if (normalized == null || normalized.isEmpty()) return;
		registeredAssetRoots.put(assetRoot.toAbsolutePath().normalize(), normalized);
	}

	/** 取消一个显式资产根目录映射。 */
	public static void unregisterAssetRoot(Path assetRoot) {
		if (assetRoot == null) return;
		registeredAssetRoots.remove(assetRoot.toAbsolutePath().normalize());
	}

	private static void loadAssetRootsFromSystemProperty() {
		String raw = System.getProperty("remold.arc.asset_roots");
		if (raw == null || raw.trim().isEmpty()) return;
		for (String entry : raw.split(File.pathSeparator)) {
			String trimmed = entry.trim();
			int eq = trimmed.lastIndexOf('=');
			if (eq <= 0 || eq >= trimmed.length() - 1) continue;
			try {
				registerAssetRoot(Paths.get(trimmed.substring(0, eq).trim()), trimmed.substring(eq + 1).trim());
			} catch (Throwable ignored) {
			}
		}
	}

	/**
	 * 重载单个贴图文件。
	 *
	 * @param texturePath 贴图文件磁盘路径
	 * @return 是否重载成功
	 */
	public static boolean reloadTexture(Path texturePath) {
		if (texturePath == null || Core.atlas == null) return false;
		Fi fi = new Fi(texturePath.toFile());
		if (!fi.exists()) return false;

		long startTime = Time.millis();
		String baseName = spriteBaseName(fi.nameWithoutExtension());
		if (baseName.isEmpty()) return false;

		ResolvedSprite resolved = resolveOwnedSprite(texturePath, baseName);
		if (resolved == null) {
			Log.warn("[Remold-Arc] Sprite '@' skipped: cannot prove owning enabled mod for path '@'.",
				baseName, texturePath);
			return false;
		}

		Pixmap pixmap;
		try {
			pixmap = new Pixmap(fi);
		} catch (Throwable t) {
			Log.err("[Remold-Arc] Failed to decode image for @: @", resolved.regionName, t.getMessage());
			return false;
		}

		AtlasRegion region = null;
		try {
			if (Core.atlas.has(resolved.regionName)) {
				AtlasRegion candidate = Core.atlas.find(resolved.regionName);
				if (Core.atlas.isFound(candidate)) {
					region = candidate;
				}
			}
			if (region == null || region.texture == null) {
				// 图集里没有该归属区域：按“新增贴图”以已证明的区域名注册成独立纹理
				return registerNewSprite(resolved.regionName, pixmap);
			}
			// Tier 1: 尺寸完全一致，执行原位直刷
			if (pixmap.width == region.width && pixmap.height == region.height) {
				if (Core.settings != null && Core.settings.getBool("linear", true)) {
					Pixmaps.bleed(pixmap, 2);
				}
				region.texture.draw(pixmap, region.getX(), region.getY());

				// 地表方块刷新
				invalidateFloorRenderer();

				// 单位 clipSize 刷新
				updateUnitClipSize(region);

				long elapsed = Time.millis() - startTime;
				Log.info("[Remold-Arc] In-place reloaded sprite '@' (@x@) in @ms", region.name, region.width, region.height, elapsed);
				return true;
			}

			// Tier 2: 尺寸发生变化，禁止往共享打包图集页原位写入（会覆盖相邻贴图），
			// 改为分配独立纹理原地替换该 region 引用，再执行拓扑与缓存级联更新
			int oldWidth = region.width;
			int oldHeight = region.height;
			Log.info("[Remold-Arc] Sprite '@' dimensions changed (@x@ -> @x@), promoting to standalone texture (Tier 2)",
				region.name, oldWidth, oldHeight, pixmap.width, pixmap.height);

			promoteRegionToStandalone(region, pixmap);

			clearDrawablesCache();
			reloadTexAndStyles();
			reloadContent();
			invalidateFloorRenderer();
			updateUnitClipSize(region);

			long elapsed = Time.millis() - startTime;
			Log.info("[Remold-Arc] Tier 2 reloaded sprite '@' (@x@) in @ms", region.name, region.width, region.height, elapsed);
			return true;
		} catch (Throwable t) {
			Log.err("[Remold-Arc] Error applying sprite reload for " + (region != null ? region.name : resolved.regionName), t);
			return false;
		} finally {
			pixmap.dispose();
		}
	}

	/**
	 * 在当前图集中寻找与 baseName 最匹配的 AtlasRegion。
	 *
	 * @deprecated 不校验文件路径归属，同名贴图会误写原版或其他模组；热重载主路径已改用路径归属解析。
	 */
	@Deprecated
	public static AtlasRegion findMatchingRegion(String baseName) {
		if (Core.atlas == null || baseName == null || baseName.isEmpty()) return null;

		if (Core.atlas.has(baseName)) {
			AtlasRegion r = Core.atlas.find(baseName);
			if (Core.atlas.isFound(r)) return r;
		}

		if (Vars.mods != null) {
			for (LoadedMod mod : Vars.mods.list()) {
				if (mod.enabled()) {
					String candidate = mod.name + "-" + baseName;
					if (Core.atlas.has(candidate)) {
						AtlasRegion r = Core.atlas.find(candidate);
						if (Core.atlas.isFound(r)) return r;
					}
				}
			}
		}

		try {
			for (AtlasRegion r : Core.atlas.getRegions()) {
				if (r != null && r.name != null) {
					if (r.name.equals(baseName) || r.name.endsWith("-" + baseName)) {
						if (Core.atlas.isFound(r)) return r;
					}
				}
			}
		} catch (Throwable ignored) {
		}

		return null;
	}

	// ==================== 模组归属解析与上游命名规则 ====================

	private static final class ResolvedSprite {
		final String modName;
		final boolean override;
		final String regionName;

		ResolvedSprite(String modName, boolean override, String regionName) {
			this.modName = modName;
			this.override = override;
			this.regionName = regionName;
		}
	}

	private static final class SpriteFolderMatch {
		final Path spriteRoot;
		final boolean override;

		SpriteFolderMatch(Path spriteRoot, boolean override) {
			this.spriteRoot = spriteRoot;
			this.override = override;
		}
	}

	private static ResolvedSprite resolveOwnedSprite(Path texturePath, String baseName) {
		if (texturePath == null || baseName == null || baseName.isEmpty() || Vars.mods == null) {
			return null;
		}
		List<LoadedMod> enabledMods = collectEnabledMods();
		if (enabledMods.isEmpty()) return null;

		Path normPath = texturePath.toAbsolutePath().normalize();

		// 1. 显式注册的开发资产根目录映射（最长前缀优先，并列则拒绝）
		ResolvedSprite explicit = resolveFromRegisteredRoots(normPath, baseName, enabledMods);
		if (explicit != null) return explicit;

		// 2. 已启用目录模组的精确 root 匹配（最长前缀优先，并列则拒绝）
		ResolvedSprite dirMod = resolveFromDirectoryMods(normPath, baseName, enabledMods);
		if (dirMod != null) return dirMod;

		// 3. JAR/ZIP 模组：经由 JarExtractor 追溯原始 JAR 路径或归档内 [mod|plugin].[h]json
		Path sourceJar = resolveSourceJar(texturePath, normPath);
		if (sourceJar != null) {
			SpriteFolderMatch folder = resolveJarSpriteFolder(normPath, sourceJar);
			if (folder == null) return null;
			String jarOwner = resolveJarModOwner(sourceJar, enabledMods);
			if (jarOwner != null) {
				String regionName = applyModPrefixRule(baseName, jarOwner, folder.override);
				return regionName == null ? null : new ResolvedSprite(jarOwner, folder.override, regionName);
			}
			return null;
		}

		// 4. 开发目录 / 解压目录的权威元数据文件 ([mod|plugin].[h]json)
		return resolveFromMetadataDirs(normPath, baseName, enabledMods);
	}

	private static ResolvedSprite resolveFromRegisteredRoots(
		Path normPath, String baseName, List<LoadedMod> enabledMods
	) {
		if (registeredAssetRoots.isEmpty()) return null;
		String matchedMod = null;
		boolean matchedOverride = false;
		int bestDepth = -1;
		boolean ambiguous = false;

		for (Map.Entry<Path, String> e : registeredAssetRoots.entrySet()) {
			Path root = e.getKey();
			String declaredMod = e.getValue();
			if (!isEnabledMod(declaredMod, enabledMods)) continue;

			SpriteFolderMatch match = matchSpriteUnderRoot(normPath, root);
			if (match == null) {
				match = matchSpriteUnderRoot(normPath, root.resolve("assets"));
			}
			if (match == null) continue;

			int depth = match.spriteRoot.getNameCount();
			if (depth > bestDepth) {
				bestDepth = depth;
				matchedMod = declaredMod;
				matchedOverride = match.override;
				ambiguous = false;
			} else if (depth == bestDepth && !declaredMod.equals(matchedMod)) {
				ambiguous = true;
			}
		}
		if (ambiguous || matchedMod == null) return null;
		String regionName = applyModPrefixRule(baseName, matchedMod, matchedOverride);
		return regionName == null ? null : new ResolvedSprite(matchedMod, matchedOverride, regionName);
	}

	private static ResolvedSprite resolveFromDirectoryMods(
		Path normPath, String baseName, List<LoadedMod> enabledMods
	) {
		String matchedMod = null;
		boolean matchedOverride = false;
		int bestDepth = -1;
		boolean ambiguous = false;

		for (LoadedMod mod : enabledMods) {
			if (mod.root == null || !mod.root.isDirectory() || mod.root.file() == null) continue;
			Path modRoot = mod.root.file().toPath().toAbsolutePath().normalize();
			SpriteFolderMatch match = matchSpriteUnderRoot(normPath, modRoot);
			if (match == null) continue;

			int depth = modRoot.getNameCount();
			if (depth > bestDepth) {
				bestDepth = depth;
				matchedMod = mod.name;
				matchedOverride = match.override;
				ambiguous = false;
			} else if (depth == bestDepth && !mod.name.equals(matchedMod)) {
				ambiguous = true;
			}
		}
		if (ambiguous || matchedMod == null) return null;
		String regionName = applyModPrefixRule(baseName, matchedMod, matchedOverride);
		return regionName == null ? null : new ResolvedSprite(matchedMod, matchedOverride, regionName);
	}

	private static SpriteFolderMatch matchSpriteUnderRoot(Path normPath, Path root) {
		Path spritesOverride = root.resolve("sprites-override");
		if (normPath.startsWith(spritesOverride) && !normPath.equals(spritesOverride)) {
			return new SpriteFolderMatch(root, true);
		}
		Path sprites = root.resolve("sprites");
		if (normPath.startsWith(sprites) && !normPath.equals(sprites)) {
			return new SpriteFolderMatch(root, false);
		}
		return null;
	}

	/**
	 * 针对 JAR/ZIP 解压资产，基于归档解压根匹配顶层 {@code sprites/} 或 {@code sprites-override/}
	 * （对齐 Mindustry {@code Mods.resolveRoot}：仅归档根或唯一顶层目录下的 {@code sprites[-override]/}
	 * 生效，避免 {@code sprites/nested/sprites-override/...} 被误判为覆写）。
	 */
	private static SpriteFolderMatch resolveJarSpriteFolder(Path normPath, Path sourceJar) {
		Path extractRoot = findJarExtractRoot(normPath);
		if (extractRoot == null) return null;

		SpriteFolderMatch direct = matchSpriteUnderRoot(normPath, extractRoot);
		if (direct != null) return direct;

		String singleTopDir = findSingleTopDirInArchive(sourceJar);
		if (singleTopDir != null
			&& !"sprites".equals(singleTopDir)
			&& !"sprites-override".equals(singleTopDir)) {
			return matchSpriteUnderRoot(normPath, extractRoot.resolve(singleTopDir));
		}
		return null;
	}

	private static Path findJarExtractRoot(Path normPath) {
		Path hotswapRoot = Paths.get(System.getProperty("java.io.tmpdir"), "remold-hotswap")
			.toAbsolutePath().normalize();
		if (normPath.startsWith(hotswapRoot) && normPath.getNameCount() > hotswapRoot.getNameCount() + 1) {
			return hotswapRoot.resolve(normPath.getName(hotswapRoot.getNameCount()));
		}
		for (int i = 0; i < normPath.getNameCount() - 2; i++) {
			if ("remold-hotswap".equals(normPath.getName(i).toString())) {
				Path root = normPath.getRoot();
				Path sub = normPath.subpath(0, i + 2);
				return root != null ? root.resolve(sub) : sub;
			}
		}
		return null;
	}

	private static ResolvedSprite resolveFromMetadataDirs(
		Path normPath, String baseName, List<LoadedMod> enabledMods
	) {
		for (SpriteFolderMatch folder : findSpriteFoldersOuterToInner(normPath)) {
			String metaOwner = resolveOwnerFromMetadataDirs(folder.spriteRoot, enabledMods);
			if (metaOwner != null) {
				String regionName = applyModPrefixRule(baseName, metaOwner, folder.override);
				return regionName == null ? null : new ResolvedSprite(metaOwner, folder.override, regionName);
			}
		}
		return null;
	}

	private static List<SpriteFolderMatch> findSpriteFoldersOuterToInner(Path normPath) {
		List<SpriteFolderMatch> folders = new ArrayList<>();
		Path parent = normPath.getParent();
		while (parent != null && parent.getFileName() != null) {
			String seg = parent.getFileName().toString();
			if ("sprites-override".equalsIgnoreCase(seg) && parent.getParent() != null) {
				folders.add(new SpriteFolderMatch(parent.getParent(), true));
			} else if ("sprites".equalsIgnoreCase(seg) && parent.getParent() != null) {
				folders.add(new SpriteFolderMatch(parent.getParent(), false));
			}
			parent = parent.getParent();
		}
		Collections.reverse(folders);
		return folders;
	}

	private static String resolveJarModOwner(Path sourceJar, List<LoadedMod> enabledMods) {
		Path normJar = sourceJar.toAbsolutePath().normalize();
		String matched = null;
		for (LoadedMod mod : enabledMods) {
			if (mod.file == null || mod.file.file() == null) continue;
			Path modFile = mod.file.file().toPath().toAbsolutePath().normalize();
			if (normJar.equals(modFile)) {
				if (matched != null && !matched.equals(mod.name)) return null;
				matched = mod.name;
			}
		}
		if (matched != null) return matched;

		// 构建产物 JAR 路径与游戏加载的 mods/*.jar 路径不同时，读取归档内权威元数据
		String metaName = readModNameFromArchive(normJar);
		return metaName != null && isEnabledMod(metaName, enabledMods) ? metaName : null;
	}

	private static String resolveOwnerFromMetadataDirs(Path spriteRoot, List<LoadedMod> enabledMods) {
		if (spriteRoot == null) return null;
		List<Path> candidates = new ArrayList<>(3);
		candidates.add(spriteRoot);

		Path name = spriteRoot.getFileName();
		if (name != null && "assets".equalsIgnoreCase(name.toString()) && spriteRoot.getParent() != null) {
			candidates.add(spriteRoot.getParent());
		} else if (endsWithSegments(spriteRoot, "src", "main", "resources")
			|| endsWithSegments(spriteRoot, "build", "resources", "main")) {
			Path projectRoot = spriteRoot.getParent().getParent().getParent();
			if (projectRoot != null) {
				candidates.add(projectRoot);
				candidates.add(projectRoot.resolve("assets"));
			}
		}

		for (Path dir : candidates) {
			String metaName = readModNameFromDir(dir);
			if (metaName != null) {
				return isEnabledMod(metaName, enabledMods) ? metaName : null;
			}
		}
		return null;
	}

	private static boolean endsWithSegments(Path path, String a, String b, String c) {
		if (path == null || path.getNameCount() < 3) return false;
		int n = path.getNameCount();
		return a.equalsIgnoreCase(path.getName(n - 3).toString())
			&& b.equalsIgnoreCase(path.getName(n - 2).toString())
			&& c.equalsIgnoreCase(path.getName(n - 1).toString());
	}

	private static String readModNameFromDir(Path dir) {
		if (dir == null || !Files.isDirectory(dir)) return null;
		for (String metaFile : META_FILES) {
			Path p = dir.resolve(metaFile);
			if (!Files.isRegularFile(p)) continue;
			try {
				String text = Files.readString(p, StandardCharsets.UTF_8);
				return parseModNameFromMetaText(text);
			} catch (Throwable ignored) {
				return null;
			}
		}
		return null;
	}

	private static String readModNameFromArchive(Path archive) {
		if (archive == null || !Files.isRegularFile(archive)) return null;
		try (ZipFile zip = new ZipFile(archive.toFile())) {
			for (String metaFile : META_FILES) {
				ZipEntry direct = zip.getEntry(metaFile);
				if (direct != null && !direct.isDirectory()) {
					return readModNameFromZipEntry(zip, direct);
				}
			}
			// 匹配 Mindustry Mods.resolveRoot：若归档仅含唯一顶层目录，允许 <top>/<metaFile>
			String singleTopDir = findSingleTopDirInZip(zip);
			if (singleTopDir != null) {
				for (String metaFile : META_FILES) {
					ZipEntry nested = zip.getEntry(singleTopDir + "/" + metaFile);
					if (nested != null && !nested.isDirectory()) {
						return readModNameFromZipEntry(zip, nested);
					}
				}
			}
		} catch (IOException ignored) {
		}
		return null;
	}

	private static String findSingleTopDirInArchive(Path archive) {
		if (archive == null || !Files.isRegularFile(archive)) return null;
		try (ZipFile zip = new ZipFile(archive.toFile())) {
			return findSingleTopDirInZip(zip);
		} catch (IOException ignored) {
			return null;
		}
	}

	private static String findSingleTopDirInZip(ZipFile zip) {
		String singleTopDir = null;
		Enumeration<? extends ZipEntry> entries = zip.entries();
		while (entries.hasMoreElements()) {
			String en = entries.nextElement().getName();
			int slash = en.indexOf('/');
			if (slash <= 0) {
				return null;
			}
			String top = en.substring(0, slash);
			if (singleTopDir == null) {
				singleTopDir = top;
			} else if (!singleTopDir.equals(top)) {
				return null;
			}
		}
		return singleTopDir;
	}

	private static String readModNameFromZipEntry(ZipFile zip, ZipEntry entry) throws IOException {
		try (InputStream in = zip.getInputStream(entry)) {
			String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			return parseModNameFromMetaText(text);
		}
	}

	/** 与 Mindustry {@code Mods.findMeta} + {@code ModMeta.cleanup} + {@code Mods.loadMod} 同口径解析模组内部名。 */
	static String parseModNameFromMetaText(String text) {
		if (text == null || text.isEmpty()) return null;
		try {
			Jval root = Jval.read(text);
			if (root == null || !root.isObject()) return null;
			String raw = root.getString("name", null);
			return normalizeModName(raw);
		} catch (Throwable ignored) {
			return null;
		}
	}

	static String normalizeModName(String raw) {
		if (raw == null) return null;
		String stripped = Strings.stripColors(raw).trim();
		if (stripped.isEmpty()) return null;
		return stripped.toLowerCase(Locale.ROOT).replace(" ", "-");
	}

	/**
	 * Mindustry v160.5 {@code Mods.packSprites} 精确前缀规则：
	 * <ul>
	 *   <li>{@code sprites-override/}：不加模组前缀；</li>
	 *   <li>{@code sprites/}：若第一个 {@code '-'} 之后已以 {@code <modName>-} 开头（如 {@code block-beta-category-full}），
	 *       保留原名；否则加 {@code <modName>-} 前缀。</li>
	 * </ul>
	 */
	static String applyModPrefixRule(String baseName, String modName, boolean override) {
		if (baseName == null || baseName.isEmpty()) return null;
		if (override) return baseName;
		if (modName == null || modName.isEmpty()) return null;
		int hyphen = baseName.indexOf('-');
		if (hyphen != -1 && baseName.substring(hyphen + 1).startsWith(modName + "-")) {
			return baseName;
		}
		return modName + "-" + baseName;
	}

	private static List<LoadedMod> collectEnabledMods() {
		List<LoadedMod> out = new ArrayList<>();
		if (Vars.mods == null) return out;
		for (LoadedMod mod : Vars.mods.list()) {
			if (mod != null && mod.enabled() && mod.name != null && !mod.name.isEmpty()) {
				out.add(mod);
			}
		}
		return out;
	}

	private static boolean isEnabledMod(String modName, List<LoadedMod> enabledMods) {
		if (modName == null) return false;
		for (LoadedMod mod : enabledMods) {
			if (modName.equals(mod.name)) return true;
		}
		return false;
	}

	private static Path resolveSourceJar(Path originalPath, Path normalizedPath) {
		Method m = getSourceJarOfMethod();
		if (m == null) return null;
		try {
			Object r = m.invoke(null, originalPath);
			if (r instanceof Path) return (Path) r;
			if (!normalizedPath.equals(originalPath)) {
				Object r2 = m.invoke(null, normalizedPath);
				if (r2 instanceof Path) return (Path) r2;
			}
		} catch (Throwable ignored) {
		}
		return null;
	}

	private static Method getSourceJarOfMethod() {
		if (!sourceJarLookupResolved) {
			try {
				Class<?> agent = Class.forName("remold.RemoldAgent", false, TextureReloader.class.getClassLoader());
				sourceJarOfMethod = agent.getMethod("sourceJarOf", Path.class);
			} catch (Throwable ignored) {
				sourceJarOfMethod = null;
			} finally {
				sourceJarLookupResolved = true;
			}
		}
		return sourceJarOfMethod;
	}

	// ==================== 新增贴图（Standalone 注册） ====================

	/**
	 * 将尺寸发生变化的既有图集区域原地提升为独立纹理，避免往共享打包图集页写入导致越界污染相邻贴图。
	 * 若该区域此前曾被本类提升为独立纹理，则摘除并释放旧独立纹理；共享打包图集页永不释放。
	 */
	private static void promoteRegionToStandalone(AtlasRegion region, Pixmap pixmap) {
		Texture oldTexture = region.texture;
		Texture previous = addedTextures.get(region.name);

		Texture texture = new Texture(pixmap);
		texture.setFilter(linearFiltering() ? TextureFilter.linear : TextureFilter.nearest);
		if (Core.atlas.getTextures() != null) {
			Core.atlas.getTextures().add(texture);
		}

		region.set(texture);
		region.originalWidth = texture.width;
		region.originalHeight = texture.height;
		region.packedWidth = texture.width;
		region.packedHeight = texture.height;
		region.offsetX = 0f;
		region.offsetY = 0f;
		region.rotate = false;

		addedTextures.put(region.name, texture);

		if (previous != null && previous != texture
			&& (previous == oldTexture
				|| (Core.atlas.getTextures() != null && Core.atlas.getTextures().contains(previous)))) {
			if (Core.atlas.getTextures() != null) {
				Core.atlas.getTextures().remove(previous);
			}
			previous.dispose();
		}
	}

	/**
	 * 为图集里尚不存在的贴图注册一个独立区域，区域名由归属解析严格给出。
	 */
	private static boolean registerNewSprite(String regionName, Pixmap pixmap) {
		if (regionName == null || regionName.isEmpty()) {
			return false;
		}

		boolean existed = regionExists(regionName);
		if (existed && !addedTextures.containsKey(regionName)) {
			Log.warn("[Remold-Arc] New sprite '@' skipped: atlas region already exists and was not created by Remold.", regionName);
			return false;
		}

		// 独立纹理默认 clampToEdge，不需要像打包贴图那样做 bleed
		Texture texture = new Texture(pixmap);
		texture.setFilter(linearFiltering() ? TextureFilter.linear : TextureFilter.nearest);

		AtlasRegion region;
		Texture previous = addedTextures.get(regionName);
		Texture oldTexture = null;
		if (existed) {
			// 同名重建：原地改既有 region 的纹理与 UV，保持对象引用稳定（已持有它的 UI 会自动跟随）
			region = Core.atlas.find(regionName);
			oldTexture = region.texture;
			if (Core.atlas.getTextures() != null) {
				Core.atlas.getTextures().add(texture);
			}
			region.set(texture);
		} else {
			region = Core.atlas.addRegion(regionName, texture, 0, 0, texture.width, texture.height);
		}
		region.originalWidth = texture.width;
		region.originalHeight = texture.height;
		region.packedWidth = texture.width;
		region.packedHeight = texture.height;

		addedTextures.put(regionName, texture);
		// 丢掉该名字的 Drawable 缓存，避免拿到旧尺寸的 TextureRegionDrawable
		clearDrawable(regionName);

		if (previous != null && previous != texture
			&& (previous == oldTexture
				|| (Core.atlas.getTextures() != null && Core.atlas.getTextures().contains(previous)))) {
			// addRegion 会把纹理登记进 atlas.textures（atlas dispose 时统一释放），替换时必须自己摘掉并释放
			if (Core.atlas.getTextures() != null) {
				Core.atlas.getTextures().remove(previous);
			}
			previous.dispose();
		}

		Log.info("[Remold-Arc] Registered new sprite '@' (@x@, standalone texture outside the packed atlas page)",
			regionName, texture.width, texture.height);
		return true;
	}

	/** 文件名（不含扩展名）-> 区域基名。与 Mindustry 打包规则一致：遇到多余的 “.” 就截断（如 {@code icon.9} -> {@code icon}）。 */
	static String spriteBaseName(String fileNameWithoutExtension) {
		if (fileNameWithoutExtension == null) return "";
		int dot = fileNameWithoutExtension.indexOf('.');
		return dot >= 0 ? fileNameWithoutExtension.substring(0, dot) : fileNameWithoutExtension;
	}

	/** {@code sprites-override/} 下的贴图不加模组前缀，直接覆盖同名区域。 */
	static boolean isOverrideSprite(Path path) {
		if (path == null) return false;
		for (Path part : path) {
			if (part != null && "sprites-override".equalsIgnoreCase(part.toString())) return true;
		}
		return false;
	}

	/**
	 * 纯函数：推导新贴图应注册的区域名。返回 {@code null} 表示无法确定归属模组，调用方应拒绝注册。
	 *
	 * @param enabledMods      已启用模组的内部名
	 * @param siblingBaseNames 同目录下已存在贴图的基名
	 * @param regionExists     判断某名字是否已存在于图集
	 */
	static String resolveRegionName(String baseName, boolean override, Seq<String> enabledMods,
									Seq<String> siblingBaseNames, Predicate<String> regionExists) {
		if (baseName == null || baseName.isEmpty()) return null;
		if (override) return baseName;
		String prefix = inferModPrefix(enabledMods, siblingBaseNames, regionExists);
		return prefix == null ? null : applyModPrefixRule(baseName, prefix, false);
	}

	/**
	 * 纯函数：用「同目录兄弟贴图」反查目录所属模组。
	 *
	 * <p>兄弟贴图 {@code foo} 若能以 {@code <模组名>-foo} 命中图集，说明该目录就是这个模组的 {@code sprites/}。
	 * 没有兄弟能命中时，仅在只启用一个模组的情况下才认为无歧义。</p>
	 */
	static String inferModPrefix(Seq<String> enabledMods, Seq<String> siblingBaseNames, Predicate<String> regionExists) {
		if (enabledMods == null || enabledMods.isEmpty()) return null;
		if (siblingBaseNames != null && regionExists != null) {
			for (String sibling : siblingBaseNames) {
				if (sibling == null || sibling.isEmpty()) continue;
				for (String mod : enabledMods) {
					if (mod != null && regionExists.test(mod + "-" + sibling)) return mod;
				}
			}
		}
		return enabledMods.size == 1 ? enabledMods.first() : null;
	}

	private static boolean regionExists(String name) {
		return Core.atlas != null && name != null && Core.atlas.has(name);
	}

	private static boolean linearFiltering() {
		return Core.settings == null || Core.settings.getBool("linear", true);
	}

	private static void clearDrawable(String name) {
		try {
			if (Core.atlas != null && name != null) Core.atlas.getDrawables().remove(name);
		} catch (Throwable ignored) {
		}
	}

	private static void invalidateFloorRenderer() {
		try {
			if (Vars.renderer != null && Vars.renderer.blocks != null && Vars.renderer.blocks.floor != null) {
				Vars.renderer.blocks.floor.reload();
			}
		} catch (Throwable ignored) {
		}
	}

	private static void updateUnitClipSize(AtlasRegion region) {
		try {
			if (Vars.content != null) {
				Vars.content.units().each(u -> {
					if (u != null && (u.region == region || (u.name != null && u.name.equals(region.name)))) {
						u.clipSize = Math.max(region.width * 2f, u.clipSize);
					}
				});
			}
		} catch (Throwable ignored) {
		}
	}

	private static void clearDrawablesCache() {
		try {
			if (drawablesField != null && Core.atlas != null) {
				ObjectMap<?, ?> drawables = (ObjectMap<?, ?>) drawablesField.get(Core.atlas);
				if (drawables != null) {
					drawables.clear();
				}
			}
		} catch (Throwable ignored) {
		}
	}

	private static void reloadTexAndStyles() {
		try {
			Tex.load();
		} catch (Throwable ignored) {
		}
		try {
			Styles.load();
		} catch (Throwable ignored) {
		}
	}

	private static void reloadContent() {
		try {
			if (Vars.content != null) {
				Vars.content.each(c -> {
					if (c instanceof UnlockableContent) {
						UnlockableContent u = (UnlockableContent) c;
						try {
							u.load();
							u.loadIcon();
						} catch (Throwable ignored) {
						}
					}
				});
			}
		} catch (Throwable ignored) {
		}
	}
}
