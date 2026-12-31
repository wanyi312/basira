import { api, type Row } from '@basira/api';
import { Can } from '@basira/auth';
import { ActionButton } from '@basira/ui';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Alert, Form, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { AUDIO_LANGUAGES, languageName } from '../analysis/model';

/** 已知的失败、等待原因（其余显示通用说明和原始编码）。 */
const KNOWN_ERRORS = ['LANGUAGE_REQUIRED', 'LANGUAGE_UNSUPPORTED', 'CONTENT_REJECTED', 'NO_PROVIDER', 'INVALID_OUTPUT', 'NO_TEXT', 'OCR_FAILED', 'DATA_REJECTED', 'ASSET_GONE', 'TIMEOUT'];
const KNOWN_WAITING = ['NO_PROVIDER', 'QUOTA'];

/**
 * 素材的处理状态（评审 Z09、Z46）：最近一次作业失败、部分完成或在等待时说明原因；
 * 失败或部分完成时可以“从失败步骤继续”（已完成的步骤不重做）。
 */
export function JobStatusBar({ assetId, onChanged, showFailed = true }: { assetId: string; onChanged?: () => void; showFailed?: boolean }) {
  const { t, i18n } = useTranslation('wb');
  const qc = useQueryClient();
  const key = ['asset-jobs', assetId];
  const jobs = useQuery({
    queryKey: key,
    queryFn: () => api.get<Row[]>('/api/model/jobs', { asset_id: assetId }),
    refetchInterval: (q) => (latest(q.state.data)?.status === 'RUNNING' || latest(q.state.data)?.status === 'QUEUED' ? 15000 : false),
  });
  const j = latest(jobs.data);
  if (!j) return null;
  const status = String(j.status);
  const code = j.error_code ? String(j.error_code) : null;
  const waiting = j.waiting_reason ? String(j.waiting_reason) : null;
  const step = j.failed_step ? String(j.failed_step) : '';
  const resume = (
    <Can perm="me.job:submit" write>
      <ActionButton
        label={t('jobStatus.resume')}
        button={{ size: 'small' }}
        description={t('jobStatus.resumeDesc')}
        reason="none"
        onSubmit={() => api.post(`/api/model/jobs/${String(j.id)}/resume`, {})}
        onDone={() => {
          void qc.invalidateQueries({ queryKey: key });
          onChanged?.();
        }}
      />
    </Can>
  );
  // 转写因语种失败（评审 Z44）：指定语种后重新转写
  const languageFailure = code === 'LANGUAGE_REQUIRED' || code === 'LANGUAGE_UNSUPPORTED';
  const chooseLanguage = (
    <Can perm="me.job:submit" write>
      <ActionButton
        label={t('jobStatus.chooseLanguage')}
        button={{ size: 'small', type: 'primary' }}
        description={t('jobStatus.chooseLanguageDesc')}
        reason="none"
        fields={() => (
          <Form.Item name="language" label={t('analysis.sourceLanguage')} rules={[{ required: true, message: t('analysis.audioLanguageRequired') }]}>
            <Select options={AUDIO_LANGUAGES.map((l) => ({ value: l, label: languageName(l, i18n.language) }))} />
          </Form.Item>
        )}
        onSubmit={(v) => api.post(`/api/model/jobs/${String(j.id)}/resume`, { language: v.language })}
        onDone={() => {
          void qc.invalidateQueries({ queryKey: key });
          onChanged?.();
        }}
      />
    </Can>
  );
  const conflict = j.language_conflict as { declared?: string; detected?: string } | undefined;
  const conflictNote = conflict?.declared && conflict.detected ? (
    <Alert
      style={{ marginBlock: 12 }}
      type="warning"
      showIcon
      message={t('jobStatus.languageConflict', {
        declared: languageName(conflict.declared, i18n.language),
        detected: languageName(conflict.detected, i18n.language),
      })}
    />
  ) : null;
  const reason = (c: string) => (KNOWN_ERRORS.includes(c) ? t(`jobStatus.error.${c}`) : t('jobStatus.error.other', { code: c }));

  if ((status === 'QUEUED' || status === 'RUNNING') && waiting) {
    return (
      <Alert
        style={{ marginBlock: 12 }}
        type="info"
        showIcon
        message={t('jobStatus.waiting')}
        description={KNOWN_WAITING.includes(waiting) ? t(`jobStatus.wait.${waiting}`) : waiting}
      />
    );
  }
  if (status === 'FAILED' && !showFailed) {
    // 失败原因已由页面显示：这里只给出“从失败步骤继续”（因语种失败时为“指定语种重新转写”）
    return <div style={{ marginBlock: 8 }}>{languageFailure ? chooseLanguage : resume}</div>;
  }
  if (status !== 'FAILED' && !(status === 'PARTIAL' && code)) return conflictNote;
  return (
    <>
      <Alert
        style={{ marginBlock: 12 }}
        type={status === 'FAILED' ? 'error' : 'warning'}
        showIcon
        message={status === 'FAILED' ? t('jobStatus.failed', { step }) : t('jobStatus.partial', { step })}
        description={code ? reason(code) : undefined}
        action={languageFailure ? chooseLanguage : resume}
      />
      {conflictNote}
    </>
  );
}

function latest(rows: Row[] | undefined): Row | undefined {
  if (!rows?.length) return undefined;
  return [...rows].sort((a, b) => String(b.created_at ?? '').localeCompare(String(a.created_at ?? '')))[0];
}
