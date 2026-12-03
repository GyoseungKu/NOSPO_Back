package kr.nospo.nospo_backend.wiki;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import kr.nospo.identity.application.KakaoLinkAccess;
import kr.nospo.support.PrivateImageStorage;
import kr.nospo.wiki.application.WikiBookAccess;
import kr.nospo.wiki.application.WikiStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static kr.nospo.support.SqlIds.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:wiki_api;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "nospo.auth.email-confirm-url=https://app.example.test/auth/confirm",
        "nospo.auth.allowed-origins=https://app.example.test",
        "nospo.auth.kakao.redirect-uri=https://api.example.test/api/v1/auth/kakao/callback",
        "nospo.auth.kakao.frontend-callback=https://app.example.test/oauth/callback",
        "nospo.auth.kakao.return-paths=/"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WikiDraftApiTests {
    private static final String DRAFTS = "/api/v1/wiki/drafts";
    private final UUID owner = UUID.randomUUID();
    private final UUID book = UUID.randomUUID();
    private final UUID admin = UUID.randomUUID();

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired WikiStore store;
    @MockitoBean WikiBookAccess books;
    @MockitoBean KakaoLinkAccess consent;
    @MockitoBean PrivateImageStorage privateImages;

    @BeforeEach
    void fixtures() {
        var now = at(Instant.now());
        db.update("""
                INSERT INTO book_edition(book_id,book_type,title,source,source_item_id,total_units)
                VALUES (?,'WEB_NOVEL','Wiki API fixture','WIKI_TEST',?,100)
                """, id(book), id(book));
        db.update("""
                INSERT INTO member(member_id,nickname,nickname_key,phone_number,created_at,updated_at)
                VALUES (?,?,?,?,?,?)
                """, id(owner), owner.toString().substring(0, 12), owner.toString().substring(0, 12), "+821012345678", now, now);
        db.update("""
                INSERT INTO member(member_id,nickname,nickname_key,phone_number,role,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?)
                """, id(admin), admin.toString().substring(0, 12), admin.toString().substring(0, 12),
                "+821012345678", "ADMIN", now, now);
        when(books.find(book)).thenReturn(Optional.of(new WikiBookAccess.Edition(WikiBookAccess.Unit.EPISODE, 100)));
        when(books.currentPosition(owner, book))
                .thenReturn(Optional.of(new WikiBookAccess.Position(WikiBookAccess.Unit.EPISODE, 40)));
    }

    @Test
    void onlyOwnerCanEditAndEveryWriteUsesTheDraftRevision() throws Exception {
        String initial = json.writeValueAsString(Map.of("bookId", book, "mode", "CREATE", "position", position(30)));
        mvc.perform(post(DRAFTS).contentType("application/json").content(initial)).andExpect(status().isUnauthorized());
        var created = mvc.perform(post(DRAFTS).with(member(owner)).contentType("application/json").content(initial))
                .andExpect(status().isCreated()).andReturn();
        String path = DRAFTS + "/" + data(created).path("draftId").asString();
        String tag = created.getResponse().getHeader("ETag");
        mvc.perform(get(path).with(member(UUID.randomUUID()))).andExpect(status().isNotFound());

        String input = json.writeValueAsString(Map.of("firstRevealAt", position(20), "profile", profile(20, "하린")));
        mvc.perform(post(path + "/characters").with(member(owner)).contentType("application/json").content(input))
                .andExpect(status().is(428));
        var added = mvc.perform(post(path + "/characters").with(member(owner)).header("If-Match", tag)
                        .contentType("application/json").content(input))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.profiles[0].name").value("하린")).andReturn();
        String entityId = data(added).path("entityId").asString();
        mvc.perform(post(path + "/characters").with(member(owner)).header("If-Match", tag)
                        .contentType("application/json").content(input)).andExpect(status().isPreconditionFailed());

        String fresh = added.getResponse().getHeader("ETag");
        mvc.perform(patch(path).with(member(owner)).header("If-Match", tag).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("position", position(30)))))
                .andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.error.details[0].field").value("If-Match"))
                .andExpect(jsonPath("$.error.details[0].reason").value("VERSION_MISMATCH"));
        mvc.perform(patch(path).with(member(owner)).header("If-Match", fresh).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("position", position(19)))))
                .andExpect(status().is(422)).andExpect(jsonPath("$.error.code").value("DRAFT_POSITION_CONFLICT"))
                .andExpect(jsonPath("$.error.details[0].ids[0]").value(entityId));
        var changed = mvc.perform(post(path + "/characters/" + entityId + "/profiles").with(member(owner))
                        .header("If-Match", fresh).contentType("application/json")
                        .content(json.writeValueAsString(profile(25, "하린 관장"))))
                .andExpect(status().isCreated()).andReturn();
        mvc.perform(get("/api/v1/me/wiki/drafts").with(member(owner)).param("bookId", book.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].revision").value(2));
        mvc.perform(delete(path).with(member(owner)).header("If-Match", changed.getResponse().getHeader("ETag")))
                .andExpect(status().isNoContent());
        mvc.perform(get(path).with(member(owner))).andExpect(status().isNotFound());
    }

    @Test
    void updateCopiesTheRequestedVersionWithoutFutureProfilesOrPublicIds() throws Exception {
        UUID wiki = UUID.randomUUID();
        UUID character = UUID.randomUUID();
        store.insertWiki(wiki, book);
        var first = json.valueToTree(profile(10, "공개 이름"));
        var future = json.valueToTree(profile(35, "미래 이름"));
        var content = json.writeValueAsString(Map.of("characters", List.of(Map.of(
                "entityId", character, "kind", "CHARACTER", "firstRevealAt", position(10),
                "profiles", List.of(first, future), "entries", List.of()))));
        store.insertVersion(new WikiStore.PublishedVersion(wiki, book, 1, content, Instant.now()));
        store.insertVersion(new WikiStore.PublishedVersion(wiki, book, 2, "{}", Instant.now()));

        var result = mvc.perform(post(DRAFTS).with(member(owner)).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("bookId", book, "mode", "UPDATE", "position", position(20),
                                "wikiId", wiki, "baseWikiVersion", 1))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.baseWikiVersion").value(1))
                .andExpect(jsonPath("$.data.characters[0].profiles.length()").value(1))
                .andExpect(jsonPath("$.data.characters[0].profiles[0].name").value("공개 이름")).andReturn();
        assertThat(data(result).path("characters").get(0).path("entityId").asString()).isNotEqualTo(character.toString());
        String path = DRAFTS + "/" + data(result).path("draftId").asString();
        String copied = data(result).path("characters").get(0).path("entityId").asString();
        UUID submitKey = UUID.randomUUID();
        String submission = data(submit(path, tag(result), submitKey)).path("submissionId").asString();
        when(books.currentPosition(owner, book))
                .thenReturn(Optional.of(new WikiBookAccess.Position(WikiBookAccess.Unit.EPISODE, 5)));
        mvc.perform(get(path).with(member(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.characters").isEmpty());
        mvc.perform(get(path + "/characters/" + copied).with(member(owner))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/wiki/submissions/" + submission).with(member(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.snapshot.characters").isEmpty());
        mvc.perform(post(path + "/submissions").with(member(owner)).header("If-Match", tag(result))
                        .header("Idempotency-Key", submitKey))
                .andExpect(status().is(422)).andExpect(jsonPath("$.error.code").value("POSITION_EXCEEDS_CURRENT"));
    }

    @Test
    void updateApprovalUsesTheCurrentVersionAndPublishesBothListsAtTheNextVersion() throws Exception {
        UUID wiki = UUID.randomUUID();
        UUID character = UUID.randomUUID();
        UUID organization = UUID.randomUUID();
        store.insertWiki(wiki, book);
        var first = Map.of(
                "characters", List.of(Map.of("entityId", character, "kind", "CHARACTER", "firstRevealAt", position(10),
                        "profiles", List.of(Map.of("profileId", UUID.randomUUID(), "name", "하린", "revealAt", position(10))))),
                "organizations", List.of(Map.of("entityId", organization, "kind", "ORGANIZATION", "firstRevealAt", position(10),
                        "profiles", List.of(Map.of("profileId", UUID.randomUUID(), "name", "도서관", "revealAt", position(10))))));
        store.insertVersion(new WikiStore.PublishedVersion(wiki, book, 1, json.writeValueAsString(first), Instant.now()));

        var draft = postJson(DRAFTS, owner, null, Map.of("bookId", book, "mode", "UPDATE", "position", position(30),
                "wikiId", wiki, "baseWikiVersion", 1));
        String path = DRAFTS + "/" + data(draft).path("draftId").asString();
        var updated = postJson(path + "/characters", owner, tag(draft),
                Map.of("firstRevealAt", position(20), "profile", profile(20, "나린")));
        var submission = submit(path, tag(updated), UUID.randomUUID());
        String review = "/api/v1/admin/wiki/submissions/" + data(submission).path("submissionId").asString();
        String reviewTag = tag(mvc.perform(get(review).with(member(admin))).andExpect(status().isOk()).andReturn());
        mvc.perform(post(review + "/approve").with(member(admin)).header("If-Match", reviewTag)
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("rewardAmount", 0, "rewardReason", "검수 완료", "expectedWikiVersion", 2))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("WIKI_VERSION_CONFLICT"));
        mvc.perform(post(review + "/approve").with(member(admin)).header("If-Match", reviewTag)
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("rewardAmount", 0, "rewardReason", "검수 완료", "expectedWikiVersion", 1))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.publishedWikiVersion").value(2));

        String wikiPath = "/api/v1/books/" + book + "/wiki";
        mvc.perform(get(wikiPath + "/characters").with(member(owner)).param("positionValue", "30"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.wikiVersion").value(2))
                .andExpect(jsonPath("$.data.items.length()").value(2));
        mvc.perform(get(wikiPath + "/organizations").with(member(owner)).param("positionValue", "30"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.wikiVersion").value(2))
                .andExpect(jsonPath("$.data.items[0].entityId").value(organization.toString()));
        mvc.perform(get(wikiPath + "/characters").with(member(owner)).param("positionValue", "30")
                        .param("cursor", "1:" + character))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));
    }

    @Test
    void zeroRewardApprovalPublishesOnceAndHidesFutureRelationsAndImages() throws Exception {
        var objects = new java.util.HashMap<String, byte[]>();
        when(privateImages.enabled()).thenReturn(true);
        org.mockito.Mockito.doAnswer(call -> {
            objects.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(privateImages).put(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(byte[].class));
        when(privateImages.get(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call -> objects.get(call.getArgument(0)));
        String publicPath = "/api/v1/books/" + book + "/wiki";
        mvc.perform(get(publicPath).with(member(owner))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.exists").value(false));
        var draft = postJson(DRAFTS, owner, null, Map.of("bookId", book, "mode", "CREATE", "position", position(35)));
        String path = DRAFTS + "/" + data(draft).path("draftId").asString();
        for (var bad : List.of(Map.of("age", -1), Map.of("age", 2.5), Map.of("importance", 0), Map.of("importance", 6))) {
            var invalid = new java.util.HashMap<>(profile(10, "검증 대상"));
            invalid.putAll(bad);
            mvc.perform(post(path + "/characters").with(member(owner)).header("If-Match", tag(draft))
                            .contentType("application/json").content(json.writeValueAsString(
                                    Map.of("firstRevealAt", position(10), "profile", invalid))))
                    .andExpect(status().is(422)).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.error.details[0].field").value(bad.keySet().iterator().next()));
        }
        var first = postJson(path + "/characters", owner, tag(draft),
                Map.of("firstRevealAt", position(10), "profile", ranked(10, "하린", 20, 5)));
        mvc.perform(post(path + "/organizations").with(member(owner)).header("If-Match", tag(first))
                        .contentType("application/json").content(json.writeValueAsString(
                                Map.of("firstRevealAt", position(10), "profile", ranked(10, "단체", 20, 3)))))
                .andExpect(status().is(422)).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        var organization = postJson(path + "/organizations", owner, tag(first),
                Map.of("firstRevealAt", position(10), "profile", profile(10, "도서관")));
        byte[] png;
        try (var bytes = new java.io.ByteArrayOutputStream()) {
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB),
                    "png", bytes);
            png = bytes.toByteArray();
        }
        mvc.perform(multipart(path + "/assets").file("file", png).with(member(owner))
                        .header("If-Match", tag(first)))
                .andExpect(status().isPreconditionFailed()).andExpect(jsonPath("$.error.code").value("VERSION_MISMATCH"));
        var currentDraft = mvc.perform(get(path).with(member(owner)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", tag(organization)))
                .andExpect(header().string("Cache-Control", "no-store, no-transform")).andReturn();
        mvc.perform(multipart(path + "/assets").file("file", png).with(member(owner))
                        .header("If-Match", "W/" + tag(currentDraft)))
                .andExpect(status().isPreconditionFailed()).andExpect(jsonPath("$.error.code").value("VERSION_MISMATCH"));
        var upload = mvc.perform(multipart(path + "/assets").file("file", png).with(member(owner))
                        .header("If-Match", tag(currentDraft)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store, no-transform")).andReturn();
        String asset = data(upload).path("assetId").asString();
        String key = db.queryForObject("SELECT r2_key FROM wiki_asset WHERE asset_id=? AND image_bytes IS NULL",
                String.class, id(UUID.fromString(asset)));
        assertThat(key).startsWith("private/wiki/").endsWith(".bin");
        String assetPath = "/api/v1/wiki/assets/" + asset;
        String entity = data(first).path("entityId").asString();
        var lateProfile = postJson(path + "/characters/" + entity + "/profiles", owner, tag(upload),
                Map.of("name", "하린 관장", "description", "추가 정보", "revealAt", position(30), "imageAssetId", asset,
                        "age", 40, "importance", 1));
        var earlierName = postJson(path + "/characters", owner, tag(lateProfile),
                Map.of("firstRevealAt", position(11), "profile", ranked(11, "가람", 30, 2)));
        var laterCharacter = postJson(path + "/characters", owner, tag(earlierName),
                Map.of("firstRevealAt", position(25), "profile", profile(25, "나린")));
        String organizationId = data(organization).path("entityId").asString();
        var relation = postJson(path + "/relations", owner, tag(laterCharacter),
                Map.of("from", Map.of("type", "CHARACTER", "id", entity), "to",
                        Map.of("type", "ORGANIZATION", "id", data(organization).path("entityId").asString()),
                        "type", "AFFILIATION", "description", "가입", "revealAt", position(15),
                        "sourcePosition", position(15), "events", List.of(Map.of("kind", "END",
                                "description", "탈퇴", "revealAt", position(32), "sourcePosition", position(32)))));
        var laterOrganization = postJson(path + "/organizations", owner, tag(relation),
                Map.of("firstRevealAt", position(22), "profile", profile(22, "왕국")));
        String kingdomId = data(laterOrganization).path("entityId").asString();
        String garamId = data(earlierName).path("entityId").asString();
        var secondAffiliation = postJson(path + "/relations", owner, tag(laterOrganization),
                affiliation(entity, kingdomId, 22, 32));
        var thirdAffiliation = postJson(path + "/relations", owner, tag(secondAffiliation),
                affiliation(garamId, kingdomId, 22, 32));
        mvc.perform(get(assetPath).with(member(UUID.randomUUID()))).andExpect(status().isNotFound());
        mvc.perform(get(assetPath).with(member(owner))).andExpect(status().isOk());
        UUID submitKey = UUID.randomUUID();
        var submission = submit(path, tag(thirdAffiliation), submitKey);
        assertThat(data(submit(path, tag(thirdAffiliation), submitKey)).path("submissionId"))
                .isEqualTo(data(submission).path("submissionId"));
        mvc.perform(delete(path).with(member(owner)).header("If-Match", tag(thirdAffiliation)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("DRAFT_NOT_EDITABLE"));
        String reviewId = data(submission).path("submissionId").asString();
        String review = "/api/v1/admin/wiki/submissions/" + reviewId;
        mvc.perform(get(review).with(member(owner))).andExpect(status().isForbidden());
        String reviewTag = tag(mvc.perform(get(review).with(member(admin))).andExpect(status().isOk()).andReturn());
        UUID approvalKey = UUID.randomUUID();
        String body = json.writeValueAsString(Map.of("rewardAmount", 0, "rewardReason", "검수 완료", "expectedWikiVersion", 0));
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(review + "/approve").with(member(admin)).header("If-Match", reviewTag)
                            .header("Idempotency-Key", approvalKey).contentType("application/json").content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.publishedWikiVersion").value(1));
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM wiki_version v JOIN wiki w ON v.wiki_id=w.wiki_id WHERE w.book_id=?",
                Integer.class, id(book))).isOne();
        mvc.perform(get(publicPath + "/relations").with(member(owner)).param("positionValue", "20"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].type").value("AFFILIATION"));
        mvc.perform(get(publicPath + "/relations").with(member(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        String characters = publicPath + "/characters";
        var firstPage = mvc.perform(get(characters).with(member(owner)).param("positionValue", "20")
                        .param("sort", "NAME").param("limit", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].name").value("가람"))
                .andExpect(jsonPath("$.data.items[0].affiliations").isEmpty()).andReturn();
        String cursor = data(firstPage).path("nextCursor").asString();
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "20")
                        .param("sort", "NAME").param("limit", "1").param("cursor", cursor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].name").value("하린"))
                .andExpect(jsonPath("$.data.items[0].affiliations[0].organizationId").value(organizationId))
                .andExpect(jsonPath("$.data.items[0].affiliations[0].name").value("도서관"))
                .andExpect(jsonPath("$.data.hasNext").value(false));
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "20").param("cursor", cursor))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "14").param("organizationId", organizationId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "20").param("organizationId", organizationId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].entityId").value(entity));
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "33").param("organizationId", organizationId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        var affiliationPage = mvc.perform(get(characters).with(member(owner)).param("positionValue", "30")
                        .param("sort", "AFFILIATION").param("limit", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].entityId").value(entity))
                .andExpect(jsonPath("$.data.items[0].affiliations.length()").value(2)).andReturn();
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "30").param("sort", "AFFILIATION")
                        .param("cursor", data(affiliationPage).path("nextCursor").asString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].entityId").value(garamId))
                .andExpect(jsonPath("$.data.items[1].affiliations").isEmpty());
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "30").param("sort", "AFFILIATION_DESC"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].entityId").value(garamId))
                .andExpect(jsonPath("$.data.items[1].entityId").value(entity))
                .andExpect(jsonPath("$.data.items[2].affiliations").isEmpty());
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "20").param("sort", "AFFILIATION_DESC"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].entityId").value(entity))
                .andExpect(jsonPath("$.data.items[1].affiliations").isEmpty());
        var agePage = mvc.perform(get(characters).with(member(owner)).param("positionValue", "20")
                        .param("sort", "AGE").param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].name").value("하린"))
                .andExpect(jsonPath("$.data.items[0].age").value(20))
                .andExpect(jsonPath("$.data.items[0].importance").value(5)).andReturn();
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "20").param("sort", "AGE")
                        .param("cursor", data(agePage).path("nextCursor").asString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].name").value("가람"));
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "20").param("sort", "IMPORTANCE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].name").value("하린"));
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "33").param("sort", "IMPORTANCE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].name").value("가람"))
                .andExpect(jsonPath("$.data.items[1].importance").value(1))
                .andExpect(jsonPath("$.data.items[2].importance").value(org.hamcrest.Matchers.nullValue()));
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "33").param("sort", "AGE_DESC"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].age").value(40))
                .andExpect(jsonPath("$.data.items[2].age").value(org.hamcrest.Matchers.nullValue()));
        mvc.perform(get(characters).with(member(owner)).param("positionValue", "33").param("sort", "FIRST_APPEARANCE_DESC"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].name").value("나린"))
                .andExpect(jsonPath("$.data.items[0].firstRevealAt.value").value(25));

        UUID reader = UUID.randomUUID();
        when(books.currentPosition(reader, book))
                .thenReturn(Optional.of(new WikiBookAccess.Position(WikiBookAccess.Unit.EPISODE, 20)));
        mvc.perform(get(assetPath).with(member(owner)).param("positionValue", "20")).andExpect(status().isNotFound());
        mvc.perform(get(assetPath).with(member(reader))).andExpect(status().isNotFound());
        when(books.currentPosition(reader, book))
                .thenReturn(Optional.of(new WikiBookAccess.Position(WikiBookAccess.Unit.EPISODE, 35)));
        mvc.perform(get(assetPath).with(member(reader))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/me/wiki/review-summary").with(member(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.approved").value(1));
    }

    @Test
    void createsOneRevisionDraftAndAllowsResubmittingWithoutEditingOriginal() throws Exception {
        var draft = postJson(DRAFTS, owner, null, Map.of("bookId", book, "mode", "CREATE", "position", position(30)));
        String path = DRAFTS + "/" + data(draft).path("draftId").asString();
        var character = postJson(path + "/characters", owner, tag(draft),
                Map.of("firstRevealAt", position(20), "profile", profile(20, "하린")));
        var submission = submit(path, tag(character), UUID.randomUUID());
        String parent = data(submission).path("submissionId").asString();
        String adminPath = "/api/v1/admin/wiki/submissions/" + parent;
        var review = mvc.perform(get(adminPath).with(member(admin))).andExpect(status().isOk()).andReturn();
        mvc.perform(get(adminPath + "/diff").with(member(admin))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.baseVersion").hasJsonPath())
                .andExpect(jsonPath("$.data.baseWikiVersion").doesNotHaveJsonPath());
        mvc.perform(post(adminPath + "/request-changes").with(member(admin)).header("If-Match", tag(review))
                        .header("Idempotency-Key", UUID.randomUUID()).contentType("application/json")
                        .content(json.writeValueAsString(Map.of("comment", "설명 보완"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("CHANGES_REQUESTED"));
        String revision = "/api/v1/wiki/submissions/" + parent + "/revision-drafts";
        var created = mvc.perform(post(revision).with(member(owner))).andExpect(status().isCreated()).andReturn();
        var replay = mvc.perform(post(revision).with(member(owner))).andExpect(status().isOk()).andReturn();
        assertThat(data(created).path("draftId")).isEqualTo(data(replay).path("draftId"));
        var resubmitted = submit(DRAFTS + "/" + data(created).path("draftId").asString(), tag(created), UUID.randomUUID());
        assertThat(data(resubmitted).path("parentSubmissionId").asString()).isEqualTo(parent);
        var replacement = mvc.perform(post(revision).with(member(owner))).andExpect(status().isCreated()).andReturn();
        assertThat(data(replacement).path("draftId")).isNotEqualTo(data(created).path("draftId"));
    }

    private MvcResult postJson(String path, UUID actor, String tag, Object body) throws Exception {
        var request = post(path).with(member(actor)).contentType("application/json").content(json.writeValueAsString(body));
        if (tag != null) request.header("If-Match", tag);
        return mvc.perform(request).andExpect(status().isCreated()).andReturn();
    }

    private MvcResult submit(String path, String tag, UUID key) throws Exception {
        return mvc.perform(post(path + "/submissions").with(member(owner)).header("If-Match", tag)
                        .header("Idempotency-Key", key))
                .andExpect(status().isCreated()).andReturn();
    }

    private static String tag(MvcResult result) {
        return result.getResponse().getHeader("ETag");
    }

    private static Map<String, Object> position(int value) {
        return Map.of("unit", "EPISODE", "value", value);
    }

    private static Map<String, Object> profile(int at, String name) {
        return Map.of("name", name, "description", "", "revealAt", position(at));
    }

    private static Map<String, Object> ranked(int at, String name, int age, int importance) {
        return Map.of("name", name, "description", "", "revealAt", position(at), "age", age, "importance", importance);
    }

    private static Map<String, Object> affiliation(String character, String organization, int from, int to) {
        return Map.of("from", Map.of("type", "CHARACTER", "id", character),
                "to", Map.of("type", "ORGANIZATION", "id", organization), "type", "AFFILIATION",
                "description", "", "revealAt", position(from), "sourcePosition", position(from),
                "events", List.of(Map.of("kind", "END", "description", "", "revealAt", position(to),
                        "sourcePosition", position(to))));
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor member(UUID id) {
        return jwt().jwt(token -> token.subject(id.toString()).claim("sid", UUID.randomUUID().toString()));
    }

    private JsonNode data(MvcResult result) {
        return json.readTree(result.getResponse().getContentAsByteArray()).path("data");
    }
}
