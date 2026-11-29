package example.guardrails;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Validates a document against the subset of JSON Schema that docs/review-result.schema.json uses
 * and shared-engineering-policies/schemas/ use (type, required, properties, additionalProperties as
 * false or a schema, items, enum, minimum). Reading the schema file itself keeps the validator and
 * the published contract from drifting apart.
 */
public final class SchemaValidator {
  private SchemaValidator() {}

  public static List<String> validate(JsonNode schema, JsonNode value) {
    List<String> errors = new ArrayList<>();
    check(schema, value, "$", errors);
    return errors;
  }

  private static void check(JsonNode schema, JsonNode value, String path, List<String> errors) {
    if (schema.has("enum")) {
      Set<String> allowed = new HashSet<>();
      schema.get("enum").forEach(e -> allowed.add(e.asString()));
      if (!value.isString() || !allowed.contains(value.asString())) {
        errors.add(path + " must be one of " + allowed);
      }
      return;
    }
    String type = schema.path("type").asString("");
    switch (type) {
      case "object" -> {
        if (!value.isObject()) {
          errors.add(path + " must be an object");
          return;
        }
        schema
            .path("required")
            .forEach(r -> {
              if (!value.has(r.asString())) {
                errors.add(path + "." + r.asString() + " is required");
              }
            });
        JsonNode properties = schema.path("properties");
        for (var field : value.properties()) {
          if (properties.has(field.getKey())) {
            check(
                properties.get(field.getKey()),
                field.getValue(),
                path + "." + field.getKey(),
                errors);
          } else if (schema.path("additionalProperties").isObject()) {
            check(
                schema.get("additionalProperties"),
                field.getValue(),
                path + "." + field.getKey(),
                errors);
          } else if (!schema.path("additionalProperties").asBoolean(true)) {
            errors.add(path + "." + field.getKey() + " is not allowed");
          }
        }
      }
      case "array" -> {
        if (!value.isArray()) {
          errors.add(path + " must be an array");
          return;
        }
        for (int i = 0; i < value.size(); i++) {
          check(schema.path("items"), value.get(i), path + "[" + i + "]", errors);
        }
      }
      case "string" -> {
        if (!value.isString()) {
          errors.add(path + " must be a string");
        }
      }
      case "boolean" -> {
        if (!value.isBoolean()) {
          errors.add(path + " must be a boolean");
        }
      }
      case "integer" -> {
        if (!value.isIntegralNumber()) {
          errors.add(path + " must be an integer");
        } else if (schema.has("minimum") && value.asLong() < schema.get("minimum").asLong()) {
          errors.add(path + " must be >= " + schema.get("minimum").asLong());
        }
      }
      default -> {
        // No type constraint.
      }
    }
  }
}
