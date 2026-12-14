-- Verschlüsselte TOTP-Geheimnisse (gcm1$...) sind länger als der Klartext
ALTER TABLE web_users MODIFY COLUMN totp_secret VARCHAR(255) NULL, MODIFY COLUMN totp_pending VARCHAR(255) NULL;

-- Letzte Login-IP je Admin, für den Hinweis bei Anmeldung von einer neuen Adresse
ALTER TABLE web_users ADD COLUMN last_login_ip VARCHAR(64) NULL;
