package com.pgconnect.payment.core;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class OwnerDocumentUploadFilter extends OncePerRequestFilter {
    private final OwnerDocumentAvailability availability;

    public OwnerDocumentUploadFilter(OwnerDocumentAvailability availability) {
        this.availability=availability;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if ("POST".equals(request.getMethod()) && ("/api/v1/owner-applications".equals(request.getServletPath())
                || "/api/v1/owner-applications/business-document".equals(request.getServletPath()))
                && !availability.available()) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE,"Document storage is available only in local development");
            return;
        }
        chain.doFilter(request,response);
    }
}
