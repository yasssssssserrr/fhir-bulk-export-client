package de.ibourk.fhir.bulk;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/** One complete export: kick-off, wait, download output and error files, verify them, release the server-side job. */
public final class Exporter {

    /** @param ok false if the server reported error files or a downloaded file failed verification. */
    public record Result(Manifest manifest, List<NdjsonCheck.Result> output, List<NdjsonCheck.Result> errors) {
        public boolean ok() {
            return errors.stream().allMatch(e -> e.resources() == 0 && e.ok())
                    && output.stream().allMatch(NdjsonCheck.Result::ok);
        }
    }

    private final BulkExportClient client;
    private final Consumer<String> log;
    private volatile URI activeStatus;

    public Exporter(BulkExportClient client, Consumer<String> log) {
        this.client = client;
        this.log = log;
    }

    public Result run(Collection<String> types, Path outDir, Duration maxWait, long maxBytes) {
        try {
            Files.createDirectories(outDir.resolve("errors"));
        } catch (IOException e) {
            throw new BulkException("Cannot create " + outDir + ": " + e.getMessage(), e);
        }
        URI status = client.kickOff(types);
        activeStatus = status;
        Manifest manifest = client.awaitManifest(status, maxWait);
        log.accept("Export complete: " + manifest.output().size() + " files, " + manifest.error().size()
                + " error files, transactionTime " + manifest.transactionTime() + ", requiresAccessToken="
                + manifest.requiresAccessToken());
        long[] budget = {maxBytes};
        List<NdjsonCheck.Result> output = fetch(manifest, manifest.output(), outDir, budget, true);
        List<NdjsonCheck.Result> errors = fetch(manifest, manifest.error(), outDir.resolve("errors"), budget, false);
        try {
            client.cancel(status); // tells the server the files can go; a failure here does not undo the download
        } catch (BulkException e) {
            log.accept("Could not release the export on the server: " + e.getMessage());
        }
        activeStatus = null;
        return new Result(manifest, output, errors);
    }

    /** Best effort, for Ctrl-C: cancel the export that is still running on the server. */
    public void cancelActive() {
        URI status = activeStatus;
        if (status != null) {
            client.cancel(status);
        }
    }

    private List<NdjsonCheck.Result> fetch(Manifest manifest, List<Manifest.Entry> entries, Path dir, long[] budget,
                                           boolean checkCount) {
        List<NdjsonCheck.Result> results = new ArrayList<>();
        int index = 1;
        for (Manifest.Entry entry : entries) {
            String type = entry.type() == null ? "output" : entry.type().replaceAll("[^A-Za-z0-9]", "");
            Path file = dir.resolve(String.format("%03d.%s.ndjson", index++, type));
            budget[0] -= client.download(manifest, entry, file, budget[0]);
            // the reference server announces a count on error entries that is not the number of messages in the file
            NdjsonCheck.Result check = NdjsonCheck.verify(file, entry.type(), checkCount ? entry.count() : null);
            log.accept(file.getFileName() + ": " + check.resources() + " resources" + (check.ok() ? "" : ", PROBLEMS: " + check.problems()));
            results.add(check);
        }
        return results;
    }
}
