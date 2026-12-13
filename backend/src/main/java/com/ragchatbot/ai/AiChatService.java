package com.ragchatbot.ai;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Core AI chat service that wraps Spring AI's ChatClient for
 * synchronous and streaming responses with conversation context.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AiChatService {

    private static final Pattern DOC_REFERENCE_PATTERN = Pattern.compile(
            "\\b(this|the|my|uploaded)\\s+(document|doc|file|pdf|resume|cv|report|paper|article|text)\\b|"
                    + "\\b(summari[sz]e\\s+(this|it|the\\s+doc)|what\\s+does\\s+(it|the\\s+doc)\\s+say)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final int ROUTER_EXCERPT_CHARS = 1200;

    private final ChatClient chatClient;

    /**
     * Send a prompt with conversation history and get a complete response.
     *
     * @param prompt              The user's message
     * @param conversationHistory Previous messages for context
     * @param ragContext          Optional RAG-retrieved context (null if not used)
     * @param webContext          Optional web search context (null if not used)
     * @return The AI-generated response text
     */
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

            String cleaned = ThinkingTagFilter.strip(response);
            long elapsed = System.currentTimeMillis() - startTime;
            log.info("⚡ AI response time: {}ms — length: {}", elapsed,
                    cleaned != null ? cleaned.length() : 0);
            return cleaned;
        } catch (Exception e) {
            log.error("AI chat error: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to get AI response: " + e.getMessage(), e);
        }
    }

    /**
     * Backward-compatible overload (no web context).
     */
    public String chat(String prompt, List<Message> conversationHistory, String ragContext) {
        return chat(prompt, conversationHistory, ragContext, null);
    }

    /**
     * Stream a response token-by-token via Flux for SSE delivery.
     *
     * @param prompt              The user's message
     * @param conversationHistory Previous messages for context
     * @param ragContext          Optional RAG-retrieved context
     * @param webContext          Optional web search context
     * @return A Flux of string tokens
     */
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
            return ThinkingTagFilter.filterStream(
                    chatClient.prompt()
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
                            }));
        } catch (Exception e) {
            log.error("AI stream error: {}", e.getMessage(), e);
            return Flux.error(new RuntimeException(
                    "Failed to stream AI response: " + e.getMessage(), e));
        }
    }

    /**
     * Backward-compatible overload (no web context).
     */
    public Flux<String> streamChat(String prompt, List<Message> conversationHistory,
                                    String ragContext) {
        return streamChat(prompt, conversationHistory, ragContext, null);
    }

    /**
     * Decide whether an incoming question needs live web search even though
     * document RAG context was found.
     *
     * @param prompt     The user's question
     * @param ragContext The retrieved document excerpt
     * @return true if the AI determines live web search is needed; false otherwise
     */
    public boolean needsWebSearch(String prompt, String ragContext) {
        if (prompt == null || prompt.isBlank()) {
            return false;
        }
        if (DOC_REFERENCE_PATTERN.matcher(prompt).find()) {
            log.debug("Prompt explicitly references uploaded document — skipping web search");
            return false;
        }
        if (ragContext == null || ragContext.isBlank()) {
            return true;
        }

        String excerpt = ragContext.length() > ROUTER_EXCERPT_CHARS
                ? ragContext.substring(0, ROUTER_EXCERPT_CHARS)
                : ragContext;

        try {
            String decision = chatClient.prompt()
                    .options(OpenAiChatOptions.builder()
                            .maxTokens(5)
                            .temperature(0.0)
                            .build())
                    .system("""
                            You are a strict routing classifier for a hybrid RAG chatbot.
                            The user has an uploaded document excerpt below.
                            Reply ONLY with "WEB" if the user's question asks about current events,
                            recent news, real-time facts, or an external topic completely unrelated
                            to the document excerpt.
                            Reply ONLY with "DOC" if the question is about the document, asks to
                            summarize/explain uploaded content, or is a basic coding/general chat prompt.
                            """)
                    .user("Document excerpt:\n" + excerpt + "\n\nUser question:\n" + prompt)
                    .call()
                    .content();

            boolean shouldSearch = decision != null
                    && decision.trim().toUpperCase(Locale.ROOT).startsWith("WEB");
            log.debug("Hybrid web-search router decision: '{}' -> {}", decision, shouldSearch);
            return shouldSearch;
        } catch (Exception e) {
            log.warn("Hybrid router check failed (defaulting to document context): {}", e.getMessage());
            return false;
        }
    }

    /**
     * Convert stored message entities to Spring AI Message objects.
     */
    public List<Message> buildMessageHistory(
            List<com.ragchatbot.entity.ChatMessage> storedMessages, int maxMessages) {

        List<Message> messages = new ArrayList<>();
        int start = Math.max(0, storedMessages.size() - maxMessages);

        for (int i = start; i < storedMessages.size(); i++) {
            com.ragchatbot.entity.ChatMessage msg = storedMessages.get(i);
            switch (msg.getRole()) {
                case USER -> messages.add(new UserMessage(msg.getContent()));
                case ASSISTANT -> messages.add(new AssistantMessage(msg.getContent()));
                default -> { /* skip SYSTEM messages in history */ }
            }
        }
        return messages;
    }

    /**
     * Select the appropriate system prompt based on available context.
     */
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
}
