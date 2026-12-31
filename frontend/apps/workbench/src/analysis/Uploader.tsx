import { api, CLASSIFICATIONS } from '@basira/api';
import { formatBytes } from '@basira/i18n';
import { ClassificationTag, errorText, useFormat } from '@basira/ui';
import { Alert, Button, Form, Input, List, Progress, Select, Space, Tag, Upload as AntUpload } from 'antd';
import type { UploadFile } from 'antd/es/upload/interface';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';
import { putWithProgress } from '../pages/Upload';
import { type AnalysisKind, AUDIO_LANGUAGES, languageName, reasonKey, SOURCE_LANGUAGES } from './model';

interface Started {
  upload_id: string;
  asset_id: string;
  upload_url: string;
}

interface Item {
  key: string;
  name: string;
  size: number;
  progress: number;
  phase: 'uploading' | 'validating' | 'accepted' | 'duplicate' | 'rejected' | 'pending' | 'failed';
  error?: string;
  reason?: string;
  assetId?: string;
}

const ACCEPT: Record<AnalysisKind, string> = {
  document: '.pdf,.docx,.txt,.jpg,.jpeg,.png,.tif,.tiff',
  audio: '.wav,.mp3,.m4a,.flac,.ogg,.oga,.opus,.amr',
};

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

/**
 * 上传完成后等待信源服务的校验结果（最多约 1 分钟）：未通过校验、内容重复的文件不会出现在列表中，必须在这里告诉用户。
 */
async function awaitCheck(uploadId: string, assetId: string): Promise<Pick<Item, 'phase' | 'reason'>> {
  for (let i = 0; i < 30; i++) {
    await sleep(i === 0 ? 1000 : 2000);
    const u = await api.get<{ status: string; reject_reason?: string | null }>(`/api/source/uploads/${uploadId}`).catch(() => null);
    if (u?.status === 'REJECTED' || u?.status === 'EXPIRED') return { phase: 'rejected', reason: u.reject_reason ?? u.status };
    if (u?.status === 'ACCEPTED') {
      const a = await biz.get<{ status: string }>(`/assets/${assetId}`).catch(() => null);
      return { phase: a?.status === 'DUPLICATE' ? 'duplicate' : 'accepted' };
    }
  }
  return { phase: 'pending' };
}

/**
 * 文档情报中心、音频分析台的上传：拖入多个文件，选择密级、说明和源语种（可不选，由模型识别）。
 * 浏览器直接上传到对象存储；信源服务校验文件（类型、病毒、去重）后进入处理流水线。
 */
export function Uploader({ kind, onUploaded }: { kind: AnalysisKind; onUploaded?: (assetId: string) => void }) {
  const { t } = useTranslation('wb');
  const { lang } = useFormat();
  const [form] = Form.useForm();
  const [files, setFiles] = useState<UploadFile[]>([]);
  const [items, setItems] = useState<Item[]>([]);
  const [busy, setBusy] = useState(false);
  const patch = (key: string, p: Partial<Item>) => setItems((xs) => xs.map((x) => (x.key === key ? { ...x, ...p } : x)));

  const submit = async (v: { classification: string; description: string; language?: string }) => {
    setBusy(true);
    for (const uf of files) {
      const file = uf.originFileObj as File;
      const key = `${uf.uid}-${Date.now()}`;
      setItems((xs) => [{ key, name: file.name, size: file.size, progress: 0, phase: 'uploading' }, ...xs]);
      try {
        const s = await api.post<Started>('/api/source/uploads', {
          file_name: file.name,
          size_bytes: file.size,
          classification: v.classification,
          description: v.description,
          language: v.language || undefined,
        });
        patch(key, { assetId: s.asset_id });
        await putWithProgress(s.upload_url, file, (p) => patch(key, { progress: p }));
        await api.post(`/api/source/uploads/${s.upload_id}/complete`);
        patch(key, { phase: 'validating', progress: 1 });
        // 不阻塞下一个文件的上传
        void awaitCheck(s.upload_id, s.asset_id).then((r) => {
          patch(key, r);
          onUploaded?.(s.asset_id);
        });
      } catch (e) {
        patch(key, { phase: 'failed', error: errorText(e) });
      }
    }
    setFiles([]);
    setBusy(false);
  };

  return (
    <>
      <Form form={form} layout="vertical" onFinish={submit}>
        <Form.Item label={t('upload.files')} required>
          <AntUpload.Dragger multiple accept={ACCEPT[kind]} fileList={files} beforeUpload={() => false} onChange={(i) => setFiles(i.fileList)}>
            <p>{t(`analysis.${kind}.drop`)}</p>
          </AntUpload.Dragger>
        </Form.Item>
        <Space wrap align="start">
          <Form.Item name="classification" label={t('common:field.classification')} rules={[{ required: true, message: t('common:form.required') }]}>
            <Select style={{ width: 160 }} options={CLASSIFICATIONS.map((c) => ({ value: c, label: <ClassificationTag value={c} /> }))} />
          </Form.Item>
          <Form.Item name="language" label={t('analysis.sourceLanguage')} tooltip={t(kind === 'audio' ? 'analysis.audioLanguageHelp' : 'analysis.sourceLanguageHelp')}
            rules={kind === 'audio' ? [{ required: true, message: t('analysis.audioLanguageRequired') }] : undefined}>
            <Select allowClear style={{ width: 180 }} placeholder={kind === 'audio' ? undefined : t('analysis.autoDetect')}
              options={(kind === 'audio' ? AUDIO_LANGUAGES : SOURCE_LANGUAGES).map((l) => ({ value: l, label: languageName(l, lang) }))} />
          </Form.Item>
        </Space>
        <Form.Item name="description" label={t('upload.description')} rules={[{ required: true, message: t('common:form.required') }]}>
          <Input.TextArea rows={2} maxLength={2000} dir="auto" />
        </Form.Item>
        <Button type="primary" htmlType="submit" disabled={files.length === 0} loading={busy}>
          {t('upload.start')}
        </Button>
      </Form>
      {items.length > 0 && (
        <List
          size="small"
          style={{ marginBlockStart: 16 }}
          dataSource={items}
          renderItem={(i) => (
            <List.Item>
              <Space direction="vertical" style={{ width: '100%' }} size={2}>
                <Space>
                  <bdi>{i.name}</bdi>
                  <span style={{ color: 'var(--basira-text-muted)' }}>{formatBytes(i.size)}</span>
                  {i.phase === 'validating' && <Tag color="processing">{t('analysis.validating')}</Tag>}
                  {i.phase === 'accepted' && <Tag color="green">{t('analysis.accepted')}</Tag>}
                  {i.phase === 'pending' && <Tag>{t('analysis.validatePending')}</Tag>}
                </Space>
                {i.phase === 'duplicate' && <Alert type="warning" showIcon message={t('analysis.duplicate')} />}
                {i.phase === 'rejected' && (
                  <Alert type="error" showIcon
                    message={t('analysis.rejected', { reason: t(reasonKey(i.reason ?? '').key, { code: i.reason ?? '' }) })} />
                )}
                {i.phase === 'uploading' && <Progress percent={Math.round(i.progress * 100)} size="small" />}
                {i.phase === 'failed' && <Alert type="error" showIcon message={i.error} />}
              </Space>
            </List.Item>
          )}
        />
      )}
    </>
  );
}
