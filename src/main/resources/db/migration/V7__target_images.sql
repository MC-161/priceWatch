-- The product's picture, as the shop offers it to link previews (og:image) or in its product data.
-- Shown on the watchlist. Optional: found at "Find price", or filled in by the first poll that sees one.
ALTER TABLE target ADD COLUMN image_url TEXT CHECK (image_url IS NULL OR (length(image_url) <= 2048 AND image_url ~ '^https?://'));
