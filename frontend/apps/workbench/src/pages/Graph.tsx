import { resolvedEntities, type Entity, type Relation, type ResolveHit, type Row, type Subgraph } from '@basira/api';
import { Can } from '@basira/auth';
import { activeIn, GraphCanvas, timeSpan, type GraphLayout, type Selection } from '@basira/graph';
import { useOntology } from '@basira/ontology';
import { ActionButton, PageHeader, TruncatedNotice, useErrorMessage, useFormat } from '@basira/ui';
import { useMutation, useQuery } from '@tanstack/react-query';
import { AutoComplete, Button, Card, Col, Empty, Form, Input, Row as AntRow, Segmented, Select, Slider, Space, Switch, TreeSelect } from 'antd';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useSearchParams } from 'react-router';
import { EntitySelect } from '../components/pickers';
import { biz } from '../biz';
import { newSessionLink } from '../fusion';
import { useNavigate } from 'react-router';
import { EntityPanel, RelationPanel } from '../components/GraphSide';

const DAY = 86_400_000;

function merge(a: Subgraph, b: Subgraph): Subgraph {
  const nodes = new Map(a.nodes.map((n) => [n.id, n]));
  b.nodes.forEach((n) => nodes.set(n.id, n));
  const edges = new Map(a.edges.map((e) => [e.id, e]));
  b.edges.forEach((e) => edges.set(e.id, e));
  return { nodes: [...nodes.values()], edges: [...edges.values()], truncated: a.truncated || b.truncated };
}

/**
 * 图谱（6.1、6.2）：以实体为起点展开子图；按层级、关系类型、实体类型（含子类型）、时间过滤；双击展开一层；
 * 最短路径；选中关系显示溯源证据；手工新增候选关系；包含公共图谱。
 */
export default function Graph() {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const err = useErrorMessage();
  const [params, setParams] = useSearchParams();
  const [g, setG] = useState<Subgraph>({ nodes: [], edges: [] });
  const [sel, setSel] = useState<Selection | null>(null);
  const [layout, setLayout] = useState<GraphLayout>('cose');
  const [tier, setTier] = useState<string>('ALL');
  const [relTypes, setRelTypes] = useState<string[]>([]);
  const [entTypes, setEntTypes] = useState<string[]>([]);
  const [withPublic, setWithPublic] = useState(false);
  const [range, setRange] = useState<[number, number] | null>(null);
  const [q, setQ] = useState('');
  const nav = useNavigate();

  const resolve = useQuery({
    queryKey: ['resolve', q],
    queryFn: () => biz.get<ResolveHit[]>('/graph/resolve', { names: q }).then(resolvedEntities),
    enabled: q.trim().length >= 2,
  });

  const load = useMutation({
    mutationFn: (seeds: string[]) =>
      biz.post<Subgraph>('/graph/subgraph', {
        seed_ids: seeds,
        depth: 1,
        tier: tier === 'ALL' ? undefined : tier,
        relation_types: relTypes.length ? relTypes : undefined,
      }),
    onError: err,
  });

  const expand = useCallback(
    async (seeds: string[], replace = false) => {
      const r = await load.mutateAsync(seeds);
      let next = r;
      if (withPublic) {
        const pub = r.nodes.map((n) => n.public_entity_id).filter((x): x is string => !!x);
        if (pub.length) next = merge(r, await load.mutateAsync(pub));
      }
      setG((cur) => (replace ? next : merge(cur, next)));
    },
    [load, withPublic],
  );

  // 从其他页面带入：?entity=ENT-1（多个用逗号分隔，如情报关联推荐的共同实体）或 ?relation=REL-1
  useEffect(() => {
    const ent = params.get('entity');
    const rel = params.get('relation');
    if (ent) void expand(ent.split(',').map((x) => x.trim()).filter(Boolean).slice(0, 20), true).catch(() => undefined);
    else if (rel)
      void biz
        .get<Relation>(`/graph/relations/${rel}`)
        .then((r) => expand([r.source_entity_id, r.target_entity_id], true).then(() => setSel({ kind: 'edge', id: rel })))
        .catch(err);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [params]);

  const paths = useMutation({
    mutationFn: (v: { from: string; to: string }) => biz.post<Row>('/graph/paths', { from_id: v.from, to_id: v.to, max_depth: 4 }),
    onSuccess: (r) => {
      const nodes = (r.nodes as Entity[]) ?? [];
      const edges = ((r.paths as Row[]) ?? []).flatMap((p) => (p.edges as Relation[]) ?? []);
      setG((cur) => merge(cur, { nodes, edges }));
    },
    onError: err,
  });

  const allowedTypes = useMemo(() => {
    if (!o || entTypes.length === 0) return null;
    return new Set(entTypes.flatMap((c) => o.descendants(c)));
  }, [o, entTypes]);

  const bounds = useMemo(() => {
    const ts = g.edges.flatMap((e) => timeSpan(e)).filter((x): x is string => !!x).map((x) => Date.parse(x));
    if (ts.length < 2) return null;
    return [Math.min(...ts), Math.max(...ts)] as [number, number];
  }, [g.edges]);

  const view = useMemo(() => {
    const nodes = g.nodes.filter((n) => !allowedTypes || allowedTypes.has(n.type)).filter((n) => withPublic || n.org_id !== 'PUBLIC');
    const ids = new Set(nodes.map((n) => n.id));
    const edges = g.edges
      .filter((e) => ids.has(e.source_entity_id) && ids.has(e.target_entity_id))
      .filter((e) => tier === 'ALL' || e.tier === tier)
      .filter((e) => relTypes.length === 0 || relTypes.includes(e.type))
      .filter((e) => !range || activeIn(e, range[0], range[1]));
    return { nodes, edges };
  }, [g, allowedTypes, withPublic, tier, relTypes, range]);

  const nodeMap = useMemo(() => new Map(g.nodes.map((n) => [n.id, n])), [g.nodes]);
  const selected = sel?.kind === 'node' ? nodeMap.get(sel.id) : undefined;
  const selectedRel = sel?.kind === 'edge' ? g.edges.find((e) => e.id === sel.id) : undefined;

  const typeTree = useMemo(() => {
    if (!o) return [];
    type TreeNode = { value: string; title: string; children?: TreeNode[] };
    const build = (code: string): TreeNode => {
      const kids = o.children(code).map((c) => build(c.code));
      return { value: code, title: o.typeName(code, f.lang), children: kids.length ? kids : undefined };
    };
    return o.roots().map((r) => build(r.code));
  }, [o, f.lang]);

  const ownNodes = g.nodes.filter((n) => n.org_id !== 'PUBLIC');

  return (
    <>
      <PageHeader
        title={t('graph.title')}
        extra={
          <>
            <AutoComplete
              style={{ width: 280 }}
              value={q}
              onChange={setQ}
              placeholder={t('graph.findEntity')}
              options={(resolve.data ?? []).map((e) => ({ value: e.id, label: `${e.label} · ${o?.typeName(e.type, f.lang) ?? e.type}` }))}
              onSelect={(id: string) => {
                setQ('');
                setParams({ entity: id });
              }}
            />
            <Can perm="biz.fusion-session:edit" write>
              <Button
                disabled={view.nodes.length === 0}
                onClick={() =>
                  nav(
                    selectedRel
                      ? newSessionLink({ relation: [selectedRel.id] })
                      : newSessionLink({ entity: selected ? [selected.id] : view.nodes.filter((n) => n.org_id !== 'PUBLIC').map((n) => n.id).slice(0, 50) }),
                  )
                }
              >
                {t('fusionWb.openIn')}
              </Button>
            </Can>
            <Button onClick={() => setG({ nodes: [], edges: [] })}>{t('graph.clear')}</Button>
          </>
        }
      />
      <Card size="small">
        <Space wrap>
          <Segmented
            value={tier}
            onChange={(v) => setTier(String(v))}
            options={[
              { value: 'ALL', label: t('graph.tierAll') },
              { value: 'CANDIDATE', label: t('common:tier.candidate') },
              { value: 'TRUSTED', label: t('common:tier.trusted') },
            ]}
          />
          <TreeSelect
            multiple
            treeData={typeTree}
            value={entTypes}
            onChange={setEntTypes}
            placeholder={t('graph.entityTypes')}
            style={{ minWidth: 200 }}
            treeDefaultExpandAll
          />
          <Select
            mode="multiple"
            value={relTypes}
            onChange={setRelTypes}
            placeholder={t('graph.relationTypes')}
            style={{ minWidth: 200 }}
            options={(o?.relationTypes() ?? []).map((r) => ({ value: r.code, label: o!.relationName(r.code, f.lang) }))}
          />
          <Space>
            <Switch checked={withPublic} onChange={setWithPublic} />
            {t('graph.includePublic')}
          </Space>
          <Segmented
            value={layout}
            onChange={(v) => setLayout(v as GraphLayout)}
            options={[
              { value: 'cose', label: t('graph.layoutForce') },
              { value: 'breadthfirst', label: t('graph.layoutTree') },
              { value: 'circle', label: t('graph.layoutCircle') },
            ]}
          />
        </Space>
      </Card>
      <TruncatedNotice truncated={g.truncated} />
      <AntRow gutter={16} style={{ marginBlockStart: 12 }}>
        <Col xs={24} xl={16}>
          {view.nodes.length === 0 ? (
            <Card>
              <Empty description={t('graph.empty')} />
            </Card>
          ) : (
            <GraphCanvas
              nodes={view.nodes}
              edges={view.edges}
              ontology={o}
              lang={f.lang}
              layout={layout}
              onExpand={(id) => void expand([id]).catch(() => undefined)}
              onSelect={setSel}
              ariaLabel={t('graph.canvasLabel', { nodes: view.nodes.length, edges: view.edges.length })}
            />
          )}
          {bounds && (
            <div dir="ltr" style={{ paddingInline: 16 }}>
              <Slider
                range
                min={bounds[0]}
                max={bounds[1]}
                step={DAY}
                value={range ?? bounds}
                onChange={(v) => setRange(v as [number, number])}
                tooltip={{ formatter: (v) => (v ? f.dateTime(new Date(v).toISOString()) : '') }}
              />
            </div>
          )}
        </Col>
        <Col xs={24} xl={8}>
          <Space direction="vertical" style={{ width: '100%' }}>
            <Card size="small" title={t('graph.selection')}>
              {selected && (
                <Space direction="vertical" style={{ width: '100%' }}>
                  <EntityPanel entity={selected} />
                  <Button loading={load.isPending} onClick={() => void expand([selected.id]).catch(() => undefined)}>
                    {t('graph.expand')}
                  </Button>
                </Space>
              )}
              {selectedRel && <RelationPanel relation={selectedRel} nodes={nodeMap} onChanged={() => setParams({ relation: selectedRel.id })} />}
              {!selected && !selectedRel && <Empty description={t('graph.selectHint')} />}
            </Card>
            <Card size="small" title={t('graph.paths')}>
              <Form layout="vertical" onFinish={(v: { from: string; to: string }) => paths.mutate(v)}>
                <Form.Item name="from" label={t('graph.from')} rules={[{ required: true }]}>
                  <Select showSearch optionFilterProp="label" options={g.nodes.map((n) => ({ value: n.id, label: n.label }))} />
                </Form.Item>
                <Form.Item name="to" label={t('graph.to')} rules={[{ required: true }]}>
                  <EntitySelect extra={g.nodes} />
                </Form.Item>
                <Button htmlType="submit" loading={paths.isPending}>
                  {t('graph.findPath')}
                </Button>
              </Form>
            </Card>
            <Can perm="biz.graph:edit" write>
              <Card size="small" title={t('graph.addEntity')}>
                <ActionButton
                  label={t('graph.addEntity')}
                  description={t('graph.addEntityDesc')}
                  reason="required"
                  initialValues={{ type: o?.type('person') ? 'person' : undefined }}
                  fields={() => (
                    <>
                      <Form.Item name="type" label={t('common:field.type')} rules={[{ required: true }]}>
                        <TreeSelect treeData={typeTree} treeDefaultExpandAll showSearch treeNodeFilterProp="title" />
                      </Form.Item>
                      <Form.Item name="label" label={t('graph.entityName')} rules={[{ required: true, whitespace: true, max: 500 }]}>
                        <Input dir="auto" />
                      </Form.Item>
                      <Form.Item name="aliases" label={t('graph.aliases')} extra={t('graph.aliasesHint')}>
                        <Select mode="tags" open={false} tokenSeparators={[',', '，']} />
                      </Form.Item>
                    </>
                  )}
                  onSubmit={(v, key) =>
                    biz.post<{ entities: { id: string }[] }>(
                      '/graph/changes',
                      {
                        reason: v.reason,
                        entities: [
                          {
                            ref: 'new',
                            type: v.type,
                            label: String(v.label).trim(),
                            aliases: ((v.aliases as string[] | undefined) ?? []).map((a) => a.trim()).filter(Boolean),
                            origin: 'MANUAL',
                          },
                        ],
                      },
                      key,
                    )
                  }
                  onDone={(r) => {
                    const id = (r as { entities?: { id: string }[] }).entities?.[0]?.id;
                    if (id) {
                      void expand([id]).catch(() => undefined);
                      setSel({ kind: 'node', id });
                    }
                  }}
                />
              </Card>
              <Card size="small" title={t('graph.addRelation')}>
                <ActionButton
                  label={t('graph.addRelation')}
                  disabledReason={ownNodes.length < 2 ? t('graph.needTwo') : null}
                  reason="required"
                  fields={() => (
                    <>
                      <Form.Item name="source" label={t('graph.subject')} rules={[{ required: true }]}>
                        <Select options={ownNodes.map((n) => ({ value: n.id, label: n.label }))} />
                      </Form.Item>
                      <Form.Item name="type" label={t('common:field.type')} rules={[{ required: true }]}>
                        <Select options={(o?.relationTypes() ?? []).map((r) => ({ value: r.code, label: o!.relationName(r.code, f.lang) }))} />
                      </Form.Item>
                      <Form.Item name="target" label={t('graph.object')} rules={[{ required: true }]}>
                        <Select options={ownNodes.map((n) => ({ value: n.id, label: n.label }))} />
                      </Form.Item>
                      <Form.Item name="description" label={t('common:field.description')}>
                        <Input.TextArea rows={2} dir="auto" />
                      </Form.Item>
                    </>
                  )}
                  onSubmit={(v, key) =>
                    biz.post<Row>(
                      '/graph/changes',
                      {
                        reason: v.reason,
                        relations: [
                          // 数据服务的格式：新建关系要有 ref，两端为 {id}
                          { ref: 'new', source: { id: v.source }, target: { id: v.target }, type: v.type, description: v.description || undefined },
                        ],
                      },
                      key,
                    )
                  }
                  onDone={() => void expand([...new Set(ownNodes.map((n) => n.id))].slice(0, 20)).catch(() => undefined)}
                />
              </Card>
            </Can>
          </Space>
        </Col>
      </AntRow>
    </>
  );
}
