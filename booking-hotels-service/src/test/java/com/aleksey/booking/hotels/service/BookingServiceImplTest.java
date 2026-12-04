package com.aleksey.booking.hotels.service;

import brave.Tracer;
import com.aleksey.booking.hotels.api.request.UpsertBookingRequest;
import com.aleksey.booking.hotels.api.response.BookingPaginationResponse;
import com.aleksey.booking.hotels.api.response.BookingResponse;
import com.aleksey.booking.hotels.api.response.PaymentResponse;
import com.aleksey.booking.hotels.client.PaymentClient;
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
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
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
     * Then the system should create a new booking<br>
     * And the response should include the booking ID, arrival date, departure date, and room details<br>
     * And the system should send a message to the statistics stream with booking details
     */
    @Test
    void successfulBookingCreationWithValidRequest() {
        UUID userId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());

        UpsertBookingRequest request = new UpsertBookingRequest(
                "2023-10-01",
                "2023-10-05",
                List.of(1L, 2L)
            );

        Hotel hotel = new Hotel();
        hotel.setId(1L);
        hotel.setName("Test Hotel");
        hotel.setCity("Test City");

        Room room1 = new Room();
        room1.setId(1L);
        room1.setName("Room 1");
        room1.setDescription("A cozy room");
        room1.setNumber("101");
        room1.setCost(100);
        room1.setMaxCountOfPeople(2);
        room1.setHotel(hotel);
        room1.setUnavailableDates(new HashSet<>());

        Room room2 = new Room();
        room2.setId(2L);
        room2.setName("Room 2");
        room2.setDescription("A spacious room");
        room2.setNumber("102");
        room2.setCost(150);
        room2.setMaxCountOfPeople(3);
        room2.setHotel(hotel);
        room2.setUnavailableDates(new HashSet<>());

        when(roomRepository.findAllByIdIn(request.roomIds())).thenReturn(List.of(room1, room2));

        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> {
            Booking b = invocation.getArgument(0);
            if (b.getId() == null) {
                b.setId(1L);
            }
            return b;
        });

        Booking existingBooking = new Booking();
        existingBooking.setId(1L);
        existingBooking.setUserId(userId);
        existingBooking.setArrivalDate(LocalDate.parse("2023-10-01"));
        existingBooking.setDepartureDate(LocalDate.parse("2023-10-05"));
        existingBooking.addRoom(room1);
        existingBooking.addRoom(room2);
        when(bookingRepository.findById(1L)).thenReturn(Optional.of(existingBooking));

        when(paymentClient.processPayment(any(), any(), any())).thenReturn(new PaymentResponse(UUID.randomUUID(), "SUCCESS"));

        BookingResponse bookingResponse = new BookingResponse(
                1L, LocalDate.parse("2023-10-01"),
                LocalDate.parse("2023-10-05"),
                List.of(new RoomProjection(1L, "Room 1", "A cozy room", "101", 100, 2, 1L, 1L),
                        new RoomProjection(2L, "Room 2", "A spacious room", "102", 150, 3, 1L, 1L)),
                userId
        );
        when(bookingMapper.toDto(any(Booking.class))).thenReturn(bookingResponse);

        BookingResponse result = bookingService.createBooking(request, jwt);

        assertNotNull(result);
        assertEquals(1L, result.id());

        ArgumentCaptor<Booking> bookingCaptor = ArgumentCaptor.forClass(Booking.class);
        verify(bookingRepository, times(2)).save(bookingCaptor.capture());

        Booking firstSaved = bookingCaptor.getAllValues().getFirst();
        assertEquals(userId, firstSaved.getUserId());
        assertEquals(2, firstSaved.getRooms().size());
        assertTrue(firstSaved.getRooms().getFirst().getUnavailableDates().stream()
                .anyMatch(d -> d.getDate().equals(LocalDate.parse("2023-10-01"))));

        Booking secondSaved = bookingCaptor.getAllValues().get(1);
        assertEquals(BookingStatus.CONFIRMED, secondSaved.getStatus());

        ArgumentCaptor<OutboxEvent> outboxCaptor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxEventRepository, times(1)).save(outboxCaptor.capture());
        assertEquals("BOOKING", outboxCaptor.getValue().getAggregateType());
        assertEquals("1", outboxCaptor.getValue().getAggregateId());
        assertEquals(OutboxStatus.NEW, outboxCaptor.getValue().getStatus());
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
        UpsertBookingRequest request = new UpsertBookingRequest("2023-12-01", "2023-12-05", List.of(1L, 2L));
        List<Room> unavailableRooms = List.of(new Room() {{
            setUnavailableDates(Set.of(new UnavailableDate(1L, LocalDate.parse("2023-12-02"))));
        }});

        when(roomRepository.findAllByIdIn(request.roomIds())).thenReturn(unavailableRooms);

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

        BookingProjection bookingProjection = new BookingProjection(
                1L,
                LocalDate.of(2025, 3, 1),
                LocalDate.of(2025, 3, 2),
                userId);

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
                userId
        );

        Page<BookingProjection> bookingsPage = new PageImpl<>(List.of(bookingProjection), PageRequest.of(pageNumber, pageSize), 1);
        BookingPaginationResponse expectedResponse = new BookingPaginationResponse(1L, List.of(bookingResponse));

        when(bookingRepository.findBookings(any(Pageable.class))).thenReturn(bookingsPage);
        when(roomRepository.findRoomsByBookingIds(List.of(1L))).thenReturn(roomProjections);
        when(bookingMapper.toResponse(bookingProjection, roomProjections)).thenReturn(bookingResponse);
        BookingPaginationResponse response = bookingService.getBookingPage(pageSize, pageNumber);

        assertEquals(expectedResponse, response);
    }

}