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
    private int perUrlTimeoutMs = 10000;
}
