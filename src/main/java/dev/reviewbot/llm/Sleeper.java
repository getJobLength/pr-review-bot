package dev.reviewbot.llm;

import java.time.Duration;

/** Indirection over {@link Thread#sleep} so retry tests run instantly. */
@FunctionalInterface
public interface Sleeper {

    void sleep(Duration duration) throws InterruptedException;

    Sleeper REAL = d -> Thread.sleep(d.toMillis());
}
