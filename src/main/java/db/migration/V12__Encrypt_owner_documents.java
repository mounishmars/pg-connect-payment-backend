package db.migration;

import com.pgconnect.payment.core.OwnerDocumentCipher;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.util.UUID;

public class V12__Encrypt_owner_documents extends BaseJavaMigration {
    private final String keyFile;

    public V12__Encrypt_owner_documents() {
        this(System.getenv("OWNER_DOCUMENT_KEY_FILE"));
    }

    public V12__Encrypt_owner_documents(String keyFile) {
        this.keyFile=keyFile;
    }

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection=context.getConnection();
        try (var statement=connection.createStatement()) {
            statement.execute("""
                    ALTER TABLE owner_verification_documents
                    ADD COLUMN encryption_version SMALLINT NOT NULL DEFAULT 0,
                    ADD COLUMN scan_status VARCHAR(20) NOT NULL DEFAULT 'UNSCANNED'
                    """);
        }
        try (var query=connection.prepareStatement("""
                SELECT id,application_id,revision,category,document_type,content_type,content
                FROM owner_verification_documents ORDER BY id
                """); var update=connection.prepareStatement("""
                UPDATE owner_verification_documents SET content=?,encryption_version=1 WHERE id=?
                """)) {
            query.setFetchSize(1);
            try (var rows=query.executeQuery()) {
                OwnerDocumentCipher cipher=null;
                while (rows.next()) {
                    if (cipher==null) cipher=OwnerDocumentCipher.fromKeyFile(keyFile);
                    UUID id=rows.getObject("id",UUID.class);
                    byte[] encrypted=cipher.encrypt(id,rows.getObject("application_id",UUID.class),rows.getInt("revision"),
                            rows.getString("category"),rows.getString("document_type"),rows.getString("content_type"),
                            rows.getBytes("content"));
                    update.setBytes(1,encrypted);
                    update.setObject(2,id);
                    update.executeUpdate();
                }
            }
        }
        try (var statement=connection.createStatement()) {
            statement.execute("""
                    ALTER TABLE owner_verification_documents
                    ALTER COLUMN encryption_version DROP DEFAULT,
                    ADD CONSTRAINT owner_document_encrypted CHECK (encryption_version=1),
                    ADD CONSTRAINT owner_document_scan_status CHECK (scan_status IN ('UNSCANNED','CLEAN'))
                    """);
        }
    }
}
