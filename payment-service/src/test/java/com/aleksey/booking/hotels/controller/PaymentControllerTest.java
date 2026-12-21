package com.aleksey.booking.hotels.controller;

import com.aleksey.booking.hotels.api.request.PaymentRequest;
import com.aleksey.booking.hotels.api.request.response.PaymentResponse;
import com.aleksey.booking.hotels.config.SecurityConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import(SecurityConfig.class)
@WebMvcTest(PaymentController.class)
public class PaymentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private StringRedisTemplate redisTemplate;

    @MockitoBean
    private ValueOperations<String, String> valueOperations;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @BeforeEach
    void setUp() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void shouldReturnBadRequestWhenIdempotencyKeyIsMissing() throws Exception {
        PaymentRequest request = new PaymentRequest(1L, UUID.randomUUID(), BigDecimal.valueOf(500));

        mockMvc.perform(post("/api/payment/process")
                        .with(jwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(valueOperations);
    }

    @Test
    void shouldReturnConflictWhenRequestIsAlreadyInProgress() throws Exception {
        PaymentRequest request = new PaymentRequest(1L, UUID.randomUUID(), BigDecimal.valueOf(500));
        String redisKey = "payment:idempotency:booking-1";

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class)))
                .thenReturn(false);
        when(valueOperations.get(redisKey)).thenReturn("IN_PROGRESS");

        mockMvc.perform(post("/api/payment/process")
                        .with(jwt())
                        .header("Idempotency-Key", "booking-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isConflict());
    }

    @Test
    void shouldReturnCachedResponseWhenIdempotencyKeyAlreadyProcessed() throws Exception {
        PaymentRequest request = new PaymentRequest(1L, UUID.randomUUID(), BigDecimal.valueOf(500));
        String redisKey = "payment:idempotency:booking-1";
        UUID existingTransactionId = UUID.randomUUID();
        String cachedJson = objectMapper.writeValueAsString(new PaymentResponse(existingTransactionId, "SUCCESS"));

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class)))
                .thenReturn(false);
        when(valueOperations.get(redisKey)).thenReturn(cachedJson);

        mockMvc.perform(post("/api/payment/process")
                        .with(jwt())
                        .header("Idempotency-Key", "booking-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactionId").value(existingTransactionId.toString()))
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        verify(valueOperations, never()).set(eq(redisKey), anyString(), any(Duration.class));
    }

    @Test
    void refund_ShouldReturnBadRequestWhenIdempotencyKeyIsMissing() throws Exception {
        PaymentRequest request = new PaymentRequest(1L, UUID.randomUUID(), BigDecimal.valueOf(500));

        mockMvc.perform(post("/api/payment/refund")
                        .with(jwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(valueOperations);
    }

    @Test
    void refund_ShouldReturnConflictWhenRequestIsAlreadyInProgress() throws Exception {
        PaymentRequest request = new PaymentRequest(1L, UUID.randomUUID(), BigDecimal.valueOf(500));
        String redisKey = "payment:idempotency:refund-1";

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class)))
                .thenReturn(false);
        when(valueOperations.get(redisKey)).thenReturn("IN_PROGRESS");

        mockMvc.perform(post("/api/payment/refund")
                        .with(jwt())
                        .header("Idempotency-Key", "refund-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isConflict());
    }

    @Test
    void refund_ShouldReturnCachedResponseWhenIdempotencyKeyAlreadyProcessed() throws Exception {
        PaymentRequest request = new PaymentRequest(1L, UUID.randomUUID(), BigDecimal.valueOf(500));
        String redisKey = "payment:idempotency:refund-1";
        UUID existingTransactionId = UUID.randomUUID();
        String cachedJson = objectMapper.writeValueAsString(new PaymentResponse(existingTransactionId, "REFUNDED"));

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class)))
                .thenReturn(false);
        when(valueOperations.get(redisKey)).thenReturn(cachedJson);

        mockMvc.perform(post("/api/payment/refund")
                        .with(jwt())
                        .header("Idempotency-Key", "refund-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactionId").value(existingTransactionId.toString()))
                .andExpect(jsonPath("$.status").value("REFUNDED"));

        verify(valueOperations, never()).set(eq(redisKey), anyString(), any(Duration.class));
    }
}
