package com.aleksey.booking.hotels.repository.projection;

import com.aleksey.booking.hotels.model.enums.BookingStatus;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

public record BookingProjection(Long id, LocalDate arrivalDate, LocalDate departureDate, UUID userId, BookingStatus status, LocalDateTime expiresAt) {
}
