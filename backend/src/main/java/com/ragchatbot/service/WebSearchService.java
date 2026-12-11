package com.ragchatbot.service;

import com.ragchatbot.config.TinyFishConfig;
import com.ragchatbot.dto.websearch.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Integrates TinyFish APIs (TinySearch + TinyFetch) to provide
 * web search context for the AI when document RAG is insufficient.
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
        if (!config.isConfigured() || query == null || query.isBlank()) {
            log.debug("TinyFish skipped (configured={}, emptyQuery={})",
                    config.isConfigured(), query == null || query.isBlank());
            return List.of();
        }

        try {
            // Step 1: TinySearch — discover relevant URLs
            List<TinySearchResponse.SearchResult> searchResults = tinySearch(query, purpose);
            if (searchResults.isEmpty()) {
                log.info("TinySearch returned 0 results for query: '{}'", query);
                return List.of();
            }

            // Step 2: TinyFetch — extract clean content from top URLs (degrades gracefully to snippets)
            List<String> urlsToFetch = searchResults.stream()
                    .limit(config.getMaxFetchUrls())
                    .map(TinySearchResponse.SearchResult::getUrl)
                    .filter(url -> url != null && (url.startsWith("http://") || url.startsWith("https://")))
                    .collect(Collectors.toList());

            List<TinyFetchResponse.FetchedPage> fetchedPages = tinyFetchSafe(urlsToFetch, purpose);

            // Step 3: Combine search metadata with fetched content
            return mergeResults(searchResults, fetchedPages);
        } catch (Exception e) {
            log.error("❌ Web search failed — AI will respond without web context. Error: {}",
                    e.getMessage(), e);
            return List.of();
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
              .append(r.getTitle()).append("]\n");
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

    private List<TinySearchResponse.SearchResult> tinySearch(String query, String purpose) {
        log.info("🔍 TinySearch — query: '{}'", query.substring(0, Math.min(query.length(), 80)));

        UriComponentsBuilder uriBuilder = UriComponentsBuilder
                .fromUriString(config.getSearchUrl())
                .queryParam("query", query);
        if (purpose != null && !purpose.isBlank()) {
            uriBuilder.queryParam("purpose", purpose);
        }
        URI searchUri = uriBuilder.build().encode().toUri();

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
                .limit(config.getMaxSearchResults())
                .collect(Collectors.toList());

        log.info("✅ TinySearch returned {} results", limited.size());
        return limited;
    }

    private List<TinyFetchResponse.FetchedPage> tinyFetchSafe(List<String> urls, String purpose) {
        if (urls.isEmpty()) return List.of();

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
                return List.of();
            }

            if (response.getErrors() != null && !response.getErrors().isEmpty()) {
                log.warn("⚠️ TinyFetch had {} URL errors", response.getErrors().size());
            }
            log.info("✅ TinyFetch returned {} pages", response.getResults().size());
            return response.getResults();
        } catch (Exception e) {
            log.warn("⚠️ TinyFetch failed — falling back to search snippets: {}", e.getMessage());
            return List.of();
        }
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
}
