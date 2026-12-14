package com.aleksey.booking.hotels.controller;

import com.aleksey.booking.hotels.config.SecurityConfig;
import com.aleksey.booking.hotels.converter.JwtConverter;
import com.aleksey.booking.hotels.jwt.JwtAccessDeniedHandler;
import com.aleksey.booking.hotels.service.BookingService;
import com.aleksey.booking.hotels.service.HotelService;
import com.aleksey.booking.hotels.service.RoomService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.mapping.JpaMetamodelMappingContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@Import(SecurityConfig.class)
@WebMvcTest({BookingController.class, HotelController.class, RoomController.class})
public abstract class BaseWebMvcTest {

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @MockitoBean
    protected BookingService bookingService;

    @MockitoBean
    protected HotelService hotelService;

    @MockitoBean
    protected RoomService roomService;

    @MockitoBean
    protected CacheManager cacheManager;

    @MockitoBean
    protected JwtConverter jwtConverter;

    @MockitoBean
    protected JwtAccessDeniedHandler jwtAccessDeniedHandler;

    @MockitoBean
    protected JpaMetamodelMappingContext jpaMetamodelMappingContext;

    @BeforeEach
    void setupAccessDeniedHandler() throws Exception {
        doAnswer((InvocationOnMock inv) -> {
            HttpServletResponse response = inv.getArgument(1);
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return null;
        }).when(jwtAccessDeniedHandler).handle(any(), any(), any());
    }
}
