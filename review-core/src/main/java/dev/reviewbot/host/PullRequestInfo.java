package dev.reviewbot.host;

/** The parts of a pull request the bot needs. Commit hashes may be abbreviated (Bitbucket uses 12 characters). */
public record PullRequestInfo(
        String owner,
        String repo,
        long number,
        String title,
        String description,
        String author,
        String state,
        boolean draft,
        String sourceBranch,
        String sourceCommit,
        String destinationBranch,
        String destinationCommit) {

    public PullRequestInfo {
        title = title == null ? "" : title;
        description = description == null ? "" : description;
        author = author == null ? "" : author;
        state = state == null ? "" : state;
        sourceBranch = sourceBranch == null ? "" : sourceBranch;
        sourceCommit = sourceCommit == null ? "" : sourceCommit;
        destinationBranch = destinationBranch == null ? "" : destinationBranch;
        destinationCommit = destinationCommit == null ? "" : destinationCommit;
    }

    public PrRef ref() {
        return new PrRef(owner, repo, number);
    }

    public String key() {
        return ref().key();
    }
}
