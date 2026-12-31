import { type Row } from '@basira/api';
import { useSession, usePerm } from '@basira/auth';
import { ActionButton, DateTime, OpenButton, PageHeader, StatusTag } from '@basira/ui';
import { useQuery } from '@tanstack/react-query';
import { Alert, App, Descriptions, Drawer, Form, Space, Steps, Table, Tabs, Tag, Timeline } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router';
import { ApprovalSubject } from '../components/ApprovalSubject';
import { BasisPickerFields, basisDecision, useBasisItems } from '../components/BasisPicker';
import { ColleagueSelect } from '../components/pickers';
import { biz } from '../biz';
import { bizLink } from '../components/links';
import { reloadCounters } from '../realtime';

/** 审批通过后的动作是否执行成功（评审 Z26）：已通过只说明审批结束，执行状态说明数据有没有跟着改。 */
function EffectTag({ value }: { value: unknown }) {
  const { t } = useTranslation('wb');
  if (value !== 'PENDING' && value !== 'DONE' && value !== 'FAILED') return null;
  const color = value === 'FAILED' ? 'red' : value === 'DONE' ? 'green' : 'processing';
  return <Tag color={color}>{t(`approvals.effect.${value}`)}</Tag>;
}

function Detail({ id, taskId, onDone }: { id: string; taskId?: string; onDone: () => void }) {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  const me = useSession((s) => s.me);
  const q = useQuery({ queryKey: ['approval', id], queryFn: () => biz.get<Row>(`/approvals/${id}`) });
  const a = q.data;
  const nodes = (a?.nodes as Row[]) ?? [];
  const tasks = (a?.tasks as Row[]) ?? [];
  const myTask = tasks.find((x) => x.status === 'OPEN' && (x.task_id === taskId || ((x.candidates as string[]) ?? []).includes(me?.account_id ?? '')));
  const isSubmitter = a?.submitter_id === me?.account_id;
  const link = a ? bizLink(String(a.biz_type), String(a.biz_id)) : null;
  // 结论审批：审批人逐条勾选要提升为可信的依据（决策 2 方案 C）
  const verify = a?.biz_type === 'assessment_verify' && !!myTask;
  const basis = useBasisItems(verify ? String(a?.biz_id) : null);
  const done = () => {
    void reloadCounters();
    onDone();
  };
  return (
    <Space direction="vertical" style={{ width: '100%' }}>
      <Descriptions size="small" bordered column={1}>
        <Descriptions.Item label={t('approvals.object')}>
          {link ? <Link to={link}><span dir="auto">{String(a?.title ?? '')}</span></Link> : <span dir="auto">{String(a?.title ?? '')}</span>}
        </Descriptions.Item>
        <Descriptions.Item label={t('approvals.bizType')}>{t(`approvals.type.${String(a?.biz_type)}`, { defaultValue: String(a?.biz_type ?? '') })}</Descriptions.Item>
        <Descriptions.Item label={t('approvals.submitter')}>
          <span dir="auto">{String(a?.submitter_name ?? '')}</span> · <DateTime value={a?.submitted_at as string} />
        </Descriptions.Item>
        <Descriptions.Item label={t('common:field.status')}>
          <StatusTag value={String(a?.status ?? '')} />
          {a?.stalled === true && <Tag color="red">{t('approvals.stalled')}</Tag>}
          <EffectTag value={a?.effect_status} />
        </Descriptions.Item>
      </Descriptions>
      {a?.effect_status === 'FAILED' && (
        <Alert type="error" showIcon message={t('approvals.effect.failedTitle')} description={<span dir="auto">{t('approvals.effect.failedBody', { error: String(a?.effect_error ?? '') })}</span>} />
      )}
      {a && <ApprovalSubject approvalId={id} />}
      {/* 流程图：当前节点高亮 */}
      <div dir="ltr">
        <Steps
          size="small"
          current={Number(a?.current_node ?? 0)}
          status={a?.status === 'REJECTED' ? 'error' : a?.status === 'APPROVED' ? 'finish' : 'process'}
          items={nodes.map((n) => ({
            title: <span dir="auto">{String(n.name)}</span>,
            description: `${String(n.role_code)} · ${t(`approvals.mode.${String(n.mode)}`, { defaultValue: String(n.mode) })}`,
          }))}
        />
      </div>
      {myTask && (
        <Space>
          <ActionButton
            label={t('approvals.approve')}
            button={{ type: 'primary' }}
            reason="optional"
            reasonLabel={t('approvals.comment')}
            width={verify ? 640 : undefined}
            disabledReason={verify && !basis ? t('approvals.basis.loading') : null}
            fields={verify && basis ? (form) => <BasisPickerFields items={basis} form={form} /> : undefined}
            onSubmit={(v, key) =>
              biz.post(
                `/approvals/tasks/${String(myTask.task_id)}:approve`,
                verify && basis ? { comment: v.reason, decision: basisDecision(basis, v) } : { comment: v.reason },
                key,
              )
            }
            onDone={() => {
              void message.success(t('common:done'));
              done();
            }}
          />
          <ActionButton
            label={t('approvals.reject')}
            button={{ danger: true }}
            reason="required"
            reasonLabel={t('approvals.comment')}
            onSubmit={(v, key) => biz.post(`/approvals/tasks/${String(myTask.task_id)}:reject`, { comment: v.reason }, key)}
            onDone={done}
          />
          <ActionButton
            label={t('approvals.transfer')}
            reason="optional"
            reasonLabel={t('approvals.comment')}
            fields={() => (
              <Form.Item name="to" label={t('approvals.transferTo')} rules={[{ required: true, whitespace: true }]} extra={t('approvals.transferHint', { role: String(myTask.role_code) })}>
                <ColleagueSelect role={String(myTask.role_code ?? '') || undefined} />
              </Form.Item>
            )}
            onSubmit={(v, key) => biz.post(`/approvals/tasks/${String(myTask.task_id)}:transfer`, { to_account_id: String(v.to).trim(), comment: v.reason }, key)}
            onDone={done}
          />
        </Space>
      )}
      {isSubmitter && a?.status === 'PENDING' && (
        <ActionButton label={t('approvals.withdraw')} reason="optional" onSubmit={(v, key) => biz.post(`/approvals/${id}:withdraw`, { comment: v.reason }, key)} onDone={done} />
      )}
      <Timeline
        items={((a?.actions as Row[]) ?? []).map((x) => ({
          color: x.action === 'reject' ? 'red' : x.action === 'approve' ? 'green' : 'blue',
          children: (
            <div>
              <DateTime value={x.acted_at as string} /> · <bdi>{String(x.actor_id)}</bdi> · {t(`approvals.action.${String(x.action)}`, { defaultValue: String(x.action) })}
              {x.node_name != null && <> · <span dir="auto">{String(x.node_name)}</span></>}
              {x.comment != null && <div dir="auto" style={{ color: 'var(--basira-text-muted)' }}>{String(x.comment)}</div>}
            </div>
          ),
        }))}
      />
    </Space>
  );
}

/** 审批（6.1）：我的待办、我发起的、已办；同意、驳回、转办都可以填写意见，驳回必须填写。 */
export default function Approvals() {
  const { t } = useTranslation('wb');
  const canAct = usePerm('biz.approval:act');
  const [tab, setTab] = useState(canAct ? 'todo' : 'mine');
  const q = useQuery({ queryKey: ['approvals', tab], queryFn: () => biz.get<Row[]>(`/approvals/${tab}`) });
  // 从态势总览的工作队列打开：?approval=<审批>&task=<待办>
  const [params] = useSearchParams();
  const [open, setOpen] = useState<{ id: string; taskId?: string } | null>(() => {
    const id = params.get('approval');
    return id ? { id, taskId: params.get('task') ?? undefined } : null;
  });
  const tabs = [...(canAct ? ['todo', 'done'] : []), 'mine'];
  return (
    <>
      <PageHeader title={t('approvals.title')} />
      <Tabs activeKey={tab} onChange={setTab} items={tabs.map((k) => ({ key: k, label: t(`approvals.tab.${k}`) }))} />
      <Table<Row>
        rowKey={(r) => String(r.task_id ?? r.id)}
        loading={q.isLoading}
        dataSource={q.data ?? []}
        onRow={(r) => ({ onClick: () => setOpen({ id: String(r.approval_id ?? r.id), taskId: r.task_id as string | undefined }), style: { cursor: 'pointer' } })}
        columns={[
          { title: t('approvals.object'), render: (_, r) => <OpenButton onOpen={() => setOpen({ id: String(r.approval_id ?? r.id), taskId: r.task_id as string | undefined })}><span dir="auto">{String(r.title)}</span></OpenButton> },
          { title: t('approvals.bizType'), render: (_, r) => t(`approvals.type.${String(r.biz_type)}`, { defaultValue: String(r.biz_type) }) },
          { title: t('approvals.node'), render: (_, r) => <span dir="auto">{String(r.node_name ?? '')}</span> },
          { title: t('approvals.submitter'), render: (_, r) => <span dir="auto">{String(r.submitter_name ?? '')}</span> },
          { title: t('approvals.submittedAt'), render: (_, r) => <DateTime value={r.submitted_at as string} /> },
          { title: tab === 'todo' ? t('approvals.due') : t('common:field.status'), render: (_, r) => (tab === 'todo' ? <DateTime value={r.due_at as string} /> : (
              <>
                <StatusTag value={String(r.outcome ?? r.status)} />
                <EffectTag value={r.effect_status} />
              </>
            )) },
        ]}
      />
      <Drawer open={!!open} width={760} title={t('approvals.detail')} onClose={() => setOpen(null)} destroyOnHidden>
        {open && (
          <Detail
            id={open.id}
            taskId={open.taskId}
            onDone={() => {
              setOpen(null);
              void q.refetch();
            }}
          />
        )}
      </Drawer>
    </>
  );
}
