import { api, CLASSIFICATIONS, type Row } from '@basira/api';
import { formatBytes } from '@basira/i18n';
import { ClassificationTag, DateTime, errorText, PageHeader, StatusTag, useFormat } from '@basira/ui';
import { useQueries } from '@tanstack/react-query';
import { Alert, Button, Card, DatePicker, Form, Input, Progress, Select, Table, Upload as AntUpload } from 'antd';
import type { UploadFile } from 'antd/es/upload/interface';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';
import { AUDIO_LANGUAGES, isAudioFile, languageName, SOURCE_LANGUAGES } from '../analysis/model';

interface Started {
  upload_id: string;
  asset_id: string;
  upload_url: string;
  expires_at: string;
}

interface Local {
  id: string;
  name: string;
  size: number;
  classification: string;
  progress: number;
  phase: 'uploading' | 'completing' | 'submitted' | 'failed';
  error?: string;
  assetId?: string;
}

/** 浏览器直接上传到对象存储（预签名地址），显示进度。 */
export function putWithProgress(url: string, file: File, onProgress: (p: number) => void): Promise<void> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('PUT', url);
    xhr.upload.onprogress = (e) => e.lengthComputable && onProgress(e.loaded / e.total);
    xhr.onload = () => (xhr.status >= 200 && xhr.status < 300 ? resolve() : reject(new Error(`HTTP ${xhr.status}`)));
    xhr.onerror = () => reject(new Error('network'));
    xhr.send(file);
  });
}

/**
 * 上传（5.2）：选择密级（必选）、说明和源语种（可不选） → 信源服务返回预签名地址 → 直接上传 → 确认完成，进入校验和处理。
 * 本组织允许的最高密级由信源服务校验。分片上传、断点续传尚未实现。
 */
export default function Upload() {
  const { t } = useTranslation('wb');
  const { lang } = useFormat();
  const [form] = Form.useForm();
  const [files, setFiles] = useState<UploadFile[]>([]);
  const [items, setItems] = useState<Local[]>([]);
  const patch = (id: string, p: Partial<Local>) => setItems((xs) => xs.map((x) => (x.id === id ? { ...x, ...p } : x)));

  const statuses = useQueries({
    queries: items
      .filter((i) => i.phase === 'submitted')
      .map((i) => ({
        queryKey: ['upload', i.id],
        queryFn: () => api.get<Row>(`/api/source/uploads/${i.id}`),
        refetchInterval: (q: { state: { data?: Row } }) =>
          ['ACCEPTED', 'REJECTED', 'EXPIRED'].includes(String(q.state.data?.status)) ? false : 5_000,
      })),
  });
  const statusOf = (id: string) => statuses.find((s) => s.data?.id === id)?.data;

  // 音频必须指定转写引擎支持的语种（评审 Z44）：引擎不识别语种
  const hasAudio = files.some((f) => isAudioFile(f.name));
  const submit = async (v: { classification: string; description?: string; language?: string; captured_at?: unknown }) => {
    for (const uf of files) {
      const file = uf.originFileObj as File;
      const tmpId = `local-${uf.uid}`;
      let cur = tmpId;
      setItems((xs) => [{ id: tmpId, name: file.name, size: file.size, classification: v.classification, progress: 0, phase: 'uploading' }, ...xs]);
      try {
        const s = await api.post<Started>('/api/source/uploads', {
          file_name: file.name,
          size_bytes: file.size,
          classification: v.classification,
          description: v.description,
          language: v.language || undefined,
          // 原始采集时间（评审 Z37）：不填时服务端记为上传时刻，并标“采集时间不详”
          captured_at: (v.captured_at as { toISOString(): string } | undefined)?.toISOString(),
        });
        patch(tmpId, { id: s.upload_id, assetId: s.asset_id });
        cur = s.upload_id;
        await putWithProgress(s.upload_url, file, (p) => patch(s.upload_id, { progress: p }));
        patch(s.upload_id, { phase: 'completing', progress: 1 });
        await api.post(`/api/source/uploads/${s.upload_id}/complete`);
        patch(s.upload_id, { phase: 'submitted' });
      } catch (e) {
        patch(cur, { phase: 'failed', error: errorText(e) });
      }
    }
    setFiles([]);
  };

  return (
    <>
      <PageHeader title={t('upload.title')} />
      <Card size="small">
        <Form form={form} layout="vertical" onFinish={submit} style={{ maxWidth: 560 }}>
          <Form.Item label={t('upload.files')} required>
            <AntUpload.Dragger multiple fileList={files} beforeUpload={() => false} onChange={(i) => setFiles(i.fileList)}>
              <p>{t('upload.drop')}</p>
            </AntUpload.Dragger>
          </Form.Item>
          <Form.Item name="classification" label={t('common:field.classification')} rules={[{ required: true, message: t('common:form.required') }]}>
            <Select options={CLASSIFICATIONS.map((c) => ({ value: c, label: <ClassificationTag value={c} /> }))} />
          </Form.Item>
          <Form.Item name="language" label={t('analysis.sourceLanguage')} tooltip={t(hasAudio ? 'analysis.audioLanguageHelp' : 'analysis.sourceLanguageHelp')}
            rules={hasAudio ? [{ required: true, message: t('analysis.audioLanguageRequired') }] : undefined}>
            <Select allowClear placeholder={hasAudio ? undefined : t('analysis.autoDetect')}
              options={(hasAudio ? AUDIO_LANGUAGES : SOURCE_LANGUAGES).map((l) => ({ value: l, label: languageName(l, lang) }))} />
          </Form.Item>
          <Form.Item name="captured_at" label={t('upload.capturedAt')} tooltip={t('upload.capturedAtHint')}>
            <DatePicker showTime style={{ width: 240 }} placeholder={t('upload.capturedAtUnknown')}
              disabledDate={(d) => d.valueOf() > Date.now()} />
          </Form.Item>
          <Form.Item name="description" label={t('upload.description')} rules={[{ required: true, message: t('common:form.required') }]}>
            <Input.TextArea rows={2} maxLength={2000} dir="auto" />
          </Form.Item>
          <Button type="primary" htmlType="submit" disabled={files.length === 0}>
            {t('upload.start')}
          </Button>
        </Form>
      </Card>
      {items.length > 0 && (
        <Table<Local>
          style={{ marginBlockStart: 16 }}
          rowKey="id"
          pagination={false}
          dataSource={items}
          columns={[
            { title: t('upload.file'), render: (_, r) => <bdi>{r.name}</bdi> },
            { title: t('upload.size'), width: 100, render: (_, r) => formatBytes(r.size) },
            { title: t('common:field.classification'), width: 120, render: (_, r) => <ClassificationTag value={r.classification} /> },
            {
              title: t('common:field.status'),
              render: (_, r) => {
                if (r.phase === 'uploading') return <Progress percent={Math.round(r.progress * 100)} size="small" />;
                if (r.phase === 'failed') return <Alert type="error" message={r.error} showIcon />;
                const s = statusOf(r.id);
                return (
                  <>
                    <StatusTag value={String(s?.status ?? 'VALIDATING')} />
                    {s?.reject_reason ? <span>{String(s.reject_reason)}</span> : null}
                    {s?.status === 'ACCEPTED' && s?.duplicate_of ? (
                      // 内容与已有素材相同：不再重复处理，原素材取两者中较高的密级（评审 Z04）
                      <span>{t('upload.duplicate')} <Link to={`/assets/${String(s.duplicate_of)}`}>{t('upload.viewOriginal')}</Link></span>
                    ) : s?.status === 'ACCEPTED' && r.assetId && <Link to={`/assets/${r.assetId}`}>{t('upload.view')}</Link>}
                  </>
                );
              },
            },
            { title: t('upload.finished'), width: 170, render: (_, r) => <DateTime value={statusOf(r.id)?.finished_at as string} /> },
          ]}
        />
      )}
    </>
  );
}
