package com.pgconnect.payment.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

@Component
public class OwnerDocumentScanner {
    private static final Logger LOG=LoggerFactory.getLogger(OwnerDocumentScanner.class);
    private static final Duration MAX_UPDATE_AGE=Duration.ofHours(48);
    private static final Pattern VERSION=Pattern.compile("ClamAV [^/\\r\\n]+/([0-9]+)/[^\\r\\n]+");
    private final int port;
    private final Path statusFile;
    private final Clock clock;

    @Autowired
    public OwnerDocumentScanner(@Value("${OWNER_DOCUMENT_CLAMD_PORT:3310}") int port,
                                @Value("${OWNER_DOCUMENT_CLAMD_STATUS_FILE:}") String statusFile) {
        this(port,statusFile,Clock.systemUTC());
    }

    OwnerDocumentScanner(int port,String statusFile,Clock clock) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid ClamAV port");
        this.port=port;
        this.statusFile=statusFile == null || statusFile.isBlank() ? null : Path.of(statusFile);
        this.clock=clock;
    }

    public record Health(boolean ready,String reason,Instant lastSuccessfulCheck) {}

    public Health health() {
        if (statusFile==null) return new Health(false,"UPDATE_STATUS_UNAVAILABLE",null);
        final Instant checked;
        final String expectedVersion;
        try {
            if (!Files.isRegularFile(statusFile,LinkOption.NOFOLLOW_LINKS) || Files.size(statusFile)>128)
                return new Health(false,"UPDATE_STATUS_UNAVAILABLE",null);
            String[] fields=Files.readString(statusFile,StandardCharsets.US_ASCII).trim().split(" ");
            if (fields.length!=2 || !fields[0].matches("[0-9]{1,12}") || !fields[1].matches("[1-9][0-9]{0,9}"))
                return new Health(false,"UPDATE_STATUS_INVALID",null);
            checked=Instant.ofEpochSecond(Long.parseLong(fields[0]));
            expectedVersion=fields[1];
        } catch (IOException e) {
            return new Health(false,"UPDATE_STATUS_UNAVAILABLE",null);
        } catch (NumberFormatException | DateTimeException e) {
            return new Health(false,"UPDATE_STATUS_INVALID",null);
        }
        Duration age=Duration.between(checked,clock.instant());
        if (age.isNegative()) return new Health(false,"UPDATE_STATUS_INVALID",checked);
        if (age.compareTo(MAX_UPDATE_AGE)>0) return new Health(false,"UPDATE_STALE",checked);
        try (Socket socket=new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1",port),2000);
            socket.setSoTimeout(2000);
            socket.getOutputStream().write("zVERSION\0".getBytes(StandardCharsets.US_ASCII));
            var version=VERSION.matcher(readReply(socket));
            if (!version.matches() || !expectedVersion.equals(version.group(1)))
                return new Health(false,"DATABASE_VERSION_MISMATCH",checked);
            return new Health(true,"READY",checked);
        } catch (IOException e) {
            return new Health(false,"SCANNER_UNAVAILABLE",checked);
        }
    }

    public void scan(byte[] content) {
        Health status=health();
        if (!status.ready()) {
            LOG.warn("Owner document scanner is not ready: {}",status.reason());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Malware scanning is unavailable; please retry later");
        }
        try (Socket socket=new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1",port),2000);
            socket.setSoTimeout(30000);
            try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
                var result=executor.submit(() -> request(socket,content));
                final String reply;
                try {
                    reply=result.get(35,TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    socket.close();
                    result.cancel(true);
                    throw new IOException("ClamAV scan timed out",e);
                } catch (ExecutionException e) {
                    throw new IOException("ClamAV scan failed",e.getCause());
                } catch (InterruptedException e) {
                    socket.close();
                    result.cancel(true);
                    Thread.currentThread().interrupt();
                    throw new IOException("ClamAV scan interrupted",e);
                }
                if ("stream: OK".equals(reply)) return;
                if (reply.startsWith("stream: ") && reply.endsWith(" FOUND"))
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Document rejected by malware scanner");
                throw new IOException("Unexpected ClamAV response");
            }
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Malware scanning is unavailable; please retry later",e);
        }
    }

    private String request(Socket socket,byte[] content) throws IOException {
        var out=new DataOutputStream(socket.getOutputStream());
        out.write("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
        for (int offset=0; offset<content.length; offset+=8192) {
            int length=Math.min(8192,content.length-offset);
            out.writeInt(length);
            out.write(content,offset,length);
        }
        out.writeInt(0);
        out.flush();
        return readReply(socket);
    }

    private String readReply(Socket socket) throws IOException {
        var response=new ByteArrayOutputStream();
        var input=socket.getInputStream();
        for (int i=0; i<4096; i++) {
            int b=input.read();
            if (b<0) throw new IOException("Incomplete ClamAV response");
            if (b==0) return response.toString(StandardCharsets.US_ASCII);
            response.write(b);
        }
        throw new IOException("ClamAV response too long");
    }
}
