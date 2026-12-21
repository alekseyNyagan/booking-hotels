package com.aleksey.booking.hotels.controller;

import com.aleksey.booking.hotels.api.request.UpsertBookingRequest;
import com.aleksey.booking.hotels.api.response.BookingPaginationResponse;
import com.aleksey.booking.hotels.api.response.BookingResponse;
import com.aleksey.booking.hotels.service.BookingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/booking")
@RequiredArgsConstructor
@Tag(name = "Booking API", description = "API for booking")
public class BookingController {

    private final BookingService bookingService;

    @PostMapping
    @PreAuthorize("hasAnyAuthority('ROLE_ADMIN', 'ROLE_USER')")
    public ResponseEntity<BookingResponse> createBooking(
            @Parameter(description = "Data for creating new booking", required = true) @RequestBody @Valid UpsertBookingRequest upsertBookingRequest,
            @Parameter(description = "JWT token", required = true, hidden = true) @AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.status(HttpStatus.CREATED).body(bookingService.createBooking(upsertBookingRequest, jwt));
    }

    @GetMapping("bookingPage")
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    @Operation(summary = "Get page of bookings", description = "Return page of bookings by provided filter")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Bookings returned successfully", content = @Content(
                    schema = @Schema(implementation = BookingPaginationResponse.class)
            ))
    })
    public ResponseEntity<BookingPaginationResponse> bookingPage(
            @Parameter(description = "Page size", required = true, example = "10") @RequestParam Integer pageSize,
            @Parameter(description = "Page number", required = true, example = "1") @RequestParam Integer pageNumber) {
        return ResponseEntity.ok(bookingService.getBookingPage(pageSize, pageNumber));
    }

    @PostMapping("/{bookingId}/pay")
    @PreAuthorize("hasAnyAuthority('ROLE_ADMIN', 'ROLE_USER')")
    @Operation(summary = "Pay for an existing booking", description = "Processes payment for a pending booking within the 15-minute reservation window")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Booking paid and confirmed", content = @Content(
                    schema = @Schema(implementation = BookingResponse.class)
            )),
            @ApiResponse(responseCode = "400", description = "Booking expired or already paid"),
            @ApiResponse(responseCode = "403", description = "User is not the owner of the booking"),
            @ApiResponse(responseCode = "404", description = "Booking not found")
    })
    public ResponseEntity<BookingResponse> payForBooking(
            @Parameter(description = "ID of the booking to pay for", required = true) @PathVariable Long bookingId,
            @Parameter(description = "JWT token", required = true, hidden = true) @AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok(bookingService.payForBooking(bookingId, jwt));
    }

    @PostMapping("/{bookingId}/cancel")
    @PreAuthorize("hasAnyAuthority('ROLE_ADMIN', 'ROLE_USER')")
    @Operation(summary = "Cancel a booking", description = "Cancels a pending or confirmed booking, releases rooms, and triggers a refund if already paid")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Booking cancelled successfully", content = @Content(
                    schema = @Schema(implementation = BookingResponse.class)
            )),
            @ApiResponse(responseCode = "400", description = "Booking already cancelled, past arrival date, or refund failed"),
            @ApiResponse(responseCode = "403", description = "User is not the owner of the booking"),
            @ApiResponse(responseCode = "404", description = "Booking not found")
    })
    public ResponseEntity<BookingResponse> cancelBooking(
            @Parameter(description = "ID of the booking to cancel", required = true) @PathVariable Long bookingId,
            @Parameter(description = "JWT token", required = true, hidden = true) @AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok(bookingService.cancelBooking(bookingId, jwt));
    }
}