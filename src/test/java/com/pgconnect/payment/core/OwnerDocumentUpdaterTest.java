package com.pgconnect.payment.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;

class OwnerDocumentUpdaterTest {
    @TempDir Path directory;

    @Test
    void recordsOnlySuccessfulChecksAndPreservesPreviousStatusOnFailure() throws Exception {
        Files.createDirectory(directory.resolve("database"));
        Files.createFile(directory.resolve("database/daily.cvd"));
        Path freshclam=directory.resolve("freshclam"), sigtool=directory.resolve("sigtool");
        Files.writeString(freshclam,"#!/bin/sh\n[ \"${TEST_FAIL:-no}\" != yes ]\n");
        Files.writeString(sigtool,"#!/bin/sh\nprintf 'Version: 123\\n'\n");
        var executable=PosixFilePermissions.fromString("rwx------");
        Files.setPosixFilePermissions(freshclam,executable);
        Files.setPosixFilePermissions(sigtool,executable);
        var command=new ProcessBuilder("/bin/sh","scripts/update-owner-document-signatures.sh").redirectErrorStream(true);
        command.environment().put("PGCONNECT_CLAMAV_DIR",directory.toString());
        command.environment().put("PGCONNECT_FRESHCLAM_BIN",freshclam.toString());
        command.environment().put("PGCONNECT_SIGTOOL_BIN",sigtool.toString());
        var success=command.start();
        assertEquals(0,success.waitFor());
        Path status=directory.resolve("update-status");
        String recorded=Files.readString(status);
        assertTrue(recorded.matches("[0-9]+ 123\\n"));
        command.environment().put("TEST_FAIL","yes");
        var failure=command.start();
        assertNotEquals(0,failure.waitFor());
        assertEquals(recorded,Files.readString(status));
    }
}
