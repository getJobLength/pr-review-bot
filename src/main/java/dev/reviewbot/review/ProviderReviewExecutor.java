package dev.reviewbot.review;

import dev.reviewbot.llm.LlmProvider;
import java.util.List;

/** {@code single} and {@code fallback} strategies: one (possibly composite) provider answers. */
public class ProviderReviewExecutor implements ReviewExecutor {

    private final LlmProvider provider;

    public ProviderReviewExecutor(LlmProvider provider) {
        this.provider = provider;
    }

    @Override
    public List<Finding> review(String system, String user) {
        LlmProvider.Attributed answer = provider.completeAttributed(system, user, ReviewSchemas.FINDINGS);
        return FindingParser.parse(answer.json(), answer.provider());
    }

    @Override
    public String describe() {
        return provider.name();
    }
}
