package dev.reviewbot.bitbucket;

import com.fasterxml.jackson.databind.JsonNode;

/** A pull-request comment. {@code inlinePath} is null for general comments. */
public record PrComment(long id, String raw, String inlinePath, Integer inlineTo, boolean deleted, Long parentId) {

    public static PrComment fromJson(JsonNode c) {
        JsonNode inline = c.path("inline");
        return new PrComment(
                c.path("id").asLong(),
                c.path("content").path("raw").asText(""),
                inline.isMissingNode() || inline.isNull() ? null : inline.path("path").asText(null),
                inline.path("to").isNumber() ? inline.path("to").asInt() : null,
                c.path("deleted").asBoolean(false),
                c.path("parent").path("id").isNumber() ? c.path("parent").path("id").asLong() : null);
    }
}
