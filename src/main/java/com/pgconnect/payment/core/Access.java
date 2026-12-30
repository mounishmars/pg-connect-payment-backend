package com.pgconnect.payment.core;

import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.UUID;

@Component
public class Access {
    private final JdbcTemplate jdbc;
    private final ObjectProvider<FirebaseIdentity> firebase;
    private final HttpServletRequest request;
    public Access(JdbcTemplate jdbc,ObjectProvider<FirebaseIdentity> firebase,HttpServletRequest request) {
        this.jdbc=jdbc; this.firebase=firebase; this.request=request;
    }
    public UUID owner(UUID user) {
        UUID id=ownerRole(user);
        requireOwnerMfa(user);
        return id;
    }
    public UUID ownerRole(UUID user) {
        List<UUID> ids = jdbc.query("""
                SELECT o.id FROM owner_profiles o JOIN users u ON u.id=o.user_id
                WHERE o.user_id=? AND u.deleted_at IS NULL
                """, (rs,row)->rs.getObject(1,UUID.class), user);
        if (ids.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Approved owner access required");
        return ids.get(0);
    }
    public void requireOwnerMfa(UUID user) {
        if (!ownerSessionAllowed(user))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Owner authenticator verification required");
    }
    public boolean ownerSessionAllowed(UUID user) {
        return firebase.getIfAvailable()==null || hasOwnerSession(user);
    }
    public boolean hasOwnerSession(UUID user) {
        String token=request.getHeader("X-Owner-Session");
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        return token!=null && token.matches("[A-Za-z0-9_-]{43}") && authentication!=null
                && authentication.getDetails() instanceof Long authTime && authTime>0
                && jdbc.queryForObject("""
                    SELECT count(*) FROM owner_mfa_sessions
                    WHERE token_hash=? AND user_id=? AND firebase_auth_time=? AND expires_at>now()
                    """,Long.class,Tokens.hash(token),user,authTime)>0;
    }
    public void admin(UUID user) {
        adminRole(user);
        if (firebase.getIfAvailable()!=null && !hasAdminSession(user))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Admin authenticator verification required");
    }
    public boolean hasAdminSession(UUID user) {
        String token=request.getHeader("X-Admin-Session");
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        return token!=null && token.matches("[A-Za-z0-9_-]{43}") && authentication!=null
                && authentication.getDetails() instanceof Long authTime && authTime>0
                && jdbc.queryForObject("""
                    SELECT count(*) FROM admin_mfa_sessions
                    WHERE token_hash=? AND user_id=? AND firebase_auth_time=? AND expires_at>now()
                    """,Long.class,Tokens.hash(token),user,authTime)>0;
    }
    public void adminRole(UUID user) {
        Boolean admin = jdbc.queryForObject("SELECT is_admin AND deleted_at IS NULL FROM users WHERE id=?", Boolean.class, user);
        if (!Boolean.TRUE.equals(admin)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admin access required");
    }
    public static void found(int changed) {
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Resource not found");
    }
}
