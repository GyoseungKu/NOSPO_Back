package kr.nospo.member.persistence;

import kr.nospo.member.contract.PurgeMembers;
import static kr.nospo.support.SqlIds.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.UUID;

@Repository
public class JdbcPurgeMembers implements PurgeMembers {
    private final JdbcTemplate db;
    public JdbcPurgeMembers(JdbcTemplate db) { this.db = db; }
    public void delete(UUID member, long generation) {
        db.update("""
                INSERT INTO private_image_deletion(r2_key)
                SELECT r2_key FROM retained_profile_image WHERE member_id=?
                UNION
                SELECT a.r2_key FROM wiki_asset a JOIN wiki_draft d ON d.draft_id=a.draft_id
                WHERE d.member_id=? AND a.r2_key IS NOT NULL
                """, id(member), id(member));
        if (db.update("DELETE FROM member WHERE member_id=? AND status='WITHDRAWN' AND withdrawal_generation=?",
                id(member), generation) != 1)
            throw new IllegalStateException("PURGE_MEMBER_FENCE_FAILED");
    }
}
