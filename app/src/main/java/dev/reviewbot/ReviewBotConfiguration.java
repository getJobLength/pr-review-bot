package dev.reviewbot;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.bitbucket.BitbucketClient;
import dev.reviewbot.bitbucket.BitbucketHost;
import dev.reviewbot.bitbucket.BitbucketProperties;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.context.ChangedFilesContextProvider;
import dev.reviewbot.context.CodeSearchContextProvider;
import dev.reviewbot.context.ContextAssembler;
import dev.reviewbot.context.ContextProvider;
import dev.reviewbot.context.RepoGuidelinesLoader;
import dev.reviewbot.github.GitHubApi;
import dev.reviewbot.github.GitHubAppAuth;
import dev.reviewbot.github.GitHubHost;
import dev.reviewbot.github.GitHubProperties;
import dev.reviewbot.host.HostRegistry;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.learn.FileLearningStore;
import dev.reviewbot.learn.HostLearningStore;
import dev.reviewbot.learn.LearningStore;
import dev.reviewbot.llm.LlmProviderFactory;
import dev.reviewbot.llm.ProviderRegistry;
import dev.reviewbot.llm.Sleeper;
import dev.reviewbot.review.CommentFormatter;
import dev.reviewbot.review.ConversationService;
import dev.reviewbot.review.FindingMerger;
import dev.reviewbot.review.Markers;
import dev.reviewbot.review.ReviewEngine;
import dev.reviewbot.review.ReviewPublisher;
import dev.reviewbot.review.ReviewService;
import dev.reviewbot.review.ReviewStrategies;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * Wires the review pipeline and both code hosts. Every bean can be replaced (for example a custom
 * {@link ContextProvider} or {@link LlmProviderFactory}).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ReviewBotProperties.class, BitbucketProperties.class, GitHubProperties.class})
public class ReviewBotConfiguration {

    /** Virtual threads: reviews, batches and ensemble members all block on HTTP, so threads are cheap and plentiful. */
    @Bean(destroyMethod = "close")
    public ExecutorService reviewExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("review-", 0).factory());
    }

    // ---------------------------------------------------------------- code hosts

    @Bean
    @ConditionalOnMissingBean
    public BitbucketClient bitbucketClient(RestClient.Builder builder, BitbucketProperties properties, ObjectMapper mapper) {
        return new BitbucketClient(builder, properties, mapper);
    }

    @Bean
    public BitbucketHost bitbucketHost(BitbucketClient client) {
        return new BitbucketHost(client);
    }

    @Bean
    @ConditionalOnMissingBean
    public GitHubApi gitHubApi(RestClient.Builder builder, GitHubProperties properties) {
        return new GitHubApi(builder, properties);
    }

    @Bean
    public GitHubHost gitHubHost(GitHubApi api, GitHubProperties properties, ObjectMapper mapper) {
        return new GitHubHost(api, new GitHubAppAuth(api, properties, mapper, Clock.systemUTC()), properties, mapper);
    }

    @Bean
    public HostRegistry hostRegistry(List<PullRequestHost> hosts) {
        return new HostRegistry(hosts);
    }

    // ---------------------------------------------------------------- models

    @Bean
    @ConditionalOnMissingBean
    public LlmProviderFactory llmProviderFactory() {
        return LlmProviderFactory.sdk();
    }

    @Bean
    public ProviderRegistry providerRegistry(ReviewBotProperties properties, LlmProviderFactory factory) {
        return new ProviderRegistry(properties, factory, Sleeper.REAL);
    }

    @Bean
    public ReviewStrategies reviewStrategies(ReviewBotProperties properties, ProviderRegistry registry, ExecutorService reviewExecutor) {
        return new ReviewStrategies(properties, registry, reviewExecutor, new FindingMerger());
    }

    // ---------------------------------------------------------------- review pipeline

    @Bean
    public RepoGuidelinesLoader repoGuidelinesLoader(ReviewBotProperties properties, LearningStore learnings) {
        return new RepoGuidelinesLoader(properties.context().guidelineFiles(), learnings,
                properties.learnings().maxInPrompt());
    }

    @Bean
    public LearningStore learningStore(ReviewBotProperties properties, ObjectMapper mapper) {
        String store = properties.learnings().store() == null ? "file" : properties.learnings().store().strip();
        return switch (store.toLowerCase(java.util.Locale.ROOT)) {
            case "file" -> new FileLearningStore(java.nio.file.Path.of(properties.learnings().dir()), mapper);
            case "host" -> new HostLearningStore();
            case "none", "" -> LearningStore.NONE;
            default -> throw new IllegalStateException("Unknown reviewbot.learnings.store '" + store
                    + "' (expected file, host or none)");
        };
    }

    @Bean
    public ContextAssembler contextAssembler(ReviewBotProperties properties, ObjectProvider<ContextProvider> extraProviders) {
        ReviewBotProperties.Context c = properties.context();
        List<ContextProvider> providers = new ArrayList<>();
        if (c.fullFiles()) {
            providers.add(new ChangedFilesContextProvider(c.maxFileTokens()));
        }
        if (c.codeSearch()) {
            providers.add(new CodeSearchContextProvider(c.maxSearchSymbols(), c.maxSearchResultsPerSymbol()));
        }
        extraProviders.orderedStream().forEach(providers::add);
        return new ContextAssembler(providers, c.maxContextTokens());
    }

    @Bean
    public CommentFormatter commentFormatter(ReviewBotProperties properties) {
        return new CommentFormatter(new Markers(properties.review().markerStyle()), properties.review().mention(),
                properties.review().triggerPhrase());
    }

    @Bean
    public ReviewPublisher reviewPublisher(CommentFormatter formatter, ReviewBotProperties properties) {
        return new ReviewPublisher(formatter, properties.review().postInline(), properties.summary().updateDescription());
    }

    @Bean
    public ReviewEngine reviewEngine(ReviewBotProperties properties, ReviewStrategies strategies,
            RepoGuidelinesLoader guidelinesLoader, ContextAssembler contextAssembler, ReviewPublisher publisher,
            ExecutorService reviewExecutor) {
        ReviewEngine engine = new ReviewEngine(properties, strategies, guidelinesLoader, contextAssembler, publisher,
                reviewExecutor);
        ReviewBotProperties.Analysis analysis = properties.analysis();
        if (analysis.enabled() && !analysis.reports().isEmpty()) {
            String root = analysis.root().isBlank()
                    ? java.util.Objects.requireNonNullElse(System.getenv("GITHUB_WORKSPACE"), ".") : analysis.root();
            engine.setStaticAnalysis(new dev.reviewbot.analysis.StaticAnalysisStage(
                    List.of(new dev.reviewbot.analysis.ReportFileAnalyzer(java.nio.file.Path.of(root), analysis.reports())),
                    analysis.maxFindings()));
        }
        return engine;
    }

    @Bean
    public ConversationService conversationService(ReviewBotProperties properties, ProviderRegistry providers,
            RepoGuidelinesLoader guidelinesLoader, CommentFormatter formatter, ReviewEngine engine,
            LearningStore learnings) {
        return new ConversationService(properties, providers, guidelinesLoader, formatter, engine, learnings);
    }

    @Bean
    public ReviewService reviewService(ReviewEngine engine, HostRegistry hosts, ExecutorService reviewExecutor,
            ConversationService conversation, ReviewBotProperties properties) {
        return new ReviewService(engine, hosts, reviewExecutor, conversation, properties.review().mention(),
                properties.review().triggerPhrase());
    }
}
