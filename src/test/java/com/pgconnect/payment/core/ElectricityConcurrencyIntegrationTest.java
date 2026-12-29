package com.pgconnect.payment.core;

import com.pgconnect.payment.service.PaymentOrderReservation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.sql.init.mode=never","spring.jpa.defer-datasource-initialization=false",
        "operations.jobs-enabled=false","marketplace.jobs-enabled=false"})
@ActiveProfiles("dev")
@EnabledIfEnvironmentVariable(named="PGCONNECT_INTEGRATION_TESTS",matches="true")
class ElectricityConcurrencyIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired ElectricityBillingController billing;
    @Autowired PaymentOrderReservation reservations;

    record Fixture(UUID owner,UUID tenant,UUID room,UUID booking) {}
    Fixture fixture() {
        UUID owner=jdbc.queryForObject("INSERT INTO users(full_name) VALUES ('Owner') RETURNING id",UUID.class);
        UUID tenant=jdbc.queryForObject("INSERT INTO users(full_name) VALUES ('Tenant') RETURNING id",UUID.class);
        UUID profile=jdbc.queryForObject("INSERT INTO owner_profiles(user_id,display_name) VALUES (?,'Owner') RETURNING id",UUID.class,owner);
        UUID property=jdbc.queryForObject("""
                INSERT INTO properties(owner_id,name,address,area,city) VALUES (?,'PG','Address','Area','City') RETURNING id
                """,UUID.class,profile);
        UUID room=jdbc.queryForObject("INSERT INTO rooms(property_id,name,monthly_rent) VALUES (?,'Room',1000) RETURNING id",UUID.class,property);
        UUID bed=jdbc.queryForObject("INSERT INTO beds(room_id,label) VALUES (?,'A') RETURNING id",UUID.class,room);
        UUID booking=jdbc.queryForObject("INSERT INTO bookings(tenant_user_id,bed_id,status) VALUES (?,?,'APPROVED') RETURNING id",UUID.class,tenant,bed);
        return new Fixture(owner,tenant,room,booking);
    }
    ElectricityBillingController.BillInput input(Fixture f, String amount, Integer version) {
        BigDecimal value=new BigDecimal(amount);
        return new ElectricityBillingController.BillInput(f.room,LocalDate.of(2026,2,1),LocalDate.of(2026,3,1),
                "MANUAL",value,null,null,null,List.of(new ElectricityBillingController.OccupancyInput(
                f.booking,LocalDate.of(2026,2,1),LocalDate.of(2026,2,28))),Map.of(f.tenant,value),true,version);
    }

    @Test
    void concurrentPublishingCreatesOnlyOneBillAndInvoice() throws Exception {
        Fixture f=fixture();
        CountDownLatch start=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->{ start.await(); try { billing.create(f.owner,input(f,"100.00",null)); return true; }
                catch (ResponseStatusException e) { assertEquals(409,e.getStatusCode().value()); return false; } });
            var second=pool.submit(()->{ start.await(); try { billing.create(f.owner,input(f,"100.00",null)); return true; }
                catch (ResponseStatusException e) { assertEquals(409,e.getStatusCode().value()); return false; } });
            start.countDown();
            assertNotEquals(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS));
        }
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM electricity_bills WHERE room_id=?",Integer.class,f.room));
        assertEquals(1,jdbc.queryForObject("""
                SELECT count(*) FROM electricity_allocations a JOIN electricity_bills b ON b.id=a.bill_id WHERE b.room_id=?
                """,Integer.class,f.room));
    }

    @Test
    void correctionAndPaymentReservationCannotBothSucceed() throws Exception {
        Fixture f=fixture();
        UUID bill=(UUID)billing.create(f.owner,input(f,"100.00",null)).get("id");
        UUID invoice=jdbc.queryForObject("SELECT invoice_id FROM electricity_allocations WHERE bill_id=?",UUID.class,bill);
        CountDownLatch start=new CountDownLatch(1);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var edit=pool.submit(()->{ start.await(); try { billing.edit(f.owner,bill,input(f,"120.00",1)); return true; }
                catch (ResponseStatusException e) { assertEquals(409,e.getStatusCode().value()); return false; } });
            var payment=pool.submit(()->{ start.await(); try {
                reservations.reserve(invoice,f.tenant,new BigDecimal("100.00"),UUID.randomUUID().toString()); return true;
            } catch (IllegalStateException e) { return false; } });
            start.countDown();
            assertNotEquals(edit.get(15,TimeUnit.SECONDS),payment.get(15,TimeUnit.SECONDS));
        }
    }
}
