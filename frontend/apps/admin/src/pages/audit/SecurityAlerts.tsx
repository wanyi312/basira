import type { Row } from '@basira/api';
import { usePerm } from '@basira/auth';
import { SeverityTag } from '@basira/ui';
import { Form, Input, InputNumber, Select, Switch, Tabs } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { call } from '../../api';
import { ConfigTable } from '../../components/ConfigTable';

/** 安全告警（6.4 安全管理员）：确认、关闭告警；调整规则阈值和时间窗口。 */
export default function SecurityAlerts() {
  const { t } = useTranslation('admin');
  const handle = usePerm('audit.alert:handle');
  const rules = usePerm('audit.alert-rule:manage');
  const [status, setStatus] = useState<string | undefined>('OPEN');
  const note = () => (
    <Form.Item name="note" label={t('field.note')} rules={[{ max: 2000 }]}>
      <Input.TextArea rows={3} />
    </Form.Item>
  );
  return (
    <Tabs
      items={[
        ...(handle
          ? [{
              key: 'alerts',
              label: t('securityAlerts.alerts'),
              children: (
                <ConfigTable
                  title={t('securityAlerts.alerts')}
                  queryKey={['au-alerts', status]}
                  load={() => call.get<Row[]>('audit', '/security-alerts', { status, limit: 200 })}
                  columns={['rule_code', { key: 'severity', render: (v) => <SeverityTag value={String(v)} /> }, 'subject', 'status', 'handled_by', 'note', 'created_at']}
                  extra={
                    <Select allowClear value={status} onChange={setStatus} style={{ width: 160 }}
                      options={['OPEN', 'ACKNOWLEDGED', 'CLOSED'].map((s) => ({ value: s, label: t(`common:status.${s}`, { defaultValue: s }) }))} />
                  }
                  actions={[
                    { label: t('securityAlerts.ack'), show: (r) => r.status === 'OPEN', fields: note, run: (r, v, key) => call.post('audit', `/security-alerts/${r.id}/ack`, { note: v.note }, key) },
                    { label: t('securityAlerts.close'), show: (r) => r.status !== 'CLOSED', fields: note, run: (r, v, key) => call.post('audit', `/security-alerts/${r.id}/close`, { note: v.note }, key) },
                  ]}
                />
              ),
            }]
          : []),
        {
          key: 'rules',
          label: t('securityAlerts.rules'),
          children: (
            <ConfigTable
              title={t('securityAlerts.rules')}
              queryKey={['au-alert-rules']}
              rowKey="rule_code"
              load={() => call.get<Row[]>('audit', '/security-alert-rules')}
              columns={['rule_code', 'enabled', 'threshold', 'window_minutes', 'updated_by', 'updated_at']}
              actions={
                rules
                  ? [{
                      label: t('edit'),
                      reason: 'required',
                      description: (r) => t('securityAlerts.ruleImpact', { code: String(r.rule_code) }),
                      initialValues: (r) => ({ enabled: r.enabled, threshold: r.threshold, window_minutes: r.window_minutes }),
                      fields: () => (
                        <>
                          <Form.Item name="enabled" label={t('field.enabled')} valuePropName="checked"><Switch /></Form.Item>
                          <Form.Item name="threshold" label={t('field.threshold')}><InputNumber min={1} max={1_000_000} /></Form.Item>
                          <Form.Item name="window_minutes" label={t('field.window_minutes')}><InputNumber min={1} max={10_080} /></Form.Item>
                        </>
                      ),
                      run: (r, v, key) => call.put('audit', `/security-alert-rules/${r.rule_code}`, { enabled: v.enabled, threshold: v.threshold, window_minutes: v.window_minutes }, key),
                    }]
                  : []
              }
            />
          ),
        },
      ]}
    />
  );
}
