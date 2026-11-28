package org.example;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Accounts implements ApplicationRunner {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITERATIONS = 600_000;
    private final JdbcClient db;
    private final Environment environment;
    private final String dummyHash = hash("unused");

    Accounts(JdbcClient db, Environment environment) {
        this.db = db;
        this.environment = environment;
    }

    Long authenticate(String login, String password) {
        if (login.length() > 128 || password.length() > 256) {
            return null;
        }
        var account = db.sql("SELECT id, password_hash FROM app_user WHERE login = ?")
                .param(login)
                .query((rs, row) -> new Account(rs.getLong(1), rs.getString(2))).optional();
        String[] stored = account.map(Account::hash).orElse(dummyHash).split("\\$", 2);
        var decoder = Base64.getDecoder();
        boolean matches = MessageDigest.isEqual(
                derive(password, decoder.decode(stored[0])), decoder.decode(stored[1]));
        return matches ? account.map(Account::id).orElse(null) : null;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        String password = environment.getProperty("DEMO_PASSWORD");
        if (password == null || password.isBlank()) {
            return;
        }
        if (password.length() < 8 || password.length() > 256) {
            throw new IllegalArgumentException("DEMO_PASSWORD must contain 8 to 256 characters");
        }
        for (String login : new String[]{"student01", "staff01"}) {
            db.sql("""
                    INSERT INTO app_user (login, password_hash) VALUES (?, ?)
                    ON CONFLICT (login) DO NOTHING
                    """).params(login, hash(password)).update();
        }
        db.sql("LOCK TABLE room IN SHARE ROW EXCLUSIVE MODE").update();
        db.sql("""
                INSERT INTO room (name, building, capacity)
                SELECT demo.name, demo.building, demo.capacity
                FROM (VALUES ('Переговорная А', 'Корпус 1', 8),
                             ('Переговорная Б', 'Корпус 2', 12)) AS demo(name, building, capacity)
                WHERE NOT EXISTS (
                    SELECT 1 FROM room r WHERE r.name = demo.name AND r.building = demo.building
                )
                """).update();
    }

    private static String hash(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        var encoder = Base64.getEncoder();
        return encoder.encodeToString(salt) + "$" + encoder.encodeToString(derive(password, salt));
    }

    private static byte[] derive(String password, byte[] salt) {
        var spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot derive password hash", ex);
        } finally {
            spec.clearPassword();
        }
    }

    private record Account(long id, String hash) {}
}
