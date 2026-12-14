-- LOCAL CLONE ONLY (up.sh). Every account gets one known password, so nobody's real password is needed.
CREATE EXTENSION pgcrypto;
UPDATE users SET password_hash = '{bcrypt}' || crypt('ErgoClone#2026', gen_salt('bf', 10)), must_change_password = false,
                 failed_login_count = 0, locked_until = NULL, two_factor_enabled = false;
DROP EXTENSION pgcrypto;
