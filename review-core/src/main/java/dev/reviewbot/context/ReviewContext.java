package dev.reviewbot.context;

import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.host.PullRequestInfo;
import java.util.List;

/** What context providers can look at: the host, the PR, every file in the diff, and the repository guidelines. */
public record ReviewContext(PullRequestHost host, PullRequestInfo pr, List<FileDiff> allFiles, RepoGuidelines guidelines) {}
