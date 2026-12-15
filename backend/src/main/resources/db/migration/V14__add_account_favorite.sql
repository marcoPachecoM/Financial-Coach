-- Favorite accounts stay pinned at the top of the user's account list.

ALTER TABLE accounts
    ADD COLUMN is_favorite boolean NOT NULL DEFAULT false;

COMMENT ON COLUMN accounts.is_favorite IS 'Pinned accounts appear first in the account list.';
