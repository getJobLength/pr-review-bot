package dev.reviewbot.host;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The configured code hosts, by {@link PullRequestHost#platform()}. */
public class HostRegistry {

    private final Map<String, PullRequestHost> hosts = new LinkedHashMap<>();

    public HostRegistry(List<PullRequestHost> hosts) {
        hosts.forEach(h -> this.hosts.put(h.platform(), h));
    }

    public PullRequestHost get(String platform) {
        PullRequestHost host = hosts.get(platform);
        if (host == null) {
            throw new IllegalArgumentException("Unknown platform '" + platform + "'; available: " + hosts.keySet());
        }
        return host;
    }

    public Set<String> platforms() {
        return hosts.keySet();
    }
}
