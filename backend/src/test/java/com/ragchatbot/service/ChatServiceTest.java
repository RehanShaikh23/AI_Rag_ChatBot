package com.ragchatbot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragchatbot.ai.AiChatService;
import com.ragchatbot.ai.RagService;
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

import java.util.List;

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

        when(authService.getUserByEmail("user@test.com")).thenReturn(testUser);
        when(conversationService.createConversation(testUser, null)).thenReturn(testConversation);
        when(conversationService.getConversationWithMessages(10L, 1L)).thenReturn(testConversation);
        when(chatMessageRepository.save(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            m.setId(99L);
            return m;
        });
        when(chatMessageRepository.findByConversationIdOrderByCreatedAtAsc(10L)).thenReturn(List.of());
        when(aiChatService.buildMessageHistory(anyList(), anyInt())).thenReturn(List.of());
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
}
