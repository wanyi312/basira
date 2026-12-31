import { configureLanguage } from '@basira/api';
import { delegationFromSearch, startDelegatedSession, startSession } from '@basira/auth';
import { currentLanguage, initI18n } from '@basira/i18n';
import { AppProviders, makeQueryClient } from '@basira/ui';
import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { BrowserRouter } from 'react-router';
import { App } from './App';
import { startRealtime } from './realtime';

initI18n();
configureLanguage(currentLanguage);
const client = makeQueryClient();
startRealtime();
// 代管标签页（由管理台打开）：令牌由管理台标签页经 postMessage 交来，不使用本域名的 Cookie
const delegation = delegationFromSearch(window.location.search);
if (delegation) {
  startDelegatedSession(delegation, import.meta.env.VITE_ADMIN_ORIGIN ?? (import.meta.env.DEV ? 'http://localhost:5174' : undefined));
} else {
  void startSession('workbench');
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <AppProviders client={client} theme="tactical">
      <BrowserRouter>
        <App />
      </BrowserRouter>
    </AppProviders>
  </StrictMode>,
);
