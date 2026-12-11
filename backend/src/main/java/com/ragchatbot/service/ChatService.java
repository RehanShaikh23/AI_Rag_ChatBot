package com.ragchatbot.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragchatbot.ai.AiChatService;
import com.ragchatbot.ai.RagService;
import com.ragchatbot.dto.chat.ChatRequest;
import com.ragchatbot.dto.chat.ChatResponse;
import com.ragchatbot.dto.websearch.WebSearchResult;
import com.ragchatbot.entity.ChatMessage;
import com.ragchatbot.entity.ChatMessage.MessageRole;
import com.ragchatbot.entity.Conversation;
import com.ragchatbot.entity.Document;
import com.ragchatbot.entity.Document.DocumentStatus;
import com.ragchatbot.entity.User;
import com.ragchatbot.repository.ChatMessageRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Orchestrates the full chat flow:
 * save user message → RAG lookup → web search (if needed) → AI call → save response → return.
 */
@Service
@Slf4j
public class ChatService {

    private final AiChatService aiChatService;
    private final RagService ragService;
    private final ConversationService conversationService;
    private final AuthService authService;
    private final DocumentService documentService;
    private final WebSearchService webSearchService;
    private final ChatMessageRepository chatMessageRepository;
    private final Executor chatExecutor;
    private final ObjectMapper objectMapper;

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

    private static final int MAX_CONTEXT_MESSAGES = 10;

    private static final Set<String> TRIVIAL_GREETINGS = Set.of(
            "hi", "hello", "hey", "hii", "yo", "sup",
            "thanks", "thank you", "thx", "ok", "okay", "bye", "goodbye",
            "good morning", "good afternoon", "good evening"
    );

    // Regex to detect code blocks in AI responses: ```lang\n...\n```
    private static final Pattern CODE_BLOCK_PATTERN =
            Pattern.compile("```(\\w+)?\\n([\\s\\S]*?)```", Pattern.MULTILINE);

    /**
     * Resolve the active document ID for RAG:
     *  - If the request specifies one, use it.
     *  - Otherwise, fall back to the user's most recently uploaded document.
     */
    private Long resolveActiveDocumentId(ChatRequest request, Long userId) {
        if (request.getActiveDocumentId() != null) {
            log.debug("Using client-specified activeDocumentId: {}", request.getActiveDocumentId());
            return request.getActiveDocumentId();
        }
        Long latestId = documentService.getLatestDocumentId(userId);
        log.debug("No activeDocumentId in request — resolved latest: {}", latestId);
        return latestId;
    }

    /**
     * Fetch RAG context, preferring full-document retrieval for small docs.
     * Checks document processing status first to prevent hallucination on failed documents.
     */
    private String fetchRagContext(String message, Long userId, Long documentId) {
        if (documentId == null) {
            log.info("📭 No documents available — RAG context will be null");
            return null;
        }

        Document doc = documentService.getDocumentEntity(documentId);
        if (doc != null && doc.getStatus() == DocumentStatus.FAILED) {
            log.warn("❌ Document {} has FAILED status — injecting error context", documentId);
            String errorDetail = doc.getErrorMessage() != null ? doc.getErrorMessage() : "Unknown processing error";
            return "[DOCUMENT_ERROR] The document '" + doc.getFileName()
                    + "' failed to process and could not be indexed for search. "
                    + "Error: " + errorDetail
                    + ". The user should be informed that their document could not be processed.";
        }
        if (doc != null && doc.getStatus() != DocumentStatus.COMPLETED) {
            log.info("⏳ Document {} is still {} — injecting processing context", documentId, doc.getStatus());
            return "[DOCUMENT_PROCESSING] The document '" + doc.getFileName()
                    + "' is still being processed (status: " + doc.getStatus()
                    + "). The user should be asked to wait a moment and try again.";
        }

        int chunkCount = documentService.getDocumentChunkCount(documentId);
        int threshold = ragService.getFullDocChunkThreshold();

        if (chunkCount > 0 && chunkCount <= threshold) {
            log.info("📄 Document {} has {} chunks (≤ threshold {}) — using FULL document text",
                    documentId, chunkCount, threshold);
            String fullText = ragService.getFullDocumentText(documentId, userId);
            if (fullText != null) {
                return fullText;
            }
            log.warn("⚠️ Full-text fetch returned null — falling back to similarity search");
        }

        return ragService.searchRelevantContext(message, userId, documentId);
    }

    /**
     * Perform web search if enabled, available, and either document RAG context
     * is missing/incomplete or the AI hybrid router determines web info is needed.
     */
    private List<WebSearchResult> fetchWebSearchResults(
            String message, String ragContext, boolean useWebSearch) {
        if (!useWebSearch || !webSearchService.isAvailable()) {
            log.debug("Web search skipped (useWebSearch={}, available={})",
                    useWebSearch, webSearchService.isAvailable());
            return List.of();
        }

        if (isTrivialGreeting(message)) {
            log.debug("Skipping web search for conversational greeting");
            return List.of();
        }

        boolean hasValidDocContext = ragContext != null && !ragContext.isBlank()
                && !ragContext.startsWith("[DOCUMENT_ERROR]")
                && !ragContext.startsWith("[DOCUMENT_PROCESSING]");

        if (hasValidDocContext && !aiChatService.needsWebSearch(message, ragContext)) {
            log.debug("Document RAG context covers query — skipping web search");
            return List.of();
        }

        log.info("🌐 Triggering TinyFish web search");
        return webSearchService.searchAndFetch(message,
                "Answer the user's question with accurate, current information");
    }

    private boolean isTrivialGreeting(String message) {
        if (message == null) return true;
        String normalized = message.trim().toLowerCase().replaceAll("[!.?,]+$", "");
        return normalized.isBlank() || TRIVIAL_GREETINGS.contains(normalized);
    }

    /**
     * Shared context preparation for both synchronous and streaming chat flows.
     */
    private PreparedChat prepareChat(ChatRequest request, String userEmail) {
        User user = authService.getUserByEmail(userEmail);

        Conversation conversation;
        boolean isNewConversation = false;
        if (request.getConversationId() != null) {
            conversation = conversationService.getConversationWithMessages(
                    request.getConversationId(), user.getId());
        } else {
            conversation = conversationService.createConversation(user, null);
            isNewConversation = true;
        }

        ChatMessage userMsg = ChatMessage.builder()
                .conversation(conversation)
                .role(MessageRole.USER)
                .content(request.getMessage())
                .build();
        chatMessageRepository.save(userMsg);

        if (isNewConversation) {
            conversationService.autoGenerateTitle(conversation.getId(), request.getMessage());
        }

        Long activeDocId = resolveActiveDocumentId(request, user.getId());

        CompletableFuture<List<ChatMessage>> historyFuture = CompletableFuture.supplyAsync(() ->
                chatMessageRepository.findByConversationIdOrderByCreatedAtAsc(conversation.getId()),
                chatExecutor);

        CompletableFuture<String> ragFuture = CompletableFuture.supplyAsync(() ->
                request.isUseRag()
                        ? fetchRagContext(request.getMessage(), user.getId(), activeDocId)
                        : null,
                chatExecutor);

        List<ChatMessage> historyEntities = historyFuture.join();
        String ragContext = ragFuture.join();
        boolean ragUsed = ragContext != null;

        List<WebSearchResult> webResults = fetchWebSearchResults(
                request.getMessage(), ragContext, request.isUseWebSearch());
        String webContext = webSearchService.buildWebContext(webResults);
        boolean webSearchUsed = webContext != null;

        List<ChatMessage> contextHistory = historyEntities.size() > 1
                ? historyEntities.subList(0, historyEntities.size() - 1)
                : List.of();
        List<Message> aiHistory = aiChatService.buildMessageHistory(contextHistory, MAX_CONTEXT_MESSAGES);

        List<ChatResponse.WebSource> webSources = webSearchUsed
                ? webResults.stream()
                        .map(r -> ChatResponse.WebSource.builder()
                                .title(r.getTitle())
                                .url(r.getUrl())
                                .siteName(r.getSiteName())
                                .build())
                        .toList()
                : null;

        return new PreparedChat(conversation, user.getId(), isNewConversation,
                aiHistory, ragContext, webContext, ragUsed, webSearchUsed, webSources);
    }

    /**
     * Send a message synchronously and get the full AI response.
     */
    @Transactional
    public ChatResponse sendMessage(ChatRequest request, String userEmail) {
        log.info("Chat request from {} — conversationId: {}", userEmail, request.getConversationId());

        PreparedChat prepared = prepareChat(request, userEmail);
        String aiResponseText = aiChatService.chat(
                request.getMessage(), prepared.aiHistory(), prepared.ragContext(), prepared.webContext());

        ChatResponse.CodeBlock codeBlock = extractCodeBlock(aiResponseText);

        ChatMessage botMsg = ChatMessage.builder()
                .conversation(prepared.conversation())
                .role(MessageRole.ASSISTANT)
                .content(aiResponseText)
                .codeBlock(codeBlock != null ? serializeCodeBlock(codeBlock) : null)
                .build();
        botMsg = chatMessageRepository.save(botMsg);

        log.info("Chat response saved — conversationId: {}, msgId: {}",
                prepared.conversation().getId(), botMsg.getId());

        String title = prepared.conversation().getTitle();
        if (prepared.isNewConversation()) {
            Conversation updated = conversationService.getConversationWithMessages(
                    prepared.conversation().getId(), prepared.userId());
            title = updated.getTitle();
        }

        return ChatResponse.builder()
                .messageId(botMsg.getId())
                .conversationId(prepared.conversation().getId())
                .conversationTitle(title)
                .role("ASSISTANT")
                .content(aiResponseText)
                .codeBlock(codeBlock)
                .ragUsed(prepared.ragUsed())
                .webSearchUsed(prepared.webSearchUsed())
                .webSources(prepared.webSources())
                .createdAt(botMsg.getCreatedAt())
                .build();
    }

    /**
     * Stream a response via SSE. The user message is saved before streaming;
     * the assistant message is saved after the stream completes.
     * NOTE: NOT @Transactional — the Flux is consumed AFTER this method returns,
     * so a transaction here would close prematurely. Each DB operation manages
     * its own transaction instead.
     */
    public StreamContext prepareStream(ChatRequest request, String userEmail) {
        PreparedChat prepared = prepareChat(request, userEmail);

        Flux<String> stream = aiChatService.streamChat(
                request.getMessage(), prepared.aiHistory(), prepared.ragContext(), prepared.webContext());

        return new StreamContext(prepared.conversation().getId(), prepared.userId(),
                stream, prepared.webSearchUsed(), prepared.webSources());
    }

    /**
     * Save the completed streamed response.
     */
    @Transactional
    public void saveStreamedResponse(Long conversationId, String fullContent) {
        ChatResponse.CodeBlock codeBlock = extractCodeBlock(fullContent);
        ChatMessage botMsg = ChatMessage.builder()
                .conversation(Conversation.builder().id(conversationId).build())
                .role(MessageRole.ASSISTANT)
                .content(fullContent)
                .codeBlock(codeBlock != null ? serializeCodeBlock(codeBlock) : null)
                .build();
        chatMessageRepository.save(botMsg);
        log.debug("Saved streamed response for conversation {}", conversationId);
    }

    /**
     * Get all messages for a conversation.
     */
    @Transactional(readOnly = true)
    public List<ChatResponse> getMessages(Long conversationId, String userEmail) {
        User user = authService.getUserByEmail(userEmail);
        conversationService.getConversationWithMessages(conversationId, user.getId());

        List<ChatMessage> messages = chatMessageRepository
                .findByConversationIdOrderByCreatedAtAsc(conversationId);

        return messages.stream().map(msg -> {
            ChatResponse.CodeBlock codeBlock = msg.getCodeBlock() != null
                    ? deserializeCodeBlock(msg.getCodeBlock())
                    : extractCodeBlock(msg.getContent());

            return ChatResponse.builder()
                    .messageId(msg.getId())
                    .conversationId(conversationId)
                    .role(msg.getRole().name())
                    .content(msg.getContent())
                    .codeBlock(codeBlock)
                    .tokenCount(msg.getTokenCount())
                    .createdAt(msg.getCreatedAt())
                    .build();
        }).toList();
    }

    private ChatResponse.CodeBlock extractCodeBlock(String text) {
        if (text == null) return null;
        Matcher matcher = CODE_BLOCK_PATTERN.matcher(text);
        if (matcher.find()) {
            String lang = matcher.group(1) != null ? matcher.group(1) : "text";
            String code = matcher.group(2).trim();
            return ChatResponse.CodeBlock.builder().lang(lang).content(code).build();
        }
        return null;
    }

    private String serializeCodeBlock(ChatResponse.CodeBlock cb) {
        try {
            return objectMapper.writeValueAsString(
                    Map.of("lang", cb.getLang(), "content", cb.getContent()));
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize code block: {}", e.getMessage());
            return null;
        }
    }

    private ChatResponse.CodeBlock deserializeCodeBlock(String json) {
        try {
            var node = objectMapper.readTree(json);
            String lang = node.has("lang") ? node.get("lang").asText() : "text";
            String content = node.has("content") ? node.get("content").asText() : "";
            return ChatResponse.CodeBlock.builder().lang(lang).content(content).build();
        } catch (Exception e) {
            log.warn("Failed to deserialize code block: {}", e.getMessage());
        }
        return null;
    }

    private record PreparedChat(
            Conversation conversation,
            Long userId,
            boolean isNewConversation,
            List<Message> aiHistory,
            String ragContext,
            String webContext,
            boolean ragUsed,
            boolean webSearchUsed,
            List<ChatResponse.WebSource> webSources) {}

    /**
     * Holds stream context for SSE delivery.
     */
    public record StreamContext(Long conversationId, Long userId, Flux<String> stream,
                                boolean webSearchUsed, List<ChatResponse.WebSource> webSources) {}
}
