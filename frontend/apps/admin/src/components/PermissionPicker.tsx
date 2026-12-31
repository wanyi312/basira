import { Empty, Flex, Input, Tag, Tree, Typography } from 'antd';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

/** 权限点（GET /permissions 或 /org/permissions 的一行）。 */
export interface Perm {
  code: string;
  service: string;
  name: string;
  scope?: string;
  org_grantable?: boolean;
  sensitive?: boolean;
  deprecated?: boolean;
}

export interface PickOption extends Perm {
  /** 不能勾选的原因（仍显示，便于看清已有的）。 */
  locked?: string | null;
}

/**
 * 角色模板能选的权限点：组织范围、未废弃；组织管理类（org_grantable=false）只能放进 ORG_ADMIN 模板。
 * 与 RoleAdminService.updateTemplate 一致。
 */
export function templateOptions(all: Perm[], templateCode: string, lockedText: string): PickOption[] {
  return all
    .filter((p) => p.scope === 'ORG' && !p.deprecated)
    .map((p) => ({ ...p, locked: p.org_grantable || templateCode === 'ORG_ADMIN' ? null : lockedText }));
}

/**
 * 勾选结果：去掉服务分组节点；当前没显示的原值（被搜索过滤掉的，或选项里没有的，例如已废弃的）原样保留，由后端判断。
 * @param visible 当前树中显示的权限点编码
 */
export function mergeChecked(checked: string[], visible: Iterable<string>, previous: string[]): string[] {
  const shown = new Set(visible);
  const picked = checked.filter((k) => shown.has(k));
  const kept = previous.filter((k) => !shown.has(k));
  return [...new Set([...kept, ...picked])].sort();
}

/** 按服务分组勾选权限点，可按编码、名称搜索；用于 Form.Item（value / onChange 为权限点编码数组）。 */
export function PermissionPicker({ options, value, onChange }: { options: PickOption[]; value?: string[]; onChange?: (v: string[]) => void }) {
  const { t } = useTranslation('admin');
  const [q, setQ] = useState('');
  const selected = value ?? [];
  const { tree, visible } = useMemo(() => {
    const needle = q.trim().toLowerCase();
    const groups = new Map<string, PickOption[]>();
    for (const o of options) {
      if (needle && !o.code.toLowerCase().includes(needle) && !o.name.toLowerCase().includes(needle)) continue;
      const g = groups.get(o.service) ?? [];
      g.push(o);
      groups.set(o.service, g);
    }
    const visible = [...groups.values()].flat().map((o) => o.code);
    const tree = [...groups.entries()]
      .sort(([a], [b]) => a.localeCompare(b))
      .map(([service, list]) => ({
        key: `svc:${service}`,
        title: <Typography.Text strong>{service}</Typography.Text>,
        children: list
          .sort((a, b) => a.code.localeCompare(b.code))
          .map((o) => ({
            key: o.code,
            disableCheckbox: !!o.locked,
            title: (
              <Flex gap={6} wrap align="center">
                <span dir="auto">{o.name}</span>
                <Typography.Text type="secondary" code style={{ fontSize: 12 }} dir="ltr">
                  {o.code}
                </Typography.Text>
                {o.sensitive && <Tag color="orange">{t('perms.sensitive')}</Tag>}
                {o.locked && <Typography.Text type="secondary" style={{ fontSize: 12 }}>{o.locked}</Typography.Text>}
              </Flex>
            ),
          })),
      }));
    return { tree, visible };
  }, [options, q, t]);
  return (
    <Flex vertical gap={8}>
      <Flex gap={8} align="center">
        <Input.Search allowClear placeholder={t('perms.search')} value={q} onChange={(e) => setQ(e.target.value)} style={{ maxWidth: 320 }} />
        <Typography.Text type="secondary">{t('perms.selected', { count: selected.length })}</Typography.Text>
      </Flex>
      <div style={{ maxHeight: 420, overflow: 'auto', border: '1px solid rgba(5,5,5,0.06)', borderRadius: 6, padding: 8 }}>
        {tree.length ? (
          <Tree
            checkable
            selectable={false}
            defaultExpandAll
            key={q}
            treeData={tree}
            checkedKeys={selected.filter((k) => visible.includes(k))}
            onCheck={(keys) => onChange?.(mergeChecked((Array.isArray(keys) ? keys : keys.checked).map(String), visible, selected))}
          />
        ) : (
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} />
        )}
      </div>
    </Flex>
  );
}
