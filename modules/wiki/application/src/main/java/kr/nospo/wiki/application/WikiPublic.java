package kr.nospo.wiki.application;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.UUID;
import java.text.Collator;
import java.util.Base64;

import kr.nospo.support.ApiException;
import kr.nospo.support.Secrets;
import kr.nospo.wiki.application.WikiBookAccess.Position;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static kr.nospo.wiki.application.WikiDrafts.*;

@Service
public class WikiPublic {
    private final WikiStore store;
    private final WikiDrafts drafts;
    private final ObjectMapper json;
    private final Secrets secrets;

    public WikiPublic(WikiStore store, WikiDrafts drafts, ObjectMapper json, Secrets secrets) {
        this.store = store;
        this.drafts = drafts;
        this.json = json;
        this.secrets = secrets;
    }

    public record Snapshot(UUID wikiId, int version, Position position, JsonNode content) {}
    public record Info(boolean exists, UUID wikiId, Integer version, Position appliedPosition) {}
    public record Page(List<JsonNode> items, String nextCursor, boolean hasNext, Position appliedPosition, int wikiVersion) {}
    public enum EntitySort {
        ID, NAME, NAME_DESC, AFFILIATION, AFFILIATION_DESC, AGE, AGE_DESC, IMPORTANCE, IMPORTANCE_ASC,
        FIRST_APPEARANCE, FIRST_APPEARANCE_DESC
    }

    public Info info(UUID member, UUID book, Integer value) {
        Position position = resolve(member, book, value);
        var latest = store.latestVersion(book).orElse(null);
        return latest == null ? new Info(false, null, null, position)
                : new Info(true, latest.wikiId(), latest.version(), position);
    }

    public Snapshot snapshot(UUID book, Position position) {
        return findSnapshot(book, position).orElseThrow(WikiDrafts::missing);
    }

    public java.util.Optional<Snapshot> findSnapshot(UUID book, Position position) {
        return store.latestVersion(book).map(version -> visibleSnapshot(version, position));
    }

    private Snapshot visibleSnapshot(WikiStore.PublishedVersion version, Position position) {
        var content = drafts.snapshot(version.snapshot());
        drafts.restrictCopy(content, position);
        var relations = snapshotArray(content, "relations");
        for (int i = relations.size() - 1; i >= 0; i--) {
            var relation = (ObjectNode) relations.get(i);
            var events = new ArrayList<JsonNode>();
            relation.path("events").forEach(events::add);
            events.sort(Comparator.comparingInt(event -> drafts.position(event.path("revealAt")).value()));
            for (var event : events) {
                if ("END".equals(event.path("kind").asString())) {
                    relations.remove(i);
                    break;
                }
                for (String key : List.of("type", "description", "sourcePosition"))
                    if (event.hasNonNull(key)) relation.set(key, event.get(key));
            }
            relation.remove("events");
        }
        for (String kind : List.of("characters", "organizations")) {
            for (var entity : content.path(kind)) {
                JsonNode latest = null;
                for (var profile : entity.path("profiles"))
                    if (latest == null || drafts.position(profile.path("revealAt")).value()
                            > drafts.position(latest.path("revealAt")).value()) latest = profile;
                var profiles = snapshotArray((ObjectNode) entity, "profiles");
                profiles.removeAll();
                if (latest != null) profiles.add(latest);
            }
        }
        return new Snapshot(version.wikiId(), version.version(), position, content);
    }

    public Page list(UUID member, UUID book, Integer value, String kind, UUID organization, EntitySort sort,
                     String cursor, int limit) {
        WikiReviews.validateLimit(limit);
        var snapshot = snapshot(book, resolve(member, book, value));
        var affiliations = "characters".equals(kind) ? visibleAffiliations(snapshot)
                : Map.<String, Map<String, String>>of();
        var rows = new ArrayList<JsonNode>();
        for (var entity : snapshot.content().path(kind)) {
            String id = entity.path("entityId").asString();
            var groups = affiliations.getOrDefault(id, Map.of());
            if (organization != null && !groups.containsKey(organization.toString())) continue;
            var row = summary(entity, snapshot.position());
            var output = row.putArray("affiliations");
            groups.forEach((groupId, name) -> output.addObject().put("organizationId", groupId).put("name", name));
            rows.add(row);
        }
        rows.sort(entityOrder(sort));
        String scope = "wiki:entities:v1:" + member + ":" + book + ":" + snapshot.version() + ":"
                + snapshot.position().unit() + ":" + snapshot.position().value() + ":" + kind + ":" + organization + ":" + sort;
        int start = entityPageStart(rows, scope, cursor, sort, snapshot.version());
        int end = Math.min(rows.size(), start + limit);
        var items = List.copyOf(rows.subList(start, end));
        boolean more = end < rows.size();
        return new Page(items, more ? entityCursor(scope, items.getLast().path("entityId").asString()) : null,
                more, snapshot.position(), snapshot.version());
    }

    private static Comparator<JsonNode> entityOrder(EntitySort sort) {
        Comparator<JsonNode> byId = Comparator.comparing(row -> row.path("entityId").asString());
        return switch (sort) {
            case ID -> byId;
            case NAME, NAME_DESC -> {
                var names = koreanNames();
                Comparator<JsonNode> byName = Comparator.comparing(row -> row.path("name").asString(), names);
                yield (sort == EntitySort.NAME_DESC ? byName.reversed() : byName).thenComparing(byId);
            }
            case AFFILIATION, AFFILIATION_DESC -> {
                Comparator<String> names = koreanNames();
                var order = sort == EntitySort.AFFILIATION_DESC ? names.reversed() : names;
                yield Comparator.comparing((JsonNode row) -> firstAffiliationName(row, names),
                        Comparator.nullsLast(order)).thenComparing(byId);
            }
            case AGE, AGE_DESC -> numberOrder("age", sort == EntitySort.AGE_DESC).thenComparing(byId);
            case IMPORTANCE, IMPORTANCE_ASC ->
                numberOrder("importance", sort == EntitySort.IMPORTANCE).thenComparing(byId);
            case FIRST_APPEARANCE, FIRST_APPEARANCE_DESC -> {
                Comparator<JsonNode> first = Comparator.comparingInt(row -> row.path("firstRevealAt").path("value").asInt());
                yield (sort == EntitySort.FIRST_APPEARANCE_DESC ? first.reversed() : first).thenComparing(byId);
            }
        };
    }

    private static Comparator<String> koreanNames() {
        var collator = Collator.getInstance(Locale.KOREAN);
        collator.setStrength(Collator.SECONDARY);
        return collator::compare;
    }

    private static String firstAffiliationName(JsonNode row, Comparator<String> names) {
        String first = null;
        for (var affiliation : row.path("affiliations")) {
            String name = affiliation.path("name").asString();
            if (!name.isBlank() && (first == null || names.compare(name, first) < 0)) first = name;
        }
        return first;
    }

    private static Comparator<JsonNode> numberOrder(String field, boolean descending) {
        Comparator<Integer> values = descending ? Comparator.reverseOrder() : Comparator.naturalOrder();
        return Comparator.comparing(row -> {
            var value = row.path(field);
            return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : null;
        }, Comparator.nullsLast(values));
    }

    private String entityCursor(String scope, String entityId) {
        String signature = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(secrets.fingerprint(scope + ":" + entityId));
        return "e1:" + entityId + ":" + signature;
    }

    private int entityPageStart(List<JsonNode> rows, String scope, String cursor, EntitySort sort, int version) {
        if (cursor == null) return 0;
        if (cursor.length() > 100) throw new ApiException(400, "INVALID_CURSOR");
        String[] parts = cursor.split(":", -1);
        String after = parts.length > 1 ? parts[1] : "";
        if (parts.length == 3 && cursor.equals(entityCursor(scope, after))) {
            for (int i = 0; i < rows.size(); i++) {
                if (after.equals(rows.get(i).path("entityId").asString())) return i + 1;
            }
        }
        // Existing version:UUID cursors remain valid for the original ID order only.
        if (parts.length == 2 && sort == EntitySort.ID && Integer.toString(version).equals(parts[0])) {
            try {
                if (UUID.fromString(after).toString().equals(after)) {
                    int index = 0;
                    while (index < rows.size() && rows.get(index).path("entityId").asString().compareTo(after) <= 0) index++;
                    return index;
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        throw new ApiException(400, "INVALID_CURSOR");
    }

    private static Map<String, Map<String, String>> visibleAffiliations(Snapshot snapshot) {
        var result = new HashMap<String, Map<String, String>>();
        var nodes = entitiesById(snapshot);
        for (var relation : snapshot.content().path("relations")) {
            if (!"AFFILIATION".equals(relation.path("type").asString())) continue;
            var from = relation.path("from");
            var to = relation.path("to");
            if (!"CHARACTER".equals(from.path("type").asString()) || !"ORGANIZATION".equals(to.path("type").asString()))
                continue;
            String groupId = to.path("id").asString();
            var group = nodes.get(groupId);
            if (group != null && nodes.containsKey(from.path("id").asString())) {
                result.computeIfAbsent(from.path("id").asString(), ignored -> new TreeMap<>())
                        .put(groupId, group.path("profiles").path(0).path("name").asString());
            }
        }
        return result;
    }

    public JsonNode entity(UUID member, UUID book, Integer value, String kind, UUID id) {
        var snapshot = snapshot(book, resolve(member, book, value));
        var entity = lookup(snapshot.content().path(kind), "entityId", id);
        var result = summary(entity, snapshot.position());
        result.set("profiles", entity.path("profiles"));
        result.set("entries", entity.path("entries"));
        result.set("appliedPosition", json.valueToTree(snapshot.position()));
        result.put("wikiVersion", snapshot.version());
        var nodes = entitiesById(snapshot);
        var relations = result.putArray("relations");
        var affiliations = result.putArray("characters".equals(kind) ? "affiliations" : "members");
        for (var relation : snapshot.content().path("relations")) {
            boolean forward = id.toString().equals(relation.path("from").path("id").asString());
            boolean reverse = id.toString().equals(relation.path("to").path("id").asString());
            if (forward || reverse) relations.add(visibleRelation(nodes, relation));
            if ("AFFILIATION".equals(relation.path("type").asString())
                    && ("characters".equals(kind) ? forward : reverse))
                affiliations.add(visibleRelation(nodes, relation));
        }
        return result;
    }

    public Page relations(UUID member, UUID book, Integer value, String type, String entityType, UUID entityId,
                          String direction, String cursor, int limit) {
        if (direction != null && !List.of("IN", "OUT", "BOTH").contains(direction)) throw invalid();
        if (type != null && !WikiEntities.RELATION_TYPES.contains(type)) throw invalid();
        if (entityType != null && !List.of("CHARACTER", "ORGANIZATION").contains(entityType)) throw invalid();
        var snapshot = snapshot(book, resolve(member, book, value));
        var rows = new ArrayList<JsonNode>();
        var nodes = entitiesById(snapshot);
        for (var relation : snapshot.content().path("relations")) {
            if (type != null && !type.equals(relation.path("type").asString())) continue;
            if (entityId != null || entityType != null) {
                boolean outgoing = endpoint(relation.path("from"), entityType, entityId);
                boolean incoming = endpoint(relation.path("to"), entityType, entityId);
                if (!(outgoing && !"IN".equals(direction) || incoming && !"OUT".equals(direction))) continue;
            }
            rows.add(visibleRelation(nodes, relation));
        }
        return page(snapshot, rows, "relationId", cursor, limit);
    }

    public Position current(UUID member, UUID book) { return resolve(member, book, null); }

    public WikiBookAccess.Edition edition(UUID book) {
        return drafts.bookAccess().find(book).orElseThrow(WikiDrafts::missing);
    }

    boolean assetVisible(UUID member, UUID book, UUID asset, Integer value) {
        var snapshot = snapshot(book, resolve(member, book, value));
        for (String kind : List.of("characters", "organizations"))
            for (var entity : snapshot.content().path(kind))
                for (var profile : entity.path("profiles"))
                    if (asset.toString().equals(profile.path("imageAssetId").asString())) return true;
        return false;
    }

    private Page page(Snapshot snapshot, List<JsonNode> rows, String key, String cursor, int limit) {
        WikiReviews.validateLimit(limit);
        UUID after = null;
        if (cursor != null) {
            try {
                String[] parts = cursor.split(":", -1);
                if (parts.length != 2 || Integer.parseInt(parts[0]) != snapshot.version()) throw new IllegalArgumentException();
                after = UUID.fromString(parts[1]);
            } catch (IllegalArgumentException error) {
                throw new kr.nospo.support.ApiException(400, "INVALID_CURSOR");
            }
        }
        String afterId = after == null ? "" : after.toString();
        rows.sort(Comparator.comparing(row -> row.path(key).asString()));
        var selected = rows.stream().filter(row -> row.path(key).asString().compareTo(afterId) > 0)
                .limit(limit + 1L).toList();
        boolean more = selected.size() > limit;
        var items = selected.subList(0, Math.min(selected.size(), limit));
        String next = more ? snapshot.version() + ":" + items.getLast().path(key).asString() : null;
        return new Page(items, next, more, snapshot.position(), snapshot.version());
    }

    private ObjectNode summary(JsonNode entity, Position position) {
        var profile = entity.path("profiles").path(0);
        var node = json.createObjectNode().put("entityId", entity.path("entityId").asString());
        for (String key : List.of("name", "description")) node.set(key, profile.has(key) ? profile.get(key) : json.nullNode());
        node.set("firstRevealAt", entity.path("firstRevealAt"));
        if ("CHARACTER".equals(entity.path("kind").asString())) {
            for (String key : List.of("age", "importance"))
                node.set(key, profile.has(key) ? profile.get(key) : json.nullNode());
        }
        if (profile.hasNonNull("imageAssetId")) node.put("imageUrl", "/api/v1/wiki/assets/" + profile.path("imageAssetId").asString()
                + "?positionValue=" + position.value());
        else node.putNull("imageUrl");
        return node;
    }

    private ObjectNode visibleRelation(Map<String, JsonNode> nodes, JsonNode relation) {
        var result = json.createObjectNode().put("relationId", relation.path("relationId").asString())
                .put("type", relation.path("type").asString());
        result.set("description", relation.get("description"));
        for (String end : List.of("from", "to")) {
            var target = relation.path(end);
            var entity = nodes.get(target.path("id").asString());
            var endpoint = result.putObject(end).put("type", target.path("type").asString())
                    .put("id", target.path("id").asString());
            endpoint.set("name", entity.path("profiles").path(0).path("name"));
        }
        return result;
    }

    private static Map<String, JsonNode> entitiesById(Snapshot snapshot) {
        var nodes = new HashMap<String, JsonNode>();
        for (String kind : List.of("characters", "organizations"))
            for (var entity : snapshot.content().path(kind)) nodes.put(entity.path("entityId").asString(), entity);
        return nodes;
    }

    private Position resolve(UUID member, UUID book, Integer value) {
        var scope = drafts.scope();
        if (value == null) return scope.resolve(member, book, null);
        var edition = edition(book);
        return scope.resolve(member, book, new Position(edition.positionUnit(), value));
    }

    private static boolean endpoint(JsonNode target, String type, UUID id) {
        return (type == null || type.equals(target.path("type").asString()))
                && (id == null || id.toString().equals(target.path("id").asString()));
    }

}
