package dev.reviewbot.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import dev.reviewbot.bitbucket.BitbucketClient;
import dev.reviewbot.bitbucket.PullRequestInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads repository guidelines from the PR's <em>destination</em> commit, so a pull request cannot rewrite the rules it
 * is reviewed against.
 *
 * <pre>
 * # .reviewbot.yml
 * instructions: |
 *   We use constructor injection only. Flag any field injection.
 * ignore:
 *   - "docs/**"
 * </pre>
 *
 * {@code REVIEWBOT.md} is used verbatim as instructions.
 */
public class RepoGuidelinesLoader {

    private static final Logger log = LoggerFactory.getLogger(RepoGuidelinesLoader.class);
    private static final int MAX_CHARS = 12_000;

    private final BitbucketClient bitbucket;
    private final List<String> files;
    private final ObjectMapper yaml = new ObjectMapper(new YAMLFactory());

    public RepoGuidelinesLoader(BitbucketClient bitbucket, List<String> files) {
        this.bitbucket = bitbucket;
        this.files = List.copyOf(files);
    }

    public RepoGuidelines load(PullRequestInfo pr) {
        String commit = pr.destinationCommit().isBlank() ? pr.destinationBranch() : pr.destinationCommit();
        if (commit == null || commit.isBlank()) {
            return RepoGuidelines.NONE;
        }
        StringBuilder instructions = new StringBuilder();
        List<String> ignore = new ArrayList<>();
        for (String file : files) {
            Optional<String> content;
            try {
                content = bitbucket.getFileContent(pr.workspace(), pr.repoSlug(), commit, file);
            } catch (RuntimeException e) {
                log.warn("Could not load {} for {}: {}", file, pr.key(), e.getMessage());
                continue;
            }
            if (content.isEmpty() || content.get().isBlank()) {
                continue;
            }
            if (file.endsWith(".yml") || file.endsWith(".yaml")) {
                parseYaml(file, content.get(), instructions, ignore);
            } else {
                instructions.append(content.get().strip()).append("\n\n");
            }
        }
        String text = instructions.toString().strip();
        if (text.length() > MAX_CHARS) {
            text = text.substring(0, MAX_CHARS) + "\n(guidelines truncated)";
        }
        return new RepoGuidelines(text, ignore);
    }

    private void parseYaml(String file, String content, StringBuilder instructions, List<String> ignore) {
        try {
            JsonNode root = yaml.readTree(content);
            if (root == null) {
                return;
            }
            String text = root.path("instructions").asText("");
            if (!text.isBlank()) {
                instructions.append(text.strip()).append("\n\n");
            }
            root.path("ignore").forEach(n -> ignore.add(n.asText()));
        } catch (Exception e) {
            log.warn("Ignoring invalid {}: {}", file, e.getMessage());
        }
    }
}
