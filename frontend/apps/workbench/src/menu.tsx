import {
  AlertOutlined,
  AuditOutlined,
  BellOutlined,
  DashboardOutlined,
  DatabaseOutlined,
  DeploymentUnitOutlined,
  FileSearchOutlined,
  FileProtectOutlined,
  FileTextOutlined,
  SoundOutlined,
} from '@ant-design/icons';
import type { MenuEntry } from '@basira/ui';

/**
 * 分析工作台菜单（《前端详细设计》6.1）。perms 满足任一即显示。
 * 一级名称、分组和顺序与演示系统一致（客户已经熟悉）：态势总览、情报资源、文档情报中心、音频分析、融合研判、告警处置、报告中心、复核与知识；
 * 演示系统没有的页面（审批、消息）放在最后。
 */
export const MENU: MenuEntry[] = [
  {
    key: 'overview',
    label: 'wb:menu.overview',
    icon: <DashboardOutlined />,
    children: [
      { key: 'live', label: 'wb:menu.live', path: '/', perms: ['biz.workbench:read'] },
      { key: 'news', label: 'wb:menu.news', path: '/news', perms: ['biz.workbench:read'] },
    ],
  },
  {
    key: 'resources',
    label: 'wb:menu.resources',
    icon: <DatabaseOutlined />,
    children: [
      { key: 'search', label: 'wb:menu.search', path: '/search', perms: ['biz.workbench:read'] },
      { key: 'upload', label: 'wb:menu.upload', path: '/upload', perms: ['source.asset:upload'] },
    ],
  },
  { key: 'documents', label: 'wb:menu.documents', path: '/documents', icon: <FileProtectOutlined />, perms: ['biz.workbench:read'] },
  { key: 'audio', label: 'wb:menu.audio', path: '/audio', icon: <SoundOutlined />, perms: ['biz.workbench:read'] },
  {
    key: 'analysis',
    label: 'wb:menu.analysis',
    icon: <DeploymentUnitOutlined />,
    children: [
      { key: 'fusion-workbench', label: 'wb:menu.fusionWorkbench', path: '/fusion', perms: ['biz.workbench:read'] },
      { key: 'graph', label: 'wb:menu.graph', path: '/graph', perms: ['biz.workbench:read'] },
      { key: 'corroborations', label: 'wb:menu.corroborations', path: '/corroborations', perms: ['biz.workbench:read'] },
      { key: 'merge', label: 'wb:menu.merge', path: '/merge-suggestions', perms: ['biz.merge:submit'] },
      { key: 'assessments', label: 'wb:menu.assessments', path: '/assessments', perms: ['biz.assessment:edit', 'biz.assessment:submit'] },
      { key: 'fusion', label: 'wb:menu.fusion', path: '/fusion-tasks', perms: ['biz.workbench:read'] },
      { key: 'gnss', label: 'wb:menu.gnss', path: '/gnss', perms: ['biz.workbench:read'] },
    ],
  },
  {
    key: 'alerting',
    label: 'wb:menu.alerting',
    icon: <AlertOutlined />,
    children: [
      { key: 'alerts', label: 'wb:menu.alerts', path: '/alerts', perms: ['biz.alert:handle', 'biz.workbench:read'] },
      { key: 'alert-rules', label: 'wb:menu.alertRules', path: '/alert-rules', perms: ['biz.alert-rule:edit', 'biz.alert-rule:submit'] },
      { key: 'watchlists', label: 'wb:menu.watchlists', path: '/watchlists', perms: ['biz.watchlist:edit'] },
    ],
  },
  {
    key: 'reporting',
    label: 'wb:menu.reporting',
    icon: <FileTextOutlined />,
    children: [
      { key: 'reports', label: 'wb:menu.reports', path: '/reports', perms: ['biz.report:*'] },
      { key: 'received', label: 'wb:menu.received', path: '/received', perms: ['ntf.grant:read-in'] },
    ],
  },
  {
    key: 'review',
    label: 'wb:menu.review',
    icon: <FileSearchOutlined />,
    children: [
      { key: 'voiceprints', label: 'wb:menu.voiceprints', path: '/voiceprints', perms: ['me.voiceprint:read'] },
      { key: 'knowledge', label: 'wb:menu.knowledge', path: '/knowledge', perms: ['data.content:read'] },
    ],
  },
  { key: 'approvals', label: 'wb:menu.approvals', path: '/approvals', icon: <AuditOutlined />, perms: ['biz.approval:act', 'biz.workbench:read'] },
  { key: 'messages', label: 'wb:menu.messages', path: '/messages', icon: <BellOutlined />, perms: ['ntf.message:read'] },
];
