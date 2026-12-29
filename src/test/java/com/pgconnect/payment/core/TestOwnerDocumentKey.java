package com.pgconnect.payment.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;

final class TestOwnerDocumentKey {
    private static final Path FILE=create();
    private TestOwnerDocumentKey() {}

    private static Path create() {
        try {
            Path file=Files.createTempFile("pgconnect-document-test-", ".key",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            byte[] key=new byte[32];
            new SecureRandom().nextBytes(key);
            Files.write(file,key);
            file.toFile().deleteOnExit();
            return file;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create test document key",e);
        }
    }

    static String file() { return FILE.toString(); }
}
