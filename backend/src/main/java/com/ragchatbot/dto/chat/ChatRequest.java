package com.ragchatbot.dto.chat;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.*;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
public class ChatRequest {

    /**
     * If null, a new conversation is auto-created.
     */
    @Positive(message = "Conversation ID must be positive")
    private Long conversationId;

    @NotBlank(message = "Message cannot be empty")
    @Size(max = 10000, message = "Message must be under 10,000 characters")
    private String message;

    /**
     * Whether to include RAG context from uploaded documents.
     */
    private boolean useRag = true;

    /**
     * If set, scopes the RAG search to this specific document only.
     * If null, the most recently uploaded document is used.
     */
    @Positive(message = "Active document ID must be positive")
    private Long activeDocumentId;

    /**
     * Whether to enable web search via TinyFish when document context
     * is insufficient. Defaults to true.
     */
    private boolean useWebSearch = true;
}
