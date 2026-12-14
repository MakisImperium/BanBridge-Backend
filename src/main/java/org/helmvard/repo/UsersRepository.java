package org.helmvard.repo;

import org.helmvard.Db;
import org.helmvard.PasswordUtil;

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
    private final org.helmvard.SecretBox box;

    public UsersRepository(Db db, org.helmvard.SecretBox box) {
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

                System.out.println("[Helmvard] Created protected 'root' user.");
                System.out.println("[Helmvard] Root password (save it now): " + plain);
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

    public record RoleOption(long id, String displayName) {}

    public List<RoleOption> listRoles() throws Exception {
        List<RoleOption> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT id, display_name FROM web_roles ORDER BY role_key ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(new RoleOption(rs.getLong(1), rs.getString(2)));
        }
        return out;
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
                     "UPDATE web_users SET password_hash=?, must_change_password=0, updated_at=CURRENT_TIMESTAMP(3) WHERE username=? LIMIT 1"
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
        String secret = org.helmvard.Totp.newSecret();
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
                    ps.setString(1, r[1] == null || r[1].startsWith(org.helmvard.SecretBox.PREFIX) ? r[1] : box.seal(r[1], r[0]));
                    ps.setString(2, r[2] == null || r[2].startsWith(org.helmvard.SecretBox.PREFIX) ? r[2] : box.seal(r[2], r[0]));
                    ps.setString(3, r[0]);
                    n += ps.executeUpdate();
                }
            }
        }
        return n;
    }

    // ---------------------------------------------------------------- Team und Profile

    public record TeamMember(long id, String username, String displayName, String roleKey, String roleName, long roleId,
                             boolean isProtected, boolean active, boolean twoFactor, int avatarVersion,
                             String lastSeenIso, String createdIso, String bio, boolean mustChangePassword) {
        /** Anzeigename, sonst Benutzername. */
        public String label() {
            return displayName == null || displayName.isBlank() ? username : displayName;
        }
    }

    private static final String MEMBER_SQL =
            "SELECT u.id, u.username, u.display_name, r.role_key, r.display_name, r.id, u.is_protected, u.disabled_at, " +
                    "u.totp_secret IS NOT NULL, u.avatar_version, u.last_seen_at, u.created_at, u.bio, u.must_change_password " +
                    "FROM web_users u JOIN web_roles r ON r.id = u.role_id ";

    private static TeamMember member(ResultSet rs) throws Exception {
        return new TeamMember(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6),
                rs.getInt(7) == 1, rs.getTimestamp(8) == null, rs.getBoolean(9), rs.getInt(10),
                org.helmvard.adminui.AdminUiUtil.toIsoNullable(rs.getTimestamp(11)),
                org.helmvard.adminui.AdminUiUtil.toIsoNullable(rs.getTimestamp(12)), rs.getString(13), rs.getBoolean(14));
    }

    public List<TeamMember> team() throws Exception {
        List<TeamMember> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(MEMBER_SQL + "ORDER BY u.disabled_at IS NOT NULL, u.is_protected DESC, COALESCE(u.display_name, u.username) LIMIT 2000");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) out.add(member(rs));
        }
        return out;
    }

    /** Profil eines Teammitglieds oder null. */
    public TeamMember member(String username) throws Exception {
        if (username == null || username.isBlank()) return null;
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(MEMBER_SQL + "WHERE u.username = ?")) {
            ps.setString(1, username.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? member(rs) : null;
            }
        }
    }

    public void updateProfile(String username, String displayName, String bio) throws Exception {
        String dn = displayName == null ? "" : displayName.strip();
        String b = bio == null ? "" : bio.strip();
        if (dn.length() > 64) throw new IllegalArgumentException("display name too long");
        if (b.length() > 280) throw new IllegalArgumentException("bio too long");
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("UPDATE web_users SET display_name=?, bio=? WHERE username=?")) {
            ps.setString(1, dn.isEmpty() ? null : dn);
            ps.setString(2, b.isEmpty() ? null : b);
            ps.setString(3, username);
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("user not found");
        }
    }

    /** {@code png} null entfernt das Bild. Die Version wechselt, damit Browser kein altes Bild aus dem Cache zeigen. */
    public void setAvatar(String username, byte[] png) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(png == null
                     ? "UPDATE web_users SET avatar=NULL, avatar_version=0 WHERE username=?"
                     : "UPDATE web_users SET avatar=?, avatar_version=avatar_version+1 WHERE username=?")) {
            int i = 1;
            if (png != null) ps.setBytes(i++, png);
            ps.setString(i, username);
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("user not found");
        }
    }

    public byte[] avatar(String username) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT avatar FROM web_users WHERE username=? AND avatar IS NOT NULL")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getBytes(1) : null;
            }
        }
    }

    /** Sperren entzieht sofort den Zugang (Sitzungen gelten nur für aktive Benutzer); root ist ausgenommen. */
    public void setDisabled(String username, boolean disabled) throws Exception {
        if (username == null || "root".equalsIgnoreCase(username.trim())) throw new IllegalArgumentException("root cannot be disabled");
        update(username.trim(), disabled
                ? "UPDATE web_users SET disabled_at=CURRENT_TIMESTAMP(3) WHERE username=? AND is_protected=0"
                : "UPDATE web_users SET disabled_at=NULL WHERE username=?", null);
    }

    public void setMustChangePassword(String username, boolean value) throws Exception {
        update(username, "UPDATE web_users SET must_change_password=" + (value ? 1 : 0) + " WHERE username=?", null);
    }

    public void markOnboarded(String username) throws Exception {
        update(username, "UPDATE web_users SET onboarded_at=COALESCE(onboarded_at, CURRENT_TIMESTAMP(3)) WHERE username=?", null);
    }

    public boolean onboarded(String username) throws Exception {
        return column(username, "onboarded_at") != null;
    }

    public boolean hasUsers() throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT 1 FROM web_users LIMIT 1");
             ResultSet rs = ps.executeQuery()) {
            return rs.next();
        }
    }

    public long adminRoleId() throws Exception {
        try (Connection c = db.getConnection()) {
            return roleIdByKey(c, "admin");
        }
    }

    /** Startpasswort für neue oder zurückgesetzte Konten, gut abzulesen: vier Gruppen ohne verwechselbare Zeichen. */
    public static String generatePassword() {
        String alphabet = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder(19);
        for (int i = 0; i < 16; i++) {
            if (i > 0 && i % 4 == 0) sb.append('-');
            sb.append(alphabet.charAt(r.nextInt(alphabet.length())));
        }
        return sb.toString();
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