package com.ragchatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragchatbot.dto.ApiResponse;
import com.ragchatbot.dto.chat.ChatProgressEvent;
import com.ragchatbot.dto.chat.ChatRequest;
import com.ragchatbot.dto.chat.ChatResponse;
import com.ragchatbot.exception.ResourceNotFoundException;
import com.ragchatbot.service.ChatService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
@Slf4j
@Tag(name = "Chat", description = "AI chat — send messages and receive responses")
public class ChatController {

    private final ChatService chatService;
    private final ObjectMapper objectMapper;

    @PostMapping
    @Operation(summary = "Send a message and receive a complete AI response")
    public ResponseEntity<ApiResponse<ChatResponse>> sendMessage(
            @Valid @RequestBody ChatRequest request,
            Authentication authentication) {
        ChatResponse response = chatService.sendMessage(request, authentication.getName());
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Send a message and receive a streamed AI response and activity progress via SSE")
    public ResponseBodyEmitter streamMessage(
            @Valid @RequestBody ChatRequest request,
            Authentication authentication) {

        // 5-minute timeout — long enough for web research + large responses
        ResponseBodyEmitter emitter = new ResponseBodyEmitter(300_000L);
        ChatService.CancelToken cancelToken = new ChatService.CancelToken();
        SseStreamSender sender = new SseStreamSender(emitter, cancelToken, objectMapper);

        emitter.onCompletion(cancelToken::cancel);
        emitter.onTimeout(() -> {
            log.warn("SSE emitter timed out");
            cancelToken.cancel();
            sender.complete();
        });
        emitter.onError(ex -> cancelToken.cancel());

        chatService.streamChatWithProgress(request, authentication.getName(), new ChatService.ChatStreamListener() {
            @Override
            public void onProgress(ChatProgressEvent event) {
                sender.sendProgress(event);
            }

            @Override
            public void onToken(String token) {
                sender.sendToken(token);
            }

            @Override
            public void onComplete(Long conversationId, boolean webSearchUsed, List<ChatResponse.WebSource> webSources) {
                sender.sendDoneAndComplete(conversationId, webSearchUsed, webSources);
            }

            @Override
            public void onError(Throwable error) {
                String safeMessage = sanitizeErrorMessage(error);
                log.error("Stream error: {}", error.getMessage());
                sender.sendErrorAndComplete(safeMessage, error);
            }
        }, cancelToken);

        return emitter;
    }

    @GetMapping("/{conversationId}/messages")
    @Operation(summary = "Get all messages for a conversation")
    public ResponseEntity<ApiResponse<List<ChatResponse>>> getMessages(
            @PathVariable Long conversationId,
            Authentication authentication) {
        List<ChatResponse> messages = chatService.getMessages(conversationId, authentication.getName());
        return ResponseEntity.ok(ApiResponse.ok(messages));
    }

    private String sanitizeErrorMessage(Throwable error) {
        if (error instanceof ResourceNotFoundException || error instanceof IllegalArgumentException) {
            return error.getMessage();
        }
        return "Unable to generate a response right now. Please try again.";
    }

    /**
     * Thread-safe SSE writer that preserves token spacing and shuts down cleanly on client abort.
     */
    private static final class SseStreamSender {
        private final ResponseBodyEmitter emitter;
        private final ChatService.CancelToken cancelToken;
        private final ObjectMapper objectMapper;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        SseStreamSender(ResponseBodyEmitter emitter,
                        ChatService.CancelToken cancelToken,
                        ObjectMapper objectMapper) {
            this.emitter = emitter;
            this.cancelToken = cancelToken;
            this.objectMapper = objectMapper;
        }

        synchronized void sendProgress(ChatProgressEvent event) {
            if (closed.get() || cancelToken.isCancelled()) return;
            try {
                String payload = objectMapper.writeValueAsString(event);
                emitter.send("event: progress\ndata: " + payload + "\n\n", MediaType.TEXT_PLAIN);
            } catch (IOException | IllegalStateException e) {
                handleDisconnect(e);
            }
        }

        synchronized void sendToken(String token) {
            if (closed.get() || cancelToken.isCancelled()) return;
            try {
                String escapedToken = token.replace("\n", "\\n");
                emitter.send("data: " + escapedToken + "\n\n", MediaType.TEXT_PLAIN);
            } catch (IOException | IllegalStateException e) {
                handleDisconnect(e);
            }
        }

        synchronized void sendDoneAndComplete(
                Long conversationId,
                boolean webSearchUsed,
                List<ChatResponse.WebSource> webSources) {
            if (closed.get() || cancelToken.isCancelled()) return;
            try {
                emitter.send("data: [DONE]\n\n", MediaType.TEXT_PLAIN);

                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("conversationId", conversationId);
                meta.put("webSearchUsed", webSearchUsed);
                if (webSources != null && !webSources.isEmpty()) {
                    meta.put("webSources", webSources);
                }
                emitter.send("event: meta\ndata: " + objectMapper.writeValueAsString(meta) + "\n\n",
                        MediaType.TEXT_PLAIN);
                closed.set(true);
                emitter.complete();
            } catch (IOException | IllegalStateException e) {
                handleDisconnect(e);
            }
        }

        synchronized void sendErrorAndComplete(String safeMessage, Throwable error) {
            if (closed.getAndSet(true)) return;
            try {
                String errorJson = objectMapper.writeValueAsString(
                        Map.of("type", "error", "message", safeMessage));
                emitter.send("event: error\ndata: " + errorJson + "\n\n", MediaType.TEXT_PLAIN);
                emitter.send("data: [ERROR]\n\n", MediaType.TEXT_PLAIN);
                emitter.complete();
            } catch (IOException | IllegalStateException e) {
                cancelToken.cancel();
                try {
                    emitter.completeWithError(error);
                } catch (IllegalStateException ignored) {}
            }
        }

        synchronized void complete() {
            if (closed.getAndSet(true)) return;
            try {
                emitter.complete();
            } catch (IllegalStateException ignored) {}
        }

        private void handleDisconnect(Exception e) {
            log.warn("SSE send failed (client likely disconnected): {}", e.getMessage());
            closed.set(true);
            cancelToken.cancel();
            try {
                emitter.complete();
            } catch (IllegalStateException ignored) {}
        }
    }
}
