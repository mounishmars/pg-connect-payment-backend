package com.pgconnect.payment.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties="server.address=127.0.0.1")
@ActiveProfiles("dev")
@EnabledIfEnvironmentVariable(named="PGCONNECT_INTEGRATION_TESTS",matches="true")
class OwnerUploadHttpIntegrationTest {
    private static final String BOUNDARY="pgconnect-test-boundary";
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @MockitoBean OwnerDocumentScanner scanner;

    @DynamicPropertySource
    static void documentProperties(DynamicPropertyRegistry registry) {
        registry.add("OWNER_DOCUMENT_KEY_FILE",TestOwnerDocumentKey::file);
    }

    private byte[] multipart(Map<String,String> fields,Map<String,byte[]> files) throws Exception {
        var body=new ByteArrayOutputStream();
        for (var entry : fields.entrySet()) {
            body.write(("--"+BOUNDARY+"\r\nContent-Disposition: form-data; name=\""+entry.getKey()+
                    "\"\r\n\r\n"+entry.getValue()+"\r\n").getBytes(StandardCharsets.UTF_8));
        }
        for (var entry : files.entrySet()) {
            body.write(("--"+BOUNDARY+"\r\nContent-Disposition: form-data; name=\""+entry.getKey()+
                    "\"; filename=\"fictional.png\"\r\nContent-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(entry.getValue());
            body.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        body.write(("--"+BOUNDARY+"--\r\n").getBytes(StandardCharsets.US_ASCII));
        return body.toByteArray();
    }

    private HttpResponse<String> post(String path,String token,byte[] body) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path))
                .header("Authorization","Bearer "+token)
                .header("Content-Type","multipart/form-data; boundary="+BOUNDARY)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void twoFiveMegabyteFilesSucceedSeparatelyButOversizedCombinedRequestFails() throws Exception {
        UUID user=jdbc.queryForObject("INSERT INTO users(full_name) VALUES (?) RETURNING id",
                UUID.class,"Upload test");
        String token=Tokens.random();
        jdbc.update("INSERT INTO auth_sessions(token_hash,user_id,expires_at) VALUES (?,?,now()+interval '1 hour')",
                Tokens.hash(token),user);
        var image=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_RGB),"png",image);
        byte[] file=Arrays.copyOf(image.toByteArray(),5*1024*1024);
        var oversizedFile=post("/api/v1/owner-applications/business-document",token,multipart(
                Map.of("businessType","TRADE_LICENCE"),Map.of("businessDocument",Arrays.copyOf(file,file.length+1))));
        assertEquals(400,oversizedFile.statusCode());
        assertTrue(oversizedFile.body().contains("Maximum upload size exceeded"),oversizedFile.body());
        var fields=new LinkedHashMap<String,String>();
        fields.put("displayName","Owner");
        fields.put("propertyName","PG");
        fields.put("propertyAddress","Address");
        fields.put("businessType","TRADE_LICENCE");
        fields.put("authorityType","LEASE");
        var staged=post("/api/v1/owner-applications/business-document",token,multipart(
                Map.of("businessType","TRADE_LICENCE"),Map.of("businessDocument",file)));
        assertEquals(200,staged.statusCode());
        fields.put("stagedBusinessDocumentId",json.readTree(staged.body()).get("id").asText());
        var submitted=post("/api/v1/owner-applications",token,multipart(fields,Map.of("authorityDocument",file)));
        assertEquals(200,submitted.statusCode());
        assertEquals("PENDING",json.readTree(submitted.body()).get("status").asText());

        byte[] fourMegabytes=Arrays.copyOf(file,4*1024*1024);
        fields.remove("stagedBusinessDocumentId");
        byte[] oversizedRequest=multipart(fields,Map.of("businessDocument",fourMegabytes,"authorityDocument",fourMegabytes));
        assertTrue(oversizedRequest.length>8*1024*1024);
        try {
            var largeCombined=post("/api/v1/owner-applications",token,oversizedRequest);
            assertTrue(largeCombined.statusCode()==413 || largeCombined.statusCode()==400);
            assertTrue(largeCombined.body().contains("Maximum upload size exceeded"),largeCombined.body());
        } catch (IOException error) {
            assertTrue(error.toString().contains("chunked transfer encoding"),error.toString());
        }
        var health=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/actuator/health")).GET().build();
        assertEquals(200,HttpClient.newHttpClient().send(health,HttpResponse.BodyHandlers.discarding()).statusCode());
    }
}
