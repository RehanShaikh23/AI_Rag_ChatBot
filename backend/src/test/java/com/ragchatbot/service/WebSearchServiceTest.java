package com.ragchatbot.service;

import com.ragchatbot.config.TinyFishConfig;
import com.ragchatbot.dto.websearch.WebSearchResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class WebSearchServiceTest {

    private WebSearchService disabledService;

    @BeforeEach
    void setUp() {
        TinyFishConfig config = new TinyFishConfig();
        config.setEnabled(false);
        config.setApiKey("");
        disabledService = new WebSearchService(config, WebClient.builder().build());
    }

    @Test
    void searchAndFetch_whenDisabled_returnsEmptyList() {
        List<WebSearchResult> results = disabledService.searchAndFetch("test query", null);
        assertNotNull(results);
        assertTrue(results.isEmpty());
    }

    @Test
    void searchAndFetch_deserializesTinySearchGetAndTinyFetchPost() {
        TinyFishConfig config = new TinyFishConfig();
        config.setEnabled(true);
        config.setApiKey("sk-test-key");
        config.setSearchUrl("https://api.search.tinyfish.ai");
        config.setFetchUrl("https://api.fetch.tinyfish.ai");
        config.setMaxSearchResults(5);
        config.setMaxFetchUrls(2);

        List<ClientRequest> recordedRequests = new ArrayList<>();
        ExchangeFunction mockExchange = req -> {
            recordedRequests.add(req);
            String host = req.url().getHost();
            if ("api.search.tinyfish.ai".equals(host)) {
                assertEquals(HttpMethod.GET, req.method());
                assertTrue(req.url().getQuery().contains("query="));
                String json = """
                        {
                          "query": "java 21",
                          "results": [
                            {
                              "position": 1,
                              "site_name": "oracle.com",
                              "title": "Java 21 Release",
                              "snippet": "Java 21 LTS snippet",
                              "url": "https://oracle.com/java21"
                            },
                            {
                              "position": 2,
                              "site_name": "openjdk.org",
                              "title": "OpenJDK 21",
                              "snippet": "OpenJDK snippet",
                              "url": "https://openjdk.org/21"
                            }
                          ]
                        }
                        """;
                return Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body(json)
                        .build());
            } else {
                assertEquals(HttpMethod.POST, req.method());
                String json = """
                        {
                          "results": [
                            {
                              "url": "https://oracle.com/java21",
                              "final_url": "https://oracle.com/java21",
                              "title": "Java 21 Release",
                              "format": "markdown",
                              "text": "# Java 21 LTS Full Markdown Content"
                            },
                            {
                              "url": "https://openjdk.org/21",
                              "error": "timeout"
                            }
                          ],
                          "errors": []
                        }
                        """;
                return Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body(json)
                        .build());
            }
        };

        WebClient mockClient = WebClient.builder().exchangeFunction(mockExchange).build();
        WebSearchService service = new WebSearchService(config, mockClient);

        List<WebSearchResult> results = service.searchAndFetch("java 21", "answer question");

        assertEquals(2, recordedRequests.size());
        assertEquals(2, results.size());
        assertEquals("oracle.com", results.get(0).getSiteName());
        assertEquals("# Java 21 LTS Full Markdown Content", results.get(0).getContent());
        assertEquals("openjdk.org", results.get(1).getSiteName());
        assertNull(results.get(1).getContent()); // Failed fetch falls back cleanly
        assertEquals("OpenJDK snippet", results.get(1).getSnippet());
    }

    @Test
    void searchAndFetch_whenTinyFetchFails_fallsBackToSearchSnippets() {
        TinyFishConfig config = new TinyFishConfig();
        config.setEnabled(true);
        config.setApiKey("sk-test-key");
        config.setSearchUrl("https://api.search.tinyfish.ai");
        config.setFetchUrl("https://api.fetch.tinyfish.ai");

        ExchangeFunction mockExchange = req -> {
            if ("api.search.tinyfish.ai".equals(req.url().getHost())) {
                String json = """
                        {
                          "results": [
                            {
                              "position": 1,
                              "site_name": "example.com",
                              "title": "Fallback Title",
                              "snippet": "Useful search snippet",
                              "url": "https://example.com/page"
                            }
                          ]
                        }
                        """;
                return Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body(json)
                        .build());
            }
            return Mono.just(ClientResponse.create(HttpStatus.INTERNAL_SERVER_ERROR).build());
        };

        WebClient mockClient = WebClient.builder().exchangeFunction(mockExchange).build();
        WebSearchService service = new WebSearchService(config, mockClient);

        List<WebSearchResult> results = service.searchAndFetch("fallback test", null);

        assertEquals(1, results.size());
        assertEquals("Fallback Title", results.get(0).getTitle());
        assertEquals("Useful search snippet", results.get(0).getSnippet());
        assertNull(results.get(0).getContent());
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
                        .content(null)
                        .siteName("Example.com")
                        .build()
        );

        String context = disabledService.buildWebContext(results);
        assertNotNull(context);
        assertTrue(context.contains("Test Article"));
        assertTrue(context.contains("https://example.com/article"));
        assertTrue(context.contains("Full content of the test article"));
        assertTrue(context.contains("Another Article"));
        assertTrue(context.contains("Another snippet"));
    }

    @Test
    void buildWebContext_withEmptyList_returnsNull() {
        String context = disabledService.buildWebContext(List.of());
        assertNull(context);
    }

    @Test
    void searchAndFetchDetailed_encodesSpecialCharactersAndEmitsConfirmedPhases() {
        TinyFishConfig config = new TinyFishConfig();
        config.setEnabled(true);
        config.setApiKey("sk-secret-key-should-never-leak");
        config.setSearchUrl("https://api.search.tinyfish.ai");
        config.setFetchUrl("https://api.fetch.tinyfish.ai");

        ExchangeFunction mockExchange = req -> {
            if ("api.search.tinyfish.ai".equals(req.url().getHost())) {
                String json = """
                        {
                          "results": [
                            {
                              "position": 1,
                              "site_name": "react.dev",
                              "title": "useEffect",
                              "snippet": "useEffect reference",
                              "url": "https://react.dev/reference/react/useEffect"
                            }
                          ]
                        }
                        """;
                return Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body(json)
                        .build());
            }
            String json = """
                    {
                      "results": [
                        {
                          "url": "https://react.dev/reference/react/useEffect",
                          "text": "useEffect Hook documentation"
                        }
                      ]
                    }
                    """;
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(json)
                    .build());
        };

        WebClient mockClient = WebClient.builder().exchangeFunction(mockExchange).build();
        WebSearchService service = new WebSearchService(config, mockClient);

        List<WebSearchService.SearchPhase> phases = new ArrayList<>();
        WebSearchService.WebSearchOutcome outcome = service.searchAndFetchDetailed(
                "React useEffect(() => {}, []) & C++",
                "answer question",
                () -> false,
                update -> phases.add(update.phase())
        );

        assertEquals(WebSearchService.SearchStatus.SUCCESS, outcome.status());
        assertEquals(1, outcome.discoveredCount());
        assertEquals(1, outcome.fetchedCount());
        assertEquals(0, outcome.failedFetchCount());
        assertEquals(List.of(
                WebSearchService.SearchPhase.SEARCHING,
                WebSearchService.SearchPhase.COLLECTING,
                WebSearchService.SearchPhase.REVIEWING
        ), phases);
    }

    @Test
    void searchAndFetchDetailed_whenEmptyResults_doesNotEmitCollectingOrReviewing() {
        TinyFishConfig config = new TinyFishConfig();
        config.setEnabled(true);
        config.setApiKey("sk-test");
        config.setSearchUrl("https://api.search.tinyfish.ai");
        config.setFetchUrl("https://api.fetch.tinyfish.ai");

        ExchangeFunction mockExchange = req -> Mono.just(ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body("{\"results\": []}")
                .build());

        WebSearchService service = new WebSearchService(
                config, WebClient.builder().exchangeFunction(mockExchange).build());

        List<WebSearchService.SearchPhase> phases = new ArrayList<>();
        WebSearchService.WebSearchOutcome outcome = service.searchAndFetchDetailed(
                "obscure nonexistent query",
                null,
                () -> false,
                update -> phases.add(update.phase())
        );

        assertEquals(WebSearchService.SearchStatus.EMPTY, outcome.status());
        assertTrue(outcome.results().isEmpty());
        assertEquals(List.of(WebSearchService.SearchPhase.SEARCHING), phases);
    }

    @Test
    void searchAndFetchDetailed_whenSearchTimesOut_returnsTimedOutStatus() {
        TinyFishConfig config = new TinyFishConfig();
        config.setEnabled(true);
        config.setApiKey("sk-test");
        config.setSearchUrl("https://api.search.tinyfish.ai");
        config.setFetchUrl("https://api.fetch.tinyfish.ai");

        ExchangeFunction mockExchange = req -> Mono.error(new TimeoutException("tinyfish timeout"));
        WebSearchService service = new WebSearchService(
                config, WebClient.builder().exchangeFunction(mockExchange).build());

        WebSearchService.WebSearchOutcome outcome = service.searchAndFetchDetailed(
                "timeout test", null, () -> false, null);

        assertEquals(WebSearchService.SearchStatus.TIMED_OUT, outcome.status());
        assertTrue(outcome.results().isEmpty());
    }

    @Test
    void searchAndFetchDetailed_whenCancelledAfterSearch_skipsTinyFetch() {
        TinyFishConfig config = new TinyFishConfig();
        config.setEnabled(true);
        config.setApiKey("sk-test");
        config.setSearchUrl("https://api.search.tinyfish.ai");
        config.setFetchUrl("https://api.fetch.tinyfish.ai");

        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<ClientRequest> recordedRequests = new ArrayList<>();
        ExchangeFunction mockExchange = req -> {
            recordedRequests.add(req);
            cancelled.set(true); // Simulate user cancelling during TinySearch
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body("{\"results\":[{\"title\":\"T\",\"url\":\"https://example.com\"}]}")
                    .build());
        };

        WebSearchService service = new WebSearchService(
                config, WebClient.builder().exchangeFunction(mockExchange).build());

        WebSearchService.WebSearchOutcome outcome = service.searchAndFetchDetailed(
                "cancel test", null, cancelled::get, null);

        assertEquals(WebSearchService.SearchStatus.CANCELLED, outcome.status());
        assertEquals(1, recordedRequests.size()); // TinyFetch was never called
    }
}
