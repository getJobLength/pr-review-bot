package dev.reviewbot;

import dev.reviewbot.config.ReviewBotProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Shared helpers for tests. */
public final class TestSupport {

    private TestSupport() {}

    /** Binds {@code reviewbot.*} properties exactly like Spring Boot does, including {@code @DefaultValue}s. */
    public static ReviewBotProperties properties(Map<String, String> values) {
        return bind("reviewbot", ReviewBotProperties.class, values);
    }

    /** Binds any {@code @ConfigurationProperties} record from a flat property map. */
    public static <T> T bind(String prefix, Class<T> type, Map<String, String> values) {
        Binder binder = new Binder(new MapConfigurationPropertySource(values));
        return binder.bindOrCreate(prefix, Bindable.of(type));
    }

    public static String resource(String path) {
        try (InputStream in = TestSupport.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalArgumentException("Missing test resource " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
