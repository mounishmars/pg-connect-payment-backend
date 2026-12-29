package com.pgconnect.payment.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;

@Service
class AdminMfaService {
    private static final Logger LOG=LoggerFactory.getLogger(AdminMfaService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final String keyFile;

    private static final class State {
        final byte[] secret;
        final boolean confirmed;
        final long lastStep;
        final String enrollmentHash;
        final boolean enrollmentValid;
        final int failures;
        final boolean locked;
        final boolean lockExpired;

        State(byte[] secret,boolean confirmed,long lastStep,String enrollmentHash,
              boolean enrollmentValid,int failures,boolean locked,boolean lockExpired) {
            this.secret=secret;
            this.confirmed=confirmed;
            this.lastStep=lastStep;
            this.enrollmentHash=enrollmentHash;
            this.enrollmentValid=enrollmentValid;
            this.failures=failures;
            this.locked=locked;
            this.lockExpired=lockExpired;
        }
    }
    record Result(HttpStatus status,String message,Map<String,Object> body) {
        static Result ok(Map<String,Object> body) { return new Result(HttpStatus.OK,null,body); }
        static Result fail(HttpStatus status,String message) { return new Result(status,message,null); }
    }

    AdminMfaService(JdbcTemplate jdbc,TransactionTemplate transactions,
                    @Value("${ADMIN_MFA_KEY_FILE:}") String keyFile) {
        this.jdbc=jdbc;
        this.transactions=transactions;
        this.keyFile=keyFile;
    }

    boolean enrolled(UUID user) {
        return jdbc.queryForObject("SELECT count(*) FROM admin_mfa WHERE user_id=? AND confirmed",Long.class,user)>0;
    }

    boolean pending(UUID user) {
        return jdbc.queryForObject("SELECT count(*) FROM admin_mfa WHERE user_id=? AND NOT confirmed AND secret_encrypted IS NOT NULL",Long.class,user)>0;
    }

    Map<String,Object> begin(UUID user,String code) {
        SecureValueCipher cipher=cipher();
        Result result=transactions.execute(status -> {
            State state=lock(user);
            if (state==null || state.confirmed || !state.enrollmentValid || state.enrollmentHash==null)
                return Result.fail(HttpStatus.FORBIDDEN,"A valid operator setup code is required");
            if (state.locked) return Result.fail(HttpStatus.TOO_MANY_REQUESTS,"Too many attempts; try again later");
            if (!MessageDigest.isEqual(Tokens.hash(code).getBytes(StandardCharsets.US_ASCII),
                    state.enrollmentHash.getBytes(StandardCharsets.US_ASCII))) return failed(user,state.failures);
            byte[] secret=AuthenticatorCodes.newSecret();
            final byte[] encrypted;
            try {
                encrypted=cipher.encrypt(aad(user),secret);
            } catch (GeneralSecurityException e) {
                LOG.error("Admin authenticator encryption failed",e);
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Authenticator setup unavailable",e);
            }
            jdbc.update("""
                    UPDATE admin_mfa SET secret_encrypted=?,enrollment_code_hash=NULL,enrollment_expires_at=NULL,
                      failed_attempts=0,locked_until=NULL WHERE user_id=?
                    """,encrypted,user);
            return Result.ok(Map.of("secret",AuthenticatorCodes.encode(secret)));
        });
        return unwrap(result);
    }

    Map<String,Object> verify(UUID user,String code,long authTime,boolean confirming) {
        SecureValueCipher cipher=cipher();
        Result result=transactions.execute(status -> {
            State state=lock(user);
            if (state==null || state.secret==null || state.confirmed==confirming)
                return Result.fail(HttpStatus.CONFLICT,confirming ? "Authenticator setup is not pending" : "Authenticator setup is required");
            if (state.locked) return Result.fail(HttpStatus.TOO_MANY_REQUESTS,"Too many attempts; try again later");
            final byte[] secret;
            try {
                secret=cipher.decrypt(aad(user),state.secret);
            } catch (GeneralSecurityException e) {
                LOG.error("Admin authenticator decryption failed",e);
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Authenticator verification unavailable",e);
            }
            long step=matchingStep(secret,code,state.lastStep);
            if (step<0) return failed(user,state.failures);
            jdbc.update("""
                    UPDATE admin_mfa SET confirmed=true,last_used_step=?,failed_attempts=0,locked_until=NULL WHERE user_id=?
                    """,step,user);
            jdbc.update("DELETE FROM admin_mfa_sessions WHERE user_id=? AND expires_at<=now()",user);
            String token=Tokens.random();
            jdbc.update("""
                    INSERT INTO admin_mfa_sessions(token_hash,user_id,firebase_auth_time,expires_at)
                    VALUES (?,?,?,now()+interval '8 hours')
                    """,Tokens.hash(token),user,authTime);
            return Result.ok(Map.of("adminSession",token,"expiresInSeconds",28800));
        });
        return unwrap(result);
    }

    private State lock(UUID user) {
        var users=jdbc.query("SELECT id FROM users WHERE id=? AND is_admin AND deleted_at IS NULL FOR SHARE",
                (rs,row)->rs.getObject(1,UUID.class),user);
        if (users.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Admin access required");
        var rows=jdbc.query("""
                SELECT secret_encrypted,confirmed,last_used_step,enrollment_code_hash,
                  COALESCE(enrollment_expires_at>now(),false),failed_attempts,COALESCE(locked_until>now(),false),
                  COALESCE(locked_until<=now(),false)
                FROM admin_mfa WHERE user_id=? FOR UPDATE
                """,(rs,row)->new State(rs.getBytes(1),rs.getBoolean(2),rs.getLong(3),rs.getString(4),
                rs.getBoolean(5),rs.getInt(6),rs.getBoolean(7),rs.getBoolean(8)),user);
        if (rows.isEmpty()) return null;
        State state=rows.get(0);
        if (!state.lockExpired) return state;
        jdbc.update("UPDATE admin_mfa SET failed_attempts=0,locked_until=NULL WHERE user_id=?",user);
        return new State(state.secret,state.confirmed,state.lastStep,state.enrollmentHash,
                state.enrollmentValid,0,false,false);
    }

    private Result failed(UUID user,int previousFailures) {
        int failures=previousFailures+1;
        jdbc.update("""
                UPDATE admin_mfa SET failed_attempts=?,locked_until=CASE WHEN ?>=5 THEN now()+interval '15 minutes' ELSE NULL END
                WHERE user_id=?
                """,failures,failures,user);
        return Result.fail(failures>=5 ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.BAD_REQUEST,
                failures>=5 ? "Too many attempts; try again later" : "Invalid verification code");
    }

    private long matchingStep(byte[] secret,String code,long lastStep) {
        try {
            return AuthenticatorCodes.matchingStep(secret,code,lastStep);
        } catch (GeneralSecurityException e) {
            LOG.error("Admin authenticator verification failed",e);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Authenticator verification unavailable",e);
        }
    }

    private SecureValueCipher cipher() {
        try {
            return SecureValueCipher.fromKeyFile(keyFile);
        } catch (IOException e) {
            LOG.error("Admin authenticator key unavailable",e);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Authenticator verification unavailable",e);
        }
    }

    private byte[] aad(UUID user) {
        return ("admin-mfa-v1\n"+user).getBytes(StandardCharsets.UTF_8);
    }

    private Map<String,Object> unwrap(Result result) {
        if (result==null) throw new IllegalStateException("Authenticator transaction returned no result");
        if (result.status()!=HttpStatus.OK) throw new ResponseStatusException(result.status(),result.message());
        return result.body();
    }
}
