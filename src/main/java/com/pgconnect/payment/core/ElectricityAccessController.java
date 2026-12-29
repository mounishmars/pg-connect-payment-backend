package com.pgconnect.payment.core;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/electricity")
public class ElectricityAccessController {
    private final JdbcTemplate jdbc;
    private final Access permissions;

    public ElectricityAccessController(JdbcTemplate jdbc,Access permissions) { this.jdbc = jdbc; this.permissions=permissions; }

    private void owner(UUID user, UUID property) {
        Boolean allowed = jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM properties p JOIN owner_profiles o ON o.id=p.owner_id
                  WHERE p.id=? AND o.user_id=?)
                """, Boolean.class, property, user);
        if (!Boolean.TRUE.equals(allowed)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Property owner access required");
        permissions.requireOwnerMfa(user);
    }

    void access(UUID user, UUID property) {
        var roles=jdbc.query("""
                SELECT o.user_id=?, EXISTS(SELECT 1 FROM electricity_coworker_invitations i
                    WHERE i.property_id=p.id AND i.invitee_user_id=? AND i.status='ACCEPTED')
                FROM properties p JOIN owner_profiles o ON o.id=p.owner_id WHERE p.id=?
                """,(rs,row)->new boolean[]{rs.getBoolean(1),rs.getBoolean(2)},user,user,property);
        if (roles.isEmpty() || (!roles.get(0)[0] && !roles.get(0)[1]))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Electricity billing access required");
        if (roles.get(0)[0]) permissions.requireOwnerMfa(user);
    }

    UUID roomProperty(UUID user, UUID room) {
        List<UUID> properties = jdbc.queryForList("SELECT property_id FROM rooms WHERE id=?", UUID.class, room);
        if (properties.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Room not found");
        UUID property = properties.get(0);
        access(user, property);
        return property;
    }

    public record InviteInput(@NotBlank @Pattern(regexp="\\+[1-9][0-9]{7,14}") String phone) {}

    @GetMapping("/properties")
    public List<Map<String,Object>> properties(@AuthenticationPrincipal UUID user) {
        return jdbc.queryForList("""
                SELECT p.id,p.name,p.city,(o.user_id=?) AS "isOwner"
                FROM properties p JOIN owner_profiles o ON o.id=p.owner_id
                WHERE (o.user_id=? AND ?) OR EXISTS (SELECT 1 FROM electricity_coworker_invitations i
                  WHERE i.property_id=p.id AND i.invitee_user_id=? AND i.status='ACCEPTED')
                ORDER BY p.name,p.id
                """, user, user, permissions.ownerSessionAllowed(user), user);
    }

    @GetMapping("/properties/{property}/rooms")
    public List<Map<String,Object>> rooms(@AuthenticationPrincipal UUID user, @PathVariable UUID property) {
        access(user, property);
        return jdbc.queryForList("SELECT id,name,active FROM rooms WHERE property_id=? ORDER BY name,id", property);
    }

    @GetMapping("/rooms/{room}/residents")
    public List<Map<String,Object>> residents(@AuthenticationPrincipal UUID user, @PathVariable UUID room) {
        roomProperty(user, room);
        return jdbc.queryForList("""
                SELECT bk.id,b.id AS "bedId",b.label AS "bedLabel",bk.tenant_user_id AS "residentId",
                  COALESCE(u.full_name,bk.resident_name) AS name,bk.status,bk.booking_source AS "bookingSource"
                FROM bookings bk JOIN beds b ON b.id=bk.bed_id
                LEFT JOIN users u ON u.id=bk.tenant_user_id
                WHERE b.room_id=? AND bk.status IN ('APPROVED','COMPLETED')
                ORDER BY b.label,bk.created_at DESC,bk.id
                """, room);
    }

    @GetMapping("/properties/{property}/invitations")
    public List<Map<String,Object>> propertyInvitations(@AuthenticationPrincipal UUID user, @PathVariable UUID property) {
        owner(user, property);
        return jdbc.queryForList("""
                SELECT i.id,i.status,i.created_at AS "createdAt",u.full_name AS name,u.phone_number AS phone
                FROM electricity_coworker_invitations i JOIN users u ON u.id=i.invitee_user_id
                WHERE i.property_id=? ORDER BY i.created_at DESC
                """, property);
    }

    @PostMapping("/properties/{property}/invitations")
    @Transactional
    public Map<String,Object> invite(@AuthenticationPrincipal UUID user, @PathVariable UUID property,
                                     @Valid @RequestBody InviteInput input) {
        owner(user, property);
        List<UUID> invitees = jdbc.queryForList("SELECT id FROM users WHERE phone_number=? AND deleted_at IS NULL",
                UUID.class, input.phone());
        if (invitees.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "An active app user with that phone number was not found");
        UUID invitee = invitees.get(0);
        if (user.equals(invitee)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "You cannot invite yourself");
        UUID id = jdbc.queryForObject("""
                INSERT INTO electricity_coworker_invitations(property_id,invitee_user_id,invited_by)
                VALUES (?,?,?) RETURNING id
                """, UUID.class, property, invitee, user);
        jdbc.update("""
                INSERT INTO notifications(user_id,event_key,kind,title,body,resource_id)
                VALUES (?,'electricity-invitation:'||?,'ELECTRICITY','Electricity billing invitation',
                  'A property owner invited you to help manage electricity bills. Review it in your profile.',?)
                """, invitee, id, id);
        return Map.of("id", id, "status", "PENDING");
    }

    @GetMapping("/invitations")
    public List<Map<String,Object>> invitations(@AuthenticationPrincipal UUID user) {
        return jdbc.queryForList("""
                SELECT i.id,i.status,p.name AS "propertyName",p.city,i.created_at AS "createdAt"
                FROM electricity_coworker_invitations i JOIN properties p ON p.id=i.property_id
                WHERE i.invitee_user_id=? AND i.status IN ('PENDING','ACCEPTED') ORDER BY i.created_at DESC
                """, user);
    }

    @PostMapping("/invitations/{id}/accept")
    public void accept(@AuthenticationPrincipal UUID user, @PathVariable UUID id) {
        Access.found(jdbc.update("""
                UPDATE electricity_coworker_invitations SET status='ACCEPTED',updated_at=now()
                WHERE id=? AND invitee_user_id=? AND status='PENDING'
                """, id, user));
    }

    @PostMapping("/invitations/{id}/decline")
    public void decline(@AuthenticationPrincipal UUID user, @PathVariable UUID id) {
        Access.found(jdbc.update("""
                UPDATE electricity_coworker_invitations SET status='DECLINED',updated_at=now()
                WHERE id=? AND invitee_user_id=? AND status='PENDING'
                """, id, user));
    }

    @PostMapping("/properties/{property}/invitations/{id}/revoke")
    public void revoke(@AuthenticationPrincipal UUID user, @PathVariable UUID property, @PathVariable UUID id) {
        owner(user, property);
        Access.found(jdbc.update("""
                UPDATE electricity_coworker_invitations SET status='REVOKED',updated_at=now()
                WHERE id=? AND property_id=? AND status IN ('PENDING','ACCEPTED')
                """, id, property));
    }
}
