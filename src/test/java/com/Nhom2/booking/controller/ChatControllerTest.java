package com.Nhom2.booking.controller;

import com.Nhom2.booking.entity.AppConfig;
import com.Nhom2.booking.entity.Hotel;
import com.Nhom2.booking.entity.Room;
import com.Nhom2.booking.exception.TooManyRequestsException;
import com.Nhom2.booking.i18n.Messages;
import com.Nhom2.booking.repository.AppConfigRepository;
import com.Nhom2.booking.repository.HotelRepository;
import com.Nhom2.booking.security.RateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.client.RestTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatControllerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T08:00:00Z"), ZoneOffset.UTC);

    private final AppConfigRepository configRepository = mock(AppConfigRepository.class);
    private final HotelRepository hotelRepository = mock(HotelRepository.class);
    private final RestTemplate restTemplate = mock(RestTemplate.class);
    private final Messages messages = mock(Messages.class);
    private ChatController controller;

    @BeforeEach
    void setUp() {
        AppConfig apiKey = new AppConfig();
        apiKey.setConfigKey("OPENAI_API_KEY");
        apiKey.setConfigValue("test-key");
        when(configRepository.findById("OPENAI_API_KEY")).thenReturn(Optional.of(apiKey));
        when(messages.get(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(hotelRepository.findAllWithRooms()).thenReturn(List.of());
        when(restTemplate.postForEntity(anyString(), any(), eq(Map.class))).thenReturn(ResponseEntity.ok(
                Map.of("choices", List.of(Map.of("message", Map.of("content", "Xin chào!"))))));

        controller = new ChatController(
                configRepository, hotelRepository, restTemplate, messages, new RateLimiter(CLOCK));
    }

    @Test
    void stopsCallingOpenAiOnceAUserReachesTheLimit() {
        for (int i = 0; i < ChatController.MAX_CHAT_REQUESTS; i++) {
            assertThat(controller.chatWithAI(question(), user("alice")).getStatusCode().value()).isEqualTo(200);
        }

        assertThatThrownBy(() -> controller.chatWithAI(question(), user("alice")))
                .isInstanceOfSatisfying(TooManyRequestsException.class,
                        e -> assertThat(e.getCode()).isEqualTo("error.ai.tooManyRequests"));
        verify(restTemplate, times(ChatController.MAX_CHAT_REQUESTS)).postForEntity(anyString(), any(), eq(Map.class));
    }

    @Test
    void eachUserHasTheirOwnLimit() {
        for (int i = 0; i < ChatController.MAX_CHAT_REQUESTS; i++) {
            controller.chatWithAI(question(), user("alice"));
        }

        assertThat(controller.chatWithAI(question(), user("bob")).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void rejectedMessagesDoNotUseUpTheLimit() {
        ChatController.ChatRequest empty = new ChatController.ChatRequest();
        for (int i = 0; i < ChatController.MAX_CHAT_REQUESTS; i++) {
            assertThat(controller.chatWithAI(empty, user("alice")).getStatusCode().value()).isEqualTo(400);
        }

        assertThat(controller.chatWithAI(question(), user("alice")).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void systemPromptDescribesTheHotelsStoredInTheDatabase() {
        Hotel hotel = new Hotel();
        hotel.setName("Riverside Test Hotel");
        hotel.setCity("Đà Nẵng");
        Room room = new Room();
        room.setName("Deluxe");
        room.setPricePerNight(950_000.0);
        room.setHotel(hotel);
        hotel.setRooms(Set.of(room));
        when(hotelRepository.findAllWithRooms()).thenReturn(List.of(hotel));

        controller.chatWithAI(question(), user("alice"));

        assertThat(sentSystemPrompt())
                .contains("Riverside Test Hotel", "Deluxe 950.000đ/đêm")
                // Hotel from the catalog that used to be hard-coded in the prompt.
                .doesNotContain("Old Quarter Hotel");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private String sentSystemPrompt() {
        ArgumentCaptor<HttpEntity> request = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).postForEntity(anyString(), request.capture(), eq(Map.class));
        Map<String, Object> body = (Map<String, Object>) request.getValue().getBody();
        List<Map<String, String>> sent = (List<Map<String, String>>) body.get("messages");
        assertThat(sent.get(0)).containsEntry("role", "system");
        return sent.get(0).get("content");
    }

    private static ChatController.ChatRequest question() {
        ChatController.ChatRequest request = new ChatController.ChatRequest();
        request.setMessages(List.of(Map.of("role", "user", "content", "Phòng nào rẻ nhất?")));
        return request;
    }

    private static Authentication user(String username) {
        return new UsernamePasswordAuthenticationToken(username, null, List.of());
    }
}
