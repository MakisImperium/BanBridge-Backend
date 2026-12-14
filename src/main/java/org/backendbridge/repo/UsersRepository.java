package org.backendbridge.repo;

import org.backendbridge.Db;
import org.backendbridge.PasswordUtil;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;


/**
 * Manages web admin users (not Minecraft players).
 *
 * Password policy:
 * - raw passwords are accepted only at API boundary
 * - only PBKDF2 hashes are stored in DB (password_hash)
 */
public final class UsersRepository {

    private final Db db;
    private final org.backendbridge.SecretBox box;

    public UsersRepository(Db db, org.backendbridge.SecretBox box) {
        this.db = db;
        this.box = box;
    }

    /**
     * Ensures 'root' exists with admin role.
     * If rootPasswordHash is blank, a random password is generated and printed once.
     */
    public void ensureRootExists(String rootPasswordHash) throws Exception {
        try (Connection c = db.getConnection()) {
            if (userExists(c, "root")) return;

            String usedHash = rootPasswordHash;
            if (usedHash == null || usedHash.isBlank()) {
                String plain = generateRootPassword();
                usedHash = PasswordUtil.hashPbkdf2(plain);

                System.out.println("[BackendBridgeService] Created protected 'root' user.");
                System.out.println("[BackendBridgeService] Root password (save it now): " + plain);
            }

            long adminRoleId = roleIdByKey(c, "admin");
            if (adminRoleId <= 0) throw new IllegalStateException("admin role missing");

            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO web_users(username, password_hash, role_id, is_protected) VALUES(?, ?, ?, 1)"
            )) {
                ps.setString(1, "root");
                ps.setString(2, usedHash);
                ps.setLong(3, adminRoleId);
                ps.executeUpdate();
            }
        }
    }

    public record WebUserRow(long id, String username, boolean isProtected, boolean active, String roleName, boolean twoFactor) {}
    public record RoleOption(long id, String displayName) {}

    public List<WebUserRow> listUsers() throws Exception {
        String sql =
                "SELECT u.id, u.username, u.is_protected, u.disabled_at, r.display_name AS role_name, u.totp_secret IS NOT NULL AS tfa " +
                        "FROM web_users u " +
                        "JOIN web_roles r ON r.id = u.role_id " +
                        "ORDER BY u.is_protected DESC, u.username ASC " +
                        "LIMIT 500";
        List<WebUserRow> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new WebUserRow(
                        rs.getLong("id"),
                        rs.getString("username"),
                        rs.getInt("is_protected") == 1,
                        rs.getTimestamp("disabled_at") == null,
                        rs.getString("role_name"),
                        rs.getBoolean("tfa")
                ));
            }
        }
        return out;
    }

    public List<RoleOption> listRoles() throws Exception {
        List<RoleOption> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id, display_name FROM web_roles ORDER BY role_key ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(new RoleOption(rs.getLong(1), rs.getString(2)));
        }
        return out;
    }

    /** Für Auswahllisten: alle Benutzer außer root, der unangetastet bleibt. */
    public List<String> usernamesNonRoot() throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT username FROM web_users WHERE LOWER(username) <> 'root' ORDER BY username ASC LIMIT 2000"
             );
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String u = rs.getString(1);
                if (u != null && !u.isBlank()) out.add(u);
            }
        }
        return out;
    }

    /** Rollenname des Benutzers, für die Kontoseite. */
    public String roleNameOf(String username) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT r.display_name FROM web_users u JOIN web_roles r ON r.id=u.role_id WHERE u.username=? LIMIT 1")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "";
            }
        }
    }

    public void createUserRaw(String username, String rawPassword, long roleId) throws Exception {
        if (username == null || username.isBlank()) throw new IllegalArgumentException("username missing");
        String u = username.trim();
        if ("root".equalsIgnoreCase(u)) throw new IllegalArgumentException("root is reserved");

        PasswordUtil.checkNewPassword(u, rawPassword);

        if (roleId <= 0) throw new IllegalArgumentException("roleId missing");

        String hash = PasswordUtil.hashPbkdf2(rawPassword);

        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO web_users(username, password_hash, role_id, is_protected) VALUES(?, ?, ?, 0)"
             )) {
            ps.setString(1, u);
            ps.setString(2, hash);
            ps.setLong(3, roleId);
            ps.executeUpdate();
        }
    }

    public void setUserRole(String username, long roleId) throws Exception {
        if (username == null || username.isBlank()) throw new IllegalArgumentException("username missing");
        if (roleId <= 0) throw new IllegalArgumentException("roleId missing");

        String u = username.trim();
        if ("root".equalsIgnoreCase(u)) throw new IllegalArgumentException("root role cannot be changed");

        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE web_users SET role_id=?, updated_at=CURRENT_TIMESTAMP(3) WHERE username=? LIMIT 1"
             )) {
            ps.setLong(1, roleId);
            ps.setString(2, u);
            ps.executeUpdate();
        }
    }

    /** Passwort-Reset durch einen Admin; root ist ausgenommen (nur über die Konsole, siehe {@link #resetPasswordRaw}). */
    public void resetPasswordByAdmin(String username, String rawPassword) throws Exception {
        if (username != null && "root".equalsIgnoreCase(username.trim())) {
            throw new IllegalArgumentException("root can only be reset from the console");
        }
        resetPasswordRaw(username, rawPassword);
    }

    public void resetPasswordRaw(String username, String rawPassword) throws Exception {
        if (username == null || username.isBlank()) throw new IllegalArgumentException("username missing");
        String u = username.trim();

        PasswordUtil.checkNewPassword(u, rawPassword);

        String newHash = PasswordUtil.hashPbkdf2(rawPassword);

        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE web_users SET password_hash=?, updated_at=CURRENT_TIMESTAMP(3) WHERE username=? LIMIT 1"
             )) {
            ps.setString(1, newHash);
            ps.setString(2, u);
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("user not found");
        }
    }

    public void changeOwnPassword(String username, String currentPassword, String newPassword) throws Exception {
        String u = (username == null) ? "" : username.trim();
        if (u.isBlank()) throw new IllegalArgumentException("username missing");

        PasswordUtil.checkNewPassword(u, newPassword);

        String existingHash;
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT password_hash, disabled_at FROM web_users WHERE username=? LIMIT 1"
             )) {
            ps.setString(1, u);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("user not found");
                if (rs.getTimestamp("disabled_at") != null) throw new IllegalArgumentException("user disabled");
                existingHash = rs.getString("password_hash");
            }
        }

        if (!PasswordUtil.verifyPbkdf2(currentPassword, existingHash)) {
            throw new IllegalArgumentException("current password invalid");
        }

        String newHash = PasswordUtil.hashPbkdf2(newPassword);
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE web_users SET password_hash=?, updated_at=CURRENT_TIMESTAMP(3) WHERE username=? LIMIT 1"
             )) {
            ps.setString(1, newHash);
            ps.setString(2, u);
            ps.executeUpdate();
        }
    }

    // ---------------------------------------------------------------- 2FA

    public String totpSecret(String username) throws Exception {
        return box.open(column(username, "totp_secret"), username);
    }

    public String totpPending(String username) throws Exception {
        return box.open(column(username, "totp_pending"), username);
    }

    /** Startet die Einrichtung: neues Geheimnis, erst nach bestätigtem Code aktiv. */
    public String startTotp(String username) throws Exception {
        String secret = org.backendbridge.Totp.newSecret();
        update(username, "UPDATE web_users SET totp_pending=? WHERE username=?", box.seal(secret, username));
        return secret;
    }

    public void confirmTotp(String username) throws Exception {
        update(username, "UPDATE web_users SET totp_secret=totp_pending, totp_pending=NULL WHERE username=? AND totp_pending IS NOT NULL", null);
    }

    public void disableTotp(String username) throws Exception {
        update(username, "UPDATE web_users SET totp_secret=NULL, totp_pending=NULL WHERE username=?", null);
    }

    /**
     * Verschlüsselt beim Start alle noch im Klartext gespeicherten TOTP-Geheimnisse, sobald ein dataKey gesetzt ist.
     *
     * @return Anzahl umgestellter Benutzer
     */
    public int sealLegacyTotpSecrets() throws Exception {
        if (!box.enabled()) return 0;
        int n = 0;
        try (Connection c = db.getConnection()) {
            List<String[]> rows = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT username, totp_secret, totp_pending FROM web_users WHERE totp_secret NOT LIKE 'gcm1$%' OR totp_pending NOT LIKE 'gcm1$%'");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3)});
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE web_users SET totp_secret=?, totp_pending=? WHERE username=?")) {
                for (String[] r : rows) {
                    ps.setString(1, r[1] == null || r[1].startsWith(org.backendbridge.SecretBox.PREFIX) ? r[1] : box.seal(r[1], r[0]));
                    ps.setString(2, r[2] == null || r[2].startsWith(org.backendbridge.SecretBox.PREFIX) ? r[2] : box.seal(r[2], r[0]));
                    ps.setString(3, r[0]);
                    n += ps.executeUpdate();
                }
            }
        }
        return n;
    }

    private String column(String username, String col) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT " + col + " FROM web_users WHERE username=?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private void update(String username, String sql, String value) throws Exception {
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            if (value != null) ps.setString(i++, value);
            ps.setString(i, username);
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("user not found");
        }
    }

    private static boolean userExists(Connection c, String username) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM web_users WHERE username=? LIMIT 1")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) { return rs.next(); }
        }
    }

    private static long roleIdByKey(Connection c, String roleKey) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM web_roles WHERE role_key=? LIMIT 1")) {
            ps.setString(1, roleKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        }
    }

    private static String generateRootPassword() {
        byte[] b = new byte[18];
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
}