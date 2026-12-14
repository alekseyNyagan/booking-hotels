package com.aleksey.booking.hotels.api.response;

import com.aleksey.booking.hotels.model.enums.BookingStatus;
import com.aleksey.booking.hotels.repository.projection.RoomProjection;

import java.io.Serializable;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * DTO for {@link com.aleksey.booking.hotels.model.Booking}
 */
public record BookingResponse(Long id, LocalDate arrivalDate, LocalDate departureDate, List<RoomProjection> rooms,
                              UUID userId, BookingStatus status, LocalDateTime expiresAt) implements Serializable {
}