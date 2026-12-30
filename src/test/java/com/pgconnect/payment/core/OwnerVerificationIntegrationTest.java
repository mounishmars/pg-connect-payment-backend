package com.pgconnect.payment.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.migration.V12__Encrypt_owner_documents;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@Transactional
@EnabledIfEnvironmentVariable(named="PGCONNECT_INTEGRATION_TESTS",matches="true")
class OwnerVerificationIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired OwnerVerificationController verification;
    @MockitoBean OwnerDocumentScanner scanner;

    @DynamicPropertySource
    static void documentProperties(DynamicPropertyRegistry registry) {
        registry.add("OWNER_DOCUMENT_KEY_FILE",TestOwnerDocumentKey::file);
    }

    private JsonNode postJson(String path,String token,Object body) throws Exception {
        var request=post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        if (token!=null) request.header("Authorization","Bearer "+token);
        String response=mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return response.isBlank() ? json.nullNode() : json.readTree(response);
    }

    private JsonNode signIn(String phone) throws Exception {
        String otp=postJson("/api/v1/auth/dev/otp",null,Map.of("phone",phone)).get("code").asText();
        return postJson("/api/v1/auth/dev/verify",null,Map.of("phone",phone,"code",otp,"fullName","Test User"));
    }

    private byte[] image() throws Exception {
        var out=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_RGB),"png",out);
        return out.toByteArray();
    }

    private byte[] pdf() throws Exception {
        var out=new ByteArrayOutputStream();
        try (PDDocument document=new PDDocument()) {
            document.addPage(new PDPage());
            document.save(out);
        }
        return out.toByteArray();
    }

    private MockMultipartHttpServletRequestBuilder application(String token,byte[] business,byte[] authority) {
        var request=multipart("/api/v1/owner-applications")
                .file(new MockMultipartFile("businessDocument","business.png","image/png",business))
                .file(new MockMultipartFile("authorityDocument","authority.pdf","application/pdf",authority));
        request.param("displayName","Test Owner").param("propertyName","Test PG").param("propertyAddress","Test address")
                .param("businessType","TRADE_LICENCE").param("authorityType","LEASE")
                .header("Authorization","Bearer "+token);
        return request;
    }

    private String stageBusiness(String token,byte[] business) throws Exception {
        String response=mvc.perform(multipart("/api/v1/owner-applications/business-document")
                .file(new MockMultipartFile("businessDocument","business.png","image/png",business))
                .param("businessType","TRADE_LICENCE").header("Authorization","Bearer "+token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("id").asText();
    }

    private MockMultipartHttpServletRequestBuilder stagedApplication(String token,String draft,byte[] authority) {
        return multipart("/api/v1/owner-applications")
                .file(new MockMultipartFile("authorityDocument","authority.pdf","application/pdf",authority))
                .param("displayName","Test Owner").param("propertyName","Test PG").param("propertyAddress","Test address")
                .param("businessType","TRADE_LICENCE").param("authorityType","LEASE")
                .param("stagedBusinessDocumentId",draft).header("Authorization","Bearer "+token);
    }

    @Test
    void stagedBusinessDocumentIsEncryptedScopedAndConsumedOnSuccessfulSubmission() throws Exception {
        JsonNode applicant=signIn("+919100100081"), other=signIn("+919100100082");
        String token=applicant.get("accessToken").asText(), otherToken=other.get("accessToken").asText();
        UUID user=UUID.fromString(applicant.get("userId").asText());
        byte[] business=image();
        String draft=stageBusiness(token,business);
        byte[] stored=jdbc.queryForObject("SELECT content FROM owner_document_drafts WHERE user_id=?",byte[].class,user);
        assertFalse(Arrays.equals(business,stored));
        mvc.perform(stagedApplication(otherToken,draft,pdf())).andExpect(status().isBadRequest());
        mvc.perform(stagedApplication(token,draft,"%PDF-broken".getBytes(StandardCharsets.US_ASCII)))
                .andExpect(status().isBadRequest());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM owner_document_drafts WHERE user_id=?",Integer.class,user));
        String submitted=mvc.perform(stagedApplication(token,draft,pdf())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID applicationId=UUID.fromString(json.readTree(submitted).get("id").asText());
        assertEquals(2,jdbc.queryForObject("SELECT count(*) FROM owner_verification_documents WHERE application_id=?",
                Integer.class,applicationId));
        UUID documentId=jdbc.queryForObject("SELECT id FROM owner_verification_documents WHERE application_id=? AND category='BUSINESS'",
                UUID.class,applicationId);
        jdbc.update("UPDATE users SET is_admin=true WHERE id=?",UUID.fromString(other.get("userId").asText()));
        mvc.perform(get("/api/v1/admin/owner-applications/"+applicationId+"/documents/"+documentId)
                .header("Authorization","Bearer "+otherToken)).andExpect(status().isOk()).andExpect(content().bytes(business));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_document_drafts WHERE user_id=?",Integer.class,user));
        mvc.perform(stagedApplication(token,draft,pdf())).andExpect(status().isBadRequest());
    }

    @Test
    void stagedDocumentsReplaceEarlierDraftsAndExpire() throws Exception {
        JsonNode applicant=signIn("+919100100083");
        String token=applicant.get("accessToken").asText();
        UUID user=UUID.fromString(applicant.get("userId").asText());
        String oldDraft=stageBusiness(token,image());
        String draft=stageBusiness(token,image());
        mvc.perform(stagedApplication(token,oldDraft,pdf())).andExpect(status().isBadRequest());
        jdbc.update("UPDATE owner_document_drafts SET created_at=now()-interval '25 hours' WHERE user_id=?",user);
        mvc.perform(stagedApplication(token,draft,pdf())).andExpect(status().isBadRequest());
        verification.deleteExpiredDrafts();
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_document_drafts WHERE user_id=?",Integer.class,user));
    }

    @Test
    void ownerApplicationsAreOpenButResubmissionHasACooldown() throws Exception {
        JsonNode admin=signIn("+919100100091"), applicant=signIn("+919100100092");
        UUID adminId=UUID.fromString(admin.get("userId").asText()), userId=UUID.fromString(applicant.get("userId").asText());
        String adminToken=admin.get("accessToken").asText(), token=applicant.get("accessToken").asText();
        jdbc.update("UPDATE users SET is_admin=true WHERE id=?",adminId);
        mvc.perform(get("/api/v1/me").header("Authorization","Bearer "+token))
                .andExpect(jsonPath("$.canApplyForOwner").value(true));
        String response=mvc.perform(application(token,image(),pdf())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String id=json.readTree(response).get("id").asText();
        mvc.perform(application(token,image(),pdf())).andExpect(status().isConflict());
        postJson("/api/v1/admin/owner-applications/"+id+"/reject",adminToken,Map.of());
        mvc.perform(application(token,image(),pdf())).andExpect(status().isConflict());
        jdbc.update("UPDATE owner_applications SET updated_at=now()-interval '25 hours' WHERE user_id=?",userId);
        mvc.perform(application(token,image(),pdf())).andExpect(status().isOk());
    }

    @Test
    void documentsAreMandatoryPrivateAndRequiredForNewOwners() throws Exception {
        JsonNode admin=signIn("+919100100001"), applicant=signIn("+919100100002"), other=signIn("+919100100003");
        String adminToken=admin.get("accessToken").asText(), applicantToken=applicant.get("accessToken").asText();
        String otherToken=other.get("accessToken").asText();
        jdbc.update("UPDATE users SET is_admin=true WHERE id=?",UUID.fromString(admin.get("userId").asText()));
        mvc.perform(post("/api/v1/owner-applications").header("Authorization","Bearer "+applicantToken)
                .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"Test\"}"))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(application(applicantToken,new byte[]{1,2,3},pdf())).andExpect(status().isBadRequest());
        mvc.perform(application(applicantToken,image(),"%PDF-broken".getBytes())).andExpect(status().isBadRequest());
        mvc.perform(application(applicantToken,new byte[5*1024*1024+1],pdf())).andExpect(status().isBadRequest());
        byte[] image=image();
        String response=mvc.perform(application(applicantToken,image,pdf())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String id=json.readTree(response).get("id").asText();
        mvc.perform(application(applicantToken,image(),pdf())).andExpect(status().isConflict());
        String documents="/api/v1/admin/owner-applications/"+id+"/documents";
        mvc.perform(get(documents)).andExpect(status().isUnauthorized());
        mvc.perform(get(documents).header("Authorization","Bearer "+applicantToken)).andExpect(status().isForbidden());
        mvc.perform(get(documents).header("Authorization","Bearer "+otherToken)).andExpect(status().isForbidden());
        String list=mvc.perform(get(documents).header("Authorization","Bearer "+adminToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andReturn().getResponse().getContentAsString();
        JsonNode documentList=json.readTree(list);
        String documentId=documentList.get(1).get("id").asText();
        byte[] ciphertext=jdbc.queryForObject("SELECT content FROM owner_verification_documents WHERE id=?",byte[].class,UUID.fromString(documentId));
        assertFalse(Arrays.equals(image,ciphertext));
        jdbc.update("UPDATE owner_verification_documents SET scan_status='UNSCANNED' WHERE id=?",UUID.fromString(documentId));
        mvc.perform(post("/api/v1/admin/owner-applications/"+id+"/approve").header("Authorization","Bearer "+adminToken))
                .andExpect(status().isConflict());
        mvc.perform(get(documents+"/"+documentId).header("Authorization","Bearer "+otherToken)).andExpect(status().isForbidden());
        mvc.perform(get(documents+"/"+documentId).header("Authorization","Bearer "+adminToken))
                .andExpect(status().isOk()).andExpect(content().bytes(image))
                .andExpect(header().string("Cache-Control",org.hamcrest.Matchers.containsString("no-store")));
        byte[] tampered=ciphertext.clone();
        tampered[12]^=1;
        jdbc.update("UPDATE owner_verification_documents SET content=? WHERE id=?",tampered,UUID.fromString(documentId));
        mvc.perform(get(documents+"/"+documentId).header("Authorization","Bearer "+adminToken)).andExpect(status().isServiceUnavailable());
        jdbc.update("UPDATE owner_verification_documents SET content=? WHERE id=?",ciphertext,UUID.fromString(documentId));
        mvc.perform(get("/api/v1/owner/properties").header("Authorization","Bearer "+applicantToken)).andExpect(status().isForbidden());
        postJson("/api/v1/admin/owner-applications/"+id+"/approve",adminToken,Map.of());
        mvc.perform(get("/api/v1/me").header("Authorization","Bearer "+applicantToken))
                .andExpect(jsonPath("$.ownerVerificationStatus").value("APPROVED"));
        postJson("/api/v1/owner/properties",applicantToken,
                Map.of("name","Test","description","","address","Road","area","Area","city","City","active",true));
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM admin_audit WHERE action='OWNER_DOCUMENT_VIEWED' AND resource_id=?",
                Integer.class,UUID.fromString(documentId)));
    }

    @Test
    void existingOwnerRetainsOperationsButCannotCreateUntilApprovedAndCanResubmit() throws Exception {
        JsonNode admin=signIn("+919100100011"), owner=signIn("+919100100012");
        UUID userId=UUID.fromString(owner.get("userId").asText()), ownerId=UUID.randomUUID();
        String adminToken=admin.get("accessToken").asText(), token=owner.get("accessToken").asText();
        jdbc.update("UPDATE users SET is_admin=true WHERE id=?",UUID.fromString(admin.get("userId").asText()));
        jdbc.update("INSERT INTO owner_profiles(id,user_id,display_name) VALUES (?,?,?)",ownerId,userId,"Existing");
        jdbc.update("INSERT INTO owner_applications(user_id,display_name,status) VALUES (?,?,'APPROVED')",userId,"Existing");
        jdbc.update("UPDATE users SET owner_application_authorized=false WHERE id=?",userId);
        mvc.perform(get("/api/v1/me").header("Authorization","Bearer "+token))
                .andExpect(jsonPath("$.canApplyForOwner").value(true));
        UUID existingProperty=UUID.randomUUID();
        jdbc.update("INSERT INTO properties(id,owner_id,name,address,area,city) VALUES (?,?,?,?,?,?)",
                existingProperty,ownerId,"Existing PG","Road","Area","City");
        mvc.perform(get("/api/v1/owner/properties").header("Authorization","Bearer "+token)).andExpect(status().isOk());
        postJson("/api/v1/owner/properties/"+existingProperty+"/rooms",token,Map.of("name","Existing room","monthlyRent","1000"));
        var property=Map.of("name","Test","description","","address","Road","area","Area","city","City","active",true);
        mvc.perform(post("/api/v1/owner/properties").header("Authorization","Bearer "+token)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(property))).andExpect(status().isForbidden());
        String response=mvc.perform(application(token,image(),pdf())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String id=json.readTree(response).get("id").asText();
        postJson("/api/v1/admin/owner-applications/"+id+"/reject",adminToken,Map.of());
        mvc.perform(application(token,image(),pdf())).andExpect(status().isConflict());
        jdbc.update("UPDATE owner_applications SET updated_at=now()-interval '25 hours' WHERE user_id=?",userId);
        mvc.perform(application(token,image(),pdf())).andExpect(status().isOk());
        assertEquals(4,jdbc.queryForObject("SELECT count(*) FROM owner_verification_documents WHERE application_id=?",
                Integer.class,UUID.fromString(id)));
        postJson("/api/v1/admin/owner-applications/"+id+"/approve",adminToken,Map.of());
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM owner_profiles WHERE user_id=?",Integer.class,userId));
        postJson("/api/v1/owner/properties",token,property);
    }

    @Test
    void documentStorageIsDisabledOutsideDevelopment() {
        var environment=new MockEnvironment();
        environment.setActiveProfiles("production");
        var availability=new OwnerDocumentAvailability(environment,false,"127.0.0.1",DataSize.ofMegabytes(11));
        var controller=new OwnerVerificationController(jdbc,null,availability,scanner,TestOwnerDocumentKey.file());
        var error=assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> controller.submit(null,null,null,null,null,null,null,null,null));
        assertEquals(503,error.getStatusCode().value());
    }

    @Test
    void nonDevelopmentUploadIsRejectedBeforeMultipartProcessing() throws Exception {
        var environment=new MockEnvironment();
        environment.setActiveProfiles("production");
        var request=new MockHttpServletRequest("POST","/api/v1/owner-applications");
        request.setServletPath("/api/v1/owner-applications");
        request.setContentType(MediaType.MULTIPART_FORM_DATA_VALUE);
        var response=new MockHttpServletResponse();
        var chain=new MockFilterChain();
        new OwnerDocumentUploadFilter(new OwnerDocumentAvailability(environment,false,"127.0.0.1",DataSize.ofMegabytes(11)))
                .doFilter(request,response,chain);
        assertEquals(503,response.getStatus());
        org.junit.jupiter.api.Assertions.assertNull(chain.getRequest());
    }

    @Test
    void scannerFailureRejectsWholeApplication() throws Exception {
        JsonNode applicant=signIn("+919100100031");
        String token=applicant.get("accessToken").asText();
        doNothing().doThrow(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Scanner unavailable")).when(scanner).scan(any(byte[].class));
        mvc.perform(application(token,image(),pdf())).andExpect(status().isServiceUnavailable());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_applications WHERE user_id=?",Integer.class,
                UUID.fromString(applicant.get("userId").asText())));
    }

    @Test
    @EnabledIfEnvironmentVariable(named="PGCONNECT_REAL_CLAMAV",matches="true")
    void realScannerProtectsUploadAndAdminRetrieval() throws Exception {
        var realScanner=new OwnerDocumentScanner(3310,System.getenv("OWNER_DOCUMENT_CLAMD_STATUS_FILE"));
        doAnswer(invocation -> {
            realScanner.scan(invocation.getArgument(0));
            return null;
        }).when(scanner).scan(any(byte[].class));
        JsonNode admin=signIn("+919100100041"), applicant=signIn("+919100100042");
        String adminToken=admin.get("accessToken").asText(), token=applicant.get("accessToken").asText();
        jdbc.update("UPDATE users SET is_admin=true WHERE id=?",UUID.fromString(admin.get("userId").asText()));
        byte[] image=image();
        byte[] infected="X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"
                .getBytes(StandardCharsets.US_ASCII);
        mvc.perform(application(token,infected,pdf())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Document rejected by malware scanner"));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_applications WHERE user_id=?",Integer.class,
                UUID.fromString(applicant.get("userId").asText())));
        String submitted=mvc.perform(application(token,image,pdf())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String id=json.readTree(submitted).get("id").asText();
        UUID documentId=jdbc.queryForObject("SELECT id FROM owner_verification_documents WHERE application_id=? AND category='BUSINESS'",
                UUID.class,UUID.fromString(id));
        byte[] stored=jdbc.queryForObject("SELECT content FROM owner_verification_documents WHERE id=?",byte[].class,documentId);
        assertFalse(Arrays.equals(image,stored));
        mvc.perform(get("/api/v1/admin/owner-applications/"+id+"/documents/"+documentId)
                .header("Authorization","Bearer "+adminToken)).andExpect(status().isOk()).andExpect(content().bytes(image));
    }

    @Test
    void unavailableRealScannerRejectsUpload() throws Exception {
        int port;
        try (var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            port=socket.getLocalPort();
        }
        var unavailable=new OwnerDocumentScanner(port,System.getenv("OWNER_DOCUMENT_CLAMD_STATUS_FILE"));
        doAnswer(invocation -> {
            unavailable.scan(invocation.getArgument(0));
            return null;
        }).when(scanner).scan(any(byte[].class));
        JsonNode applicant=signIn("+919100100043");
        mvc.perform(application(applicant.get("accessToken").asText(),image(),pdf()))
                .andExpect(status().isServiceUnavailable());
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_applications WHERE user_id=?",Integer.class,
                UUID.fromString(applicant.get("userId").asText())));
    }

    @Test
    void scannerHealthIsRestrictedToAdministrators() throws Exception {
        JsonNode admin=signIn("+919100100044"), other=signIn("+919100100045");
        jdbc.update("UPDATE users SET is_admin=true WHERE id=?",UUID.fromString(admin.get("userId").asText()));
        String path="/api/v1/admin/owner-document-scanner/health";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).header("Authorization","Bearer "+other.get("accessToken").asText()))
                .andExpect(status().isForbidden());
        when(scanner.health()).thenReturn(new OwnerDocumentScanner.Health(false,"UPDATE_STALE",java.time.Instant.EPOCH));
        mvc.perform(get(path).header("Authorization","Bearer "+admin.get("accessToken").asText()))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.reason").value("UPDATE_STALE"));
        when(scanner.health()).thenReturn(new OwnerDocumentScanner.Health(true,"READY",java.time.Instant.EPOCH));
        mvc.perform(get(path).header("Authorization","Bearer "+admin.get("accessToken").asText()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void legacyDocumentsAreEncryptedAndMustBeScanned() throws Exception {
        UUID id=UUID.randomUUID(), application=UUID.randomUUID();
        byte[] plaintext=image();
        try (var connection=dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var statement=connection.createStatement()) {
                statement.execute("""
                        CREATE TEMP TABLE owner_verification_documents (
                          id UUID PRIMARY KEY, application_id UUID, revision INTEGER, category VARCHAR,
                          document_type VARCHAR, content_type VARCHAR, content BYTEA
                        ) ON COMMIT DROP
                        """);
            }
            try (var insert=connection.prepareStatement("INSERT INTO owner_verification_documents VALUES (?,?,?,?,?,?,?)")) {
                insert.setObject(1,id); insert.setObject(2,application); insert.setInt(3,1);
                insert.setString(4,"BUSINESS"); insert.setString(5,"UDYAM"); insert.setString(6,"image/png");
                insert.setBytes(7,plaintext); insert.executeUpdate();
            }
            var context=mock(org.flywaydb.core.api.migration.Context.class);
            when(context.getConnection()).thenReturn(connection);
            new V12__Encrypt_owner_documents(TestOwnerDocumentKey.file()).migrate(context);
            try (var statement=connection.createStatement();
                 var rows=statement.executeQuery("SELECT content,encryption_version,scan_status FROM owner_verification_documents")) {
                rows.next();
                byte[] encrypted=rows.getBytes(1);
                assertFalse(Arrays.equals(plaintext,encrypted));
                assertEquals(1,rows.getInt(2));
                assertEquals("UNSCANNED",rows.getString(3));
                org.junit.jupiter.api.Assertions.assertArrayEquals(plaintext,
                        OwnerDocumentCipher.fromKeyFile(TestOwnerDocumentKey.file())
                                .decrypt(id,application,1,"BUSINESS","UDYAM","image/png",encrypted));
            }
            connection.rollback();
        }
    }

    @Test
    void approvedAccountDeletionRemovesDocumentsAndAnonymizesApplication() throws Exception {
        JsonNode admin=signIn("+919100100021"), applicant=signIn("+919100100022");
        String adminToken=admin.get("accessToken").asText(), token=applicant.get("accessToken").asText();
        jdbc.update("UPDATE users SET is_admin=true WHERE id=?",UUID.fromString(admin.get("userId").asText()));
        String submitted=mvc.perform(application(token,image(),pdf())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID id=UUID.fromString(json.readTree(submitted).get("id").asText());
        UUID user=UUID.fromString(applicant.get("userId").asText());
        stageBusiness(token,image());
        String deletion=postJson("/api/v1/account/deletion",token,Map.of("reason","Test")).get("id").asText();
        postJson("/api/v1/admin/account-deletions/"+deletion+"/review",adminToken,
                Map.of("decision","APPROVE","note","Approved"));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_verification_documents WHERE application_id=?",Integer.class,id));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_document_drafts WHERE user_id=?",Integer.class,user));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM owner_applications WHERE id=? AND (property_name IS NOT NULL OR property_address IS NOT NULL OR verification_approved)",Integer.class,id));
    }
}
