import { type Alert, type Row } from '@basira/api';
import { Can, usePerm } from '@basira/auth';
import { ActionButton, DateTime, JsonView, PageHeader, SeverityTag, StatusTag } from '@basira/ui';
import { useRealtimeEvent, useSubscription } from '@basira/realtime';
import { useQuery } from '@tanstack/react-query';
import { Alert as AntAlert, App, Button, Card, Col, Descriptions, Form, Row as AntRow, Select, Space, Table, Tag, Timeline, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router';
import { biz } from '../biz';
import { alertWindow, newSessionLink } from '../fusion';

/** 允许的处置动作（与业务服务的状态机一致）。 */
export const TRANSITIONS: Record<string, string[]> = {
  NEW: ['acknowledge', 'escalate', 'close'],
  ACKNOWLEDGED: ['investigate', 'escalate'],
  REOPENED: ['investigate'],
  INVESTIGATING: ['confirm', 'false_positive', 'escalate'],
  ESCALATED: ['investigate'],
  CONFIRMED: ['close'],
  FALSE_POSITIVE: ['close'],
  CLOSED: ['reopen'],
};
const CRITICAL_ONLY = new Set(['close', 'false_positive']);

/** 告警详情：命中规则、相关对象、命中记录、处置历史；每次状态操作都要填写原因（6.1）。 */
export default function AlertDetail() {
  const { id = '' } = useParams();
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const nav = useNavigate();
  const q = useQuery({ queryKey: ['alert', id], queryFn: () => biz.get<Alert>(`/alerts/${id}`) });
  const canHandle = usePerm('biz.alert:handle');
  const canCritical = usePerm('biz.alert:close-critical');
  const a = q.data;
  // 状态推送（评审 Z51）：别人处置了这条告警时即时刷新，避免按旧状态操作
  useSubscription('alerts');
  useRealtimeEvent('alert.status', (m) => {
    if ((m as Row).id === id) void q.refetch();
  });
  if (q.isError) return <AntAlert type="error" message={t('common:loadFailed')} />;

  const disabledReason = (action: string): string | null => {
    if (!a) return null;
    if (a.pending_approval) return t('alerts.lockedByApproval');
    if (a.severity === 'critical' && CRITICAL_ONLY.has(action) && !canCritical) return t('alerts.needReviewer');
    if (a.status === 'ESCALATED' && action === 'investigate' && !canCritical) return t('alerts.needReviewer');
    return null;
  };
  const subject = (a?.subject ?? {}) as Row;
  // 送融合研判（设计 11.3）：主体为素材、实体或航迹；命中证据中的素材一起带入（最多 20 篇）
  const fusionLink = (() => {
    if (!a) return null;
    const assets = new Set<string>();
    if (subject.type === 'asset' && subject.id) assets.add(String(subject.id));
    for (const h of a.hits ?? []) {
      const x = (h.evidence as Row).asset_id;
      if (typeof x === 'string' && assets.size < 20) assets.add(x);
    }
    const entity = subject.type === 'track' ? undefined : (subject.entity_id ?? (subject.object_type === 'entity' ? subject.object_id : undefined));
    const kind = subject.track_kind === 'VESSEL' ? 'VESSEL' : 'AIR';
    const track = subject.type === 'track' && subject.track_key
      ? [{ kind: kind as 'AIR' | 'VESSEL', key: String(subject.track_key), label: (subject.callsign as string | undefined) ?? null }]
      : [];
    if (!assets.size && !entity && !track.length) return null;
    return newSessionLink({
      asset: [...assets],
      entity: entity ? [String(entity)] : [],
      track,
      window: track.length ? alertWindow(a.first_hit_at, a.last_hit_at) : null,
      title: a.title,
    });
  })();

  return (
    <>
      <PageHeader
        title={<span dir="auto">{a?.title ?? id}</span>}
        extra={
          a && (
            <>
              <SeverityTag value={a.severity} />
              <StatusTag value={a.status} />
              {fusionLink && (
                <Can perm="biz.fusion-session:edit" write>
                  <Button onClick={() => nav(fusionLink)}>{t('fusionWb.openIn')}</Button>
                </Can>
              )}
            </>
          )
        }
      />
      {a && canHandle && (
        <Space wrap style={{ marginBlockEnd: 12 }}>
          {(TRANSITIONS[a.status] ?? []).map((act) => (
            <ActionButton
              key={act}
              label={t(`alerts.action.${act}`)}
              reason="required"
              disabledReason={disabledReason(act)}
              button={{ danger: act === 'false_positive' || act === 'close' }}
              fields={act === 'escalate' ? () => (
                <Form.Item name="escalate_to" label={t('alerts.escalateTo')} initialValue="REVIEWER" extra={t('alerts.escalateToHelp')}>
                  <Select options={['REVIEWER', 'ORG_ADMIN'].map((r) => ({ value: r, label: t(`alerts.escalateRole.${r}`) }))} />
                </Form.Item>
              ) : undefined}
              onSubmit={(v, key) => biz.post<Row>(`/alerts/${id}:${act}`, {
                reason: v.reason, expected_version: a.version, ...(act === 'escalate' ? { escalate_to: v.escalate_to } : {}),
              }, key)}
              onDone={(r) => {
                if ((r as Row)?.approval_id) void message.info(t('alerts.submittedForApproval'));
                void q.refetch();
              }}
            />
          ))}
        </Space>
      )}
      <AntRow gutter={16}>
        <Col xs={24} lg={12}>
          <Card size="small" title={t('alerts.info')}>
            <Descriptions size="small" column={1} bordered>
              <Descriptions.Item label={t('alerts.rule')}>
                <Link to={`/alert-rules?id=${a?.rule_id ?? ''}`}><bdi>{a?.rule_id}</bdi></Link>
              </Descriptions.Item>
              <Descriptions.Item label={t('alerts.subject')}>
                {/* 主体字段：素材 {type:'asset', id, title}；航迹 {type:'track', track_key, callsign}（评审 R6-D22） */}
                {subject.type === 'asset' && subject.id ? (
                  <Link to={`/assets/${String(subject.id)}`}><bdi>{String(subject.title ?? subject.id)}</bdi></Link>
                ) : subject.type === 'track' ? (
                  <bdi>{[subject.callsign, subject.track_key].filter((v) => v != null && v !== '').map(String).join(' · ')}</bdi>
                ) : subject.object_type === 'entity' || subject.entity_id ? (
                  <Link to={`/entities/${String(subject.entity_id ?? subject.object_id)}`}><bdi>{String(subject.label ?? subject.entity_id ?? subject.object_id)}</bdi></Link>
                ) : (
                  <bdi>{String(subject.label ?? subject.title ?? subject.key ?? subject.object_id ?? subject.id ?? '')}</bdi>
                )}
              </Descriptions.Item>
              <Descriptions.Item label={t('alerts.hits')}>{a?.hit_count}</Descriptions.Item>
              <Descriptions.Item label={t('alerts.firstHit')}><DateTime value={a?.first_hit_at} /></Descriptions.Item>
              <Descriptions.Item label={t('alerts.lastHit')}><DateTime value={a?.last_hit_at} /></Descriptions.Item>
              <Descriptions.Item label={t('alerts.due')}>
                <DateTime value={a?.sla_due_at} />
                {a?.sla_stage && <span style={{ marginInlineStart: 8, color: 'var(--basira-text-muted)' }}>{t(`alerts.slaStage.${a.sla_stage}`)}</span>}
              </Descriptions.Item>
              {a?.escalated_to && a.status === 'ESCALATED' && (
                <Descriptions.Item label={t('alerts.escalateTo')}>
                  {a.escalated_to.startsWith('ACC-') ? <bdi>{a.escalated_to}</bdi> : t(`alerts.escalateRole.${a.escalated_to}`, { defaultValue: a.escalated_to })}
                </Descriptions.Item>
              )}
            </Descriptions>
          </Card>
          <Card size="small" title={t('alerts.history')} style={{ marginBlockStart: 12 }}>
            <Timeline
              items={(a?.history ?? []).map((h) => ({
                children: (
                  <div>
                    <DateTime value={h.at as string} /> · <bdi>{String(h.actor_id ?? '')}</bdi> · {t(`common:status.${String(h.from ?? '')}`, { defaultValue: String(h.from ?? '') })} →{' '}
                    {t(`common:status.${String(h.to ?? '')}`, { defaultValue: String(h.to ?? '') })}
                    <div dir="auto" style={{ color: 'var(--basira-text-muted)' }}>{String(h.reason ?? '')}</div>
                  </div>
                ),
              }))}
            />
          </Card>
        </Col>
        <Col xs={24} lg={12}>
          <Card size="small" title={t('alerts.hitRecords')}>
            <Table
              size="small"
              rowKey={(r) => r.hit_at}
              dataSource={a?.hits ?? []}
              expandable={{ expandedRowRender: (r) => <JsonView value={r.evidence} /> }}
              columns={[
                { title: t('alerts.hitAt'), render: (_, r) => <DateTime value={r.hit_at} seconds /> },
                {
                  title: t('alerts.evidenceObject'),
                  render: (_, r) => {
                    const ev = r.evidence as Row;
                    const asset = ev.asset_id as string | undefined;
                    const obj = asset ? <Link to={`/assets/${asset}`}><bdi>{asset}</bdi></Link> : <bdi>{String(ev.track_key ?? ev.object_id ?? '')}</bdi>;
                    // 身份不符（doc/身份不符航迹规则设计.md）：命中项、变化前的呼号、注册国与运营国
                    const id = ev.identity as { reasons?: string[]; prev_callsign?: string; reg_country?: string; operator_country?: string } | undefined;
                    if (!id) return obj;
                    return (
                      <>
                        {obj}
                        <div style={{ marginBlockStart: 4 }}>
                          {(id.reasons ?? []).map((x) => <Tag key={x} color="volcano">{t(`rules.field.${x}`, { defaultValue: x })}</Tag>)}
                        </div>
                        {id.prev_callsign && <div><Typography.Text type="secondary">{t('alerts.identity.prevCallsign')}</Typography.Text> <bdi>{id.prev_callsign}</bdi></div>}
                        {(id.reg_country || id.operator_country) && (
                          <div>
                            <Typography.Text type="secondary">{t('alerts.identity.countries')}</Typography.Text>{' '}
                            <bdi>{id.reg_country ?? '—'} / {id.operator_country ?? '—'}</bdi>
                          </div>
                        )}
                      </>
                    );
                  },
                },
              ]}
            />
          </Card>
        </Col>
      </AntRow>
    </>
  );
}
