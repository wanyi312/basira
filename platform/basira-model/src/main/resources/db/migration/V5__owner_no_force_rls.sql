-- 跨组织的 SECURITY DEFINER 函数（领取到期任务、到期扫描、投影等）恢复为能看到所有组织的行（2026-12-17）。
--
-- 这些函数以表所有者身份运行，靠“所有者不受行级安全约束”跨组织读取；但表开启了 FORCE ROW LEVEL SECURITY，
-- 所有者同样受约束，函数内没有组织上下文，于是什么也读不到（例如投影、模型任务永远不被领取）。
-- 测试中迁移以超级用户执行（超级用户总是绕过行级安全），所以没有发现；生产环境的所有者不是超级用户。
-- 现在测试也以非超级用户的所有者执行迁移。
--
-- 组织隔离靠服务以非所有者的应用账号连接（《账号权限服务与公共SDK详细设计》），应用账号仍然受行级安全约束；
-- 所有者只用于迁移和这些函数，因此去掉 FORCE。以后新建的表不要再加 FORCE。
DO $$
DECLARE t record;
BEGIN
  FOR t IN SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
           WHERE n.nspname = 'public' AND c.relforcerowsecurity LOOP
    EXECUTE format('ALTER TABLE %I NO FORCE ROW LEVEL SECURITY', t.relname);
  END LOOP;
END $$;
