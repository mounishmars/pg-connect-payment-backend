package com.pgconnect.payment.core;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

@Component
class OwnerDocumentAvailability {
    private final Environment environment;
    private final boolean localFirebaseTest;
    private final String address;
    private final DataSize memoryThreshold;

    OwnerDocumentAvailability(Environment environment,
                              @Value("${PGCONNECT_LOCAL_FIREBASE_DOCUMENT_TESTS:false}") boolean localFirebaseTest,
                              @Value("${server.address:}") String address,
                              @Value("${spring.servlet.multipart.file-size-threshold:0}") DataSize memoryThreshold) {
        this.environment=environment;
        this.localFirebaseTest=localFirebaseTest;
        this.address=address;
        this.memoryThreshold=memoryThreshold;
    }

    boolean available() {
        return environment.acceptsProfiles(Profiles.of("dev")) ||
                (localFirebaseTest && environment.getProperty("pgconnect.firebase.enabled",Boolean.class,false)
                        && "127.0.0.1".equals(address) && memoryThreshold.toBytes()>=11L*1024*1024);
    }
}
