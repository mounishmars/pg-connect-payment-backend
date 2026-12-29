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
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
class OwnerMfaService {
    private static final Logger LOG=LoggerFactory.getLogger(OwnerMfaService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final String keyFile;

    private static final class State {
        final byte[] secret;
        final boolean confirmed;
        final long lastStep;
        final int failures;
        final boolean locked;
        final boolean lockExpired;

        State(byte[] secret,boolean confirmed,long lastStep,int failures,boolean locked,boolean lockExpired) {
            this.secret=secret;
            this.confirmed=confirmed;
            this.lastStep=lastStep;
            this.failures=failures;
            this.locked=locked;
            this.lockExpired=lockExpired;
        }
    }
    record Result(HttpStatus status,String message,Map<String,Object> body) {
        static Result ok(Map<String,Object> body) { return new Result(HttpStatus.OK,null,body); }
        static Result fail(HttpStatus status,String message) { return new Result(status,message,null); }
    }

    OwnerMfaService(JdbcTemplate jdbc,TransactionTemplate transactions,@Value("${OWNER_MFA_KEY_FILE:}") String keyFile) {
        this.jdbc=jdbc;
        this.transactions=transactions;
        this.keyFile=keyFile;
    }

    Map<String,Object> status(UUID user,boolean verified) {
        var rows=jdbc.query("SELECT confirmed FROM owner_mfa WHERE user_id=?",
                (rs,row)->rs.getBoolean(1),user);
        return Map.of("enrolled",!rows.isEmpty() && rows.get(0),
                "pending",!rows.isEmpty() && !rows.get(0),"verified",verified);
    }

    Map<String,Object> begin(UUID user,long authTime) {
        long now=Instant.now().getEpochSecond();
        if (authTime<=0 || authTime>now+60 || now-authTime>300)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Sign out and sign in again before setting up your authenticator");
        SecureValueCipher cipher=cipher();
        Result result=transactions.execute(status -> {
            lockUser(user);
            if (state(user)!=null)
                return Result.fail(HttpStatus.CONFLICT,"Authenticator setup already exists; contact an administrator for recovery");
            byte[] secret=AuthenticatorCodes.newSecret();
            try {
                jdbc.update("INSERT INTO owner_mfa(user_id,secret_encrypted) VALUES (?,?)",
                        user,cipher.encrypt(aad(user),secret));
            } catch (GeneralSecurityException e) {
                LOG.error("Owner authenticator encryption failed",e);
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Authenticator setup unavailable",e);
            }
            return Result.ok(Map.of("secret",AuthenticatorCodes.encode(secret)));
        });
        return unwrap(result);
    }

    Map<String,Object> verify(UUID user,String code,long authTime,boolean confirming) {
        SecureValueCipher cipher=cipher();
        Result result=transactions.execute(status -> {
            lockUser(user);
            State state=state(user);
            if (state==null || state.confirmed==confirming)
                return Result.fail(HttpStatus.CONFLICT,confirming ? "Authenticator setup is not pending" : "Authenticator setup is required");
            if (state.locked) return Result.fail(HttpStatus.TOO_MANY_REQUESTS,"Too many attempts; try again later");
            int failures=state.lockExpired ? 0 : state.failures;
            final long step;
            try {
                byte[] secret=cipher.decrypt(aad(user),state.secret);
                step=AuthenticatorCodes.matchingStep(secret,code,state.lastStep);
            } catch (GeneralSecurityException e) {
                LOG.error("Owner authenticator verification failed",e);
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Authenticator verification unavailable",e);
            }
            if (step<0) {
                int next=failures+1;
                jdbc.update("""
                        UPDATE owner_mfa SET failed_attempts=?,locked_until=CASE WHEN ?>=5 THEN now()+interval '15 minutes' ELSE NULL END
                        WHERE user_id=?
                        """,next,next,user);
                return Result.fail(next>=5 ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.BAD_REQUEST,
                        next>=5 ? "Too many attempts; try again later" : "Invalid verification code");
            }
            jdbc.update("UPDATE owner_mfa SET confirmed=true,last_used_step=?,failed_attempts=0,locked_until=NULL WHERE user_id=?",step,user);
            jdbc.update("DELETE FROM owner_mfa_sessions WHERE user_id=? AND expires_at<=now()",user);
            String token=Tokens.random();
            jdbc.update("""
                    INSERT INTO owner_mfa_sessions(token_hash,user_id,firebase_auth_time,expires_at)
                    VALUES (?,?,?,now()+interval '8 hours')
                    """,Tokens.hash(token),user,authTime);
            return Result.ok(Map.of("ownerSession",token,"expiresInSeconds",28800));
        });
        return unwrap(result);
    }

    private void lockUser(UUID user) {
        var ids=jdbc.queryForList("""
                SELECT u.id FROM users u WHERE u.id=? AND u.deleted_at IS NULL
                  AND EXISTS(SELECT 1 FROM owner_profiles o WHERE o.user_id=u.id) FOR UPDATE
                """,UUID.class,user);
        if (ids.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Approved owner access required");
    }

    private State state(UUID user) {
        var rows=jdbc.query("""
                SELECT secret_encrypted,confirmed,last_used_step,failed_attempts,
                  COALESCE(locked_until>now(),false),COALESCE(locked_until<=now(),false)
                FROM owner_mfa WHERE user_id=? FOR UPDATE
                """,(rs,row)->new State(rs.getBytes(1),rs.getBoolean(2),rs.getLong(3),rs.getInt(4),
                rs.getBoolean(5),rs.getBoolean(6)),user);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private SecureValueCipher cipher() {
        try {
            return SecureValueCipher.fromKeyFile(keyFile);
        } catch (IOException e) {
            LOG.error("Owner authenticator key unavailable",e);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Authenticator verification unavailable",e);
        }
    }

    private byte[] aad(UUID user) { return ("owner-mfa-v1\n"+user).getBytes(StandardCharsets.UTF_8); }

    private Map<String,Object> unwrap(Result result) {
        if (result==null) throw new IllegalStateException("Authenticator transaction returned no result");
        if (result.status()!=HttpStatus.OK) throw new ResponseStatusException(result.status(),result.message());
        return result.body();
    }
}
