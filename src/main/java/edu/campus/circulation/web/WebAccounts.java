package edu.campus.circulation.web;

import edu.campus.circulation.domain.Role;
import edu.campus.circulation.domain.User;
import edu.campus.circulation.repository.DatabaseManager;
import edu.campus.circulation.repository.JdbcUserRepository;
import edu.campus.circulation.repository.UniqueConstraintException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

final class WebAccounts {
    private static final String SCHEME = "pbkdf2-sha256-600000";
    private static final int ITERATIONS = 600_000;
    private final JdbcUserRepository users;
    private final SecureRandom random = new SecureRandom();
    private final byte[] dummySalt = new byte[16];

    WebAccounts(DatabaseManager database) {
        users = new JdbcUserRepository(database);
        random.nextBytes(dummySalt);
    }

    Optional<User> register(String username, String password) {
        if (username.regionMatches(true, 0, "student_", 0, "student_".length())) {
            throw new IllegalArgumentException("student_ 开头的用户名保留给演示身份。");
        }
        if (!validUsername(username)) throw new IllegalArgumentException("用户名须为 3–24 位字母、数字或下划线。");
        int length = password.codePointCount(0, password.length());
        if (length < 12 || length > 128 || password.isBlank() || password.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("密码须为 12–128 个字符，并且不能全为空格或包含控制字符。");
        }
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        var base64 = Base64.getEncoder();
        String hash = String.join("$", SCHEME, base64.encodeToString(salt), base64.encodeToString(derive(password, salt)));
        Instant now = Instant.now();
        try {
            long id = users.insert(username, hash, Role.STUDENT, true, now);
            return Optional.of(new User(id, username, hash, Role.STUDENT, true, now));
        } catch (UniqueConstraintException duplicate) {
            return Optional.empty();
        }
    }

    Optional<User> login(String username, String password) {
        if (!validUsername(username) || password.length() > 256) return Optional.empty();
        var user = users.findByUsername(username).filter(WebAccounts::isAccount);
        if (user.isEmpty()) {
            derive(password, dummySalt);
            return Optional.empty();
        }
        String[] pieces = user.orElseThrow().passwordHash().split("\\$", -1);
        if (pieces.length != 3) return Optional.empty();
        var base64 = Base64.getDecoder();
        try {
            byte[] salt = base64.decode(pieces[1]);
            byte[] hash = base64.decode(pieces[2]);
            if (salt.length != 16 || hash.length != 32 || !MessageDigest.isEqual(hash, derive(password, salt))) {
                return Optional.empty();
            }
        } catch (IllegalArgumentException malformedHash) {
            return Optional.empty();
        }
        return user.filter(User::enabled);
    }

    Optional<User> activeAccount(long id) {
        return users.findById(id).filter(WebAccounts::isAccount).filter(User::enabled);
    }

    static boolean isAccount(User user) {
        return user.role() == Role.STUDENT && user.passwordHash().startsWith(SCHEME + "$");
    }

    private static boolean validUsername(String username) {
        return username.matches("[a-zA-Z0-9_]{3,24}");
    }

    private static byte[] derive(String password, byte[] salt) {
        char[] characters = password.toCharArray();
        var spec = new PBEKeySpec(characters, salt, ITERATIONS, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Password hashing unavailable", failure);
        } finally {
            spec.clearPassword();
            java.util.Arrays.fill(characters, '\0');
        }
    }
}
