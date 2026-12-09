package dev.reviewbot.context;

import dev.reviewbot.bitbucket.BitbucketClient;
import dev.reviewbot.diff.FileDiff;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Full post-change content of the files in the batch (with line numbers), truncated per file. */
public class ChangedFilesContextProvider implements ContextProvider {

    private static final Logger log = LoggerFactory.getLogger(ChangedFilesContextProvider.class);

    private final BitbucketClient bitbucket;
    private final int maxFileChars;

    public ChangedFilesContextProvider(BitbucketClient bitbucket, int maxFileTokens) {
        this.bitbucket = bitbucket;
        this.maxFileChars = maxFileTokens * TokenBudget.CHARS_PER_TOKEN;
    }

    @Override
    public String name() {
        return "changed-files";
    }

    @Override
    public List<ContextSnippet> provide(ReviewContext context, List<FileDiff> batch) {
        List<ContextSnippet> result = new ArrayList<>();
        for (FileDiff file : batch) {
            if (file.status() == FileDiff.Status.DELETED || file.binary()) {
                continue;
            }
            Optional<String> content;
            try {
                content = bitbucket.getFileContent(context.pr().workspace(), context.pr().repoSlug(), context.pr().sourceCommit(), file.newPath());
            } catch (RuntimeException e) {
                log.debug("Could not fetch {}: {}", file.newPath(), e.getMessage());
                continue;
            }
            content.filter(c -> !c.isBlank() && !looksBinary(c)).ifPresent(c ->
                    result.add(new ContextSnippet("Full content of " + file.newPath() + " after the change", numbered(c), 10)));
        }
        return result;
    }

    private String numbered(String content) {
        StringBuilder sb = new StringBuilder();
        String[] lines = content.replace("\r\n", "\n").split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = String.format("%6d  %s%n", i + 1, lines[i]);
            if (sb.length() + line.length() > maxFileChars) {
                sb.append("... (file truncated at line ").append(i).append(" of ").append(lines.length).append(")\n");
                break;
            }
            sb.append(line);
        }
        return sb.toString();
    }

    private static boolean looksBinary(String content) {
        int limit = Math.min(content.length(), 4000);
        for (int i = 0; i < limit; i++) {
            if (content.charAt(i) == 0) {
                return true;
            }
        }
        return false;
    }
}
