-- Das Panel ist nur fürs Team: öffentliche Einspruchsseite und öffentliche API entfallen.
-- Die Funktion war nie live, deshalb gehen keine echten Einsprüche verloren.
DROP TABLE IF EXISTS ban_appeals;

-- Rollen-Zuordnungen fallen per ON DELETE CASCADE mit weg
DELETE FROM web_permissions WHERE perm_key = 'bans.appeals';
