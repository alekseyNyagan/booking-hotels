package com.aleksey.booking.hotels.client;

import com.aleksey.booking.hotels.api.request.PaymentRequest;
import com.aleksey.booking.hotels.api.response.PaymentResponse;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.util.UUID;

@Slf4j
@Component
public class PaymentClient {

    private final RestClient restClient;

    public PaymentClient(RestClient.Builder loadBalancedRestClientBuilder) {
        this.restClient = loadBalancedRestClientBuilder
                .baseUrl("http://payment-service")
                .build();
    }

    @CircuitBreaker(name = "paymentService", fallbackMethod = "fallbackProcessPayment")
    @Retry(name = "paymentService")
    public PaymentResponse processPayment(Long bookingId, UUID userId, BigDecimal totalCost) {
        String idempotencyKey = "booking-" + bookingId;
        log.info("Sending payment request for bookingId={} with Idempotency-Key={}", bookingId, idempotencyKey);

        return restClient.post()
                .uri("/api/payment/process")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", idempotencyKey)
                .body(new PaymentRequest(bookingId, userId, totalCost))
                .retrieve()
                .body(PaymentResponse.class);
    }

    public PaymentResponse fallbackProcessPayment(Long bookingId, UUID userId, BigDecimal totalCost, Throwable throwable) {
        log.error("💥 Fallback activated for bookingId={}. Reason: {}", bookingId, throwable.getMessage());
        return new PaymentResponse(null, "PENDING_PAYMENT_FALLBACK");
    }

    @CircuitBreaker(name = "paymentService", fallbackMethod = "fallbackRefundPayment")
    @Retry(name = "paymentService")
    public PaymentResponse refundPayment(Long bookingId, UUID userId, BigDecimal amount) {
        String idempotencyKey = "refund-" + bookingId;
        log.info("Sending refund request for bookingId={} with Idempotency-Key={}", bookingId, idempotencyKey);

        return restClient.post()
                .uri("/api/payment/refund")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", idempotencyKey)
                .body(new PaymentRequest(bookingId, userId, amount))
                .retrieve()
                .body(PaymentResponse.class);
    }

    public PaymentResponse fallbackRefundPayment(Long bookingId, UUID userId, BigDecimal amount, Throwable throwable) {
        log.error("💥 Refund fallback activated for bookingId={}. Reason: {}", bookingId, throwable.getMessage());
        return new PaymentResponse(null, "REFUND_FALLBACK");
    }
}
