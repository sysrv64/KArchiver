// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

public final class PendingGrantReleasesTest {
    private static final String ZIP = "content://documents/regular-zip";
    private static final String DIR = "content://documents/output-folder";
    private static final String OTHER = "content://documents/borrowed-access";
    private static int checks;

    static void check(boolean verified, String message) {
        if (!verified) throw new AssertionError(message);
        ++checks;
    }

    static final class Marker implements PendingGrantReleases.Store {
        List<String> pending = List.of();
        boolean failRead, failSave;

        public List<String> read() throws IOException {
            if (failRead) throw new IOException("marker not readable");
            return pending;
        }

        public void replace(List<String> changed) throws IOException {
            if (failSave) throw new IOException("marker not saved");
            pending = new ArrayList<>(changed);
        }
    }

    interface Step { void run() throws Exception; }

    static void fails(Step test, String name) throws Exception {
        try {
            test.run();
            throw new AssertionError(name);
        } catch (IOException | NullPointerException expected) {
            ++checks;
        }
    }

    static Properties checkpoint(String src, String dir) {
        Properties state = new Properties();
        if (src != null) state.setProperty("src", src);
        if (dir != null) state.setProperty("dir", dir);
        return state;
    }

    public static void main(String[] ignored) throws Exception {
        Marker marker = new Marker();
        List<String> released = new ArrayList<>();
        boolean[] unavailable = {false};
        PendingGrantReleases grants = new PendingGrantReleases(marker, uri -> {
            if (unavailable[0] && uri.equals(ZIP)) throw new IOException("provider not ready");
            released.add(uri);
        });

        grants.beforeMutation(List.of(ZIP));
        check(marker.pending.equals(List.of(ZIP)), "save admission intent before taking the grant");
        fails(() -> grants.beforeMutation(List.of(DIR)), "do not overwrite unresolved access");
        fails(() -> grants.reconcile(null), "do not release when checkpoint was not understood");
        check(released.isEmpty() && marker.pending.equals(List.of(ZIP)), "uncertainty preserves the marker");

        PendingGrantReleases restarted = new PendingGrantReleases(marker, released::add);
        restarted.reconcile(checkpoint(null, null));
        check(released.equals(List.of(ZIP)) && marker.pending.isEmpty(),
                "restart can release an abandoned admission without touching any other URI");

        restarted.beforeMutation(List.of(ZIP, DIR));
        restarted.reconcile(checkpoint(ZIP, DIR));
        check(released.equals(List.of(ZIP)) && marker.pending.isEmpty(),
                "keep both grants referenced by an active job irrespective of metadata");

        restarted.beforeMutation(List.of(DIR));
        restarted.reconcile(checkpoint(ZIP, null));
        check(released.equals(List.of(ZIP, DIR)), "failed output choice only releases its marker");

        restarted.beforeMutation(List.of(ZIP));
        restarted.reconcile(checkpoint(ZIP, OTHER));
        check(marker.pending.isEmpty() && !released.contains(OTHER),
                "do not release a borrowed grant or discard active job access");

        PendingGrantReleases retry = new PendingGrantReleases(marker, uri -> {
            if (unavailable[0] && uri.equals(ZIP)) throw new IOException("provider not ready");
            released.add(uri);
        });
        retry.beforeMutation(List.of(ZIP, DIR));
        unavailable[0] = true;
        fails(() -> retry.reconcile(checkpoint(null, null)), "report provider failure");
        check(marker.pending.equals(List.of(ZIP)) && released.get(released.size()-1).equals(DIR),
                "successful releases are pruned while failed grants remain queued");
        unavailable[0] = false;
        retry.reconcile(checkpoint(null, null));
        check(marker.pending.isEmpty() && released.get(released.size()-1).equals(ZIP),
                "subsequent refresh completes failed release");

        marker.failSave = true;
        fails(() -> retry.beforeMutation(List.of(DIR)), "report a journal write that never committed");
        check(marker.pending.isEmpty(), "marker store failure means no grant intent accepted");
        marker.failSave = false;
        fails(() -> retry.beforeMutation(List.of(ZIP, ZIP)), "reject duplicate ownership");
        marker.failRead = true;
        int count = released.size();
        fails(() -> retry.reconcile(checkpoint(null, null)), "unknown marker remains untouched");
        check(released.size() == count, "no broadening of release on read failure");
        System.out.println("Bridge grant-recovery host checks: " + checks + " passed");
    }
}
