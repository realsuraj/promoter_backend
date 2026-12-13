-- Credentials remain in app_users. This assignment grants the extra privileges.
ALTER TABLE app_users ADD CONSTRAINT app_users_id_role_key UNIQUE (id,role);
CREATE TABLE super_admins (
  user_id VARCHAR(36) PRIMARY KEY,
  account_role VARCHAR(20) NOT NULL DEFAULT 'ADMIN' CHECK (account_role = 'ADMIN'),
  singleton SMALLINT NOT NULL DEFAULT 1 UNIQUE CHECK (singleton = 1),
  granted_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (user_id,account_role) REFERENCES app_users(id,role) ON DELETE CASCADE
);

CREATE VIEW authenticated_users AS
  SELECT u.id,u.login,u.password_hash,u.display_name,u.promoter_id,
         CASE WHEN s.user_id IS NOT NULL THEN 'SUPER_ADMIN' ELSE u.role END AS role
  FROM app_users u LEFT JOIN super_admins s ON s.user_id=u.id;

INSERT INTO super_admins(user_id)
  SELECT id FROM app_users WHERE LOWER(login)='suraj' AND role='ADMIN';
