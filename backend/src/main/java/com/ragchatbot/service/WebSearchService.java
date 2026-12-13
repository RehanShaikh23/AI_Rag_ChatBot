package com.ragchatbot.service;

import com.ragchatbot.config.TinyFishConfig;
import com.ragchatbot.dto.websearch.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Integrates TinyFish APIs (TinySearch + TinyFetch) to provide
 * web search context for the AI when document RAG is insufficient
 * or when web search is enabled by the user.
 */
@Service
@Slf4j
public class WebSearchService {

    private static final int MAX_CONTENT_CHARS = 2000;

    private final TinyFishConfig config;
    private final WebClient webClient;

    public WebSearchService(TinyFishConfig config,
                            @Qualifier("tinyFishWebClient") WebClient webClient) {
        this.config = config;
        this.webClient = webClient;
    }

    /**
     * Whether TinyFish web search is enabled and configured with an API key.
     */
    public boolean isAvailable() {
        return config.isConfigured();
    }

    /**
     * Search the web using TinySearch and fetch top results with TinyFetch.
     *
     * @param query   The user's search query
     * @param purpose Optional context about why the search is being performed
     * @return List of web search results with optional extracted content
     */
    public List<WebSearchResult> searchAndFetch(String query, String purpose) {
        return searchAndFetchDetailed(query, purpose, () -> false, null).results();
    }

    /**
     * Search the web using TinySearch and fetch top results with TinyFetch,
     * emitting confirmed progress updates and returning a structured outcome.
     *
     * @param query            The user's search query
     * @param purpose          Optional context about why the search is being performed
     * @param isCancelled      Optional cancellation check
     * @param progressConsumer Optional callback invoked only after each TinyFish step starts/completes
     * @return Detailed outcome containing merged results and status metadata
     */
    public WebSearchOutcome searchAndFetchDetailed(
            String query,
            String purpose,
            BooleanSupplier isCancelled,
            Consumer<SearchProgressUpdate> progressConsumer) {

        if (!config.isConfigured() || query == null || query.isBlank()) {
            log.debug("TinyFish skipped (configured={}, emptyQuery={})",
                    config.isConfigured(), query == null || query.isBlank());
            return !config.isConfigured() ? WebSearchOutcome.disabled() : WebSearchOutcome.empty();
        }

        BooleanSupplier cancelled = isCancelled != null ? isCancelled : () -> false;
        if (cancelled.getAsBoolean()) {
            return WebSearchOutcome.cancelled();
        }

        try {
            emitProgress(progressConsumer, SearchPhase.SEARCHING, 0, 0, 0);

            // Step 1: TinySearch — discover relevant URLs
            List<TinySearchResponse.SearchResult> searchResults = tinySearch(query, purpose);
            if (cancelled.getAsBoolean()) {
                return WebSearchOutcome.cancelled();
            }
            if (searchResults.isEmpty()) {
                log.info("TinySearch returned 0 results for query: '{}'",
                        query.substring(0, Math.min(query.length(), 80)));
                return WebSearchOutcome.empty();
            }

            // Step 2: Deduplicate valid HTTP(S) URLs and fetch clean content via TinyFetch
            Set<String> uniqueUrls = new LinkedHashSet<>();
            for (TinySearchResponse.SearchResult sr : searchResults) {
                String url = sr.getUrl();
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    uniqueUrls.add(url);
                    if (uniqueUrls.size() >= config.getMaxFetchUrls()) {
                        break;
                    }
                }
            }
            List<String> urlsToFetch = new ArrayList<>(uniqueUrls);

            emitProgress(progressConsumer, SearchPhase.COLLECTING,
                    searchResults.size(), urlsToFetch.size(), 0);

            FetchAttempt fetchAttempt = tinyFetchSafe(urlsToFetch, purpose);
            if (cancelled.getAsBoolean()) {
                return WebSearchOutcome.cancelled();
            }

            // Step 3: Combine search metadata with fetched content
            List<WebSearchResult> merged = mergeResults(searchResults, fetchAttempt.pages());
            int fetchedCount = (int) merged.stream()
                    .filter(r -> r.getContent() != null && !r.getContent().isBlank())
                    .count();
            int failedFetchCount = Math.max(0, urlsToFetch.size() - fetchedCount);

            SearchStatus status;
            if (urlsToFetch.isEmpty() || fetchedCount == 0) {
                status = SearchStatus.SNIPPETS_ONLY;
            } else if (failedFetchCount > 0 || fetchAttempt.partialErrors()) {
                status = SearchStatus.PARTIAL_FETCH;
            } else {
                status = SearchStatus.SUCCESS;
            }

            emitProgress(progressConsumer, SearchPhase.REVIEWING,
                    merged.size(), fetchedCount, failedFetchCount);

            return new WebSearchOutcome(
                    merged,
                    status,
                    searchResults.size(),
                    fetchedCount,
                    failedFetchCount
            );
        } catch (Exception e) {
            if (isTimeoutException(e)) {
                log.warn("⏱️ TinySearch timed out — AI will respond without web context: {}", e.getMessage());
                return WebSearchOutcome.timedOut();
            }
            if (e instanceof WebClientResponseException wcre) {
                log.error("❌ TinyFish HTTP {} error — AI will respond without web context",
                        wcre.getStatusCode().value());
            } else {
                log.error("❌ Web search failed — AI will respond without web context. Error: {}",
                        e.getMessage(), e);
            }
            return WebSearchOutcome.failed();
        }
    }

    /**
     * Build a formatted context string from web search results for injection
     * into the AI system prompt.
     *
     * @param results The web search results
     * @return Formatted context string, or null if no results
     */
    public String buildWebContext(List<WebSearchResult> results) {
        if (results == null || results.isEmpty()) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < results.size(); i++) {
            WebSearchResult r = results.get(i);
            sb.append("[Web Source ").append(i + 1).append(": ")
              .append(r.getTitle() != null ? r.getTitle() : r.getUrl()).append("]\n");
            sb.append("URL: ").append(r.getUrl()).append("\n");

            if (r.getContent() != null && !r.getContent().isBlank()) {
                String content = r.getContent();
                if (content.length() > MAX_CONTENT_CHARS) {
                    content = content.substring(0, MAX_CONTENT_CHARS) + "... [truncated]";
                }
                sb.append(content);
            } else if (r.getSnippet() != null) {
                sb.append(r.getSnippet());
            }

            if (i < results.size() - 1) {
                sb.append("\n\n---\n\n");
            }
        }
        return sb.toString();
    }

    // ---- Private helpers ----

    private void emitProgress(Consumer<SearchProgressUpdate> consumer,
                              SearchPhase phase,
                              int totalSources,
                              int fetchedOrAttemptedCount,
                              int failedCount) {
        if (consumer != null) {
            consumer.accept(new SearchProgressUpdate(phase, totalSources, fetchedOrAttemptedCount, failedCount));
        }
    }

    private List<TinySearchResponse.SearchResult> tinySearch(String query, String purpose) {
        log.info("🔍 TinySearch — query: '{}'", query.substring(0, Math.min(query.length(), 80)));

        UriComponentsBuilder uriBuilder = UriComponentsBuilder
                .fromUriString(config.getSearchUrl())
                .queryParam("query", UriUtils.encodeQueryParam(query, StandardCharsets.UTF_8));
        if (purpose != null && !purpose.isBlank()) {
            uriBuilder.queryParam("purpose", UriUtils.encodeQueryParam(purpose, StandardCharsets.UTF_8));
        }
        URI searchUri = uriBuilder.build(true).toUri();

        TinySearchResponse response = webClient.get()
                .uri(searchUri)
                .retrieve()
                .bodyToMono(TinySearchResponse.class)
                .timeout(Duration.ofMillis(config.getSearchTimeoutMs()))
                .block();

        if (response == null || response.getResults() == null) {
            return List.of();
        }

        List<TinySearchResponse.SearchResult> limited = response.getResults().stream()
                .filter(sr -> sr.getUrl() != null && !sr.getUrl().isBlank())
                .limit(config.getMaxSearchResults())
                .collect(Collectors.toList());

        log.info("✅ TinySearch returned {} results", limited.size());
        return limited;
    }

    private FetchAttempt tinyFetchSafe(List<String> urls, String purpose) {
        if (urls.isEmpty()) return new FetchAttempt(List.of(), false);

        try {
            log.info("📄 TinyFetch — fetching {} URLs", urls.size());

            int perUrlTimeout = Math.min(110_000, Math.max(1000, config.getFetchTimeoutMs() - 3000));
            TinyFetchRequest request = TinyFetchRequest.builder()
                    .urls(urls)
                    .format("markdown")
                    .purpose(purpose)
                    .perUrlTimeoutMs(perUrlTimeout)
                    .build();

            TinyFetchResponse response = webClient.post()
                    .uri(config.getFetchUrl())
                    .bodyValue(request)
                    .retrieve()
                    .bodyToMono(TinyFetchResponse.class)
                    .timeout(Duration.ofMillis(config.getFetchTimeoutMs()))
                    .block();

            if (response == null || response.getResults() == null) {
                return new FetchAttempt(List.of(), true);
            }

            boolean hasErrors = response.getErrors() != null && !response.getErrors().isEmpty();
            if (hasErrors) {
                log.warn("⚠️ TinyFetch had {} URL errors", response.getErrors().size());
            }
            log.info("✅ TinyFetch returned {} pages", response.getResults().size());
            return new FetchAttempt(response.getResults(), hasErrors);
        } catch (Exception e) {
            log.warn("⚠️ TinyFetch failed — falling back to search snippets: {}", e.getMessage());
            return new FetchAttempt(List.of(), true);
        }
    }

    private boolean isTimeoutException(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof TimeoutException
                    || current instanceof java.net.SocketTimeoutException
                    || current instanceof io.netty.handler.timeout.ReadTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private List<WebSearchResult> mergeResults(
            List<TinySearchResponse.SearchResult> searchResults,
            List<TinyFetchResponse.FetchedPage> fetchedPages) {

        List<WebSearchResult> merged = new ArrayList<>();

        for (TinySearchResponse.SearchResult sr : searchResults) {
            WebSearchResult.WebSearchResultBuilder builder = WebSearchResult.builder()
                    .title(sr.getTitle())
                    .url(sr.getUrl())
                    .snippet(sr.getSnippet())
                    .siteName(sr.getSiteName());

            // Match fetched content by requested URL (or resolved final URL)
            fetchedPages.stream()
                    .filter(fp -> sr.getUrl() != null &&
                            (sr.getUrl().equals(fp.getUrl()) || sr.getUrl().equals(fp.getFinalUrl())))
                    .filter(fp -> fp.getError() == null && fp.getText() != null && !fp.getText().isBlank())
                    .findFirst()
                    .ifPresent(fp -> builder.content(fp.getText()));

            merged.add(builder.build());
        }

        return merged;
    }

    public enum SearchPhase {
        SEARCHING,
        COLLECTING,
        REVIEWING
    }

    public enum SearchStatus {
        SUCCESS,
        PARTIAL_FETCH,
        SNIPPETS_ONLY,
        EMPTY,
        FAILED,
        TIMED_OUT,
        DISABLED,
        CANCELLED
    }

    public record SearchProgressUpdate(
            SearchPhase phase,
            int totalSources,
            int fetchedOrAttemptedCount,
            int failedCount) {}

    public record WebSearchOutcome(
            List<WebSearchResult> results,
            SearchStatus status,
            int discoveredCount,
            int fetchedCount,
            int failedFetchCount) {

        public static WebSearchOutcome empty() {
            return new WebSearchOutcome(List.of(), SearchStatus.EMPTY, 0, 0, 0);
        }

        public static WebSearchOutcome failed() {
            return new WebSearchOutcome(List.of(), SearchStatus.FAILED, 0, 0, 0);
        }

        public static WebSearchOutcome timedOut() {
            return new WebSearchOutcome(List.of(), SearchStatus.TIMED_OUT, 0, 0, 0);
        }

        public static WebSearchOutcome disabled() {
            return new WebSearchOutcome(List.of(), SearchStatus.DISABLED, 0, 0, 0);
        }

        public static WebSearchOutcome cancelled() {
            return new WebSearchOutcome(List.of(), SearchStatus.CANCELLED, 0, 0, 0);
        }
    }

    private record FetchAttempt(List<TinyFetchResponse.FetchedPage> pages, boolean partialErrors) {}
}
