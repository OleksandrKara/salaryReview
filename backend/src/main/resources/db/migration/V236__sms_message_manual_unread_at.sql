-- When a person last marked this inbound text unread by hand. A screen that still shows the thread (an old
-- browser tab, a second device) re-reads it a moment later; the short grace period after this time keeps the manual flag.
ALTER TABLE public.sms_message ADD COLUMN IF NOT EXISTS manual_unread_at TIMESTAMPTZ;
