package dev.reviewbot.config;

import static org.assertj.core.api.Assertions.assertThat;

import dev.reviewbot.TestSupport;
import dev.reviewbot.bitbucket.BitbucketProperties;
import dev.reviewbot.github.GitHubProperties;
import dev.reviewbot.review.Severity;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

class ConfigBindingTest {

    @Test
    void appliesDefaultsWhenNothingIsConfigured() {
        ReviewBotProperties p = TestSupport.properties(Map.of());

        BitbucketProperties bb = TestSupport.bind("reviewbot.bitbucket", BitbucketProperties.class, Map.of());
        assertThat(bb.baseUrl()).isEqualTo("https://api.bitbucket.org/2.0");
        assertThat(bb.allowUnsignedWebhooks()).isFalse();
        GitHubProperties gh = TestSupport.bind("reviewbot.github", GitHubProperties.class, Map.of());
        assertThat(gh.apiUrl()).isEqualTo("https://api.github.com");
        assertThat(gh.checkRun()).isTrue();
        assertThat(gh.diffSource()).isEqualTo("diff");
        assertThat(gh.hasCredentials()).isFalse();
        assertThat(p.providers()).isEmpty();
        assertThat(p.review().strategy()).isEqualTo("single");
        assertThat(p.review().providers()).containsExactly("claude-opus");
        assertThat(p.review().minSeverity()).isEqualTo(Severity.NIT);
        assertThat(p.review().inlineMinSeverity()).isEqualTo(Severity.MINOR);
        assertThat(p.review().mention()).isEqualTo("@reviewbot");
        assertThat(p.review().incremental()).isTrue();
        assertThat(p.summary().updateDescription()).isTrue();
        assertThat(p.chat().enabled()).isTrue();
        assertThat(p.review().maxComments()).isEqualTo(25);
        assertThat(p.review().ignore()).contains("**/package-lock.json", "**/*.min.js");
        assertThat(p.review().triggerPhrase()).isEqualTo("@reviewbot review");
        assertThat(p.summary().providers()).containsExactly("claude-haiku");
        assertThat(p.context().guidelineFiles()).containsExactly(".reviewbot.yml", "REVIEWBOT.md");
        assertThat(p.retry().maxAttempts()).isEqualTo(4);
        assertThat(p.retry().initialBackoff()).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void bindsRelaxedNamesListsEnumsAndProviderMaps() {
        ReviewBotProperties p = TestSupport.properties(Map.of(
                "reviewbot.review.strategy", "ensemble",
                "reviewbot.review.providers", "a,b",
                "reviewbot.review.min-severity", "MAJOR",
                "reviewbot.providers.a.type", "anthropic",
                "reviewbot.providers.a.model", "claude-opus-5-5",
                "reviewbot.providers.a.api-key", "sk-test",
                "reviewbot.providers.b.type", "openai-compatible",
                "reviewbot.providers.b.base-url", "http://localhost:11434/v1",
                "reviewbot.providers.b.response-format", "json_object"));

        assertThat(p.review().providers()).containsExactly("a", "b");
        assertThat(p.review().minSeverity()).isEqualTo(Severity.MAJOR);
        ReviewBotProperties.Provider a = p.providers().get("a");
        assertThat(a.maxTokens()).isEqualTo(8192);
        assertThat(a.timeout()).isEqualTo(Duration.ofSeconds(180));
        assertThat(a.toString()).doesNotContain("sk-test");
        assertThat(p.providers().get("b").responseFormat()).isEqualTo("json_object");
        assertThat(p.providers().get("b").strict()).isTrue();
    }

    @Test
    void exampleConfigurationBinds() throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("example", new FileSystemResource(Files.exists(Path.of("application-example.yml")) ? Path.of("application-example.yml") : Path.of("..", "application-example.yml")));
        StandardEnvironment env = new StandardEnvironment();
        sources.forEach(s -> env.getPropertySources().addFirst(s));
        ReviewBotProperties p = Binder.get(env).bindOrCreate("reviewbot", Bindable.of(ReviewBotProperties.class));

        assertThat(p.review().strategy()).isEqualTo("ensemble");
        assertThat(p.review().providers()).containsExactly("claude-opus", "gpt", "gemini");
        assertThat(p.review().judge()).isEqualTo("claude-opus");
        assertThat(p.providers()).containsKeys("claude-opus", "claude-sonnet", "claude-haiku", "gpt", "gemini");
        assertThat(p.providers().get("claude-opus").model()).isEqualTo("claude-opus-5-5");
        assertThat(p.providers().get("gemini").baseUrl()).isEqualTo("https://generativelanguage.googleapis.com/v1beta/openai/");
        assertThat(p.providers().get("gemini").strict()).isFalse();
        assertThat(p.summary().strategy()).isEqualTo("fallback");
        assertThat(p.review().ignore()).contains("**/generated/**");
        for (String name : p.review().providers()) {
            assertThat(p.providers()).containsKey(name);
        }
    }

    @Test
    void secretsAreNotPrintedByToString() {
        BitbucketProperties bb = TestSupport.bind("reviewbot.bitbucket", BitbucketProperties.class, Map.of(
                "reviewbot.bitbucket.access-token", "ATCTT-secret",
                "reviewbot.bitbucket.webhook-secret", "hook-secret"));
        assertThat(bb.toString()).doesNotContain("ATCTT-secret").doesNotContain("hook-secret").contains("bearer");
        GitHubProperties gh = TestSupport.bind("reviewbot.github", GitHubProperties.class, Map.of(
                "reviewbot.github.app-id", "123",
                "reviewbot.github.private-key", "-----BEGIN RSA PRIVATE KEY-----secret",
                "reviewbot.github.webhook-secret", "gh-hook-secret"));
        assertThat(gh.toString()).doesNotContain("secret").contains("app 123");
    }
}
