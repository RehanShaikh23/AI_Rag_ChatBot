package com.ragchatbot.dto.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.*;

import java.util.List;

/**
 * Privacy-safe, structured activity update streamed to the client during
 * response generation. Never contains internal chain-of-thought or raw prompts.
 */
@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ChatProgressEvent {

    @Builder.Default
    private String type = "progress";

    private Stage stage;
    private String label;
    private String detail;
    private boolean webResearchRunning;
    private Integer sourcesCount;
    private List<String> completedActions;
    private String approach;

    public enum Stage {
        UNDERSTANDING_QUERY,
        PREPARING_RESPONSE,
        STARTING_RESEARCH,
        SEARCHING_WEBSITES,
        COLLECTING_INFORMATION,
        REVIEWING_SOURCES,
        PREPARING_FINAL_ANSWER,
        GENERATING_ANSWER,
        FINALIZING_RESPONSE
    }
}
