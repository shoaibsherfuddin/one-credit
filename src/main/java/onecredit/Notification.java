package onecredit;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Something the payment provider says has happened. */
sealed interface Notification {
    long MAX_CENTS = 100_000_000;
    Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    ObjectMapper JSON = JsonMapper.builder()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /**
     * The meaning of the notification as one line of text. Two deliveries are the same if this is
     * the same, whatever their JSON looks like. IDs cannot contain a space, so it is unambiguous.
     */
    String content();

    record Payment(String payment, String account, long cents) implements Notification {
        public String content() {
            return "payment " + payment + " to " + account + " of " + cents;
        }
    }

    record Refund(String refund, String payment, long cents) implements Notification {
        public String content() {
            return "refund " + refund + " for " + payment + " of " + cents;
        }
    }

    /** Reads a request body. Anything missing, unknown or oddly typed is an error, never a guess. */
    static Notification parse(byte[] body) {
        JsonNode json;
        try {
            json = JSON.readTree(body);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("body is not valid JSON");
        } catch (IOException e) {
            throw new IllegalArgumentException("body could not be read");
        }
        if (json == null || !json.isObject()) throw new IllegalArgumentException("body must be a JSON object");
        String type = json.path("type").asText();
        return switch (type) {
            case "payment" -> {
                onlyFields(json, Set.of("type", "payment", "account", "cents"));
                yield new Payment(id(json, "payment"), id(json, "account"), cents(json));
            }
            case "refund" -> {
                onlyFields(json, Set.of("type", "refund", "payment", "cents"));
                yield new Refund(id(json, "refund"), id(json, "payment"), cents(json));
            }
            default -> throw new IllegalArgumentException("type must be payment or refund");
        };
    }

    private static void onlyFields(JsonNode json, Set<String> known) {
        Set<String> unknown = new HashSet<>();
        json.fieldNames().forEachRemaining(unknown::add);
        unknown.removeAll(known);
        if (!unknown.isEmpty()) throw new IllegalArgumentException("unknown field: " + unknown.iterator().next());
    }

    private static String id(JsonNode json, String field) {
        JsonNode value = json.path(field);
        if (!value.isTextual() || !ID.matcher(value.textValue()).matches()) {
            throw new IllegalArgumentException(field + " must be 1 to 64 letters, digits, - or _");
        }
        return value.textValue();
    }

    private static long cents(JsonNode json) {
        JsonNode value = json.path("cents");
        if (!value.isIntegralNumber() || !value.canConvertToLong()
                || value.longValue() < 1 || value.longValue() > MAX_CENTS) {
            throw new IllegalArgumentException("cents must be a whole number from 1 to " + MAX_CENTS);
        }
        return value.longValue();
    }
}
