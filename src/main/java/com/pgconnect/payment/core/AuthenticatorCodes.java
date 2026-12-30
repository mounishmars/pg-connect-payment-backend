package com.pgconnect.payment.core;

import com.eatthepath.otp.TimeBasedOneTimePasswordGenerator;
import org.apache.commons.codec.binary.Base32;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;

final class AuthenticatorCodes {
    private static final SecureRandom RANDOM=new SecureRandom();
    private static final TimeBasedOneTimePasswordGenerator TOTP=new TimeBasedOneTimePasswordGenerator();
    private AuthenticatorCodes() {}

    static byte[] newSecret() {
        byte[] secret=new byte[20];
        RANDOM.nextBytes(secret);
        return secret;
    }

    static String encode(byte[] secret) {
        return new Base32().encodeToString(secret);
    }

    static long matchingStep(byte[] secret,String code,long lastStep) throws GeneralSecurityException {
        long now=Instant.now().getEpochSecond()/30;
        long matched=-1;
        var key=new SecretKeySpec(secret,TOTP.getAlgorithm());
        for (long step=now-1; step<=now+1; step++) {
            String expected=TOTP.generateOneTimePasswordString(key,Instant.ofEpochSecond(step*30));
            if (step>lastStep && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                    code.getBytes(StandardCharsets.US_ASCII))) matched=step;
        }
        return matched;
    }
}
