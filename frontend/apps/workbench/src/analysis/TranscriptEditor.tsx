import { ActionButton } from '@basira/ui';
import { Alert, Button, Input, Select, Space, Typography } from 'antd';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';
import { type Segment, timecode } from './model';

interface Draft {
  text: string;
  speaker: string | null;
}

/**
 * 修改音频转写：逐段改文字；说话人只能从本录音已有的说话人中选（确认过身份的显示实体名称）。
 * 保存后数据服务记为新的修订版本，模型引擎随即按修订重新翻译、抽取实体和关系（不重新转写）。
 */
export function TranscriptEditor({ assetId, segments, names, version, onCancel, onSaved }: {
  assetId: string;
  segments: Segment[];
  /** 说话人标签 → 确认过的名称 */
  names: Map<string, string>;
  /** 当前修订版本（没有修订为 0），用于并发检查 */
  version: number;
  onCancel: () => void;
  onSaved: () => void;
}) {
  const { t } = useTranslation('wb');
  const [drafts, setDrafts] = useState<Map<number, Draft>>(() => new Map());
  const labels = useMemo(() => [...new Set(segments.map((s) => s.speaker_label).filter((l): l is string => !!l))].sort(), [segments]);
  const options = labels.map((l) => ({ value: l, label: names.has(l) ? `${names.get(l)}（${l}）` : l }));

  const current = (s: Segment): Draft => drafts.get(s.seq) ?? { text: s.text, speaker: s.speaker_label ?? null };
  const set = (s: Segment, patch: Partial<Draft>) => setDrafts((m) => new Map(m).set(s.seq, { ...current(s), ...patch }));

  const edits = segments.flatMap((s) => {
    const d = drafts.get(s.seq);
    if (!d) return [];
    const e: { seq: number; text?: string; speaker_label?: string } = { seq: s.seq };
    if (d.text.trim() !== s.text) e.text = d.text.trim();
    if (d.speaker && d.speaker !== (s.speaker_label ?? null)) e.speaker_label = d.speaker;
    return e.text !== undefined || e.speaker_label !== undefined ? [e] : [];
  });
  const blank = segments.some((s) => drafts.has(s.seq) && !drafts.get(s.seq)!.text.trim());

  return (
    <div className="basira-transcript-edit">
      <Alert type="info" showIcon message={t('analysis.transcript.editHint')} style={{ marginBlockEnd: 12 }} />
      {segments.map((s) => {
        const d = current(s);
        const changed = edits.some((e) => e.seq === s.seq);
        return (
          <div key={s.id} className={`basira-seg basira-seg-edit${changed ? ' is-changed' : ''}`}>
            <Space size={8} style={{ marginBlockEnd: 4 }} wrap>
              <Typography.Text type="secondary" dir="ltr">{timecode(s.start_ms)}–{timecode(s.end_ms)}</Typography.Text>
              {labels.length > 0 && (
                <Select size="small" style={{ minWidth: 160 }} value={d.speaker ?? undefined} options={options}
                  aria-label={t('analysis.transcript.speaker', { seq: s.seq + 1 })}
                  onChange={(v) => set(s, { speaker: v })} />
              )}
              {changed && <Typography.Text type="warning">{t('analysis.transcript.changed')}</Typography.Text>}
            </Space>
            <Input.TextArea autoSize={{ minRows: 1, maxRows: 8 }} value={d.text} dir="auto" lang={s.language ?? undefined}
              maxLength={4000} status={!d.text.trim() ? 'error' : undefined}
              aria-label={t('analysis.transcript.text', { seq: s.seq + 1 })}
              onChange={(e) => set(s, { text: e.target.value })} />
          </div>
        );
      })}
      <div className="basira-transcript-bar">
        <Typography.Text type="secondary">{t('analysis.transcript.count', { count: edits.length })}</Typography.Text>
        <Space>
          <Button onClick={onCancel}>{t('common:action.cancel')}</Button>
          <ActionButton
            label={t('analysis.transcript.save')}
            button={{ type: 'primary' }}
            description={t('analysis.transcript.saveDesc', { count: edits.length })}
            reason="required"
            disabledReason={blank ? t('analysis.transcript.blank') : edits.length === 0 ? t('analysis.transcript.nothing') : null}
            onSubmit={(v, key) => biz.post(`/assets/${assetId}/transcript`, { edits, expected_version: version, reason: v.reason }, key)}
            onDone={onSaved}
          />
        </Space>
      </div>
    </div>
  );
}
