import { AppShell, LoginPage, NotFound, RequireAuth, RequirePerm } from '@basira/ui';
import { Flex, Spin } from 'antd';
import { lazy, Suspense, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Route, Routes } from 'react-router';
import { P as PERMS, MENU } from './menu';

const Home = lazy(() => import('./pages/Home'));
const Projections = lazy(() => import('./pages/data/Projections'));
const Orgs = lazy(() => import('./pages/iam/Orgs'));
const Accounts = lazy(() => import('./pages/iam/Accounts'));
const Sessions = lazy(() => import('./pages/iam/Sessions'));
const Delegations = lazy(() => import('./pages/iam/Delegations'));
const CredentialResets = lazy(() => import('./pages/iam/CredentialResets'));
const OrgAccounts = lazy(() => import('./pages/iam/OrgAccounts'));
const OrgSettings = lazy(() => import('./pages/iam/OrgSettings'));
const OrgRoles = lazy(() => import('./pages/iam/OrgRoles'));
const RoleTemplates = lazy(() => import('./pages/iam/RoleTemplates'));
const Permissions = lazy(() => import('./pages/iam/Permissions'));
const SecurityPolicies = lazy(() => import('./pages/iam/SecurityPolicies'));
const DeadLetters = lazy(() => import('./pages/ops/DeadLetters'));
const Processes = lazy(() => import('./pages/biz/Processes'));
const ReportTemplates = lazy(() => import('./pages/biz/ReportTemplates'));
const Ontology = lazy(() => import('./pages/biz/Ontology'));
const PublicGraph = lazy(() => import('./pages/biz/PublicGraph'));
const Grants = lazy(() => import('./pages/ntf/Grants'));
const NtfTemplates = lazy(() => import('./pages/ntf/Templates'));
const Reconcile = lazy(() => import('./pages/ntf/Reconcile'));
const OrgExternal = lazy(() => import('./pages/model/OrgExternal'));
const Providers = lazy(() => import('./pages/model/Providers'));
const Capabilities = lazy(() => import('./pages/model/Capabilities'));
const Prompts = lazy(() => import('./pages/model/Prompts'));
const Pipelines = lazy(() => import('./pages/model/Pipelines'));
const Quotas = lazy(() => import('./pages/model/Quotas'));
const Usage = lazy(() => import('./pages/model/Usage'));
const Capacity = lazy(() => import('./pages/model/Capacity'));
const Credentials = lazy(() => import('./pages/model/Credentials'));
const Sources = lazy(() => import('./pages/source/Sources'));
const Areas = lazy(() => import('./pages/source/Areas'));
const UploadQuotas = lazy(() => import('./pages/source/UploadQuotas'));
const SecurityAlerts = lazy(() => import('./pages/audit/SecurityAlerts'));
const Records = lazy(() => import('./pages/audit/Records'));
const Integrity = lazy(() => import('./pages/audit/Integrity'));
const Archives = lazy(() => import('./pages/audit/Archives'));
const ServiceClients = lazy(() => import('./pages/iam/ServiceClients'));
const Evaluations = lazy(() => import('./pages/model/Evaluations'));

function G({ perms, children }: { perms?: string[]; children: ReactNode }) {
  return (
    <RequirePerm perms={perms}>
      <Suspense
        fallback={
          <Flex justify="center" style={{ padding: 48 }}>
            <Spin />
          </Flex>
        }
      >
        {children}
      </Suspense>
    </RequirePerm>
  );
}

export function App() {
  const { t } = useTranslation('admin');
  return (
    <Routes>
      <Route path="/login" element={<LoginPage title={t('brand')} subtitle={t('brandSub')} />} />
      <Route
        element={
          <RequireAuth>
            <AppShell brand={t('brand')} menu={MENU} />
          </RequireAuth>
        }
      >
        <Route index element={<G perms={PERMS.home}><Home /></G>} />
        <Route path="orgs" element={<G perms={PERMS.orgs}><Orgs /></G>} />
        <Route path="accounts" element={<G perms={PERMS.accounts}><Accounts /></G>} />
        <Route path="sessions" element={<G perms={PERMS.sessions}><Sessions /></G>} />
        <Route path="delegations" element={<G perms={PERMS.delegations}><Delegations /></G>} />
        <Route path="credential-resets" element={<G perms={PERMS.credentialResets}><CredentialResets /></G>} />
        <Route path="org/accounts" element={<G perms={PERMS.orgAccounts}><OrgAccounts /></G>} />
        <Route path="org/settings" element={<G perms={PERMS.orgSettings}><OrgSettings /></G>} />
        <Route path="org/roles" element={<G perms={PERMS.orgRoles}><OrgRoles /></G>} />
        <Route path="role-templates" element={<G perms={PERMS.roleTemplates}><RoleTemplates /></G>} />
        <Route path="permissions" element={<G perms={PERMS.roleTemplates}><Permissions /></G>} />
        <Route path="security-policies" element={<G perms={PERMS.securityPolicies}><SecurityPolicies /></G>} />
        <Route path="ops/dead-letters" element={<G perms={PERMS.deadLetters}><DeadLetters /></G>} />
        <Route path="processes" element={<G perms={PERMS.processes}><Processes /></G>} />
        <Route path="report-templates" element={<G perms={PERMS.reportTemplates}><ReportTemplates /></G>} />
        <Route path="grants" element={<G perms={PERMS.grants}><Grants /></G>} />
        <Route path="org-external" element={<G perms={PERMS.orgExternal}><OrgExternal /></G>} />
        <Route path="model/providers" element={<G perms={PERMS.model}><Providers /></G>} />
        <Route path="model/capabilities" element={<G perms={[...PERMS.model, ...PERMS.modelExternal]}><Capabilities /></G>} />
        <Route path="model/prompts" element={<G perms={PERMS.model}><Prompts /></G>} />
        <Route path="model/pipelines" element={<G perms={PERMS.model}><Pipelines /></G>} />
        <Route path="model/quotas" element={<G perms={PERMS.modelQuota}><Quotas /></G>} />
        <Route path="model/usage" element={<G perms={PERMS.model}><Usage /></G>} />
        <Route path="model/capacity" element={<G perms={PERMS.model}><Capacity /></G>} />
        <Route path="model/credentials" element={<G perms={PERMS.model}><Credentials /></G>} />
        <Route path="model/evaluations" element={<G perms={PERMS.model}><Evaluations /></G>} />
        <Route path="service-clients" element={<G perms={PERMS.serviceClients}><ServiceClients /></G>} />
        <Route path="audit/archives" element={<G perms={PERMS.archives}><Archives /></G>} />
        <Route path="source/sources" element={<G perms={PERMS.source}><Sources /></G>} />
        <Route path="source/areas" element={<G perms={PERMS.source}><Areas /></G>} />
        <Route path="source/upload-quotas" element={<G perms={PERMS.source}><UploadQuotas /></G>} />
        <Route path="data/projections" element={<G perms={PERMS.projections}><Projections /></G>} />
        <Route path="ntf/templates" element={<G perms={PERMS.ntfTemplates}><NtfTemplates /></G>} />
        <Route path="ntf/reconcile" element={<G perms={PERMS.reconcile}><Reconcile /></G>} />
        <Route path="security-alerts" element={<G perms={PERMS.securityAlerts}><SecurityAlerts /></G>} />
        <Route path="audit/records" element={<G perms={PERMS.audit}><Records /></G>} />
        <Route path="audit/integrity" element={<G perms={PERMS.integrity}><Integrity /></G>} />
        <Route path="ontology" element={<G perms={PERMS.ontology}><Ontology /></G>} />
        <Route path="public-graph" element={<G perms={PERMS.publicGraph}><PublicGraph /></G>} />
        <Route path="*" element={<NotFound />} />
      </Route>
    </Routes>
  );
}
