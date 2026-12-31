import { Can } from '@basira/auth';
import { ActionButton } from '@basira/ui';
import { App } from 'antd';
import { useTranslation } from 'react-i18next';
import { biz } from '../biz';

/**
 * 可信降级（评审 Z31）：把可信实体、关系或已核实的结论降回候选层。必须写原因，经审核员审批后生效；
 * 审批期间该对象不能直接修改。以它为依据的结论会标记“依据已动摇”。
 */
export function DemoteButton({ type, id, version, onDone }: { type: 'entities' | 'relations' | 'assessments'; id: string; version: number; onDone?: () => void }) {
  const { t } = useTranslation('wb');
  const { message } = App.useApp();
  return (
    <Can perm="biz.assessment:submit" write>
      <ActionButton
        label={t('demote.action')}
        description={t('demote.desc')}
        reason="required"
        button={{ danger: true }}
        onSubmit={(v, key) => biz.post(`/graph/${type}/${id}:demote`, { reason: v.reason, expected_version: version }, key)}
        onDone={() => {
          void message.success(t('demote.submitted'));
          onDone?.();
        }}
      />
    </Can>
  );
}
