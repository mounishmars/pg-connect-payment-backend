package com.pgconnect.payment.core;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin-mfa")
@ConditionalOnProperty(name="pgconnect.firebase.enabled",havingValue="true")
class AdminMfaController {
    record SetupCode(@NotNull @Pattern(regexp="[0-9a-f]{64}") String code) {}
    record OtpCode(@NotNull @Pattern(regexp="[0-9]{6}") String code) {}
    private final Access access;
    private final AdminMfaService mfa;

    AdminMfaController(Access access,AdminMfaService mfa) {
        this.access=access;
        this.mfa=mfa;
    }

    @GetMapping("/status")
    ResponseEntity<Map<String,Object>> status(@AuthenticationPrincipal UUID user) {
        access.adminRole(user);
        return response(Map.of("enrolled",mfa.enrolled(user),"pending",mfa.pending(user),"verified",access.hasAdminSession(user)));
    }

    @PostMapping("/enrollment")
    ResponseEntity<Map<String,Object>> enrollment(@AuthenticationPrincipal UUID user,@Valid @RequestBody SetupCode body) {
        access.adminRole(user);
        authTime();
        return response(mfa.begin(user,body.code()));
    }

    @PostMapping("/enrollment/confirm")
    ResponseEntity<Map<String,Object>> confirm(@AuthenticationPrincipal UUID user,@Valid @RequestBody OtpCode body) {
        access.adminRole(user);
        return response(mfa.verify(user,body.code(),authTime(),true));
    }

    @PostMapping("/verify")
    ResponseEntity<Map<String,Object>> verify(@AuthenticationPrincipal UUID user,@Valid @RequestBody OtpCode body) {
        access.adminRole(user);
        return response(mfa.verify(user,body.code(),authTime(),false));
    }

    private long authTime() {
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        if (authentication==null || !(authentication.getDetails() instanceof Long value) || value<=0)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Firebase authentication required");
        return value;
    }

    private ResponseEntity<Map<String,Object>> response(Map<String,Object> body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
