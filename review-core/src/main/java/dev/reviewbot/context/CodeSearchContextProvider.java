package dev.reviewbot.context;

import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.host.CodeSearchHit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Looks up where symbols changed in the batch are used elsewhere in the repository, via the host's code search.
 * Search may be unavailable (disabled, not permitted); any failure simply yields no context.
 */
public class CodeSearchContextProvider implements ContextProvider {

    private static final Logger log = LoggerFactory.getLogger(CodeSearchContextProvider.class);

    private final int maxSymbols;
    private final int maxResultsPerSymbol;

    public CodeSearchContextProvider(int maxSymbols, int maxResultsPerSymbol) {
        this.maxSymbols = maxSymbols;
        this.maxResultsPerSymbol = maxResultsPerSymbol;
    }

    @Override
    public String name() {
        return "code-search";
    }

    @Override
    public List<ContextSnippet> provide(ReviewContext context, List<FileDiff> batch) {
        Set<String> symbols = SymbolExtractor.changedSymbols(batch, maxSymbols);
        Set<String> batchPaths = batch.stream().map(FileDiff::path).collect(Collectors.toSet());
        List<ContextSnippet> result = new ArrayList<>();
        for (String symbol : symbols) {
            List<CodeSearchHit> hits;
            try {
                hits = context.host().searchCode(context.pr().ref(), symbol, maxResultsPerSymbol + batchPaths.size());
            } catch (RuntimeException e) {
                log.info("Code search unavailable ({}); skipping related-usage context", e.getMessage());
                return result; // likely disabled or not permitted: do not try the other symbols
            }
            StringBuilder sb = new StringBuilder();
            int used = 0;
            for (CodeSearchHit hit : hits) {
                if (batchPaths.contains(hit.path()) || used >= maxResultsPerSymbol) {
                    continue;
                }
                used++;
                sb.append(hit.path()).append(":\n");
                for (CodeSearchHit.MatchLine line : hit.lines()) {
                    sb.append(line.line() > 0 ? String.format("%6d  %s%n", line.line(), line.text()) : "        " + line.text() + "\n");
                }
            }
            if (used > 0) {
                result.add(new ContextSnippet("Other usages of `" + symbol + "` in the repository (search index, usually the default branch)", sb.toString(), 20));
            }
        }
        return result;
    }
}
