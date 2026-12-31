import type { Row } from '@basira/api';
import { ActionButton, DateTime, errorText, JsonField, JsonView, PageHeader, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Drawer, Space, Table, Typography, type TableColumnsType } from 'antd';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

/** 一列：字段名；status 显示为状态标签，*_at 显示为时间，对象显示为 JSON 摘要。 */
export type Col = string | { key: string; render?: (v: unknown, row: Row) => ReactNode };

export interface RowAction {
  label: string;
  /** 返回 null 表示该行不显示此操作。 */
  show?: (row: Row) => boolean;
  reason?: 'required' | 'optional' | 'none';
  /** 敏感操作的影响说明（6.4）。 */
  description?: (row: Row) => ReactNode;
  danger?: boolean;
  /** 打开 JSON 编辑框，初始内容由此给出；提交时解析后放在 values.body。 */
  json?: (row: Row) => unknown;
  /** 普通表单项（与 json 二选一）。 */
  fields?: (row: Row) => ReactNode;
  initialValues?: (row: Row) => Record<string, unknown>;
  direct?: boolean;
  /** 非写操作（如跳转），代管只读会话中仍显示。 */
  write?: boolean;
  width?: number;
  run: (row: Row, values: Values, key: string) => Promise<unknown>;
  onDone?: (result: unknown) => void;
}

export type Values = Record<string, unknown> & { reason?: string; body?: unknown };

/** 新建：JSON 模板，或普通表单项。 */
export interface CreateSpec {
  label?: string;
  template?: unknown;
  fields?: ReactNode;
  initialValues?: Record<string, unknown>;
  reason?: 'required' | 'optional' | 'none';
  width?: number;
  run: (values: Values, key: string) => Promise<unknown>;
  onDone?: (result: unknown) => void;
}

export interface ConfigTableProps {
  title: string;
  sub?: ReactNode;
  queryKey: unknown[];
  load: () => Promise<Row[]>;
  columns: Col[];
  rowKey?: string;
  create?: CreateSpec;
  actions?: RowAction[];
  extra?: ReactNode;
  /** 点击行查看完整内容。默认开启。 */
  detail?: boolean;
}

export function cell(key: string, v: unknown): ReactNode {
  if (v == null || v === '') return '—';
  if (key === 'status' || key.endsWith('_status')) return <StatusTag value={String(v)} />;
  if (key.endsWith('_at') || key === 'at' || key === 'from' || key === 'to') return <DateTime value={String(v)} />;
  if (typeof v === 'boolean') return v ? '✓' : '✗';
  if (typeof v === 'object') return <Typography.Text code ellipsis style={{ maxWidth: 240 }}>{JSON.stringify(v)}</Typography.Text>;
  return <span dir="auto">{String(v)}</span>;
}

/**
 * 配置类页面的通用表格：列表、按 JSON 新建和修改、行操作（启停、发布、退役等）。
 * 复杂结构（信源配置、流水线步骤、提示词）以 JSON 编辑，后端负责校验并返回字段级错误。
 */
export function ConfigTable(p: ConfigTableProps) {
  const { t } = useTranslation('admin');
  const q = useQuery({ queryKey: p.queryKey, queryFn: p.load });
  const [shown, setShown] = useState<Row | null>(null);
  const columns: TableColumnsType<Row> = p.columns.map((c) => {
    const key = typeof c === 'string' ? c : c.key;
    const render = typeof c === 'string' ? undefined : c.render;
    return {
      key,
      dataIndex: key,
      title: t(`field.${key}`, { defaultValue: key }),
      render: (v: unknown, row: Row) => (render ? render(v, row) : cell(key, v)),
    };
  });
  if (p.actions?.length) {
    columns.push({
      key: '_actions',
      title: t('actions'),
      render: (_, row) => (
        <Space wrap onClick={(e) => e.stopPropagation()}>
          {p.actions!.filter((a) => !a.show || a.show(row)).map((a) => (
            <ActionButton
              key={a.label}
              label={a.label}
              button={{ size: 'small', danger: a.danger }}
              reason={a.reason ?? 'none'}
              description={a.description?.(row)}
              direct={a.direct}
              write={a.write}
              width={a.width}
              initialValues={a.json ? { body: JSON.stringify(a.json(row), null, 2) } : a.initialValues?.(row)}
              fields={a.json ? () => <JsonField name="body" label={t('json')} rows={14} required /> : a.fields ? () => a.fields!(row) : undefined}
              onSubmit={(v, key) => a.run(row, a.json ? { ...v, body: JSON.parse(String(v.body)) } : v, key)}
              onDone={(r) => {
                void q.refetch();
                a.onDone?.(r);
              }}
            />
          ))}
        </Space>
      ),
    });
  }
  return (
    <>
      <PageHeader
        title={p.title}
        sub={p.sub}
        extra={
          <>
            {p.extra}
            {p.create && <CreateAction spec={p.create} onDone={() => void q.refetch()} />}
          </>
        }
      />
      {q.error && <Alert type="error" showIcon message={errorText(q.error)} style={{ marginBlockEnd: 12 }} />}
      <Table<Row>
        size="middle"
        rowKey={(r) => String(r[p.rowKey ?? 'id'] ?? JSON.stringify(r))}
        loading={q.isLoading}
        dataSource={q.data ?? []}
        columns={columns}
        scroll={{ x: true }}
        pagination={{ pageSize: 20, hideOnSinglePage: true }}
        onRow={(r) => (p.detail === false ? {} : { onClick: () => setShown(r), style: { cursor: 'pointer' } })}
      />
      <Drawer width={560} open={!!shown} onClose={() => setShown(null)} title={t('detail')}>
        {shown && <JsonView value={shown} maxHeight={10_000} />}
      </Drawer>
    </>
  );
}

export function CreateAction({ spec, onDone }: { spec: CreateSpec; onDone?: () => void }) {
  const { t } = useTranslation('admin');
  const json = spec.template !== undefined;
  return (
    <ActionButton
      label={spec.label ?? t('create')}
      button={{ type: 'primary' }}
      reason={spec.reason ?? 'none'}
      width={spec.width}
      initialValues={json ? { body: JSON.stringify(spec.template, null, 2) } : spec.initialValues}
      fields={() => (json ? <JsonField name="body" label={t('json')} rows={16} required /> : spec.fields)}
      onSubmit={(v, key) => spec.run(json ? { ...v, body: JSON.parse(String(v.body)) } : v, key)}
      onDone={(r) => {
        onDone?.();
        spec.onDone?.(r);
      }}
    />
  );
}
