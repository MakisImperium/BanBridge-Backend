package org.helmvard.repo;

import org.helmvard.Db;
import org.helmvard.LiveBus;
import org.helmvard.ServerAuth;
import org.helmvard.adminui.AdminUiUtil;

import java.security.KeyFactory;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Teamchat mit Ende-zu-Ende-Verschlüsselung.
 *
 * <p>Ver- und Entschlüsselung passiert ausschließlich im Browser (assets/chat.js). Der Server verwaltet nur
 * Mitgliedschaften, öffentliche Schlüssel, verpackte Kanalschlüssel und Chiffretexte. Er prüft, wer was darf,
 * kann aber keine Nachricht lesen. Sichtbar für ihn bleiben Metadaten: wer, wann, in welchem Kanal.</p>
 */
public final class ChatRepository {

    private static final Pattern B64 = Pattern.compile("[A-Za-z0-9+/=_\\-]+");
    private static final int MAX_CIPHERTEXT = 96 * 1024;

    private final Db db;

    public ChatRepository(Db db) {
        this.db = db;
    }

    // ================================================================ Identität

    public record Identity(String publicKey, String fingerprint, String wrappedPrivate, String iv, String salt, int iterations) {}

    public Identity identity(String username) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT public_key, fingerprint, wrapped_private, wrap_iv, kdf_salt, kdf_iterations FROM chat_identities WHERE username=?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Identity(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getInt(6)) : null;
            }
        }
    }

    /** Legt das Schlüsselpaar an oder ersetzt es (neue Passphrase / Gerät verloren). Alte verpackte Schlüssel verfallen über den Fingerabdruck. */
    public void setIdentity(String username, String publicKey, String wrappedPrivate, String iv, String salt, int iterations) throws Exception {
        String fp = fingerprint(publicKey);
        b64(wrappedPrivate, 8192, "wrappedPrivate");
        b64(iv, 32, "iv");
        b64(salt, 64, "salt");
        if (iterations < 100_000 || iterations > 10_000_000) throw new IllegalArgumentException("iterations");
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO chat_identities(username, public_key, fingerprint, wrapped_private, wrap_iv, kdf_salt, kdf_iterations) VALUES(?,?,?,?,?,?,?) " +
                             "ON DUPLICATE KEY UPDATE public_key=VALUES(public_key), fingerprint=VALUES(fingerprint), wrapped_private=VALUES(wrapped_private), " +
                             "wrap_iv=VALUES(wrap_iv), kdf_salt=VALUES(kdf_salt), kdf_iterations=VALUES(kdf_iterations)")) {
            ps.setString(1, username);
            ps.setString(2, publicKey);
            ps.setString(3, fp);
            ps.setString(4, wrappedPrivate);
            ps.setString(5, iv);
            ps.setString(6, salt);
            ps.setInt(7, iterations);
            ps.executeUpdate();
        }
        LiveBus.publishInvalidate("chat");
    }

    /** SHA-256 des öffentlichen Schlüssels (SPKI); nur echte P-256-Schlüssel werden angenommen. */
    public static String fingerprint(String publicKeyB64) {
        b64(publicKeyB64, 512, "publicKey");
        try {
            byte[] spki = Base64.getDecoder().decode(publicKeyB64);
            var key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
            if (!(key instanceof ECPublicKey ec) || ec.getParams().getCurve().getField().getFieldSize() != 256) throw new IllegalArgumentException("publicKey");
            return ServerAuth.sha256Hex(publicKeyB64);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("publicKey");
        }
    }

    private static void b64(String v, int max, String field) {
        if (v == null || v.isEmpty() || v.length() > max || !B64.matcher(v).matches()) throw new IllegalArgumentException(field);
    }

    // ================================================================ Verzeichnis und Kanäle

    public record Person(String username, String label, int avatarVersion, String lastSeenIso, String publicKey, String fingerprint) {}

    /** Alle aktiven Teammitglieder mit Chat-Recht; ohne Schlüssel (noch nicht eingerichtet) fehlen publicKey/fingerprint. */
    public List<Person> directory() throws Exception {
        List<Person> out = new ArrayList<>();
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT u.username, COALESCE(u.display_name, u.username), u.avatar_version, u.last_seen_at, i.public_key, i.fingerprint " +
                             "FROM web_users u LEFT JOIN chat_identities i ON i.username = u.username " +
                             "WHERE u.disabled_at IS NULL AND EXISTS (SELECT 1 FROM web_role_permissions rp JOIN web_permissions p ON p.id = rp.perm_id " +
                             "  WHERE rp.role_id = u.role_id AND p.perm_key = 'chat.use') ORDER BY 2");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Person(rs.getString(1), rs.getString(2), rs.getInt(3), AdminUiUtil.toIsoNullable(rs.getTimestamp(4)),
                        rs.getString(5), rs.getString(6)));
            }
        }
        return out;
    }

    public record Channel(long id, String kind, String name, String topic, int keyVersion, String createdBy, String lastMessageIso,
                          List<String> members, long unread, long lastReadId) {}

    public List<Channel> channels(String username) throws Exception {
        Map<Long, Channel> byId = new LinkedHashMap<>();
        try (Connection c = db.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT ch.id, ch.kind, ch.name, ch.topic, ch.key_version, ch.created_by, ch.last_message_at, m.last_read_id, " +
                            "(SELECT COUNT(*) FROM chat_messages x WHERE x.channel_id = ch.id AND x.id > m.last_read_id AND x.sender <> m.username) " +
                            "FROM chat_channels ch JOIN chat_members m ON m.channel_id = ch.id AND m.username = ? " +
                            "ORDER BY COALESCE(ch.last_message_at, ch.created_at) DESC")) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        byId.put(rs.getLong(1), new Channel(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                                rs.getString(6), AdminUiUtil.toIsoNullable(rs.getTimestamp(7)), new ArrayList<>(), rs.getLong(9), rs.getLong(8)));
                    }
                }
            }
            if (!byId.isEmpty()) {
                String in = String.join(",", java.util.Collections.nCopies(byId.size(), "?"));
                try (PreparedStatement ps = c.prepareStatement("SELECT channel_id, username FROM chat_members WHERE channel_id IN (" + in + ") ORDER BY username")) {
                    int i = 1;
                    for (Long id : byId.keySet()) ps.setLong(i++, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) byId.get(rs.getLong(1)).members().add(rs.getString(2));
                    }
                }
            }
        }
        return new ArrayList<>(byId.values());
    }

    public long unreadTotal(String username) throws Exception {
        try (Connection c = db.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT COUNT(*) FROM chat_members m JOIN chat_messages x ON x.channel_id = m.channel_id AND x.id > m.last_read_id AND x.sender <> m.username " +
                             "WHERE m.username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    public long createChannel(String actor, String name, String topic, List<String> members) throws Exception {
        String n = name == null ? "" : name.strip();
        String t = topic == null ? "" : topic.strip();
        if (n.isEmpty() || n.length() > 64) throw new IllegalArgumentException("Kanalname: 1 bis 64 Zeichen");
        if (t.length() > 256) throw new IllegalArgumentException("Thema: höchstens 256 Zeichen");
        Set<String> all = new LinkedHashSet<>(members == null ? List.of() : members);
        all.add(actor);
        requireChatUsers(all);
        try (Connection c = db.getConnection()) {
            long id;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO chat_channels(kind, name, topic, created_by) VALUES('CHANNEL', ?, ?, ?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, n);
                ps.setString(2, t.isEmpty() ? null : t);
                ps.setString(3, actor);
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) {
                    k.next();
                    id = k.getLong(1);
                }
            }
            addMembers(c, id, all);
            LiveBus.publishInvalidate("chat");
            return id;
        }
    }

    /** Direktnachricht: gibt es den Chat schon, kommt er zurück, sonst wird er angelegt. */
    public long directChannel(String actor, String other) throws Exception {
        if (other == null || other.equals(actor)) throw new IllegalArgumentException("Empfänger fehlt");
        requireChatUsers(Set.of(actor, other));
        String dmKey = new TreeSet<>(List.of(actor, other)).toString();
        try (Connection c = db.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM chat_channels WHERE dm_key=?")) {
                ps.setString(1, dmKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getLong(1);
                }
            }
            long id;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT IGNORE INTO chat_channels(kind, dm_key, created_by) VALUES('DM', ?, ?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, dmKey);
                ps.setString(2, actor);
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) {
                    if (!k.next()) return directChannel(actor, other); // gleichzeitig angelegt: den vorhandenen nehmen
                    id = k.getLong(1);
                }
            }
            addMembers(c, id, Set.of(actor, other));
            LiveBus.publishInvalidate("chat");
            return id;
        }
    }

    /** Mitglieder ändern (nur Kanäle, keine Direktnachrichten). Wer entfernt wird, liest künftige Nachrichten nicht mehr: neue Schlüsselversion. */
    public void updateMembers(String actor, long channelId, List<String> add, List<String> remove, boolean canManageAll) throws Exception {
        try (Connection c = db.getConnection()) {
            String kind, createdBy;
            try (PreparedStatement ps = c.prepareStatement("SELECT kind, created_by FROM chat_channels WHERE id=?")) {
                ps.setLong(1, channelId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new IllegalArgumentException("Kanal nicht gefunden");
                    kind = rs.getString(1);
                    createdBy = rs.getString(2);
                }
            }
            boolean leavingOnly = (add == null || add.isEmpty()) && remove != null && remove.equals(List.of(actor));
            if (!"CHANNEL".equals(kind)) throw new IllegalArgumentException("Direktnachrichten haben feste Mitglieder");
            if (!isMember(c, channelId, actor)) throw new IllegalArgumentException("Kein Mitglied");
            if (!leavingOnly && !canManageAll && !actor.equals(createdBy)) throw new IllegalArgumentException("Nur wer den Kanal angelegt hat, ändert Mitglieder");

            if (add != null && !add.isEmpty()) {
                requireChatUsers(new LinkedHashSet<>(add));
                addMembers(c, channelId, new LinkedHashSet<>(add));
            }
            if (remove != null && !remove.isEmpty()) {
                int removed = 0;
                try (PreparedStatement ps = c.prepareStatement("DELETE FROM chat_members WHERE channel_id=? AND username=?")) {
                    for (String u : remove) {
                        ps.setLong(1, channelId);
                        ps.setString(2, u);
                        removed += ps.executeUpdate();
                    }
                }
                if (removed > 0) {
                    try (PreparedStatement ps = c.prepareStatement("UPDATE chat_channels SET key_version = key_version + 1 WHERE id=?")) {
                        ps.setLong(1, channelId);
                        ps.executeUpdate();
                    }
                }
            }
        }
        LiveBus.publishInvalidate("chat");
    }

    private static void addMembers(Connection c, long channelId, Set<String> users) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("INSERT IGNORE INTO chat_members(channel_id, username) VALUES(?, ?)")) {
            for (String u : users) {
                ps.setLong(1, channelId);
                ps.setString(2, u);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void requireChatUsers(Set<String> users) throws Exception {
        Set<String> allowed = new java.util.HashSet<>();
        for (Person p : directory()) allowed.add(p.username());
        for (String u : users) if (!allowed.contains(u)) throw new IllegalArgumentException("Unbekanntes Teammitglied: " + u);
    }

    private static boolean isMember(Connection c, long channelId, String username) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM chat_members WHERE channel_id=? AND username=?")) {
            ps.setLong(1, channelId);
            ps.setString(2, username);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    public boolean isMember(long channelId, String username) throws Exception {
        try (Connection c = db.getConnection()) {
            return isMember(c, channelId, username);
        }
    }

    // ================================================================ Kanalschlüssel

    /**
     * Schlüssel-Lage eines Kanals aus Sicht von {@code username}: eigene verpackte Schlüssel (nur gültige, d. h. zum aktuellen
     * Fingerabdruck passende) und welche Mitglieder für welche Versionen noch keinen gültigen Schlüssel haben.
     */
    public Map<String, Object> keys(String username, long channelId) throws Exception {
        try (Connection c = db.getConnection()) {
            if (!isMember(c, channelId, username)) throw new IllegalArgumentException("Kein Mitglied");
            int current;
            try (PreparedStatement ps = c.prepareStatement("SELECT key_version FROM chat_channels WHERE id=?")) {
                ps.setLong(1, channelId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    current = rs.getInt(1);
                }
            }
            Map<String, String> fpOf = new HashMap<>(), pubOf = new HashMap<>();
            List<String> members = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT m.username, i.fingerprint, i.public_key FROM chat_members m LEFT JOIN chat_identities i ON i.username = m.username WHERE m.channel_id=?")) {
                ps.setLong(1, channelId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        members.add(rs.getString(1));
                        if (rs.getString(2) != null) {
                            fpOf.put(rs.getString(1), rs.getString(2));
                            pubOf.put(rs.getString(1), rs.getString(3));
                        }
                    }
                }
            }
            List<Map<String, Object>> mine = new ArrayList<>();
            Set<Integer> versions = new TreeSet<>();
            Map<String, Set<Integer>> valid = new HashMap<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT version, recipient, recipient_fp, wrapped, wrapper_pub FROM chat_keys WHERE channel_id=?")) {
                ps.setLong(1, channelId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        int v = rs.getInt(1);
                        String r = rs.getString(2);
                        versions.add(v);
                        if (!rs.getString(3).equals(fpOf.get(r))) continue; // Empfänger hat inzwischen neue Schlüssel
                        valid.computeIfAbsent(r, k -> new TreeSet<>()).add(v);
                        if (r.equals(username)) mine.add(Map.of("version", v, "wrapped", rs.getString(4), "wrapperPub", rs.getString(5)));
                    }
                }
            }
            List<Map<String, Object>> missing = new ArrayList<>();
            for (String m : members) {
                if (!fpOf.containsKey(m)) continue; // noch ohne Schlüssel, bekommt sie nach der Einrichtung
                List<Integer> lack = new ArrayList<>();
                for (int v : versions) if (!valid.getOrDefault(m, Set.of()).contains(v)) lack.add(v);
                if (!lack.isEmpty()) missing.add(Map.of("username", m, "publicKey", pubOf.get(m), "fingerprint", fpOf.get(m), "versions", lack));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("keyVersion", current);
            out.put("needsInit", !versions.contains(current));
            out.put("mine", mine);
            out.put("missing", missing);
            List<Map<String, Object>> recipients = new ArrayList<>();
            for (String m : members) if (fpOf.containsKey(m)) recipients.add(Map.of("username", m, "publicKey", pubOf.get(m), "fingerprint", fpOf.get(m)));
            out.put("recipients", recipients);
            return out;
        }
    }

    public record Wrap(String recipient, String recipientFp, int version, String wrapped) {}

    /** Erste Verpackung einer neuen Schlüsselversion; nur einmal pro Version möglich (gleichzeitige Versuche: 409 beim Zweiten). */
    public boolean initKey(String actor, long channelId, int version, List<Wrap> wraps) throws Exception {
        Identity me = identity(actor);
        if (me == null) throw new IllegalArgumentException("Chat nicht eingerichtet");
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (!isMember(c, channelId, actor)) throw new IllegalArgumentException("Kein Mitglied");
                try (PreparedStatement ps = c.prepareStatement("SELECT key_version FROM chat_channels WHERE id=? FOR UPDATE")) {
                    ps.setLong(1, channelId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next() || rs.getInt(1) != version) throw new IllegalArgumentException("veraltete Schlüsselversion");
                    }
                }
                try (PreparedStatement ps = c.prepareStatement("SELECT 1 FROM chat_keys WHERE channel_id=? AND version=? LIMIT 1")) {
                    ps.setLong(1, channelId);
                    ps.setInt(2, version);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            c.rollback();
                            return false;
                        }
                    }
                }
                if (wraps.stream().noneMatch(w -> w.recipient().equals(actor))) throw new IllegalArgumentException("eigener Schlüssel fehlt");
                insertWraps(c, actor, me.publicKey(), channelId, wraps, version);
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
        LiveBus.publishInvalidate("chat");
        return true;
    }

    /** Gibt vorhandene Schlüssel an Mitglieder weiter, denen sie fehlen (neue Mitglieder, neue Geräteschlüssel). */
    public void share(String actor, long channelId, List<Wrap> wraps) throws Exception {
        Identity me = identity(actor);
        if (me == null) throw new IllegalArgumentException("Chat nicht eingerichtet");
        try (Connection c = db.getConnection()) {
            if (!isMember(c, channelId, actor)) throw new IllegalArgumentException("Kein Mitglied");
            insertWraps(c, actor, me.publicKey(), channelId, wraps, -1);
        }
        LiveBus.publishInvalidate("chat");
    }

    /** {@code onlyVersion} ≥ 0 erzwingt diese Version; Empfänger muss Mitglied sein und der Fingerabdruck stimmen. */
    private static void insertWraps(Connection c, String actor, String actorPub, long channelId, List<Wrap> wraps, int onlyVersion) throws Exception {
        if (wraps == null || wraps.isEmpty() || wraps.size() > 500) throw new IllegalArgumentException("keine Schlüssel");
        Map<String, String> fp = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT m.username, i.fingerprint FROM chat_members m JOIN chat_identities i ON i.username = m.username WHERE m.channel_id=?")) {
            ps.setLong(1, channelId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) fp.put(rs.getString(1), rs.getString(2));
            }
        }
        // REPLACE nur, wenn der vorhandene Schlüssel für einen alten Fingerabdruck war; gültige bleiben unangetastet
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO chat_keys(channel_id, version, recipient, recipient_fp, wrapper, wrapper_pub, wrapped) VALUES(?,?,?,?,?,?,?) " +
                        "ON DUPLICATE KEY UPDATE wrapper=IF(recipient_fp=VALUES(recipient_fp), wrapper, VALUES(wrapper)), " +
                        "wrapper_pub=IF(recipient_fp=VALUES(recipient_fp), wrapper_pub, VALUES(wrapper_pub)), " +
                        "wrapped=IF(recipient_fp=VALUES(recipient_fp), wrapped, VALUES(wrapped)), recipient_fp=VALUES(recipient_fp)")) {
            for (Wrap w : wraps) {
                if (onlyVersion >= 0 && w.version() != onlyVersion) throw new IllegalArgumentException("Version");
                if (w.version() < 1 || !w.recipientFp().equals(fp.get(w.recipient()))) continue; // kein Mitglied oder veralteter Schlüssel
                b64(w.wrapped(), 1024, "wrapped");
                ps.setLong(1, channelId);
                ps.setInt(2, w.version());
                ps.setString(3, w.recipient());
                ps.setString(4, w.recipientFp());
                ps.setString(5, actor);
                ps.setString(6, actorPub);
                ps.setString(7, w.wrapped());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    // ================================================================ Nachrichten

    public record Message(long id, String sender, int keyVersion, String iv, String ciphertext, String createdIso) {}

    /** Neueste zuerst bis {@code limit}; mit {@code afterId} nur neuere, mit {@code beforeId} ältere (Nachladen). */
    public List<Message> messages(String username, long channelId, long afterId, long beforeId, int limit) throws Exception {
        try (Connection c = db.getConnection()) {
            if (!isMember(c, channelId, username)) throw new IllegalArgumentException("Kein Mitglied");
            String sql = "SELECT id, sender, key_version, iv, ciphertext, created_at FROM chat_messages WHERE channel_id=? AND id > ?"
                    + (beforeId > 0 ? " AND id < ?" : "") + " ORDER BY id DESC LIMIT " + Math.max(1, Math.min(limit, 200));
            List<Message> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setLong(1, channelId);
                ps.setLong(2, afterId);
                if (beforeId > 0) ps.setLong(3, beforeId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Message(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5),
                                AdminUiUtil.toIso(rs.getTimestamp(6))));
                    }
                }
            }
            java.util.Collections.reverse(out);
            return out;
        }
    }

    public long send(String username, long channelId, int keyVersion, String iv, String ciphertext) throws Exception {
        b64(iv, 32, "iv");
        if (ciphertext == null || ciphertext.length() > MAX_CIPHERTEXT) throw new IllegalArgumentException("Nachricht zu lang");
        b64(ciphertext, MAX_CIPHERTEXT, "ciphertext");
        long id;
        try (Connection c = db.getConnection()) {
            if (!isMember(c, channelId, username)) throw new IllegalArgumentException("Kein Mitglied");
            try (PreparedStatement ps = c.prepareStatement("SELECT key_version FROM chat_channels WHERE id=?")) {
                ps.setLong(1, channelId);
                try (ResultSet rs = ps.executeQuery()) {
                    // alte Version nach einer Mitgliederänderung: der Absender muss erst den neuen Schlüssel holen
                    if (!rs.next() || rs.getInt(1) != keyVersion) throw new IllegalStateException("stale key");
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO chat_messages(channel_id, sender, key_version, iv, ciphertext) VALUES(?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, channelId);
                ps.setString(2, username);
                ps.setInt(3, keyVersion);
                ps.setString(4, iv);
                ps.setString(5, ciphertext);
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) {
                    k.next();
                    id = k.getLong(1);
                }
            }
            try (PreparedStatement ps = c.prepareStatement("UPDATE chat_channels SET last_message_at=CURRENT_TIMESTAMP(3) WHERE id=?")) {
                ps.setLong(1, channelId);
                ps.executeUpdate();
            }
            markRead(c, username, channelId, id);
        }
        LiveBus.publishInvalidate("chat");
        return id;
    }

    public void markRead(String username, long channelId, long lastId) throws Exception {
        try (Connection c = db.getConnection()) {
            markRead(c, username, channelId, lastId);
        }
    }

    private static void markRead(Connection c, String username, long channelId, long lastId) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE chat_members SET last_read_id=GREATEST(last_read_id, ?) WHERE channel_id=? AND username=?")) {
            ps.setLong(1, lastId);
            ps.setLong(2, channelId);
            ps.setString(3, username);
            ps.executeUpdate();
        }
    }
}
