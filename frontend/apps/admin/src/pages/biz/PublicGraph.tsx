import { type Entity, type PropertyValue, type Relation, type Row, type Subgraph } from '@basira/api';
import { GraphCanvas, type Selection } from '@basira/graph';
import { useOntology } from '@basira/ontology';
import { ActionButton, DateTime, JsonView, StatusTag, TierTag, TruncatedNotice } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Card, Checkbox, Col, Empty, Form, Input, InputNumber, Row as AntRow, Select, Space, Table, Tabs, Tag, Tooltip, Typography } from 'antd';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

const PUBLIC = 'PUBLIC';

/** 公共图谱（6.4 公共数据管理员）：错误报告处理；浏览公共图谱、合并和拆分实体、否决和恢复关系、按来源编辑属性值。 */
export default function PublicGraph() {
  const { t } = useTranslation('admin');
  return (
    <Tabs
      items={[
        { key: 'issues', label: t('publicGraph.issues'), children: <Issues /> },
        { key: 'graph', label: t('publicGraph.browse'), children: <Browse /> },
      ]}
    />
  );
}

function Issues() {
  const { t } = useTranslation('admin');
  const [status, setStatus] = useState<string | undefined>('OPEN');
  return (
    <ConfigTable
      title={t('publicGraph.issues')}
      queryKey={['pg-issues', status]}
      load={() => call.get<Row[]>('biz', '/admin/public-graph/issues', { status })}
      columns={['object_type', 'object_name', 'object_id', 'description', 'reporter_org', 'status', 'created_at', 'resolution']}
      extra={
        <Select allowClear value={status} onChange={setStatus} style={{ width: 160 }}
          options={['OPEN', 'RESOLVED', 'DISMISSED'].map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />
      }
      actions={[
        {
          label: t('publicGraph.handle'),
          show: (r) => r.status === 'OPEN',
          initialValues: () => ({ status: 'RESOLVED' }),
          fields: () => (
            <>
              <Form.Item name="status" label={t('field.status')} rules={[{ required: true }]}>
                <Select options={['RESOLVED', 'DISMISSED'].map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />
              </Form.Item>
              <Form.Item name="resolution" label={t('field.resolution')} rules={[{ required: true, max: 4000 }]}>
                <Input.TextArea rows={4} />
              </Form.Item>
            </>
          ),
          run: (r, v, key) => call.post('biz', `/admin/public-graph/issues/${r.id}:handle`, { status: v.status, resolution: v.resolution }, key),
        },
      ]}
    />
  );
}

interface EntityPage {
  items: (Entity & { relation_count?: number })[];
  total: number;
  has_more: boolean;
}

/** 浏览：先列出公共实体（名称、别名、标识模糊搜索，可按类型过滤，分页），点一行在下方展开它的关系图。 */
function Browse() {
  const { t, i18n } = useTranslation('admin');
  const onto = useOntology();
  const [q, setQ] = useState('');
  const [type, setType] = useState<string | undefined>();
  const [page, setPage] = useState({ current: 1, size: 20 });
  const [seeds, setSeeds] = useState<string[]>([]);
  const [sel, setSel] = useState<Selection | null>(null);
  const list = useQuery({
    queryKey: ['pg-entities', q, type, page],
    queryFn: () =>
      call.get<EntityPage>('biz', '/admin/public-graph/entities', {
        q: q || undefined,
        type,
        offset: (page.current - 1) * page.size,
        limit: page.size,
      }),
    placeholderData: (prev) => prev,
  });
  const g = useQuery({
    queryKey: ['pg-subgraph', seeds],
    queryFn: () => call.post<Subgraph>('biz', '/admin/public-graph/subgraph', { seed_ids: seeds, depth: 1, max_nodes: 200 }),
    enabled: seeds.length > 0,
  });
  // 只显示公共图谱中的对象（组织私有数据不在这里处理）
  const view = useMemo(() => {
    const nodes = (g.data?.nodes ?? []).filter((n) => n.org_id === PUBLIC);
    const ids = new Set(nodes.map((n) => n.id));
    const edges = (g.data?.edges ?? []).filter((e) => e.org_id === PUBLIC && ids.has(e.source_entity_id) && ids.has(e.target_entity_id));
    return { nodes, edges };
  }, [g.data]);
  const node = sel?.kind === 'node' ? view.nodes.find((n) => n.id === sel.id) : undefined;
  const edge = sel?.kind === 'edge' ? view.edges.find((e) => e.id === sel.id) : undefined;
  const typeOptions = (onto?.entityTypes() ?? []).map((ty) => ({ value: ty.code, label: onto?.typeName(ty.code, i18n.language) ?? ty.code }));
  const open = (id: string) => {
    setSeeds([id]);
    setSel({ kind: 'node', id });
  };
  const refresh = () => {
    void g.refetch();
    void list.refetch();
  };
  return (
    <>
      <Space style={{ marginBlockEnd: 12 }} wrap>
        <Input.Search
          allowClear
          placeholder={t('publicGraph.find')}
          style={{ width: 320 }}
          onSearch={(v) => {
            setQ(v.trim());
            setPage((p) => ({ ...p, current: 1 }));
          }}
          aria-label={t('publicGraph.find')}
        />
        <Select
          allowClear
          showSearch
          optionFilterProp="label"
          placeholder={t('publicGraph.type')}
          style={{ width: 200 }}
          value={type}
          onChange={(v?: string) => {
            setType(v);
            setPage((p) => ({ ...p, current: 1 }));
          }}
          options={typeOptions}
        />
      </Space>
      <Table<Entity & { relation_count?: number }>
        size="small"
        rowKey="id"
        loading={list.isFetching}
        dataSource={list.data?.items ?? []}
        onRow={(r) => ({ onClick: () => open(r.id), style: { cursor: 'pointer' } })}
        rowClassName={(r) => (seeds[0] === r.id ? 'ant-table-row-selected' : '')}
        pagination={{
          current: page.current,
          pageSize: page.size,
          total: list.data?.total ?? 0,
          showSizeChanger: true,
          pageSizeOptions: [10, 20, 50, 100],
          showTotal: (n) => t('publicGraph.total', { n }),
          onChange: (current, size) => setPage({ current: size === page.size ? current : 1, size }),
        }}
        columns={[
          { title: t('publicGraph.col.label'), dataIndex: 'label', render: (v: string) => <span dir="auto">{v}</span> },
          { title: t('publicGraph.col.type'), dataIndex: 'type', width: 140, render: (v: string) => onto?.typeName(v, i18n.language) ?? v },
          {
            title: t('publicGraph.col.aliases'),
            dataIndex: 'aliases',
            render: (v?: string[]) => (
              <Space size={4} wrap>
                {(v ?? []).slice(0, 4).map((a) => (
                  <Tag key={a} dir="auto">
                    {a}
                  </Tag>
                ))}
                {(v?.length ?? 0) > 4 && <Typography.Text type="secondary">+{(v?.length ?? 0) - 4}</Typography.Text>}
              </Space>
            ),
          },
          { title: t('publicGraph.col.tier'), dataIndex: 'tier', width: 120, render: (_: string, r) => <TierTag tier={r.tier} orgId={r.org_id} curated={r.curated} /> },
          { title: t('publicGraph.col.relations'), dataIndex: 'relation_count', width: 90, align: 'end' as const },
          { title: t('publicGraph.col.lastSeen'), dataIndex: 'last_seen', width: 170, render: (v?: string) => <DateTime value={v} /> },
        ]}
        locale={{ emptyText: <Empty description={q ? t('publicGraph.noMatch') : t('publicGraph.empty')} /> }}
      />
      {seeds.length > 0 && (
        <AntRow gutter={16} style={{ marginBlockStart: 16 }}>
          <Col xs={24} lg={16}>
            {g.data?.truncated && <TruncatedNotice />}
            {view.nodes.length ? (
              <GraphCanvas
                nodes={view.nodes}
                edges={view.edges}
                ontology={onto}
                lang={i18n.language}
                height={560}
                selectedId={sel?.id ?? null}
                onSelect={setSel}
                onExpand={(id) => setSeeds((s) => (s.includes(id) ? s : [...s, id]))}
                ariaLabel={t('publicGraph.browse')}
              />
            ) : (
              <Empty description={t('publicGraph.empty')} />
            )}
          </Col>
          <Col xs={24} lg={8}>
            {node && <EntityCard e={node} others={view.nodes.filter((n) => n.id !== node.id && n.type === node.type)} onDone={refresh} />}
            {edge && <RelationCard r={edge} onDone={refresh} />}
          </Col>
        </AntRow>
      )}
    </>
  );
}

function EntityCard({ e, others, onDone }: { e: Entity; others: Entity[]; onDone: () => void }) {
  const { t } = useTranslation('admin');
  // 并入此实体、尚未拆分的实体（拆分错误合并用）
  const merges = useQuery({
    queryKey: ['public-merges', e.id, e.version],
    queryFn: () => call.get<Row[]>('biz', `/admin/public-graph/entities/${e.id}/merges`),
  });
  const done = () => {
    void merges.refetch();
    onDone();
  };
  return (
    <Card size="small" title={<span dir="auto">{e.label}</span>} extra={<Typography.Text type="secondary">v{e.version}</Typography.Text>}>
      <JsonView value={e} maxHeight={260} />
      <ActionButton
        label={t('publicGraph.merge')}
        reason="required"
        description={t('publicGraph.mergeImpact', { name: e.label })}
        fields={() => (
          <Form.Item name="merge_ids" label={t('publicGraph.mergeIds')} rules={[{ required: true }]}>
            <Select mode="tags" options={others.map((o) => ({ value: o.id, label: `${o.label} (${o.id})` }))} />
          </Form.Item>
        )}
        onSubmit={(v, key) => call.post('biz', `/admin/public-graph/entities/${e.id}:merge`, { merge_ids: v.merge_ids, expected_version: e.version, reason: v.reason }, key)}
        onDone={done}
        button={{ style: { marginBlockStart: 12 } }}
      />
      {(merges.data?.length ?? 0) > 0 && (
        <ActionButton
          label={t('publicGraph.split')}
          reason="required"
          description={t('publicGraph.splitImpact', { name: e.label })}
          fields={() => (
            <Form.Item name="merged_id" label={t('publicGraph.splitId')} rules={[{ required: true }]}>
              <Select
                options={(merges.data ?? []).map((m) => ({
                  value: String(m.merged_id),
                  label: `${String(m.merged_label ?? '')} (${String(m.merged_id)})`,
                }))}
              />
            </Form.Item>
          )}
          onSubmit={(v, key) =>
            call.post('biz', `/admin/public-graph/entities/${e.id}:split`, { merged_id: v.merged_id, expected_version: e.version, reason: v.reason }, key)
          }
          onDone={done}
          button={{ style: { marginBlockStart: 12, marginInlineStart: 8 } }}
        />
      )}
      <PropertyEditor e={e} onDone={onDone} />
    </Card>
  );
}

const show = (v: unknown) => (typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v));

/**
 * 公共实体的属性值（按来源，评审 R5-P04）：各来源的取值、哪个被采用；管理员人工录入一个值（优先于模型抽取），
 * 或撤回抽错的值（如模型按背景知识填写的舰型）。只能新增或撤回，不能整体覆盖。
 */
function PropertyEditor({ e, onDone }: { e: Entity; onDone: () => void }) {
  const { t, i18n } = useTranslation('admin');
  const onto = useOntology();
  const lang = i18n.language;
  const [all, setAll] = useState(false);
  const q = useQuery({
    queryKey: ['public-property-values', e.id, e.version, all],
    queryFn: () => call.get<PropertyValue[]>('biz', `/admin/public-graph/entities/${e.id}/property-values`, { include_retracted: all ? 'true' : undefined }),
  });
  const defs = onto?.properties(e.type) ?? [];
  const editable = e.state !== 'merged';
  // 同一属性有效取值的种数（大于 1 为冲突）
  const conflicts = useMemo(() => {
    const m: Record<string, Set<string>> = {};
    (q.data ?? []).filter((v) => !v.retracted_at).forEach((v) => (m[v.property] ??= new Set()).add(JSON.stringify(v.value)));
    return Object.fromEntries(Object.entries(m).map(([k, set]) => [k, set.size])) as Record<string, number>;
  }, [q.data]);
  const name = (p: string) => onto?.propertyName(e.type, p, lang) ?? p;
  const valueOf = (p: string, v: unknown) => onto?.propertyValue(e.type, p, v, lang) ?? show(v);
  const done = () => {
    void q.refetch();
    onDone();
  };
  return (
    <div style={{ marginBlockStart: 16 }}>
      <Space style={{ width: '100%', justifyContent: 'space-between' }} wrap>
        <Typography.Text strong>{t('publicGraph.props.title')}</Typography.Text>
        <Space>
          <Checkbox checked={all} onChange={(x) => setAll(x.target.checked)}>{t('publicGraph.props.showRetracted')}</Checkbox>
          {editable && defs.length > 0 && (
            <ActionButton
              label={t('publicGraph.props.add')}
              reason="required"
              width={520}
              description={t('publicGraph.props.addDesc')}
              button={{ size: 'small' }}
              fields={(form) => (
                <>
                  <Form.Item name="property" label={t('publicGraph.props.property')} rules={[{ required: true }]}>
                    <Select
                      options={defs.map((d) => ({ value: d.code, label: name(d.code) }))}
                      onChange={() => form.setFieldValue('value', undefined)}
                    />
                  </Form.Item>
                  <Form.Item noStyle shouldUpdate={(a, b) => a.property !== b.property}>
                    {() => {
                      const d = defs.find((x) => x.code === form.getFieldValue('property'));
                      return (
                        <Form.Item name="value" label={t('publicGraph.props.value')} rules={[{ required: true }]}>
                          {d?.data_type === 'NUMBER' ? (
                            <InputNumber style={{ width: '100%' }} />
                          ) : d?.data_type === 'ENUM' ? (
                            <Select showSearch optionFilterProp="label"
                              options={(d.enum_values ?? []).map((v) => ({ value: v, label: valueOf(d.code, v) }))} />
                          ) : (
                            <Input
                              dir="auto"
                              maxLength={d?.format === 'country' ? 2 : 2000}
                              placeholder={d?.data_type === 'DATE' ? 'YYYY-MM-DD' : d?.format === 'country' ? t('publicGraph.props.countryHint') : undefined}
                              onChange={d?.format === 'country' ? (x) => form.setFieldValue('value', x.target.value.toUpperCase()) : undefined}
                            />
                          )}
                        </Form.Item>
                      );
                    }}
                  </Form.Item>
                  <Form.Item name="note" label={t('publicGraph.props.note')}>
                    <Input maxLength={500} dir="auto" />
                  </Form.Item>
                </>
              )}
              onSubmit={(v, key) =>
                call.post('biz', `/admin/public-graph/entities/${e.id}/property-values`, {
                  reason: v.reason,
                  values: [{ property: v.property, value: v.value, note: v.note || undefined }],
                }, key)
              }
              onDone={done}
            />
          )}
        </Space>
      </Space>
      <Typography.Paragraph type="secondary" style={{ marginBlock: 4, fontSize: 12 }}>{t('publicGraph.props.hint')}</Typography.Paragraph>
      <Table<PropertyValue>
        size="small"
        rowKey="id"
        loading={q.isLoading}
        pagination={false}
        dataSource={q.data ?? []}
        locale={{ emptyText: t('publicGraph.props.empty') }}
        columns={[
          {
            title: t('publicGraph.props.property'),
            render: (_, v) => (
              <Space size={4} wrap>
                <span>{name(v.property)}</span>
                {conflicts[v.property] > 1 && <Tag color="warning">{t('publicGraph.props.conflict', { count: conflicts[v.property] })}</Tag>}
              </Space>
            ),
          },
          {
            title: t('publicGraph.props.value'),
            render: (_, v) => (
              <Space size={4} wrap>
                <span dir="auto" style={{ textDecoration: v.retracted_at ? 'line-through' : undefined }}>{valueOf(v.property, v.value)}</span>
                {v.displayed && !v.retracted_at && <Tag color="green">{t('publicGraph.props.displayed')}</Tag>}
              </Space>
            ),
          },
          {
            title: t('publicGraph.props.source'),
            render: (_, v) => (
              <Tooltip
                title={
                  <Space direction="vertical" size={0}>
                    {v.asset_id && <bdi>{v.asset_id}</bdi>}
                    {(v.reliability || v.credibility) && <span>{t('publicGraph.props.rating')}: {v.reliability ?? '-'}{v.credibility ?? ''}</span>}
                    <bdi>{v.asserted_by ?? '—'}</bdi>
                    <DateTime value={v.asserted_at} />
                    {v.note && <span dir="auto">{v.note}</span>}
                    {v.retracted_at && <span dir="auto">{t('publicGraph.props.retracted')}: {v.retract_reason ?? ''}</span>}
                  </Space>
                }
              >
                <Tag>{t(`publicGraph.props.kind.${v.source_kind}`)}</Tag>
              </Tooltip>
            ),
          },
          {
            title: '',
            width: 64,
            render: (_, v) =>
              v.retracted_at ? (
                <Typography.Text type="secondary">{t('publicGraph.props.retracted')}</Typography.Text>
              ) : (
                editable && (
                  <ActionButton
                    label={t('publicGraph.props.retract')}
                    reason="required"
                    button={{ size: 'small', type: 'link', danger: true }}
                    description={t('publicGraph.props.retractDesc', { value: valueOf(v.property, v.value) })}
                    onSubmit={(x, key) =>
                      call.post('biz', `/admin/public-graph/entities/${e.id}/property-values`, {
                        reason: x.reason,
                        retract: [{ id: v.id, reason: x.reason }],
                      }, key)
                    }
                    onDone={done}
                  />
                )
              ),
          },
        ]}
      />
    </div>
  );
}

function RelationCard({ r, onDone }: { r: Relation; onDone: () => void }) {
  const { t } = useTranslation('admin');
  const denied = String((r as unknown as Row).state ?? '').toUpperCase() === 'DENIED';
  return (
    <Card size="small" title={r.type} extra={<StatusTag value={String((r as unknown as Row).state ?? '')} />}>
      <JsonView value={r} maxHeight={260} />
      <Space style={{ marginBlockStart: 12 }}>
        <ActionButton
          label={denied ? t('publicGraph.restore') : t('publicGraph.deny')}
          reason="required"
          button={{ danger: !denied }}
          onSubmit={(v, key) => call.post('biz', `/admin/public-graph/relations/${r.id}:${denied ? 'restore' : 'deny'}`, { expected_version: r.version, reason: v.reason }, key)}
          onDone={onDone}
        />
      </Space>
      {(r as unknown as Row).updated_at ? <DateTime value={String((r as unknown as Row).updated_at)} /> : null}
    </Card>
  );
}
