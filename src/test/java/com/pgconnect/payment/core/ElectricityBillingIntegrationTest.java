package com.pgconnect.payment.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pgconnect.payment.gateway.RazorpayClient;
import com.pgconnect.payment.service.StripePaymentProcessor;
import com.stripe.model.PaymentIntent;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.sql.init.mode=never","spring.jpa.defer-datasource-initialization=false",
        "operations.jobs-enabled=false","marketplace.jobs-enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@EnabledIfEnvironmentVariable(named="PGCONNECT_INTEGRATION_TESTS",matches="true")
@Transactional
class ElectricityBillingIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired ElectricityAccessController access;
    @Autowired ElectricityBillingController billing;
    @Autowired OwnerLedger ledger;
    @Autowired MarketplaceService marketplace;
    @Autowired StripePaymentProcessor stripeProcessor;
    @Autowired EntityManager entityManager;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MockMvc mvc;
    @MockitoBean RazorpayClient gateway;

    record Fixture(UUID ownerUser,UUID owner,UUID property,UUID room,UUID tenant,UUID booking) {}

    UUID user(String phone) {
        return jdbc.queryForObject("INSERT INTO users(full_name,phone_number) VALUES ('Test user',?) RETURNING id",UUID.class,phone);
    }

    Fixture fixture() {
        UUID ownerUser=user(null), tenant=user(null);
        UUID owner=jdbc.queryForObject("INSERT INTO owner_profiles(user_id,display_name) VALUES (?,'Owner') RETURNING id",UUID.class,ownerUser);
        UUID property=jdbc.queryForObject("""
                INSERT INTO properties(owner_id,name,address,area,city) VALUES (?,'PG','Address','Area','City') RETURNING id
                """,UUID.class,owner);
        UUID room=jdbc.queryForObject("INSERT INTO rooms(property_id,name,monthly_rent) VALUES (?,'101',1000) RETURNING id",UUID.class,property);
        UUID bed=jdbc.queryForObject("INSERT INTO beds(room_id,label) VALUES (?,'A') RETURNING id",UUID.class,room);
        UUID booking=jdbc.queryForObject("""
                INSERT INTO bookings(tenant_user_id,bed_id,status) VALUES (?,?,'APPROVED') RETURNING id
                """,UUID.class,tenant,bed);
        return new Fixture(ownerUser,owner,property,room,tenant,booking);
    }

    ElectricityBillingController.BillInput input(Fixture f, BigDecimal amount, Integer version) {
        return new ElectricityBillingController.BillInput(f.room,LocalDate.of(2026,2,1),LocalDate.of(2026,3,5),
                "MANUAL",amount,null,null,null,List.of(new ElectricityBillingController.OccupancyInput(
                f.booking,LocalDate.of(2026,2,1),LocalDate.of(2026,2,28))),
                Map.of(f.tenant,amount),true,version);
    }

    @Test
    void ownerPublishesAndEditsAtomicallyAndElectricityDoesNotIncurRentCommission() {
        Fixture f=fixture();
        Map<String,Object> bill=billing.create(f.ownerUser,input(f,new BigDecimal("100.01"),null));
        UUID billId=(UUID)bill.get("id");
        UUID firstInvoice=jdbc.queryForObject("SELECT invoice_id FROM electricity_allocations WHERE bill_id=?",UUID.class,billId);
        assertEquals("ELECTRICITY",jdbc.queryForObject("SELECT invoice_type FROM rent_invoices WHERE id=?",String.class,firstInvoice));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id=? AND kind='ELECTRICITY'",Integer.class,f.tenant));
        billing.edit(f.ownerUser,billId,input(f,new BigDecimal("120.00"),1));
        assertEquals("VOID",jdbc.queryForObject("SELECT status FROM rent_invoices WHERE id=?",String.class,firstInvoice));
        assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM electricity_bill_revisions WHERE bill_id=?",Integer.class,billId));
        UUID current=jdbc.queryForObject("SELECT invoice_id FROM electricity_allocations WHERE bill_id=?",UUID.class,billId);
        ledger.invoice(f.owner,"eb-payment",new BigDecimal("120.00"),current);
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_ledger WHERE owner_id=? AND kind='RENT_COMMISSION'",Integer.class,f.owner));
        assertEquals("ELECTRICITY_RECEIVED",jdbc.queryForObject("SELECT kind FROM owner_ledger WHERE event_key='rent:eb-payment'",String.class));
    }

    @Test
    void invitationRequiresAcceptanceAndRevocationRemovesAccess() {
        Fixture f=fixture();
        UUID colleague=user("+919111111111");
        UUID stranger=user("+919222222222");
        UUID invite=(UUID)access.invite(f.ownerUser,f.property,new ElectricityAccessController.InviteInput("+919111111111")).get("id");
        assertThrows(ResponseStatusException.class,()->access.rooms(colleague,f.property));
        assertThrows(ResponseStatusException.class,()->access.accept(stranger,invite));
        access.accept(colleague,invite);
        assertEquals(1,access.rooms(colleague,f.property).size());
        UUID bill=(UUID)billing.create(colleague,input(f,new BigDecimal("100.00"),null)).get("id");
        access.revoke(f.ownerUser,f.property,invite);
        assertThrows(ResponseStatusException.class,()->access.rooms(colleague,f.property));
        assertThrows(ResponseStatusException.class,()->billing.details(colleague,bill));
    }

    @Test
    void paymentSessionPreventsEditing() {
        Fixture f=fixture();
        UUID bill=(UUID)billing.create(f.ownerUser,input(f,new BigDecimal("100.00"),null)).get("id");
        UUID invoice=jdbc.queryForObject("SELECT invoice_id FROM electricity_allocations WHERE bill_id=?",UUID.class,bill);
        jdbc.update("""
                INSERT INTO marketplace_checkouts(id,customer_id,invoice_id,idempotency_key,amount,status)
                VALUES (?,?,?,?,100,'OPEN')
                """,UUID.randomUUID(),f.tenant,invoice,UUID.randomUUID().toString());
        assertEquals(409,assertThrows(ResponseStatusException.class,
                ()->billing.edit(f.ownerUser,bill,input(f,new BigDecimal("120.00"),1))).getStatusCode().value());
    }

    @Test
    void rejectsUnlinkedWalkInOccupancy() {
        Fixture f=fixture();
        UUID bed=jdbc.queryForObject("INSERT INTO beds(room_id,label) VALUES (?,'B') RETURNING id",UUID.class,f.room);
        UUID booking=jdbc.queryForObject("""
                INSERT INTO bookings(bed_id,status,booking_source,resident_name,resident_phone)
                VALUES (?,'APPROVED','WALK_IN','Walk-in','+919000000000') RETURNING id
                """,UUID.class,bed);
        var bill=new ElectricityBillingController.BillInput(f.room,LocalDate.of(2026,2,1),LocalDate.of(2026,3,5),
                "MANUAL",new BigDecimal("100"),null,null,null,List.of(
                new ElectricityBillingController.OccupancyInput(booking,LocalDate.of(2026,2,1),LocalDate.of(2026,2,28))),
                null,false,null);
        assertEquals(409,assertThrows(ResponseStatusException.class,()->billing.preview(f.ownerUser,bill)).getStatusCode().value());
    }

    @Test
    void meterCalculationRoundsTheRoomTotalToPaise() {
        Fixture f=fixture();
        var bill=new ElectricityBillingController.BillInput(f.room,LocalDate.of(2026,2,1),LocalDate.of(2026,3,5),
                "METER",null,new BigDecimal("10.000"),new BigDecimal("11.000"),new BigDecimal("1.005"),
                List.of(new ElectricityBillingController.OccupancyInput(f.booking,
                        LocalDate.of(2026,2,1),LocalDate.of(2026,2,28))),null,false,null);
        assertEquals(new BigDecimal("1.01"),billing.preview(f.ownerUser,bill).get("totalAmount"));
    }

    @Test
    void stripeElectricityPaymentDoesNotChargeRentCommission() {
        Fixture f=fixture();
        UUID bill=(UUID)billing.create(f.ownerUser,input(f,new BigDecimal("100.00"),null)).get("id");
        UUID invoice=jdbc.queryForObject("SELECT invoice_id FROM electricity_allocations WHERE bill_id=?",UUID.class,bill);
        UUID order=UUID.randomUUID();
        String reference="EB-TEST-"+order;
        String gatewayId="pi_"+order;
        jdbc.update("""
                INSERT INTO payment_orders(id,order_reference,rent_invoice_id,payer_user_id,owner_id,gateway,
                  gateway_order_id,amount,status,idempotency_key)
                VALUES (?,?,?,?,?,'STRIPE',?,100,'ACTIVE',?)
                """,order,reference,invoice,f.tenant,f.owner,gatewayId,UUID.randomUUID().toString());
        PaymentIntent intent=new PaymentIntent();
        intent.setId(gatewayId); intent.setLivemode(false); intent.setStatus("succeeded");
        intent.setCurrency("inr"); intent.setAmountReceived(10000L);
        intent.setMetadata(Map.of("order_id",reference,"customer_id",f.tenant.toString()));
        stripeProcessor.applySucceeded(intent);
        entityManager.flush();
        assertEquals("PAID",jdbc.queryForObject("SELECT status FROM rent_invoices WHERE id=?",String.class,invoice));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_ledger WHERE owner_id=? AND kind='RENT_COMMISSION'",Integer.class,f.owner));
        assertEquals("ELECTRICITY_RECEIVED",jdbc.queryForObject(
                "SELECT kind FROM owner_ledger WHERE event_key=?",String.class,"rent:"+gatewayId));
    }

    @Test
    void razorpayElectricityPaymentAndRefundDoNotChargeRentCommission() {
        Fixture f=fixture();
        UUID bill=(UUID)billing.create(f.ownerUser,input(f,new BigDecimal("100.00"),null)).get("id");
        UUID invoice=jdbc.queryForObject("SELECT invoice_id FROM electricity_allocations WHERE bill_id=?",UUID.class,bill);
        when(gateway.enabled()).thenReturn(true);
        when(gateway.keyId()).thenReturn("rzp_test_mock");
        when(gateway.createOrder(any(UUID.class),any(BigDecimal.class))).thenAnswer(call->json.valueToTree(Map.of(
                "id","order_"+call.getArgument(0),"receipt",call.getArgument(0).toString(),
                "currency","INR","amount",((BigDecimal)call.getArgument(1)).movePointRight(2).longValueExact())));
        when(gateway.refund(anyString(),any(UUID.class),any(BigDecimal.class))).thenAnswer(call->json.valueToTree(Map.of(
                "id","rfnd_"+call.getArgument(1),"payment_id",call.getArgument(0),
                "amount",((BigDecimal)call.getArgument(2)).movePointRight(2).longValueExact(),"status","processed")));
        Map<String,Object> checkout=marketplace.startRent(f.tenant,new MarketplaceService.RentInput(invoice,"eb-payment"));
        when(gateway.payments(checkout.get("gatewayOrderId").toString())).thenReturn(json.createArrayNode().add(json.valueToTree(Map.of(
                "id","pay_eb","order_id",checkout.get("gatewayOrderId"),"currency","INR","amount",10000,"status","captured"))));
        marketplace.reconcile((UUID)checkout.get("id"));
        assertEquals("PAID",jdbc.queryForObject("SELECT status FROM rent_invoices WHERE id=?",String.class,invoice));
        marketplace.ownerRefund(f.owner,(UUID)checkout.get("id"),
                new MarketplaceService.RefundInput(new BigDecimal("20.00"),"Correction"));
        assertEquals(new BigDecimal("0.00"),jdbc.queryForObject(
                "SELECT commission_return FROM marketplace_refunds WHERE checkout_id=?",BigDecimal.class,checkout.get("id")));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_ledger WHERE owner_id=? AND kind='RENT_COMMISSION'",Integer.class,f.owner));
    }

    @Test
    void electricityRemindersAreScheduledOnceAndNotLabelledAsRent() {
        Fixture f=fixture();
        LocalDate today=LocalDate.now(MarketplacePolicy.ZONE);
        var base=input(f,new BigDecimal("100.00"),null);
        var dueToday=new ElectricityBillingController.BillInput(base.roomId(),base.billingMonth(),today,base.mode(),
                base.totalAmount(),null,null,null,base.occupancies(),base.shares(),true,null);
        billing.create(f.ownerUser,dueToday);
        var job=new OperationsJobs(jdbc,null,transactions);
        job.reminders(); job.reminders();
        assertEquals(1,jdbc.queryForObject("""
                SELECT count(*) FROM notifications WHERE user_id=? AND event_key LIKE 'electricity-reminder:%'
                """,Integer.class,f.tenant));
        assertEquals(0,jdbc.queryForObject("""
                SELECT count(*) FROM notifications WHERE user_id=? AND kind='RENT'
                """,Integer.class,f.tenant));
    }

    @Test
    void billCanBePublishedOverHttpAndOnlyItsResidentCanViewIt() throws Exception {
        Fixture f=fixture();
        UUID other=user(null);
        String ownerToken=UUID.randomUUID().toString(), residentToken=UUID.randomUUID().toString(), otherToken=UUID.randomUUID().toString();
        for (var entry : Map.of(ownerToken,f.ownerUser,residentToken,f.tenant,otherToken,other).entrySet())
            jdbc.update("INSERT INTO auth_sessions(token_hash,user_id,expires_at) VALUES (?,?,now()+interval '1 hour')",
                    Tokens.hash(entry.getKey()),entry.getValue());
        var body=Map.of("roomId",f.room.toString(),"billingMonth","2026-02-01","dueDate","2026-03-05",
                "mode","MANUAL","totalAmount","100.00","occupancies",List.of(
                        Map.of("bookingId",f.booking.toString(),"from","2026-02-01","through","2026-02-28")),
                "shares",Map.of(f.tenant.toString(),"100.00"),"rosterConfirmed",true);
        mvc.perform(post("/api/v1/electricity/bills").header("Authorization","Bearer "+ownerToken)
                .contentType("application/json").content(json.writeValueAsString(body))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/electricity/my-bills").header("Authorization","Bearer "+residentToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].myShare").value(100.00));
        mvc.perform(get("/api/v1/electricity/my-bills").header("Authorization","Bearer "+otherToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get("/api/v1/electricity/properties/"+f.property+"/bills").header("Authorization","Bearer "+otherToken))
                .andExpect(status().isForbidden());
    }
}
