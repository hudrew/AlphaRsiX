ALTER TABLE t_notification_channel ADD COLUMN url_ciphertext TEXT NOT NULL DEFAULT '',
    ADD CONSTRAINT notification_url_storage CHECK (
        url_ciphertext = '' OR (url = '' AND url_ciphertext LIKE 'v1:%')
    );
