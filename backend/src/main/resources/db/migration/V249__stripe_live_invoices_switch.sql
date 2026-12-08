-- Invoices to real students (live mode) stay off until the owner switches them on here. Test mode is never gated.
ALTER TABLE public.stripe_connection ADD COLUMN live_invoices_enabled BOOLEAN NOT NULL DEFAULT FALSE;
