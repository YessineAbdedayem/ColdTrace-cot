package tn.supcom.coldtrace.tests.support;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;

import java.io.StringReader;

/** Thin wrappers over Jakarta JSON-P (Parsson), the same parser the api and iam modules use. */
public final class Jsons {

    private Jsons() {
    }

    public static JsonStructure parse(String text) {
        try (JsonReader r = Json.createReader(new StringReader(text))) {
            return r.read();
        }
    }

    public static JsonObject object(String text) {
        return (JsonObject) parse(text);
    }

    public static JsonArray array(String text) {
        return (JsonArray) parse(text);
    }

    /** String value of a field, or null when absent or JSON null. */
    public static String str(JsonObject o, String key) {
        JsonValue v = o.get(key);
        return (v == null || v.getValueType() == JsonValue.ValueType.NULL) ? null : ((jakarta.json.JsonString) v).getString();
    }

    public static boolean isNull(JsonObject o, String key) {
        JsonValue v = o.get(key);
        return v == null || v.getValueType() == JsonValue.ValueType.NULL;
    }
}
