package com.aleksey.booking.hotels.controller;

import com.aleksey.booking.hotels.api.request.PaymentRequest;
import com.aleksey.booking.hotels.api.request.response.PaymentResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/api/payment")
@RequiredArgsConstructor
public class PaymentController {

    private static final String KEY_PREFIX = "payment:idempotency:";
    private static final String IN_PROGRESS = "IN_PROGRESS";
    private static final Duration LOCK_TTL = Duration.ofSeconds(60);
    private static final Duration RESULT_TTL = Duration.ofHours(24);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @PostMapping("/process")
    public ResponseEntity<PaymentResponse> processPayment(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody PaymentRequest request) throws InterruptedException, JsonProcessingException {
        return executeIdempotentOperation(idempotencyKey, "SUCCESS");
    }

    @PostMapping("/refund")
    public ResponseEntity<PaymentResponse> refundPayment(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody PaymentRequest request) throws InterruptedException, JsonProcessingException {
        return executeIdempotentOperation(idempotencyKey, "REFUNDED");
    }

    private ResponseEntity<PaymentResponse> executeIdempotentOperation(
            String idempotencyKey,
            String targetStatus) throws InterruptedException, JsonProcessingException {

        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return ResponseEntity.badRequest().build();
        }

        String redisKey = KEY_PREFIX + idempotencyKey;
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(redisKey, IN_PROGRESS, LOCK_TTL);

        if (Boolean.FALSE.equals(acquired)) {
            String existingValue = redisTemplate.opsForValue().get(redisKey);

            if (IN_PROGRESS.equals(existingValue)) {
                log.warn("⏳ Concurrent operation for Idempotency-Key={} is still in progress", idempotencyKey);
                return ResponseEntity.status(HttpStatus.CONFLICT).build();
            }

            if (existingValue != null) {
                log.info("♻️ Duplicate request detected for Idempotency-Key={}. Returning cached response from Redis.", idempotencyKey);
                PaymentResponse cachedResponse = objectMapper.readValue(existingValue, PaymentResponse.class);
                return ResponseEntity.ok(cachedResponse);
            }
        }

        try {
            double chance = Math.random();

            if (chance < 0.25) {
                Thread.sleep(4000);
                redisTemplate.delete(redisKey);
                return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).build();
            } else if (chance < 0.50) {
                redisTemplate.delete(redisKey);
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
            }

            PaymentResponse response = new PaymentResponse(UUID.randomUUID(), targetStatus);
            redisTemplate.opsForValue().set(redisKey, objectMapper.writeValueAsString(response), RESULT_TTL);

            log.info("✅ Operation [{}] completed for Idempotency-Key={}, transactionId={}",
                    targetStatus, idempotencyKey, response.transactionId());

            return ResponseEntity.ok(response);
        } catch (Exception e) {
            redisTemplate.delete(redisKey);
            throw e;
        }
    }
}
