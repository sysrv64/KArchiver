// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Properties;

/** Coordinates Android grant release with the app-private archive checkpoint. */
final class PendingGrantReleases {
    interface Store {
        List<String> read() throws Exception;
        void replace(List<String> pending) throws Exception;
    }

    interface Release { void run(String uri) throws Exception; }

    private final Store store;
    private final Release release;

    PendingGrantReleases(Store store, Release release) {
        this.store = store;
        this.release = release;
    }

    void beforeMutation(List<String> uris) throws Exception {
        if (uris.size() > 2 || new HashSet<>(uris).size() != uris.size()
                || uris.stream().anyMatch(uri -> uri == null || uri.isEmpty())) {
            throw new IOException("Invalid temporary document-access list");
        }
        if (!store.read().isEmpty()) throw new IOException("Previous document access needs cleanup");
        if (!uris.isEmpty()) store.replace(new ArrayList<>(uris));
    }

    void reconcile(Properties checkpoint) throws Exception {
        Objects.requireNonNull(checkpoint, "A valid archive checkpoint is required");
        List<String> pending = store.read();
        List<String> remaining = new ArrayList<>(pending.size());
        Exception failure = null;
        for (String uri : pending) {
            if (uri.equals(checkpoint.getProperty("src")) || uri.equals(checkpoint.getProperty("dir"))) continue;
            try {
                release.run(uri);
            } catch (Exception denied) {
                remaining.add(uri);
                if (failure == null) failure = denied;
                else if (failure != denied) failure.addSuppressed(denied);
            }
        }
        if (!remaining.equals(pending)) {
            try { store.replace(remaining); }
            catch (Exception saveFailed) {
                if (failure == null) failure = saveFailed;
                else if (failure != saveFailed) failure.addSuppressed(saveFailed);
            }
        }
        if (failure != null) throw failure;
    }
}
