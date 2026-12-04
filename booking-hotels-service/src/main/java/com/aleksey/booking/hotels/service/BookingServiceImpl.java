package com.aleksey.booking.hotels.service;

import com.aleksey.booking.hotels.api.request.UpsertBookingRequest;
import com.aleksey.booking.hotels.api.response.BookingPaginationResponse;
import com.aleksey.booking.hotels.api.response.BookingResponse;
import com.aleksey.booking.hotels.api.response.PaymentResponse;
import com.aleksey.booking.hotels.client.PaymentClient;
import com.aleksey.booking.hotels.exception.RoomsUnavailableException;
import com.aleksey.booking.hotels.kafka.model.StatisticModel;
import com.aleksey.booking.hotels.mapper.BookingMapper;
import com.aleksey.booking.hotels.model.*;
import com.aleksey.booking.hotels.model.enums.BookingStatus;
import com.aleksey.booking.hotels.model.enums.OutboxStatus;
import com.aleksey.booking.hotels.repository.BookingRepository;
import com.aleksey.booking.hotels.repository.OutboxEventRepository;
import com.aleksey.booking.hotels.repository.RoomRepository;
import com.aleksey.booking.hotels.repository.projection.BookingProjection;
import com.aleksey.booking.hotels.repository.projection.RoomProjection;
import com.aleksey.booking.hotels.utils.DateConverter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class BookingServiceImpl implements BookingService {

    private static final String STATISTIC_DATETIME_FORMAT = "yyyy-MM-dd HH:mm:ss";
    private static final DateTimeFormatter STATISTIC_DATETIME_FORMATTER = DateTimeFormatter.ofPattern(STATISTIC_DATETIME_FORMAT);
    private static final String KAFKA_PRODUCER_BINDING = "producer-out-0";

    private final BookingRepository bookingRepository;

    private final RoomRepository roomRepository;

    private final BookingMapper bookingMapper;

    private final PaymentClient paymentClient;

    private final TransactionTemplate transactionTemplate;

    private final ObjectMapper objectMapper;

    private final OutboxEventRepository outboxEventRepository;

    @Override
    public BookingResponse createBooking(UpsertBookingRequest upsertBookingRequest, Jwt jwt) {
        LocalDate arrivalDate = DateConverter.fromStringDateToLocalDate(upsertBookingRequest.arrivalDate());
        LocalDate departureDate = DateConverter.fromStringDateToLocalDate(upsertBookingRequest.departureDate());
        UUID userId = UUID.fromString(jwt.getSubject());

         BookingContext context = transactionTemplate.execute(_ -> {
            List<Room> rooms = roomRepository.findAllByIdIn(upsertBookingRequest.roomIds());
            validateRoomsAvailability(rooms, arrivalDate, departureDate);

            Booking booking = prepareBooking(userId, rooms, arrivalDate, departureDate);
            bookingRepository.save(booking);

             long nights = ChronoUnit.DAYS.between(arrivalDate, departureDate);
             BigDecimal totalCost = calculateTotalCost(rooms, nights);

            return new BookingContext(booking.getId(), bookingMapper.toDto(booking), totalCost);
        });

        PaymentResponse payment = paymentClient.processPayment(context.bookingId(), userId, context.totalCost());

        if ("PENDING_PAYMENT_FALLBACK".equals(payment.status())) {
            log.warn("⚠️ Бронирование {} сохранено, но платеж завис. Оставляем в статусе PENDING_PAYMENT. Включится планировщик.", context.bookingId());
        } else if ("SUCCESS".equals(payment.status())) {
            transactionTemplate.executeWithoutResult(_ -> {
                bookingRepository.findById(context.bookingId()).ifPresent(b -> {
                    b.setStatus(BookingStatus.CONFIRMED);
                    bookingRepository.save(b);
                    StatisticModel statisticPayload = buildStatisticModel(b, userId, context.totalCost());
                    saveOutboxEvent(b.getId(), statisticPayload);
                });
            });
            log.info("✅ Бронирование {} успешно переведено в статус CONFIRMED!", context.bookingId());
        }

        return context.response();
    }

    @Override
    @Transactional(readOnly = true)
    public BookingPaginationResponse getBookingPage(Integer pageSize, Integer pageNumber) {
        Page<BookingProjection> bookings = bookingRepository.findBookings(PageRequest.of(pageNumber, pageSize));

        List<Long> bookingIds = bookings.stream().map(BookingProjection::id).toList();

        List<RoomProjection> rooms = roomRepository.findRoomsByBookingIds(bookingIds);

        Map<Long, List<RoomProjection>> roomsByBookingId = rooms.stream().collect(Collectors.groupingBy(RoomProjection::bookingId));

        return new BookingPaginationResponse(bookings.getTotalElements(), bookings.map(booking -> bookingMapper.toResponse(
                booking,
                roomsByBookingId.getOrDefault(booking.id(), List.of())
                )).toList());
    }

    private Booking prepareBooking(UUID userId, List<Room> rooms, LocalDate arrivalDate, LocalDate departureDate) {
        Set<UnavailableDate> unavailableDates = arrivalDate.datesUntil(departureDate).map(localDate -> {
            UnavailableDate unavailableDate = new UnavailableDate();
            unavailableDate.setDate(localDate);
            return unavailableDate;
        }).collect(Collectors.toSet());
        rooms.forEach(room -> room.addUnavailableDates(unavailableDates));
        Booking booking = new Booking();
        booking.setArrivalDate(arrivalDate);
        booking.setDepartureDate(departureDate);
        booking.setUserId(userId);

        rooms.forEach(booking::addRoom);

        return booking;
    }

    private void validateRoomsAvailability(List<Room> rooms, LocalDate arrivalDate, LocalDate departureDate) {
        List<LocalDate> requestedDates = arrivalDate.datesUntil(departureDate).toList();
        boolean hasConflict = rooms.stream()
                .flatMap(room -> room.getUnavailableDates().stream().map(UnavailableDate::getDate))
                .anyMatch(requestedDates::contains);
        if (hasConflict) {
            throw new RoomsUnavailableException("На данную дату, данные комнаты уже забронированы!");
        }
    }

    private StatisticModel buildStatisticModel(Booking booking, UUID userId, BigDecimal totalCost) {
        List<Room> rooms = booking.getRooms();
        Hotel hotel = rooms.getFirst().getHotel();
        LocalDate arrivalDate = booking.getArrivalDate();
        LocalDate departureDate = booking.getDepartureDate();
        long nights = ChronoUnit.DAYS.between(arrivalDate, departureDate);

        return new StatisticModel(
                UUID.randomUUID(),
                userId,
                booking.getId(),
                hotel.getId(),
                hotel.getCity(),
                rooms.stream().map(Room::getId).toList(),
                rooms.size(),
                arrivalDate,
                departureDate,
                (int) nights,
                totalCost,
                LocalDateTime.now().format(STATISTIC_DATETIME_FORMATTER));
    }

    private BigDecimal calculateTotalCost(List<Room> rooms, long nights) {
        return rooms.stream()
                .map(Room::getCost)
                .map(BigDecimal::valueOf)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .multiply(BigDecimal.valueOf(nights));
    }

    private void saveOutboxEvent(Long bookingId, Object payload) {
        OutboxEvent event = OutboxEvent.builder()
                .id(UUID.randomUUID())
                .aggregateType("BOOKING")
                .aggregateId(String.valueOf(bookingId))
                .bindingName(KAFKA_PRODUCER_BINDING)
                .payload(objectMapper.writeValueAsString(payload))
                .status(OutboxStatus.NEW)
                .build();
        outboxEventRepository.save(event);
    }

    private record BookingContext(Long bookingId, BookingResponse response, BigDecimal totalCost) {}
}