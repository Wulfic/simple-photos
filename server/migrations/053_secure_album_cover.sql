-- Migration 053: a secure album's chosen cover (TODO.md §2b Q4)
--
-- Until now a secure album's cover was always its first item in feed order
-- (N3a, computed in `secure_gallery_list_sql`). "Set cover" stores the chosen
-- membership row here; the list publishes it while that row is still an item
-- of the album and falls back to the first item otherwise. No foreign key on
-- purpose: removing the item must never fail or cascade because it was the
-- cover — the fallback already covers it.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   ALTER TABLE encrypted_galleries DROP COLUMN cover_item_id;
-- The pre-053 binary runs fine WITH the column (it never names it), so an
-- image rollback needs no reverse; run it only to forget every chosen cover.
-- `gallery::secure::tests::migration_053_documented_reverse_runs` runs it.

ALTER TABLE encrypted_galleries ADD COLUMN cover_item_id TEXT;
