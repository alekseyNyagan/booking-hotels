package com.aleksey.booking.hotels.client;

import com.aleksey.booking.hotels.api.response.PaymentResponse;
import com.aleksey.booking.hotels.config.RestClientConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.restclient.test.autoconfigure.RestClientTest;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.mapping.JpaMetamodelMappingContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@RestClientTest
@Import({RestClientConfig.class, PaymentClient.class})
public class PaymentClientTest {

    @Autowired
    private PaymentClient paymentClient;

    @Autowired
    private MockRestServiceServer mockServer;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    JpaMetamodelMappingContext jpaMetamodelMappingContext;

    @MockitoBean
    protected CacheManager cacheManager;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldSendPaymentRequestWithBearerTokenAndReturnResponse() {
        UUID userId = UUID.randomUUID();
        UUID transactionId = UUID.randomUUID();

        Jwt jwt = Jwt.withTokenValue("test-jwt-token")
                .header("alg", "none")
                .subject(userId.toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));

        String responseJson = """
                {
                    "transactionId": "%s",
                    "status": "SUCCESS"
                }
                """.formatted(transactionId);

        mockServer.expect(requestTo("http://payment-service/api/payment/process"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-jwt-token"))
                .andExpect(header("Idempotency-Key", "booking-42"))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.bookingId").value(42))
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(jsonPath("$.totalCost").value(500))
                .andRespond(withSuccess(responseJson, MediaType.APPLICATION_JSON));

        PaymentResponse response = paymentClient.processPayment(42L, userId, BigDecimal.valueOf(500));

        assertThat(response).isNotNull();
        assertThat(response.transactionId()).isEqualTo(transactionId);
        assertThat(response.status()).isEqualTo("SUCCESS");
        mockServer.verify();
    }

    @Test
    void shouldSendRefundRequestWithIdempotencyKeyAndJwt() {
        UUID userId = UUID.randomUUID();
        UUID transactionId = UUID.randomUUID();

        Jwt jwt = Jwt.withTokenValue("test-jwt-token")
                .header("alg", "none")
                .subject(userId.toString())
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));

        String responseJson = """
                {
                    "transactionId": "%s",
                    "status": "REFUNDED"
                }
                """.formatted(transactionId);

        mockServer.expect(requestTo("http://payment-service/api/payment/refund"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-jwt-token"))
                .andExpect(header("Idempotency-Key", "refund-42"))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.bookingId").value(42))
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(jsonPath("$.totalCost").value(1500))
                .andRespond(withSuccess(responseJson, MediaType.APPLICATION_JSON));

        PaymentResponse response = paymentClient.refundPayment(42L, userId, BigDecimal.valueOf(1500));

        assertThat(response).isNotNull();
        assertThat(response.transactionId()).isEqualTo(transactionId);
        assertThat(response.status()).isEqualTo("REFUNDED");
        mockServer.verify();
    }

    @Test
    void shouldThrowExceptionWhenRefundServiceReturnsServerError() {
        UUID userId = UUID.randomUUID();

        mockServer.expect(requestTo("http://payment-service/api/payment/refund"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withServerError());

        assertThatThrownBy(() -> paymentClient.refundPayment(42L, userId, BigDecimal.valueOf(1500)))
                .isInstanceOf(HttpServerErrorException.InternalServerError.class);

        mockServer.verify();
    }

    @Test
    void shouldReturnFallbackWhenRefundServiceFails() {
        UUID userId = UUID.randomUUID();

        PaymentResponse fallback = paymentClient.fallbackRefundPayment(
                42L,
                userId,
                BigDecimal.valueOf(1500),
                new RuntimeException("Service unavailable")
        );

        assertThat(fallback.transactionId()).isNull();
        assertThat(fallback.status()).isEqualTo("REFUND_FALLBACK");
    }
}
