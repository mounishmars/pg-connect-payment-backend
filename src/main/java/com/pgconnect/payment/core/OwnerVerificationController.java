package com.pgconnect.payment.core;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@SecurityRequirement(name="bearerAuth")
@Validated
public class OwnerVerificationController {
    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final Logger LOG=LoggerFactory.getLogger(OwnerVerificationController.class);
    private static final Set<String> BUSINESS_TYPES = Set.of("TRADE_LICENCE", "UDYAM", "OTHER_REGISTRATION");
    private static final Set<String> AUTHORITY_TYPES = Set.of("TITLE", "LEASE", "OWNER_AUTHORIZATION");
    private final JdbcTemplate jdbc;
    private final Access access;
    private final OwnerDocumentAvailability availability;
    private final OwnerDocumentScanner scanner;
    private final String keyFile;

    public OwnerVerificationController(JdbcTemplate jdbc, Access access, OwnerDocumentAvailability availability,
                                       OwnerDocumentScanner scanner, @Value("${OWNER_DOCUMENT_KEY_FILE:}") String keyFile) {
        this.jdbc=jdbc;
        this.access=access;
        this.availability=availability;
        this.scanner=scanner;
        this.keyFile=keyFile;
    }

    private void developmentOnly() {
        if (!availability.available())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Document storage is available only in the local development profile");
    }

    private static final class Document {
        final String contentType;
        final byte[] bytes;

        Document(String contentType,byte[] bytes) {
            this.contentType=contentType;
            this.bytes=bytes;
        }
    }

    private static final class StoredDocument {
        final String contentType;
        final byte[] encrypted;
        final int revision;
        final String category;
        final String type;
        final String scanStatus;

        StoredDocument(String contentType,byte[] encrypted,int revision,String category,String type,String scanStatus) {
            this.contentType=contentType;
            this.encrypted=encrypted;
            this.revision=revision;
            this.category=category;
            this.type=type;
            this.scanStatus=scanStatus;
        }
    }

    private OwnerDocumentCipher cipher() {
        try {
            return OwnerDocumentCipher.fromKeyFile(keyFile);
        } catch (IOException e) {
            LOG.error("Owner document key is unavailable or invalid",e);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Document encryption is unavailable",e);
        }
    }

    private Document validate(MultipartFile file) throws IOException {
        if (file.isEmpty() || file.getSize() > MAX_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Each document must be between 1 byte and 5 MB");
        byte[] bytes=file.getBytes();
        scanner.scan(bytes);
        if (bytes.length >= 5 && new String(bytes,0,5,StandardCharsets.US_ASCII).equals("%PDF-")) {
            try (PDDocument pdf=Loader.loadPDF(bytes)) {
                if (pdf.isEncrypted() || pdf.getNumberOfPages() < 1 || pdf.getNumberOfPages() > 100)
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PDF must be unencrypted and contain 1 to 100 pages");
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or encrypted PDF",e);
            }
            return new Document("application/pdf",bytes);
        }
        return new Document(PropertyPhotoController.validateImage(bytes),bytes);
    }

    @PostMapping(value="/owner-applications", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @Transactional
    public Map<String,Object> submit(@AuthenticationPrincipal UUID user,
            @RequestParam @NotBlank @Size(max=150) String displayName,
            @RequestParam @NotBlank @Size(max=150) String propertyName,
            @RequestParam @NotBlank @Size(max=1000) String propertyAddress,
            @RequestParam String businessType, @RequestParam String authorityType,
            @RequestPart MultipartFile businessDocument, @RequestPart MultipartFile authorityDocument) throws IOException {
        developmentOnly();
        if (jdbc.queryForList("SELECT id FROM users WHERE id=? AND deleted_at IS NULL FOR UPDATE",UUID.class,user).isEmpty())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Account not found");
        if (!BUSINESS_TYPES.contains(businessType) || !AUTHORITY_TYPES.contains(authorityType))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose valid document types");
        Document business=validate(businessDocument), authority=validate(authorityDocument);
        List<Map<String,Object>> rows=jdbc.queryForList("""
                INSERT INTO owner_applications(user_id,display_name,property_name,property_address,verification_revision)
                VALUES (?,?,?,?,1)
                ON CONFLICT(user_id) DO UPDATE SET display_name=EXCLUDED.display_name,
                  property_name=EXCLUDED.property_name,property_address=EXCLUDED.property_address,
                  status='PENDING',verification_revision=owner_applications.verification_revision+1,updated_at=now()
                WHERE NOT owner_applications.verification_approved
                  AND (owner_applications.verification_revision=0 OR
                    (owner_applications.status='REJECTED' AND owner_applications.updated_at<=now()-interval '24 hours'))
                RETURNING id,status,verification_revision AS revision
                """,user,displayName.trim(),propertyName.trim(),propertyAddress.trim());
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "Application is pending or verified, or the 24-hour resubmission wait has not passed");
        Map<String,Object> application=rows.get(0);
        UUID id=(UUID)application.get("id");
        int revision=((Number)application.get("revision")).intValue();
        save(id,revision,"BUSINESS",businessType,business);
        save(id,revision,"AUTHORITY",authorityType,authority);
        return Map.of("id",id,"status","PENDING");
    }

    private void save(UUID id,int revision,String category,String type,Document document) {
        UUID documentId=UUID.randomUUID();
        final byte[] encrypted;
        try {
            encrypted=cipher().encrypt(documentId,id,revision,category,type,document.contentType,document.bytes);
        } catch (GeneralSecurityException e) {
            LOG.error("Owner document encryption failed",e);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Document encryption is unavailable",e);
        }
        jdbc.update("""
                INSERT INTO owner_verification_documents(id,application_id,revision,category,document_type,content_type,content,encryption_version,scan_status)
                VALUES (?,?,?,?,?,?,?,1,'CLEAN')
                """,documentId,id,revision,category,type,document.contentType,encrypted);
    }

    @GetMapping("/admin/owner-applications/{id}/documents")
    public List<Map<String,Object>> documents(@AuthenticationPrincipal UUID admin, @PathVariable UUID id) {
        developmentOnly();
        access.admin(admin);
        return jdbc.queryForList("""
                SELECT d.id,d.category,d.document_type AS "documentType",d.content_type AS "contentType",d.scan_status AS "scanStatus"
                FROM owner_verification_documents d JOIN owner_applications a ON a.id=d.application_id
                JOIN users u ON u.id=a.user_id
                WHERE a.id=? AND d.revision=a.verification_revision AND a.status='PENDING' AND u.deleted_at IS NULL
                ORDER BY d.category
                """,id);
    }

    @GetMapping("/admin/owner-document-scanner/health")
    public ResponseEntity<Map<String,Object>> scannerHealth(@AuthenticationPrincipal UUID admin) {
        developmentOnly();
        access.admin(admin);
        var health=scanner.health();
        var result=new java.util.LinkedHashMap<String,Object>();
        result.put("status",health.ready() ? "UP" : "DOWN");
        result.put("reason",health.reason());
        if (health.lastSuccessfulCheck()!=null) result.put("lastSuccessfulCheck",health.lastSuccessfulCheck().toString());
        return ResponseEntity.status(health.ready() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore()).body(result);
    }

    @GetMapping("/admin/owner-applications/{id}/documents/{documentId}")
    @Transactional
    public ResponseEntity<byte[]> document(@AuthenticationPrincipal UUID admin, @PathVariable UUID id,
            @PathVariable UUID documentId) {
        developmentOnly();
        access.admin(admin);
        var users=jdbc.queryForList("SELECT user_id FROM owner_applications WHERE id=?",UUID.class,id);
        if (users.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found");
        if (jdbc.queryForList("SELECT id FROM users WHERE id=? AND deleted_at IS NULL FOR SHARE",UUID.class,users.get(0)).isEmpty())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found");
        var rows=jdbc.query("""
                SELECT d.content_type,d.content,d.revision,d.category,d.document_type,d.scan_status FROM owner_verification_documents d
                JOIN owner_applications a ON a.id=d.application_id JOIN users u ON u.id=a.user_id
                WHERE a.id=? AND d.id=? AND d.revision=a.verification_revision AND a.status='PENDING' AND u.deleted_at IS NULL
                FOR UPDATE OF a,d
                """,(rs,row)->new StoredDocument(rs.getString(1),rs.getBytes(2),rs.getInt(3),rs.getString(4),rs.getString(5),rs.getString(6)),id,documentId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found");
        StoredDocument document=rows.get(0);
        final byte[] plaintext;
        try {
            plaintext=cipher().decrypt(documentId,id,document.revision,document.category,document.type,
                    document.contentType,document.encrypted);
        } catch (GeneralSecurityException e) {
            LOG.error("Owner document decryption failed",e);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Document decryption failed",e);
        }
        if ("UNSCANNED".equals(document.scanStatus)) {
            scanner.scan(plaintext);
            jdbc.update("UPDATE owner_verification_documents SET scan_status='CLEAN' WHERE id=?",documentId);
        }
        jdbc.update("INSERT INTO admin_audit(admin_id,action,resource_id,note) VALUES (?,'OWNER_DOCUMENT_VIEWED',?,'Owner verification document accessed')",admin,documentId);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(document.contentType))
                .cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff")
                .header("Content-Disposition","attachment").body(plaintext);
    }
}
