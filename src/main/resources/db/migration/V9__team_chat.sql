-- Teamchat mit Ende-zu-Ende-Verschlüsselung. Der Server speichert nur öffentliche Schlüssel,
-- verpackte (verschlüsselte) Schlüssel und Chiffretexte; lesen kann er nichts davon.

-- Schlüsselpaar je Teammitglied: privater Schlüssel nur verschlüsselt mit der Chat-Passphrase (PBKDF2 im Browser)
CREATE TABLE chat_identities (
    username        VARCHAR(64)  NOT NULL,
    public_key      VARCHAR(512) NOT NULL,
    fingerprint     CHAR(64)     NOT NULL,
    wrapped_private TEXT         NOT NULL,
    wrap_iv         VARCHAR(32)  NOT NULL,
    kdf_salt        VARCHAR(64)  NOT NULL,
    kdf_iterations  INT          NOT NULL,
    updated_at      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (username),
    CONSTRAINT fk_chat_identity_user FOREIGN KEY (username) REFERENCES web_users (username) ON DELETE CASCADE
);

CREATE TABLE chat_channels (
    id              BIGINT                 NOT NULL AUTO_INCREMENT,
    kind            ENUM ('CHANNEL','DM')  NOT NULL,
    name            VARCHAR(64)            NULL,
    topic           VARCHAR(256)           NULL,
    dm_key          VARCHAR(140)           NULL,
    key_version     INT                    NOT NULL DEFAULT 1,
    created_by      VARCHAR(64)            NULL,
    created_at      TIMESTAMP(3)           NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    last_message_at TIMESTAMP(3)           NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_chat_dm (dm_key)
);

CREATE TABLE chat_members (
    channel_id   BIGINT       NOT NULL,
    username     VARCHAR(64)  NOT NULL,
    last_read_id BIGINT       NOT NULL DEFAULT 0,
    joined_at    TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (channel_id, username),
    KEY idx_chat_members_user (username),
    CONSTRAINT fk_chat_members_channel FOREIGN KEY (channel_id) REFERENCES chat_channels (id) ON DELETE CASCADE
);

-- Kanalschlüssel je Version, für jedes Mitglied einzeln verpackt (ECDH + HKDF + AES-GCM im Browser)
CREATE TABLE chat_keys (
    channel_id   BIGINT       NOT NULL,
    version      INT          NOT NULL,
    recipient    VARCHAR(64)  NOT NULL,
    recipient_fp CHAR(64)     NOT NULL,
    wrapper      VARCHAR(64)  NOT NULL,
    wrapper_pub  VARCHAR(512) NOT NULL,
    wrapped      TEXT         NOT NULL,
    created_at   TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (channel_id, version, recipient),
    CONSTRAINT fk_chat_keys_channel FOREIGN KEY (channel_id) REFERENCES chat_channels (id) ON DELETE CASCADE
);

CREATE TABLE chat_messages (
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    channel_id  BIGINT       NOT NULL,
    sender      VARCHAR(64)  NOT NULL,
    key_version INT          NOT NULL,
    iv          VARCHAR(32)  NOT NULL,
    ciphertext  MEDIUMTEXT   NOT NULL,
    created_at  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_chat_messages_channel (channel_id, id),
    CONSTRAINT fk_chat_messages_channel FOREIGN KEY (channel_id) REFERENCES chat_channels (id) ON DELETE CASCADE
);

INSERT IGNORE INTO web_permissions(perm_key, description) VALUES
  ('chat.use', 'Can use the end-to-end encrypted team chat and direct messages'),
  ('chat.channels', 'Can create chat channels and manage their members');

-- Chatten darf das ganze Team, Kanäle anlegen zunächst die Admin-Rolle
INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT r.id, p.id FROM web_roles r JOIN web_permissions p ON p.perm_key = 'chat.use';

INSERT IGNORE INTO web_role_permissions(role_id, perm_id)
SELECT r.id, p.id FROM web_roles r JOIN web_permissions p ON p.perm_key = 'chat.channels' WHERE r.role_key = 'admin';
