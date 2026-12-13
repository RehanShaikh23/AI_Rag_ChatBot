package com.ragchatbot.ai;

import reactor.core.publisher.Flux;

import java.util.regex.Pattern;

/**
 * Strips private model reasoning blocks ({@code <think>...</think>}) from
 * both complete responses and token streams without adding latency to normal tokens.
 */
public final class ThinkingTagFilter {

    private static final String OPEN_TAG = "<think>";
    private static final String CLOSE_TAG = "</think>";
    private static final Pattern COMPLETE_THINK_PATTERN =
            Pattern.compile("<think>[\\s\\S]*?</think>\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern UNCLOSED_THINK_PATTERN =
            Pattern.compile("<think>[\\s\\S]*$", Pattern.CASE_INSENSITIVE);

    private ThinkingTagFilter() {}

    /**
     * Strip any {@code <think>...</think>} blocks from a complete response string.
     */
    public static String strip(String text) {
        if (text == null || text.isEmpty() || !text.toLowerCase().contains(OPEN_TAG)) {
            return text;
        }
        String cleaned = COMPLETE_THINK_PATTERN.matcher(text).replaceAll("");
        cleaned = UNCLOSED_THINK_PATTERN.matcher(cleaned).replaceAll("");
        return cleaned.stripLeading();
    }

    /**
     * Filter a token stream so {@code <think>...</think>} blocks (even split across chunks)
     * are never emitted to the client.
     */
    public static Flux<String> filterStream(Flux<String> tokens) {
        return Flux.defer(() -> {
            StreamState state = new StreamState();
            return tokens
                    .mapNotNull(state::accept)
                    .filter(s -> !s.isEmpty())
                    .concatWith(Flux.defer(() -> {
                        String tail = state.flush();
                        return tail.isEmpty() ? Flux.empty() : Flux.just(tail);
                    }));
        });
    }

    private static final class StreamState {
        private boolean inThink = false;
        private boolean emittedAnything = false;
        private final StringBuilder buffer = new StringBuilder();

        String accept(String chunk) {
            if (chunk == null || chunk.isEmpty()) {
                return "";
            }
            if (!inThink && buffer.isEmpty() && chunk.indexOf('<') < 0) {
                if (emittedAnything) {
                    return chunk;
                }
                emittedAnything = true;
                return chunk;
            }

            buffer.append(chunk);
            StringBuilder out = new StringBuilder();

            while (!buffer.isEmpty()) {
                String current = buffer.toString();
                String lower = current.toLowerCase();

                if (inThink) {
                    int closeIdx = lower.indexOf(CLOSE_TAG);
                    if (closeIdx >= 0) {
                        int afterClose = closeIdx + CLOSE_TAG.length();
                        if (!emittedAnything) {
                            while (afterClose < current.length()
                                    && Character.isWhitespace(current.charAt(afterClose))) {
                                afterClose++;
                            }
                        }
                        buffer.delete(0, afterClose);
                        inThink = false;
                    } else {
                        // Keep at most CLOSE_TAG.length() - 1 trailing chars in case tag is split
                        int keep = Math.min(buffer.length(), CLOSE_TAG.length() - 1);
                        if (buffer.length() > keep) {
                            buffer.delete(0, buffer.length() - keep);
                        }
                        break;
                    }
                } else {
                    int openIdx = lower.indexOf(OPEN_TAG);
                    if (openIdx >= 0) {
                        if (openIdx > 0) {
                            out.append(current, 0, openIdx);
                            emittedAnything = true;
                        }
                        buffer.delete(0, openIdx + OPEN_TAG.length());
                        inThink = true;
                    } else {
                        int partialLen = trailingPrefixLength(lower, OPEN_TAG);
                        int safeLen = current.length() - partialLen;
                        if (safeLen > 0) {
                            out.append(current, 0, safeLen);
                            emittedAnything = true;
                            buffer.delete(0, safeLen);
                        }
                        break;
                    }
                }
            }

            return out.toString();
        }

        String flush() {
            if (inThink || buffer.isEmpty()) {
                buffer.setLength(0);
                return "";
            }
            String remaining = buffer.toString();
            buffer.setLength(0);
            return remaining;
        }

        private static int trailingPrefixLength(String text, String tag) {
            int max = Math.min(text.length(), tag.length() - 1);
            for (int len = max; len >= 1; len--) {
                if (text.endsWith(tag.substring(0, len))) {
                    return len;
                }
            }
            return 0;
        }
    }
}
