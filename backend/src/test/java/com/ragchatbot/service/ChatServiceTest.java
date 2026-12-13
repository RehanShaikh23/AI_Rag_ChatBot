package com.ragchatbot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragchatbot.ai.AiChatService;
import com.ragchatbot.ai.RagService;
import com.ragchatbot.dto.chat.ChatProgressEvent;
import com.ragchatbot.dto.chat.ChatProgressEvent.Stage;
import com.ragchatbot.dto.chat.ChatRequest;
import com.ragchatbot.dto.chat.ChatResponse;
import com.ragchatbot.dto.websearch.WebSearchResult;
import com.ragchatbot.entity.ChatMessage;
import com.ragchatbot.entity.Conversation;
import com.ragchatbot.entity.Document;
import com.ragchatbot.entity.Document.DocumentStatus;
import com.ragchatbot.entity.User;
import com.ragchatbot.repository.ChatMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ChatServiceTest {

    @Mock private AiChatService aiChatService;
    @Mock private RagService ragService;
    @Mock private ConversationService conversationService;
    @Mock private AuthService authService;
    @Mock private DocumentService documentService;
    @Mock private WebSearchService webSearchService;
    @Mock private ChatMessageRepository chatMessageRepository;

    private ChatService chatService;
    private User testUser;
    private Conversation testConversation;

    @BeforeEach
    void setUp() {
        chatService = new ChatService(
                aiChatService,
                ragService,
                conversationService,
                authService,
                documentService,
                webSearchService,
                chatMessageRepository,
                Runnable::run,
                new ObjectMapper()
        );

        testUser = User.builder().id(1L).email("user@test.com").displayName("User").build();
        testConversation = Conversation.builder().id(10L).user(testUser).title("Test Chat").build();

        lenient().when(authService.getUserByEmail("user@test.com")).thenReturn(testUser);
        lenient().when(conversationService.createConversation(testUser, null)).thenReturn(testConversation);
        lenient().when(conversationService.getConversationWithMessages(10L, 1L)).thenReturn(testConversation);
        lenient().when(chatMessageRepository.save(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            m.setId(99L);
            return m;
        });
        lenient().when(chatMessageRepository.findByConversationIdOrderByCreatedAtAsc(10L)).thenReturn(List.of());
        lenient().when(aiChatService.buildMessageHistory(anyList(), anyInt())).thenReturn(List.of());
    }

    @Test
    void sendMessage_noDocuments_triggersWebSearchAndReturnsSources() {
        when(documentService.getLatestDocumentId(1L)).thenReturn(null);
        when(webSearchService.isAvailable()).thenReturn(true);

        List<WebSearchResult> webResults = List.of(
                WebSearchResult.builder()
                        .title("AI News")
                        .url("https://example.com/ai")
                        .siteName("example.com")
                        .content("Latest AI developments")
                        .build()
        );
        when(webSearchService.searchAndFetch(eq("What are the latest AI news?"), anyString()))
                .thenReturn(webResults);
        when(webSearchService.buildWebContext(webResults)).thenReturn("[Web Source 1: AI News]\nLatest AI developments");
        when(aiChatService.chat(eq("What are the latest AI news?"), anyList(), isNull(), anyString()))
                .thenReturn("Here is the latest AI news.");

        ChatRequest req = new ChatRequest();
        req.setMessage("What are the latest AI news?");

        ChatResponse response = chatService.sendMessage(req, "user@test.com");

        assertFalse(response.isRagUsed());
        assertTrue(response.isWebSearchUsed());
        assertNotNull(response.getWebSources());
        assertEquals(1, response.getWebSources().size());
        assertEquals("https://example.com/ai", response.getWebSources().get(0).getUrl());
        verify(aiChatService, never()).needsWebSearch(anyString(), anyString());
    }

    @Test
    void sendMessage_documentCoversQuery_skipsWebSearch() {
        when(documentService.getLatestDocumentId(1L)).thenReturn(5L);
        when(documentService.getDocumentEntity(5L)).thenReturn(
                Document.builder().id(5L).fileName("resume.pdf").status(DocumentStatus.COMPLETED).build());
        when(documentService.getDocumentChunkCount(5L)).thenReturn(3);
        when(ragService.getFullDocChunkThreshold()).thenReturn(15);
        when(ragService.getFullDocumentText(5L, 1L)).thenReturn("Skills: Java, Spring Boot");
        when(webSearchService.isAvailable()).thenReturn(true);
        when(aiChatService.needsWebSearch("Summarize my resume", "Skills: Java, Spring Boot"))
                .thenReturn(false);
        when(aiChatService.chat(eq("Summarize my resume"), anyList(), eq("Skills: Java, Spring Boot"), isNull()))
                .thenReturn("Your resume highlights Java and Spring Boot.");

        ChatRequest req = new ChatRequest();
        req.setMessage("Summarize my resume");

        ChatResponse response = chatService.sendMessage(req, "user@test.com");

        assertTrue(response.isRagUsed());
        assertFalse(response.isWebSearchUsed());
        assertNull(response.getWebSources());
        verify(webSearchService, never()).searchAndFetch(anyString(), any());
    }

    @Test
    void sendMessage_documentExistsButQueryNeedsWeb_runsHybridSearch() {
        when(documentService.getLatestDocumentId(1L)).thenReturn(5L);
        when(documentService.getDocumentEntity(5L)).thenReturn(
                Document.builder().id(5L).fileName("resume.pdf").status(DocumentStatus.COMPLETED).build());
        when(documentService.getDocumentChunkCount(5L)).thenReturn(3);
        when(ragService.getFullDocChunkThreshold()).thenReturn(15);
        when(ragService.getFullDocumentText(5L, 1L)).thenReturn("Skills: Java, Spring Boot");
        when(webSearchService.isAvailable()).thenReturn(true);
        when(aiChatService.needsWebSearch("What is Java 25 release date?", "Skills: Java, Spring Boot"))
                .thenReturn(true);

        List<WebSearchResult> webResults = List.of(
                WebSearchResult.builder()
                        .title("Java 25")
                        .url("https://openjdk.org/25")
                        .siteName("openjdk.org")
                        .content("Java 25 details")
                        .build()
        );
        when(webSearchService.searchAndFetch(eq("What is Java 25 release date?"), anyString()))
                .thenReturn(webResults);
        when(webSearchService.buildWebContext(webResults)).thenReturn("[Web Source 1: Java 25]");
        when(aiChatService.chat(eq("What is Java 25 release date?"), anyList(),
                eq("Skills: Java, Spring Boot"), eq("[Web Source 1: Java 25]")))
                .thenReturn("Java 25 was released...");

        ChatRequest req = new ChatRequest();
        req.setMessage("What is Java 25 release date?");

        ChatResponse response = chatService.sendMessage(req, "user@test.com");

        assertTrue(response.isRagUsed());
        assertTrue(response.isWebSearchUsed());
        assertEquals(1, response.getWebSources().size());
    }

    @Test
    void sendMessage_trivialGreeting_skipsWebSearch() {
        when(documentService.getLatestDocumentId(1L)).thenReturn(null);
        when(webSearchService.isAvailable()).thenReturn(true);
        when(aiChatService.chat(eq("Hello!"), anyList(), isNull(), isNull()))
                .thenReturn("Hi there! How can I help?");

        ChatRequest req = new ChatRequest();
        req.setMessage("Hello!");

        ChatResponse response = chatService.sendMessage(req, "user@test.com");

        assertFalse(response.isWebSearchUsed());
        verify(webSearchService, never()).searchAndFetch(anyString(), any());
    }

    @Test
    void sendMessage_webSearchDisabled_neverTriggersTinyFish() {
        when(documentService.getLatestDocumentId(1L)).thenReturn(null);
        when(aiChatService.chat(eq("Latest tech news?"), anyList(), isNull(), isNull()))
                .thenReturn("Here is a general answer.");

        ChatRequest req = new ChatRequest();
        req.setMessage("Latest tech news?");
        req.setUseWebSearch(false);

        ChatResponse response = chatService.sendMessage(req, "user@test.com");

        assertFalse(response.isWebSearchUsed());
        assertNull(response.getWebSources());
        verify(webSearchService, never()).isAvailable();
        verify(webSearchService, never()).searchAndFetch(anyString(), any());
        verify(aiChatService, never()).needsWebSearch(anyString(), anyString());
    }

    @Test
    void streamChatWithProgress_normalChat_emitsNormalStagesAndNeverTriggersTinyFish() {
        when(documentService.getLatestDocumentId(1L)).thenReturn(null);
        when(aiChatService.streamChat(eq("Explain REST APIs"), anyList(), isNull(), isNull()))
                .thenReturn(Flux.just("REST ", "uses HTTP."));

        ChatRequest req = new ChatRequest();
        req.setMessage("Explain REST APIs");
        req.setUseWebSearch(false);

        List<ChatProgressEvent> progressEvents = new ArrayList<>();
        StringBuilder tokens = new StringBuilder();
        AtomicBoolean completed = new AtomicBoolean(false);
        AtomicBoolean webUsed = new AtomicBoolean(true);

        chatService.streamChatWithProgress(req, "user@test.com", new ChatService.ChatStreamListener() {
            @Override
            public void onProgress(ChatProgressEvent event) {
                progressEvents.add(event);
            }

            @Override
            public void onToken(String token) {
                tokens.append(token);
            }

            @Override
            public void onComplete(Long conversationId, boolean webSearchUsed, List<ChatResponse.WebSource> webSources) {
                completed.set(true);
                webUsed.set(webSearchUsed);
            }

            @Override
            public void onError(Throwable error) {
                fail("Unexpected error: " + error.getMessage());
            }
        }, new ChatService.CancelToken());

        assertTrue(completed.get());
        assertFalse(webUsed.get());
        assertEquals("REST uses HTTP.", tokens.toString());
        assertEquals(List.of(
                Stage.UNDERSTANDING_QUERY,
                Stage.PREPARING_RESPONSE,
                Stage.GENERATING_ANSWER,
                Stage.FINALIZING_RESPONSE
        ), progressEvents.stream().map(ChatProgressEvent::getStage).toList());
        assertTrue(progressEvents.stream().noneMatch(ChatProgressEvent::isWebResearchRunning));
        verify(webSearchService, never()).searchAndFetchDetailed(anyString(), any(), any(), any());
        verify(webSearchService, never()).searchAndFetch(anyString(), any());
    }

    @Test
    void streamChatWithProgress_webSearchEnabled_emitsResearchStagesAndSources() {
        when(documentService.getLatestDocumentId(1L)).thenReturn(null);
        when(webSearchService.isAvailable()).thenReturn(true);

        List<WebSearchResult> webResults = List.of(
                WebSearchResult.builder()
                        .title("Spring Boot 3.4")
                        .url("https://spring.io/blog/spring-boot-3-4")
                        .siteName("spring.io")
                        .content("Release details")
                        .build()
        );
        when(webSearchService.searchAndFetchDetailed(
                eq("Spring Boot 3.4 features"), anyString(), any(), any()))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    var consumer = (java.util.function.Consumer<WebSearchService.SearchProgressUpdate>) inv.getArgument(3);
                    consumer.accept(new WebSearchService.SearchProgressUpdate(
                            WebSearchService.SearchPhase.SEARCHING, 0, 0, 0));
                    consumer.accept(new WebSearchService.SearchProgressUpdate(
                            WebSearchService.SearchPhase.COLLECTING, 1, 1, 0));
                    consumer.accept(new WebSearchService.SearchProgressUpdate(
                            WebSearchService.SearchPhase.REVIEWING, 1, 1, 0));
                    return new WebSearchService.WebSearchOutcome(
                            webResults, WebSearchService.SearchStatus.SUCCESS, 1, 1, 0);
                });
        when(webSearchService.buildWebContext(webResults)).thenReturn("[Web Source 1: Spring Boot 3.4]");
        when(aiChatService.streamChat(eq("Spring Boot 3.4 features"), anyList(), isNull(), anyString()))
                .thenReturn(Flux.just("Spring Boot 3.4 adds structured logging."));

        ChatRequest req = new ChatRequest();
        req.setMessage("Spring Boot 3.4 features");
        req.setUseWebSearch(true);

        List<ChatProgressEvent> progressEvents = new ArrayList<>();
        AtomicReference<List<ChatResponse.WebSource>> sourcesRef = new AtomicReference<>();
        AtomicBoolean webUsed = new AtomicBoolean(false);

        chatService.streamChatWithProgress(req, "user@test.com", new ChatService.ChatStreamListener() {
            @Override
            public void onProgress(ChatProgressEvent event) {
                progressEvents.add(event);
            }

            @Override
            public void onToken(String token) {}

            @Override
            public void onComplete(Long conversationId, boolean webSearchUsed, List<ChatResponse.WebSource> webSources) {
                webUsed.set(webSearchUsed);
                sourcesRef.set(webSources);
            }

            @Override
            public void onError(Throwable error) {
                fail("Unexpected error: " + error.getMessage());
            }
        }, new ChatService.CancelToken());

        assertTrue(webUsed.get());
        assertNotNull(sourcesRef.get());
        assertEquals(1, sourcesRef.get().size());
        assertEquals("https://spring.io/blog/spring-boot-3-4", sourcesRef.get().get(0).getUrl());
        assertEquals(List.of(
                Stage.UNDERSTANDING_QUERY,
                Stage.STARTING_RESEARCH,
                Stage.SEARCHING_WEBSITES,
                Stage.COLLECTING_INFORMATION,
                Stage.REVIEWING_SOURCES,
                Stage.PREPARING_FINAL_ANSWER,
                Stage.GENERATING_ANSWER,
                Stage.FINALIZING_RESPONSE
        ), progressEvents.stream().map(ChatProgressEvent::getStage).toList());
        assertEquals(1, progressEvents.stream()
                .filter(e -> e.getStage() == Stage.REVIEWING_SOURCES)
                .findFirst().orElseThrow().getSourcesCount());
    }

    @Test
    void streamChatWithProgress_whenWebSearchEmpty_doesNotFabricateSources() {
        when(documentService.getLatestDocumentId(1L)).thenReturn(null);
        when(webSearchService.isAvailable()).thenReturn(true);
        when(webSearchService.searchAndFetchDetailed(eq("rare query"), anyString(), any(), any()))
                .thenAnswer(inv -> {
                    @SuppressWarnings("unchecked")
                    var consumer = (java.util.function.Consumer<WebSearchService.SearchProgressUpdate>) inv.getArgument(3);
                    consumer.accept(new WebSearchService.SearchProgressUpdate(
                            WebSearchService.SearchPhase.SEARCHING, 0, 0, 0));
                    return WebSearchService.WebSearchOutcome.empty();
                });
        when(webSearchService.buildWebContext(List.of())).thenReturn(null);
        when(aiChatService.streamChat(eq("rare query"), anyList(), isNull(), isNull()))
                .thenReturn(Flux.just("Fallback answer."));

        ChatRequest req = new ChatRequest();
        req.setMessage("rare query");
        req.setUseWebSearch(true);

        List<ChatProgressEvent> progressEvents = new ArrayList<>();
        AtomicBoolean webUsed = new AtomicBoolean(true);

        chatService.streamChatWithProgress(req, "user@test.com", new ChatService.ChatStreamListener() {
            @Override
            public void onProgress(ChatProgressEvent event) {
                progressEvents.add(event);
            }

            @Override
            public void onToken(String token) {}

            @Override
            public void onComplete(Long conversationId, boolean webSearchUsed, List<ChatResponse.WebSource> webSources) {
                webUsed.set(webSearchUsed);
            }

            @Override
            public void onError(Throwable error) {
                fail("Unexpected error: " + error.getMessage());
            }
        }, new ChatService.CancelToken());

        assertFalse(webUsed.get());
        List<Stage> stages = progressEvents.stream().map(ChatProgressEvent::getStage).toList();
        assertFalse(stages.contains(Stage.COLLECTING_INFORMATION));
        assertFalse(stages.contains(Stage.REVIEWING_SOURCES));
        assertEquals(0, progressEvents.stream()
                .filter(e -> e.getStage() == Stage.PREPARING_FINAL_ANSWER)
                .findFirst().orElseThrow().getSourcesCount());
    }

    @Test
    void streamChatWithProgress_cancelledEarly_doesNotCallAiOrSaveAssistantMessage() {
        ChatService.CancelToken cancelToken = new ChatService.CancelToken();
        cancelToken.cancel();

        ChatRequest req = new ChatRequest();
        req.setMessage("Cancelled question");
        req.setUseWebSearch(false);

        AtomicBoolean completed = new AtomicBoolean(false);
        chatService.streamChatWithProgress(req, "user@test.com", new ChatService.ChatStreamListener() {
            @Override public void onProgress(ChatProgressEvent event) {}
            @Override public void onToken(String token) {}
            @Override public void onComplete(Long conversationId, boolean webSearchUsed, List<ChatResponse.WebSource> webSources) {
                completed.set(true);
            }
            @Override public void onError(Throwable error) {}
        }, cancelToken);

        assertFalse(completed.get());
        verify(aiChatService, never()).streamChat(anyString(), anyList(), any(), any());
        verify(chatMessageRepository, never()).save(any());
    }
}
