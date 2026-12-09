package dev.reviewbot.llm;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A named JSON schema for structured model output. Schemas should be "strict-compatible": every object lists all its
 * properties in {@code required} and sets {@code additionalProperties: false}; optional values use a {@code null} type.
 */
public record JsonSchema(String name, String description, JsonNode schema) {}
