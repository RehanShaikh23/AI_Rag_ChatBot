# TinyFish API Integration — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Integrate TinyFish (TinySearch + TinyFetch) into the AI RAG ChatBot so the AI can automatically search the web and extract page content when uploaded documents don't cover the user's query — creating a hybrid RAG pipeline that blends document knowledge with live web data.

**Architecture:** A new `WebSearchService` on the backend calls TinyFish's TinySearch API to discover relevant web sources, then TinyFetch to extract clean markdown from the top results. The existing `ChatService` orchestrates the hybrid flow: it first checks document RAG context, and if the context is empty/insufficient or the query appears to be a web-oriented question, it augments the AI context with web search results. The system prompt is updated to handle web-sourced context with proper citation. On the frontend, the `ChatResponse` DTO gains a `webSearchUsed` boolean and optional `sources` array so the UI can render source citations.

**Tech Stack:** Java 21, Spring Boot 3.4, Spring WebFlux (`WebClient`), TinyFish REST API (TinySearch + TinyFetch), React 19, Vite 8

## Global Constraints

- Java 21, Spring Boot 3.4.1, Spring AI 1.0.0
- TinyFish API key via environment variable `TINYFISH_API_KEY`
- All TinyFish calls use header `X-API-Key` for auth
- TinySearch endpoint: `https://api.search.tinyfish.ai` (POST)
- TinyFetch endpoint: `https://api.fetch.tinyfish.ai` (POST)
- No new database tables — web search results are ephemeral context
- Existing tests must continue to pass
- Follow existing code patterns: Lombok, `@Slf4j`, `ApiResponse` wrapper, etc.
- Web search is opt-in by default (`useWebSearch = true` in ChatRequest) but can be disabled per request

---

### Task 1: TinyFish Configuration & Properties

**Files:**
- Modify: `backend/src/main/resources/application.yml`
- Modify: `backend/.env`
- Create: `backend/src/main/java/com/ragchatbot/config/TinyFishConfig.java`

**Interfaces:**
- Consumes: Nothing
- Produces: `TinyFishConfig` bean with `getApiKey()`, `getSearchUrl()`, `getFetchUrl()`, `getMaxSearchResults()`, `getMaxFetchUrls()`, `getSearchTimeoutMs()`, `getFetchTimeoutMs()`; `WebClient` bean named `tinyFishWebClient`

- [ ] **Step 1: Add TinyFish properties to `application.yml`**

Add under the `app:` section:

```yaml
  # ---- TinyFish Web Search ----
  tinyfish:
    api-key: ${TINYFISH_API_KEY:}
    search-url: https://api.search.tinyfish.ai
    fetch-url: https://api.fetch.tinyfish.ai
    max-search-results: 5
    max-fetch-urls: 3
    search-timeout-ms: 10000
    fetch-timeout-ms: 15000
    enabled: ${TINYFISH_ENABLED:true}
```

- [ ] **Step 2: Add placeholder to `.env`**

Append to `backend/.env`:

```
# TinyFish API Key (web search)
TINYFISH_API_KEY=your_tinyfish_api_key_here
```

- [ ] **Step 3: Create `TinyFishConfig.java`**

```java
package com.ragchatbot.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
@ConfigurationProperties(prefix = "app.tinyfish")
@Getter @Setter
public class TinyFishConfig {

    private String apiKey;
    private String searchUrl = "https://api.search.tinyfish.ai";
    private String fetchUrl = "https://api.fetch.tinyfish.ai";
    private int maxSearchResults = 5;
    private int maxFetchUrls = 3;
    private int searchTimeoutMs = 10000;
    private int fetchTimeoutMs = 15000;
    private boolean enabled = true;

    /**
     * Whether TinyFish is configured and usable.
     */
    public boolean isConfigured() {
        return enabled && apiKey != null && !apiKey.isBlank()
                && !apiKey.equals("your_tinyfish_api_key_here");
    }

    @Bean("tinyFishWebClient")
    public WebClient tinyFishWebClient() {
        return WebClient.builder()
                .defaultHeader("X-API-Key", apiKey != null ? apiKey : "")
                .defaultHeader("Content-Type", "application/json")
                .codecs(configurer -> configurer
                        .defaultCodecs()
                        .maxInMemorySize(2 * 1024 * 1024)) // 2MB
                .build();
    }
}
```

- [ ] **Step 4: Verify application starts**

Run: `cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=dev` (or `mvn compile`)
Expected: No startup errors related to TinyFish config.

- [ ] **Step 5: Commit**

```bash
git add backend/src/main/resources/application.yml backend/.env backend/src/main/java/com/ragchatbot/config/TinyFishConfig.java
git commit -m "feat: add TinyFish configuration and WebClient bean"
```

---

### Task 2: TinyFish DTOs (Request/Response Models)

**Files:**
- Create: `backend/src/main/java/com/ragchatbot/dto/websearch/TinySearchRequest.java`
- Create: `backend/src/main/java/com/ragchatbot/dto/websearch/TinySearchResponse.java`
- Create: `backend/src/main/java/com/ragchatbot/dto/websearch/TinyFetchRequest.java`
- Create: `backend/src/main/java/com/ragchatbot/dto/websearch/TinyFetchResponse.java`
- Create: `backend/src/main/java/com/ragchatbot/dto/websearch/WebSearchResult.java`

**Interfaces:**
- Consumes: Nothing
- Produces: `TinySearchRequest`, `TinySearchResponse`, `TinyFetchRequest`, `TinyFetchResponse`, `WebSearchResult` — all used by `WebSearchService` in Task 3

- [ ] **Step 1: Create `TinySearchRequest.java`**

```java
package com.ragchatbot.dto.websearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.*;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TinySearchRequest {
    private String query;
    private String purpose;
}
```

- [ ] **Step 2: Create `TinySearchResponse.java`**

```java
package com.ragchatbot.dto.websearch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.*;

import java.util.List;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class TinySearchResponse {
    private List<SearchResult> results;

    @Getter @Setter
    @NoArgsConstructor @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SearchResult {
        private int position;
        private String siteName;
        private String title;
        private String snippet;
        private String url;
    }
}
```

- [ ] **Step 3: Create `TinyFetchRequest.java`**

```java
package com.ragchatbot.dto.websearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.*;

import java.util.List;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TinyFetchRequest {
    private List<String> urls;

    @Builder.Default
    private String format = "markdown";

    @Builder.Default
    private boolean links = false;

    @JsonProperty("image_links")
    @Builder.Default
    private boolean imageLinks = false;

    private String purpose;

    @JsonProperty("per_url_timeout_ms")
    @Builder.Default
    private int perUrlTimeoutMs = 45000;
}
```

- [ ] **Step 4: Create `TinyFetchResponse.java`**

```java
package com.ragchatbot.dto.websearch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.*;

import java.util.List;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class TinyFetchResponse {
    private List<FetchedPage> results;

    @Getter @Setter
    @NoArgsConstructor @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FetchedPage {
        private String url;
        private String content;
        private String title;
        private int statusCode;
    }
}
```

- [ ] **Step 5: Create `WebSearchResult.java`**

This is the unified result passed to the AI context — combining search metadata with fetched content.

```java
package com.ragchatbot.dto.websearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.*;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class WebSearchResult {
    private String title;
    private String url;
    private String snippet;
    private String content;   // Full extracted markdown (from TinyFetch), may be null
    private String siteName;
}
```

- [ ] **Step 6: Commit**

```bash
git add backend/src/main/java/com/ragchatbot/dto/websearch/
git commit -m "feat: add TinyFish request/response DTOs"
```

---

### Task 3: WebSearchService (Core TinyFish Integration)

**Files:**
- Create: `backend/src/main/java/com/ragchatbot/service/WebSearchService.java`
- Test: `backend/src/test/java/com/ragchatbot/service/WebSearchServiceTest.java`

**Interfaces:**
- Consumes: `TinyFishConfig` (Task 1), all DTOs from Task 2
- Produces: `WebSearchService.searchAndFetch(String query, String purpose): List<WebSearchResult>`, `WebSearchService.buildWebContext(List<WebSearchResult> results): String`

- [ ] **Step 1: Write the failing test**

```java
package com.ragchatbot.service;

import com.ragchatbot.config.TinyFishConfig;
import com.ragchatbot.dto.websearch.WebSearchResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WebSearchServiceTest {

    private WebSearchService webSearchService;

    @BeforeEach
    void setUp() {
        TinyFishConfig config = new TinyFishConfig();
        config.setEnabled(false); // Disabled = no API calls
        config.setApiKey("");
        webSearchService = new WebSearchService(config, null);
    }

    @Test
    void searchAndFetch_whenDisabled_returnsEmptyList() {
        List<WebSearchResult> results = webSearchService.searchAndFetch("test query", null);
        assertNotNull(results);
        assertTrue(results.isEmpty());
    }

    @Test
    void buildWebContext_withResults_formatsCorrectly() {
        List<WebSearchResult> results = List.of(
                WebSearchResult.builder()
                        .title("Test Article")
                        .url("https://example.com/article")
                        .snippet("A snippet about testing")
                        .content("Full content of the test article about unit testing.")
                        .siteName("Example.com")
                        .build(),
                WebSearchResult.builder()
                        .title("Another Article")
                        .url("https://example.com/another")
                        .snippet("Another snippet")
                        .content(null) // No fetched content
                        .siteName("Example.com")
                        .build()
        );

        String context = webSearchService.buildWebContext(results);
        assertNotNull(context);
        assertTrue(context.contains("Test Article"));
        assertTrue(context.contains("https://example.com/article"));
        assertTrue(context.contains("Full content of the test article"));
        assertTrue(context.contains("Another Article"));
    }

    @Test
    void buildWebContext_withEmptyList_returnsNull() {
        String context = webSearchService.buildWebContext(List.of());
        assertNull(context);
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cd backend && mvn test -pl . -Dtest=WebSearchServiceTest -Dspring.profiles.active=dev`
Expected: FAIL — `WebSearchService` class not found

- [ ] **Step 3: Implement `WebSearchService.java`**

```java
package com.ragchatbot.service;

import com.ragchatbot.config.TinyFishConfig;
import com.ragchatbot.dto.websearch.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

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

    private final TinyFishConfig config;
    private final WebClient webClient;

    public WebSearchService(TinyFishConfig config,
                            @Qualifier("tinyFishWebClient") WebClient webClient) {
        this.config = config;
        this.webClient = webClient;
    }

    /**
     * Search the web using TinySearch and optionally fetch top results with TinyFetch.
     *
     * @param query   The user's search query
     * @param purpose Optional context about why the search is being performed
     * @return List of web search results with optional extracted content
     */
    public List<WebSearchResult> searchAndFetch(String query, String purpose) {
        if (!config.isConfigured()) {
            log.debug("TinyFish not configured — skipping web search");
            return List.of();
        }

        try {
            // Step 1: TinySearch — discover relevant URLs
            List<TinySearchResponse.SearchResult> searchResults = tinySearch(query, purpose);
            if (searchResults.isEmpty()) {
                log.info("TinySearch returned 0 results for query: '{}'", query);
                return List.of();
            }

            // Step 2: TinyFetch — extract clean content from top URLs
            List<String> urlsToFetch = searchResults.stream()
                    .limit(config.getMaxFetchUrls())
                    .map(TinySearchResponse.SearchResult::getUrl)
                    .collect(Collectors.toList());

            List<TinyFetchResponse.FetchedPage> fetchedPages = tinyFetch(urlsToFetch, purpose);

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
                // Truncate content to keep token usage reasonable
                String content = r.getContent();
                if (content.length() > 2000) {
                    content = content.substring(0, 2000) + "... [truncated]";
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

        TinySearchRequest request = TinySearchRequest.builder()
                .query(query)
                .purpose(purpose)
                .build();

        TinySearchResponse response = webClient.post()
                .uri(config.getSearchUrl())
                .bodyValue(request)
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

    private List<TinyFetchResponse.FetchedPage> tinyFetch(List<String> urls, String purpose) {
        if (urls.isEmpty()) return List.of();

        log.info("📄 TinyFetch — fetching {} URLs", urls.size());

        TinyFetchRequest request = TinyFetchRequest.builder()
                .urls(urls)
                .format("markdown")
                .purpose(purpose)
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

        log.info("✅ TinyFetch returned {} pages", response.getResults().size());
        return response.getResults();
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

            // Match fetched content by URL
            fetchedPages.stream()
                    .filter(fp -> fp.getUrl() != null && fp.getUrl().equals(sr.getUrl()))
                    .filter(fp -> fp.getStatusCode() == 200)
                    .findFirst()
                    .ifPresent(fp -> builder.content(fp.getContent()));

            merged.add(builder.build());
        }

        return merged;
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `cd backend && mvn test -pl . -Dtest=WebSearchServiceTest -Dspring.profiles.active=dev`
Expected: 3 tests PASS

- [ ] **Step 5: Commit**

```bash
git add backend/src/main/java/com/ragchatbot/service/WebSearchService.java backend/src/test/java/com/ragchatbot/service/WebSearchServiceTest.java
git commit -m "feat: implement WebSearchService with TinySearch + TinyFetch"
```

---

### Task 4: Update ChatRequest DTO & ChatResponse DTO

**Files:**
- Modify: `backend/src/main/java/com/ragchatbot/dto/chat/ChatRequest.java`
- Modify: `backend/src/main/java/com/ragchatbot/dto/chat/ChatResponse.java`

**Interfaces:**
- Consumes: Nothing
- Produces: `ChatRequest.isUseWebSearch()` boolean field; `ChatResponse.isWebSearchUsed()` boolean, `ChatResponse.getWebSources()` list of `WebSource` objects

- [ ] **Step 1: Add `useWebSearch` field to `ChatRequest.java`**

Add after the `activeDocumentId` field:

```java
    /**
     * Whether to enable web search via TinyFish when document context
     * is insufficient. Defaults to true.
     */
    private boolean useWebSearch = true;
```

- [ ] **Step 2: Add web search fields to `ChatResponse.java`**

Add after the `ragUsed` field:

```java
    private boolean webSearchUsed;
    private List<WebSource> webSources;

    @Getter @Setter
    @NoArgsConstructor @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WebSource {
        private String title;
        private String url;
        private String siteName;
    }
```

- [ ] **Step 3: Commit**

```bash
git add backend/src/main/java/com/ragchatbot/dto/chat/ChatRequest.java backend/src/main/java/com/ragchatbot/dto/chat/ChatResponse.java
git commit -m "feat: add web search fields to ChatRequest and ChatResponse DTOs"
```

---

### Task 5: Update System Prompts for Web Context

**Files:**
- Modify: `backend/src/main/java/com/ragchatbot/ai/AiConfig.java`
- Modify: `backend/src/main/java/com/ragchatbot/ai/AiChatService.java`

**Interfaces:**
- Consumes: `AiConfig.WEB_SEARCH_SYSTEM_PROMPT`, `AiConfig.HYBRID_SYSTEM_PROMPT`
- Produces: `AiChatService.chat(String prompt, List<Message> history, String ragContext, String webContext)` (updated signature), `AiChatService.streamChat(String prompt, List<Message> history, String ragContext, String webContext)` (updated signature)

- [ ] **Step 1: Add web search system prompts to `AiConfig.java`**

Add these new constants after `RAG_SYSTEM_PROMPT`:

```java
    /**
     * System prompt when only web search context is available (no uploaded documents).
     */
    static final String WEB_SEARCH_SYSTEM_PROMPT = """
            You are a helpful, knowledgeable AI assistant.
            
            You have access to live web search results. Use the information below
            to provide accurate, up-to-date answers. Cite your sources naturally
            by mentioning the website name or linking the URL when relevant.
            
            <web_context>
            {webContext}
            </web_context>
            
            RULES:
            - Answer the user's question using the web search results when relevant.
            - Cite sources naturally (e.g. "According to [Site Name]..." or include the URL).
            - If the web results don't contain the answer, say so and answer from your own knowledge.
            - Be concise, accurate, and well-structured.
            - Use markdown formatting: **bold** for emphasis, bullet points for lists.
            - For code, wrap in fenced code blocks with the language specified.
            - Never add disclaimers about where your answer came from.
            """;

    /**
     * System prompt when BOTH document RAG and web search context are available.
     */
    static final String HYBRID_SYSTEM_PROMPT = """
            You are a helpful, knowledgeable AI assistant.
            
            The user has uploaded documents AND you have web search results available.
            
            <document_context>
            {context}
            </document_context>
            
            <web_context>
            {webContext}
            </web_context>
            
            RULES:
            - If the user's question is about their uploaded document, prioritize the document context.
            - If the user's question is about current events, general knowledge, or things not
              in the document, use the web search results. Cite web sources naturally.
            - If the document context contains [DOCUMENT_ERROR] or [DOCUMENT_PROCESSING],
              handle those as described and fall back to web search results.
            - Be concise, accurate, and well-structured.
            - Use markdown formatting: **bold** for emphasis, bullet points for lists.
            - For code, wrap in fenced code blocks with the language specified.
            - Never echo the raw document context, web context, or internal metadata.
            """;
```

- [ ] **Step 2: Update `AiChatService.getSystemPrompt` to accept web context**

Replace the existing `getSystemPrompt` method and update `chat` + `streamChat` signatures:

```java
    public String chat(String prompt, List<Message> conversationHistory,
                       String ragContext, String webContext) {
        log.debug("AI chat request — prompt length: {}, history size: {}, RAG: {}, Web: {}",
                prompt.length(), conversationHistory.size(),
                ragContext != null ? "yes" : "no",
                webContext != null ? "yes" : "no");

        String systemPrompt = getSystemPrompt(ragContext, webContext);

        try {
            long startTime = System.currentTimeMillis();
            String response = chatClient.prompt()
                    .system(systemPrompt)
                    .messages(conversationHistory)
                    .user(prompt)
                    .call()
                    .content();

            long elapsed = System.currentTimeMillis() - startTime;
            log.info("⚡ AI response time: {}ms — length: {}", elapsed,
                    response != null ? response.length() : 0);
            return response;
        } catch (Exception e) {
            log.error("AI chat error: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to get AI response: " + e.getMessage(), e);
        }
    }

    public Flux<String> streamChat(String prompt, List<Message> conversationHistory,
                                    String ragContext, String webContext) {
        log.debug("AI stream request — prompt length: {}, history size: {}, RAG: {}, Web: {}",
                prompt.length(), conversationHistory.size(),
                ragContext != null ? "yes" : "no",
                webContext != null ? "yes" : "no");

        String systemPrompt = getSystemPrompt(ragContext, webContext);

        try {
            long startTime = System.currentTimeMillis();
            java.util.concurrent.atomic.AtomicBoolean firstToken =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            return chatClient.prompt()
                    .system(systemPrompt)
                    .messages(conversationHistory)
                    .user(prompt)
                    .stream()
                    .content()
                    .doOnNext(token -> {
                        if (firstToken.compareAndSet(true, false)) {
                            long ttft = System.currentTimeMillis() - startTime;
                            log.info("⚡ Stream time-to-first-token: {}ms", ttft);
                        }
                    });
        } catch (Exception e) {
            log.error("AI stream error: {}", e.getMessage(), e);
            return Flux.error(new RuntimeException(
                    "Failed to stream AI response: " + e.getMessage(), e));
        }
    }

    private String getSystemPrompt(String ragContext, String webContext) {
        boolean hasRag = ragContext != null && !ragContext.isBlank();
        boolean hasWeb = webContext != null && !webContext.isBlank();

        if (hasRag && hasWeb) {
            return AiConfig.HYBRID_SYSTEM_PROMPT
                    .replace("{context}", ragContext)
                    .replace("{webContext}", webContext);
        } else if (hasRag) {
            return AiConfig.RAG_SYSTEM_PROMPT.replace("{context}", ragContext);
        } else if (hasWeb) {
            return AiConfig.WEB_SEARCH_SYSTEM_PROMPT.replace("{webContext}", webContext);
        } else {
            return AiConfig.BASE_SYSTEM_PROMPT;
        }
    }
```

- [ ] **Step 3: Commit**

```bash
git add backend/src/main/java/com/ragchatbot/ai/AiConfig.java backend/src/main/java/com/ragchatbot/ai/AiChatService.java
git commit -m "feat: update system prompts and AI service for web search context"
```

---

### Task 6: Wire Web Search into ChatService

**Files:**
- Modify: `backend/src/main/java/com/ragchatbot/service/ChatService.java`

**Interfaces:**
- Consumes: `WebSearchService.searchAndFetch(String, String)`, `WebSearchService.buildWebContext(List<WebSearchResult>)`, updated `AiChatService.chat(String, List, String, String)`, updated `AiChatService.streamChat(String, List, String, String)`, `ChatRequest.isUseWebSearch()`, `ChatResponse.WebSource`, `ChatResponse.isWebSearchUsed()`
- Produces: Updated `sendMessage()` and `prepareStream()` methods that orchestrate hybrid RAG + web search

- [ ] **Step 1: Inject `WebSearchService` into `ChatService`**

Add to the constructor:

```java
    private final WebSearchService webSearchService;

    public ChatService(AiChatService aiChatService,
                       RagService ragService,
                       ConversationService conversationService,
                       AuthService authService,
                       DocumentService documentService,
                       WebSearchService webSearchService,
                       ChatMessageRepository chatMessageRepository,
                       @Qualifier("chatExecutor") Executor chatExecutor,
                       ObjectMapper objectMapper) {
        this.aiChatService = aiChatService;
        this.ragService = ragService;
        this.conversationService = conversationService;
        this.authService = authService;
        this.documentService = documentService;
        this.webSearchService = webSearchService;
        this.chatMessageRepository = chatMessageRepository;
        this.chatExecutor = chatExecutor;
        this.objectMapper = objectMapper;
    }
```

- [ ] **Step 2: Add web search helper method to `ChatService`**

Add a private method to decide whether web search is needed and execute it:

```java
    /**
     * Perform web search if enabled and document RAG context is insufficient.
     * Returns null if web search is disabled, not needed, or fails.
     */
    private List<WebSearchResult> fetchWebSearchResults(
            String message, String ragContext, boolean useWebSearch) {
        if (!useWebSearch) {
            log.debug("Web search disabled for this request");
            return List.of();
        }

        // Skip web search if RAG context is rich enough (has real document content)
        if (ragContext != null && !ragContext.isBlank()
                && !ragContext.startsWith("[DOCUMENT_ERROR]")
                && !ragContext.startsWith("[DOCUMENT_PROCESSING]")) {
            log.debug("Document RAG context is sufficient — skipping web search");
            return List.of();
        }

        // Perform web search
        log.info("🌐 Document context insufficient — triggering TinyFish web search");
        return webSearchService.searchAndFetch(message,
                "Answer the user's question with accurate, current information");
    }
```

- [ ] **Step 3: Update `sendMessage()` to include web search**

In `sendMessage()`, after the parallel RAG + history futures complete, add web search:

Replace the AI call section (after `ragFuture.join()`) with:

```java
        List<ChatMessage> historyEntities = historyFuture.join();
        String ragContext = ragFuture.join();
        boolean ragUsed = ragContext != null;

        // Web search — runs if document context is empty/insufficient
        List<WebSearchResult> webResults = fetchWebSearchResults(
                request.getMessage(), ragContext, request.isUseWebSearch());
        String webContext = webSearchService.buildWebContext(webResults);
        boolean webSearchUsed = webContext != null;

        List<ChatMessage> contextHistory = historyEntities.size() > 1
                ? historyEntities.subList(0, historyEntities.size() - 1)
                : List.of();
        List<Message> aiHistory = aiChatService.buildMessageHistory(contextHistory, MAX_CONTEXT_MESSAGES);

        // 6. Call AI with both document and web context
        String aiResponseText = aiChatService.chat(request.getMessage(), aiHistory, ragContext, webContext);
```

And update the return statement to include web search data:

```java
        // Build web sources for the response
        List<ChatResponse.WebSource> webSources = webResults.stream()
                .map(r -> ChatResponse.WebSource.builder()
                        .title(r.getTitle())
                        .url(r.getUrl())
                        .siteName(r.getSiteName())
                        .build())
                .toList();

        return ChatResponse.builder()
                .messageId(botMsg.getId())
                .conversationId(conversation.getId())
                .conversationTitle(title)
                .role("ASSISTANT")
                .content(aiResponseText)
                .codeBlock(codeBlock)
                .ragUsed(ragUsed)
                .webSearchUsed(webSearchUsed)
                .webSources(webSearchUsed ? webSources : null)
                .createdAt(botMsg.getCreatedAt())
                .build();
```

- [ ] **Step 4: Update `prepareStream()` to include web search**

Similarly update `prepareStream()` — add web search after RAG context is resolved:

```java
        List<ChatMessage> historyEntities = historyFuture.join();
        String ragContext = ragFuture.join();

        // Web search — runs if document context is empty/insufficient
        List<WebSearchResult> webResults = fetchWebSearchResults(
                request.getMessage(), ragContext, request.isUseWebSearch());
        String webContext = webSearchService.buildWebContext(webResults);

        List<ChatMessage> contextHistory = historyEntities.size() > 1
                ? historyEntities.subList(0, historyEntities.size() - 1)
                : List.of();
        List<Message> aiHistory = aiChatService.buildMessageHistory(contextHistory, MAX_CONTEXT_MESSAGES);

        Flux<String> stream = aiChatService.streamChat(request.getMessage(), aiHistory, ragContext, webContext);

        return new StreamContext(conversation.getId(), user.getId(), stream);
```

- [ ] **Step 5: Update the `StreamContext` record**

Update the record to carry web source metadata for SSE delivery:

```java
    public record StreamContext(Long conversationId, Long userId,
                                Flux<String> stream, boolean webSearchUsed,
                                List<ChatResponse.WebSource> webSources) {}
```

And update the `prepareStream` return to:

```java
        List<ChatResponse.WebSource> webSources = webResults.stream()
                .map(r -> ChatResponse.WebSource.builder()
                        .title(r.getTitle())
                        .url(r.getUrl())
                        .siteName(r.getSiteName())
                        .build())
                .toList();

        return new StreamContext(conversation.getId(), user.getId(), stream,
                webContext != null, webContext != null ? webSources : null);
```

- [ ] **Step 6: Commit**

```bash
git add backend/src/main/java/com/ragchatbot/service/ChatService.java
git commit -m "feat: wire web search into ChatService hybrid RAG pipeline"
```

---

### Task 7: Update ChatController SSE Metadata

**Files:**
- Modify: `backend/src/main/java/com/ragchatbot/controller/ChatController.java`

**Interfaces:**
- Consumes: Updated `StreamContext` with `webSearchUsed()` and `webSources()` from Task 6
- Produces: SSE metadata JSON now includes `webSearchUsed` and `webSources` fields

- [ ] **Step 1: Update SSE completion metadata in `streamMessage()`**

In the `onComplete` lambda of the `streamMessage` method, update the metadata JSON to include web search info:

```java
                // onComplete — save response, send metadata, close cleanly
                () -> {
                    try {
                        chatService.saveStreamedResponse(ctx.conversationId(), fullResponse.toString());
                        emitter.send("data: [DONE]\n\n", MediaType.TEXT_PLAIN);

                        // Build metadata JSON with web search info
                        StringBuilder meta = new StringBuilder();
                        meta.append("{\"conversationId\":").append(ctx.conversationId());
                        meta.append(",\"webSearchUsed\":").append(ctx.webSearchUsed());
                        if (ctx.webSources() != null && !ctx.webSources().isEmpty()) {
                            meta.append(",\"webSources\":[");
                            for (int i = 0; i < ctx.webSources().size(); i++) {
                                ChatResponse.WebSource ws = ctx.webSources().get(i);
                                if (i > 0) meta.append(",");
                                meta.append("{\"title\":\"")
                                    .append(escapeJson(ws.getTitle()))
                                    .append("\",\"url\":\"")
                                    .append(escapeJson(ws.getUrl()))
                                    .append("\",\"siteName\":\"")
                                    .append(escapeJson(ws.getSiteName() != null ? ws.getSiteName() : ""))
                                    .append("\"}");
                            }
                            meta.append("]");
                        }
                        meta.append("}");

                        emitter.send("data: " + meta + "\n\n", MediaType.TEXT_PLAIN);
                        emitter.complete();
                    } catch (IOException e) {
                        log.warn("SSE completion failed: {}", e.getMessage());
                        emitter.completeWithError(e);
                    }
                }
```

- [ ] **Step 2: Add `escapeJson` helper method to `ChatController`**

```java
    private static String escapeJson(String text) {
        if (text == null) return "";
        return text.replace("\\", "\\\\")
                   .replace("\"", "\\\"")
                   .replace("\n", "\\n")
                   .replace("\r", "\\r")
                   .replace("\t", "\\t");
    }
```

- [ ] **Step 3: Commit**

```bash
git add backend/src/main/java/com/ragchatbot/controller/ChatController.java
git commit -m "feat: include web search metadata in SSE stream completion"
```

---

### Task 8: Frontend — Update API Client & Chat API

**Files:**
- Modify: `src/api/chat.js`

**Interfaces:**
- Consumes: Updated backend API responses with `webSearchUsed`, `webSources`
- Produces: `sendMessage()` now accepts and forwards `useWebSearch` param; `streamMessage()` `onDone` callback meta now includes `webSearchUsed` and `webSources`

- [ ] **Step 1: Update `sendMessage()` in `chat.js`**

```javascript
export async function sendMessage(conversationId, message, useRag = true,
                                   activeDocumentId = null, useWebSearch = true) {
  return api.post('/chat', { conversationId, message, useRag, activeDocumentId, useWebSearch });
}
```

- [ ] **Step 2: Update `streamMessage()` in `chat.js`**

Update the function signature and request body:

```javascript
export function streamMessage(conversationId, message, useRag = true,
                               activeDocumentId = null, useWebSearch = true,
                               onToken, onDone, onError) {
```

And update the fetch body:

```javascript
        body: JSON.stringify({ conversationId, message, useRag, activeDocumentId, useWebSearch }),
```

- [ ] **Step 3: Commit**

```bash
git add src/api/chat.js
git commit -m "feat: pass useWebSearch param to backend from frontend API"
```

---

### Task 9: Frontend — Display Web Sources in Chat Messages

**Files:**
- Modify: `src/App.jsx`
- Modify: `src/components/ChatMessage.jsx`
- Modify: `src/App.css`

**Interfaces:**
- Consumes: `streamMessage()` and `sendMessage()` updated APIs from Task 8
- Produces: `BotMessage` component renders clickable web source chips below AI responses when `webSources` is present

- [ ] **Step 1: Update `App.jsx` to capture web sources from stream metadata**

In the `handleSendMessage` `onDone` callback, capture `webSources`:

```javascript
      // onDone — append final AI message to state immediately
      (meta) => {
        const finalText = meta?.accumulatedText || '';
        const codeBlock = extractCodeBlock(finalText);
        const botMsg = {
          id: Date.now() + 1,
          type: 'bot',
          text: finalText,
          code: codeBlock,
          webSources: meta?.webSources || null,
          webSearchUsed: meta?.webSearchUsed || false,
        };
        setMessages((msgs) => [...msgs, botMsg]);
```

And similarly update `handleSendSync` to capture web sources from the sync response:

```javascript
      const botMsg = {
        id: response.messageId || (Date.now() + Math.random()),
        type: 'bot',
        text: response.content,
        code: response.codeBlock,
        webSources: response.webSources || null,
        webSearchUsed: response.webSearchUsed || false,
      };
```

- [ ] **Step 2: Update `BotMessage` component in `ChatMessage.jsx`**

Add a `webSources` prop and render source chips:

```jsx
export function BotMessage({ text, code, webSources }) {
  return (
    <div className="message bot-message">
      <div className="message-avatar">
        <ChatBotLogo />
      </div>
      <div className="message-content">
        {/* existing text/code rendering */}

        {webSources && webSources.length > 0 && (
          <div className="web-sources">
            <span className="web-sources-label">
              <span className="material-symbols-outlined">language</span>
              Sources
            </span>
            <div className="web-sources-list">
              {webSources.map((source, i) => (
                <a
                  key={i}
                  href={source.url}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="web-source-chip"
                  title={source.url}
                >
                  <img
                    src={`https://www.google.com/s2/favicons?sz=16&domain=${new URL(source.url).hostname}`}
                    alt=""
                    className="web-source-favicon"
                  />
                  <span>{source.title || source.siteName || new URL(source.url).hostname}</span>
                </a>
              ))}
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
```

- [ ] **Step 3: Update `App.jsx` message rendering to pass `webSources`**

In the message rendering loop, pass the new prop:

```jsx
<BotMessage key={msg.id} text={msg.text} code={msg.code} webSources={msg.webSources} />
```

- [ ] **Step 4: Add CSS styles for web source chips**

Append to `src/App.css`:

```css
/* ---- Web Source Citations ---- */
.web-sources {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid rgba(255, 255, 255, 0.08);
}

.web-sources-label {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 0.75rem;
  color: rgba(255, 255, 255, 0.5);
  margin-bottom: 8px;
  text-transform: uppercase;
  letter-spacing: 0.5px;
}

.web-sources-label .material-symbols-outlined {
  font-size: 14px;
}

.web-sources-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.web-source-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  background: rgba(255, 255, 255, 0.06);
  border: 1px solid rgba(255, 255, 255, 0.1);
  border-radius: 16px;
  color: rgba(255, 255, 255, 0.75);
  font-size: 0.78rem;
  text-decoration: none;
  transition: all 0.15s ease;
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.web-source-chip:hover {
  background: rgba(255, 255, 255, 0.12);
  border-color: rgba(255, 255, 255, 0.2);
  color: #fff;
}

.web-source-favicon {
  width: 14px;
  height: 14px;
  border-radius: 2px;
  flex-shrink: 0;
}
```

- [ ] **Step 5: Commit**

```bash
git add src/App.jsx src/components/ChatMessage.jsx src/App.css
git commit -m "feat: render web source citations in chat UI"
```

---

### Task 10: Verify End-to-End & Fix Existing Tests

**Files:**
- Modify: `backend/src/test/java/com/ragchatbot/service/AuthServiceTest.java` (if it breaks)
- Run: All existing tests

**Interfaces:**
- Consumes: All changes from Tasks 1-9
- Produces: All tests pass, application compiles and runs cleanly

- [ ] **Step 1: Run all backend tests**

Run: `cd backend && mvn test -Dspring.profiles.active=dev`
Expected: All tests PASS. If `AuthServiceTest` or `HealthControllerTest` fail due to the new `WebSearchService` bean, add `@MockBean WebSearchService webSearchService;` to the failing test class.

- [ ] **Step 2: Run frontend build**

Run: `cd c:\MyProjects\AI Rag ChatBot && npx vite build`
Expected: Build succeeds with no errors.

- [ ] **Step 3: Manual smoke test (with TinyFish API key)**

1. Set `TINYFISH_API_KEY` in `backend/.env` with a real key
2. Start backend: `cd backend && mvn spring-boot:run`
3. Start frontend: `npm run dev`
4. Login and ask a question that requires web search (e.g., "What are the latest news about AI?")
5. Verify: AI responds with web-sourced information and source chips appear below the response
6. Upload a document and ask about it
7. Verify: AI uses document context (no web search triggered), no source chips shown

- [ ] **Step 4: Test fallback when TinyFish is not configured**

1. Remove or blank out `TINYFISH_API_KEY` in `.env`
2. Restart backend
3. Ask any question
4. Verify: AI responds normally using only its own knowledge (no errors in logs about TinyFish)

- [ ] **Step 5: Commit any test fixes**

```bash
git add -A
git commit -m "fix: update tests for WebSearchService integration"
```

---

## Summary

| Task | Component | What it does |
|------|-----------|-------------|
| 1 | Config | TinyFish properties, `WebClient` bean |
| 2 | DTOs | Request/response models for TinySearch & TinyFetch |
| 3 | Service | `WebSearchService` — core TinyFish integration |
| 4 | DTOs | Add `useWebSearch` to request, web fields to response |
| 5 | AI | System prompts for web/hybrid context |
| 6 | Service | Wire web search into `ChatService` hybrid flow |
| 7 | Controller | SSE metadata with web source info |
| 8 | Frontend API | Pass `useWebSearch` param to backend |
| 9 | Frontend UI | Web source citation chips in chat messages |
| 10 | Testing | End-to-end verification, fix any broken tests |

