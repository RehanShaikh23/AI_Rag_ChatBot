package com.ragchatbot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragchatbot.dto.chat.ChatProgressEvent;
import com.ragchatbot.dto.chat.ChatRequest;
import com.ragchatbot.dto.chat.ChatResponse;
import com.ragchatbot.exception.GlobalExceptionHandler;
import com.ragchatbot.service.ChatService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class ChatControllerTest {

    @Mock
    private ChatService chatService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        ChatController controller = new ChatController(chatService, new ObjectMapper());
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void streamMessage_emitsProgressTokensDoneAndMetadata() throws Exception {
        doAnswer(inv -> {
            ChatService.ChatStreamListener listener = inv.getArgument(2);
            listener.onProgress(ChatProgressEvent.builder()
                    .stage(ChatProgressEvent.Stage.STARTING_RESEARCH)
                    .label("Starting web research")
                    .webResearchRunning(true)
                    .build());
            listener.onToken("Hello ");
            listener.onToken("world!");
            listener.onComplete(
                    42L,
                    true,
                    List.of(ChatResponse.WebSource.builder()
                            .title("Example")
                            .url("https://example.com")
                            .siteName("example.com")
                            .build())
            );
            return null;
        }).when(chatService).streamChatWithProgress(any(ChatRequest.class), eq("user@test.com"), any(), any());

        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                        .principal(new UsernamePasswordAuthenticationToken("user@test.com", "pw"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "message": "Latest updates",
                                  "useRag": true,
                                  "useWebSearch": true
                                }
                                """))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk());

        String body = result.getResponse().getContentAsString();
        assertTrue(body.contains("event: progress"));
        assertTrue(body.contains("\"Starting web research\""));
        assertTrue(body.contains("data: Hello "));
        assertTrue(body.contains("data: world!"));
        assertTrue(body.contains("data: [DONE]"));
        assertTrue(body.contains("\"conversationId\":42"));
        assertTrue(body.contains("\"webSearchUsed\":true"));
        assertTrue(body.contains("https://example.com"));
    }

    @Test
    void sendMessage_rejectsInvalidPayloadWithBadRequest() throws Exception {
        mockMvc.perform(post("/api/chat")
                        .principal(new UsernamePasswordAuthenticationToken("user@test.com", "pw"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "conversationId": -5,
                                  "message": "   "
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }
}
