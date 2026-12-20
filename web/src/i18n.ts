// Текстовете на интерфейса (английски). Нов език = нов речник със същите ключове (напр. fr-CA).
const en = {
  appName: 'TMS BlueServ',
  'nav.dashboard': 'Dashboard',
  'nav.terminals': 'Terminals',
  'nav.heartbeat': 'Heartbeat',
  'nav.files': 'Files',
  'nav.campaigns': 'Campaigns',
  'nav.merchants': 'Merchants',
  'nav.profiles': 'Processor profiles',
  'nav.imports': 'Imports',
  'nav.audit': 'Audit log',
  'nav.users': 'Administration',
  'auth.signIn': 'Sign in',
  'auth.username': 'Username',
  'auth.password': 'Password',
  'auth.totpTitle': 'Two-factor authentication',
  'auth.totpPrompt': 'Enter the 6-digit code from your authenticator app.',
  'auth.totpSetupTitle': 'Set up two-factor authentication',
  'auth.totpSetupPrompt':
    'Your role requires two-factor authentication. Scan the QR code with Google Authenticator, Microsoft Authenticator or a similar app, then enter the 6-digit code it shows.',
  'auth.totpManual': 'Cannot scan? Enter this key manually:',
  'auth.code': 'Code',
  'auth.verify': 'Verify',
  'auth.back': 'Back',
  'auth.signOut': 'Sign out',
  'auth.changePassword': 'Change password',
  'auth.mustChange': 'Your password was set by an administrator. Choose a new password to continue.',
  'auth.currentPassword': 'Current password',
  'auth.newPassword': 'New password',
  'auth.confirmPassword': 'Confirm new password',
  'auth.passwordsDiffer': 'The new passwords do not match.',
  'auth.passwordChanged': 'Password changed.',
  'auth.passwordHint': 'At least 10 characters, different from the username.',
  'common.save': 'Save',
  'common.cancel': 'Cancel',
  'common.close': 'Close',
  'common.reason': 'Reason',
  'common.reasonHint': 'Required. Recorded in the audit log.',
  'common.all': 'All',
  'common.loading': 'Loading…',
  'common.none': 'None',
} as const

export type TextKey = keyof typeof en

export function t(key: TextKey): string {
  return en[key]
}

export const ROLE_LABELS: Record<string, string> = {
  ADMIN: 'Administrator',
  FILE_OPERATOR: 'File operator',
  SUPPORT: 'Support',
  MERCHANT_MANAGER: 'Merchant manager',
  VIEWER: 'Viewer',
}
