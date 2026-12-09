package dev.reviewbot.context;

import dev.reviewbot.bitbucket.PullRequestInfo;
import dev.reviewbot.diff.FileDiff;
import java.util.List;

/** What context providers can look at: the PR, every file in the diff, and the repository guidelines. */
public record ReviewContext(PullRequestInfo pr, List<FileDiff> allFiles, RepoGuidelines guidelines) {}
