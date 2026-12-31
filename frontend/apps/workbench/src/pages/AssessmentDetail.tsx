import { type Row } from '@basira/api';
import { Can } from '@basira/auth';
import { ActionButton, DateTime, PageHeader, StatusTag, TierTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, App, Button, Card, Descriptions, Form, Input, List, Radio, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate, useParams } from 'react-router';
import { newSessionLink } from '../fusion';
import { biz } from '../biz';
import { AssessmentStructureFields, AssessmentStructureView, structurePayload, type AssessmentStructureValues } from '../components/AssessmentStructure';
import { ObjectLink } from '../components/links';
import { DemoteButton } from '../components/DemoteButton';

/**
 * 研判结论详情：分析员确认 → 提交审批（审批通过后提升为已核实）；依据对象变化时提示并可确认。
 * 审批期间锁定。
 */
export default function AssessmentDetail() {
  const { id = '' } = useParams();
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const nav = useNavigate();
  const q = useQuery({ queryKey: ['assessment', id], queryFn: () => biz.get<Row>(`/assessments/${id}`) });
  const a = q.data;
  if (q.isError) return <Alert type="error" message={t('common:loadFailed')} />;
  const state = String(a?.state ?? '');
  const locked = !!a?.pending_approval || !!a?.promoting;
  // basis_diff：数据服务按指纹逐个对比出的变化（kind = shaken 动摇 / updated 有更新）；
  // changed_objects.objects：业务服务累加的依据变化通知；basis_changed：业务服务的“待复核”标记
  const changes = new Map<string, Row>();
  const notified = ((a?.changed_objects as Row | undefined)?.objects as Row[] | undefined) ?? [];
  for (const o of notified) changes.set(String(o.object_id ?? o.id), { kind: o.kind ?? 'updated', lost_assets: o.lost_assets, new_assets: o.new_assets });
  for (const o of (Array.isArray(a?.basis_diff) ? a.basis_diff : Array.isArray(a?.basis_changed) ? a.basis_changed : []) as Row[]) {
    changes.set(String(o.id), o);
  }
  const shaken = [...changes.values()].some((c) => c.kind === 'shaken') || a?.basis_shaken === true;
  const basisChanged = a?.basis_changed === true || changes.size > 0;
  const refetch = () => void q.refetch();

  return (
    <>
      <PageHeader
        title={<span dir="auto">{String(a?.title ?? id)}</span>}
        extra={
          a && (
            <>
              <StatusTag value={state} />
              <TierTag tier={state === 'verified' ? 'TRUSTED' : 'CANDIDATE'} />
              {state === 'verified' && <DemoteButton type="assessments" id={id!} version={Number(a.version)} onDone={refetch} />}
            </>
          )
        }
      />
      {basisChanged && (
        <Alert
          type={shaken ? 'error' : 'warning'}
          showIcon
          style={{ marginBlockEnd: 12 }}
          message={shaken ? t('assess.basisShaken') : t('assess.basisChanged')}
          action={
            <Can perm="biz.assessment:edit" write>
              <ActionButton
                label={t('assess.ackBasis')}
                button={{ size: 'small' }}
                description={t('assess.ackDesc')}
                reason="required"
                initialValues={{ decision: 'KEEP' }}
                fields={() => (
                  <Form.Item name="decision" label={t('assess.ackDecision')} rules={[{ required: true }]}>
                    <Radio.Group options={[{ value: 'KEEP', label: t('assess.ackKeep') }, { value: 'REVISE', label: t('assess.ackRevise') }]} />
                  </Form.Item>
                )}
                onSubmit={(v, key) => biz.post(`/assessments/${id}:ack-basis`, { reason: v.reason, decision: v.decision }, key)}
                onDone={refetch}
              />
            </Can>
          }
        />
      )}
      {locked && <Alert type="info" showIcon style={{ marginBlockEnd: 12 }} message={t('assess.locked')} />}
      {a && (
        <Space wrap style={{ marginBlockEnd: 12 }}>
          {state === 'pending_confirmation' && (
            <Can perm="biz.assessment:edit" write>
              <ActionButton
                label={t('assess.confirm')}
                reason="required"
                disabledReason={locked ? t('assess.locked') : null}
                onSubmit={(v, key) => biz.put(`/assessments/${id}`, { expected_version: a.version, state: 'analyst_confirmed', reason: v.reason }, key)}
                onDone={refetch}
              />
            </Can>
          )}
          {state === 'analyst_confirmed' && (
            <Can perm="biz.assessment:submit" write>
              <ActionButton
                label={t('assess.submit')}
                description={t('assess.submitDesc')}
                button={{ type: 'primary' }}
                reason="optional"
                disabledReason={locked ? t('assess.locked') : shaken ? t('assess.submitShaken') : null}
                onSubmit={(v, key) => biz.post(`/assessments/${id}:submit`, { expected_version: a.version, reason: v.reason }, key)}
                onDone={() => {
                  void message.success(t('common:submittedForApproval'));
                  refetch();
                }}
              />
            </Can>
          )}
          {['pending_confirmation', 'analyst_confirmed'].includes(state) && (
            <Can perm="biz.assessment:edit" write>
              <ActionButton
                label={t('common:action.edit')}
                reason="required"
                disabledReason={locked ? t('assess.locked') : null}
                initialValues={{
                  title: a.title,
                  statement: a.statement,
                  likelihood: a.likelihood ?? undefined,
                  confidence: a.confidence ?? undefined,
                  confidence_rationale: a.confidence_rationale ?? undefined,
                  alternatives: (a.alternatives as string[] | undefined) ?? [],
                  gaps: (a.gaps as AssessmentStructureValues['gaps']) ?? [],
                }}
                fields={() => (
                  <>
                    <Form.Item name="title" label={t('common:field.title')} rules={[{ required: true }]}>
                      <Input dir="auto" />
                    </Form.Item>
                    <Form.Item name="statement" label={t('assess.statement')} rules={[{ required: true }]}>
                      <Input.TextArea rows={6} dir="auto" />
                    </Form.Item>
                    <AssessmentStructureFields />
                  </>
                )}
                onSubmit={(v, key) =>
                  biz.put(
                    `/assessments/${id}`,
                    { ...structurePayload(v as AssessmentStructureValues), expected_version: a.version, title: v.title, statement: v.statement, reason: v.reason },
                    key,
                  )
                }
                onDone={refetch}
              />
              <ActionButton
                label={t('assess.deny')}
                reason="required"
                button={{ danger: true }}
                disabledReason={locked ? t('assess.locked') : null}
                onSubmit={(v, key) => biz.put(`/assessments/${id}`, { expected_version: a.version, state: 'denied', reason: v.reason }, key)}
                onDone={refetch}
              />
            </Can>
          )}
        </Space>
      )}
      <Card size="small">
        <Descriptions size="small" column={1} bordered>
          <Descriptions.Item label={t('assess.statement')}>
            <Typography.Paragraph dir="auto" style={{ whiteSpace: 'pre-wrap', margin: 0 }}>
              {String(a?.statement ?? '')}
            </Typography.Paragraph>
          </Descriptions.Item>
          <Descriptions.Item label={t('assess.rating')}>{String(a?.analyst_rating ?? '—')}</Descriptions.Item>
          <Descriptions.Item label={t('assess.validUntil')}><DateTime value={a?.valid_until as string} /></Descriptions.Item>
          <Descriptions.Item label={t('assess.author')}><bdi>{String(a?.created_by ?? a?.author_id ?? '')}</bdi></Descriptions.Item>
          <Descriptions.Item label={t('common:field.version')}>{String(a?.version ?? '')}</Descriptions.Item>
        </Descriptions>
      </Card>
      <Card size="small" title={t('assess.structure')} style={{ marginBlockStart: 12 }}>
        {a && <AssessmentStructureView a={a as AssessmentStructureValues} />}
      </Card>
      <Card
        size="small"
        title={t('assess.basis')}
        style={{ marginBlockStart: 12 }}
        extra={
          <Can perm="biz.fusion-session:edit" write>
            <Button
              size="small"
              onClick={() => {
                const basis = ((a?.basis as Row[]) ?? []).map((b) => ({ type: String(b.type), id: String(b.id) }));
                nav(
                  `${newSessionLink({
                    entity: basis.filter((b) => b.type === 'entity').map((b) => b.id),
                    relation: basis.filter((b) => b.type === 'relation').map((b) => b.id),
                  })}&title=${encodeURIComponent(String(a?.title ?? ''))}`,
                );
              }}
            >
              {t('fusionWb.openBasis')}
            </Button>
          </Can>
        }
      >
        <List
          size="small"
          dataSource={(a?.basis as Row[]) ?? []}
          renderItem={(b) => {
            const c = changes.get(String(b.id));
            const lost = (c?.lost_assets as string[] | undefined) ?? [];
            const added = (c?.new_assets as string[] | undefined) ?? [];
            return (
              <List.Item>
                <Space direction="vertical" size={2}>
                  <Space>
                    <span>{t(`common:object.${String(b.type)}`)}</span>
                    <ObjectLink type={String(b.type)} id={String(b.id)} />
                    <span>v{String(b.version)}</span>
                    {c && (c.kind === 'shaken' ? <Tag color="red">{t('assess.shaken')}</Tag> : <Tag color="orange">{t('assess.updated')}</Tag>)}
                  </Space>
                  {lost.length > 0 && (
                    <Typography.Text type="danger" style={{ fontSize: 12 }}>
                      {t('assess.lostAssets')}: {lost.map((x) => <ObjectLink key={x} type="asset" id={x} />)}
                    </Typography.Text>
                  )}
                  {added.length > 0 && (
                    <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                      {t('assess.newAssets')}: {added.map((x) => <ObjectLink key={x} type="asset" id={x} />)}
                    </Typography.Text>
                  )}
                </Space>
              </List.Item>
            );
          }}
        />
      </Card>
    </>
  );
}
