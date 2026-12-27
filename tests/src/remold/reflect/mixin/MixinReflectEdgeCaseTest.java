package remold.reflect.mixin;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MixinReflectEdgeCaseTest {

	@BeforeEach
	void setUp() {
		MixinTargetIndex.reset();
		MixinConfigDiffer.clearPendingUnresolvedMixins();
	}

	@AfterEach
	void tearDown() {
		MixinTargetIndex.reset();
		MixinConfigDiffer.clearPendingUnresolvedMixins();
	}

	@Test
	void quotedArraySkipsValueMatchAndRejectsNonArrayValue() {
		String jsonWithValueCollision = """
			{
			  "package": "demo.mixin",
			  "mixins": ["client", "SharedMixin"],
			  "client": ["ClientOnlyMixin"]
			}
			""";
		assertEquals(List.of("ClientOnlyMixin"), MixinConfigDiffer.quotedArray(jsonWithValueCollision, "client"));
		assertEquals(Set.of("client", "SharedMixin", "ClientOnlyMixin"),
			MixinConfigDiffer.declaredMixinNames(jsonWithValueCollision, "CLIENT"));

		String jsonOnlyValueNoKey = """
			{
			  "package": "demo.mixin",
			  "mixins": ["client", "SharedMixin"]
			}
			""";
		assertEquals(List.of(), MixinConfigDiffer.quotedArray(jsonOnlyValueNoKey, "client"));
		assertEquals(Set.of("client", "SharedMixin"),
			MixinConfigDiffer.declaredMixinNames(jsonOnlyValueNoKey, "CLIENT"));

		String jsonNullClientBeforeServer = """
			{
			  "package": "demo.mixin",
			  "mixins": ["SharedMixin"],
			  "client": null,
			  "server": ["ServerOnlyMixin"]
			}
			""";
		assertNull(MixinConfigDiffer.quotedArray(jsonNullClientBeforeServer, "client"));
		assertNull(MixinConfigDiffer.declaredMixinNames(jsonNullClientBeforeServer, "CLIENT"));
		assertEquals(List.of("ServerOnlyMixin"), MixinConfigDiffer.quotedArray(jsonNullClientBeforeServer, "server"));
	}

	@Test
	void retryPendingRepublishesMixinTargetIndex(@TempDir Path tempDir) throws Exception {
		Path cfgFile = tempDir.resolve("demo.mixins.json");
		Files.writeString(cfgFile, """
			{
			  "package": "demo.mixin",
			  "mixins": ["DeferredMixin"]
			}
			""", StandardCharsets.UTF_8);

		FakeConfig config = new FakeConfig("demo.mixins.json", "demo.mixin.");
		config.registerOnPrepare.put("DeferredMixin", List.of("demo/TargetA"));
		FakeTransformer transformer = new FakeTransformer(List.of(config));

		FakeClassNode node = fakeMixinNode(List.of("demo/TargetA"));
		AtomicInteger loadCount = new AtomicInteger();
		List<String> scheduled = new ArrayList<>();
		MixinConfigContext ctx = new MixinConfigContext(
			transformer,
			"CLIENT",
			dot -> loadCount.getAndIncrement() == 0 ? null : node,
			null,
			null,
			null,
			scheduled::addAll);

		MixinConfigDiffer.onAssetsChanged(Set.of(cfgFile), ctx);
		assertEquals(Set.of("demo.mixin.DeferredMixin"), MixinConfigDiffer.pendingUnresolvedMixins());
		assertEquals(MixinTargetIndex.Lookup.NOT_TARGET, MixinTargetIndex.lookup("demo/TargetA"));

		MixinConfigDiffer.retryPending(ctx);
		assertTrue(MixinConfigDiffer.pendingUnresolvedMixins().isEmpty());
		assertEquals(List.of("demo.TargetA"), scheduled);
		assertEquals(MixinTargetIndex.Lookup.TARGET, MixinTargetIndex.lookup("demo/TargetA"));
	}

	@Test
	void configDifferRemovePreservesSharedUnhandledTarget(@TempDir Path tempDir) throws Exception {
		FakeConfig config = new FakeConfig("shared.mixins.json", "demo.mixin.");
		FakeMixinInfo first = new FakeMixinInfo("demo.mixin.FirstMixin", List.of("demo/SharedTarget"));
		FakeMixinInfo second = new FakeMixinInfo("demo.mixin.SecondMixin", List.of("demo/SharedTarget"));
		config.addExisting(first, "FirstMixin");
		config.addExisting(second, "SecondMixin");
		FakeTransformer transformer = new FakeTransformer(List.of(config));

		Path cfgFile = tempDir.resolve("shared.mixins.json");
		Files.writeString(cfgFile, """
			{
			  "package": "demo.mixin",
			  "mixins": ["SecondMixin"]
			}
			""", StandardCharsets.UTF_8);

		MixinConfigContext ctx = new MixinConfigContext(transformer, "CLIENT", dot -> null, null, null, null, null);
		MixinConfigDiffer.onAssetsChanged(Set.of(cfgFile), ctx);

		assertTrue(config.unhandledTargets.contains("demo.SharedTarget"),
			"Shared target must stay in unhandledTargets while SecondMixin still targets it");

		Files.writeString(cfgFile, """
			{
			  "package": "demo.mixin",
			  "mixins": []
			}
			""", StandardCharsets.UTF_8);
		MixinConfigDiffer.onAssetsChanged(Set.of(cfgFile), ctx);
		assertFalse(config.unhandledTargets.contains("demo.SharedTarget"),
			"Target should be removed from unhandledTargets once the last mixin targeting it is removed");
	}

	@Test
	void alignInterfacesLeavesStateUnchangedWhenAddInterfaceFails() {
		FakeClassInfo classInfo = new FakeClassInfo(Set.of("demo/IfaceA"), "demo/IfaceFail");
		FakeMixinInfo info = new FakeMixinInfo("demo.mixin.IfaceMixin", List.of("demo/TargetA"));
		info.state = new FakeState(Set.of("demo/IfaceA"));
		info.info = classInfo;

		Set<String> requested = new LinkedHashSet<>(List.of("demo/IfaceB", "demo/IfaceFail"));
		boolean ok = MixinReloadPolicy.alignInterfaces(info, requested);
		assertFalse(ok);
		assertEquals(Set.of("demo/IfaceA"), info.state.interfaces,
			"state.interfaces must remain unchanged when addInterface fails midway");
		assertEquals(Set.of("demo/IfaceA"), classInfo.interfaces,
			"classInfo.interfaces must roll back partially added interfaces on failure");
	}

	@Test
	void retargetApplyAndRollbackPreserveSharedUnhandledTargets() {
		FakeConfig config = new FakeConfig("retarget.mixins.json", "demo.mixin.");
		FakeMixinInfo moving = new FakeMixinInfo("demo.mixin.MovingMixin", List.of("demo/OldTarget"));
		FakeMixinInfo staysOnOld = new FakeMixinInfo("demo.mixin.OldPeerMixin", List.of("demo/OldTarget"));
		FakeMixinInfo alreadyOnNew = new FakeMixinInfo("demo.mixin.NewPeerMixin", List.of("demo/NewTarget"));
		config.addExisting(moving, "MovingMixin");
		config.addExisting(staysOnOld, "OldPeerMixin");
		config.addExisting(alreadyOnNew, "NewPeerMixin");
		FakeTransformer transformer = new FakeTransformer(List.of(config));

		FakeClassInfo oldCi = new FakeClassInfo(Set.of(), null);
		oldCi.mixins.add(moving);
		FakeClassInfo newCi = new FakeClassInfo(Set.of(), null);

		FakeClassNode newNode = fakeMixinNode(List.of("demo/NewTarget"));
		MixinRetarget.Result result = MixinRetarget.apply(
			transformer, "demo.mixin.MovingMixin", newNode, null, null, null,
			internal -> "demo/OldTarget".equals(internal) ? oldCi : "demo/NewTarget".equals(internal) ? newCi : null);
		assertNotNull(result);
		assertTrue(config.unhandledTargets.contains("demo.OldTarget"),
			"OldTarget must remain in unhandledTargets because OldPeerMixin still targets it");
		assertTrue(config.unhandledTargets.contains("demo.NewTarget"));

		MixinRetarget.rollback(transformer, "demo.mixin.MovingMixin", result);
		assertTrue(config.unhandledTargets.contains("demo.NewTarget"),
			"Rollback must preserve pre-existing NewTarget in unhandledTargets owned by NewPeerMixin");
		assertTrue(config.unhandledTargets.contains("demo.OldTarget"));
	}

	@Test
	void newMixinRegistrarRollbackPreservesSharedUnhandledTarget() {
		FakeConfig config = new FakeConfig("reg.mixins.json", "demo.mixin.");
		FakeMixinInfo existing = new FakeMixinInfo("demo.mixin.ExistingMixin", List.of("demo/SharedTarget"));
		config.addExisting(existing, "ExistingMixin");
		config.registerOnPrepare.put("BadMixin", List.of("demo/SharedTarget"));
		config.failValidateFor.add("demo.mixin.BadMixin");
		FakeTransformer transformer = new FakeTransformer(List.of(config));

		FakeClassNode node = fakeMixinNode(List.of("demo/SharedTarget"));
		List<String> registered = NewMixinRegistrar.tryRegister(
			transformer, "demo.mixin.BadMixin", node, null, null, null);
		assertTrue(registered.isEmpty());
		assertTrue(config.unhandledTargets.contains("demo.SharedTarget"),
			"Rollback of failed new mixin must not remove unhandledTargets still owned by ExistingMixin");
	}

	private static FakeClassNode fakeMixinNode(List<String> internalTargets) {
		FakeAnnotationNode ann = new FakeAnnotationNode();
		ann.desc = "Lorg/spongepowered/asm/mixin/Mixin;";
		ann.values = List.of("targets", internalTargets);
		FakeClassNode node = new FakeClassNode();
		node.invisibleAnnotations = List.of(ann);
		return node;
	}

	static final class FakeTransformer {
		final FakeProcessor processor;

		FakeTransformer(List<FakeConfig> configs) {
			this.processor = new FakeProcessor(configs);
		}
	}

	static final class FakeProcessor {
		final List<FakeConfig> configs;
		final Object extensions = new Object();

		FakeProcessor(List<FakeConfig> configs) {
			this.configs = configs;
		}
	}

	static final class FakeConfig {
		final String name;
		final String mixinPackage;
		final List<FakeMixinInfo> mixins = new ArrayList<>();
		final Map<String, List<FakeMixinInfo>> mixinMapping = new LinkedHashMap<>();
		final Set<String> unhandledTargets = new LinkedHashSet<>();
		final List<String> mixinClasses = new ArrayList<>();
		final Set<String> globalMixinList = new LinkedHashSet<>();
		final Map<String, List<String>> registerOnPrepare = new LinkedHashMap<>();
		final Set<String> failValidateFor = new LinkedHashSet<>();
		boolean prepared = true;

		FakeConfig(String name, String mixinPackage) {
			this.name = name;
			this.mixinPackage = mixinPackage;
		}

		String getName() {
			return this.name;
		}

		String getMixinPackage() {
			return this.mixinPackage;
		}

		void addExisting(FakeMixinInfo info, String relativeName) {
			this.mixins.add(info);
			this.mixinClasses.add(relativeName);
			this.globalMixinList.add(info.className);
			for (String target : info.targetClassNames) {
				String dot = target.replace('/', '.');
				this.mixinMapping.computeIfAbsent(dot, k -> new ArrayList<>()).add(info);
				this.unhandledTargets.add(dot);
			}
		}

		void prepare(Object extensions) {
			this.prepared = true;
			for (String rel : new ArrayList<>(this.mixinClasses)) {
				String full = this.mixinPackage + rel;
				boolean exists = this.mixins.stream().anyMatch(m -> m.className.equals(full));
				if (exists) {
					continue;
				}
				List<String> targets = this.registerOnPrepare.get(rel);
				if (targets == null) {
					continue;
				}
				FakeMixinInfo info = new FakeMixinInfo(full, targets);
				info.failValidate = this.failValidateFor.contains(full);
				this.mixins.add(info);
				this.globalMixinList.add(full);
				for (String target : targets) {
					String dot = target.replace('/', '.');
					this.mixinMapping.computeIfAbsent(dot, k -> new ArrayList<>()).add(info);
					this.unhandledTargets.add(dot);
				}
			}
		}
	}

	static final class FakeMixinInfo {
		final String className;
		final List<Object> targetClasses = new ArrayList<>();
		final List<String> targetClassNames = new ArrayList<>();
		FakeState state;
		FakeClassInfo info;
		boolean failValidate;

		FakeMixinInfo(String className, List<String> internalTargets) {
			this.className = className;
			this.targetClassNames.addAll(internalTargets);
		}

		String getClassName() {
			return this.className;
		}

		List<String> getTargetClasses() {
			return this.targetClassNames;
		}

		void validate() {
			if (this.failValidate) {
				throw new IllegalStateException("validation failed");
			}
		}
	}

	static final class FakeState {
		final Set<String> interfaces = new LinkedHashSet<>();

		FakeState(Set<String> initial) {
			this.interfaces.addAll(initial);
		}
	}

	static final class FakeClassInfo {
		final Set<String> interfaces = new LinkedHashSet<>();
		final Set<Object> mixins = new LinkedHashSet<>();
		final String failOnInterface;

		FakeClassInfo(Set<String> initial, String failOnInterface) {
			this.interfaces.addAll(initial);
			this.failOnInterface = failOnInterface;
		}

		void addInterface(String name) {
			if (name.equals(this.failOnInterface)) {
				throw new IllegalStateException("boom");
			}
			this.interfaces.add(name);
		}
	}

	static final class FakeClassNode {
		List<FakeAnnotationNode> invisibleAnnotations = List.of();
		List<FakeAnnotationNode> visibleAnnotations = List.of();
	}

	static final class FakeAnnotationNode {
		String desc;
		List<Object> values;
	}
}
