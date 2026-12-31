import { type Entity, type PropertyValue } from '@basira/api';
import { Can } from '@basira/auth';
import { useOntology } from '@basira/ontology';
import { ActionButton, DateTime, useFormat } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Checkbox, Form, Input, InputNumber, Select, Space, Table, Tag, Tooltip, Typography } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';
import { biz } from '../biz';

const show = (v: unknown) => (typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v));

/**
 * 属性按来源（评审 R5-P04）：每个属性的各来源取值、可靠度、录入人；显示值标“采用”，冲突可见。
 * 只能新增一个来源的值或撤回某个值，不能整体覆盖。可信层实体的修改需要审批，这里不提供。
 */
export function PropertySources({ entity, onChanged }: { entity: Entity; onChanged: () => void }) {
  const { t } = useTranslation('wb');
  const o = useOntology();
  const f = useFormat();
  const [all, setAll] = useState(false);
  const q = useQuery({
    queryKey: ['entity', entity.id, 'property-values', all],
    queryFn: () => biz.get<PropertyValue[]>(`/graph/entities/${entity.id}/property-values`, { include_retracted: all ? 'true' : undefined }),
  });
  const editable = entity.org_id !== 'PUBLIC' && entity.tier !== 'TRUSTED' && entity.state !== 'merged';
  const readOnlyWhy = entity.tier === 'TRUSTED' ? t('entity.props.trusted') : null;
  const defs = o?.properties(entity.type) ?? [];
  const conflicts = entity.property_conflicts ?? {};
  const refresh = () => {
    void q.refetch();
    onChanged();
  };
  const kindLabel = (v: PropertyValue) => t(`entity.props.kind.${v.source_kind}`);

  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Typography.Paragraph type="secondary" style={{ marginBlockEnd: 0 }}>{t('entity.props.hint')}</Typography.Paragraph>
      <Space>
        <Checkbox checked={all} onChange={(e) => setAll(e.target.checked)}>{t('entity.props.showRetracted')}</Checkbox>
        {entity.org_id !== 'PUBLIC' && (
          <Can perm="biz.graph:edit" write>
            <ActionButton
              label={t('entity.props.add')}
              reason="required"
              width={560}
              disabledReason={editable ? null : readOnlyWhy}
              description={t('entity.props.addDesc')}
              fields={(form) => (
                <>
                  <Form.Item name="property" label={t('entity.props.property')} rules={[{ required: true }]}>
                    <Select
                      options={defs.map((d) => ({ value: d.code, label: o?.propertyName(entity.type, d.code, f.lang) ?? d.code }))}
                      onChange={() => form.setFieldValue('value', undefined)}
                    />
                  </Form.Item>
                  <Form.Item noStyle shouldUpdate={(a, b) => a.property !== b.property}>
                    {() => {
                      const d = defs.find((x) => x.code === form.getFieldValue('property'));
                      return (
                        <Form.Item name="value" label={t('entity.props.value')} rules={[{ required: true }]}>
                          {d?.data_type === 'NUMBER' ? (
                            <InputNumber style={{ width: '100%' }} />
                          ) : d?.data_type === 'ENUM' ? (
                            <Select options={(d.enum_values ?? []).map((v) => ({ value: v, label: o?.propertyValue(entity.type, d.code, v, f.lang) ?? v }))} />
                          ) : (
                            <Input
                              dir="auto"
                              maxLength={d?.format === 'country' ? 2 : 2000}
                              placeholder={d?.data_type === 'DATE' ? 'YYYY-MM-DD' : d?.format === 'country' ? t('entity.props.countryHint') : undefined}
                              onChange={d?.format === 'country' ? (e) => form.setFieldValue('value', e.target.value.toUpperCase()) : undefined}
                            />
                          )}
                        </Form.Item>
                      );
                    }}
                  </Form.Item>
                  <Form.Item name="asset_id" label={t('entity.props.asset')} extra={t('entity.props.assetHint')}>
                    <Input maxLength={40} />
                  </Form.Item>
                  <Space>
                    <Form.Item name="reliability" label={t('entity.props.reliability')}>
                      <Select allowClear style={{ width: 120 }} options={['A', 'B', 'C', 'D', 'E', 'F'].map((v) => ({ value: v, label: v }))} />
                    </Form.Item>
                    <Form.Item name="credibility" label={t('entity.props.credibility')}>
                      <Select allowClear style={{ width: 120 }} options={[1, 2, 3, 4, 5, 6].map((v) => ({ value: v, label: String(v) }))} />
                    </Form.Item>
                  </Space>
                  <Form.Item name="note" label={t('entity.props.note')}>
                    <Input maxLength={500} dir="auto" />
                  </Form.Item>
                </>
              )}
              onSubmit={(v, key) =>
                biz.post(
                  '/graph/changes',
                  {
                    reason: v.reason,
                    property_values: [
                      {
                        entity: { id: entity.id },
                        property: v.property,
                        value: v.value,
                        asset_id: v.asset_id || undefined,
                        reliability: v.reliability || undefined,
                        credibility: v.credibility || undefined,
                        note: v.note || undefined,
                      },
                    ],
                  },
                  key,
                )
              }
              onDone={refresh}
            />
          </Can>
        )}
      </Space>
      <Table<PropertyValue>
        size="small"
        rowKey="id"
        loading={q.isLoading}
        pagination={false}
        dataSource={q.data ?? []}
        rowClassName={(v) => (v.retracted_at ? 'row-muted' : '')}
        columns={[
          {
            title: t('entity.props.property'),
            render: (_, v) => (
              <Space size={4}>
                <span>{o?.propertyName(entity.type, v.property, f.lang) ?? v.property}</span>
                {conflicts[v.property] > 1 && <Tag color="warning">{t('entity.props.conflict', { count: conflicts[v.property] })}</Tag>}
              </Space>
            ),
          },
          {
            title: t('entity.props.value'),
            render: (_, v) => (
              <Space size={4}>
                <span dir="auto" style={{ textDecoration: v.retracted_at ? 'line-through' : undefined }}>{o?.propertyValue(entity.type, v.property, v.value, f.lang) ?? show(v.value)}</span>
                {v.displayed && <Tag color="green">{t('entity.props.displayed')}</Tag>}
              </Space>
            ),
          },
          {
            title: t('entity.props.source'),
            render: (_, v) => (
              <Space size={4} wrap>
                <Tag>{kindLabel(v)}</Tag>
                {v.asset_id && (
                  <Link to={`/assets/${v.asset_id}${v.segment_id ? `#seg-${v.segment_id}` : ''}`}>
                    <bdi>{v.asset_id}</bdi>
                  </Link>
                )}
                {v.merged_from && (
                  <Tooltip title={t('entity.props.mergedFrom')}>
                    <Link to={`/entities/${v.merged_from}`}><bdi>↩ {v.merged_from}</bdi></Link>
                  </Tooltip>
                )}
              </Space>
            ),
          },
          {
            title: t('entity.props.rating'),
            render: (_, v) => (v.reliability || v.credibility ? `${v.reliability ?? '-'}${v.credibility ?? ''}` : '—'),
          },
          {
            title: t('entity.props.assertedBy'),
            render: (_, v) => (
              <Space direction="vertical" size={0}>
                <bdi>{v.asserted_by ?? '—'}</bdi>
                <DateTime value={v.asserted_at} />
                {v.note && <Typography.Text type="secondary" dir="auto">{v.note}</Typography.Text>}
              </Space>
            ),
          },
          {
            title: '',
            render: (_, v) =>
              v.retracted_at ? (
                <Tooltip title={`${v.retracted_by ?? ''} ${v.retract_reason ?? ''}`}>
                  <Typography.Text type="secondary">{t('entity.props.retracted')}</Typography.Text>
                </Tooltip>
              ) : (
                editable && (
                  <Can perm="biz.graph:edit" write>
                    <ActionButton
                      label={t('entity.props.retract')}
                      reason="required"
                      button={{ size: 'small', type: 'link', danger: true }}
                      description={t('entity.props.retractDesc', { value: o?.propertyValue(entity.type, v.property, v.value, f.lang) ?? show(v.value) })}
                      onSubmit={(x, key) =>
                        biz.post('/graph/changes', { reason: x.reason, retract_property_values: [{ id: v.id, reason: x.reason }] }, key)
                      }
                      onDone={refresh}
                    />
                  </Can>
                )
              ),
          },
        ]}
      />
    </Space>
  );
}
