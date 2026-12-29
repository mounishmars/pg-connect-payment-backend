package com.pgconnect.payment.core;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Set;

final class SecureValueCipher {
    private static final int NONCE_BYTES=12;
    private static final SecureRandom RANDOM=new SecureRandom();
    private final SecretKeySpec key;

    private SecureValueCipher(byte[] key) {
        this.key=new SecretKeySpec(key,"AES");
    }

    static SecureValueCipher fromKeyFile(String keyFile) throws IOException {
        if (keyFile==null || keyFile.isBlank()) throw new IOException("Encryption key is not configured");
        Path path=Path.of(keyFile);
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path)!=32)
            throw new IOException("Encryption key must be a regular 32-byte file");
        Set<PosixFilePermission> permissions=Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS);
        if (!permissions.contains(PosixFilePermission.OWNER_READ)
                || permissions.stream().anyMatch(p -> p!=PosixFilePermission.OWNER_READ && p!=PosixFilePermission.OWNER_WRITE))
            throw new IOException("Encryption key must not be accessible to other users");
        byte[] key=Files.readAllBytes(path);
        if (key.length!=32) throw new IOException("Encryption key must contain exactly 32 bytes");
        return new SecureValueCipher(key);
    }

    byte[] encrypt(byte[] aad,byte[] plaintext) throws GeneralSecurityException {
        byte[] nonce=new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,key,new GCMParameterSpec(128,nonce));
        cipher.updateAAD(aad);
        byte[] encrypted=cipher.doFinal(plaintext);
        byte[] result=Arrays.copyOf(nonce,nonce.length+encrypted.length);
        System.arraycopy(encrypted,0,result,nonce.length,encrypted.length);
        return result;
    }

    byte[] decrypt(byte[] aad,byte[] encrypted) throws GeneralSecurityException {
        if (encrypted.length<NONCE_BYTES+16) throw new GeneralSecurityException("Invalid encrypted value");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,encrypted,0,NONCE_BYTES));
        cipher.updateAAD(aad);
        return cipher.doFinal(encrypted,NONCE_BYTES,encrypted.length-NONCE_BYTES);
    }
}
