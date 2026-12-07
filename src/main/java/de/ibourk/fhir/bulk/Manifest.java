package de.ibourk.fhir.bulk;

import tools.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/** The completed export's output manifest (Bulk Data IG, "Response - Output Manifest"). */
public record Manifest(String transactionTime, boolean requiresAccessToken, List<Entry> output, List<Entry> error,
                       List<Entry> deleted) {

    /** One file of the manifest; type and count are optional per the IG. */
    public record Entry(String type, String url, Long count) {
    }

    static Manifest parse(JsonNode json) {
        if (!json.hasNonNull("transactionTime") || !json.has("requiresAccessToken") || !json.path("output").isArray()) {
            throw new BulkException("Not a bulk data manifest: transactionTime, requiresAccessToken and output are required");
        }
        return new Manifest(json.get("transactionTime").asText(), json.get("requiresAccessToken").asBoolean(),
                entries(json.get("output")), entries(json.path("error")), entries(json.path("deleted")));
    }

    private static List<Entry> entries(JsonNode array) {
        List<Entry> entries = new ArrayList<>();
        for (JsonNode item : array) {
            if (!item.hasNonNull("url")) {
                throw new BulkException("Manifest entry without url: " + item);
            }
            entries.add(new Entry(item.hasNonNull("type") ? item.get("type").asText() : null, item.get("url").asText(),
                    item.hasNonNull("count") ? item.get("count").asLong() : null));
        }
        return List.copyOf(entries);
    }
}
