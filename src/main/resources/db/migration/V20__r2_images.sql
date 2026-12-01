ALTER TABLE wiki_asset MODIFY COLUMN image_bytes MEDIUMBLOB NULL;
ALTER TABLE wiki_asset ADD COLUMN r2_key VARCHAR(200);
ALTER TABLE wiki_asset ADD CONSTRAINT ck_wiki_asset_storage
    CHECK ((image_bytes IS NULL) <> (r2_key IS NULL));

ALTER TABLE member_profile_image MODIFY COLUMN png_data MEDIUMBLOB NULL;
ALTER TABLE member_profile_image ADD COLUMN r2_key VARCHAR(200);
ALTER TABLE member_profile_image ADD CONSTRAINT ck_member_profile_image_storage
    CHECK ((png_data IS NULL) <> (r2_key IS NULL));

ALTER TABLE notice_image DROP CONSTRAINT ck_notice_image_data;
ALTER TABLE notice_image MODIFY COLUMN png_data MEDIUMBLOB NULL;
ALTER TABLE notice_image ADD COLUMN r2_key VARCHAR(200);
ALTER TABLE notice_image ADD CONSTRAINT ck_notice_image_storage
    CHECK ((r2_key IS NULL AND png_data IS NOT NULL AND OCTET_LENGTH(png_data) > 0)
        OR (r2_key IS NOT NULL AND png_data IS NULL));

CREATE TABLE retained_profile_image (
    member_id BINARY(16) PRIMARY KEY,
    r2_key VARCHAR(200) NOT NULL,
    FOREIGN KEY (member_id) REFERENCES member(member_id) ON DELETE CASCADE
);

CREATE TABLE private_image_deletion (
    r2_key VARCHAR(200) PRIMARY KEY,
    retry_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE INDEX ix_private_image_deletion_retry ON private_image_deletion(retry_at);
