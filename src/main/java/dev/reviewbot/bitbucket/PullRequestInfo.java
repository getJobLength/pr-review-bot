package dev.reviewbot.bitbucket;

import com.fasterxml.jackson.databind.JsonNode;

/** The parts of a Bitbucket pull request the bot needs. Commit hashes may be the 12-character short form. */
public record PullRequestInfo(
        String workspace,
        String repoSlug,
        long id,
        String title,
        String description,
        String author,
        String state,
        boolean draft,
        String sourceBranch,
        String sourceCommit,
        String destinationBranch,
        String destinationCommit) {

    public static PullRequestInfo fromJson(String workspace, String repoSlug, JsonNode pr) {
        return new PullRequestInfo(
                workspace,
                repoSlug,
                pr.path("id").asLong(),
                pr.path("title").asText(""),
                pr.path("description").asText(pr.path("summary").path("raw").asText("")),
                pr.path("author").path("display_name").asText(pr.path("author").path("nickname").asText("")),
                pr.path("state").asText(""),
                pr.path("draft").asBoolean(false),
                pr.path("source").path("branch").path("name").asText(""),
                pr.path("source").path("commit").path("hash").asText(""),
                pr.path("destination").path("branch").path("name").asText(""),
                pr.path("destination").path("commit").path("hash").asText(""));
    }

    public String key() {
        return workspace + "/" + repoSlug + "#" + id;
    }
}
