package com.pgconnect.payment.core;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class OwnerDocumentCipherTest {
    @Test
    void encryptionAuthenticatesDocumentIdentityAndMetadata() throws Exception {
        var cipher=OwnerDocumentCipher.fromKeyFile(TestOwnerDocumentKey.file());
        UUID id=UUID.randomUUID(), application=UUID.randomUUID();
        byte[] content={1,2,3,4};
        byte[] first=cipher.encrypt(id,application,1,"BUSINESS","UDYAM","image/png",content);
        byte[] second=cipher.encrypt(id,application,1,"BUSINESS","UDYAM","image/png",content);
        assertFalse(java.util.Arrays.equals(first,second));
        assertArrayEquals(content,cipher.decrypt(id,application,1,"BUSINESS","UDYAM","image/png",first));
        assertThrows(GeneralSecurityException.class,
                () -> cipher.decrypt(id,application,1,"BUSINESS","UDYAM","application/pdf",first));
        assertThrows(GeneralSecurityException.class,
                () -> cipher.decrypt(UUID.randomUUID(),application,1,"BUSINESS","UDYAM","image/png",first));
    }

    @Test
    void rejectsMissingOrWorldReadableKey() throws Exception {
        assertThrows(java.io.IOException.class,() -> OwnerDocumentCipher.fromKeyFile(""));
        var file=Files.createTempFile("pgconnect-invalid-key-", ".key");
        try {
            Files.write(file,new byte[32]);
            Files.setPosixFilePermissions(file,PosixFilePermissions.fromString("rw-r--r--"));
            assertThrows(java.io.IOException.class,() -> OwnerDocumentCipher.fromKeyFile(file.toString()));
        } finally {
            Files.delete(file);
        }
    }
}
