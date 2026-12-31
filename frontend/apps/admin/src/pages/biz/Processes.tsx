import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { ActionButton, DateTime, PageHeader, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, App, AutoComplete, Button, Card, Empty, Flex, Form, Input, InputNumber, Radio, Select, Space, Steps, Switch, Tabs, Tag, Typography } from 'antd';
import { MinusCircleOutlined, PlusOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';

export interface ProcessNode {
  name: string;
  role_code: string;
  mode: 'ANY' | 'ALL';
  timeout_hours?: number | null;
  /** 没有合格审批人时改由此角色审批（决策 3 方案 B）；为空时由组织管理员兜底并通知安全管理员。 */
  fallback_role?: string | null;
}

/** 与后端 ProcessDefs.validate 一致：最多 10 个节点；角色编码大写字母、数字、下划线。 */
export const ROLE_CODE = /^[A-Z][A-Z0-9_]{1,47}$/;
export const MAX_NODES = 10;

export function validateNodes(nodes: ProcessNode[], enabled: boolean): string | null {
  if (enabled && nodes.length === 0) return 'processes.needNode';
  if (nodes.length > MAX_NODES) return 'processes.tooMany';
  for (const n of nodes) {
    if (!n.name?.trim()) return 'processes.needName';
    if (!ROLE_CODE.test(n.role_code ?? '')) return 'processes.badRole';
  }
  return null;
}

/**
 * 审批流程（6.5）：表单模式设计器。组织管理员维护本组织流程（每次保存生成新版本）；
 * 系统管理员维护平台默认模板。强制审批的事项不能关闭。BPMN 模式未提供（见实现说明）。
 */
export default function Processes() {
  const { t } = useTranslation('admin');
  const org = usePerm('biz.process:manage');
  const tpl = usePerm('biz.process-template:manage');
  const items = [
    ...(org ? [{ key: 'org', label: t('processes.org'), children: <ProcessList scope="org" /> }] : []),
    ...(tpl ? [{ key: 'tpl', label: t('processes.templates'), children: <ProcessList scope="tpl" /> }] : []),
  ];
  return (
    <>
      <PageHeader title={t('processes.title')} sub={t('processes.sub')} />
      <Tabs items={items} />
    </>
  );
}

function ProcessList({ scope }: { scope: 'org' | 'tpl' }) {
  const { t } = useTranslation('admin');
  const { message } = App.useApp();
  const path = scope === 'org' ? '/admin/processes' : '/admin/process-templates';
  const roles = useQuery({ queryKey: ['iam-org-roles'], queryFn: () => call.get<Row[]>('iam', '/org/roles'), enabled: scope === 'org' });
  const q = useQuery({ queryKey: ['processes', scope], queryFn: () => call.get<Row[]>('biz', path) });
  const roleOptions = (roles.data ?? []).map((r) => ({ value: String(r.code), label: `${r.code} · ${r.name}` }));
  if (q.error) return <Alert type="error" showIcon message={String((q.error as Error).message)} />;
  return (
    <Flex vertical gap={16}>
      {(q.data ?? []).map((p) => (
        <Card
          key={String(p.biz_type)}
          size="small"
          loading={q.isLoading}
          title={
            <Space>
              <span>{t(`wb:approvals.type.${String(p.biz_type)}`, { defaultValue: String(p.biz_type) })}</span>
              {p.mandatory ? <Tag color="red">{t('processes.mandatory')}</Tag> : null}
              {p.enabled ? <StatusTag value="ENABLED" /> : <StatusTag value="DISABLED" />}
              {p.source ? <Tag>{t(`processes.source.${String(p.source)}`)}</Tag> : null}
              {p.version != null && <Typography.Text type="secondary">v{String(p.version)}</Typography.Text>}
            </Space>
          }
          extra={
            <ActionButton
              label={t('processes.edit')}
              reason="required"
              description={t(scope === 'org' ? 'processes.editImpactOrg' : 'processes.editImpactTpl')}
              initialValues={{ enabled: !!p.enabled, nodes: (p.nodes as ProcessNode[]) ?? [] }}
              fields={(form) => <Designer mandatory={!!p.mandatory} roleOptions={roleOptions} pick={scope === 'org'} form={form} />}
              onSubmit={(v, key) => {
                const nodes = ((v.nodes as ProcessNode[]) ?? []).map((n) => ({ ...n, mode: n.mode ?? 'ANY', timeout_hours: n.timeout_hours || null, fallback_role: n.fallback_role || null }));
                const enabled = !!p.mandatory || !!v.enabled;
                const bad = validateNodes(nodes, enabled);
                if (bad) return Promise.reject(new Error(t(bad)));
                return call.put('biz', `${path}/${String(p.biz_type)}`, { enabled, nodes }, key);
              }}
              onDone={(res) => {
                // 保存成功但有警告（评审 Z28）：角色没有持有人，或只有一名持有人
                for (const w of ((res as Row | undefined)?.warnings as { code: string; role_code: string }[] | undefined) ?? []) {
                  message.warning(t(`processes.warning.${w.code}`, { role: w.role_code }), 8);
                }
                void q.refetch();
              }}
            />
          }
        >
          <Flow nodes={(p.nodes as ProcessNode[]) ?? []} />
          <Requirements policy={p.min_policy as Row | undefined} />
          {p.updated_by || p.updated_at ? (
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {String(p.updated_by ?? '')} {p.updated_at ? <DateTime value={String(p.updated_at)} /> : null}
              {p.reason ? <> · {t('processes.reason')}：<bdi>{String(p.reason)}</bdi></> : null}
            </Typography.Text>
          ) : null}
        </Card>
      ))}
    </Flex>
  );
}

/** 平台规定的最低要求：审批人必须持有的权限点（评审 Z28）。 */
function Requirements({ policy }: { policy?: Row }) {
  const { t } = useTranslation('admin');
  const perms = (policy?.required_permissions as string[] | undefined) ?? [];
  if (!perms.length) return null;
  return (
    <Typography.Paragraph type="secondary" style={{ fontSize: 12, marginBlock: 8 }}>
      {t('processes.requires')}{' '}
      {perms.map((x) => (
        <Tag key={x} style={{ direction: 'ltr' }}>{x}</Tag>
      ))}
    </Typography.Paragraph>
  );
}

export function Flow({ nodes }: { nodes: ProcessNode[] }) {
  const { t } = useTranslation('admin');
  if (!nodes.length) return <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('processes.noNodes')} />;
  return (
    <Steps
      size="small"
      current={-1}
      items={nodes.map((n) => ({
        title: n.name,
        description: (
          <>
            <div dir="ltr">{n.role_code}</div>
            <div>{t(`processes.mode.${n.mode ?? 'ANY'}`)}{n.timeout_hours ? ` · ${t('processes.hours', { n: n.timeout_hours })}` : ''}</div>
            {n.fallback_role && <div dir="auto">{t('processes.fallbackShort', { role: n.fallback_role })}</div>}
          </>
        ),
      }))}
    />
  );
}

/** 表单模式：按顺序增删审批节点；每个节点选审批角色、或签/会签、超时时间。 */
function Designer({ mandatory, roleOptions, pick, form }: { mandatory: boolean; roleOptions: { value: string; label: string }[]; pick: boolean; form: import('antd').FormInstance }) {
  const { t } = useTranslation('admin');
  const nodes = Form.useWatch('nodes', form) as ProcessNode[] | undefined;
  return (
    <>
      <Form.Item name="enabled" label={t('processes.enabled')} valuePropName="checked" extra={mandatory ? t('processes.mandatoryHint') : undefined}>
        <Switch disabled={mandatory} />
      </Form.Item>
      <Form.List name="nodes">
        {(fields, { add, remove, move }) => (
          <>
            {fields.map((f, i) => (
              <Card key={f.key} size="small" style={{ marginBlockEnd: 8 }} title={t('processes.node', { n: i + 1 })}
                extra={
                  <Space>
                    <Button size="small" disabled={i === 0} onClick={() => move(i, i - 1)}>↑</Button>
                    <Button size="small" disabled={i === fields.length - 1} onClick={() => move(i, i + 1)}>↓</Button>
                    <MinusCircleOutlined onClick={() => remove(f.name)} />
                  </Space>
                }
              >
                <Form.Item name={[f.name, 'name']} label={t('field.name')} rules={[{ required: true, max: 64 }]}>
                  <Input />
                </Form.Item>
                <Form.Item name={[f.name, 'role_code']} label={t('field.role_code')} rules={[{ required: true, pattern: ROLE_CODE, message: t('processes.badRole') }]}>
                  {pick ? (
                    // 本组织流程：只能选本组织已有的角色（之前可以随意输入，打错的角色会静默转给组织管理员）
                    <Select showSearch options={roleOptions} style={{ direction: 'ltr' }} />
                  ) : (
                    <AutoComplete options={roleOptions} filterOption style={{ direction: 'ltr' }} />
                  )}
                </Form.Item>
                <Form.Item name={[f.name, 'mode']} label={t('processes.modeLabel')} initialValue="ANY">
                  <Radio.Group options={[{ value: 'ANY', label: t('processes.mode.ANY') }, { value: 'ALL', label: t('processes.mode.ALL') }]} />
                </Form.Item>
                <Form.Item name={[f.name, 'timeout_hours']} label={t('field.timeout_hours')}>
                  <InputNumber min={1} max={720} />
                </Form.Item>
                <Form.Item name={[f.name, 'fallback_role']} label={t('processes.fallbackRole')} extra={t('processes.fallbackHint')}
                  rules={[{ pattern: ROLE_CODE, message: t('processes.badRole') }]}>
                  {pick ? (
                    <Select allowClear showSearch options={roleOptions} style={{ direction: 'ltr' }} />
                  ) : (
                    <AutoComplete allowClear options={roleOptions} filterOption style={{ direction: 'ltr' }} />
                  )}
                </Form.Item>
              </Card>
            ))}
            <Button block icon={<PlusOutlined />} disabled={fields.length >= MAX_NODES} onClick={() => add({ mode: 'ANY' })}>
              {t('processes.addNode')}
            </Button>
          </>
        )}
      </Form.List>
      <Typography.Paragraph type="secondary" style={{ marginBlockStart: 12 }}>{t('processes.rules')}</Typography.Paragraph>
      <Flow nodes={(nodes ?? []).filter(Boolean).map((n) => ({ ...n, name: n.name ?? '', role_code: n.role_code ?? '' }))} />
    </>
  );
}
