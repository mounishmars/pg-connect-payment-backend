package com.pgconnect.payment.core;

import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.auth.FirebaseAuth;
import org.apache.commons.codec.binary.Base32;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.spec.SecretKeySpec;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties="pgconnect.firebase.enabled=true")
@AutoConfigureMockMvc
@Transactional
@EnabledIfEnvironmentVariable(named="PGCONNECT_INTEGRATION_TESTS",matches="true")
class OwnerMfaIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired OwnerMfaService mfa;
    @MockitoBean FirebaseAuth auth;
    @MockitoBean FirebaseIdentity firebase;
    UUID owner;
    long authTime;

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry registry) { registry.add("OWNER_MFA_KEY_FILE",TestOwnerDocumentKey::file); }

    @BeforeEach
    void users() {
        owner=jdbc.queryForObject("""
                INSERT INTO users(full_name,phone_number,firebase_uid) VALUES ('Owner','+919700000011','owner-mfa-user') RETURNING id
                """,UUID.class);
        jdbc.update("INSERT INTO owner_profiles(user_id,display_name) VALUES (?,'Owner')",owner);
        jdbc.update("INSERT INTO users(full_name,phone_number,firebase_uid) VALUES ('Customer','+919700000012','owner-mfa-customer')");
        authTime=Instant.now().getEpochSecond();
        when(firebase.verify("owner")).thenReturn(new FirebaseIdentity.Identity("owner-mfa-user","+919700000011",authTime));
        when(firebase.verify("reauth")).thenReturn(new FirebaseIdentity.Identity("owner-mfa-user","+919700000011",authTime-1));
        when(firebase.verify("stale")).thenReturn(new FirebaseIdentity.Identity("owner-mfa-user","+919700000011",authTime-600));
        when(firebase.verify("customer")).thenReturn(new FirebaseIdentity.Identity("owner-mfa-customer","+919700000012",authTime));
    }

    String request(String path,String token,String code,int expected) throws Exception {
        var request=post(path).header("Authorization","Bearer "+token);
        if (code!=null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("code",code)));
        return mvc.perform(request).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
    }

    String start() throws Exception {
        return json.readTree(request("/api/v1/owner-mfa/enrollment","owner",null,200)).get("secret").asText();
    }

    String otp(String secret,long offset) throws Exception {
        var generator=new TimeBasedOneTimePasswordGenerator();
        return generator.generateOneTimePasswordString(
                new SecretKeySpec(new Base32().decode(secret),generator.getAlgorithm()),
                Instant.ofEpochSecond((Instant.now().getEpochSecond()/30+offset)*30));
    }

    String wrongOtp(String secret) throws Exception {
        for (int i=0;i<100;i++) {
            String code=String.format("%06d",i);
            if (!code.equals(otp(secret,-1)) && !code.equals(otp(secret,0)) && !code.equals(otp(secret,1))) return code;
        }
        throw new AssertionError("Could not select an invalid code");
    }

    @Test
    void approvedOwnersSelfEnrollAndSessionsAreBoundExpiredAndRevoked() throws Exception {
        mvc.perform(get("/api/v1/owner-mfa/status")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/owner-mfa/status").header("Authorization","Bearer customer")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/owner/dashboard").header("Authorization","Bearer owner")).andExpect(status().isForbidden());
        request("/api/v1/owner-mfa/enrollment","stale",null,409);
        String secret=start();
        assertEquals(32,secret.length());
        request("/api/v1/owner-mfa/enrollment","owner",null,409);
        mvc.perform(get("/api/v1/owner-mfa/status").header("Authorization","Bearer owner"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.pending").value(true));
        String code=otp(secret,0);
        String session=json.readTree(request("/api/v1/owner-mfa/enrollment/confirm","owner",code,200)).get("ownerSession").asText();
        mvc.perform(get("/api/v1/owner/dashboard").header("Authorization","Bearer owner").header("X-Owner-Session",session))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/owner/dashboard").header("Authorization","Bearer reauth").header("X-Owner-Session",session))
                .andExpect(status().isForbidden());
        request("/api/v1/owner-mfa/verify","owner",code,400);
        jdbc.update("UPDATE owner_mfa_sessions SET expires_at=now()-interval '1 second' WHERE user_id=?",owner);
        mvc.perform(get("/api/v1/owner/dashboard").header("Authorization","Bearer owner").header("X-Owner-Session",session))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE owner_mfa_sessions SET expires_at=now()+interval '1 hour' WHERE user_id=?",owner);
        mvc.perform(post("/api/v1/auth/logout").header("Authorization","Bearer owner")).andExpect(status().isOk());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_mfa_sessions WHERE user_id=?",Integer.class,owner));
        verify(firebase).revoke("owner-mfa-user");
    }

    @Test
    void invalidCodesLockAndTamperedSecretsFailClosed() throws Exception {
        String secret=start(), invalid=wrongOtp(secret);
        for (int i=0;i<4;i++) request("/api/v1/owner-mfa/enrollment/confirm","owner",invalid,400);
        request("/api/v1/owner-mfa/enrollment/confirm","owner",invalid,429);
        request("/api/v1/owner-mfa/enrollment/confirm","owner",otp(secret,0),429);
        jdbc.update("UPDATE owner_mfa SET locked_until=now()-interval '1 second' WHERE user_id=?",owner);
        request("/api/v1/owner-mfa/enrollment/confirm","owner",invalid,400);
        assertEquals(1,jdbc.queryForObject("SELECT failed_attempts FROM owner_mfa WHERE user_id=?",Integer.class,owner));
        jdbc.update("UPDATE owner_mfa SET secret_encrypted=decode('0000000000000000000000000000000000000000000000000000000000','hex') WHERE user_id=?",owner);
        request("/api/v1/owner-mfa/enrollment/confirm","owner",otp(secret,0),503);
    }

    @Test
    void electricityCoworkersRemainIndependentOfOwnerMfa() throws Exception {
        UUID ownerProfile=jdbc.queryForObject("SELECT id FROM owner_profiles WHERE user_id=?",UUID.class,owner);
        UUID property=jdbc.queryForObject("""
                INSERT INTO properties(owner_id,name,address,area,city) VALUES (?,'PG','Address','Area','City') RETURNING id
                """,UUID.class,ownerProfile);
        jdbc.update("INSERT INTO rooms(property_id,name,monthly_rent) VALUES (?,'101',1000)",property);
        UUID coworker=jdbc.queryForObject("SELECT id FROM users WHERE firebase_uid='owner-mfa-customer'",UUID.class);
        jdbc.update("INSERT INTO electricity_coworker_invitations(property_id,invitee_user_id,invited_by,status) VALUES (?,?,?,'ACCEPTED')",
                property,coworker,owner);
        String path="/api/v1/electricity/properties/"+property+"/rooms";
        mvc.perform(get(path).header("Authorization","Bearer owner")).andExpect(status().isForbidden());
        mvc.perform(get(path).header("Authorization","Bearer customer")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
        String secret=start();
        String session=json.readTree(request("/api/v1/owner-mfa/enrollment/confirm","owner",otp(secret,0),200))
                .get("ownerSession").asText();
        mvc.perform(get(path).header("Authorization","Bearer owner").header("X-Owner-Session",session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void concurrentConfirmationCannotReuseCode() throws Exception {
        var executor=Executors.newFixedThreadPool(2);
        try {
            String secret=mfa.begin(owner,authTime).get("secret").toString();
            String code=otp(secret,0);
            var start=new CountDownLatch(1);
            var tasks=java.util.stream.IntStream.range(0,2).mapToObj(i -> executor.submit(() -> {
                start.await();
                try { mfa.verify(owner,code,authTime,true); return 200; }
                catch (ResponseStatusException e) { return e.getStatusCode().value(); }
            })).toList();
            start.countDown();
            assertEquals(java.util.Set.of(200,409),
                    java.util.Set.of(tasks.get(0).get(10,TimeUnit.SECONDS),tasks.get(1).get(10,TimeUnit.SECONDS)));
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM owner_mfa_sessions WHERE user_id=?",Integer.class,owner));
        } finally {
            executor.shutdownNow();
            jdbc.update("DELETE FROM owner_profiles WHERE user_id=?",owner);
            jdbc.update("DELETE FROM users WHERE firebase_uid IN ('owner-mfa-user','owner-mfa-customer')");
        }
    }
}
