package com.aleksey.booking.hotels.aspect;

import io.micrometer.tracing.ScopedSpan;
import io.micrometer.tracing.Tracer;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

@Aspect
@Component
@RequiredArgsConstructor
public class TracingAspect {

    private final Tracer tracer;

    @Around("execution(* com.aleksey.booking.hotels.service.BookingServiceImpl.createBooking(..))")
    public Object traceCreateBooking(ProceedingJoinPoint joinPoint) throws Throwable {
        ScopedSpan span = tracer.startScopedSpan("createBooking");
        try {
            span.tag("peer.service", "createBooking");
            Object proceed = joinPoint.proceed();
            span.event("Client received");
            return proceed;
        } catch (Throwable throwable) {
            span.error(throwable);
            throw throwable;
        } finally {
            span.end();
        }
    }
}