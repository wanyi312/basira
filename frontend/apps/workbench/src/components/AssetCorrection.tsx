import { CLASSIFICATIONS, type Row } from '@basira/api';
import { Can } from '@basira/auth';
import { ActionButton, ClassificationTag, DateTime } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { App, Card, Empty, Form, Select, Table, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';
import { biz } from '../biz';
import { languageName, SOURCE_LANGUAGES } from '../analysis/model';
import { useUiLang } from '../translation';

/**
 * 纠正素材的密级、语种（评审 Z04、Z17）：升密、改语种立即生效；降密提交审批。
 * 升密后如果发现之前已交给密级更低的模型提供方处理，平台安全管理员会收到通知。
 */
export function CorrectAssetButton({ assetId, classification, language, onDone }: {
  assetId: string; classification?: string; language?: string | null; onDone: () => void;
}) {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const lang = useUiLang();
  const levels = CLASSIFICATIONS as readonly string[];
  return (
    <Can perm="biz.asset:correct" write>
      <ActionButton
        label={t('asset.correct.button')}
        button={{ size: 'small' }}
        description={t('asset.correct.desc')}
        reason="required"
        initialValues={{ classification, language: language ?? undefined }}
        fields={(form) => (
          <>
            <Form.Item name="classification" label={t('common:field.classification')}>
              <Select options={CLASSIFICATIONS.map((c) => ({ value: c, label: <ClassificationTag value={c} /> }))} />
            </Form.Item>
            <Form.Item noStyle shouldUpdate>
              {() => {
                const v = form.getFieldValue('classification') as string | undefined;
                return v && classification && levels.indexOf(v) < levels.indexOf(classification) ? (
                  <Typography.Paragraph type="warning">{t('asset.correct.lowerHint')}</Typography.Paragraph>
                ) : null;
              }}
            </Form.Item>
            <Form.Item name="language" label={t('analysis.sourceLanguage')}>
              <Select allowClear options={SOURCE_LANGUAGES.map((l) => ({ value: l, label: languageName(l, lang) }))} />
            </Form.Item>
          </>
        )}
        onSubmit={(v, key) => {
          const body: Record<string, unknown> = { reason: v.reason };
          if (v.classification && v.classification !== classification) body.classification = v.classification;
          if (v.language && v.language !== language) body.language = v.language;
          return biz.post<Row>(`/assets/${assetId}:correct`, body, key);
        }}
        onDone={(r) => {
          void message.success((r as Row).status === 'PENDING_APPROVAL' ? t('common:submittedForApproval') : t('common:done'));
          onDone();
        }}
      />
    </Can>
  );
}

/** 获取记录（同一内容被谁、以什么密级上传过）与纠正记录。 */
export function AcquisitionPanel({ assetId }: { assetId: string }) {
  const { t } = useTranslation('wb');
  const q = useQuery({ queryKey: ['asset', assetId, 'acquisitions'], queryFn: () => biz.get<{ acquisitions: Row[]; corrections: Row[] }>(`/assets/${assetId}/acquisitions`) });
  const acq = q.data?.acquisitions ?? [];
  const cor = q.data?.corrections ?? [];
  return (
    <>
      <Card size="small" title={t('asset.acq.title')}>
        <Table<Row>
          size="small"
          rowKey={(r) => String(r.id)}
          loading={q.isLoading}
          pagination={false}
          dataSource={acq}
          locale={{ emptyText: <Empty description={t('asset.acq.none')} /> }}
          columns={[
            { title: t('asset.acq.at'), render: (_, r) => <DateTime value={r.created_at as string} /> },
            { title: t('asset.acq.kind'), render: (_, r) => <Tag color={r.kind === 'DUPLICATE' ? 'gold' : undefined}>{t(`asset.acq.kinds.${String(r.kind)}`)}</Tag> },
            { title: t('asset.acq.by'), render: (_, r) => <bdi>{String(r.uploader_id ?? r.source_id ?? '—')}</bdi> },
            { title: t('common:field.classification'), render: (_, r) => <ClassificationTag value={r.classification as string} /> },
            { title: t('asset.acq.file'), render: (_, r) => <span dir="auto">{String(r.file_name ?? '')}</span> },
            { title: t('asset.acq.note'), render: (_, r) => <span dir="auto">{String(r.description ?? '')}</span> },
            {
              title: '',
              render: (_, r) => (r.upload_asset_id !== assetId ? <Link to={`/assets/${String(r.upload_asset_id)}`}><bdi>{String(r.upload_asset_id)}</bdi></Link> : null),
            },
          ]}
        />
      </Card>
      <Card size="small" title={t('asset.correct.history')} style={{ marginBlockStart: 12 }}>
        <Table<Row>
          size="small"
          rowKey={(r) => String(r.id)}
          pagination={false}
          dataSource={cor}
          locale={{ emptyText: <Empty description={t('asset.correct.none')} /> }}
          columns={[
            { title: t('asset.acq.at'), render: (_, r) => <DateTime value={r.created_at as string} /> },
            { title: t('asset.correct.field'), render: (_, r) => t(`asset.correct.fields.${String(r.field)}`) },
            {
              title: t('asset.correct.change'),
              render: (_, r) =>
                r.field === 'classification' ? (
                  <>
                    <ClassificationTag value={r.old_value as string} /> → <ClassificationTag value={r.new_value as string} />
                  </>
                ) : (
                  <bdi>{String(r.old_value ?? '—')} → {String(r.new_value)}</bdi>
                ),
            },
            { title: t('common:action.reason'), render: (_, r) => <span dir="auto">{String(r.reason ?? '')}</span> },
            { title: t('asset.acq.by'), render: (_, r) => <bdi>{String(r.actor_id ?? '')}</bdi> },
            { title: t('asset.correct.approval'), render: (_, r) => <bdi>{String(r.approval_id ?? '')}</bdi> },
          ]}
        />
      </Card>
    </>
  );
}
