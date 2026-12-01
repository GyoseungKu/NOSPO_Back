package kr.nospo.notice.persistence;

import static kr.nospo.support.SqlIds.at;
import static kr.nospo.support.SqlIds.id;

import java.time.Instant;
import java.util.UUID;
import kr.nospo.notice.application.NoticeImageStore;
import kr.nospo.support.PrivateImages;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcNoticeImageStore implements NoticeImageStore {
    private final JdbcTemplate db;
    private final PrivateImages images;

    public JdbcNoticeImageStore(JdbcTemplate db, PrivateImages images) {
        this.db = db;
        this.images = images;
    }

    @Override
    public void insert(UUID imageId, byte[] png, Instant createdAt) {
        String key = images.upload("notices", png);
        db.update("INSERT INTO notice_image(image_id,png_data,created_at,r2_key) VALUES (?,?,?,?)",
                id(imageId), key == null ? png : null, at(createdAt), key);
    }
}
