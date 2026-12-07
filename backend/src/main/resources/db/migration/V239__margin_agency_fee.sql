-- The fourth rough cost behind ROMI: the monthly fee of the Google Ads agency (InWeb), a fixed amount per month
-- that is spread over the days of the period shown. 0 means none. Businesses that run Google Ads start at 700.
ALTER TABLE margin_assumptions
    ADD COLUMN agency_monthly numeric(10,2) NOT NULL DEFAULT 0 CHECK (agency_monthly >= 0 AND agency_monthly <= 100000);
UPDATE margin_assumptions SET agency_monthly = 700
WHERE business_id IN (SELECT DISTINCT business_id FROM google_ads_daily);
