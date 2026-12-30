package com.aleksey.booking.hotels.service;

import com.aleksey.booking.hotels.api.request.UpsertBookingRequest;
import com.aleksey.booking.hotels.api.response.BookingPaginationResponse;
import com.aleksey.booking.hotels.api.response.BookingResponse;
import com.aleksey.booking.hotels.api.response.PaymentResponse;
import com.aleksey.booking.hotels.client.PaymentClient;
import com.aleksey.booking.hotels.exception.BookingPaymentException;
import com.aleksey.booking.hotels.exception.RoomsUnavailableException;
import com.aleksey.booking.hotels.mapper.BookingMapper;
import com.aleksey.booking.hotels.model.*;
import com.aleksey.booking.hotels.model.enums.BookingStatus;
import com.aleksey.booking.hotels.model.enums.OutboxStatus;
import com.aleksey.booking.hotels.repository.BookingRepository;
import com.aleksey.booking.hotels.repository.OutboxEventRepository;
import com.aleksey.booking.hotels.repository.RoomRepository;
import com.aleksey.booking.hotels.repository.projection.BookingProjection;
import com.aleksey.booking.hotels.repository.projection.RoomProjection;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BookingServiceImplTest {

    @Mock
    private BookingRepository bookingRepository;

    @Mock
    private RoomRepository roomRepository;

    @Mock
    private BookingMapper bookingMapper;

    @Mock
    private Tracer tracer;

    @Mock
    private PaymentClient paymentClient;

    @Mock
    private PlatformTransactionManager transactionManager;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private BookingServiceImpl bookingService;

    @BeforeEach
    void setUp() {
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });

        lenient().doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
    }


    /**
     * Given a user with a valid JWT token<br>
     * And a booking request with valid arrival and departure dates<br>
     * And a list of room IDs that are available for the requested dates<br>
     * When the user submits the booking request<br>
     * Then the system should create a new booking in PENDING_PAYMENT status with a 15-minute expiration timer<br>
     * And the rooms should be marked as unavailable for the requested dates without calling payment service yet
     */
    @Test
    void successfulBookingCreationWithValidRequest() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());

        LocalDate arrival = LocalDate.now().plusDays(10);
        LocalDate departure = LocalDate.now().plusDays(14);

        UpsertBookingRequest request = new UpsertBookingRequest(arrival, departure, List.of(1L, 2L));

        Hotel hotel = createHotel();
        Room room1 = createRoom(1L, "Room 1", "A cozy room", "101", 100, 2, hotel);
        Room room2 = createRoom(2L, "Room 2", "A spacious room", "102", 150, 3, hotel);

        when(roomRepository.findAllByIdIn(request.roomIds())).thenReturn(List.of(room1, room2));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> {
            Booking b = invocation.getArgument(0);
            if (b.getId() == null) {
                b.setId(1L);
            }
            return b;
        });

        LocalDateTime expectedExpiresAt = LocalDateTime.now().plusMinutes(15);
        BookingResponse bookingResponse = new BookingResponse(
                1L,
                arrival,
                departure,
                List.of(new RoomProjection(1L, "Room 1", "A cozy room", "101", 100, 2, 1L, 1L),
                        new RoomProjection(2L, "Room 2", "A spacious room", "102", 150, 3, 1L, 1L)),
                userId,
                BookingStatus.PENDING_PAYMENT,
                expectedExpiresAt
        );
        when(bookingMapper.toDto(any(Booking.class))).thenReturn(bookingResponse);

        BookingResponse result = bookingService.createBooking(request, jwt);

        assertNotNull(result);
        assertEquals(1L, result.id());
        assertEquals(BookingStatus.PENDING_PAYMENT, result.status());
        assertNotNull(result.expiresAt());

        ArgumentCaptor<Booking> bookingCaptor = ArgumentCaptor.forClass(Booking.class);
        verify(bookingRepository, times(1)).save(bookingCaptor.capture());

        Booking savedBooking = bookingCaptor.getValue();
        assertEquals(userId, savedBooking.getUserId());
        assertEquals(BookingStatus.PENDING_PAYMENT, savedBooking.getStatus());
        assertNotNull(savedBooking.getExpiresAt());
        assertTrue(savedBooking.getExpiresAt().isAfter(LocalDateTime.now().plusMinutes(14)));
        assertEquals(2, savedBooking.getRooms().size());
        assertTrue(savedBooking.getRooms().getFirst().getUnavailableDates().stream()
                .anyMatch(d -> d.getDate().equals(arrival)));

        verifyNoInteractions(paymentClient);
        verifyNoInteractions(outboxEventRepository);
    }

    /**
     * Given a user with a valid JWT token<br>
     * And an existing pending booking owned by the user within the 15-minute reservation window<br>
     * When the user initiates payment for the booking<br>
     * Then the system should process the payment, confirm the booking, clear expiresAt, and save an OutboxEvent
     */
    @Test
    void successfulPaymentForPendingBooking() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());

        Hotel hotel = createHotel();
        Room room1 = createRoom(1L, "Room 1", "A cozy room", "101", 100, 2, hotel);
        Room room2 = createRoom(2L, "Room 2", "A spacious room", "102", 150, 3, hotel);

        Booking pendingBooking = new Booking();
        pendingBooking.setId(1L);
        pendingBooking.setUserId(userId);
        pendingBooking.setArrivalDate(LocalDate.parse("2023-10-01"));
        pendingBooking.setDepartureDate(LocalDate.parse("2023-10-05"));
        pendingBooking.setStatus(BookingStatus.PENDING_PAYMENT);
        pendingBooking.setExpiresAt(LocalDateTime.now().plusMinutes(10));
        pendingBooking.addRoom(room1);
        pendingBooking.addRoom(room2);

        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(pendingBooking));
        when(paymentClient.processPayment(eq(1L), eq(userId), eq(BigDecimal.valueOf(1000))))
                .thenReturn(new PaymentResponse(UUID.randomUUID(), "SUCCESS"));

        BookingResponse confirmedResponse = new BookingResponse(
                1L,
                LocalDate.parse("2023-10-01"),
                LocalDate.parse("2023-10-05"),
                List.of(),
                userId,
                BookingStatus.CONFIRMED,
                null
        );
        when(bookingMapper.toDto(pendingBooking)).thenReturn(confirmedResponse);

        BookingResponse result = bookingService.payForBooking(1L, jwt);

        assertNotNull(result);
        assertEquals(BookingStatus.CONFIRMED, result.status());
        assertNull(result.expiresAt());

        ArgumentCaptor<Booking> bookingCaptor = ArgumentCaptor.forClass(Booking.class);
        verify(bookingRepository, times(1)).save(bookingCaptor.capture());
        assertEquals(BookingStatus.CONFIRMED, bookingCaptor.getValue().getStatus());
        assertNull(bookingCaptor.getValue().getExpiresAt());

        ArgumentCaptor<OutboxEvent> outboxCaptor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxEventRepository, times(1)).save(outboxCaptor.capture());
        assertEquals("BOOKING", outboxCaptor.getValue().getAggregateType());
        assertEquals("1", outboxCaptor.getValue().getAggregateId());
        assertEquals(OutboxStatus.NEW, outboxCaptor.getValue().getStatus());
    }

    /**
     * Given a user with a valid JWT token<br>
     * And a pending booking whose 15-minute reservation timer has expired
     * When the user attempts to pay for the booking
     * Then the system should throw a BookingPaymentException without calling payment service
     */
    @Test
    void paymentFailsWhenBookingIsExpired() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());
        Booking expiredBooking = new Booking();
        expiredBooking.setId(1L);
        expiredBooking.setUserId(userId);
        expiredBooking.setStatus(BookingStatus.PENDING_PAYMENT);
        expiredBooking.setExpiresAt(LocalDateTime.now().minusMinutes(1));
        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(expiredBooking));
        assertThrows(BookingPaymentException.class, () -> bookingService.payForBooking(1L, jwt));
        verifyNoInteractions(paymentClient);
        verifyNoInteractions(outboxEventRepository);
    }

    /**
     * Given a user with a valid JWT token
     * And a pending booking belonging to a different user
     * When the user attempts to pay for the booking
     * Then the system should throw an AccessDeniedException
     */
    @Test
    void paymentFailsWhenBookingBelongsToAnotherUser() {
        UUID currentUserId = UUID.randomUUID();
        UUID ownerUserId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(currentUserId.toString());
        Booking anotherUsersBooking = new Booking();
        anotherUsersBooking.setId(1L);
        anotherUsersBooking.setUserId(ownerUserId);
        anotherUsersBooking.setStatus(BookingStatus.PENDING_PAYMENT);
        anotherUsersBooking.setExpiresAt(LocalDateTime.now().plusMinutes(10));
        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(anotherUsersBooking));
        assertThrows(AccessDeniedException.class, () -> bookingService.payForBooking(1L, jwt));
        verifyNoInteractions(paymentClient);
    }

    /**
     * Given a user with a valid JWT token
     * And a booking that is already in CONFIRMED status
     * When the user attempts to pay for the booking again
     * Then the system should throw a BookingPaymentException
     */
    @Test
    void paymentFailsWhenBookingAlreadyConfirmed() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());
        Booking confirmedBooking = new Booking();
        confirmedBooking.setId(1L);
        confirmedBooking.setUserId(userId);
        confirmedBooking.setStatus(BookingStatus.CONFIRMED);
        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(confirmedBooking));
        assertThrows(BookingPaymentException.class, () -> bookingService.payForBooking(1L, jwt));
        verifyNoInteractions(paymentClient);
    }

    /**
     * Given a user with a valid JWT token
     * And the payment gateway returns PENDING_PAYMENT_FALLBACK
     * When the user initiates payment for the booking
     * Then the booking should remain in PENDING_PAYMENT status without creating an OutboxEvent
     */
    @Test
    void paymentKeepsPendingStatusWhenGatewayReturnsFallback() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());
        Hotel hotel = createHotel();
        Room room = createRoom(1L, "Room 1", "A cozy room", "101", 100, 2, hotel);
        LocalDateTime expiresAt = LocalDateTime.now().plusMinutes(10);
        Booking pendingBooking = new Booking();
        pendingBooking.setId(1L);
        pendingBooking.setUserId(userId);
        pendingBooking.setArrivalDate(LocalDate.parse("2023-10-01"));
        pendingBooking.setDepartureDate(LocalDate.parse("2023-10-03"));
        pendingBooking.setStatus(BookingStatus.PENDING_PAYMENT);
        pendingBooking.setExpiresAt(expiresAt);
        pendingBooking.addRoom(room);
        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(pendingBooking));
        when(paymentClient.processPayment(eq(1L), eq(userId), eq(BigDecimal.valueOf(200))))
                .thenReturn(new PaymentResponse(null, "PENDING_PAYMENT_FALLBACK"));
        BookingResponse fallbackResponse = new BookingResponse(
                1L,
                LocalDate.parse("2023-10-01"),
                LocalDate.parse("2023-10-03"),
                List.of(),
                userId,
                BookingStatus.PENDING_PAYMENT,
                expiresAt
        );
        when(bookingMapper.toDto(pendingBooking)).thenReturn(fallbackResponse);
        BookingResponse result = bookingService.payForBooking(1L, jwt);
        assertEquals(BookingStatus.PENDING_PAYMENT, result.status());
        assertEquals(expiresAt, result.expiresAt());
        verify(bookingRepository, never()).save(any());
        verifyNoInteractions(outboxEventRepository);
    }

    /**
     * Given a user with a valid JWT token<br>
     * And a booking request with valid arrival and departure dates<br>
     * And a list of room IDs that are not available for the requested dates<br>
     * When the user submits the booking request<br>
     * Then the system should throw a RoomsUnavailableException<br>
     * And the response should indicate that the rooms are already booked for the requested dates
     */
    @Test
    void bookingCreationFailsDueToRoomUnavailability() {
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(UUID.randomUUID().toString());
        LocalDate arrival = LocalDate.now().plusDays(10);
        LocalDate departure = LocalDate.now().plusDays(14);
        UpsertBookingRequest request = new UpsertBookingRequest(arrival, departure, List.of(1L, 2L));

        Room room = new Room();
        room.setId(1L);
        room.setUnavailableDates(new HashSet<>(Set.of(new UnavailableDate(1L, arrival.plusDays(1)))));

        when(roomRepository.findAllByIdIn(request.roomIds())).thenReturn(List.of(room));

        assertThrows(RoomsUnavailableException.class, () -> bookingService.createBooking(request, jwt));
    }

    /**
     * Given a user with a valid JWT token<br>
     * And a request for the first page of bookings with a specified page size<br>
     * When the user requests the booking page<br>
     * Then the system should return a paginated response<br>
     * And the response should include the total number of bookings and a list of booking details for the requested page
     */
    @Test
    void retrievingAPaginatedListOfBookings() {
        int pageSize = 10;
        int pageNumber = 0;
        UUID userId = UUID.randomUUID();
        LocalDateTime expiresAt = LocalDateTime.now().plusMinutes(15);

        BookingProjection bookingProjection = new BookingProjection(
                1L,
                LocalDate.of(2025, 3, 1),
                LocalDate.of(2025, 3, 2),
                userId,
                BookingStatus.PENDING_PAYMENT,
                expiresAt
        );

        RoomProjection roomProjection = new RoomProjection(
                1L,
                "room1",
                "description1",
                "number1",
                100,
                2,
                1L,
                1L
        );

        List<RoomProjection> roomProjections = List.of(roomProjection);

        BookingResponse bookingResponse = new BookingResponse(
                1L,
                LocalDate.of(2025, 3, 1),
                LocalDate.of(2025, 3, 2),
                roomProjections,
                userId,
                BookingStatus.PENDING_PAYMENT,
                expiresAt
        );

        Page<BookingProjection> bookingsPage = new PageImpl<>(List.of(bookingProjection), PageRequest.of(pageNumber, pageSize), 1);
        BookingPaginationResponse expectedResponse = new BookingPaginationResponse(1L, List.of(bookingResponse));

        when(bookingRepository.findBookings(any(Pageable.class))).thenReturn(bookingsPage);
        when(roomRepository.findRoomsByBookingIds(List.of(1L))).thenReturn(roomProjections);
        when(bookingMapper.toResponse(bookingProjection, roomProjections)).thenReturn(bookingResponse);
        BookingPaginationResponse response = bookingService.getBookingPage(pageSize, pageNumber);

        assertEquals(expectedResponse, response);
    }

    @Test
    void cancelBooking_WhenPendingPayment_ShouldCancelWithoutRefundOrOutbox() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());

        Hotel hotel = createHotel();
        Room room = createRoom(1L, "Room 1", "Desc", "101", 100, 2, hotel);

        Booking booking = new Booking();
        booking.setId(1L);
        booking.setUserId(userId);
        booking.setArrivalDate(LocalDate.now().plusDays(5));
        booking.setDepartureDate(LocalDate.now().plusDays(8));
        booking.setStatus(BookingStatus.PENDING_PAYMENT);
        booking.setExpiresAt(LocalDateTime.now().plusMinutes(10));
        booking.addRoom(room);

        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(booking));
        when(bookingMapper.toDto(booking)).thenReturn(
                new BookingResponse(1L, booking.getArrivalDate(), booking.getDepartureDate(), List.of(), userId, BookingStatus.CANCELLED, null)
        );

        BookingResponse result = bookingService.cancelBooking(1L, jwt);

        assertEquals(BookingStatus.CANCELLED, result.status());
        assertEquals(BookingStatus.CANCELLED, booking.getStatus());
        assertNull(booking.getExpiresAt());
        verify(roomRepository).unlinkRoomDates(List.of(1L), booking.getArrivalDate(), booking.getDepartureDate());
        verify(bookingRepository).save(booking);
        verifyNoInteractions(paymentClient);
        verifyNoInteractions(outboxEventRepository);
    }

    /**
     * Given a user with a valid JWT token<br>
     * And a confirmed booking before arrival date<br>
     * When the user cancels the booking and refund succeeds<br>
     * Then the system should refund payment, unlink room dates, set status to CANCELLED, and save compensating OutboxEvent with zero cost
     */
    @Test
    void cancelBooking_WhenConfirmedAndRefundSucceeds_ShouldRefundUnlinkAndSaveCompensatingOutbox() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());

        Hotel hotel = createHotel();
        Room room = createRoom(1L, "Room 1", "Desc", "101", 200, 2, hotel);

        Booking booking = new Booking();
        booking.setId(1L);
        booking.setUserId(userId);
        booking.setArrivalDate(LocalDate.now().plusDays(5));
        booking.setDepartureDate(LocalDate.now().plusDays(7)); // 2 ночи * 200 = 400
        booking.setStatus(BookingStatus.CONFIRMED);
        booking.addRoom(room);

        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(booking));
        when(paymentClient.refundPayment(eq(1L), eq(userId), eq(BigDecimal.valueOf(400))))
                .thenReturn(new PaymentResponse(UUID.randomUUID(), "REFUNDED"));
        when(bookingMapper.toDto(booking)).thenReturn(
                new BookingResponse(1L, booking.getArrivalDate(), booking.getDepartureDate(), List.of(), userId, BookingStatus.CANCELLED, null)
        );

        BookingResponse result = bookingService.cancelBooking(1L, jwt);

        assertEquals(BookingStatus.CANCELLED, result.status());
        verify(paymentClient).refundPayment(1L, userId, BigDecimal.valueOf(400));
        verify(roomRepository).unlinkRoomDates(List.of(1L), booking.getArrivalDate(), booking.getDepartureDate());
        verify(bookingRepository).save(booking);

        ArgumentCaptor<OutboxEvent> outboxCaptor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxEventRepository).save(outboxCaptor.capture());
        assertEquals("1", outboxCaptor.getValue().getAggregateId());
        assertEquals(OutboxStatus.NEW, outboxCaptor.getValue().getStatus());
        assertTrue(outboxCaptor.getValue().getPayload().contains("\"totalCost\":0"));
    }

    /**
     * Given a user with a valid JWT token<br>
     * And a confirmed booking<br>
     * When the payment service returns REFUND_FALLBACK<br>
     * Then the system should throw BookingPaymentException and keep booking CONFIRMED without unlinking rooms
     */
    @Test
    void cancelBooking_WhenRefundFails_ShouldKeepConfirmedAndThrowException() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());

        Hotel hotel = createHotel();
        Room room = createRoom(1L, "Room 1", "Desc", "101", 200, 2, hotel);

        Booking booking = new Booking();
        booking.setId(1L);
        booking.setUserId(userId);
        booking.setArrivalDate(LocalDate.now().plusDays(5));
        booking.setDepartureDate(LocalDate.now().plusDays(7));
        booking.setStatus(BookingStatus.CONFIRMED);
        booking.addRoom(room);

        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(booking));
        when(paymentClient.refundPayment(eq(1L), eq(userId), eq(BigDecimal.valueOf(400))))
                .thenReturn(new PaymentResponse(null, "REFUND_FALLBACK"));

        assertThrows(BookingPaymentException.class, () -> bookingService.cancelBooking(1L, jwt));

        assertEquals(BookingStatus.CONFIRMED, booking.getStatus());
        verifyNoInteractions(roomRepository);
        verifyNoInteractions(outboxEventRepository);
    }

    /**
     * Given a user with a valid JWT token<br>
     * And a booking whose arrival date is today or in the past<br>
     * When the user attempts to cancel the booking<br>
     * Then the system should throw BookingPaymentException
     */
    @Test
    void cancelBooking_WhenArrivalDateIsTodayOrPast_ShouldThrowException() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());

        Booking booking = new Booking();
        booking.setId(1L);
        booking.setUserId(userId);
        booking.setArrivalDate(LocalDate.now());
        booking.setDepartureDate(LocalDate.now().plusDays(2));
        booking.setStatus(BookingStatus.CONFIRMED);

        when(bookingRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(booking));

        assertThrows(BookingPaymentException.class, () -> bookingService.cancelBooking(1L, jwt));
        verifyNoInteractions(paymentClient);
    }

    /**
     * Given a payment request is in progress<br>
     * And the booking gets cancelled concurrently before payment response arrives<br>
     * When payment succeeds<br>
     * Then the system should trigger a compensating refund and throw BookingPaymentException without confirming the booking
     */
    @Test
    void payForBooking_WhenCancelledConcurrentlyDuringPayment_ShouldTriggerCompensatingRefund() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());

        Hotel hotel = createHotel();
        Room room = createRoom(1L, "Room 1", "Desc", "101", 300, 2, hotel);

        Booking pendingState = new Booking();
        pendingState.setId(1L);
        pendingState.setUserId(userId);
        pendingState.setArrivalDate(LocalDate.now().plusDays(2));
        pendingState.setDepartureDate(LocalDate.now().plusDays(4)); // 2 * 300 = 600
        pendingState.setStatus(BookingStatus.PENDING_PAYMENT);
        pendingState.setExpiresAt(LocalDateTime.now().plusMinutes(10));
        pendingState.addRoom(room);

        Booking cancelledState = new Booking();
        cancelledState.setId(1L);
        cancelledState.setUserId(userId);
        cancelledState.setStatus(BookingStatus.CANCELLED);

        // Первый вызов (проверка до оплаты) видит PENDING_PAYMENT, второй (после оплаты) видит CANCELLED
        when(bookingRepository.findByIdForUpdate(1L))
                .thenReturn(Optional.of(pendingState))
                .thenReturn(Optional.of(cancelledState));

        when(paymentClient.processPayment(eq(1L), eq(userId), eq(BigDecimal.valueOf(600))))
                .thenReturn(new PaymentResponse(UUID.randomUUID(), "SUCCESS"));
        when(paymentClient.refundPayment(eq(1L), eq(userId), eq(BigDecimal.valueOf(600))))
                .thenReturn(new PaymentResponse(UUID.randomUUID(), "REFUNDED"));

        assertThrows(BookingPaymentException.class, () -> bookingService.payForBooking(1L, jwt));

        verify(paymentClient).refundPayment(1L, userId, BigDecimal.valueOf(600));
        verify(bookingRepository, never()).save(any());
        verifyNoInteractions(outboxEventRepository);
    }

    @Test
    void bookingCreationFailsWhenArrivalDateIsInPast() {
        Jwt jwt = mock(Jwt.class);
        UpsertBookingRequest request = new UpsertBookingRequest(
                LocalDate.now().minusDays(1),
                LocalDate.now().plusDays(3),
                List.of(1L)
        );

        assertThrows(BookingPaymentException.class, () -> bookingService.createBooking(request, jwt));
        verifyNoInteractions(roomRepository, bookingRepository);
    }

    @Test
    void bookingCreationFailsWhenDepartureDateIsNotAfterArrivalDate() {
        Jwt jwt = mock(Jwt.class);
        LocalDate arrival = LocalDate.now().plusDays(3);
        UpsertBookingRequest request = new UpsertBookingRequest(arrival, arrival, List.of(1L));

        assertThrows(BookingPaymentException.class, () -> bookingService.createBooking(request, jwt));
        verifyNoInteractions(roomRepository, bookingRepository);
    }

    private Hotel createHotel() {
        Hotel hotel = new Hotel();
        hotel.setId(1L);
        hotel.setName("Test Hotel");
        hotel.setCity("Test City");
        return hotel;
    }

    private Room createRoom(Long id, String name, String description, String number, int cost, int maxPeople, Hotel hotel) {
        Room room = new Room();
        room.setId(id);
        room.setName(name);
        room.setDescription(description);
        room.setNumber(number);
        room.setCost(cost);
        room.setMaxCountOfPeople(maxPeople);
        room.setHotel(hotel);
        room.setUnavailableDates(new HashSet<>());
        return room;
    }
}