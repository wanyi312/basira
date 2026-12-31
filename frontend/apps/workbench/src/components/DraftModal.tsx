import { ApiError, stream, type SseEvent } from '@basira/api';
import { errorText } from '@basira/ui';
import { Alert, Button, Input, Modal, Space, Spin, Typography } from 'antd';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { CopilotRef } from '../copilot';
import { AnswerText } from './CopilotPanel';

/**
 * 起草结果（评审 Z40）：正文保留 [S#] 引用标注；引用的资料随段落保存（素材段落也保留，可回到原文），
 * 图谱对象另外加入章节引用。段落作为“AI 起草·待确认”加入报告，确认后才能提交。
 */
export interface DraftResult {
  text: string;
  refs: { type: string; id: string }[];
  citations: DraftCitation[];
  turn_id?: string;
  unsupported: boolean;
}

export interface DraftCitation {
  label: string;
  type: string;
  object_id?: string;
  asset_id?: string;
  segment_id?: string;
  title?: string;
}

const REF_TYPES = new Set(['entity', 'relation', 'assessment']);

export function toDraftResult(answer: string, citations: CopilotRef[], turnId?: string, unsupported = false): DraftResult {
  const text = answer.trim();
  const used = new Set([...text.matchAll(/\[(S\d{1,3})\]/g)].map((m) => m[1]));
  const cites: DraftCitation[] = citations
    .filter((c) => used.has(c.id))
    .map((c) => ({
      label: c.id,
      type: c.type,
      ...(c.object_id ? { object_id: c.object_id } : {}),
      ...(c.asset_id ? { asset_id: c.asset_id } : {}),
      ...(c.segment_id ? { segment_id: c.segment_id } : {}),
      ...(c.title ? { title: c.title } : {}),
    }));
  const refs = citations
    .filter((c) => REF_TYPES.has(c.type) && c.object_id)
    .map((c) => ({ type: c.type, id: c.object_id! }))
    .filter((x, i, a) => a.findIndex((y) => y.type === x.type && y.id === x.id) === i);
  return { text, refs, citations: cites, ...(turnId ? { turn_id: turnId } : {}), unsupported: unsupported || cites.length === 0 };
}

/**
 * 报告章节起草（模型引擎第 5 章）：以该章节（或整份报告）引用的对象为资料，流式生成初稿；分析员确认后插入或替换正文。
 */
export function DraftModal({ reportId, sectionKey, sectionTitle, open, onClose, onApply }: {
  reportId: string;
  sectionKey: string;
  sectionTitle: string;
  open: boolean;
  onClose: () => void;
  onApply: (r: DraftResult) => void;
}) {
  const { t, i18n } = useTranslation('wb');
  const [instructions, setInstructions] = useState('');
  const [answer, setAnswer] = useState('');
  const [sources, setSources] = useState<CopilotRef[]>([]);
  const [citations, setCitations] = useState<CopilotRef[]>([]);
  const [turnId, setTurnId] = useState<string | undefined>();
  const [unsupported, setUnsupported] = useState(false);
  const [state, setState] = useState<'idle' | 'running' | 'done'>('idle');
  const [warning, setWarning] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const abort = useRef<AbortController | null>(null);

  useEffect(() => {
    if (!open) {
      abort.current?.abort();
      setAnswer('');
      setSources([]);
      setCitations([]);
      setState('idle');
      setWarning(null);
      setError(null);
    }
  }, [open]);

  const run = async () => {
    setAnswer('');
    setCitations([]);
    setUnsupported(false);
    setWarning(null);
    setError(null);
    setState('running');
    const ctl = new AbortController();
    abort.current = ctl;
    const lang = i18n.language.startsWith('ar') ? 'ar' : i18n.language.startsWith('en') ? 'en' : 'zh';
    try {
      await stream(
        `/api/biz/reports/${reportId}/draft`,
        { section_key: sectionKey, instructions: instructions.trim() || undefined, language: lang },
        (e: SseEvent) => {
          const d = e.data as Record<string, unknown>;
          if (e.event === 'sources') setSources((d.sources as CopilotRef[]) ?? []);
          else if (e.event === 'delta') setAnswer((a) => a + String(d.text ?? ''));
          else if (e.event === 'done') {
            setAnswer(String(d.answer ?? ''));
            setCitations((d.citations as CopilotRef[]) ?? []);
            setTurnId(d.turn_id ? String(d.turn_id) : undefined);
            setUnsupported(Boolean(d.unsupported));
            if (d.status === 'NO_SOURCES') setWarning(t('report.draftNoSources'));
            else if (d.unsupported) setWarning(t('copilot.unsupported'));
          } else if (e.event === 'error') setError(errorText(new ApiError(String(d.code), String(d.code), 503)));
        },
        ctl.signal,
      );
    } catch (err) {
      if ((err as Error).name !== 'AbortError') setError(errorText(err));
    } finally {
      setState('done');
      abort.current = null;
    }
  };

  const result = toDraftResult(answer, citations, turnId, unsupported);
  const canApply = state === 'done' && !error && result.text.length > 0;

  return (
    <Modal
      title={t('report.draftTitle', { section: sectionTitle })}
      open={open}
      onCancel={onClose}
      width={720}
      footer={
        <Space>
          <Button onClick={onClose}>{t('common:action.cancel')}</Button>
          <Button type="primary" disabled={!canApply} onClick={() => onApply(result)}>
            {t('report.draftAddPending')}
          </Button>
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">{t('report.draftHint')}</Typography.Paragraph>
      <Space.Compact style={{ width: '100%', marginBottom: 12 }}>
        <Input
          value={instructions}
          onChange={(e) => setInstructions(e.target.value)}
          maxLength={1000}
          placeholder={t('report.draftInstructions')}
          dir="auto"
        />
        <Button type="primary" loading={state === 'running'} onClick={() => void run()}>
          {state === 'idle' ? t('report.draftRun') : t('report.draftRerun')}
        </Button>
      </Space.Compact>
      {state === 'running' && !answer && <Spin />}
      {answer && <AnswerText answer={answer} sources={state === 'done' ? citations : sources} done={state === 'done'} />}
      {warning && <Alert type="warning" showIcon message={warning} style={{ marginTop: 8 }} />}
      {error && <Alert type="error" showIcon message={error} style={{ marginTop: 8 }} />}
    </Modal>
  );
}
