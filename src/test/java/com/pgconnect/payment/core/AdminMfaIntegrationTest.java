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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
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
class AdminMfaIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired AdminMfaService mfa;
    @MockitoBean FirebaseAuth auth;
    @MockitoBean FirebaseIdentity firebase;
    UUID admin;
    final String setup="a".repeat(64);

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry registry) {
        registry.add("ADMIN_MFA_KEY_FILE",TestOwnerDocumentKey::file);
    }

    @BeforeEach
    void users() {
        admin=jdbc.queryForObject("""
                INSERT INTO users(full_name,phone_number,firebase_uid,is_admin)
                VALUES ('Admin','+919700000001','mfa-admin',true) RETURNING id
                """,UUID.class);
        jdbc.update("""
                INSERT INTO users(full_name,phone_number,firebase_uid,is_admin)
                VALUES ('Customer','+919700000002','mfa-customer',false)
                """);
        when(firebase.verify("admin")).thenReturn(new FirebaseIdentity.Identity("mfa-admin","+919700000001",1000));
        when(firebase.verify("reauth")).thenReturn(new FirebaseIdentity.Identity("mfa-admin","+919700000001",2000));
        when(firebase.verify("no-time")).thenReturn(new FirebaseIdentity.Identity("mfa-admin","+919700000001",0));
        when(firebase.verify("customer")).thenReturn(new FirebaseIdentity.Identity("mfa-customer","+919700000002",1000));
    }

    void provision() {
        jdbc.update("""
                INSERT INTO admin_mfa(user_id,enrollment_code_hash,enrollment_expires_at)
                VALUES (?,?,now()+interval '15 minutes')
                """,admin,Tokens.hash(setup));
    }

    String request(String path,String token,String code,int expected) throws Exception {
        return mvc.perform(post(path).header("Authorization","Bearer "+token).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of("code",code))))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
    }

    String start() throws Exception {
        return json.readTree(request("/api/v1/admin-mfa/enrollment","admin",setup,200)).get("secret").asText();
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
    void enrollmentRequiresAdminAndValidUnusedOperatorCode() throws Exception {
        mvc.perform(get("/api/v1/admin-mfa/status")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/admin-mfa/status").header("Authorization","Bearer customer")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/owner-applications").header("Authorization","Bearer admin")).andExpect(status().isForbidden());
        provision();
        request("/api/v1/admin-mfa/enrollment","no-time",setup,401);
        request("/api/v1/admin-mfa/enrollment","customer",setup,403);
        request("/api/v1/admin-mfa/enrollment","admin","b".repeat(64),400);
        String secret=start();
        assertNotNull(secret);
        assertNotNull(jdbc.queryForObject("SELECT secret_encrypted FROM admin_mfa WHERE user_id=?",byte[].class,admin));
        assertNull(jdbc.queryForObject("SELECT enrollment_code_hash FROM admin_mfa WHERE user_id=?",String.class,admin));
        request("/api/v1/admin-mfa/enrollment","admin",setup,403);
        mvc.perform(get("/api/v1/admin-mfa/status").header("Authorization","Bearer admin"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.pending").value(true)).andExpect(jsonPath("$.enrolled").value(false));
    }

    @Test
    void sessionsRequireValidTotpAreBoundAndRevokedOnLogout() throws Exception {
        provision();
        String secret=start();
        String code=otp(secret,0);
        String body=request("/api/v1/admin-mfa/enrollment/confirm","admin",code,200);
        String session=json.readTree(body).get("adminSession").asText();
        assertEquals(43,session.length());
        mvc.perform(get("/api/v1/admin/owner-applications").header("Authorization","Bearer admin")
                .header("X-Admin-Session",session)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/admin/owner-applications").header("Authorization","Bearer reauth")
                .header("X-Admin-Session",session)).andExpect(status().isForbidden());
        request("/api/v1/admin-mfa/verify","admin",code,400);
        jdbc.update("UPDATE admin_mfa SET last_used_step=-1 WHERE user_id=?",admin);
        String verified=request("/api/v1/admin-mfa/verify","admin",otp(secret,0),200);
        assertEquals(43,json.readTree(verified).get("adminSession").asText().length());
        jdbc.update("UPDATE admin_mfa_sessions SET expires_at=now()-interval '1 second' WHERE user_id=?",admin);
        mvc.perform(get("/api/v1/admin/owner-applications").header("Authorization","Bearer admin")
                .header("X-Admin-Session",session)).andExpect(status().isForbidden());
        jdbc.update("UPDATE admin_mfa_sessions SET expires_at=now()+interval '1 hour' WHERE user_id=?",admin);
        mvc.perform(post("/api/v1/auth/logout").header("Authorization","Bearer admin")).andExpect(status().isOk());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM admin_mfa_sessions WHERE user_id=?",Integer.class,admin));
        verify(firebase).revoke("mfa-admin");
    }

    @Test
    void expiryLockoutAndTamperedSecretsFailClosed() throws Exception {
        provision();
        jdbc.update("UPDATE admin_mfa SET enrollment_expires_at=now()-interval '1 second' WHERE user_id=?",admin);
        request("/api/v1/admin-mfa/enrollment","admin",setup,403);
        jdbc.update("UPDATE admin_mfa SET enrollment_expires_at=now()+interval '15 minutes' WHERE user_id=?",admin);
        String secret=start();
        String invalid=wrongOtp(secret);
        for (int i=0;i<4;i++) request("/api/v1/admin-mfa/enrollment/confirm","admin",invalid,400);
        request("/api/v1/admin-mfa/enrollment/confirm","admin",invalid,429);
        request("/api/v1/admin-mfa/enrollment/confirm","admin",otp(secret,0),429);
        jdbc.update("UPDATE admin_mfa SET locked_until=now()-interval '1 second' WHERE user_id=?",admin);
        request("/api/v1/admin-mfa/enrollment/confirm","admin",invalid,400);
        assertEquals(1,jdbc.queryForObject("SELECT failed_attempts FROM admin_mfa WHERE user_id=?",Integer.class,admin));
        jdbc.update("UPDATE admin_mfa SET secret_encrypted=decode('0000000000000000000000000000000000000000000000000000000000','hex') WHERE user_id=?",admin);
        request("/api/v1/admin-mfa/enrollment/confirm","admin",otp(secret,0),503);
    }

    @Test
    void approvedAccountDeletionRemovesAuthenticatorAndSessions() throws Exception {
        UUID target=jdbc.queryForObject("""
                INSERT INTO users(full_name,phone_number,firebase_uid,is_admin)
                VALUES ('Other admin','+919700000003','mfa-delete',true) RETURNING id
                """,UUID.class);
        jdbc.update("INSERT INTO admin_mfa(user_id,secret_encrypted,confirmed) VALUES (?,decode('00','hex'),true)",target);
        jdbc.update("""
                INSERT INTO admin_mfa_sessions(token_hash,user_id,firebase_auth_time,expires_at)
                VALUES (?,?,1000,now()+interval '1 hour'),(?,?,1000,now()+interval '1 hour')
                """,Tokens.hash("x".repeat(43)),admin,Tokens.hash("y".repeat(43)),target);
        UUID request=jdbc.queryForObject("""
                INSERT INTO account_deletion_requests(user_id,reason) VALUES (?,'test') RETURNING id
                """,UUID.class,target);
        mvc.perform(post("/api/v1/admin/account-deletions/"+request+"/review")
                        .header("Authorization","Bearer admin").header("X-Admin-Session","x".repeat(43))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"APPROVE\",\"note\":\"test\"}"))
                .andExpect(status().isOk());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM admin_mfa WHERE user_id=?",Integer.class,target));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM admin_mfa_sessions WHERE user_id=?",Integer.class,target));
        verify(firebase).disable("mfa-delete");
    }

    @Test
    void ownerMfaRecoveryRequiresAdminMfaAndIdentityConfirmation() throws Exception {
        String body="{\"phone\":\"+919700000002\"}";
        UUID customer=jdbc.queryForObject("SELECT id FROM users WHERE firebase_uid='mfa-customer'",UUID.class);
        jdbc.update("INSERT INTO owner_profiles(user_id,display_name) VALUES (?,'Owner')",customer);
        jdbc.update("INSERT INTO owner_mfa(user_id,secret_encrypted,confirmed) VALUES (?,decode('00','hex'),true)",customer);
        jdbc.update("INSERT INTO owner_mfa_sessions(token_hash,user_id,firebase_auth_time,expires_at) VALUES (?,?,1000,now()+interval '1 hour')",
                Tokens.hash("y".repeat(43)),customer);
        String path="/api/v1/admin/owner-mfa/"+customer+"/reset";
        mvc.perform(post("/api/v1/admin/owner-mfa/lookup").header("Authorization","Bearer admin")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        mvc.perform(post(path).header("Authorization","Bearer admin").contentType(MediaType.APPLICATION_JSON)
                .content("{\"identityVerified\":true}")).andExpect(status().isForbidden());
        jdbc.update("""
                INSERT INTO admin_mfa_sessions(token_hash,user_id,firebase_auth_time,expires_at)
                VALUES (?,?,1000,now()+interval '1 hour')
                """,Tokens.hash("x".repeat(43)),admin);
        mvc.perform(post("/api/v1/admin/owner-mfa/lookup").header("Authorization","Bearer admin")
                .header("X-Admin-Session","x".repeat(43)).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.isOwner").value(true));
        mvc.perform(post(path).header("Authorization","Bearer admin").header("X-Admin-Session","x".repeat(43))
                .contentType(MediaType.APPLICATION_JSON).content("{\"identityVerified\":false}")).andExpect(status().isBadRequest());
        mvc.perform(post(path).header("Authorization","Bearer admin").header("X-Admin-Session","x".repeat(43))
                .contentType(MediaType.APPLICATION_JSON).content("{\"identityVerified\":true}")).andExpect(status().isOk());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_mfa WHERE user_id=?",Integer.class,customer));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_mfa_sessions WHERE user_id=?",Integer.class,customer));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM admin_audit WHERE action='OWNER_MFA_RESET' AND resource_id=?",Integer.class,customer));
    }

    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void concurrentConfirmationCannotReuseCode() throws Exception {
        var executor=Executors.newFixedThreadPool(2);
        try {
            provision();
            String secret=mfa.begin(admin,setup).get("secret").toString();
            String code=otp(secret,0);
            var start=new CountDownLatch(1);
            var tasks=java.util.stream.IntStream.range(0,2).mapToObj(i -> executor.submit(() -> {
                start.await();
                try {
                    mfa.verify(admin,code,1000,true);
                    return 200;
                } catch (ResponseStatusException e) {
                    return e.getStatusCode().value();
                }
            })).toList();
            start.countDown();
            var results=java.util.Set.of(tasks.get(0).get(10,TimeUnit.SECONDS),tasks.get(1).get(10,TimeUnit.SECONDS));
            assertEquals(java.util.Set.of(200,409),results);
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM admin_mfa_sessions WHERE user_id=?",Integer.class,admin));
        } finally {
            executor.shutdownNow();
            jdbc.update("DELETE FROM users WHERE firebase_uid IN ('mfa-admin','mfa-customer')");
        }
    }
}
