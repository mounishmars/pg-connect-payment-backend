package com.pgconnect.payment.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.UUID;

public final class OwnerDocumentCipher {
    private final SecureValueCipher cipher;

    private OwnerDocumentCipher(SecureValueCipher cipher) {
        this.cipher=cipher;
    }

    public static OwnerDocumentCipher fromKeyFile(String keyFile) throws IOException {
        return new OwnerDocumentCipher(SecureValueCipher.fromKeyFile(keyFile));
    }

    private byte[] aad(UUID id,UUID applicationId,int revision,String category,String type,String contentType) {
        return ("owner-document-v1\n"+id+"\n"+applicationId+"\n"+revision+"\n"+category+"\n"+type+"\n"+contentType)
                .getBytes(StandardCharsets.UTF_8);
    }

    public byte[] encrypt(UUID id,UUID applicationId,int revision,String category,String type,String contentType,byte[] plaintext)
            throws GeneralSecurityException {
        return cipher.encrypt(aad(id,applicationId,revision,category,type,contentType),plaintext);
    }

    public byte[] decrypt(UUID id,UUID applicationId,int revision,String category,String type,String contentType,byte[] encrypted)
            throws GeneralSecurityException {
        return cipher.decrypt(aad(id,applicationId,revision,category,type,contentType),encrypted);
    }
}
