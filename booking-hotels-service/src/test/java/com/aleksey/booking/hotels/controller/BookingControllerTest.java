package com.aleksey.booking.hotels.controller;

import com.aleksey.booking.hotels.api.request.UpsertBookingRequest;
import com.aleksey.booking.hotels.api.response.BookingPaginationResponse;
import com.aleksey.booking.hotels.api.response.BookingResponse;
import com.aleksey.booking.hotels.exception.BookingPaymentException;
import com.aleksey.booking.hotels.model.enums.BookingStatus;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BookingControllerTest extends BaseWebMvcTest {

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the user provides valid booking details including arrival date, departure date, and room IDs<br>
     * When the user submits the booking request<br>
     * Then the system should create a new booking<br>
     * And the response should indicate that the booking was created successfully<br>
     * And the response should include the booking details such as booking ID and dates
     */
    @Test
    void successfullyCreateNewBookingWithValidData() throws Exception {
        LocalDate arrival = LocalDate.now().plusDays(10);
        LocalDate departure = LocalDate.now().plusDays(15);
        UpsertBookingRequest request = new UpsertBookingRequest(arrival, departure, List.of(1L, 2L));
        LocalDateTime expiresAt = LocalDateTime.now().plusMinutes(15);
        BookingResponse response = new BookingResponse(
                1L,
                LocalDate.parse("2023-10-01"),
                LocalDate.parse("2023-10-10"),
                List.of(),
                UUID.randomUUID(),
                BookingStatus.PENDING_PAYMENT,
                expiresAt);

        when(bookingService.createBooking(any(), any())).thenReturn(response);

        mockMvc.perform(post("/api/booking")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(1L))
                .andExpect(jsonPath("$.arrivalDate").value("2023-10-01"))
                .andExpect(jsonPath("$.departureDate").value("2023-10-10"))
                .andExpect(jsonPath("$.status").value("PENDING_PAYMENT"))
                .andExpect(jsonPath("$.expiresAt").isNotEmpty());
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the user provides booking details with a missing arrival date<br>
     * When the user submits the booking request<br>
     * Then the system should reject the booking request<br>
     * And the response should indicate a "Bad request" error<br>
     * And the response should specify that the arrival date is required
     */
    @Test
    void attemptToCreateBookingWithMissingArrivalDate() throws Exception {
        UpsertBookingRequest request = new UpsertBookingRequest(null, LocalDate.now().plusDays(10), List.of(1L, 2L));

        mockMvc.perform(post("/api/booking")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorMessage").value("Дата прибытия должна быть указана!"));
    }

    /**
     * Given an unauthenticated user (no JWT token provided)<br>
     * When the user attempts to create a new booking<br>
     * Then the system should reject the request<br>
     * And the response status should be 401 Unauthorized
     */
    @Test
    void attemptToCreateBookingWithoutAuthenticationShouldReturn401() throws Exception {
        UpsertBookingRequest request = new UpsertBookingRequest(
                LocalDate.now().plusDays(10),
                LocalDate.now().plusDays(15),
                List.of(1L, 2L));

        mockMvc.perform(post("/api/booking")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized());
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the user has a valid pending booking within the 15-minute reservation window<br>
     * When the user submits a payment request for the booking<br>
     * Then the system should process the payment and confirm the booking<br>
     * And the response status should be 200 OK with CONFIRMED status
     */
    @Test
    void successfullyPayForPendingBooking() throws Exception {
        BookingResponse response = new BookingResponse(
                1L,
                LocalDate.parse("2023-10-01"),
                LocalDate.parse("2023-10-10"),
                List.of(),
                UUID.randomUUID(),
                BookingStatus.CONFIRMED,
                null
        );

        when(bookingService.payForBooking(eq(1L), any())).thenReturn(response);

        mockMvc.perform(post("/api/booking/1/pay")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1L))
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.expiresAt").doesNotExist());
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the booking reservation window has expired or the booking is already paid<br>
     * When the user submits a payment request for the booking<br>
     * Then the system should reject the payment<br>
     * And the response status should be 400 Bad Request with an error message
     */
    @Test
    void attemptToPayForExpiredOrInvalidBookingShouldReturn400() throws Exception {
        when(bookingService.payForBooking(eq(1L), any()))
                .thenThrow(new BookingPaymentException("Время на оплату бронирования (15 минут) истекло"));

        mockMvc.perform(post("/api/booking/1/pay")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorMessage").value("Время на оплату бронирования (15 минут) истекло"));
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the booking belongs to another user<br>
     * When the user attempts to pay for that booking<br>
     * Then the system should reject the request<br>
     * And the response status should be 403 Forbidden
     */
    @Test
    void attemptToPayForAnotherUsersBookingShouldReturn403() throws Exception {
        when(bookingService.payForBooking(eq(1L), any()))
                .thenThrow(new AccessDeniedException("Вы не можете оплатить чужое бронирование"));

        mockMvc.perform(post("/api/booking/1/pay")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorMessage").value("Вы не можете оплатить чужое бронирование"));
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the requested booking ID does not exist<br>
     * When the user attempts to pay for the booking<br>
     * Then the system should return 404 Not Found
     */
    @Test
    void attemptToPayForNonExistentBookingShouldReturn404() throws Exception {
        when(bookingService.payForBooking(eq(999L), any()))
                .thenThrow(new EntityNotFoundException("Бронирование с ID 999 не найдено"));

        mockMvc.perform(post("/api/booking/999/pay")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorMessage").value("Бронирование с ID 999 не найдено"));
    }

    /**
     * Given an unauthenticated user (no JWT token provided)<br>
     * When the user attempts to pay for a booking<br>
     * Then the system should return 401 Unauthorized
     */
    @Test
    void attemptToPayForBookingWithoutAuthenticationShouldReturn401() throws Exception {
        mockMvc.perform(post("/api/booking/1/pay"))
                .andExpect(status().isUnauthorized());
    }


    /**
     * Given a user with the role of "ADMIN" is authenticated<br>
     * And the user requests a page of bookings with a specified page size and page number<br>
     * When the user submits the request for the booking page<br>
     * Then the system should return a list of bookings<br>
     * And the response should include the total number of bookings and the requested page of bookings
     */
    @Test
    void retrievePageOfBookingsAsAdmin() throws Exception {
        BookingResponse bookingResponse = new BookingResponse(
                1L,
                LocalDate.now(),
                LocalDate.now().plusDays(1),
                List.of(),
                UUID.randomUUID(),
                BookingStatus.CONFIRMED,
                null);

        BookingPaginationResponse response = new BookingPaginationResponse(1L, List.of(bookingResponse));

        when(bookingService.getBookingPage(10, 1)).thenReturn(response);

        mockMvc.perform(get("/api/booking/bookingPage?pageSize=10&pageNumber=1")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bookingsCount").value(1L));
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the user requests a page of bookings with a specified page size and page number<br>
     * When the user submits the request for the booking page<br>
     * Then the system should reject the request<br>
     * And the response should indicate that the user does not have the necessary permissions
     */
    @Test
    void attemptToRetrieveBookingsWithoutAdminPrivileges() throws Exception {
        mockMvc.perform(get("/api/booking/bookingPage?pageSize=10&pageNumber=1")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isForbidden());
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the user owns an active booking eligible for cancellation<br>
     * When the user submits a cancellation request for the booking<br>
     * Then the system should cancel the booking and return 200 OK with CANCELLED status
     */
    @Test
    void successfullyCancelBooking() throws Exception {
        BookingResponse response = new BookingResponse(
                1L,
                LocalDate.now().plusDays(5),
                LocalDate.now().plusDays(8),
                List.of(),
                UUID.randomUUID(),
                BookingStatus.CANCELLED,
                null
        );

        when(bookingService.cancelBooking(eq(1L), any())).thenReturn(response);

        mockMvc.perform(post("/api/booking/1/cancel")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1L))
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the booking cannot be cancelled (already cancelled, past arrival date, or refund service failed)<br>
     * When the user submits a cancellation request<br>
     * Then the system should reject the request with 400 Bad Request
     */
    @Test
    void attemptToCancelInvalidOrUnrefundableBookingShouldReturn400() throws Exception {
        when(bookingService.cancelBooking(eq(1L), any()))
                .thenThrow(new BookingPaymentException("Отмена невозможна в день заезда или после него"));

        mockMvc.perform(post("/api/booking/1/cancel")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorMessage").value("Отмена невозможна в день заезда или после него"));
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the booking belongs to another user<br>
     * When the user attempts to cancel that booking<br>
     * Then the system should return 403 Forbidden
     */
    @Test
    void attemptToCancelAnotherUsersBookingShouldReturn403() throws Exception {
        when(bookingService.cancelBooking(eq(1L), any()))
                .thenThrow(new AccessDeniedException("Вы не можете отменить чужое бронирование"));

        mockMvc.perform(post("/api/booking/1/cancel")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorMessage").value("Вы не можете отменить чужое бронирование"));
    }

    /**
     * Given a user with the role of "USER" is authenticated<br>
     * And the requested booking ID does not exist<br>
     * When the user attempts to cancel the booking<br>
     * Then the system should return 404 Not Found
     */
    @Test
    void attemptToCancelNonExistentBookingShouldReturn404() throws Exception {
        when(bookingService.cancelBooking(eq(999L), any()))
                .thenThrow(new EntityNotFoundException("Бронирование с ID 999 не найдено"));

        mockMvc.perform(post("/api/booking/999/cancel")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorMessage").value("Бронирование с ID 999 не найдено"));
    }

    /**
     * Given an unauthenticated user (no JWT token provided)<br>
     * When the user attempts to cancel a booking<br>
     * Then the system should return 401 Unauthorized
     */
    @Test
    void attemptToCancelBookingWithoutAuthenticationShouldReturn401() throws Exception {
        mockMvc.perform(post("/api/booking/1/cancel"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void attemptToCreateBookingWithArrivalDateInPastShouldReturn400() throws Exception {
        UpsertBookingRequest request = new UpsertBookingRequest(
                LocalDate.now().minusDays(1),
                LocalDate.now().plusDays(5),
                List.of(1L, 2L)
        );

        mockMvc.perform(post("/api/booking")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorMessage").value("Дата прибытия не может быть в прошлом!"));
    }

    @Test
    void attemptToCreateBookingWhenDepartureIsNotAfterArrivalShouldReturn400() throws Exception {
        LocalDate sameDate = LocalDate.now().plusDays(5);
        UpsertBookingRequest request = new UpsertBookingRequest(sameDate, sameDate, List.of(1L, 2L));

        mockMvc.perform(post("/api/booking")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorMessage").value("Дата отбытия должна быть позже даты прибытия!"));
    }
}