package de.ibourk.fhir.bulk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NdjsonCheckTest {

    @TempDir
    Path dir;

    private Path file(String content) throws Exception {
        return Files.writeString(dir.resolve("f.ndjson"), content);
    }

    @Test
    void valid_file_with_blank_lines_matches_type_and_count() throws Exception {
        var result = NdjsonCheck.verify(file("{\"resourceType\":\"Patient\",\"id\":\"1\"}\n\n{\"resourceType\":\"Patient\",\"id\":\"2\"}\n"),
                "Patient", 2L);

        assertTrue(result.ok(), result.problems().toString());
        assertEquals(2, result.resources());
    }

    @Test
    void wrong_resource_type_is_reported_with_its_line() throws Exception {
        var result = NdjsonCheck.verify(file("{\"resourceType\":\"Patient\"}\n{\"resourceType\":\"Observation\",\"status\":\"final\",\"code\":{}}\n"),
                "Patient", null);

        assertFalse(result.ok());
        assertTrue(result.problems().get(0).startsWith("line 2:"), result.problems().toString());
    }

    @Test
    void unparsable_line_and_unknown_element_are_problems() throws Exception {
        var result = NdjsonCheck.verify(file("{not json}\n{\"resourceType\":\"Patient\",\"bogus\":1}\n"), "Patient", null);

        assertEquals(2, result.problems().size(), result.problems().toString());
    }

    @Test
    void count_announced_in_the_manifest_must_match() throws Exception {
        var result = NdjsonCheck.verify(file("{\"resourceType\":\"Patient\"}\n"), "Patient", 5L);

        assertEquals(1, result.problems().size());
        assertTrue(result.problems().get(0).contains("announced 5"));
    }

    @Test
    void operation_outcome_messages_are_collected() throws Exception {
        var result = NdjsonCheck.verify(file("{\"resourceType\":\"OperationOutcome\",\"issue\":[{\"severity\":\"warning\",\"code\":\"processing\",\"diagnostics\":\"Observation skipped\"}]}\n"),
                "OperationOutcome", null);

        assertEquals("WARNING: Observation skipped", result.outcomeMessages().get(0));
    }
}
