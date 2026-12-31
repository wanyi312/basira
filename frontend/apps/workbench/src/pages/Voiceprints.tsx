import { Can } from '@basira/auth';
import { api } from '@basira/api';
import { ActionButton, DateTime, PageHeader, StatusTag } from '@basira/ui';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Space, Switch, Table, Typography } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';
import { duration, type Voiceprint } from '../voiceprint';

/** 本组织声纹库：已登记的人物声纹、样本出处；审核员可以解除登记（记审计）。 */
export default function Voiceprints() {
  const { t } = useTranslation('wb');
  const qc = useQueryClient();
  const [revoked, setRevoked] = useState(false);
  const list = useQuery({
    queryKey: ['voiceprints', revoked],
    queryFn: () => api.get<Voiceprint[]>('/api/model/voiceprints', { include_revoked: revoked }),
  });
  return (
    <>
      <PageHeader title={t('voiceprints.title')} sub={t('voiceprints.hint')} />
      <Space style={{ marginBlockEnd: 12 }}>
        <Switch checked={revoked} onChange={setRevoked} />
        {t('voiceprints.showRevoked')}
      </Space>
      <Table<Voiceprint>
        size="small"
        rowKey="id"
        loading={list.isLoading}
        dataSource={list.data ?? []}
        columns={[
          { title: t('voiceprints.person'), render: (_, v) => <Link to={`/entities/${v.entity_id}`}>{v.label}</Link> },
          {
            title: t('voiceprints.sample'),
            render: (_, v) => (
              <Space size={4}>
                <Link to={`/assets/${v.sample.asset_id}`}>{v.sample.asset_id}</Link>
                {v.sample.speaker_label && <Typography.Text type="secondary">{v.sample.speaker_label}</Typography.Text>}
              </Space>
            ),
          },
          { title: t('voiceprints.duration'), width: 90, render: (_, v) => duration(v.duration_ms) },
          { title: t('voiceprints.engine'), dataIndex: 'engine', width: 160, render: (e: string) => <bdi>{e}</bdi> },
          { title: t('voiceprints.enrolled'), width: 170, render: (_, v) => <DateTime value={v.enrolled_at} /> },
          {
            title: t('voiceprints.status'),
            width: 100,
            render: (_, v) => <StatusTag value={v.status} color={v.status === 'ACTIVE' ? 'green' : 'default'} />,
          },
          {
            title: '',
            width: 100,
            render: (_, v) =>
              v.status === 'ACTIVE' && (
                <Can perm="me.voiceprint:enroll" write>
                  <ActionButton
                    label={t('voiceprints.revoke')}
                    description={t('voiceprints.revokeDesc', { person: v.label })}
                    reason="required"
                    button={{ size: 'small', danger: true }}
                    onSubmit={(f, key) => api.post(`/api/model/voiceprints/${v.id}:revoke`, { reason: f.reason }, { idempotencyKey: key })}
                    onDone={() => qc.invalidateQueries({ queryKey: ['voiceprints'] })}
                  />
                </Can>
              ),
          },
        ]}
      />
    </>
  );
}
