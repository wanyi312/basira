-- 2026-12-15：公共数据管理员。PUBLIC 组织的账号可以登录，只能持有内置角色 PUBLIC:PUBLIC_CURATOR，强制双因素。

-- 去掉“账号不能属于 PUBLIC 组织”的约束（未命名约束，按定义查找）
DO $$
DECLARE c TEXT;
BEGIN
  SELECT conname INTO c FROM pg_constraint
  WHERE conrelid = 'iam_account'::regclass AND contype = 'c'
    AND pg_get_constraintdef(oid) LIKE '%org_id%<>%PUBLIC%';
  IF c IS NULL THEN
    RAISE EXCEPTION 'constraint org_id <> PUBLIC not found on iam_account';
  END IF;
  EXECUTE format('ALTER TABLE iam_account DROP CONSTRAINT %I', c);
END $$;

-- PUBLIC 组织的账号必须开启双因素
ALTER TABLE iam_account ADD CONSTRAINT ck_public_account_mfa CHECK (org_id <> 'PUBLIC' OR mfa_required);

INSERT INTO iam_role (id, org_id, code, name, kind, status) VALUES
  ('PUBLIC:PUBLIC_CURATOR', 'PUBLIC', 'PUBLIC_CURATOR', '公共数据管理员', 'BUILTIN', 'ACTIVE');
