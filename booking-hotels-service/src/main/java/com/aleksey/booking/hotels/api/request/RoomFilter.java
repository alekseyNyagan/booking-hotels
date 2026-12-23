package com.aleksey.booking.hotels.api.request;

import java.io.Serializable;
import java.time.LocalDate;

public record RoomFilter(Integer pageSize, Integer pageNumber, Long roomId, String name,
                         Integer minCost, Integer maxCost, Integer countOfVisitors,
                         LocalDate arrivalDate, LocalDate departureDate, Long hotelId) implements Serializable {
}