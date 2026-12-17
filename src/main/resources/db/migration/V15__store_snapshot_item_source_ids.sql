ALTER TABLE goal ADD COLUMN source_item_id UUID;
UPDATE goal SET source_item_id = id;
ALTER TABLE goal ALTER COLUMN source_item_id SET NOT NULL;

ALTER TABLE step ADD COLUMN source_item_id UUID;
UPDATE step SET source_item_id = id;
ALTER TABLE step ALTER COLUMN source_item_id SET NOT NULL;

ALTER TABLE plan_agreement ADD COLUMN source_item_id UUID;
UPDATE plan_agreement SET source_item_id = id;
ALTER TABLE plan_agreement ALTER COLUMN source_item_id SET NOT NULL;

ALTER TABLE free_text ADD COLUMN source_item_id UUID;
UPDATE free_text SET source_item_id = id WHERE type = 'GOAL_NOTE';
