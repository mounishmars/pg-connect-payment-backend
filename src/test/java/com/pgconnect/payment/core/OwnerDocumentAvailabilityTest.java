package com.pgconnect.payment.core;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;

import static org.junit.jupiter.api.Assertions.*;

class OwnerDocumentAvailabilityTest {
    @Test
    void firebaseDocumentsRequireExplicitLocalAndInMemoryConfiguration() {
        var firebase=new MockEnvironment().withProperty("pgconnect.firebase.enabled","true");
        assertFalse(new OwnerDocumentAvailability(firebase,false,"127.0.0.1",DataSize.ofMegabytes(11)).available());
        assertFalse(new OwnerDocumentAvailability(firebase,true,"0.0.0.0",DataSize.ofMegabytes(11)).available());
        assertFalse(new OwnerDocumentAvailability(firebase,true,"127.0.0.1",DataSize.ofMegabytes(1)).available());
        assertTrue(new OwnerDocumentAvailability(firebase,true,"127.0.0.1",DataSize.ofMegabytes(11)).available());
        assertFalse(new OwnerDocumentAvailability(new MockEnvironment(),true,"127.0.0.1",DataSize.ofMegabytes(11)).available());
        assertTrue(new OwnerDocumentAvailability(new MockEnvironment().withProperty("spring.profiles.active","dev"),
                false,"",DataSize.ofBytes(0)).available());
    }

    @Test
    void unsafeFirebaseConfigurationIsRejectedBeforeTheFilterChain() throws Exception {
        var firebase=new MockEnvironment().withProperty("pgconnect.firebase.enabled","true");
        for (var availability : new OwnerDocumentAvailability[]{
                new OwnerDocumentAvailability(firebase,false,"127.0.0.1",DataSize.ofMegabytes(11)),
                new OwnerDocumentAvailability(firebase,true,"0.0.0.0",DataSize.ofMegabytes(11)),
                new OwnerDocumentAvailability(firebase,true,"127.0.0.1",DataSize.ofMegabytes(10))}) {
            for (String path : new String[]{"/api/v1/owner-applications","/api/v1/owner-applications/business-document"}) {
                var request=new MockHttpServletRequest("POST",path);
                request.setServletPath(path);
                var response=new MockHttpServletResponse();
                var chain=new MockFilterChain();
                new OwnerDocumentUploadFilter(availability).doFilter(request,response,chain);
                assertEquals(503,response.getStatus());
                assertNull(chain.getRequest());
            }
        }
    }
}
