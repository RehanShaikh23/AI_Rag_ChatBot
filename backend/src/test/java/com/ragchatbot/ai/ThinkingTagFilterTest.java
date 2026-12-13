package com.ragchatbot.ai;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ThinkingTagFilterTest {

    @Test
    void strip_removesCompleteAndUnclosedThinkBlocks() {
        String input = "<think>Internal step 1\nstep 2</think>\n\nVisible answer.";
        assertEquals("Visible answer.", ThinkingTagFilter.strip(input));

        String unclosed = "Prefix <think>leaked reasoning";
        assertEquals("Prefix ", ThinkingTagFilter.strip(unclosed));
    }

    @Test
    void filterStream_stripsSplitThinkTagsAndPreservesNormalAngleBrackets() {
        Flux<String> input = Flux.just(
                "<thi",
                "nk>secret reasoning",
                "</thi",
                "nk>\n\nHello ",
                "world! ",
                "x < y && ",
                "<div>ok</div>"
        );

        List<String> out = ThinkingTagFilter.filterStream(input).collectList().block();
        assertNotNull(out);
        String joined = String.join("", out);
        assertEquals("Hello world! x < y && <div>ok</div>", joined);
        assertFalse(joined.contains("secret reasoning"));
    }
}
