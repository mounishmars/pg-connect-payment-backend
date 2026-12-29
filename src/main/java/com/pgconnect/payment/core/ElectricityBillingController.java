package com.pgconnect.payment.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/electricity")
public class ElectricityBillingController {
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("999999999999.99");
    private final JdbcTemplate jdbc;
    private final ElectricityAccessController access;
    private final ObjectMapper json;

    public ElectricityBillingController(JdbcTemplate jdbc, ElectricityAccessController access, ObjectMapper json) {
        this.jdbc = jdbc; this.access = access; this.json = json;
    }

    public record OccupancyInput(@NotNull UUID bookingId, @NotNull LocalDate from, @NotNull LocalDate through) {}
    public record BillInput(@NotNull UUID roomId, @NotNull LocalDate billingMonth, @NotNull LocalDate dueDate,
                            @NotNull String mode, BigDecimal totalAmount, BigDecimal previousReading,
                            BigDecimal currentReading, BigDecimal unitRate,
                            @NotNull @Size(min=1,max=200) List<@Valid @NotNull OccupancyInput> occupancies,
                            Map<UUID,BigDecimal> shares, boolean rosterConfirmed, Integer version) {}
    private record Prepared(UUID property, UUID owner, BigDecimal total,
                            List<ElectricityProration.Occupancy> occupancies,
                            Map<UUID,Long> suggestions, Map<UUID,BigDecimal> shares) {}

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
    private static BigDecimal number(BigDecimal value, int scale, String label) {
        if (value == null || value.signum() < 0 || value.precision() > 18
                || value.scale() < -14 || value.scale() > 6)
            throw bad(label + " must be a non-negative number");
        try { return value.setScale(scale, RoundingMode.UNNECESSARY); }
        catch (ArithmeticException ex) { throw bad(label + " has too many decimal places"); }
    }
    private static BigDecimal money(BigDecimal value, String label) {
        BigDecimal amount = number(value, 2, label);
        if (amount.compareTo(MAX_AMOUNT) > 0) throw bad(label + " is too large");
        return amount;
    }

    private Prepared prepare(UUID user, BillInput input, boolean publishing) {
        UUID property = access.roomProperty(user, input.roomId());
        UUID owner = jdbc.queryForObject("SELECT owner_id FROM properties WHERE id=?", UUID.class, property);
        if (input.billingMonth().getDayOfMonth() != 1) throw bad("Billing month must be the first day of a month");
        YearMonth month = YearMonth.from(input.billingMonth());
        BigDecimal total;
        if ("MANUAL".equals(input.mode())) {
            if (input.previousReading()!=null || input.currentReading()!=null || input.unitRate()!=null)
                throw bad("Meter inputs are not permitted for a manual bill");
            total = money(input.totalAmount(), "Total");
        } else if ("METER".equals(input.mode())) {
            if (input.totalAmount()!=null) throw bad("Do not enter a manual total for a meter bill");
            BigDecimal previous = number(input.previousReading(), 3, "Previous reading");
            BigDecimal current = number(input.currentReading(), 3, "Current reading");
            BigDecimal rate = number(input.unitRate(), 3, "Unit rate");
            if (current.compareTo(previous)<0 || rate.signum()==0
                    || previous.precision()>14 || current.precision()>14 || rate.precision()>14)
                throw bad("Check the meter readings and positive unit rate");
            total = current.subtract(previous).multiply(rate).setScale(2, RoundingMode.HALF_UP);
            if (total.compareTo(MAX_AMOUNT)>0) throw bad("Total is too large");
        } else throw bad("Choose manual or meter billing");
        if (total.signum()<=0) throw bad("Bill total must be positive");
        List<ElectricityProration.Occupancy> occupancies = new ArrayList<>();
        for (OccupancyInput entry : input.occupancies()) {
            List<Map<String,Object>> rows = jdbc.queryForList("""
                    SELECT bk.id,b.id AS bed_id,bk.tenant_user_id,u.deleted_at
                    FROM bookings bk JOIN beds b ON b.id=bk.bed_id
                    LEFT JOIN users u ON u.id=bk.tenant_user_id
                    WHERE bk.id=? AND b.room_id=? AND bk.status IN ('APPROVED','COMPLETED')
                    """, entry.bookingId(), input.roomId());
            if (rows.isEmpty()) throw bad("A selected booking is not an eligible booking for this room");
            Map<String,Object> row = rows.get(0);
            if (row.get("tenant_user_id")==null || row.get("deleted_at")!=null)
                throw conflict("Every resident must have a linked active app account before publishing this bill");
            occupancies.add(new ElectricityProration.Occupancy(entry.bookingId(), (UUID)row.get("tenant_user_id"),
                    (UUID)row.get("bed_id"), entry.from(), entry.through()));
        }
        Map<UUID,Long> suggestions = ElectricityProration.suggest(month, total.movePointRight(2).longValueExact(), occupancies);
        Map<UUID,BigDecimal> shares = new HashMap<>();
        if (publishing) {
            if (!input.rosterConfirmed()) throw bad("Confirm that all actual residents and occupancy dates are included");
            if (input.shares()==null || !input.shares().keySet().equals(suggestions.keySet()))
                throw bad("Enter one share for every resident");
            for (var entry : input.shares().entrySet()) shares.put(entry.getKey(),money(entry.getValue(),"Share"));
            BigDecimal sum = shares.values().stream().reduce(BigDecimal.ZERO,BigDecimal::add);
            if (sum.compareTo(total)!=0) throw bad("Resident shares must add up exactly to the bill total");
        }
        return new Prepared(property, owner, total, occupancies, suggestions, shares);
    }

    @PostMapping("/bills/preview")
    public Map<String,Object> preview(@AuthenticationPrincipal UUID user, @Valid @RequestBody BillInput input) {
        Prepared prepared = prepare(user,input,false);
        Map<UUID,BigDecimal> suggestions = new LinkedHashMap<>();
        prepared.suggestions().entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> suggestions.put(entry.getKey(),BigDecimal.valueOf(entry.getValue(),2)));
        return Map.of("totalAmount",prepared.total(),"suggestedShares",suggestions);
    }

    @PostMapping("/bills")
    @Transactional
    public Map<String,Object> create(@AuthenticationPrincipal UUID user, @Valid @RequestBody BillInput input) {
        Prepared prepared = prepare(user,input,true);
        List<UUID> inserted = jdbc.queryForList("""
                INSERT INTO electricity_bills(room_id,billing_month,due_date,input_mode,previous_reading,
                  current_reading,unit_rate,total_amount,created_by)
                VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(room_id,billing_month) DO NOTHING RETURNING id
                """, UUID.class, input.roomId(),input.billingMonth(),input.dueDate(),input.mode(),input.previousReading(),
                input.currentReading(),input.unitRate(),prepared.total(),user);
        if (inserted.isEmpty()) throw conflict("A bill already exists for this room and month");
        UUID bill = inserted.get(0);
        saveContents(bill,user,input,prepared,Set.of());
        return details(user,bill);
    }

    @PutMapping("/bills/{bill}")
    @Transactional
    public Map<String,Object> edit(@AuthenticationPrincipal UUID user, @PathVariable UUID bill,
                                   @Valid @RequestBody BillInput input) {
        List<Map<String,Object>> bills = jdbc.queryForList("SELECT * FROM electricity_bills WHERE id=? FOR UPDATE",bill);
        if (bills.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Bill not found");
        Map<String,Object> old = bills.get(0);
        access.roomProperty(user,(UUID)old.get("room_id"));
        if (!old.get("room_id").equals(input.roomId())
                || !((java.sql.Date)old.get("billing_month")).toLocalDate().equals(input.billingMonth()))
            throw bad("The room and month cannot be changed");
        int version = ((Number)old.get("version")).intValue();
        if (input.version()==null || input.version()!=version) throw conflict("Bill changed; reload it before editing");
        Prepared prepared = prepare(user,input,true);
        List<Map<String,Object>> invoices = jdbc.queryForList("""
                SELECT i.id,i.amount_paid FROM rent_invoices i JOIN electricity_allocations a ON a.invoice_id=i.id
                WHERE a.bill_id=? ORDER BY i.id FOR UPDATE OF i
                """,bill);
        Set<UUID> previousResidents = new HashSet<>(jdbc.queryForList(
                "SELECT resident_user_id FROM electricity_allocations WHERE bill_id=?",UUID.class,bill));
        for (Map<String,Object> invoice : invoices) {
            UUID id = (UUID)invoice.get("id");
            if (((BigDecimal)invoice.get("amount_paid")).signum()>0 || Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM payment_orders WHERE rent_invoice_id=?)
                        OR EXISTS(SELECT 1 FROM marketplace_checkouts WHERE invoice_id=?)
                    """,Boolean.class,id,id)))
                throw conflict("Bill cannot be edited after a payment or payment session; resolve it with the owner");
        }
        for (Map<String,Object> invoice : invoices)
            jdbc.update("UPDATE rent_invoices SET status='VOID',updated_at=now() WHERE id=?",invoice.get("id"));
        jdbc.update("DELETE FROM electricity_occupancies WHERE bill_id=?",bill);
        jdbc.update("DELETE FROM electricity_allocations WHERE bill_id=?",bill);
        jdbc.update("""
                UPDATE electricity_bills SET due_date=?,input_mode=?,previous_reading=?,current_reading=?,unit_rate=?,
                  total_amount=?,version=version+1,updated_at=now() WHERE id=?
                """,input.dueDate(),input.mode(),input.previousReading(),input.currentReading(),input.unitRate(),prepared.total(),bill);
        saveContents(bill,user,input,prepared,previousResidents);
        return details(user,bill);
    }

    private void saveContents(UUID bill, UUID user, BillInput input, Prepared prepared, Set<UUID> previousResidents) {
        for (ElectricityProration.Occupancy stay : prepared.occupancies())
            jdbc.update("""
                    INSERT INTO electricity_occupancies(bill_id,booking_id,resident_user_id,starts_on,ends_on)
                    VALUES (?,?,?,?,?)
                    """,bill,stay.bookingId(),stay.residentId(),stay.from(),stay.through());
        for (var entry : prepared.shares().entrySet()) {
            UUID invoice = null;
            if (entry.getValue().signum()>0) {
                invoice = jdbc.queryForObject("""
                        INSERT INTO rent_invoices(invoice_number,tenant_user_id,owner_id,property_id,total_amount,due_date,
                          invoice_type,electricity_room_id,electricity_billing_month)
                        VALUES (?,?,?,?,?,?,'ELECTRICITY',?,?) RETURNING id
                        """,UUID.class,"EB-"+UUID.randomUUID().toString().toUpperCase(),entry.getKey(),prepared.owner(),
                        prepared.property(),entry.getValue(),input.dueDate(),input.roomId(),input.billingMonth());
            }
            jdbc.update("""
                    INSERT INTO electricity_allocations(bill_id,resident_user_id,invoice_id,suggested_amount,amount)
                    VALUES (?,?,?,?,?)
                    """,bill,entry.getKey(),invoice,BigDecimal.valueOf(prepared.suggestions().get(entry.getKey()),2),entry.getValue());
        }
        Map<String,Object> snapshot = new LinkedHashMap<>(details(user,bill));
        snapshot.put("shares",jdbc.queryForList("""
                SELECT resident_user_id AS "residentId",invoice_id AS "invoiceId",
                  suggested_amount AS "suggestedAmount",amount FROM electricity_allocations
                WHERE bill_id=? ORDER BY resident_user_id
                """,bill));
        int version = ((Number)snapshot.get("version")).intValue();
        try {
            jdbc.update("""
                    INSERT INTO electricity_bill_revisions(bill_id,version,changed_by,snapshot)
                    VALUES (?,?,?,?::jsonb)
                    """,bill,version,user,json.writeValueAsString(snapshot));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to record electricity bill revision",e);
        }
        Set<UUID> recipients = new HashSet<>(previousResidents);
        recipients.addAll(prepared.shares().keySet());
        for (UUID recipient : recipients) {
            boolean included = prepared.shares().containsKey(recipient);
            String body = !included ? "An electricity bill previously assigned to you was corrected. Check your invoices."
                    : version==1 ? "Your room electricity bill is available. Open Invoices for details."
                    : "Your room electricity bill was corrected. Open Invoices for details.";
            jdbc.update("""
                    INSERT INTO notifications(user_id,event_key,kind,title,body,resource_id)
                    SELECT id,?,'ELECTRICITY','Electricity bill',?,? FROM users
                    WHERE id=? AND deleted_at IS NULL ON CONFLICT(user_id,event_key) DO NOTHING
                    ""","electricity:"+bill+":"+version,body,bill,recipient);
        }
    }

    @GetMapping("/properties/{property}/bills")
    public List<Map<String,Object>> list(@AuthenticationPrincipal UUID user, @PathVariable UUID property) {
        access.access(user,property);
        return jdbc.queryForList("""
                SELECT eb.id,eb.billing_month AS "billingMonth",eb.total_amount AS "totalAmount",
                  eb.due_date AS "dueDate",eb.version,r.id AS "roomId",r.name AS "roomName"
                FROM electricity_bills eb JOIN rooms r ON r.id=eb.room_id
                WHERE r.property_id=? ORDER BY eb.billing_month DESC,r.name,eb.id
                """,property);
    }

    @GetMapping("/my-bills")
    public List<Map<String,Object>> myBills(@AuthenticationPrincipal UUID user) {
        return jdbc.queryForList("""
                SELECT eb.id,p.name AS "propertyName",r.name AS "roomName",eb.billing_month AS "billingMonth",
                  eb.due_date AS "dueDate",eb.input_mode AS mode,eb.previous_reading AS "previousReading",
                  eb.current_reading AS "currentReading",eb.unit_rate AS "unitRate",eb.total_amount AS "totalAmount",
                  a.amount AS "myShare",a.invoice_id AS "invoiceId",i.amount_paid AS "amountPaid",i.status
                FROM electricity_allocations a JOIN electricity_bills eb ON eb.id=a.bill_id
                JOIN rooms r ON r.id=eb.room_id JOIN properties p ON p.id=r.property_id
                LEFT JOIN rent_invoices i ON i.id=a.invoice_id WHERE a.resident_user_id=?
                ORDER BY eb.billing_month DESC,eb.id
                """,user);
    }

    @GetMapping("/bills/{bill}")
    public Map<String,Object> details(@AuthenticationPrincipal UUID user, @PathVariable UUID bill) {
        List<Map<String,Object>> rows = jdbc.queryForList("""
                SELECT eb.id,eb.room_id AS "roomId",r.name AS "roomName",r.property_id AS "propertyId",
                  eb.billing_month AS "billingMonth",eb.due_date AS "dueDate",eb.input_mode AS mode,
                  eb.previous_reading AS "previousReading",eb.current_reading AS "currentReading",
                  eb.unit_rate AS "unitRate",eb.total_amount AS "totalAmount",eb.version
                FROM electricity_bills eb JOIN rooms r ON r.id=eb.room_id WHERE eb.id=?
                """,bill);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Bill not found");
        Map<String,Object> result = rows.get(0);
        access.access(user,(UUID)result.get("propertyId"));
        result.put("occupancies",jdbc.queryForList("""
                SELECT booking_id AS "bookingId",resident_user_id AS "residentId",starts_on AS "from",ends_on AS "through"
                FROM electricity_occupancies WHERE bill_id=? ORDER BY booking_id
                """,bill));
        result.put("shares",jdbc.queryForList("""
                SELECT a.resident_user_id AS "residentId",u.full_name AS name,a.suggested_amount AS "suggestedAmount",
                  a.amount,a.invoice_id AS "invoiceId",i.status,i.amount_paid AS "amountPaid"
                FROM electricity_allocations a JOIN users u ON u.id=a.resident_user_id
                LEFT JOIN rent_invoices i ON i.id=a.invoice_id WHERE a.bill_id=? ORDER BY u.full_name,u.id
                """,bill));
        return result;
    }
}
