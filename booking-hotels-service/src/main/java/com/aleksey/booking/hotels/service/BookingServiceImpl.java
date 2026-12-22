package com.aleksey.booking.hotels.service;

import com.aleksey.booking.hotels.api.request.UpsertBookingRequest;
import com.aleksey.booking.hotels.api.response.BookingPaginationResponse;
import com.aleksey.booking.hotels.api.response.BookingResponse;
import com.aleksey.booking.hotels.api.response.PaymentResponse;
import com.aleksey.booking.hotels.client.PaymentClient;
import com.aleksey.booking.hotels.exception.BookingPaymentException;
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
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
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
    private static final int RESERVATION_MINUTES = 15;

    private final BookingRepository bookingRepository;

    private final RoomRepository roomRepository;

    private final BookingMapper bookingMapper;

    private final PaymentClient paymentClient;

    private final TransactionTemplate transactionTemplate;

    private final ObjectMapper objectMapper;

    private final OutboxEventRepository outboxEventRepository;

    @Override
    public BookingResponse createBooking(UpsertBookingRequest upsertBookingRequest, Jwt jwt) {
        LocalDate arrivalDate = upsertBookingRequest.arrivalDate();
        LocalDate departureDate = upsertBookingRequest.departureDate();

        if (arrivalDate.isBefore(LocalDate.now())) {
            throw new BookingPaymentException("Дата прибытия не может быть в прошлом!");
        }
        if (!departureDate.isAfter(arrivalDate)) {
            throw new BookingPaymentException("Дата отбытия должна быть позже даты прибытия!");
        }

        UUID userId = UUID.fromString(jwt.getSubject());

         return transactionTemplate.execute(_ -> {
            List<Room> rooms = roomRepository.findAllByIdIn(upsertBookingRequest.roomIds());
            validateRoomsAvailability(rooms, arrivalDate, departureDate);

            Booking booking = prepareBooking(userId, rooms, arrivalDate, departureDate);
            bookingRepository.save(booking);

             log.info("⏳ Бронирование {} создано в статусе PENDING_PAYMENT. Оплата доступна до {}", booking.getId(), booking.getExpiresAt());
             return bookingMapper.toDto(booking);
        });
    }

    @Override
    public BookingResponse payForBooking(Long bookingId, Jwt jwt) {
        UUID userId = UUID.fromString(jwt.getSubject());

        PaymentInitContext initContext = transactionTemplate.execute(_ -> {
            Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                    .orElseThrow(() -> new EntityNotFoundException("Бронирование с ID " + bookingId + " не найдено"));

            if (!booking.getUserId().equals(userId)) {
                throw new AccessDeniedException("Вы не можете оплатить чужое бронирование");
            }
            if (booking.getStatus() == BookingStatus.CONFIRMED) {
                throw new BookingPaymentException("Бронирование уже оплачено");
            }
            if (booking.getStatus() == BookingStatus.CANCELLED) {
                throw new BookingPaymentException("Бронирование было отменено");
            }
            if (booking.getExpiresAt() != null && booking.getExpiresAt().isBefore(LocalDateTime.now())) {
                throw new BookingPaymentException("Время на оплату бронирования (15 минут) истекло");
            }

            long nights = ChronoUnit.DAYS.between(booking.getArrivalDate(), booking.getDepartureDate());
            BigDecimal totalCost = calculateTotalCost(booking.getRooms(), nights);
            return new PaymentInitContext(totalCost, bookingMapper.toDto(booking));
        });

        PaymentResponse payment = paymentClient.processPayment(bookingId, userId, initContext.totalCost());

        if (!"SUCCESS".equals(payment.status())) {
            log.warn("⚠️ Бронирование {}: платежный шлюз временно недоступен ({}). Оставляем в статусе PENDING_PAYMENT.",
                    bookingId, payment.status());
            return initContext.fallbackResponse();
        }

        PaymentCommitResult commitResult = transactionTemplate.execute(_ -> {
            Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                    .orElseThrow(() -> new EntityNotFoundException("Бронирование с ID " + bookingId + " не найдено"));

            if (booking.getStatus() == BookingStatus.CANCELLED) {
                log.warn("🔄 Гонка состояний: бронирование {} было отменено во время обработки платежа! Запускаем компенсирующий возврат.", bookingId);
                return new PaymentCommitResult(true, null);
            }

            booking.setStatus(BookingStatus.CONFIRMED);
            booking.setExpiresAt(null);
            bookingRepository.save(booking);

            StatisticModel statisticPayload = buildStatisticModel(booking, userId, initContext.totalCost());
            saveOutboxEvent(booking.getId(), statisticPayload);
            log.info("✅ Бронирование {} успешно оплачено и переведено в статус CONFIRMED!", bookingId);
            return new PaymentCommitResult(false, bookingMapper.toDto(booking));
        });

        if (commitResult.needRefund()) {
            paymentClient.refundPayment(bookingId, userId, initContext.totalCost());
            throw new BookingPaymentException("Бронирование было отменено во время проведения оплаты. Средства возвращены.");
        }

        return commitResult.response();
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

    @Override
    public BookingResponse cancelBooking(Long bookingId, Jwt jwt) {
        UUID userId = UUID.fromString(jwt.getSubject());

        CancelContext context = transactionTemplate.execute(_ -> {
            Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                    .orElseThrow(() -> new EntityNotFoundException("Бронирование с ID " + bookingId + " не найдено"));

            if (!booking.getUserId().equals(userId)) {
                throw new AccessDeniedException("Вы не можете отменить чужое бронирование");
            }
            if (booking.getStatus() == BookingStatus.CANCELLED) {
                throw new BookingPaymentException("Бронирование уже отменено");
            }
            if (!LocalDate.now().isBefore(booking.getArrivalDate())) {
                throw new BookingPaymentException("Отмена невозможна в день заезда или после него");
            }

            if (booking.getStatus() == BookingStatus.PENDING_PAYMENT) {
                List<Long> roomIds = booking.getRooms().stream().map(Room::getId).toList();
                roomRepository.unlinkRoomDates(roomIds, booking.getArrivalDate(), booking.getDepartureDate());
                booking.setStatus(BookingStatus.CANCELLED);
                booking.setExpiresAt(null);
                bookingRepository.save(booking);

                log.info("🚫 Неоплаченное бронирование {} отменено пользователем, даты комнат освобождены.", bookingId);
                return new CancelContext(false, BigDecimal.ZERO, bookingMapper.toDto(booking));
            }

            long nights = ChronoUnit.DAYS.between(booking.getArrivalDate(), booking.getDepartureDate());
            BigDecimal totalCost = calculateTotalCost(booking.getRooms(), nights);
            return new CancelContext(true, totalCost, null);
        });

        if (!context.requiresRefund()) {
            return context.immediateResponse();
        }

        PaymentResponse refundResponse = paymentClient.refundPayment(bookingId, userId, context.totalCost());

        if (!"REFUNDED".equals(refundResponse.status())) {
            log.error("⚠️ Не удалось выполнить возврат средств для бронирования {}. Статус: {}", bookingId, refundResponse.status());
            throw new BookingPaymentException("Сервис возврата платежей временно недоступен. Попробуйте отменить бронирование позже.");
        }

        return transactionTemplate.execute(_ -> {
            Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                    .orElseThrow(() -> new EntityNotFoundException("Бронирование с ID " + bookingId + " не найдено"));

            List<Long> roomIds = booking.getRooms().stream().map(Room::getId).toList();
            roomRepository.unlinkRoomDates(roomIds, booking.getArrivalDate(), booking.getDepartureDate());

            booking.setStatus(BookingStatus.CANCELLED);
            bookingRepository.save(booking);

            StatisticModel cancelStatisticPayload = buildStatisticModel(booking, userId, BigDecimal.ZERO);
            saveOutboxEvent(booking.getId(), cancelStatisticPayload);

            log.info("💸 Бронирование {} отменено, средства возвращены, компенсирующее событие сохранено в Outbox.", bookingId);
            return bookingMapper.toDto(booking);
        });
    }

    private record CancelContext(boolean requiresRefund, BigDecimal totalCost, BookingResponse immediateResponse) {
    }

    private record PaymentCommitResult(boolean needRefund, BookingResponse response) {
    }

    private record PaymentInitContext(BigDecimal totalCost, BookingResponse fallbackResponse) {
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
        booking.setExpiresAt(LocalDateTime.now().plusMinutes(RESERVATION_MINUTES));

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
}