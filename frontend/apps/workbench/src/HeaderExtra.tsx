import { AuditOutlined, BellOutlined, RobotOutlined } from '@ant-design/icons';
import { usePerm } from '@basira/auth';
import { useRealtimeConnected, useRealtimeEvent } from '@basira/realtime';
import { App, Badge, Button, Tooltip } from 'antd';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';
import { CopilotPanel } from './components/CopilotPanel';
import { useCounters } from './realtime';

/** 顶部：连接状态、问答、待办、消息（5.3、5.5）。 */
export function HeaderExtra() {
  const { t } = useTranslation('wb');
  const nav = useNavigate();
  const { notification } = App.useApp();
  const { unread, todos } = useCounters();
  const connected = useRealtimeConnected();
  const canAct = usePerm('biz.approval:act');
  const canAsk = usePerm('me.copilot:use');
  const [copilot, setCopilot] = useState(false);

  useRealtimeEvent('notification', (m) => {
    useCounters.setState((s) => ({ unread: s.unread + 1 }));
    const high = m.level === 'high' || m.level === 'critical';
    notification.open({
      message: String(m.title ?? t('header.newMessage')),
      description: m.summary ? String(m.summary) : undefined,
      duration: high ? 0 : 6,
      type: high ? 'warning' : 'info',
      onClick: () => nav('/messages'),
    });
  });

  return (
    <>
      <Tooltip title={connected ? t('header.online') : t('header.offline')}>
        <Badge status={connected ? 'success' : 'default'} text={<span style={{ fontSize: 12 }}>{connected ? t('header.onlineShort') : t('header.offlineShort')}</span>} />
      </Tooltip>
      {canAsk && (
        <Tooltip title={t('copilot.title')}>
          <Button type="text" icon={<RobotOutlined />} aria-label={t('copilot.title')} onClick={() => setCopilot((v) => !v)} />
        </Tooltip>
      )}
      {canAsk && <CopilotPanel open={copilot} onClose={() => setCopilot(false)} />}
      {canAct && (
        <Badge count={todos} size="small" offset={[-4, 4]}>
          <Button type="text" icon={<AuditOutlined />} aria-label={t('menu.approvals')} onClick={() => nav('/approvals')} />
        </Badge>
      )}
      <Badge count={unread} size="small" offset={[-4, 4]}>
        <Button type="text" icon={<BellOutlined />} aria-label={t('menu.messages')} onClick={() => nav('/messages')} />
      </Badge>
    </>
  );
}
