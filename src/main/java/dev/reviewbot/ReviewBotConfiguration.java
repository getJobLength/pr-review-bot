package dev.reviewbot;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.bitbucket.BitbucketClient;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.context.ChangedFilesContextProvider;
import dev.reviewbot.context.CodeSearchContextProvider;
import dev.reviewbot.context.ContextAssembler;
import dev.reviewbot.context.ContextProvider;
import dev.reviewbot.context.RepoGuidelinesLoader;
import dev.reviewbot.llm.LlmProviderFactory;
import dev.reviewbot.llm.ProviderRegistry;
import dev.reviewbot.llm.Sleeper;
import dev.reviewbot.review.CommentFormatter;
import dev.reviewbot.review.FindingMerger;
import dev.reviewbot.review.Markers;
import dev.reviewbot.review.ReviewEngine;
import dev.reviewbot.review.ReviewPublisher;
import dev.reviewbot.review.ReviewService;
import dev.reviewbot.review.ReviewStrategies;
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

/** Wires the review pipeline. Every bean can be replaced (for example a custom {@link ContextProvider}). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ReviewBotProperties.class)
public class ReviewBotConfiguration {

    /** Virtual threads: reviews, batches and ensemble members all block on HTTP, so threads are cheap and plentiful. */
    @Bean(destroyMethod = "close")
    public ExecutorService reviewExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("review-", 0).factory());
    }

    @Bean
    @ConditionalOnMissingBean
    public BitbucketClient bitbucketClient(RestClient.Builder builder, ReviewBotProperties properties, ObjectMapper mapper) {
        return new BitbucketClient(builder, properties.bitbucket(), mapper);
    }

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

    @Bean
    public RepoGuidelinesLoader repoGuidelinesLoader(BitbucketClient bitbucket, ReviewBotProperties properties) {
        return new RepoGuidelinesLoader(bitbucket, properties.context().guidelineFiles());
    }

    @Bean
    public ContextAssembler contextAssembler(BitbucketClient bitbucket, ReviewBotProperties properties,
            ObjectProvider<ContextProvider> extraProviders) {
        ReviewBotProperties.Context c = properties.context();
        List<ContextProvider> providers = new ArrayList<>();
        if (c.fullFiles()) {
            providers.add(new ChangedFilesContextProvider(bitbucket, c.maxFileTokens()));
        }
        if (c.codeSearch()) {
            providers.add(new CodeSearchContextProvider(bitbucket, c.maxSearchSymbols(), c.maxSearchResultsPerSymbol()));
        }
        extraProviders.orderedStream().forEach(providers::add);
        return new ContextAssembler(providers, c.maxContextTokens());
    }

    @Bean
    public CommentFormatter commentFormatter(ReviewBotProperties properties) {
        return new CommentFormatter(new Markers(properties.review().markerStyle()), properties.review().triggerPhrase());
    }

    @Bean
    public ReviewPublisher reviewPublisher(BitbucketClient bitbucket, CommentFormatter formatter, ReviewBotProperties properties) {
        return new ReviewPublisher(bitbucket, formatter, properties.review().postInline());
    }

    @Bean
    public ReviewEngine reviewEngine(BitbucketClient bitbucket, ReviewBotProperties properties, ReviewStrategies strategies,
            RepoGuidelinesLoader guidelinesLoader, ContextAssembler contextAssembler, ReviewPublisher publisher,
            ExecutorService reviewExecutor) {
        return new ReviewEngine(bitbucket, properties, strategies, guidelinesLoader, contextAssembler, publisher, reviewExecutor);
    }

    @Bean
    public ReviewService reviewService(ReviewEngine engine, ReviewBotProperties properties, ExecutorService reviewExecutor) {
        return new ReviewService(engine, properties, reviewExecutor);
    }
}
