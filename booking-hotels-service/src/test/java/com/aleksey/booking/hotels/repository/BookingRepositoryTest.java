package com.aleksey.booking.hotels.repository;

import com.aleksey.booking.hotels.model.Booking;
import com.aleksey.booking.hotels.model.enums.BookingStatus;
import com.aleksey.booking.hotels.repository.projection.BookingProjection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BookingRepositoryTest extends BaseRepositoryTest {

    @Autowired
    private BookingRepository bookingRepository;

    @BeforeEach
    void setUp() {
        bookingRepository.deleteAll();
    }

    @Test
    void shouldFindOnlyExpiredPendingBookings() {
        LocalDateTime now = LocalDateTime.now();

        Booking expiredBooking = saveBookingWithExpiresAt(BookingStatus.PENDING_PAYMENT, now.minusMinutes(1));
        saveBookingWithExpiresAt(BookingStatus.PENDING_PAYMENT, now.plusMinutes(10));
        saveBookingWithExpiresAt(BookingStatus.CONFIRMED, now.minusMinutes(5));
        saveBookingWithExpiresAt(BookingStatus.CONFIRMED, null);

        List<Booking> result = bookingRepository.findAllByStatusAndExpiresAtBefore(BookingStatus.PENDING_PAYMENT, now);

        assertThat(result).hasSize(1);
        assertThat(result.getFirst().getId()).isEqualTo(expiredBooking.getId());
    }

    @Test
    void shouldCorrectlyLoadBookingDTOProjectionsWithoutFullEntityFootprint() {
        Booking booking = new Booking();
        booking.setArrivalDate(java.time.LocalDate.of(2026, 10, 20));
        booking.setDepartureDate(java.time.LocalDate.of(2026, 10, 25));
        bookingRepository.save(booking);

        Page<BookingProjection> projectionPage = bookingRepository.findBookings(PageRequest.of(0, 10));

        assertThat(projectionPage.getContent()).hasSize(1);
        BookingProjection targetProjection = projectionPage.getContent().getFirst();
        assertThat(targetProjection.id()).isEqualTo(booking.getId());
        assertThat(targetProjection.arrivalDate()).isEqualTo(booking.getArrivalDate());
    }

    private Booking saveBookingWithExpiresAt(BookingStatus status, LocalDateTime expiresAt) {
        Booking booking = new Booking();
        booking.setStatus(status);
        booking.setExpiresAt(expiresAt);
        return bookingRepository.saveAndFlush(booking);
    }
}
