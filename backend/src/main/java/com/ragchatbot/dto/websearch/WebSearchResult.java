package com.ragchatbot.dto.websearch;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.*;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class WebSearchResult {
    private String title;
    private String url;
    private String snippet;
    private String content;   // Full extracted markdown (from TinyFetch), may be null
    private String siteName;
}
