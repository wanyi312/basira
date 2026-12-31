import { PlusOutlined } from '@ant-design/icons';
import { Can } from '@basira/auth';
import { DateTime, PageHeader, useErrorMessage } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, Button, Card, Empty, Form, Input, Modal, Segmented, Space, Spin, Table, Tag, Typography } from 'antd';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useSearchParams } from 'react-router';
import { biz } from '../biz';
import { EntitySelect } from '../components/pickers';
import { seedFromParams, type FusionSession } from '../fusion';

/** 融合研判会话列表（doc/融合研判工作台与AI研判摘要设计.md 3.1）：本组织的会话，可只看自己的；从实体新建。 */
export default function FusionSessions() {
  const { t } = useTranslation('wb');
  const nav = useNavigate();
  const [mine, setMine] = useState(false);
  const [status, setStatus] = useState<'OPEN' | 'ARCHIVED'>('OPEN');
  const [q, setQ] = useState('');
  const [creating, setCreating] = useState(false);
  const [seed, setSeed] = useState<string | undefined>();
  const list = useQuery({
    queryKey: ['fusion-sessions', mine, status, q],
    queryFn: () => biz.get<FusionSession[]>('/fusion/sessions', { mine, status, q: q || undefined }),
  });

  return (
    <>
      <PageHeader
        title={t('fusionWb.title')}
        extra={
          <Can perm="biz.fusion-session:edit" write>
            <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreating(true)}>
              {t('fusionWb.new')}
            </Button>
          </Can>
        }
      />
      <Typography.Paragraph type="secondary">{t('fusionWb.intro')}</Typography.Paragraph>
      <Card size="small">
        <Space wrap style={{ marginBlockEnd: 12 }}>
          <Segmented
            value={mine ? 'mine' : 'org'}
            onChange={(v) => setMine(v === 'mine')}
            options={[
              { value: 'org', label: t('fusionWb.orgSessions') },
              { value: 'mine', label: t('fusionWb.mySessions') },
            ]}
          />
          <Segmented
            value={status}
            onChange={(v) => setStatus(v as 'OPEN' | 'ARCHIVED')}
            options={[
              { value: 'OPEN', label: t('fusionWb.open') },
              { value: 'ARCHIVED', label: t('fusionWb.archived') },
            ]}
          />
          <Input.Search allowClear placeholder={t('fusionWb.findTitle')} onSearch={setQ} style={{ width: 240 }} />
        </Space>
        <Table<FusionSession>
          rowKey="id"
          size="small"
          loading={list.isLoading}
          dataSource={list.data ?? []}
          pagination={false}
          locale={{ emptyText: <Empty description={t('fusionWb.noSessions')} /> }}
          columns={[
            {
              title: t('common:field.title'),
              render: (_, s) => (
                <Link to={`/fusion/${s.id}`}>
                  <span dir="auto">{s.title || t('fusionWb.untitled')}</span>
                </Link>
              ),
            },
            {
              title: t('fusionWb.scope'),
              render: (_, s) => t('fusionWb.scopeSummary', { seeds: s.scope.seed_entity_ids.length, pinned: s.pinned.length }),
            },
            { title: t('fusionWb.assessments'), render: (_, s) => s.assessment_ids.length || '—' },
            { title: t('fusionWb.owner'), render: (_, s) => (s.editable ? <Tag color="blue">{t('fusionWb.me')}</Tag> : <bdi>{s.owner_id}</bdi>) },
            { title: t('fusionWb.updated'), render: (_, s) => <DateTime value={s.updated_at} /> },
          ]}
        />
      </Card>
      <Modal
        open={creating}
        title={t('fusionWb.new')}
        okText={t('fusionWb.create')}
        okButtonProps={{ disabled: !seed }}
        onCancel={() => setCreating(false)}
        onOk={() => seed && nav(`/fusion/new?entity=${encodeURIComponent(seed)}`)}
      >
        <Typography.Paragraph type="secondary">{t('fusionWb.newHint')}</Typography.Paragraph>
        <Form layout="vertical">
          <Form.Item label={t('fusionWb.seedEntity')}>
            <EntitySelect value={seed} onChange={setSeed} aria-label={t('fusionWb.seedEntity')} />
          </Form.Item>
        </Form>
      </Modal>
    </>
  );
}

/** {@code /fusion/new?entity=&relation=&asset=}：从其他页面带入种子，新建会话后进入工作台。 */
export function FusionNew() {
  const { t } = useTranslation('wb');
  const nav = useNavigate();
  const err = useErrorMessage();
  const [params] = useSearchParams();
  const [failed, setFailed] = useState(false);
  const started = useRef(false);
  useEffect(() => {
    if (started.current) return;
    started.current = true;
    const seed = seedFromParams(params);
    biz
      .post<FusionSession>('/fusion/sessions', { title: params.get('title') ?? undefined, seed })
      .then((s) => nav(`/fusion/${s.id}`, { replace: true }))
      .catch((e) => {
        setFailed(true);
        err(e);
      });
  }, [params, nav, err]);
  return failed ? (
    <Alert type="error" showIcon message={t('fusionWb.createFailed')} action={<Link to="/fusion">{t('fusionWb.backToList')}</Link>} />
  ) : (
    <Spin tip={t('fusionWb.creating')}>
      <div style={{ minHeight: 200 }} />
    </Spin>
  );
}
