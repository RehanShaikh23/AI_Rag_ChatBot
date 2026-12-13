package com.ragchatbot.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragchatbot.ai.AiChatService;
import com.ragchatbot.ai.RagService;
import com.ragchatbot.ai.ThinkingTagFilter;
import com.ragchatbot.dto.chat.ChatProgressEvent;
import com.ragchatbot.dto.chat.ChatProgressEvent.Stage;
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
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Orchestrates the full chat flow:
 * save user message → RAG lookup → web search (when enabled/needed) → AI call → save response → return.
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

    private boolean isValidDocContext(String ragContext) {
        return ragContext != null && !ragContext.isBlank()
                && !ragContext.startsWith("[DOCUMENT_ERROR]")
                && !ragContext.startsWith("[DOCUMENT_PROCESSING]");
    }

    /**
     * Perform web search if enabled, available, and either document RAG context
     * is missing/incomplete or the AI hybrid router determines web info is needed.
     */
    private List<WebSearchResult> fetchWebSearchResults(
            String message, String ragContext, boolean useWebSearch) {
        if (!useWebSearch) {
            log.debug("Web search disabled for request — skipping TinyFish");
            return List.of();
        }
        if (!webSearchService.isAvailable()) {
            log.debug("TinyFish is unavailable — skipping web search");
            return List.of();
        }

        if (isTrivialGreeting(message)) {
            log.debug("Skipping web search for conversational greeting");
            return List.of();
        }

        if (isValidDocContext(ragContext) && !aiChatService.needsWebSearch(message, ragContext)) {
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
     * Load/create conversation, save user message, and retrieve history + RAG context concurrently.
     */
    private BaseChatContext prepareBaseContext(ChatRequest request, String userEmail) {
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

        List<ChatMessage> contextHistory = historyEntities.size() > 1
                ? historyEntities.subList(0, historyEntities.size() - 1)
                : List.of();
        List<Message> aiHistory = aiChatService.buildMessageHistory(contextHistory, MAX_CONTEXT_MESSAGES);

        return new BaseChatContext(conversation, user.getId(), isNewConversation,
                historyEntities.size(), aiHistory, ragContext, ragUsed);
    }

    private List<ChatResponse.WebSource> mapWebSources(List<WebSearchResult> webResults) {
        if (webResults == null || webResults.isEmpty()) {
            return null;
        }
        return webResults.stream()
                .map(r -> ChatResponse.WebSource.builder()
                        .title(r.getTitle())
                        .url(r.getUrl())
                        .siteName(r.getSiteName())
                        .build())
                .toList();
    }

    /**
     * Shared context preparation for synchronous chat flow.
     */
    private PreparedChat prepareChat(ChatRequest request, String userEmail) {
        BaseChatContext base = prepareBaseContext(request, userEmail);

        List<WebSearchResult> webResults = fetchWebSearchResults(
                request.getMessage(), base.ragContext(), request.isUseWebSearch());
        String webContext = webSearchService.buildWebContext(webResults);
        boolean webSearchUsed = webContext != null;
        List<ChatResponse.WebSource> webSources = webSearchUsed ? mapWebSources(webResults) : null;

        return new PreparedChat(base.conversation(), base.userId(), base.isNewConversation(),
                base.aiHistory(), base.ragContext(), webContext, base.ragUsed(), webSearchUsed, webSources);
    }

    /**
     * Send a message synchronously and get the full AI response.
     */
    @Transactional
    public ChatResponse sendMessage(ChatRequest request, String userEmail) {
        log.info("Chat request from {} — conversationId: {}, webSearch: {}",
                userEmail, request.getConversationId(), request.isUseWebSearch());

        PreparedChat prepared = prepareChat(request, userEmail);
        String aiResponseText = ThinkingTagFilter.strip(aiChatService.chat(
                request.getMessage(), prepared.aiHistory(), prepared.ragContext(), prepared.webContext()));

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
     * Legacy synchronous preparation helper for SSE streaming.
     * Prefer {@link #streamChatWithProgress} for real-time stage updates.
     */
    public StreamContext prepareStream(ChatRequest request, String userEmail) {
        PreparedChat prepared = prepareChat(request, userEmail);

        Flux<String> stream = aiChatService.streamChat(
                request.getMessage(), prepared.aiHistory(), prepared.ragContext(), prepared.webContext());

        return new StreamContext(prepared.conversation().getId(), prepared.userId(),
                stream, prepared.webSearchUsed(), prepared.webSources());
    }

    /**
     * Execute the full streaming pipeline asynchronously, emitting privacy-safe progress stages
     * in real time before and during AI token generation, and supporting cancellation at any point.
     */
    public void streamChatWithProgress(
            ChatRequest request,
            String userEmail,
            ChatStreamListener listener,
            CancelToken cancelToken) {

        CancelToken cancellation = cancelToken != null ? cancelToken : new CancelToken();

        chatExecutor.execute(() -> {
            try {
                if (cancellation.isCancelled()) return;

                boolean webMode = request.isUseWebSearch();
                List<String> completedActions = new ArrayList<>();

                emitProgress(listener, ChatProgressEvent.builder()
                        .stage(Stage.UNDERSTANDING_QUERY)
                        .label(webMode ? "Understanding your search query" : "Understanding your question")
                        .webResearchRunning(false)
                        .completedActions(List.copyOf(completedActions))
                        .approach(webMode
                                ? "Reviewing your query and checking whether live web research is needed"
                                : "Reviewing your question and conversation context")
                        .build());

                BaseChatContext base = prepareBaseContext(request, userEmail);
                if (cancellation.isCancelled()) return;

                boolean hasValidDoc = isValidDocContext(base.ragContext());
                if (hasValidDoc) {
                    completedActions.add("Reviewed uploaded document context");
                } else if (base.ragContext() != null && base.ragContext().startsWith("[DOCUMENT_PROCESSING]")) {
                    completedActions.add("Checked uploaded document (still processing)");
                } else if (base.ragContext() != null && base.ragContext().startsWith("[DOCUMENT_ERROR]")) {
                    completedActions.add("Checked uploaded document (unavailable)");
                } else if (base.historySize() > 1) {
                    completedActions.add("Loaded conversation context");
                }

                String webContext = null;
                List<ChatResponse.WebSource> webSources = null;
                Integer sourcesCount = null;
                String approach;

                if (webMode) {
                    if (isTrivialGreeting(request.getMessage())) {
                        completedActions.add("Recognized greeting (web search skipped)");
                        approach = "Answering your greeting directly without running a web search";
                        emitProgress(listener, ChatProgressEvent.builder()
                                .stage(Stage.PREPARING_FINAL_ANSWER)
                                .label("Preparing the final answer")
                                .webResearchRunning(false)
                                .completedActions(List.copyOf(completedActions))
                                .approach(approach)
                                .build());
                    } else if (!webSearchService.isAvailable()) {
                        completedActions.add("Web search is unavailable in current configuration");
                        approach = "Answering from available knowledge and conversation context";
                        emitProgress(listener, ChatProgressEvent.builder()
                                .stage(Stage.PREPARING_FINAL_ANSWER)
                                .label("Preparing the final answer")
                                .webResearchRunning(false)
                                .completedActions(List.copyOf(completedActions))
                                .approach(approach)
                                .build());
                    } else if (hasValidDoc && !aiChatService.needsWebSearch(request.getMessage(), base.ragContext())) {
                        completedActions.add("Confirmed uploaded document covers your question");
                        approach = "Answering primarily from your uploaded document context";
                        emitProgress(listener, ChatProgressEvent.builder()
                                .stage(Stage.PREPARING_FINAL_ANSWER)
                                .label("Preparing the final answer")
                                .webResearchRunning(false)
                                .completedActions(List.copyOf(completedActions))
                                .approach(approach)
                                .build());
                    } else {
                        if (cancellation.isCancelled()) return;

                        emitProgress(listener, ChatProgressEvent.builder()
                                .stage(Stage.STARTING_RESEARCH)
                                .label("Starting web research")
                                .webResearchRunning(true)
                                .completedActions(List.copyOf(completedActions))
                                .approach("Initializing TinyFish web research for current external information")
                                .build());

                        WebSearchService.WebSearchOutcome outcome = executeWebSearchWithProgress(
                                request.getMessage(), cancellation, completedActions, listener);

                        if (cancellation.isCancelled()
                                || outcome.status() == WebSearchService.SearchStatus.CANCELLED) {
                            return;
                        }

                        List<WebSearchResult> webResults = outcome.results();
                        webContext = webSearchService.buildWebContext(webResults);
                        boolean hasWebResults = webContext != null;
                        webSources = hasWebResults ? mapWebSources(webResults) : null;

                        switch (outcome.status()) {
                            case EMPTY -> {
                                completedActions.add("Searched external websites — no matching results found");
                                sourcesCount = 0;
                                approach = "No matching web pages were found; answering from available knowledge";
                            }
                            case TIMED_OUT -> {
                                completedActions.add("Web search timed out — continuing without live pages");
                                sourcesCount = 0;
                                approach = "Web research timed out; answering from available knowledge";
                            }
                            case FAILED -> {
                                completedActions.add("Web search unavailable — continuing with available knowledge");
                                sourcesCount = 0;
                                approach = "External web search could not be reached; answering from available knowledge";
                            }
                            default -> {
                                sourcesCount = webResults.size();
                                approach = hasValidDoc
                                        ? "Combining " + sourcesCount + " retrieved web sources with your document context"
                                        : "Synthesizing " + sourcesCount + " retrieved web sources with clickable citations";
                            }
                        }

                        emitProgress(listener, ChatProgressEvent.builder()
                                .stage(Stage.PREPARING_FINAL_ANSWER)
                                .label("Preparing the final answer")
                                .webResearchRunning(false)
                                .sourcesCount(sourcesCount)
                                .completedActions(List.copyOf(completedActions))
                                .approach(approach)
                                .build());
                    }
                } else {
                    approach = hasValidDoc
                            ? "Answering using your uploaded document and conversation history"
                            : "Answering directly from AI knowledge and conversation history";
                    emitProgress(listener, ChatProgressEvent.builder()
                            .stage(Stage.PREPARING_RESPONSE)
                            .label("Preparing a response")
                            .webResearchRunning(false)
                            .completedActions(List.copyOf(completedActions))
                            .approach(approach)
                            .build());
                }

                if (cancellation.isCancelled()) return;

                boolean webSearchUsed = webContext != null;
                List<ChatResponse.WebSource> finalWebSources = webSources;
                Integer finalSourcesCount = sourcesCount;
                String finalApproach = approach;

                emitProgress(listener, ChatProgressEvent.builder()
                        .stage(Stage.GENERATING_ANSWER)
                        .label("Generating answer")
                        .webResearchRunning(false)
                        .sourcesCount(finalSourcesCount)
                        .completedActions(List.copyOf(completedActions))
                        .approach(finalApproach)
                        .build());

                Flux<String> stream = aiChatService.streamChat(
                        request.getMessage(), base.aiHistory(), base.ragContext(), webContext);

                StringBuilder fullResponse = new StringBuilder();
                Disposable subscription = stream.subscribe(
                        token -> {
                            if (cancellation.isCancelled()) {
                                return;
                            }
                            fullResponse.append(token);
                            listener.onToken(token);
                        },
                        error -> {
                            if (!cancellation.isCancelled()) {
                                listener.onError(error);
                            }
                        },
                        () -> {
                            if (cancellation.isCancelled()) {
                                return;
                            }
                            List<String> doneActions = new ArrayList<>(completedActions);
                            doneActions.add("Generated response");
                            emitProgress(listener, ChatProgressEvent.builder()
                                    .stage(Stage.FINALIZING_RESPONSE)
                                    .label("Finalizing response")
                                    .webResearchRunning(false)
                                    .sourcesCount(finalSourcesCount)
                                    .completedActions(doneActions)
                                    .approach(finalApproach)
                                    .build());

                            saveStreamedResponse(base.conversation().getId(), fullResponse.toString());
                            listener.onComplete(base.conversation().getId(), webSearchUsed, finalWebSources);
                        }
                );

                cancellation.onCancel(subscription::dispose);
            } catch (Exception ex) {
                if (!cancellation.isCancelled()) {
                    log.error("Streaming preparation failed: {}", ex.getMessage(), ex);
                    listener.onError(ex);
                }
            }
        });
    }

    private WebSearchService.WebSearchOutcome executeWebSearchWithProgress(
            String query,
            CancelToken cancellation,
            List<String> completedActions,
            ChatStreamListener listener) {

        String purpose = "Answer the user's question with accurate, current information";
        WebSearchService.WebSearchOutcome outcome = webSearchService.searchAndFetchDetailed(
                query,
                purpose,
                cancellation::isCancelled,
                update -> {
                    if (cancellation.isCancelled()) return;
                    switch (update.phase()) {
                        case SEARCHING -> emitProgress(listener, ChatProgressEvent.builder()
                                .stage(Stage.SEARCHING_WEBSITES)
                                .label("Searching relevant websites")
                                .webResearchRunning(true)
                                .completedActions(List.copyOf(completedActions))
                                .approach("Searching live web pages via TinyFish")
                                .build());
                        case COLLECTING -> {
                            completedActions.add("Found " + update.totalSources() + " relevant search results");
                            emitProgress(listener, ChatProgressEvent.builder()
                                    .stage(Stage.COLLECTING_INFORMATION)
                                    .label("Collecting information")
                                    .detail(update.fetchedOrAttemptedCount() > 0
                                            ? "Extracting content from top " + update.fetchedOrAttemptedCount() + " pages"
                                            : "Processing search snippets")
                                    .webResearchRunning(true)
                                    .sourcesCount(update.totalSources())
                                    .completedActions(List.copyOf(completedActions))
                                    .approach("Extracting readable content from discovered web pages")
                                    .build());
                        }
                        case REVIEWING -> {
                            if (update.fetchedOrAttemptedCount() > 0 && update.failedCount() == 0) {
                                completedActions.add("Extracted content from " + update.fetchedOrAttemptedCount() + " web pages");
                            } else if (update.fetchedOrAttemptedCount() > 0) {
                                completedActions.add("Extracted " + update.fetchedOrAttemptedCount() + " pages ("
                                        + update.failedCount() + " unavailable; using snippets)");
                            } else {
                                completedActions.add("Used search snippets (" + update.totalSources()
                                        + " sources; full page content unavailable)");
                            }
                            emitProgress(listener, ChatProgressEvent.builder()
                                    .stage(Stage.REVIEWING_SOURCES)
                                    .label("Reviewing retrieved sources")
                                    .webResearchRunning(false)
                                    .sourcesCount(update.totalSources())
                                    .completedActions(List.copyOf(completedActions))
                                    .approach("Reviewing " + update.totalSources() + " retrieved sources before answering")
                                    .build());
                        }
                    }
                });

        // Fallback if a unit test mock only stubbed searchAndFetch()
        if (outcome == null) {
            emitProgress(listener, ChatProgressEvent.builder()
                    .stage(Stage.SEARCHING_WEBSITES)
                    .label("Searching relevant websites")
                    .webResearchRunning(true)
                    .completedActions(List.copyOf(completedActions))
                    .approach("Searching live web pages via TinyFish")
                    .build());
            List<WebSearchResult> fallbackResults = webSearchService.searchAndFetch(query, purpose);
            if (fallbackResults == null || fallbackResults.isEmpty()) {
                return WebSearchService.WebSearchOutcome.empty();
            }
            completedActions.add("Found " + fallbackResults.size() + " relevant search results");
            emitProgress(listener, ChatProgressEvent.builder()
                    .stage(Stage.REVIEWING_SOURCES)
                    .label("Reviewing retrieved sources")
                    .webResearchRunning(false)
                    .sourcesCount(fallbackResults.size())
                    .completedActions(List.copyOf(completedActions))
                    .approach("Reviewing " + fallbackResults.size() + " retrieved sources before answering")
                    .build());
            return new WebSearchService.WebSearchOutcome(
                    fallbackResults,
                    WebSearchService.SearchStatus.SUCCESS,
                    fallbackResults.size(),
                    fallbackResults.size(),
                    0);
        }

        return outcome;
    }

    private void emitProgress(ChatStreamListener listener, ChatProgressEvent event) {
        if (listener != null) {
            listener.onProgress(event);
        }
    }

    /**
     * Save the completed streamed response.
     */
    @Transactional
    public void saveStreamedResponse(Long conversationId, String fullContent) {
        String sanitized = ThinkingTagFilter.strip(fullContent);
        ChatResponse.CodeBlock codeBlock = extractCodeBlock(sanitized);
        ChatMessage botMsg = ChatMessage.builder()
                .conversation(Conversation.builder().id(conversationId).build())
                .role(MessageRole.ASSISTANT)
                .content(sanitized)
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

    private record BaseChatContext(
            Conversation conversation,
            Long userId,
            boolean isNewConversation,
            int historySize,
            List<Message> aiHistory,
            String ragContext,
            boolean ragUsed) {}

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

    /**
     * Callbacks for real-time progress and token streaming.
     */
    public interface ChatStreamListener {
        void onProgress(ChatProgressEvent event);
        void onToken(String token);
        void onComplete(Long conversationId, boolean webSearchUsed, List<ChatResponse.WebSource> webSources);
        void onError(Throwable error);
    }

    /**
     * Thread-safe cancellation token shared between controller SSE emitter and service pipeline.
     */
    public static final class CancelToken {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicReference<Runnable> onCancelHook = new AtomicReference<>();

        public boolean isCancelled() {
            return cancelled.get();
        }

        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                Runnable hook = onCancelHook.getAndSet(null);
                if (hook != null) {
                    try {
                        hook.run();
                    } catch (Exception ignored) {}
                }
            }
        }

        public void onCancel(Runnable hook) {
            if (cancelled.get()) {
                if (hook != null) {
                    try {
                        hook.run();
                    } catch (Exception ignored) {}
                }
                return;
            }
            onCancelHook.set(hook);
            if (cancelled.get()) {
                Runnable pending = onCancelHook.getAndSet(null);
                if (pending != null) {
                    try {
                        pending.run();
                    } catch (Exception ignored) {}
                }
            }
        }
    }
}
