package com.ragchatbot.dto.websearch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.*;

import java.util.List;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class TinySearchResponse {
    private String query;
    private List<SearchResult> results;

    @Getter @Setter
    @NoArgsConstructor @AllArgsConstructor
    @Builder
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SearchResult {
        private int position;

        @JsonProperty("site_name")
        private String siteName;

        private String title;
        private String snippet;
        private String url;
        private String date;
    }
}
