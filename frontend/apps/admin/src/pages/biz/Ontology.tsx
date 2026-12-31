import { ApiError, newIdempotencyKey, type EntityType, type MethodTag, type OntologyDoc, type RelationType } from '@basira/api';
import { nameOf } from '@basira/i18n';
import { ActionButton, DateTime, errorText, JsonField, PageHeader, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, App, Button, Card, Checkbox, Col, Empty, Form, Input, List, Modal, Row, Select, Space, Table, Tag, Tree, Typography } from 'antd';
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { diffOntology, lineage, typeTree, type Change, type TypeNode } from '../../ontologyDiff';

interface TreeData {
  key: string;
  title: ReactNode;
  children: TreeData[];
}

interface Version {
  version: number;
  status: string;
  content: OntologyDoc;
  note?: string;
  created_by?: string;
  updated_at?: string;
  approval_id?: string;
  row_version?: number;
}

/**
 * 本体编辑器（6.6）：左侧类型树，中间编辑所选类型（三种语言名称、属性），右侧关系约束预览；
 * 保存前显示与已发布版本的变更摘要；提交后由另一名公共数据管理员在审批中处理。
 */
export default function Ontology() {
  const { t, i18n } = useTranslation('admin');
  const { message } = App.useApp();
  const q = useQuery({ queryKey: ['admin-ontology'], queryFn: () => call.get<{ published: Version; draft: Version | null }>('biz', '/admin/ontology') });
  const [doc, setDoc] = useState<OntologyDoc | null>(null);
  const [selected, setSelected] = useState<string | null>(null);
  const [note, setNote] = useState('');
  const [summary, setSummary] = useState<Change[] | null>(null);
  const [busy, setBusy] = useState(false);
  const saveKey = useRef(newIdempotencyKey());
  const draft = q.data?.draft ?? null;
  const published = q.data?.published;
  const locked = !!draft && draft.status !== 'DRAFT';

  useEffect(() => {
    if (!q.data) return;
    setDoc(structuredClone((q.data.draft ?? q.data.published).content));
    setNote(q.data.draft?.note ?? '');
  }, [q.data]);

  const changes = useMemo(() => (doc && published ? diffOntology(published.content, doc) : []), [doc, published]);
  const dirty = useMemo(() => !!doc && !!q.data && JSON.stringify(doc) !== JSON.stringify((q.data.draft ?? q.data.published).content), [doc, q.data]);
  const type = doc?.entity_types.find((x) => x.code === selected) ?? null;
  const lang = i18n.language;

  const save = async () => {
    if (!doc) return;
    setBusy(true);
    try {
      await call.put('biz', '/admin/ontology', { content: doc, note, row_version: draft?.row_version }, saveKey.current);
      saveKey.current = newIdempotencyKey();
      setSummary(null);
      message.success(t('common:saved'));
      await q.refetch();
    } catch (e) {
      if (e instanceof ApiError && e.isConflict) Modal.warning({ title: t('common:conflict.title'), content: t('ontology.conflict') });
      else message.error(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  const updateType = (code: string, next: EntityType | null) =>
    setDoc((d) => {
      if (!d) return d;
      const list = d.entity_types.filter((x) => x.code !== code);
      return { ...d, entity_types: next ? [...list, next].sort((a, b) => d.entity_types.findIndex((x) => x.code === a.code) - d.entity_types.findIndex((x) => x.code === b.code)) : list };
    });

  const toTree = (nodes: TypeNode[]): TreeData[] =>
    nodes.map((n) => ({
      key: n.key,
      title: (
        <span style={{ fontStyle: n.type.abstract ? 'italic' : undefined }}>
          {nameOf(n.type.names, lang, n.key)} <Typography.Text type="secondary" style={{ fontSize: 12 }}>{n.key}</Typography.Text>
        </span>
      ),
      children: toTree(n.children),
    }));

  if (q.error) return <Alert type="error" showIcon message={errorText(q.error)} />;
  return (
    <>
      <PageHeader
        title={t('ontology.title')}
        sub={
          <Space wrap>
            <span>{t('ontology.published', { v: published?.version ?? '—' })}</span>
            {draft && (
              <>
                <span>{t('ontology.draft', { v: draft.version })}</span>
                <StatusTag value={draft.status} />
                {draft.updated_at && <DateTime value={draft.updated_at} />}
              </>
            )}
          </Space>
        }
        extra={
          !locked && (
            <>
              <Button disabled={!dirty} onClick={() => setSummary(changes)}>{t('ontology.save')}</Button>
              <ActionButton
                label={t('ontology.submit')}
                reason="none"
                disabledReason={!draft ? t('ontology.noDraft') : dirty ? t('ontology.unsaved') : null}
                description={t('ontology.submitImpact', { n: changes.length })}
                onSubmit={(_, key) => call.post('biz', '/admin/ontology:submit', {}, key)}
                onDone={() => void q.refetch()}
                button={{ type: 'primary' }}
              />
            </>
          )
        }
      />
      {locked && <Alert type="info" showIcon style={{ marginBlockEnd: 12 }} message={t('ontology.locked')} />}
      <Row gutter={16}>
        <Col xs={24} md={7}>
          <Card size="small" title={t('ontology.types')} extra={!locked && <NewType doc={doc} onAdd={(x) => { updateType(x.code, x); setSelected(x.code); }} />}>
            {doc ? <Tree showLine defaultExpandAll selectedKeys={selected ? [selected] : []} onSelect={(k) => setSelected(k[0] ? String(k[0]) : null)} treeData={toTree(typeTree(doc.entity_types))} /> : <Empty />}
          </Card>
        </Col>
        <Col xs={24} md={10}>
          {type ? (
            <TypeEditor key={type.code + (draft?.row_version ?? 0)} type={type} types={doc!.entity_types} locked={locked} onChange={(x) => updateType(type.code, x)} />
          ) : (
            <Card size="small"><Empty description={t('ontology.pick')} /></Card>
          )}
        </Col>
        <Col xs={24} md={7}>
          <Constraints doc={doc} code={selected} />
          <MethodTags tags={doc?.method_tags ?? []} locked={locked} onChange={(m) => setDoc((d) => (d ? { ...d, method_tags: m } : d))} />
          <Card size="small" title={t('ontology.changes', { n: changes.length })} style={{ marginBlockStart: 16 }}>
            <ChangeList changes={changes} />
          </Card>
        </Col>
      </Row>
      <Modal open={!!summary} title={t('ontology.summary')} onCancel={() => setSummary(null)} onOk={() => void save()} confirmLoading={busy} okText={t('ontology.save')} width={640}>
        <ChangeList changes={summary ?? []} />
        {summary?.some((c) => c.kind === 'tighten') && <Alert type="warning" showIcon style={{ marginBlock: 12 }} message={t('ontology.tightenWarn')} />}
        <Typography.Paragraph style={{ marginBlockStart: 12 }}>{t('field.note')}</Typography.Paragraph>
        <Input.TextArea rows={3} value={note} maxLength={1000} onChange={(e) => setNote(e.target.value)} />
      </Modal>
    </>
  );
}

function ChangeList({ changes }: { changes: Change[] }) {
  const { t } = useTranslation('admin');
  if (!changes.length) return <Typography.Text type="secondary">{t('ontology.noChanges')}</Typography.Text>;
  const color = { relax: 'green', tighten: 'red', edit: 'blue' } as const;
  return (
    <List
      size="small"
      dataSource={changes}
      renderItem={(c) => (
        <List.Item>
          <Space wrap>
            <Tag color={color[c.kind]}>{t(`ontology.kind.${c.kind}`)}</Tag>
            <span>{t(`ontology.object.${c.object}`)}</span>
            <Typography.Text code dir="ltr">{c.code}</Typography.Text>
            <span>{t(`ontology.detail.${c.detail}`)}</span>
          </Space>
        </List.Item>
      )}
    />
  );
}

/** 中间栏：三种语言名称、父类型、抽象；属性以 JSON 编辑（字段较多，后端校验）。 */
function TypeEditor({ type, types, locked, onChange }: { type: EntityType; types: EntityType[]; locked: boolean; onChange: (t: EntityType | null) => void }) {
  const { t } = useTranslation('admin');
  const [form] = Form.useForm();
  const apply = (v: Record<string, unknown>) => {
    let properties = type.properties;
    try {
      properties = JSON.parse(String(v.properties));
    } catch {
      return;
    }
    onChange({
      ...type,
      names: { zh: v.zh as string, en: v.en as string, ar: v.ar as string },
      description: (v.description as string) || undefined,
      parent: (v.parent as string) || null,
      abstract: !!v.abstract,
      properties,
    });
  };
  return (
    <Card
      size="small"
      title={<Typography.Text code dir="ltr">{type.code}</Typography.Text>}
      extra={!locked && <Button danger size="small" onClick={() => onChange(null)}>{t('ontology.removeType')}</Button>}
    >
      <Form
        form={form}
        layout="vertical"
        disabled={locked}
        initialValues={{ ...type.names, description: type.description, parent: type.parent ?? undefined, abstract: !!type.abstract, properties: JSON.stringify(type.properties ?? [], null, 2) }}
        onValuesChange={(_, all) => apply(all)}
      >
        <Form.Item name="zh" label={t('ontology.name', { lang: '中文' })} rules={[{ required: true }]}><Input /></Form.Item>
        <Form.Item name="en" label={t('ontology.name', { lang: 'English' })} rules={[{ required: true }]}><Input dir="ltr" /></Form.Item>
        <Form.Item name="ar" label={t('ontology.name', { lang: 'العربية' })} rules={[{ required: true }]}><Input dir="rtl" /></Form.Item>
        <Form.Item name="description" label={t('field.description')}><Input.TextArea rows={2} /></Form.Item>
        <Form.Item name="parent" label={t('ontology.parent')}>
          <Select
            allowClear
            showSearch
            options={types.filter((x) => x.code !== type.code && !lineage(types, x.code).includes(type.code)).map((x) => ({ value: x.code, label: x.code }))}
          />
        </Form.Item>
        <Form.Item name="abstract" valuePropName="checked"><Checkbox>{t('ontology.abstract')}</Checkbox></Form.Item>
        <JsonField name="properties" label={t('ontology.properties')} rows={12} />
      </Form>
    </Card>
  );
}

function NewType({ doc, onAdd }: { doc: OntologyDoc | null; onAdd: (t: EntityType) => void }) {
  const { t } = useTranslation('admin');
  return (
    <ActionButton
      label={t('ontology.addType')}
      button={{ size: 'small' }}
      fields={() => (
        <>
          <Form.Item name="code" label={t('field.code')} rules={[{ required: true, pattern: /^[a-z][a-z0-9_]{1,47}$/ }, { validator: async (_, v) => { if (doc?.entity_types.some((x) => x.code === v)) throw new Error(t('ontology.exists')); } }]}>
            <Input dir="ltr" />
          </Form.Item>
          <Form.Item name="zh" label={t('ontology.name', { lang: '中文' })} rules={[{ required: true }]}><Input /></Form.Item>
        </>
      )}
      onSubmit={async (v) => onAdd({ code: String(v.code), names: { zh: String(v.zh), en: String(v.code), ar: String(v.code) }, properties: [] })}
      write
    />
  );
}

/**
 * 手法词表（doc/航迹参与交叉印证设计.md 3.2）：模型抽取关系时只能从这里选手法编码；说明是给模型的定义。
 * 已发布的编码不能删除，可以停用（disabled）。整表以 JSON 编辑，后端校验。
 */
function MethodTags({ tags, locked, onChange }: { tags: MethodTag[]; locked: boolean; onChange: (m: MethodTag[]) => void }) {
  const { t, i18n } = useTranslation('admin');
  const [text, setText] = useState<string | null>(null);
  const [bad, setBad] = useState(false);
  const apply = () => {
    try {
      const v = JSON.parse(text ?? '[]');
      if (!Array.isArray(v)) throw new Error('not a list');
      onChange(v as MethodTag[]);
      setText(null);
    } catch {
      setBad(true);
    }
  };
  return (
    <Card
      size="small"
      title={t('ontology.methods', { n: tags.length })}
      style={{ marginBlockStart: 16 }}
      extra={!locked && <Button size="small" onClick={() => { setBad(false); setText(JSON.stringify(tags, null, 2)); }}>{t('ontology.editMethods')}</Button>}
    >
      <Table
        size="small"
        rowKey="code"
        pagination={false}
        dataSource={tags}
        locale={{ emptyText: t('ontology.noMethods') }}
        columns={[
          { title: t('field.name'), render: (_, m: MethodTag) => <Typography.Text delete={!!m.disabled}>{nameOf(m.names, i18n.language, m.code)}</Typography.Text> },
          { title: t('field.code'), render: (_, m: MethodTag) => <Typography.Text code dir="ltr">{m.code}</Typography.Text> },
          { title: t('field.description'), render: (_, m: MethodTag) => <Typography.Text type="secondary" style={{ fontSize: 12 }}>{m.description ?? '—'}</Typography.Text> },
        ]}
      />
      <Modal open={text !== null} title={t('ontology.editMethods')} onCancel={() => setText(null)} onOk={apply} okText={t('ontology.applyMethods')} width={720}>
        <Typography.Paragraph type="secondary">{t('ontology.methodsHelp')}</Typography.Paragraph>
        <Input.TextArea rows={18} dir="ltr" style={{ fontFamily: 'monospace', fontSize: 12 }} value={text ?? ''} onChange={(e) => { setBad(false); setText(e.target.value); }} />
        {bad && <Alert type="error" showIcon style={{ marginBlockStart: 8 }} message={t('ontology.badMethods')} />}
      </Modal>
    </Card>
  );
}

/** 右栏：所选类型（含祖先）作为主体或客体可参与的关系。 */
function Constraints({ doc, code }: { doc: OntologyDoc | null; code: string | null }) {
  const { t, i18n } = useTranslation('admin');
  if (!doc || !code) return <Card size="small" title={t('ontology.relations')}><Empty image={Empty.PRESENTED_IMAGE_SIMPLE} /></Card>;
  const chain = lineage(doc.entity_types, code);
  const rel = (r: RelationType, side: 'subject_types' | 'object_types') => (r[side] ?? []).some((c) => chain.includes(c));
  const rows = doc.relation_types.filter((r) => rel(r, 'subject_types') || rel(r, 'object_types'));
  return (
    <Card size="small" title={t('ontology.relations')}>
      <Table
        size="small"
        rowKey="code"
        pagination={false}
        dataSource={rows}
        columns={[
          { title: t('field.name'), render: (_, r: RelationType) => nameOf(r.names, i18n.language, r.code) },
          { title: t('ontology.role'), render: (_, r: RelationType) => [rel(r, 'subject_types') && t('ontology.subject'), rel(r, 'object_types') && t('ontology.object_')].filter(Boolean).join(' / ') },
          { title: t('ontology.other'), render: (_, r: RelationType) => <span dir="ltr">{(rel(r, 'subject_types') ? r.object_types : r.subject_types).join(', ')}</span> },
        ]}
      />
    </Card>
  );
}
