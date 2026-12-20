// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import static dev.samy.downloads.DownloadUiSession.Action;
import static dev.samy.downloads.DownloadUiSession.Level;
import static dev.samy.downloads.DownloadUiSession.State;
import static dev.samy.downloads.DownloadUiSession.Work;

public final class UiSessionTest {
    static int checks;

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        ++checks;
    }

    static final class Queue implements Executor {
        final ArrayDeque<Runnable> queue = new ArrayDeque<>();

        @Override public void execute(Runnable run) { queue.add(run); }

        void drain() {
            while (!queue.isEmpty()) queue.remove().run();
        }
    }

    static Properties phase(String phase) {
        Properties checkpoint = new Properties();
        if (phase != null) checkpoint.setProperty("phase", phase);
        return checkpoint;
    }

    static void actions(State view, Action... allowed) {
        EnumSet<Action> expected = EnumSet.noneOf(Action.class);
        for (Action act : allowed) expected.add(act);
        for (Action act : Action.values()) {
            check(view.shows(act) == expected.contains(act), "visibility " + act);
            check(view.allows(act) == (view.working == null && expected.contains(act)), "availability " + act);
        }
    }

    public static void main(String[] ignored) {
        actions(new State(null, null, List.of()), Action.RETRY);
        actions(new State(null, phase(null), List.of()), Action.SOURCE);
        actions(new State(null, phase("FILE"), List.of()), Action.FOLDER, Action.CLOSE);
        actions(new State(null, phase("NEXT"), List.of()), Action.EXTRACT, Action.CLOSE);
        actions(new State(null, phase("OUTPUT"), List.of()), Action.EXTRACT, Action.CLOSE);
        actions(new State(null, phase("VERIFIED"), List.of()), Action.SHRINK, Action.CLOSE);
        actions(new State(null, phase("CUT_INTENT"), List.of()), Action.RESUME);
        actions(new State(null, phase("DONE"), List.of()), Action.CLOSE);
        actions(new State(null, phase("MISSING"), List.of()), Action.RETRY);
        actions(new State(Work.SHRINK, phase("VERIFIED"), List.of()), Action.SHRINK, Action.CLOSE);

        Queue worker = new Queue(), foreground = new Queue();
        Properties[] disk = {phase("VERIFIED")};
        boolean[] unreadable = {false};
        int[] writes = {0};
        DownloadUiSession ui = new DownloadUiSession(worker, foreground, () -> {
            if (unreadable[0]) throw new IOException("journal offline");
            return disk[0];
        });
        List<State> oldScreen = new ArrayList<>(), newScreen = new ArrayList<>();
        Consumer<State> first = oldScreen::add;
        ui.observe(first);
        check(!ui.state().isReadable(), "no optimistic journal");
        check(ui.refresh(), "initial read accepted");
        check(!ui.submit(Work.SHRINK, () -> ++writes[0]), "do not queue a cut while reading");
        worker.drain();
        check(ui.state().working == Work.READ, "worker cannot update main state");
        foreground.drain();
        check(ui.state().allows(Action.SHRINK), "verified state offers manual cut");
        Properties external = ui.state().checkpoint();
        external.setProperty("phase", "DONE");
        disk[0].setProperty("phase", "DONE");
        check(ui.state().allows(Action.SHRINK), "snapshot is copied in both directions");

        check(ui.submit(Work.SHRINK, () -> {
            ++writes[0];
            disk[0] = phase("CUT_INTENT");
            throw new IOException("interrupted");
        }), "accepted confirmed command");
        ui.removeObserver(first);
        int oldCount = oldScreen.size();
        ui.observe(newScreen::add);
        check(newScreen.get(0).working == Work.SHRINK, "rotated screen attaches to existing task");
        check(!ui.refresh(), "read does not overlap mutation");
        worker.drain();
        foreground.drain();
        check(oldScreen.size() == oldCount, "stopped activity did not receive callbacks");
        check(writes[0] == 1 && worker.queue.isEmpty(), "new screen never replays a command");
        actions(ui.state(), Action.RESUME);
        check(ui.state().messages.get(0).level == Level.STOPPED, "work error is shown");

        unreadable[0] = true;
        ui.refresh();
        worker.drain();
        foreground.drain();
        check(!ui.state().isReadable(), "failed read does not become an empty job");
        actions(ui.state(), Action.RETRY);
        check(ui.state().messages.stream().anyMatch(m -> m.level == Level.JOURNAL), "typed journal failure");
        unreadable[0] = false;
        ui.refresh();
        worker.drain();
        foreground.drain();
        actions(ui.state(), Action.RESUME);

        for (int i = 0; i < 51; ++i) ui.note("line " + i);
        ui.note("x".repeat(700));
        foreground.drain();
        check(ui.state().messages.size() == 36, "bounded in-memory log");
        check(ui.state().messages.get(35).text.length() == 601, "individual message is bounded");
        ui.clearMessages();
        foreground.drain();
        check(ui.state().messages.isEmpty(), "log cleared after forget");

        DownloadUiSession unavailable = new DownloadUiSession(cmd -> {
            throw new RejectedExecutionException();
        }, Runnable::run, Properties::new);
        unavailable.refresh();
        check(unavailable.state().working == null && unavailable.state().allows(Action.RETRY),
                "rejected worker does not leave disabled controls");
        check(unavailable.state().messages.get(0).text.contains("RejectedExecutionException"),
                "empty exception messages get a useful fallback");
        System.out.println("Bridge UI host checks: " + checks + " passed");
    }
}
