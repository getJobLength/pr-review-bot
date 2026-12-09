package dev.reviewbot.bitbucket;

import java.util.List;

/** One file returned by Bitbucket code search, with the matching lines. */
public record CodeSearchHit(String path, List<MatchLine> lines) {

    public CodeSearchHit {
        lines = List.copyOf(lines);
    }

    public record MatchLine(int line, String text) {}
}
