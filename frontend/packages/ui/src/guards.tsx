import { hasAny, requestDelegatedToken, useSession } from '@basira/auth';
import { Button, Flex, Result, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import type { ReactNode } from 'react';
import { Navigate, useLocation } from 'react-router';
import { Forbidden } from './pages';

/** 未登录时跳到登录页，登录后回到原页面（3.1）。 */
export function RequireAuth({ children }: { children: ReactNode }) {
  const status = useSession((s) => s.status);
  const delegation = useSession((s) => s.delegation);
  const loc = useLocation();
  if (status === 'unknown') {
    return (
      <Flex justify="center" align="center" style={{ height: '100vh' }}>
        <Spin size="large" />
      </Flex>
    );
  }
  if (status === 'anonymous' && delegation) return <DelegationEnded />;
  if (status === 'anonymous') {
    return <Navigate to="/login" replace state={{ from: `${loc.pathname}${loc.search}` }} />;
  }
  return <>{children}</>;
}

/** 直接访问没有权限的路由时显示 403 页，不跳到登录页（3.3）。 */
export function RequirePerm({ perms, children }: { perms?: string[]; children: ReactNode }) {
  const mine = useSession((s) => s.me?.permissions);
  if (!hasAny(mine, perms)) return <Forbidden />;
  return <>{children}</>;
}

/** 代管标签页的会话结束（到期、被撤销、管理台标签页已关闭）：可以向管理台重新领取，不跳到登录页。 */
export function DelegationEnded() {
  const { t } = useTranslation();
  const reason = useSession((s) => s.endReason);
  const opener = typeof window !== 'undefined' && !!window.opener && !(window.opener as Window).closed;
  return (
    <Flex justify="center" align="center" style={{ minHeight: '100vh' }}>
      <Result
        status="info"
        title={t('delegation.endedTitle')}
        subTitle={t(`auth:ended.${reason ?? 'DELEGATION_ENDED'}`, { defaultValue: t('auth:ended.DELEGATION_ENDED') })}
        extra={[
          opener && (
            <Button key="again" type="primary" onClick={() => requestDelegatedToken()}>
              {t('delegation.reenter')}
            </Button>
          ),
          <Button key="close" onClick={() => window.close()}>
            {t('delegation.close')}
          </Button>,
        ]}
      />
    </Flex>
  );
}
