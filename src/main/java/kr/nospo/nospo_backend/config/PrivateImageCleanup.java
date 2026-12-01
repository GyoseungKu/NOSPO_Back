package kr.nospo.nospo_backend.config;

import kr.nospo.support.ApiException;
import kr.nospo.support.PrivateImageStorage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "nospo.r2.enabled", havingValue = "true")
class PrivateImageCleanup {
    private final JdbcTemplate db;
    private final PrivateImageStorage storage;

    PrivateImageCleanup(JdbcTemplate db, PrivateImageStorage storage) {
        this.db = db;
        this.storage = storage;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void removeUnreferencedImages() {
        if (!storage.enabled()) return;
        var keys = db.queryForList("""
                SELECT r2_key FROM private_image_deletion WHERE retry_at<=CURRENT_TIMESTAMP(6)
                ORDER BY retry_at,r2_key LIMIT 25
                """, String.class);
        for (String key : keys) {
            try {
                storage.delete(key);
                db.update("DELETE FROM private_image_deletion WHERE r2_key=?", key);
            } catch (ApiException unavailable) {
                db.update("""
                        UPDATE private_image_deletion SET retry_at=TIMESTAMPADD(MINUTE, 5, CURRENT_TIMESTAMP(6))
                        WHERE r2_key=?
                        """, key);
            }
        }
    }
}
