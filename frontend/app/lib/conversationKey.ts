// A Messages conversation is keyed by phone number, or by "email:<address>" for a client without a phone.
export const EMAIL_KEY_PREFIX = 'email:';

export function isEmailKey(key: string): boolean {
  return key.startsWith(EMAIL_KEY_PREFIX);
}

export function emailOfKey(key: string): string {
  return key.slice(EMAIL_KEY_PREFIX.length);
}
