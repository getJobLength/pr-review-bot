package dev.reviewbot.context;

import dev.reviewbot.diff.FileDiff;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Runs all context providers for a batch and packs their snippets into the context token budget. */
public class ContextAssembler {

    private static final Logger log = LoggerFactory.getLogger(ContextAssembler.class);

    private final List<ContextProvider> providers;
    private final int maxChars;

    public ContextAssembler(List<ContextProvider> providers, int maxContextTokens) {
        this.providers = List.copyOf(providers);
        this.maxChars = maxContextTokens * TokenBudget.CHARS_PER_TOKEN;
    }

    public String assemble(ReviewContext context, List<FileDiff> batch) {
        List<ContextSnippet> snippets = new ArrayList<>();
        for (ContextProvider provider : providers) {
            try {
                snippets.addAll(provider.provide(context, batch));
            } catch (RuntimeException e) {
                log.warn("Context provider {} failed for {}: {}", provider.name(), context.pr().key(), e.getMessage());
            }
        }
        snippets.sort(Comparator.comparingInt(ContextSnippet::priority));
        StringBuilder sb = new StringBuilder();
        for (ContextSnippet s : snippets) {
            String block = "#### " + s.title() + "\n```\n" + s.content().stripTrailing() + "\n```\n\n";
            int remaining = maxChars - sb.length();
            if (block.length() <= remaining) {
                sb.append(block);
            } else if (remaining > 400) {
                String cut = s.content().substring(0, Math.max(0, Math.min(s.content().length(), remaining - 200)));
                sb.append("#### ").append(s.title()).append(" (truncated)\n```\n").append(cut).append("\n...\n```\n\n");
                break;
            } else {
                break;
            }
        }
        return sb.toString();
    }
}
