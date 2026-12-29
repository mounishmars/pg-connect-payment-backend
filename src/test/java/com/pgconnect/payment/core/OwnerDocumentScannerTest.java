package com.pgconnect.payment.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class OwnerDocumentScannerTest {
    @TempDir Path directory;

    private Path status(Instant checked,String version) throws Exception {
        Path file=directory.resolve("scanner-status");
        Files.writeString(file,checked.getEpochSecond()+" "+version+"\n");
        return file;
    }

    private void respondWithVersion(ServerSocket server,String version) throws Exception {
        try (var socket=server.accept()) {
            assertEquals("zVERSION\0",new String(socket.getInputStream().readNBytes(9),StandardCharsets.US_ASCII));
            socket.getOutputStream().write(("ClamAV 1.5.5/"+version+"/test date\0").getBytes(StandardCharsets.US_ASCII));
        }
    }

    private void scanWithReply(String response,int expectedStatus) throws Exception {
        byte[] content=new byte[20000];
        new java.security.SecureRandom().nextBytes(content);
        try (var server=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));
             var executor=Executors.newSingleThreadExecutor()) {
            var received=executor.submit(() -> {
                respondWithVersion(server,"123");
                try (var socket=server.accept()) {
                    var in=new DataInputStream(socket.getInputStream());
                    assertEquals("zINSTREAM\0",new String(in.readNBytes(10),StandardCharsets.US_ASCII));
                    var buffer=new ByteArrayOutputStream();
                    int size;
                    while ((size=in.readInt())!=0) {
                        assertTrue(size>0 && size<=8192);
                        buffer.write(in.readNBytes(size));
                    }
                    socket.getOutputStream().write((response+"\0").getBytes(StandardCharsets.US_ASCII));
                    return buffer.toByteArray();
                }
            });
            var scanner=new OwnerDocumentScanner(server.getLocalPort(),status(Instant.now(),"123").toString());
            if (expectedStatus==200) {
                scanner.scan(content);
            } else {
                var error=assertThrows(ResponseStatusException.class,() -> scanner.scan(content));
                assertEquals(expectedStatus,error.getStatusCode().value());
            }
            assertArrayEquals(content,received.get(5,TimeUnit.SECONDS));
        }
    }

    @Test
    void acceptsCleanAndRejectsInfectedAndInvalidResponses() throws Exception {
        scanWithReply("stream: OK",200);
        scanWithReply("stream: Test-Signature FOUND",400);
        scanWithReply("stream: scanning error ERROR",503);
        scanWithReply("unexpected",503);
    }

    @Test
    void unavailableScannerFailsClosed() throws Exception {
        int port;
        try (var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            port=socket.getLocalPort();
        }
        var scanner=new OwnerDocumentScanner(port,status(Instant.now(),"123").toString());
        var error=assertThrows(ResponseStatusException.class,() -> scanner.scan(new byte[]{1}));
        assertEquals(503,error.getStatusCode().value());
        assertEquals("SCANNER_UNAVAILABLE",scanner.health().reason());
    }

    @Test
    void requiresRecentSuccessfulCheckAndMatchingLoadedDatabase() throws Exception {
        Instant now=Instant.parse("2026-01-03T00:00:00Z");
        Clock clock=Clock.fixed(now,ZoneOffset.UTC);
        Path file=status(now.minusSeconds(48*60*60+1),"123");
        var stale=new OwnerDocumentScanner(3310,file.toString(),clock);
        assertEquals("UPDATE_STALE",stale.health().reason());
        assertEquals(503,assertThrows(ResponseStatusException.class,() -> stale.scan(new byte[]{1})).getStatusCode().value());
        status(now.plusSeconds(1),"123");
        assertEquals("UPDATE_STATUS_INVALID",stale.health().reason());
        Files.writeString(file,"invalid");
        assertEquals("UPDATE_STATUS_INVALID",stale.health().reason());
        Files.delete(file);
        assertEquals("UPDATE_STATUS_UNAVAILABLE",stale.health().reason());
        status(now.minusSeconds(48*60*60),"123");
        try (var server=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));
             var executor=Executors.newSingleThreadExecutor()) {
            var ready=executor.submit(() -> { respondWithVersion(server,"123"); return null; });
            assertTrue(new OwnerDocumentScanner(server.getLocalPort(),file.toString(),clock).health().ready());
            ready.get(5,TimeUnit.SECONDS);
            var mismatch=executor.submit(() -> { respondWithVersion(server,"122"); return null; });
            assertEquals("DATABASE_VERSION_MISMATCH",
                    new OwnerDocumentScanner(server.getLocalPort(),file.toString(),clock).health().reason());
            mismatch.get(5,TimeUnit.SECONDS);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="PGCONNECT_REAL_CLAMAV",matches="true")
    void realClamavRejectsStandardTestSignature() {
        byte[] eicar="X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"
                .getBytes(StandardCharsets.US_ASCII);
        var scanner=new OwnerDocumentScanner(3310,System.getenv("OWNER_DOCUMENT_CLAMD_STATUS_FILE"));
        scanner.scan("A clean document".getBytes(StandardCharsets.US_ASCII));
        var error=assertThrows(ResponseStatusException.class,() -> scanner.scan(eicar));
        assertEquals(400,error.getStatusCode().value());
    }
}
