package remold.arc;

import arc.Core;
import arc.files.Fi;
import arc.graphics.GL20;
import arc.graphics.Texture;
import arc.graphics.g2d.TextureAtlas;
import arc.graphics.g2d.TextureAtlas.AtlasRegion;
import arc.mock.MockGL20;
import arc.util.ArcNativesLoader;
import mindustry.Vars;
import mindustry.mod.Mods;
import mindustry.mod.Mods.LoadedMod;
import mindustry.mod.Mods.ModMeta;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.Buffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import remold.RemoldAgent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real Mindustry v160.5 {@link TextureAtlas} + {@link Texture} + PNG decode regression tests for
 * {@link TextureReloader} mod ownership resolution, naming rules, dev directories, JAR mods,
 * new-sprite registration, and fail-closed unknown-owner refusal.
 */
@DisplayName("Mindustry Texture Ownership & Naming")
public class TextureOwnershipTest {

	private static final class RecordingGL extends MockGL20 {
		int lastX = -1;
		int lastY = -1;
		int lastSubImageTex = -1;
		int boundTexture = -1;
		int subImageCalls;
		int texImageCalls;
		int nextTexId = 1;
		final List<Integer> deletedTextures = new ArrayList<>();

		@Override
		public int glGenTexture() {
			return nextTexId++;
		}

		@Override
		public void glBindTexture(int target, int texture) {
			this.boundTexture = texture;
		}

		@Override
		public void glTexImage2D(
			int target, int level, int internalformat, int width, int height, int border, int format, int type, Buffer pixels
		) {
			this.texImageCalls++;
		}

		@Override
		public void glTexSubImage2D(
			int target, int level, int x, int y, int width, int height, int format, int type, Buffer data
		) {
			this.lastX = x;
			this.lastY = y;
			this.lastSubImageTex = boundTexture;
			this.subImageCalls++;
		}

		@Override
		public void glDeleteTexture(int texture) {
			this.deletedTextures.add(texture);
		}

		void reset() {
			lastX = -1;
			lastY = -1;
			lastSubImageTex = -1;
			subImageCalls = 0;
			texImageCalls = 0;
			deletedTextures.clear();
		}
	}

	private GL20 origGl;
	private GL20 origGl20;
	private TextureAtlas origAtlas;
	private Mods origMods;
	private RecordingGL gl;
	private Path tempRoot;
	private Path alphaDir;
	private Path betaDir;
	private Path gammaJar;

	@BeforeEach
	void setUp() throws Exception {
		ArcNativesLoader.load();
		origGl = Core.gl;
		origGl20 = Core.gl20;
		origAtlas = Core.atlas;
		origMods = Vars.mods;

		gl = new RecordingGL();
		Core.gl = gl;
		Core.gl20 = gl;
		Core.atlas = new TextureAtlas();
		Texture page = new Texture(64, 16);
		Core.atlas.addRegion("copper-wall", page, 0, 0, 2, 2);
		Core.atlas.addRegion("alpha-copper-wall", page, 2, 0, 2, 2);
		Core.atlas.addRegion("beta-copper-wall", page, 4, 0, 2, 2);
		Core.atlas.addRegion("alpha-shared", page, 6, 0, 2, 2);
		Core.atlas.addRegion("beta-shared", page, 8, 0, 2, 2);
		Core.atlas.addRegion("unrelated", page, 10, 0, 2, 2);
		Core.atlas.addRegion("block-beta-category-full", page, 12, 0, 2, 2);
		Core.atlas.addRegion("beta-block-beta-category-full", page, 14, 0, 2, 2);
		Core.atlas.addRegion("gamma-copper-wall", page, 16, 0, 2, 2);

		Vars.mods = new Mods();
		tempRoot = Files.createTempDirectory("remold-sprite-own-");
		alphaDir = tempRoot.resolve("alpha");
		betaDir = tempRoot.resolve("beta");
		gammaJar = tempRoot.resolve("mods").resolve("gamma.jar");
		Files.createDirectories(alphaDir);
		Files.createDirectories(betaDir);
		writeMinimalModJar(gammaJar, "gamma");

		addDirectoryMod("alpha", alphaDir);
		addDirectoryMod("beta", betaDir);
		addJarMod("gamma", gammaJar);
	}

	@AfterEach
	void tearDown() throws Exception {
		Core.gl = origGl;
		Core.gl20 = origGl20;
		Core.atlas = origAtlas;
		Vars.mods = origMods;
		deleteTree(tempRoot);
	}

	@Test
	@DisplayName("ordinary sprites write only to their owning mod region, never vanilla or another mod")
	void ordinarySpritesWriteToOwningModNotVanillaOrOtherMod() throws Exception {
		// Precondition baseline
		assertEquals(0, Core.atlas.find("copper-wall").getX());
		assertEquals(2, Core.atlas.find("alpha-copper-wall").getX());
		assertEquals(4, Core.atlas.find("beta-copper-wall").getX());
		assertEquals(6, Core.atlas.find("alpha-shared").getX());
		assertEquals(8, Core.atlas.find("beta-shared").getX());

		// 1. beta/sprites/copper-wall.png -> must hit beta-copper-wall (x=4), NOT vanilla (x=0)
		Path betaWall = writePng(betaDir.resolve("sprites/copper-wall.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(betaWall));
		assertEquals(4, gl.lastX, "beta/sprites/copper-wall must upload to beta-copper-wall (x=4)");
		assertEquals(1, gl.subImageCalls);

		// 2. beta/sprites/shared.png -> must hit beta-shared (x=8), NOT alpha-shared (x=6)
		Path betaShared = writePng(betaDir.resolve("sprites/shared.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(betaShared));
		assertEquals(8, gl.lastX, "beta/sprites/shared must upload to beta-shared (x=8)");
		assertEquals(1, gl.subImageCalls);

		// 3. Nested subfolder under sprites/ still maps to owning mod
		Path nested = writePng(betaDir.resolve("sprites/blocks/walls/copper-wall.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(nested));
		assertEquals(4, gl.lastX, "nested beta/sprites/blocks/walls/copper-wall must upload to x=4");
		assertEquals(1, gl.subImageCalls);
	}

	@Test
	@DisplayName("sprites-override targets unprefixed region and category-prefixed names keep Mindustry convention")
	void overrideAndCategoryPrefixControls() throws Exception {
		// sprites-override hits vanilla copper-wall (x=0)
		Path overrideWall = writePng(betaDir.resolve("sprites-override/copper-wall.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(overrideWall));
		assertEquals(0, gl.lastX, "beta/sprites-override/copper-wall must upload to vanilla x=0");
		assertEquals(1, gl.subImageCalls);

		// unrelated override hits x=10
		Path overrideUnrelated = writePng(betaDir.resolve("sprites-override/unrelated.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(overrideUnrelated));
		assertEquals(10, gl.lastX);
		assertEquals(1, gl.subImageCalls);

		// Mindustry category-prefix rule: block-beta-category-full does NOT receive another beta- prefix
		Path catPrefixed = writePng(betaDir.resolve("sprites/block-beta-category-full.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(catPrefixed));
		assertEquals(12, gl.lastX, "block-beta-category-full must upload to x=12, not beta-block-... (x=14)");
		assertEquals(1, gl.subImageCalls);
	}

	@Test
	@DisplayName("unproven owner directory is refused fail-closed without touching vanilla or registering new sprite")
	void unprovenOwnerMustRefuse() throws Exception {
		Path unknownExisting = writePng(tempRoot.resolve("unknown/sprites/copper-wall.png"));
		gl.reset();
		assertFalse(TextureReloader.reloadTexture(unknownExisting),
			"Unproven directory must refuse instead of overwriting vanilla copper-wall");
		assertEquals(-1, gl.lastX);
		assertEquals(0, gl.subImageCalls);

		Path unknownNew = writePng(tempRoot.resolve("unknown/sprites/brand-new-unknown.png"));
		gl.reset();
		assertFalse(TextureReloader.reloadTexture(unknownNew),
			"Unproven directory must refuse new sprite registration");
		assertFalse(Core.atlas.has("brand-new-unknown"));
		assertFalse(Core.atlas.has("alpha-brand-new-unknown"));
		assertFalse(Core.atlas.has("beta-brand-new-unknown"));
	}

	@Test
	@DisplayName("dev asset directory proves JAR mod ownership via mod.hjson regardless of folder name")
	void devDirectoryProvesJarModOwnershipViaMetadata() throws Exception {
		// Folder name intentionally does NOT match mod name ("gamma") to prove metadata is used, not folder guessing
		Path devWorkspace = tempRoot.resolve("my-local-checkout-copy");
		Files.createDirectories(devWorkspace);
		Files.writeString(devWorkspace.resolve("mod.hjson"), "name: \"[red]Gamma\"\ndisplayName: Gamma Mod\n");

		Path devSprite = writePng(devWorkspace.resolve("assets/sprites/copper-wall.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(devSprite),
			"Dev asset dir with mod.hjson must resolve loaded JAR mod 'gamma'");
		assertEquals(16, gl.lastX, "Must upload to gamma-copper-wall (x=16), not vanilla (x=0)");
		assertEquals(1, gl.subImageCalls);

		// New sprite in dev dir must also register under gamma- prefix
		Path devNew = writePng(devWorkspace.resolve("assets/sprites/dev-new-turret.png"));
		assertTrue(TextureReloader.reloadTexture(devNew));
		assertTrue(Core.atlas.has("gamma-dev-new-turret"),
			"New sprite in dev dir must register as gamma-dev-new-turret");
		assertNotNull(Core.atlas.find("gamma-dev-new-turret").texture);
	}

	@Test
	@DisplayName("new sprite registration works for directory mod including category-prefixed names")
	void newSpriteRegistrationPreservesOwnershipAndCategoryRule() throws Exception {
		Path newOrdinary = writePng(betaDir.resolve("sprites/fresh-block.png"));
		assertTrue(TextureReloader.reloadTexture(newOrdinary));
		assertTrue(Core.atlas.has("beta-fresh-block"));
		assertFalse(Core.atlas.has("fresh-block"));

		Path newCat = writePng(betaDir.resolve("sprites/block-beta-fresh-cat.png"));
		assertTrue(TextureReloader.reloadTexture(newCat));
		assertTrue(Core.atlas.has("block-beta-fresh-cat"),
			"Category-prefixed new sprite must not receive duplicate beta- prefix");
		assertFalse(Core.atlas.has("beta-block-beta-fresh-cat"));
	}

	@Test
	@DisplayName("explicit registered asset root resolves mod ownership without local mod.hjson")
	void explicitRegisteredAssetRootResolvesOwnership() throws Exception {
		Path customRoot = tempRoot.resolve("custom-assets-dir");
		Path sprite = writePng(customRoot.resolve("sprites/copper-wall.png"));

		// Before registration: unproven -> refused
		gl.reset();
		assertFalse(TextureReloader.reloadTexture(sprite));
		assertEquals(0, gl.subImageCalls);

		TextureReloader.registerAssetRoot(customRoot, "gamma");
		try {
			gl.reset();
			assertTrue(TextureReloader.reloadTexture(sprite));
			assertEquals(16, gl.lastX, "Registered asset root must target gamma-copper-wall (x=16)");
			assertEquals(1, gl.subImageCalls);
		} finally {
			TextureReloader.unregisterAssetRoot(customRoot);
		}

		// After unregistration: refused again
		gl.reset();
		assertFalse(TextureReloader.reloadTexture(sprite));
		assertEquals(0, gl.subImageCalls);
	}

	@Test
	@DisplayName("JAR mod extracted asset resolves ownership via JarExtractor and RemoldAgent.sourceJarOf")
	void jarModExtractedAssetResolvesViaSourceJarOf() throws Exception {
		Path jarWithSprite = tempRoot.resolve("mods").resolve("gamma.jar");
		byte[] pngBytes = Files.readAllBytes(writePng(tempRoot.resolve("tmp-src.png")));
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarWithSprite))) {
			jos.putNextEntry(new JarEntry("sprites/copper-wall.png"));
			jos.write(pngBytes);
			jos.closeEntry();
		}

		// Invoke package-private JarExtractor.extract(jarWithSprite) as the real watcher pipeline does
		Class<?> extractor = Class.forName("remold.JarExtractor");
		Method extract = extractor.getDeclaredMethod("extract", Path.class);
		extract.setAccessible(true);
		extract.invoke(null, jarWithSprite);

		// Locate the extracted sprite under tmpdir and verify RemoldAgent.sourceJarOf resolves back to gamma.jar
		Method tmpToJar = extractor.getDeclaredMethod("tmpToJar");
		tmpToJar.setAccessible(true);
		@SuppressWarnings("unchecked")
		Map<Path, Path> map = (Map<Path, Path>) tmpToJar.invoke(null);
		Path extractedSprite = null;
		for (Map.Entry<Path, Path> e : map.entrySet()) {
			if (jarWithSprite.equals(e.getValue()) && e.getKey().toString().endsWith("copper-wall.png")) {
				extractedSprite = e.getKey();
				break;
			}
		}
		assertNotNull(extractedSprite, "JarExtractor must record tmpToJar for extracted sprite assets");
		assertEquals(jarWithSprite, RemoldAgent.sourceJarOf(extractedSprite));

		// Notice this JAR intentionally has NO mod.hjson inside it, proving Tier 3 exact JAR-file match works!
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(extractedSprite),
			"Extracted JAR asset must resolve loaded JAR mod 'gamma' via sourceJarOf");
		assertEquals(16, gl.lastX, "Must upload to gamma-copper-wall (x=16), not vanilla (x=0)");
		assertEquals(1, gl.subImageCalls);
	}

	@Test
	@DisplayName("R07: Tier 2 dimension change promotes to standalone texture without overflowing packed atlas page")
	void tier2DimensionChangePromotesToStandaloneWithoutCorruptingAtlasPage() throws Exception {
		AtlasRegion betaWallRegion = Core.atlas.find("beta-copper-wall");
		AtlasRegion neighborRegion = Core.atlas.find("alpha-shared");
		Texture packedPage = betaWallRegion.texture;
		int packedPageHandle = packedPage.getTextureObjectHandle();

		// Precondition baseline: both sprites share packedPage (beta-copper-wall at x=4, w=2; neighbor at x=6, w=2)
		assertSame(packedPage, neighborRegion.texture);
		assertEquals(4, betaWallRegion.getX());
		assertEquals(2, betaWallRegion.width);
		assertEquals(2, betaWallRegion.height);
		assertEquals(6, neighborRegion.getX());
		assertEquals(2, neighborRegion.width);

		// 1. Dimension change (2x2 -> 4x2): MUST promote to standalone texture, NEVER draw onto packedPage!
		Path wall4x2 = writePng(betaDir.resolve("sprites/copper-wall.png"), 4, 2);
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(wall4x2));
		assertEquals(0, gl.subImageCalls,
			"Tier 2 size change MUST NOT call glTexSubImage2D on the shared packed atlas page");
		assertNotEquals(packedPage, betaWallRegion.texture,
			"Tier 2 size change MUST allocate a dedicated standalone Texture");
		assertEquals(4, betaWallRegion.width, "Region width must update to 4");
		assertEquals(2, betaWallRegion.height, "Region height must update to 2");
		assertEquals(4, betaWallRegion.originalWidth);
		assertEquals(2, betaWallRegion.originalHeight);
		assertEquals(4, betaWallRegion.packedWidth);
		assertEquals(2, betaWallRegion.packedHeight);
		assertEquals(0, betaWallRegion.getX());
		assertEquals(0, betaWallRegion.getY());
		assertTrue(Core.atlas.getTextures().contains(packedPage),
			"Shared packed atlas page must remain in atlas textures");
		assertTrue(Core.atlas.getTextures().contains(betaWallRegion.texture),
			"Promoted standalone texture must be tracked in atlas textures");
		assertFalse(gl.deletedTextures.contains(packedPageHandle),
			"Shared packed atlas page must NEVER be disposed");
		// Adjacent sprite at x=6 must remain intact on packedPage
		assertSame(packedPage, neighborRegion.texture);
		assertEquals(6, neighborRegion.getX());
		assertEquals(2, neighborRegion.width);

		Texture standalone1 = betaWallRegion.texture;
		int standalone1Handle = standalone1.getTextureObjectHandle();

		// 2. Subsequent edit with SAME dimensions (4x2 -> 4x2, Tier 1 on promoted standalone):
		// must update standalone1 at (0,0) and NEVER touch packedPage
		Path wall4x2Again = writePng(betaDir.resolve("sprites/copper-wall.png"), 4, 2);
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(wall4x2Again));
		assertEquals(1, gl.subImageCalls);
		assertEquals(standalone1Handle, gl.lastSubImageTex,
			"Same-size reload after promotion must draw to standalone texture, not packed atlas page");
		assertEquals(0, gl.lastX);
		assertEquals(0, gl.lastY);
		assertSame(standalone1, betaWallRegion.texture);

		// 3. Subsequent edit with DIFFERENT dimensions again (4x2 -> 6x4, Tier 2 on promoted standalone):
		// must allocate standalone2, dispose standalone1, and NEVER dispose packedPage
		Path wall6x4 = writePng(betaDir.resolve("sprites/copper-wall.png"), 6, 4);
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(wall6x4));
		assertEquals(0, gl.subImageCalls, "Second Tier 2 promotion must not glTexSubImage2D");
		assertNotEquals(standalone1, betaWallRegion.texture);
		assertNotEquals(packedPage, betaWallRegion.texture);
		assertEquals(6, betaWallRegion.width);
		assertEquals(4, betaWallRegion.height);
		assertTrue(gl.deletedTextures.contains(standalone1Handle),
			"Previous standalone texture must be disposed on second Tier 2 promotion");
		assertFalse(Core.atlas.getTextures().contains(standalone1),
			"Previous standalone texture must be removed from atlas textures");
		assertTrue(Core.atlas.getTextures().contains(betaWallRegion.texture));
		assertTrue(Core.atlas.getTextures().contains(packedPage));
		assertFalse(gl.deletedTextures.contains(packedPageHandle),
			"Shared packed atlas page must STILL never be disposed");
	}

	@Test
	@DisplayName("R08: nested sprites-override under sprites/ stays mod-prefixed for JAR archives and dev directories")
	void nestedSpritesOverrideUnderSpritesStaysModPrefixedForJarAndDevDir() throws Exception {
		// Precondition baseline
		assertEquals(0, Core.atlas.find("copper-wall").getX());
		assertEquals(16, Core.atlas.find("gamma-copper-wall").getX());

		byte[] pngBytes = Files.readAllBytes(writePng(tempRoot.resolve("r08-src.png")));

		// 1. JAR with sprites/nested/sprites-override/copper-wall.png -> gamma-copper-wall (x=16), NOT vanilla (x=0)
		Path jarWithNested = tempRoot.resolve("mods").resolve("gamma.jar");
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarWithNested))) {
			jos.putNextEntry(new JarEntry("sprites/nested/sprites-override/copper-wall.png"));
			jos.write(pngBytes);
			jos.closeEntry();
		}
		Path extractedNested = extractJarAndFind(jarWithNested, "copper-wall.png");
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(extractedNested),
			"JAR sprites/nested/sprites-override/copper-wall.png must resolve to gamma");
		assertEquals(16, gl.lastX,
			"JAR sprites/nested/sprites-override/copper-wall.png must upload to gamma-copper-wall (x=16), NOT vanilla (x=0)");
		assertEquals(1, gl.subImageCalls);

		// 2. Single-top-dir JAR (Mods.resolveRoot): gamma-mod/sprites/nested/sprites-override/copper-wall.png -> x=16
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarWithNested))) {
			jos.putNextEntry(new JarEntry("gamma-mod/mod.hjson"));
			jos.write("name: gamma\n".getBytes());
			jos.closeEntry();
			jos.putNextEntry(new JarEntry("gamma-mod/sprites/nested/sprites-override/copper-wall.png"));
			jos.write(pngBytes);
			jos.closeEntry();
		}
		Path extractedSingleTop = extractJarAndFind(jarWithNested, "copper-wall.png");
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(extractedSingleTop));
		assertEquals(16, gl.lastX,
			"Single-top-dir JAR sprites/nested/sprites-override/copper-wall.png must upload to gamma-copper-wall (x=16)");
		assertEquals(1, gl.subImageCalls);

		// 3. Control: genuine top-level sprites-override/copper-wall.png in JAR -> vanilla (x=0)
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarWithNested))) {
			jos.putNextEntry(new JarEntry("sprites-override/copper-wall.png"));
			jos.write(pngBytes);
			jos.closeEntry();
		}
		Path extractedOverride = extractJarAndFind(jarWithNested, "copper-wall.png");
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(extractedOverride));
		assertEquals(0, gl.lastX,
			"Top-level JAR sprites-override/copper-wall.png must upload to vanilla copper-wall (x=0)");
		assertEquals(1, gl.subImageCalls);

		// 4. Dev directory (Tier 4 metadata): assets/sprites/nested/sprites-override/copper-wall.png -> x=16
		Path devWorkspace = tempRoot.resolve("dev-gamma-nested");
		Files.createDirectories(devWorkspace);
		Files.writeString(devWorkspace.resolve("mod.hjson"), "name: gamma\n");

		Path devNestedAssets = writePng(devWorkspace.resolve("assets/sprites/nested/sprites-override/copper-wall.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(devNestedAssets),
			"Dev assets/sprites/nested/sprites-override/copper-wall.png must resolve via outer mod.hjson");
		assertEquals(16, gl.lastX,
			"Dev assets/sprites/nested/sprites-override/copper-wall.png must upload to gamma-copper-wall (x=16)");
		assertEquals(1, gl.subImageCalls);

		Path devNestedRoot = writePng(devWorkspace.resolve("sprites/nested/sprites-override/copper-wall.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(devNestedRoot));
		assertEquals(16, gl.lastX,
			"Dev sprites/nested/sprites-override/copper-wall.png must upload to gamma-copper-wall (x=16)");
		assertEquals(1, gl.subImageCalls);

		// 5. Dev directory control: assets/sprites-override/nested/sprites/copper-wall.png -> vanilla (x=0)
		Path devOverrideNested = writePng(devWorkspace.resolve("assets/sprites-override/nested/sprites/copper-wall.png"));
		gl.reset();
		assertTrue(TextureReloader.reloadTexture(devOverrideNested));
		assertEquals(0, gl.lastX,
			"Dev assets/sprites-override/nested/sprites/copper-wall.png must upload to vanilla copper-wall (x=0)");
		assertEquals(1, gl.subImageCalls);
	}

	private static Path extractJarAndFind(Path jarFile, String suffix) throws Exception {
		Class<?> extractor = Class.forName("remold.JarExtractor");
		Method extract = extractor.getDeclaredMethod("extract", Path.class);
		extract.setAccessible(true);
		extract.invoke(null, jarFile);

		Method tmpToJar = extractor.getDeclaredMethod("tmpToJar");
		tmpToJar.setAccessible(true);
		@SuppressWarnings("unchecked")
		Map<Path, Path> map = (Map<Path, Path>) tmpToJar.invoke(null);
		for (Map.Entry<Path, Path> e : map.entrySet()) {
			if (jarFile.equals(e.getValue()) && e.getKey().toString().endsWith(suffix)) {
				return e.getKey();
			}
		}
		throw new AssertionError("No extracted entry ending with " + suffix + " for " + jarFile);
	}

	private static void addDirectoryMod(String name, Path root) {
		ModMeta meta = new ModMeta();
		meta.name = name;
		Fi fi = new Fi(root.toFile());
		Vars.mods.list().add(new LoadedMod(fi, fi, null, null, meta));
	}

	private static void addJarMod(String name, Path jarFile) {
		ModMeta meta = new ModMeta();
		meta.name = name;
		Fi file = new Fi(jarFile.toFile());
		// Simulate JAR mod: root is NOT a directory on disk (file is the .jar)
		Vars.mods.list().add(new LoadedMod(file, file, null, null, meta));
	}

	private static void writeMinimalModJar(Path jarFile, String modName) throws IOException {
		Files.createDirectories(jarFile.getParent());
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarFile))) {
			jos.putNextEntry(new JarEntry("mod.hjson"));
			jos.write(("name: " + modName + "\n").getBytes());
			jos.closeEntry();
		}
	}

	private static Path writePng(Path target) throws IOException {
		return writePng(target, 2, 2);
	}

	private static Path writePng(Path target, int width, int height) throws IOException {
		Files.createDirectories(target.getParent());
		BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
		img.setRGB(0, 0, 0xffff0000);
		ImageIO.write(img, "PNG", target.toFile());
		return target;
	}

	private static void deleteTree(Path root) throws IOException {
		if (root == null || !Files.exists(root)) return;
		try (var stream = Files.walk(root)) {
			stream.sorted(Comparator.reverseOrder()).forEach(p -> {
				try { Files.deleteIfExists(p); } catch (IOException ignored) { }
			});
		}
	}
}
