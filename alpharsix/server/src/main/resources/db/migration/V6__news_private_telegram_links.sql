-- Telegram groups/channels need no public username. An approved internal
-- message keeps its original external identity and never gets a fabricated link.
ALTER TABLE t_news_item ALTER COLUMN original_url DROP NOT NULL;
ALTER TABLE t_news_item ADD CONSTRAINT news_item_link_or_social
    CHECK (original_url IS NOT NULL OR category = 'SOCIAL');

-- Derive the same Telegram URL dedup key as the application, even when an
-- existing public URL changes or disappears. The original external key stays.
UPDATE t_news_item i
SET url_key = encode(sha256(convert_to('telegram:url-key:v1:' || i.external_key, 'UTF8')), 'hex')
FROM t_news_source s
WHERE s.id = i.source_id AND s.kind = 'TELEGRAM';
