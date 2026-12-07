-- While Google reviews are paused for a business (Google disabled new reviews for 30 days), the checkout review
-- requests send people to Yelp first. The mode ends by itself on this date (the day itself is back to Google);
-- NULL means the normal Google -> Yelp -> feedback form ladder.
ALTER TABLE business ADD COLUMN review_yelp_first_until date;
