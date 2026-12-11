package com.ragchatbot.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
@ConfigurationProperties(prefix = "app.tinyfish")
@Getter @Setter
public class TinyFishConfig {

    private String apiKey;
    private String searchUrl = "https://api.search.tinyfish.ai";
    private String fetchUrl = "https://api.fetch.tinyfish.ai";
    private int maxSearchResults = 5;
    private int maxFetchUrls = 3;
    private int searchTimeoutMs = 10000;
    private int fetchTimeoutMs = 15000;
    private boolean enabled = true;

    /**
     * Whether TinyFish is configured and usable.
     */
    public boolean isConfigured() {
        return enabled && apiKey != null && !apiKey.isBlank()
                && !apiKey.equals("your_tinyfish_api_key_here");
    }

    @Bean("tinyFishWebClient")
    public WebClient tinyFishWebClient() {
        return WebClient.builder()
                .defaultHeader("X-API-Key", apiKey != null ? apiKey : "")
                .defaultHeader("Content-Type", "application/json")
                .codecs(configurer -> configurer
                        .defaultCodecs()
                        .maxInMemorySize(2 * 1024 * 1024)) // 2MB
                .build();
    }
}
