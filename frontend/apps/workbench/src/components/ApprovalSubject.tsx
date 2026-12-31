import { type Row } from '@basira/api';
import { ClassificationTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Card, Descriptions, List, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';
import { ObjectLink } from './links';

/**
 * 审批对象（审批即知悉，决策 3、10）：审批人在审批抽屉里直接看到提交的内容，不用另外打开（打开时可能没有权限）。
 * 报告：正文（审批期间锁定）、分发范围、引用对象及提交后是否有变化；结论：陈述和结构化字段。读取由服务端记入审计。
 */
export function ApprovalSubject({ approvalId }: { approvalId: string }) {
  const { t } = useTranslation('wb');
  const q = useQuery({ queryKey: ['approval-subject', approvalId], queryFn: () => biz.get<Row>(`/approvals/${approvalId}/subject`) });
  const v = q.data;
  if (!v || v.kind === 'none') return null;
  if (v.kind === 'assessment') {
    return (
      <Card size="small" title={t('approvals.subject.title')}>
        {v.basis_shaken === true && <Alert type="error" showIcon style={{ marginBlockEnd: 8 }} message={t('assess.basisShaken')} />}
        <Typography.Title level={5} style={{ marginBlockStart: 0 }}>
          <span dir="auto">{String(v.title ?? '')}</span>
        </Typography.Title>
        <Typography.Paragraph dir="auto" style={{ whiteSpace: 'pre-wrap' }}>
          {String(v.statement ?? '')}
        </Typography.Paragraph>
        <Space wrap>
          {v.likelihood != null && <Tag>{t(`assess.likelihoodTerm.${String(v.likelihood)}`, { defaultValue: String(v.likelihood) })}</Tag>}
          {v.confidence != null && <Tag>{t(`assess.confidenceLevel.${String(v.confidence)}`, { defaultValue: String(v.confidence) })}</Tag>}
        </Space>
      </Card>
    );
  }
  if (v.kind === 'demote') {
    return (
      <Card size="small" title={t('approvals.subject.title')}>
        {v.missing === true && <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('approvals.subject.missing')} />}
        {v.missing !== true && v.still_trusted === false && <Alert type="info" showIcon style={{ marginBlockEnd: 8 }} message={t('demote.alreadyCandidate')} />}
        <Descriptions size="small" column={1} bordered>
          <Descriptions.Item label={t('demote.object')}>
            <ObjectLink type={String(v.type)} id={String(v.id)} label={String(v.label ?? v.id)} />
          </Descriptions.Item>
          <Descriptions.Item label={t('demote.reason')}>
            <span dir="auto" style={{ whiteSpace: 'pre-wrap' }}>{String(v.reason ?? '')}</span>
          </Descriptions.Item>
        </Descriptions>
        <Typography.Paragraph type="secondary" style={{ marginBlockStart: 8, marginBlockEnd: 0 }}>{t('demote.effect')}</Typography.Paragraph>
      </Card>
    );
  }
  const sections = (v.sections as Row[]) ?? [];
  const refs = (v.refs as Row[]) ?? [];
  const dist = v.distribution as Row | null | undefined;
  const recipients = ((dist?.recipients as Row[]) ?? []).map((r) =>
    r.kind === 'ORG' ? t('report.toOrg') : r.kind === 'ROLE' ? String(r.role_code) : String(r.account_id),
  );
  const changed = refs.filter((r) => r.changed === true || r.missing === true).length;
  // 签发前依据核查（评审 Z27）：失效的引用会让“同意”被拒绝
  const blocking = refs.filter((r) => r.blocking != null).length;
  return (
    <Card size="small" title={t('approvals.subject.title')}>
      <Descriptions size="small" column={1} style={{ marginBlockEnd: 8 }}>
        <Descriptions.Item label={t('common:field.title')}>
          <span dir="auto">{String(v.title ?? '')}</span> <ClassificationTag value={String(v.classification ?? '')} />
        </Descriptions.Item>
        <Descriptions.Item label={t('report.recipients')}>
          {dist ? (
            <Space wrap>
              {recipients.map((x) => (
                <Tag key={x}>{x}</Tag>
              ))}
              {dist.require_ack === true && <Tag color="blue">{t('report.requireAck')}</Tag>}
              <Typography.Text type="secondary">{t('approvals.subject.publishOnApprove')}</Typography.Text>
            </Space>
          ) : (
            <Typography.Text type="secondary">{t('approvals.subject.noDistribution')}</Typography.Text>
          )}
        </Descriptions.Item>
      </Descriptions>
      {sections.map((s, i) => (
        <div key={i} style={{ marginBlockEnd: 8 }}>
          <Typography.Text strong dir="auto">
            {String(s.title ?? '')}
          </Typography.Text>
          <Typography.Paragraph dir="auto" style={{ whiteSpace: 'pre-wrap', marginBlockEnd: 4 }}>
            {String(s.content ?? '')}
          </Typography.Paragraph>
          {((s.ai_drafts as Row[]) ?? []).map((d, j) => (
            <Typography.Paragraph key={j} dir="auto" style={{ whiteSpace: 'pre-wrap', marginBlockEnd: 4 }}>
              <Tag color="purple">{t('approvals.subject.aiDraft')}</Tag>
              {String(d.text ?? '')}
            </Typography.Paragraph>
          ))}
        </div>
      ))}
      {refs.length > 0 && (
        <>
          {blocking > 0 && <Alert type="error" showIcon style={{ marginBlockEnd: 8 }} message={t('approvals.subject.refsBlocking', { count: blocking })} />}
          {changed > 0 && <Alert type="warning" showIcon style={{ marginBlockEnd: 8 }} message={t('approvals.subject.refsChanged', { count: changed })} />}
          <List
            size="small"
            header={t('approvals.subject.refs')}
            dataSource={refs}
            renderItem={(r) => (
              <List.Item>
                <Space wrap>
                  <span>{t(`common:object.${String(r.type)}`, { defaultValue: String(r.type) })}</span>
                  <ObjectLink type={String(r.type)} id={String(r.id)} label={r.label as string | null} />
                  {r.blocking != null && r.missing !== true && (
                    <Tag color="red">{t('approvals.subject.blocking', { reason: t(`approvals.subject.reason.${String(r.blocking).split(':')[0]}`, { state: String(r.blocking).split(':')[1] ?? '' }) })}</Tag>
                  )}
                  {r.missing === true ? (
                    <Tag color="red">{t('approvals.subject.missing')}</Tag>
                  ) : r.changed === true ? (
                    <Tag color="orange">{t('approvals.subject.changed', { from: String(r.version), to: String(r.current_version) })}</Tag>
                  ) : null}
                </Space>
              </List.Item>
            )}
          />
        </>
      )}
    </Card>
  );
}
