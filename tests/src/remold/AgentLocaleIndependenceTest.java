package remold;

import java.util.LinkedHashSet;
import java.util.Locale;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 默认 Locale 不得影响 agent 侧配置解析与插件匹配。
 *
 * <p>土耳其语 Locale（tr-TR）会把 {@code I} 小写成无点 {@code ı}；任何走默认 Locale 的
 * {@code toLowerCase()} 都会与配置中的小写字面量（{@code idea} / {@code initfix} 等）失配。
 * 本测试锁定 agentArgs 的构建模式与插件过滤键两处入口的 Locale.ROOT 语义。</p>
 */
class AgentLocaleIndependenceTest {

	@Test
	void agentArgsBuildModeIsNormalizedUnderTurkishLocale() {
		Locale previousLocale = Locale.getDefault();
		String previousMode = RemoldAgent.getBuildMode();
		try {
			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			WatchPathRegistry.parse("build_mode=IDEA", new LinkedHashSet<>(), new LinkedHashSet<>());
			Assertions.assertEquals("idea", RemoldAgent.getBuildMode(),
					"agentArgs build_mode must use the same Locale.ROOT normalization as setBuildMode");
		} finally {
			Locale.setDefault(previousLocale);
			RemoldAgent.setBuildMode(previousMode);
		}
	}

	@Test
	void pluginMatchKeyIsLocaleIndependentUnderTurkishLocale() {
		Locale previousLocale = Locale.getDefault();
		try {
			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			Assertions.assertEquals("initfix", RemoldAgentBootstrap.pluginMatchKey(" INITFIX "));
			Assertions.assertEquals("com.example.initplugin",
					RemoldAgentBootstrap.pluginMatchKey("com.example.InitPlugin"));
		} finally {
			Locale.setDefault(previousLocale);
		}
	}
}
