import { Alert, Button, Card, Checkbox, Input, Popconfirm, Space, Tag, Typography } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';
import type { DraftCitation } from './DraftModal';
import { ObjectLink } from './links';

/** 报告章节中的 AI 起草段落（评审 Z40）。起草人、确认人和时间由业务服务填写。 */
export interface AiDraft {
  id: string;
  text: string;
  original_text?: string;
  turn_id?: string;
  citations?: DraftCitation[];
  unsupported?: boolean;
  status?: 'PENDING' | 'CONFIRMED';
  created_by?: string;
  created_at?: string;
  confirmed_by?: string;
  confirmed_at?: string;
  edited?: boolean;
  /** 只在确认没有依据、未修改的段落时随请求发送 */
  ack_unsupported?: boolean;
}

export function newDraftId(): string {
  return `AID-${crypto.randomUUID()}`;
}

export function pendingDrafts(sections: { ai_drafts?: AiDraft[] }[]): number {
  return sections.reduce((n, s) => n + (s.ai_drafts ?? []).filter((d) => d.status !== 'CONFIRMED').length, 0);
}

function Citation({ c }: { c: DraftCitation }) {
  const label = `[${c.label}] ${c.title ?? c.object_id ?? c.asset_id ?? ''}`;
  if (c.object_id) return <ObjectLink type={c.type} id={c.object_id} label={label} />;
  if (c.asset_id) return <Link to={`/assets/${c.asset_id}${c.segment_id ? `#seg-${c.segment_id}` : ''}`}><bdi>{label}</bdi></Link>;
  return <bdi>{label}</bdi>;
}

export function AiDraftBlock({ draft, editable, dirty, onChange, onRemove }: {
  draft: AiDraft;
  editable: boolean;
  /** 有未保存的修改时：新段落还没有服务端记录，不能确认 */
  dirty: boolean;
  onChange: (d: AiDraft) => void;
  onRemove: () => void;
}) {
  const { t } = useTranslation('wb');
  const [ack, setAck] = useState(false);
  const confirmed = draft.status === 'CONFIRMED';
  const saved = !!draft.created_by;
  const unchanged = draft.original_text == null || draft.text === draft.original_text;
  const needAck = !!draft.unsupported && unchanged;
  return (
    <Card size="small" style={{ marginBlockStart: 8, borderInlineStart: `3px solid ${confirmed ? 'var(--basira-border, #d9d9d9)' : '#faad14'}` }}
      title={
        <Space size={4} wrap>
          <Tag color={confirmed ? 'default' : 'warning'}>{confirmed ? t('report.aiConfirmed') : t('report.aiPending')}</Tag>
          {draft.unsupported && <Tag color="error" bordered={false}>{t('report.aiUnsupported')}</Tag>}
          {draft.edited && <Tag bordered={false}>{t('report.aiEdited')}</Tag>}
          {confirmed && draft.confirmed_by && (
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>{t('report.aiConfirmedBy', { who: draft.confirmed_by })}</Typography.Text>
          )}
        </Space>
      }
      extra={editable ? (
        <Space size={4}>
          {!confirmed && (
            <Popconfirm
              title={t('report.aiConfirmTitle')}
              description={needAck ? (
                <Checkbox checked={ack} onChange={(e) => setAck(e.target.checked)}>{t('report.aiAckUnsupported')}</Checkbox>
              ) : t('report.aiConfirmDesc')}
              okButtonProps={{ disabled: needAck && !ack }}
              onConfirm={() => onChange({ ...draft, status: 'CONFIRMED', ...(needAck ? { ack_unsupported: true } : {}) })}
            >
              <Button size="small" type="primary" disabled={!saved || dirty} title={!saved || dirty ? t('report.saveFirst') : undefined}>
                {t('report.aiConfirm')}
              </Button>
            </Popconfirm>
          )}
          {confirmed && <Button size="small" onClick={() => onChange({ ...draft, status: 'PENDING' })}>{t('report.aiUnconfirm')}</Button>}
          <Popconfirm title={t('report.aiRemove')} onConfirm={onRemove}>
            <Button size="small" danger>{t('common:action.delete')}</Button>
          </Popconfirm>
        </Space>
      ) : undefined}
    >
      {editable ? (
        <Input.TextArea autoSize={{ minRows: 2 }} dir="auto" value={draft.text} onChange={(e) => onChange({ ...draft, text: e.target.value })} />
      ) : (
        <div dir="auto" style={{ whiteSpace: 'pre-wrap' }}>{draft.text}</div>
      )}
      {draft.unsupported && !confirmed && <Alert type="warning" showIcon message={t('copilot.unsupported')} style={{ marginBlockStart: 8 }} />}
      {(draft.citations ?? []).length > 0 && (
        <Space size={[12, 4]} wrap style={{ marginBlockStart: 8, fontSize: 12 }}>
          {(draft.citations ?? []).map((c) => <Citation key={c.label} c={c} />)}
        </Space>
      )}
    </Card>
  );
}
