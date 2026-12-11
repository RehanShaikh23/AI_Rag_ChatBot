package com.ragchatbot.dto.websearch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.*;

import java.util.List;

@Getter @Setter
@NoArgsConstructor @AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class TinyFetchResponse {
    private List<FetchedPage> results;
    private List<FetchError> errors;

    @Getter @Setter
    @NoArgsConstructor @AllArgsConstructor
    @Builder
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FetchedPage {
        private String url;

        @JsonProperty("final_url")
        private String finalUrl;

        private String title;
        private String description;
        private String language;
        private String format;
        private String text;
        private String error;
    }

    @Getter @Setter
    @NoArgsConstructor @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FetchError {
        private String url;
        private String error;
    }
}
