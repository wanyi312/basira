import { configureLanguage } from '@basira/api';
import { startDelegationBroker, startSession } from '@basira/auth';
import { call } from './api';
import { WORKBENCH_ORIGIN } from './config';
import type { Tokens } from '@basira/api';
import { currentLanguage, initI18n } from '@basira/i18n';
import { AppProviders, makeQueryClient } from '@basira/ui';
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { BrowserRouter } from 'react-router';
import { App } from './App';

initI18n();
configureLanguage(currentLanguage);
const client = makeQueryClient();
// 管理台与工作台各自一个会话（BroadcastChannel、刷新锁按应用名区分）
void startSession('admin');
// 代管：为本标签页打开的工作台标签页领取代管令牌（每次都是新的会话）
if (WORKBENCH_ORIGIN) startDelegationBroker(WORKBENCH_ORIGIN, (grant) => call.post<Tokens>('iam', `/delegations/${grant}/token`, {}));

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <AppProviders client={client}>
      <BrowserRouter>
        <App />
      </BrowserRouter>
    </AppProviders>
  </StrictMode>,
);
