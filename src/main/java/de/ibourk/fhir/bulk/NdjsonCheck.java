package de.ibourk.fhir.bulk;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.IParser;
import ca.uhn.fhir.parser.StrictErrorHandler;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.r4.model.OperationOutcome;

/** Reads a downloaded NDJSON file back with HAPI FHIR R4 (strict) and reports what it finds. */
public final class NdjsonCheck {

    private static final FhirContext R4 = FhirContext.forR4Cached();

    /** @param problems empty when every line parsed, matched the expected type and the count agrees. */
    public record Result(Path file, long resources, List<String> problems, List<String> outcomeMessages) {
        public boolean ok() {
            return problems.isEmpty();
        }
    }

    private NdjsonCheck() {
    }

    /**
     * @param expectedType resource type the manifest announced, or null if it gave none
     * @param expectedCount count the manifest announced, or null
     */
    public static Result verify(Path file, String expectedType, Long expectedCount) {
        IParser parser = R4.newJsonParser().setParserErrorHandler(new StrictErrorHandler());
        List<String> problems = new ArrayList<>();
        List<String> outcomes = new ArrayList<>();
        long resources = 0;
        long lineNo = 0;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                try {
                    IBaseResource resource = parser.parseResource(line);
                    resources++;
                    String type = R4.getResourceType(resource);
                    if (expectedType != null && !expectedType.equals(type)) {
                        problems.add("line " + lineNo + ": " + type + " in a file announced as " + expectedType);
                    }
                    if (resource instanceof OperationOutcome oo) {
                        oo.getIssue().forEach(i -> outcomes.add(i.getSeverity() + ": "
                                + (i.hasDiagnostics() ? i.getDiagnostics() : i.getDetails().getText())));
                    }
                } catch (RuntimeException e) {
                    problems.add("line " + lineNo + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            problems.add("cannot read file: " + e.getMessage());
        }
        if (expectedCount != null && expectedCount != resources) {
            problems.add("manifest announced " + expectedCount + " resources, file holds " + resources);
        }
        return new Result(file, resources, List.copyOf(problems), List.copyOf(outcomes));
    }
}
