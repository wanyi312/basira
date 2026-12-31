/** 登录步骤（3.1）。每一步返回下一步或令牌。 */
import { api, type Enrollment, type LoginResult } from '@basira/api';

const anon = { anonymous: true } as const;

export const loginApi = {
  login: (employeeNo: string, password: string) =>
    api.post<LoginResult>('/api/iam/auth/login', { employee_no: employeeNo, password }, anon),
  verifyMfa: (ticket: string, code: string) => api.post<LoginResult>('/api/iam/auth/mfa/verify', { ticket, code }, anon),
  enroll: (ticket: string) => api.post<Enrollment>('/api/iam/auth/mfa/enroll', { ticket }, anon),
  confirmEnroll: (ticket: string, code: string) =>
    api.post<LoginResult>('/api/iam/auth/mfa/enroll/confirm', { ticket, code }, anon),
  changePasswordByTicket: (ticket: string, newPassword: string) =>
    api.post<LoginResult>('/api/iam/auth/password/change-by-ticket', { ticket, new_password: newPassword }, anon),
  changePassword: (oldPassword: string, newPassword: string) =>
    api.post<void>('/api/iam/auth/password/change', { old_password: oldPassword, new_password: newPassword }),
};
