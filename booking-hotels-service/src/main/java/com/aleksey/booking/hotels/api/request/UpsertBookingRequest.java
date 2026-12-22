package com.aleksey.booking.hotels.api.request;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.FutureOrPresent;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.io.Serializable;
import java.time.LocalDate;
import java.util.List;

/**
 * DTO for {@link com.aleksey.booking.hotels.model.Booking}
 */
public record UpsertBookingRequest(
        @JsonProperty("arrival_date")
        @NotNull(message = "Дата прибытия должна быть указана!")
        @FutureOrPresent(message = "Дата прибытия не может быть в прошлом!") LocalDate arrivalDate,

        @JsonProperty("departure_date")
        @NotNull(message = "Дата отбытия должна быть указана!")
        LocalDate departureDate,

        @JsonProperty("room_ids")
        @NotEmpty(message = "Должна быть указана хотя бы одна комната!")
        List<Long> roomIds
) implements Serializable {

    @JsonIgnore
    @AssertTrue(message = "Дата отбытия должна быть позже даты прибытия!")
    public boolean isDepartureDateAfterArrivalDate() {
        if (arrivalDate == null || departureDate == null) {
            return true;
        }
        return departureDate.isAfter(arrivalDate);
    }
}