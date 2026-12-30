package com.pgconnect.payment.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.auth.FirebaseAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={
        "pgconnect.firebase.enabled=true",
        "PGCONNECT_LOCAL_FIREBASE_DOCUMENT_TESTS=true",
        "server.address=127.0.0.1",
        "spring.servlet.multipart.file-size-threshold=11MB"
})
@AutoConfigureMockMvc
@Transactional
@EnabledIfEnvironmentVariable(named="PGCONNECT_INTEGRATION_TESTS",matches="true")
class OwnerFirebaseDocumentIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @MockitoBean FirebaseAuth auth;
    @MockitoBean FirebaseIdentity firebase;
    @MockitoBean OwnerDocumentScanner scanner;

    @DynamicPropertySource
    static void key(DynamicPropertyRegistry registry) { registry.add("OWNER_DOCUMENT_KEY_FILE",TestOwnerDocumentKey::file); }

    @Test
    void fictionalApplicationIsScannedEncryptedAndApprovedOnlyByVerifiedAdmin() throws Exception {
        UUID user=jdbc.queryForObject("""
                INSERT INTO users(full_name,phone_number,firebase_uid) VALUES ('Applicant','+919700000021','doc-applicant') RETURNING id
                """,UUID.class);
        UUID admin=jdbc.queryForObject("""
                INSERT INTO users(full_name,phone_number,firebase_uid,is_admin) VALUES ('Admin','+919700000022','doc-admin',true) RETURNING id
                """,UUID.class);
        when(firebase.verify("applicant")).thenReturn(new FirebaseIdentity.Identity("doc-applicant","+919700000021",1000));
        when(firebase.verify("admin")).thenReturn(new FirebaseIdentity.Identity("doc-admin","+919700000022",1000));
        String adminSession="x".repeat(43);
        jdbc.update("INSERT INTO admin_mfa_sessions(token_hash,user_id,firebase_auth_time,expires_at) VALUES (?,?,1000,now()+interval '1 hour')",
                Tokens.hash(adminSession),admin);
        var image=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_RGB),"png",image);
        byte[] bytes=image.toByteArray();
        String response=mvc.perform(multipart("/api/v1/owner-applications")
                .file(new MockMultipartFile("businessDocument","business.png","image/png",bytes))
                .file(new MockMultipartFile("authorityDocument","authority.png","image/png",bytes))
                .param("displayName","Owner").param("propertyName","PG").param("propertyAddress","Address")
                .param("businessType","TRADE_LICENCE").param("authorityType","LEASE")
                .header("Authorization","Bearer applicant")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID id=UUID.fromString(json.readTree(response).get("id").asText());
        verify(scanner,times(2)).scan(any(byte[].class));
        var encrypted=jdbc.queryForList("SELECT content FROM owner_verification_documents WHERE application_id=?",byte[].class,id);
        assertEquals(2,encrypted.size());
        assertFalse(java.util.Arrays.equals(bytes,encrypted.get(0)));
        String path="/api/v1/admin/owner-applications/"+id+"/approve";
        mvc.perform(post(path).header("Authorization","Bearer admin")).andExpect(status().isForbidden());
        mvc.perform(post(path).header("Authorization","Bearer admin").header("X-Admin-Session",adminSession))
                .andExpect(status().isOk());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM owner_profiles WHERE user_id=?",Integer.class,user));
    }
}
